use super::{bearer, App};
use axum::{
    extract::State,
    http::{HeaderMap, StatusCode},
    Json,
};
use cliprelay_protocol::{now_ms, random_id, token_salt};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    fs,
    io::Write,
    path::{Path, PathBuf},
    sync::Arc,
};
use tokio::sync::Mutex;

type ApiError = (StatusCode, &'static str);

const BAD: ApiError = (StatusCode::BAD_REQUEST, "invalid room request");
const AUTH: ApiError = (StatusCode::UNAUTHORIZED, "room membership unavailable");
const DENIED: ApiError = (StatusCode::FORBIDDEN, "administrator required");
const CONFLICT: ApiError = (StatusCode::CONFLICT, "invite or membership unavailable");
const LIMIT: ApiError = (StatusCode::SERVICE_UNAVAILABLE, "room capacity reached");

#[derive(Clone, Default, Deserialize, Serialize)]
struct Database(HashMap<String, ManagedRoom>);

#[derive(Clone, Deserialize, Serialize)]
struct ManagedRoom {
    #[serde(default)]
    diagnostic_id: Option<String>,
    name: String,
    members: Vec<Member>,
    invites: Vec<Invite>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    solo_since: Option<i64>,
}

#[derive(Clone, Deserialize, Serialize)]
pub(super) struct Member {
    pub id: String,
    pub device: String,
    digest: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub joined_at: Option<i64>,
}

#[derive(Clone, Deserialize, Serialize)]
struct Invite {
    digest: String,
    expires_at: i64,
    used_by: Option<String>,
}

const SOLO_GRACE_MS: i64 = 30 * 24 * 60 * 60 * 1000;

impl ManagedRoom {
    fn diagnostic_scope(&self, room: &str) -> String {
        self.diagnostic_id
            .as_ref()
            .map_or_else(|| relay_key(room), |id| format!("diagnostics:{id}"))
    }

    fn expired(&mut self, online: bool, now: i64) -> bool {
        if self.members.is_empty() {
            return true;
        }
        if self.members.len() != 1 || online || !self.invites.is_empty() {
            self.solo_since = None;
            return false;
        }
        now.saturating_sub(*self.solo_since.get_or_insert(now)) >= SOLO_GRACE_MS
    }
}

pub(super) struct Managed {
    pub(super) path: Option<PathBuf>,
    data: Mutex<Database>,
    ips: Mutex<HashMap<String, String>>,
}

impl Managed {
    pub fn load(path: Option<PathBuf>) -> std::io::Result<Self> {
        let data = match path.as_deref().map(fs::read) {
            Some(Ok(bytes)) => serde_json::from_slice(&bytes)?,
            Some(Err(error)) if error.kind() != std::io::ErrorKind::NotFound => return Err(error),
            _ => Database::default(),
        };
        Ok(Self {
            path,
            data: Mutex::new(data),
            ips: Mutex::new(HashMap::new()),
        })
    }

    pub(super) async fn record_ip(&self, member_id: &str, ip: Option<String>) {
        if let Some(ip) = ip {
            let mut ips = self.ips.lock().await;
            ips.insert(member_id.to_owned(), ip);
        }
    }

    async fn remove_ip(&self, member_id: &str) {
        self.ips.lock().await.remove(member_id);
    }

    pub(super) async fn prune(&self, app: &App, now: i64) {
        let Some(path) = &self.path else { return };
        let mut db = self.data.lock().await;
        let mut rooms = app.rooms.lock().await;
        let mut next = db.clone();
        let mut changed = false;
        let mut expired = Vec::new();
        next.0.retain(|id, room| {
            let key = relay_key(id);
            let online = rooms.get(&key).is_some_and(|r| !r.peers.is_empty());
            let previous = (room.invites.len(), room.solo_since);
            room.invites
                .retain(|i| i.used_by.is_none() && i.expires_at > now);
            if room.expired(online, now) {
                expired.push(key);
                return false;
            }
            changed |= previous != (room.invites.len(), room.solo_since);
            true
        });
        if !changed && expired.is_empty() {
            return;
        }
        if save(path, &next).is_err() {
            tracing::error!("failed to persist managed room cleanup");
            return;
        }
        *db = next;
        for key in expired {
            rooms.remove(&key);
        }
    }

    pub(super) async fn transfer_members(
        &self,
        token: &str,
    ) -> Result<(String, String, Vec<String>), StatusCode> {
        let db = self.data.lock().await;
        let (room, member) = authenticate(&db, token).map_err(|_| StatusCode::UNAUTHORIZED)?;
        Ok((
            room.to_owned(),
            member.id.clone(),
            db.0[room].members.iter().map(|m| m.id.clone()).collect(),
        ))
    }

    pub(super) async fn diagnostic_members(
        &self,
        token: &str,
    ) -> Result<(String, String, HashMap<String, String>), ApiError> {
        let db = self.data.lock().await;
        let (room, member) = authenticate(&db, token)?;
        let scope = db.0[room].diagnostic_scope(room);
        let tag = |m: &Member| {
            cliprelay_protocol::room_id(&format!("fault:{}:{}:{}", scope, m.id, m.digest))
        };
        let names = db.0[room]
            .members
            .iter()
            .map(|m| (tag(m), m.device.clone()))
            .collect();
        Ok((scope.clone(), tag(member), names))
    }

    pub(super) async fn admit(&self, token: &str) -> Result<(String, Member, String), ApiError> {
        let db = self.data.lock().await;
        let (room, member) = authenticate(&db, token)?;
        let scope = db.0[room].diagnostic_scope(room);
        Ok((room.to_owned(), member.clone(), scope))
    }
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(super) enum Operation {
    Create {
        room: String,
        member: String,
        secret: String,
        name: String,
        device: String,
    },
    Join {
        room: String,
        member: String,
        secret: String,
        code: String,
        device: String,
    },
    Info,
    Invite,
    Leave,
    Dissolve,
    Kick {
        member: String,
    },
}

pub(super) fn relay_key(room: &str) -> String {
    format!("managed:{room}")
}

fn hex(value: &str, len: usize) -> bool {
    value.len() == len
        && value
            .bytes()
            .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

fn label(value: String) -> Result<String, ApiError> {
    let value = value.trim();
    if value.is_empty() || value.len() > 64 || value.chars().any(char::is_control) {
        return Err(BAD);
    }
    Ok(value.to_owned())
}

fn authenticate<'a, 'b>(
    db: &'a Database,
    token: &'b str,
) -> Result<(&'b str, &'a Member), ApiError> {
    let mut fields = token.split('.');
    let (Some("m2"), Some(room), Some(member), Some(secret), None) = (
        fields.next(),
        fields.next(),
        fields.next(),
        fields.next(),
        fields.next(),
    ) else {
        return Err(AUTH);
    };
    if !hex(room, 32) || !hex(member, 32) || !hex(secret, 64) {
        return Err(AUTH);
    }
    let digest = token_salt(secret);
    let who =
        db.0.get(room)
            .and_then(|r| {
                r.members
                    .iter()
                    .find(|m| m.id == member && m.digest == digest)
            })
            .ok_or(AUTH)?;
    Ok((room, who))
}

fn save(path: &Path, data: &Database) -> std::io::Result<()> {
    let tmp = path.with_extension(format!("{}.tmp", random_id()));
    let result = (|| {
        let mut options = fs::OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut file = options.open(&tmp)?;
        file.write_all(&serde_json::to_vec(data)?)?;
        file.sync_all()?;
        fs::rename(&tmp, path)?;
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(tmp);
    }
    result
}

pub(super) async fn manage(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(op): Json<Operation>,
) -> Result<Json<Value>, ApiError> {
    let path = app
        .managed
        .path
        .as_ref()
        .ok_or((StatusCode::SERVICE_UNAVAILABLE, "managed rooms disabled"))?;
    // Always lock membership before the relay map. Registration uses the same order.
    let mut database = app.managed.data.lock().await;
    let mut next = database.clone();
    let mut removed = None;
    let mut changed = false;
    let (room_id, self_id, response) = match op {
        Operation::Create {
            room,
            member,
            secret,
            name,
            device,
        } => {
            let who = registration(&room, member, &secret, device)?;
            let id = who.id.clone();
            if let Some(existing) = next.0.get(&room) {
                if !existing
                    .members
                    .iter()
                    .any(|m| m.id == id && m.digest == who.digest)
                {
                    return Err(CONFLICT);
                }
            } else {
                if next.0.len() >= 128 {
                    return Err(LIMIT);
                }
                next.0.insert(
                    room.clone(),
                    ManagedRoom {
                        diagnostic_id: Some(random_id()),
                        name: label(name)?,
                        members: vec![who],
                        invites: vec![],
                        solo_since: None,
                    },
                );
                changed = true;
            }
            (room, id, None)
        }
        Operation::Join {
            room,
            member,
            secret,
            code,
            device,
        } => {
            let who = registration(&room, member, &secret, device)?;
            let id = who.id.clone();
            if !hex(&code, 64) {
                return Err(BAD);
            }
            let target = next.0.get_mut(&room).ok_or(CONFLICT)?;
            if let Some(existing) = target.members.iter().find(|m| m.id == id) {
                if existing.digest != who.digest {
                    return Err(CONFLICT);
                }
            } else {
                if target.members.len() >= 32 {
                    return Err(LIMIT);
                }
                let digest = token_salt(&code);
                let invite = target
                    .invites
                    .iter_mut()
                    .find(|i| i.digest == digest && i.expires_at > now_ms() && i.used_by.is_none())
                    .ok_or(CONFLICT)?;
                invite.used_by = Some(id.clone());
                target.members.push(who);
                changed = true;
            }
            (room, id, None)
        }
        action => {
            let token = bearer(&headers).ok_or(AUTH)?;
            let (room, who) = authenticate(&next, &token)?;
            let id = who.id.clone();
            let target = next.0.get_mut(room).ok_or(AUTH)?;
            let admin = target.members[0].id == id;
            let response = match action {
                Operation::Info => None,
                Operation::Invite => {
                    if !admin {
                        return Err(DENIED);
                    }
                    target
                        .invites
                        .retain(|i| i.expires_at > now_ms() && i.used_by.is_none());
                    if target.invites.len() >= 16 {
                        return Err(LIMIT);
                    }
                    let code = format!("{}{}", random_id(), random_id());
                    let expires_at = now_ms() + 600_000;
                    target.invites.push(Invite {
                        digest: token_salt(&code),
                        expires_at,
                        used_by: None,
                    });
                    changed = true;
                    Some(json!({"code":code,"expires_at":expires_at}))
                }
                Operation::Dissolve => {
                    if !admin {
                        return Err(DENIED);
                    }
                    next.0.remove(room);
                    removed = Some(id.clone());
                    changed = true;
                    Some(json!({}))
                }
                Operation::Leave | Operation::Kick { .. } => {
                    let member = match action {
                        Operation::Kick { member } => {
                            if !admin || member == id {
                                return Err(DENIED);
                            }
                            member
                        }
                        _ => id.clone(),
                    };
                    let prior = target.members.len();
                    target.members.retain(|m| m.id != member);
                    if prior != target.members.len() {
                        removed = Some(member);
                        changed = true;
                    }
                    if target.members.is_empty() {
                        next.0.remove(room);
                    }
                    Some(json!({}))
                }
                _ => unreachable!(),
            };
            (room.to_owned(), id, response)
        }
    };

    let mut rooms = app.rooms.lock().await;
    if changed {
        if let Some(room) = next.0.get_mut(&room_id) {
            room.solo_since = None;
        }
        save(path, &next).map_err(|error| {
            tracing::error!(fault = "room_state_write_failed", %error, "cannot save room management state");
            (StatusCode::INTERNAL_SERVER_ERROR, "cannot save room state")
        })?;
        *database = next;
    }
    let key = relay_key(&room_id);
    if let Some(id) = removed {
        app.managed.remove_ip(&id).await;
        if !database.0.contains_key(&room_id) {
            rooms.remove(&key);
        } else if let Some(room) = rooms.get_mut(&key) {
            room.peers.retain(|peer, _| !is_peer(peer, &id));
        }
    }
    app.managed
        .record_ip(&self_id, super::client_ip(&headers))
        .await;
    if let Some(response) = response {
        return Ok(Json(response));
    }
    let room = database.0.get(&room_id).ok_or(AUTH)?;
    let ips = app.managed.ips.lock().await;
    let members: Vec<_> = room
        .members
        .iter()
        .enumerate()
        .map(|(index, member)| {
            let online = rooms
                .get(&key)
                .is_some_and(|r| r.peers.keys().any(|p| is_peer(p, &member.id)));
            let mut obj = json!({
                "id": member.id,
                "device": member.device,
                "admin": index == 0,
                "online": online
            });
            if let Some(joined) = member.joined_at {
                obj["joined_at"] = json!(joined);
            }
            if let Some(ip) = ips.get(&member.id) {
                obj["ip"] = json!(ip);
            }
            obj
        })
        .collect();
    Ok(Json(
        json!({"room":room_id,"name":room.name,"self":self_id,"members":members}),
    ))
}

pub(super) fn is_peer(peer: &str, id: &str) -> bool {
    peer.split_once('#').is_some_and(|(owner, _)| owner == id)
}

fn registration(
    room: &str,
    member: String,
    secret: &str,
    device: String,
) -> Result<Member, ApiError> {
    if !hex(room, 32) || !hex(&member, 32) || !hex(secret, 64) {
        return Err(BAD);
    }
    Ok(Member {
        id: member,
        device: label(device)?,
        digest: token_salt(secret),
        joined_at: Some(now_ms()),
    })
}

pub(super) async fn admission_guard<'a>(app: &'a App, token: &str) -> Option<impl Drop + 'a> {
    let mut db = app.managed.data.lock().await;
    let (room, _) = authenticate(&db, token).ok()?;
    // A brief connection between sweeps also resets the persisted grace period.
    if db.0.get_mut(room)?.solo_since.take().is_some() {
        if let Some(path) = &app.managed.path {
            if save(path, &db).is_err() {
                tracing::error!("failed to persist room activity");
            }
        }
    }
    Some(db)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_abandoned_singletons_expire() {
        let mut room: ManagedRoom = serde_json::from_str(
            r#"{"name":"old","members":[{"id":"a","device":"Mac","digest":"x"}],"invites":[]}"#,
        )
        .unwrap();
        let t = SOLO_GRACE_MS * 2;
        assert!(!room.expired(false, t));
        assert!(!room.expired(false, t + SOLO_GRACE_MS - 1));
        assert!(room.expired(false, t + SOLO_GRACE_MS));
        assert!(!room.expired(true, t + SOLO_GRACE_MS));
        assert!(!room.expired(false, t + SOLO_GRACE_MS + 1));
        room.members.push(room.members[0].clone());
        assert!(!room.expired(false, t * 3));
        room.members.clear();
        assert!(room.expired(false, t * 3));
    }
}

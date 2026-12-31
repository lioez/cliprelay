use super::{bearer, now_ms, App, Arc, HashMap, HeaderMap, Mutex, State, StatusCode};
use axum::Json;
use serde_json::{json, Value};

const IDLE: i64 = 600_000;
struct Entry {
    room: String,
    from: String,
    to: String,
    meta: String,
    until: i64,
    route: String,
    index: u64,
    block: Option<String>,
    finished: bool,
}
#[derive(Default)]
pub struct Transfers(Mutex<HashMap<String, Entry>>);
impl Transfers {
    pub async fn prune(&self) {
        self.0.lock().await.retain(|_, e| e.until > now_ms());
    }
}
pub async fn handle(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(q): Json<Value>,
) -> Result<Json<Value>, StatusCode> {
    let token = bearer(&headers).ok_or(StatusCode::UNAUTHORIZED)?;
    let (room, me, members) = app.managed.transfer_members(&token).await?;
    let bad = StatusCode::BAD_REQUEST;
    let denied = StatusCode::FORBIDDEN;
    let op = q["op"].as_str().ok_or(bad)?;
    let now = now_ms();
    let mut db = app.transfers.0.lock().await;
    db.retain(|_, e| {
        e.until > now
            && (e.room != room
                || (members.contains(&e.from) && (e.to.is_empty() || members.contains(&e.to))))
    });
    if op == "pending" {
        let ids: Vec<_> = db
            .iter()
            .filter(|(_, e)| e.room == room && e.to == me && !e.finished)
            .map(|(id, _)| id)
            .collect();
        return Ok(Json(json!({"ids":ids})));
    }
    if op == "list" {
        let items: Vec<_> = db
            .iter()
            .filter(|(_, e)| e.room == room && !e.finished && (e.to == me || e.to.is_empty()))
            .map(|(id, e)| json!({"id":id,"from":e.from,"to":e.to,"meta":e.meta,"route":e.route}))
            .collect();
        return Ok(Json(json!({"items":items})));
    }
    let id = q["id"]
        .as_str()
        .filter(|s| s.len() == 32 && s.bytes().all(|c| c.is_ascii_hexdigit()))
        .ok_or(bad)?;
    let ok = Json(json!({}));
    if matches!(op, "offer" | "report") {
        let report = op == "report";
        let to = if report {
            String::new()
        } else {
            let t = q["to"].as_str().ok_or(bad)?.to_owned();
            if t == me || !members.contains(&t) {
                return Err(denied);
            }
            t
        };
        let meta = q["meta"]
            .as_str()
            .filter(|s| s.len() <= if report { 160000 } else { 8192 })
            .ok_or(bad)?;
        if db.contains_key(id)
            || db.len() >= 48
            || db
                .values()
                .filter(|e| e.room == room && e.to.is_empty() == report)
                .count()
                >= 8
        {
            return Err(StatusCode::CONFLICT);
        }
        let notify_to = to.clone();
        let notify_room = room.clone();
        let notify_from = me.clone();
        db.insert(
            id.into(),
            Entry {
                room,
                from: me,
                to,
                meta: meta.into(),
                until: now + if report { 604800000 } else { IDLE },
                route: String::new(),
                index: 0,
                block: None,
                finished: false,
            },
        );
        drop(db);
        if report {
            super::notify_transfer_members(
                &app,
                &notify_room,
                id,
                "offer",
                &[],
                Some(&notify_from),
            )
            .await;
        } else {
            super::notify_transfer_members(&app, &notify_room, id, "offer", &[notify_to], None)
                .await;
        }
        return Ok(ok);
    }
    let e = db
        .get_mut(id)
        .filter(|e| e.room == room)
        .ok_or(StatusCode::NOT_FOUND)?;
    let sender = e.from == me;
    let recipient = e.to == me;
    if op == "cancel" && (sender || recipient) {
        let notify_room = e.room.clone();
        let targets = if e.to.is_empty() {
            vec![e.from.clone()]
        } else {
            vec![e.from.clone(), e.to.clone()]
        };
        let event = if recipient && !e.to.is_empty() && e.route.is_empty() {
            "rejected"
        } else {
            "cancelled"
        };
        db.remove(id);
        drop(db);
        super::notify_transfer_members(&app, &notify_room, id, event, &targets, None).await;
        return Ok(ok);
    }
    if e.to.is_empty() {
        return Err(denied);
    }
    if op == "status" && sender {
        // Direct traffic bypasses the relay. Refresh the lease only once the
        // recipient has explicitly approved this route, never while waiting.
        if !e.finished && e.route == "lan" {
            e.until = now + IDLE;
        }
        return Ok(Json(
            json!({"route":e.route,"index":e.index,"ready":e.block.is_none(),"done":e.finished}),
        ));
    }
    if e.finished {
        return Err(StatusCode::CONFLICT);
    }
    let mut notify_target: Option<(String, String, &'static str)> = None;
    match op {
        "accept" if recipient => {
            let route = q["route"]
                .as_str()
                .filter(|s| matches!(*s, "lan" | "relay"))
                .ok_or(bad)?;
            let start = q["start"].as_u64().unwrap_or(0);
            if start > u64::MAX / 524288 {
                return Err(bad);
            }
            if e.route != route || e.index != start {
                e.block = None;
                e.index = start;
                e.route = route.into();
            }
            notify_target = Some((e.room.clone(), e.from.clone(), "accepted"));
        }
        "done" if recipient && !e.route.is_empty() => {
            let notify_room = e.room.clone();
            let notify_from = e.from.clone();
            e.finished = true;
            e.block = None;
            e.until = now + 30000;
            drop(db);
            super::notify_transfer_members(&app, &notify_room, id, "done", &[notify_from], None)
                .await;
            return Ok(ok);
        }
        "put" if sender && e.route == "relay" => {
            if q["index"] != e.index {
                return Err(StatusCode::CONFLICT);
            }
            e.block = Some(
                q["data"]
                    .as_str()
                    .filter(|s| s.len() <= 1000000)
                    .ok_or(bad)?
                    .into(),
            );
        }
        "get" if recipient && e.route == "relay" => {
            let n = q["index"].as_u64().ok_or(bad)?;
            if n == e.index.saturating_add(1) && e.block.is_some() {
                e.index = n;
                e.block = None;
            }
            if n != e.index {
                return Err(StatusCode::CONFLICT);
            }
            return Ok(Json(json!({"data":e.block})));
        }
        _ => return Err(denied),
    }
    e.until = now + IDLE;
    drop(db);
    if let Some((notify_room, notify_from, event)) = notify_target {
        super::notify_transfer_members(&app, &notify_room, id, event, &[notify_from], None).await;
    }
    Ok(ok)
}

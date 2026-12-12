mod transfer;
use crate::{client, envfile};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use clap::Subcommand;
use cliprelay_protocol::{random_id, token_salt};
use qrcode::{render::unicode, QrCode};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    io::{BufRead, IsTerminal, Read, Write},
    time::Duration,
};
use url::Url;

const INVITE_PREFIX: &str = "cliprelay://join#";

#[derive(Subcommand, Debug, Clone)]
pub enum RoomCommand {
    /// Exchange original files or publish a scrubbed diagnostic report
    Transfer {
        #[command(subcommand)]
        action: transfer::Action,
    },
    /// Create a managed room on an HTTPS relay
    ///
    /// Examples:
    ///   cliprelay room create "My Room"
    ///   cliprelay room create "My Room" --server https://clip.example.com --invite
    ///   cliprelay room create https://clip.example.com "My Room"
    Create {
        /// Room name (or relay URL when passing two positional arguments)
        first: String,
        /// Room name when the first argument is the relay URL
        second: Option<String>,
        /// Relay URL (https://..., wss://..., or host); reuses configured server if omitted
        #[arg(long)]
        server: Option<String>,
        /// Immediately generate and show a single-use invitation QR code
        #[arg(long)]
        invite: bool,
    },
    /// Join a room using an invitation link (interactive prompt or stdin)
    Join,
    /// List room members and online presence
    Info {
        #[arg(long)]
        json: bool,
    },
    /// Generate a single-use invitation (prints a scannable terminal QR code by default)
    Invite {
        /// Print only the raw cliprelay://join#... link (for scripts and GUI)
        #[arg(long)]
        plain: bool,
    },
    /// Revoke a member by ID, unique ID prefix, or exact device name
    Kick { member: String },
    /// Leave the managed room and clear local pairing
    Leave,
    /// Permanently dissolve the current room for all devices (administrator only)
    Dissolve {
        #[arg(long)]
        confirm: String,
    },
}

#[derive(Deserialize, Serialize)]
struct Invitation {
    v: u8,
    server: String,
    room: String,
    code: String,
    key: String,
}

type Config = HashMap<String, String>;
type Result<T> = std::result::Result<T, String>;

pub fn room_id(token: &str) -> Option<&str> {
    let mut parts = token.split('.');
    let (Some("m2"), Some(room), Some(member), Some(secret), None) = (
        parts.next(),
        parts.next(),
        parts.next(),
        parts.next(),
        parts.next(),
    ) else {
        return None;
    };
    (hex(room, 32) && hex(member, 32) && hex(secret, 64)).then_some(room)
}

fn hex(s: &str, len: usize) -> bool {
    s.len() == len
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn origin(s: &str) -> Result<String> {
    let url = Url::parse(s.trim()).map_err(|_| "Invalid relay address".to_owned())?;
    if url.scheme() != "https"
        || url.host_str().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
        || url.path() != "/"
    {
        return Err(
            "Use the relay's HTTPS origin, for example https://clip.example.com".to_owned(),
        );
    }
    Ok(url.origin().ascii_serialization())
}

fn normalize_relay_origin(input: &str) -> Result<String> {
    let trimmed = input.trim();
    if trimmed.is_empty() {
        return Err("Invalid relay address".to_owned());
    }
    let candidate = if trimmed.contains("://") {
        trimmed.to_owned()
    } else {
        format!("https://{trimmed}")
    };
    let mut url = Url::parse(&candidate).map_err(|_| "Invalid relay address".to_owned())?;
    match url.scheme() {
        "https" => {}
        "wss" => {
            url.set_scheme("https")
                .map_err(|_| "Invalid relay address".to_owned())?;
        }
        _ => {
            return Err(
                "Use the relay's HTTPS origin, for example https://clip.example.com".to_owned(),
            );
        }
    }
    if url.host_str().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
        || !matches!(url.path(), "" | "/" | "/ws" | "/v2/ws")
    {
        return Err(
            "Use the relay's HTTPS origin, for example https://clip.example.com".to_owned(),
        );
    }
    Ok(url.origin().ascii_serialization())
}

pub fn socket_url(server: &str) -> Option<String> {
    origin(&format!(
        "https://{}",
        server.strip_prefix("wss://")?.strip_suffix("/v2/ws")?
    ))
    .ok()
}

fn request(server: &str, bearer: Option<&str>, data: Value) -> Result<Value> {
    let http = ureq::AgentBuilder::new()
        .timeout(Duration::from_secs(10))
        .redirects(0)
        .build();
    let mut request = http.post(&format!("{}/v2/rooms", origin(server)?));
    if let Some(bearer) = bearer {
        request = request.set("Authorization", &format!("Bearer {bearer}"));
    }
    let response = match request.send_json(data) {
        Ok(response) => response,
        Err(ureq::Error::Status(401, _)) => return Err("Room membership no longer valid".into()),
        Err(ureq::Error::Status(422, _)) => return Err("Room operation unsupported".into()),
        Err(ureq::Error::Status(403, _)) => return Err("Room administrator required".into()),
        Err(ureq::Error::Status(409, _)) => {
            return Err("Invitation unavailable; request a new invitation".into())
        }
        Err(ureq::Error::Status(code, _)) => {
            return Err(format!("Room request failed (HTTP {code})"))
        }
        Err(_) => return Err("Unable to contact managed room server".into()),
    };
    serde_json::from_reader(response.into_reader().take(128 * 1024))
        .map_err(|_| "Invalid room response".to_owned())
}

fn active(config: &Config) -> Result<(String, &str, &str)> {
    let token = config
        .get("CLIPRELAY_TOKEN")
        .ok_or("No managed room configured")?;
    let room = room_id(token).ok_or("No managed room configured")?;
    let base = config
        .get("CLIPRELAY_SERVER")
        .and_then(|s| s.strip_prefix("wss://"))
        .and_then(|s| s.strip_suffix("/v2/ws"))
        .ok_or("Invalid managed room server")?;
    Ok((format!("https://{base}"), token, room))
}

fn parse_invite(raw: &str) -> Result<Invitation> {
    if raw.len() > 4096 {
        return Err("Invitation is too large".to_owned());
    }
    let encoded = raw
        .trim()
        .strip_prefix(INVITE_PREFIX)
        .ok_or("Invalid invitation")?;
    let decoded = URL_SAFE_NO_PAD
        .decode(encoded)
        .map_err(|_| "Invalid invitation")?;
    let mut invite: Invitation =
        serde_json::from_slice(&decoded).map_err(|_| "Invalid invitation")?;
    if invite.v != 2 || !hex(&invite.room, 32) || !hex(&invite.code, 64) || !hex(&invite.key, 64) {
        return Err("Invalid invitation".to_owned());
    }
    invite.server = origin(&invite.server)?;
    Ok(invite)
}

fn read_invite() -> Result<Invitation> {
    let mut input = String::new();
    let stdin = std::io::stdin();
    if stdin.is_terminal() {
        eprint!("请粘贴房间邀请链接 (cliprelay://join#...) 并按回车: ");
        let _ = std::io::stderr().flush();
        stdin
            .lock()
            .take(4097)
            .read_line(&mut input)
            .map_err(|e| e.to_string())?;
    } else {
        stdin
            .take(4097)
            .read_to_string(&mut input)
            .map_err(|e| e.to_string())?;
    }
    parse_invite(&input)
}

fn render_terminal_qr(uri: &str) -> Result<String> {
    let code = QrCode::new(uri.as_bytes()).map_err(|e| format!("Cannot render QR code: {e}"))?;
    Ok(code
        .render::<unicode::Dense1x2>()
        .dark_color(unicode::Dense1x2::Light)
        .light_color(unicode::Dense1x2::Dark)
        .quiet_zone(true)
        .build())
}

fn print_invitation(uri: &str, plain: bool) -> Result<()> {
    if plain {
        println!("{uri}");
        return Ok(());
    }
    let qr = render_terminal_qr(uri)?;
    println!("{qr}");
    println!("{uri}");
    eprintln!("仅可使用一次，10 分钟后失效。手机端可在「设置 → 房间与设备 → 扫码加入」直接扫描。");
    Ok(())
}

fn issue_invite(server: &str, token: &str, room: &str, key: &str, plain: bool) -> Result<()> {
    if !hex(key, 64) {
        return Err("Invalid room encryption key".to_owned());
    }
    let result = request(server, Some(token), json!({"op":"invite"}))?;
    let code = result["code"]
        .as_str()
        .filter(|s| hex(s, 64))
        .ok_or("Invalid invitation response")?;
    let invite = Invitation {
        v: 2,
        server: server.to_owned(),
        room: room.to_owned(),
        code: code.to_owned(),
        key: key.to_owned(),
    };
    let uri = format!(
        "{INVITE_PREFIX}{}",
        URL_SAFE_NO_PAD.encode(serde_json::to_vec(&invite).map_err(|e| e.to_string())?)
    );
    print_invitation(&uri, plain)
}

fn resolve_create_args(
    first: String,
    second: Option<String>,
    server: Option<String>,
    config: &Config,
) -> Result<(String, String)> {
    let (raw_server, name) = match (server, second) {
        (Some(srv), None) => (srv, first),
        (Some(_), Some(_)) => {
            return Err(
                "Specify relay URL either with --server or as the first argument, not both"
                    .to_owned(),
            );
        }
        (None, Some(name)) => (first, name),
        (None, None) => {
            let configured = config
                .get("CLIPRELAY_SERVER")
                .filter(|s| !s.trim().is_empty())
                .cloned()
                .ok_or(
                    "No relay server configured; pass --server https://clip.example.com".to_owned(),
                )?;
            (configured, first)
        }
    };
    let name = name.trim().to_owned();
    if name.is_empty() {
        return Err("Room name cannot be empty".to_owned());
    }
    Ok((normalize_relay_origin(&raw_server)?, name))
}

fn resolve_kick_target(info: &Value, target: &str) -> Result<(String, String)> {
    let needle = target.trim();
    if needle.is_empty() {
        return Err("Specify a member ID or device name".to_owned());
    }
    let self_id = info["self"].as_str().unwrap_or("");
    let members = info["members"]
        .as_array()
        .ok_or("Invalid room response")?
        .iter()
        .filter_map(|m| {
            let id = m["id"].as_str()?;
            let device = m["device"].as_str().unwrap_or("-");
            (id != self_id).then_some((id.to_owned(), device.to_owned()))
        })
        .collect::<Vec<_>>();

    if let Some(hit) = members.iter().find(|(id, _)| id == needle) {
        return Ok(hit.clone());
    }
    let by_prefix: Vec<_> = members
        .iter()
        .filter(|(id, _)| id.starts_with(needle))
        .cloned()
        .collect();
    if by_prefix.len() == 1 {
        return Ok(by_prefix[0].clone());
    }
    let by_name: Vec<_> = members
        .iter()
        .filter(|(_, device)| device == needle)
        .cloned()
        .collect();
    if by_name.len() == 1 {
        return Ok(by_name[0].clone());
    }
    let by_name_ci: Vec<_> = members
        .iter()
        .filter(|(_, device)| device.eq_ignore_ascii_case(needle))
        .cloned()
        .collect();
    if by_name_ci.len() == 1 {
        return Ok(by_name_ci[0].clone());
    }
    let ambiguous = if by_prefix.len() > 1 {
        by_prefix
    } else if by_name.len() > 1 {
        by_name
    } else if by_name_ci.len() > 1 {
        by_name_ci
    } else {
        return Err(format!("No matching member found for '{needle}'"));
    };
    let choices = ambiguous
        .iter()
        .map(|(id, device)| format!("{device} ({id})"))
        .collect::<Vec<_>>()
        .join(", ");
    Err(format!(
        "Multiple members match '{needle}': {choices}. Use the full member ID."
    ))
}

fn random_secret() -> String {
    format!("{}{}", random_id(), random_id())
}

fn write(config: &[(&str, String)]) -> Result<()> {
    let updates = config
        .iter()
        .map(|(key, value)| (key.to_string(), value.clone()))
        .collect::<Vec<_>>();
    envfile::set_pairs(&envfile::env_path(), &updates).map_err(|err| err.to_string())?;
    Ok(())
}

fn activate(server: &str, token: String, key: String) -> Result<()> {
    write(&[
        (
            "CLIPRELAY_SERVER",
            format!("wss://{}/v2/ws", server.trim_start_matches("https://")),
        ),
        ("CLIPRELAY_TOKEN", token),
        ("CLIPRELAY_PASSPHRASE", key),
    ])?;
    client::reload_managed_config()
}

pub fn run(command: RoomCommand) -> Result<()> {
    let path = envfile::env_path();
    let changes_config = matches!(
        &command,
        RoomCommand::Create { .. }
            | RoomCommand::Join
            | RoomCommand::Leave
            | RoomCommand::Dissolve { .. }
    );
    let _lock = changes_config
        .then(|| envfile::lock_updates(&path))
        .transpose()
        .map_err(|e| e.to_string())?;
    let config: Config = match envfile::read_pairs(&path) {
        Ok(values) => values.into_iter().collect(),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Config::new(),
        Err(error) => return Err(error.to_string()),
    };
    let device = config
        .get("CLIPRELAY_DEVICE")
        .filter(|s| !s.is_empty())
        .cloned()
        .unwrap_or_else(crate::default_device_name);

    match command {
        RoomCommand::Transfer { action } => {
            return transfer::run(action, &config, &device).map_err(|e| e.to_string())
        }
        RoomCommand::Create {
            first,
            second,
            server,
            invite,
        } => {
            ensure_can_switch(&config, None)?;
            let (server, name) = resolve_create_args(first, second, server, &config)?;
            let room = random_id();
            let member = random_id();
            let secret = random_secret();
            let token = format!("m2.{room}.{member}.{secret}");
            let key = random_secret();
            request(
                &server,
                None,
                json!({"op":"create","room":room,"member":member,"secret":secret,"name":name,"device":device}),
            )?;
            activate(&server, token.clone(), key.clone())?;
            println!("Managed room created");
            if invite {
                issue_invite(&server, &token, &room, &key, false)?;
            }
        }
        RoomCommand::Join => {
            let invite = read_invite()?;
            if !ensure_can_switch(&config, Some((&invite.server, &invite.room)))? {
                println!("This device is already in the room");
                return Ok(());
            }
            let seed = match config
                .get("CLIPRELAY_INSTALLATION_SECRET")
                .filter(|s| hex(s, 64))
            {
                Some(seed) => seed.clone(),
                None => {
                    let seed = random_secret();
                    write(&[("CLIPRELAY_INSTALLATION_SECRET", seed.clone())])?;
                    seed
                }
            };
            let scope = format!("{seed}:{}:{}", invite.server, invite.room);
            let member = token_salt(&format!("id:{scope}"))[..32].to_owned();
            let secret = token_salt(&format!("credential:{scope}:{}", invite.code));
            request(
                &invite.server,
                None,
                json!({"op":"join","room":invite.room,"member":member,
                "secret":secret,"code":invite.code,"device":device}),
            )?;
            activate(
                &invite.server,
                format!("m2.{}.{member}.{secret}", invite.room),
                invite.key,
            )?;
            println!("Joined managed room");
        }
        RoomCommand::Info { json } => {
            let (server, token, _) = active(&config)?;
            let info = request(&server, Some(token), json!({"op":"info"}))?;
            if json {
                println!("{info}");
            } else {
                println!("{}", info["name"].as_str().unwrap_or("Room"));
                if let Some(members) = info["members"].as_array() {
                    for member in members {
                        println!(
                            "{}  {}  {}  {}",
                            member["id"].as_str().unwrap_or("-"),
                            member["device"].as_str().unwrap_or("-"),
                            if member["admin"] == true {
                                "admin"
                            } else {
                                "member"
                            },
                            if member["online"] == true {
                                "online"
                            } else {
                                "offline"
                            }
                        );
                    }
                }
            }
        }
        RoomCommand::Invite { plain } => {
            let (server, token, room) = active(&config)?;
            let key = config
                .get("CLIPRELAY_PASSPHRASE")
                .ok_or("Invalid room encryption key")?;
            issue_invite(&server, token, room, key, plain)?;
        }
        RoomCommand::Kick { member } => {
            let (server, token, _) = active(&config)?;
            let trimmed = member.trim();
            let (target_id, target_label) = if hex(trimmed, 32) {
                (trimmed.to_owned(), trimmed.to_owned())
            } else {
                let info = request(&server, Some(token), json!({"op":"info"}))?;
                let (id, device) = resolve_kick_target(&info, trimmed)?;
                (id.clone(), format!("{device} ({id})"))
            };
            request(
                &server,
                Some(token),
                json!({"op":"kick","member":target_id}),
            )?;
            println!("Member removed: {target_label}");
        }
        RoomCommand::Leave | RoomCommand::Dissolve { .. } => {
            let (server, token, room) = active(&config)?;
            let dissolve = if let RoomCommand::Dissolve { confirm } = command {
                if confirm != room {
                    return Err("Room changed; refresh before dissolving".into());
                }
                true
            } else {
                false
            };
            let op = if dissolve { "dissolve" } else { "leave" };
            if let Err(error) = request(&server, Some(token), json!({"op":op})) {
                if dissolve || error != "Room membership no longer valid" {
                    return Err(error);
                }
            }
            write(&[
                ("CLIPRELAY_TOKEN", String::new()),
                ("CLIPRELAY_PASSPHRASE", String::new()),
            ])?;
            println!(
                "{}",
                if dissolve {
                    "Room dissolved"
                } else {
                    "Left managed room"
                }
            );
        }
    }
    Ok(())
}

fn ensure_can_switch(config: &Config, target: Option<(&str, &str)>) -> Result<bool> {
    if let Ok((server, token, room)) = active(config) {
        match request(&server, Some(token), json!({"op":"info"})) {
            Ok(_) if target == Some((server.as_str(), room)) => return Ok(false),
            Ok(_) => return Err("Leave your current managed room before switching".into()),
            Err(error) if error == "Room membership no longer valid" => {}
            Err(error) => return Err(error),
        }
    }
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_relay_origins_and_rejects_insecure_or_arbitrary_paths() {
        assert_eq!(
            normalize_relay_origin("clip.example.com").unwrap(),
            "https://clip.example.com"
        );
        assert_eq!(
            normalize_relay_origin("https://clip.example.com/").unwrap(),
            "https://clip.example.com"
        );
        assert_eq!(
            normalize_relay_origin("wss://clip.example.com/ws").unwrap(),
            "https://clip.example.com"
        );
        assert_eq!(
            normalize_relay_origin("wss://clip.example.com:8443/v2/ws").unwrap(),
            "https://clip.example.com:8443"
        );
        assert!(normalize_relay_origin("http://clip.example.com").is_err());
        assert!(normalize_relay_origin("ws://clip.example.com/ws").is_err());
        assert!(normalize_relay_origin("https://clip.example.com/other").is_err());
        assert!(normalize_relay_origin("https://user@clip.example.com").is_err());
    }

    #[test]
    fn resolves_create_args_from_configured_or_explicit_server() {
        let mut cfg = Config::new();
        cfg.insert(
            "CLIPRELAY_SERVER".to_owned(),
            "wss://clip.example.com/ws".to_owned(),
        );
        let (srv, name) = resolve_create_args("Family".into(), None, None, &cfg).unwrap();
        assert_eq!(srv, "https://clip.example.com");
        assert_eq!(name, "Family");

        let (srv, name) = resolve_create_args(
            "https://other.example.com".into(),
            Some("Work".into()),
            None,
            &cfg,
        )
        .unwrap();
        assert_eq!(srv, "https://other.example.com");
        assert_eq!(name, "Work");

        let (srv, name) = resolve_create_args(
            "Lab".into(),
            None,
            Some("lab.example.com".into()),
            &Config::new(),
        )
        .unwrap();
        assert_eq!(srv, "https://lab.example.com");
        assert_eq!(name, "Lab");
    }

    #[test]
    fn renders_terminal_qr_and_parses_invite() {
        let invite = Invitation {
            v: 2,
            server: "https://clip.example.com".to_owned(),
            room: "a".repeat(32),
            code: "b".repeat(64),
            key: "c".repeat(64),
        };
        let uri = format!(
            "{INVITE_PREFIX}{}",
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(&invite).unwrap())
        );

        let terminal_qr = render_terminal_qr(&uri).unwrap();
        assert!(terminal_qr.lines().count() > 10);
        let parsed = parse_invite(&format!("  {uri}\n")).unwrap();
        assert_eq!(parsed.room, "a".repeat(32));
        assert_eq!(parsed.server, "https://clip.example.com");
    }

    #[test]
    fn resolves_kick_target_by_device_name_or_prefix() {
        let info = json!({
            "self": "00000000000000000000000000000001",
            "members": [
                {"id": "00000000000000000000000000000001", "device": "macbook"},
                {"id": "aaaa0000000000000000000000000002", "device": "vivo"},
                {"id": "bbbb0000000000000000000000000003", "device": "ipad"},
                {"id": "bbcc0000000000000000000000000004", "device": "tablet"}
            ]
        });
        assert_eq!(
            resolve_kick_target(&info, "vivo").unwrap().0,
            "aaaa0000000000000000000000000002"
        );
        assert_eq!(
            resolve_kick_target(&info, "aaaa").unwrap().0,
            "aaaa0000000000000000000000000002"
        );
        assert!(resolve_kick_target(&info, "bb").is_err());
        assert!(resolve_kick_target(&info, "macbook").is_err());
    }
}

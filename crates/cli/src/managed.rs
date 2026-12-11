use crate::{client, envfile};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use clap::Subcommand;
use cliprelay_protocol::{random_id, token_salt};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{collections::HashMap, io::Read, time::Duration};
use url::Url;

const INVITE_PREFIX: &str = "cliprelay://join#";

#[derive(Subcommand, Debug, Clone)]
pub enum RoomCommand {
    /// Create a managed room on an HTTPS relay
    Create { server: String, name: String },
    /// Read a room invitation from standard input
    Join,
    /// List room members and online presence
    Info {
        #[arg(long)]
        json: bool,
    },
    /// Generate a single-use invitation
    Invite,
    /// Revoke a member (use the ID listed by room info)
    Kick { member: String },
    /// Leave the managed room and clear local pairing
    Leave,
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

fn read_invite() -> Result<Invitation> {
    let mut input = String::new();
    std::io::stdin()
        .take(4097)
        .read_to_string(&mut input)
        .map_err(|e| e.to_string())?;
    if input.len() > 4096 {
        return Err("Invitation is too large".to_owned());
    }
    let encoded = input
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
        RoomCommand::Create { .. } | RoomCommand::Join | RoomCommand::Leave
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
        RoomCommand::Create { server, name } => {
            ensure_can_switch(&config, None)?;
            let server = origin(&server)?;
            let room = random_id();
            let member = random_id();
            let secret = random_secret();
            request(
                &server,
                None,
                json!({"op":"create","room":room,"member":member,"secret":secret,"name":name,"device":device}),
            )?;
            activate(
                &server,
                format!("m2.{room}.{member}.{secret}"),
                random_secret(),
            )?;
            println!("Managed room created");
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
        RoomCommand::Invite => {
            let (server, token, room) = active(&config)?;
            let key = config
                .get("CLIPRELAY_PASSPHRASE")
                .filter(|s| hex(s, 64))
                .ok_or("Invalid room encryption key")?;
            let result = request(&server, Some(token), json!({"op":"invite"}))?;
            let code = result["code"]
                .as_str()
                .filter(|s| hex(s, 64))
                .ok_or("Invalid invitation response")?;
            let invite = Invitation {
                v: 2,
                server,
                room: room.into(),
                code: code.into(),
                key: key.clone(),
            };
            println!(
                "{INVITE_PREFIX}{}",
                URL_SAFE_NO_PAD.encode(serde_json::to_vec(&invite).map_err(|e| e.to_string())?)
            );
        }
        RoomCommand::Kick { member } => {
            let (server, token, _) = active(&config)?;
            request(&server, Some(token), json!({"op":"kick","member":member}))?;
            println!("Member removed");
        }
        RoomCommand::Leave => {
            let (server, token, _) = active(&config)?;
            if let Err(error) = request(&server, Some(token), json!({"op":"leave"})) {
                if error != "Room membership no longer valid" {
                    return Err(error);
                }
            }
            write(&[
                ("CLIPRELAY_TOKEN", String::new()),
                ("CLIPRELAY_PASSPHRASE", String::new()),
            ])?;
            println!("Left managed room");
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

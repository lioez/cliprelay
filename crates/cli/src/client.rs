//! Stable CLI surface used by the menu-bar app.
//!
//! Every subcommand talks to the running agent over 127.0.0.1 using the
//! discovery file, except restart (launchctl) and the persistence half of
//! config set (env file).

use std::{
    io::{Read, Write},
    net::{SocketAddr, TcpStream},
    time::Duration,
};

use clap::Subcommand;
use serde_json::{json, Map, Value};

use crate::{control, envfile, http1};

/// Text printed on stderr when the agent is not reachable.
pub const NOT_RUNNING: &str = "agent not running";

#[derive(Subcommand, Debug, Clone)]
pub enum Command {
    /// Show agent state
    Status {
        /// Print one JSON object
        #[arg(long)]
        json: bool,
    },
    /// Stop syncing, keep the connection open
    Pause,
    /// Resume syncing
    Resume,
    /// Show recent sync events
    History {
        /// Print one JSON array
        #[arg(long)]
        json: bool,
        /// How many events to show (max 50)
        #[arg(long, default_value_t = 20)]
        limit: usize,
    },
    /// Show or change configuration
    Config {
        #[command(subcommand)]
        cmd: ConfigCmd,
    },
    /// Create, join or manage a v2 room
    Room {
        #[command(subcommand)]
        cmd: crate::managed::RoomCommand,
    },
    /// Read local or current-room fault records as JSON
    Diagnostics {
        #[arg(long)]
        remote: bool,
    },
    /// Restart the launchd agent
    Restart,
}

#[derive(Subcommand, Debug, Clone)]
pub enum ConfigCmd {
    /// Show the live config
    Show {
        /// Print one JSON object
        #[arg(long)]
        json: bool,
    },
    /// Change config and persist it to ~/.config/cliprelay/env
    Set {
        #[arg(long)]
        device: Option<String>,
        #[arg(long)]
        images: Option<OnOff>,
        #[arg(long = "max-bytes")]
        max_bytes: Option<usize>,
    },
}

#[derive(clap::ValueEnum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum OnOff {
    On,
    Off,
}

impl OnOff {
    fn as_bool(self) -> bool {
        self == OnOff::On
    }

    fn as_str(self) -> &'static str {
        match self {
            OnOff::On => "on",
            OnOff::Off => "off",
        }
    }
}

enum Failure {
    NotRunning,
    Other(String),
}

impl Failure {
    fn exit_code(&self) -> i32 {
        match self {
            Failure::NotRunning => 2,
            Failure::Other(_) => 1,
        }
    }

    fn message(&self) -> String {
        match self {
            Failure::NotRunning => NOT_RUNNING.to_string(),
            Failure::Other(message) => message.clone(),
        }
    }
}

fn io_failure(error: std::io::Error) -> Failure {
    Failure::Other(format!("agent request failed: {error}"))
}

struct Agent {
    port: u16,
    token: String,
}

impl Agent {
    fn discover() -> Result<Self, Failure> {
        let info = control::read_agent_json_at(&control::agent_json_path())
            .map_err(|_| Failure::NotRunning)?;
        Ok(Self {
            port: info.port,
            token: info.token,
        })
    }

    fn call(&self, method: &str, path: &str, body: Option<&str>) -> Result<Value, Failure> {
        let addr = SocketAddr::from(([127, 0, 0, 1], self.port));
        let mut stream = TcpStream::connect_timeout(&addr, Duration::from_millis(800))
            .map_err(|_| Failure::NotRunning)?;
        stream.set_read_timeout(Some(Duration::from_secs(3))).ok();
        stream.set_write_timeout(Some(Duration::from_secs(3))).ok();

        let request = http1::client_request(method, path, self.port, &self.token, body);
        stream.write_all(&request).map_err(io_failure)?;
        stream.flush().map_err(io_failure)?;

        let mut raw = Vec::new();
        stream.read_to_end(&mut raw).map_err(io_failure)?;
        let (status, payload) = http1::parse_response(&raw)
            .map_err(|e| Failure::Other(format!("malformed response from agent: {e}")))?;
        let value: Value = if payload.is_empty() {
            Value::Null
        } else {
            serde_json::from_slice(&payload)
                .map_err(|e| Failure::Other(format!("bad JSON from agent: {e}")))?
        };

        if status == 401 {
            return Err(Failure::Other(
                "agent rejected the token (stale agent.json? try 'cliprelay restart')".to_string(),
            ));
        }
        if !(200..300).contains(&status) {
            let detail = value
                .get("error")
                .and_then(Value::as_str)
                .unwrap_or("request failed");
            return Err(Failure::Other(format!("agent returned {status}: {detail}")));
        }
        Ok(value)
    }
}

pub fn run(cmd: Command) -> i32 {
    let result = match cmd {
        Command::Status { json } => status(json),
        Command::Pause => pause(),
        Command::Resume => resume(),
        Command::History { json, limit } => history(json, limit),
        Command::Config { cmd } => match cmd {
            ConfigCmd::Show { json } => config_show(json),
            ConfigCmd::Set {
                device,
                images,
                max_bytes,
            } => config_set(device, images, max_bytes),
        },
        Command::Room { cmd } => crate::managed::run(cmd).map_err(Failure::Other),
        Command::Diagnostics { remote } => {
            let value = if remote {
                crate::diagnostics::remote().map_err(Failure::Other)
            } else {
                Ok(crate::diagnostics::local())
            };
            value.map(|events| println!("{}", crate::diagnostics::describe(events, remote)))
        }
        Command::Restart => restart(),
    };
    match result {
        Ok(()) => 0,
        Err(failure) => {
            eprintln!("{}", failure.message());
            failure.exit_code()
        }
    }
}

fn status(json: bool) -> Result<(), Failure> {
    let view = Agent::discover()?.call("GET", "/state", None)?;
    if json {
        println!("{}", view);
        return Ok(());
    }
    let now = control::now_ms();
    println!("state: {}", text(&view, "state"));
    println!(
        "device: {} · {}",
        text(&view, "device"),
        text(&view, "server")
    );
    let connected = match view.get("connected_since").and_then(Value::as_i64) {
        Some(ms) => format!("connected {}", fmt_duration(now - ms)),
        None => "connected -".to_string(),
    };
    let synced = match view.get("last_sync_ms").and_then(Value::as_i64) {
        Some(ms) => format!("last sync {}", fmt_ago(now - ms)),
        None => "last sync -".to_string(),
    };
    println!(
        "{connected} · {synced} · pending {} · v{}",
        view.get("pending").and_then(Value::as_u64).unwrap_or(0),
        text(&view, "version")
    );
    Ok(())
}

fn pause() -> Result<(), Failure> {
    let response = Agent::discover()?.call("POST", "/pause", None)?;
    println!("{}", text(&response, "state"));
    Ok(())
}

fn resume() -> Result<(), Failure> {
    let response = Agent::discover()?.call("POST", "/resume", None)?;
    println!("resumed ({})", text(&response, "state"));
    Ok(())
}

fn history(json: bool, limit: usize) -> Result<(), Failure> {
    let limit = limit.clamp(1, control::HISTORY_CAP);
    let response = Agent::discover()?.call("GET", &format!("/history?limit={limit}"), None)?;
    let events: Vec<Value> = response
        .get("events")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();

    if json {
        println!(
            "{}",
            serde_json::to_string(&events).unwrap_or_else(|_| "[]".to_string())
        );
        return Ok(());
    }
    if events.is_empty() {
        println!("no events yet");
        return Ok(());
    }

    let now = control::now_ms();
    for event in events {
        let ts = event.get("ts").and_then(Value::as_i64).unwrap_or(0);
        let bytes = event.get("bytes").and_then(Value::as_u64).unwrap_or(0);
        let device = event
            .get("device")
            .and_then(Value::as_str)
            .map(|device| format!(" ({device})"))
            .unwrap_or_default();
        let error = event
            .get("error")
            .and_then(Value::as_str)
            .map(|error| format!("  error: {error}"))
            .unwrap_or_default();
        println!(
            "{:<8} {:<4} {:<6} {:>8}  {}{}{}",
            fmt_ago(now - ts),
            text(&event, "dir"),
            text(&event, "kind"),
            fmt_bytes(bytes),
            text(&event, "preview"),
            device,
            error
        );
    }
    Ok(())
}

fn config_show(json: bool) -> Result<(), Failure> {
    let config = Agent::discover()?.call("GET", "/config", None)?;
    if json {
        println!("{}", config);
        return Ok(());
    }
    println!("device: {}", text(&config, "device"));
    println!(
        "images: {}",
        if config
            .get("images")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        {
            "on"
        } else {
            "off"
        }
    );
    println!(
        "max_bytes: {}",
        config.get("max_bytes").and_then(Value::as_u64).unwrap_or(0)
    );
    println!(
        "interval_ms: {}",
        config
            .get("interval_ms")
            .and_then(Value::as_u64)
            .unwrap_or(0)
    );
    println!("server: {}", text(&config, "server"));
    Ok(())
}

fn config_set(
    device: Option<String>,
    images: Option<OnOff>,
    max_bytes: Option<usize>,
) -> Result<(), Failure> {
    if device.is_none() && images.is_none() && max_bytes.is_none() {
        return Err(Failure::Other(
            "config set needs at least one of --device, --images, --max-bytes".to_string(),
        ));
    }

    let mut patch = Map::new();
    let mut updates: Vec<(String, String)> = Vec::new();
    if let Some(device) = &device {
        patch.insert("device".to_string(), json!(device));
        updates.push(("CLIPRELAY_DEVICE".to_string(), device.clone()));
    }
    if let Some(images) = images {
        patch.insert("images".to_string(), json!(images.as_bool()));
        updates.push(("CLIPRELAY_IMAGES".to_string(), images.as_str().to_string()));
    }
    if let Some(max_bytes) = max_bytes {
        patch.insert("max_bytes".to_string(), json!(max_bytes));
        updates.push(("CLIPRELAY_MAX_BYTES".to_string(), max_bytes.to_string()));
    }

    let agent = Agent::discover()?;
    let path = envfile::env_path();
    let _lock = envfile::lock_updates(&path).map_err(|e| Failure::Other(e.to_string()))?;
    let live = agent.call("PATCH", "/config", Some(&Value::Object(patch).to_string()))?;

    envfile::set_pairs(&path, &updates).map_err(|e| {
        Failure::Other(format!(
            "live settings applied, persistence failed for {}: {e}",
            path.display()
        ))
    })?;

    println!(
        "agent now: device={} images={} max_bytes={}",
        text(&live, "device"),
        if live.get("images").and_then(Value::as_bool).unwrap_or(false) {
            "on"
        } else {
            "off"
        },
        live.get("max_bytes").and_then(Value::as_u64).unwrap_or(0)
    );
    println!("saved {}", path.display());
    println!("run 'cliprelay restart' so the agent picks this up on next start");
    Ok(())
}

pub(crate) fn reload_managed_config() -> Result<(), String> {
    if Agent::discover().is_err() {
        return Ok(());
    }
    if cfg!(target_os = "macos") {
        restart().map_err(|e| format!("room configuration saved; {}", e.message()))
    } else {
        pause().map_err(|e| format!("room configuration saved; {}", e.message()))?;
        eprintln!("Room configuration saved. Restart the clipboard agent to apply it.");
        Ok(())
    }
}

fn restart() -> Result<(), Failure> {
    let uid = current_uid().ok_or_else(|| {
        Failure::Other(
            "cannot determine uid; restart manually: launchctl kickstart -k gui/$(id -u)/com.cliprelay.agent"
                .to_string(),
        )
    })?;
    let target = format!("gui/{uid}/com.cliprelay.agent");
    match std::process::Command::new("launchctl")
        .args(["kickstart", "-k", &target])
        .output()
    {
        Ok(output) if output.status.success() => {
            println!("restarted {target}");
            Ok(())
        }
        Ok(output) => {
            let stderr = String::from_utf8_lossy(&output.stderr);
            Err(Failure::Other(format!(
                "launchctl kickstart failed: {}\nrestart manually: launchctl kickstart -k {target}",
                stderr.trim()
            )))
        }
        Err(e) => Err(Failure::Other(format!(
            "cannot run launchctl: {e}\nrestart manually: launchctl kickstart -k gui/$(id -u)/com.cliprelay.agent"
        ))),
    }
}

fn current_uid() -> Option<u32> {
    let output = std::process::Command::new("id").arg("-u").output().ok()?;
    if !output.status.success() {
        return None;
    }
    String::from_utf8_lossy(&output.stdout).trim().parse().ok()
}

fn text<'a>(value: &'a Value, key: &str) -> &'a str {
    value.get(key).and_then(Value::as_str).unwrap_or("-")
}

fn fmt_duration(ms: i64) -> String {
    let seconds = ms.max(0) / 1000;
    match seconds {
        0..=59 => format!("{seconds}s"),
        60..=3599 => format!("{}m", seconds / 60),
        3600..=86399 => format!("{}h{}m", seconds / 3600, (seconds % 3600) / 60),
        _ => format!("{}d", seconds / 86400),
    }
}

fn fmt_ago(ms: i64) -> String {
    let seconds = ms.max(0) / 1000;
    if seconds == 0 {
        "now".to_string()
    } else {
        format!("{} ago", fmt_duration(ms))
    }
}

fn fmt_bytes(bytes: u64) -> String {
    const K: f64 = 1024.0;
    let size = bytes as f64;
    if size < K {
        format!("{bytes}B")
    } else if size < K * K {
        format!("{:.1}KB", size / K)
    } else {
        format!("{:.1}MB", size / (K * K))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn durations_and_sizes_stay_short() {
        assert_eq!(fmt_duration(0), "0s");
        assert_eq!(fmt_duration(12_400), "12s");
        assert_eq!(fmt_duration(90_000), "1m");
        assert_eq!(fmt_duration(3_930_000), "1h5m");
        assert_eq!(fmt_ago(0), "now");
        assert_eq!(fmt_ago(2_000), "2s ago");
        assert_eq!(fmt_bytes(512), "512B");
        assert_eq!(fmt_bytes(2048), "2.0KB");
        assert_eq!(fmt_bytes(3 * 1024 * 1024), "3.0MB");
    }

    #[test]
    fn missing_discovery_file_means_not_running() {
        // Control the whole HOME so the test never touches the real state dir.
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let home =
            std::env::temp_dir().join(format!("cliprelay-client-{}-{nanos}", std::process::id()));
        std::fs::create_dir_all(&home).expect("home");
        let home_variable = if cfg!(windows) { "USERPROFILE" } else { "HOME" };
        let previous = std::env::var_os(home_variable);
        std::env::set_var(home_variable, &home);
        let discovered = Agent::discover();
        match previous {
            Some(home) => std::env::set_var(home_variable, home),
            None => std::env::remove_var(home_variable),
        }
        assert!(matches!(discovered, Err(Failure::NotRunning)));
        assert_eq!(Failure::NotRunning.exit_code(), 2);
        assert_eq!(Failure::NotRunning.message(), NOT_RUNNING);
        std::fs::remove_dir_all(&home).ok();
    }
}

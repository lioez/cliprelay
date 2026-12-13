//! Local fault journal. Events contain codes and numeric fields, never formatted messages.

use std::{
    fs::{self, OpenOptions},
    io::{self, Write},
    path::{Path, PathBuf},
    sync::{Mutex, Once},
    time::{SystemTime, UNIX_EPOCH},
};
use tracing::{
    field::{Field, Visit},
    Event, Level, Subscriber,
};
use tracing_subscriber::layer::{Context, Layer};

const LIMIT: u64 = 256 * 1024;

pub struct Journal {
    dir: Option<PathBuf>,
    writing: Mutex<()>,
    report_failure: Once,
    route: Option<String>,
}

impl Journal {
    pub fn with_route(mut self, route: Option<String>) -> Self {
        self.route = route;
        self
    }

    pub fn new(dir: Option<PathBuf>) -> Self {
        Self {
            dir,
            writing: Mutex::new(()),
            report_failure: Once::new(),
            route: None,
        }
    }
}

pub fn state_dir(component: &str) -> Option<PathBuf> {
    std::env::var_os("XDG_STATE_HOME")
        .filter(|value| !value.is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            std::env::var_os(if cfg!(windows) { "USERPROFILE" } else { "HOME" })
                .filter(|value| !value.is_empty())
                .map(|value| PathBuf::from(value).join(".local/state"))
        })
        .map(|path| path.join(component).join("diagnostics"))
}

pub fn install_panic_hook() {
    let previous = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |context| {
        tracing::error!(fault = "uncaught_panic", "uncaught panic");
        previous(context);
    }));
}

#[derive(Default)]
struct Fields {
    code: Option<String>,
    http_status: Option<u64>,
}

impl Visit for Fields {
    fn record_str(&mut self, field: &Field, value: &str) {
        if field.name() == "fault"
            && !value.is_empty()
            && value.len() <= 64
            && value
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
        {
            self.code = Some(value.to_owned());
        }
    }

    fn record_u64(&mut self, field: &Field, value: u64) {
        if field.name() == "http_status" && (100..=599).contains(&value) {
            self.http_status = Some(value);
        }
    }

    fn record_debug(&mut self, _: &Field, _: &dyn std::fmt::Debug) {}
}

impl<S: Subscriber> Layer<S> for Journal {
    fn on_event(&self, event: &Event<'_>, _: Context<'_, S>) {
        let Some(dir) = &self.dir else { return };
        let metadata = event.metadata();
        if !matches!(*metadata.level(), Level::WARN | Level::ERROR)
            || !metadata.target().starts_with("cliprelay")
        {
            return;
        }

        let mut fields = Fields::default();
        event.record(&mut fields);
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default();
        let source = metadata
            .file()
            .and_then(|value| Path::new(value).file_name())
            .and_then(|value| value.to_str())
            .unwrap_or("unknown");
        let mut row = serde_json::json!({
            "time_ms": now.as_millis() as u64,
            "version": env!("CARGO_PKG_VERSION"),
            "level": metadata.level().as_str(),
            "component": metadata.target(),
            "file": source,
            "line": metadata.line(),
            "fault": fields.code.as_deref().unwrap_or("reported_warning"),
            "http_status": fields.http_status,
        });
        if let Some(route) = &self.route {
            row["_route"] = serde_json::Value::String(route.clone());
        }
        // If a panic occurs while writing, its panic hook must not wait on this lock.
        let guard = if std::thread::panicking() {
            self.writing.try_lock().ok()
        } else {
            self.writing.lock().ok()
        };
        let Some(_guard) = guard else {
            return;
        };
        let line = format!("{row}\n");
        if append(dir, line.as_bytes(), LIMIT).is_err() {
            self.report_failure
                .call_once(|| eprintln!("ClipRelay: cannot write local diagnostics journal"));
        }
    }
}

fn append(dir: &Path, line: &[u8], limit: u64) -> io::Result<()> {
    append_named(dir, "faults.jsonl", "faults.previous.jsonl", line, limit)
}

fn append_named(
    dir: &Path,
    current: &str,
    previous: &str,
    line: &[u8],
    limit: u64,
) -> io::Result<()> {
    let mut builder = fs::DirBuilder::new();
    builder.recursive(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder.create(dir)?;
    let path = dir.join(current);
    let rotated = dir.join(previous);
    if path
        .metadata()
        .is_ok_and(|meta| meta.len() + line.len() as u64 > limit)
    {
        match fs::remove_file(&rotated) {
            Ok(()) => {}
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(error),
        }
        fs::rename(&path, &rotated)?;
    }
    let mut options = OpenOptions::new();
    options.create(true).append(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    options.open(path)?.write_all(line)
}

pub fn read(dir: &Path, current: &str, previous: &str, limit: usize) -> Vec<serde_json::Value> {
    let mut result = std::collections::VecDeque::new();
    for name in [previous, current] {
        let Ok(text) = fs::read_to_string(dir.join(name)) else {
            continue;
        };
        for line in text.lines() {
            if let Ok(value) = serde_json::from_str(line) {
                result.push_back(value);
                if result.len() > limit {
                    result.pop_front();
                }
            }
        }
    }
    result.into()
}

pub fn directory(component: &str) -> Option<PathBuf> {
    std::env::var_os("CLIPRELAY_DIAGNOSTICS_DIR")
        .filter(|value| !value.is_empty())
        .map(Into::into)
        .or_else(|| state_dir(component))
}

pub fn record_remote(dir: &Path, value: &serde_json::Value) -> io::Result<()> {
    // The relay calls this under its single ingest lock after validating and
    // projecting the event onto the public diagnostics schema.
    append_named(
        dir,
        "reported.jsonl",
        "reported.previous.jsonl",
        format!("{value}\n").as_bytes(),
        LIMIT,
    )
}

fn allowed_remote_fault(fault: &str) -> bool {
    matches!(
        fault,
        "reported_warning"
            | "uncaught_panic"
            | "incomplete_configuration"
            | "runtime_start_failed"
            | "relay_closed"
            | "membership_revoked"
            | "relay_connect_failed"
            | "payload_too_large"
            | "encrypt_failed"
            | "sealed_payload_too_large"
            | "decrypt_failed"
            | "relay_rejected_frame"
            | "clipboard_unavailable"
            | "clipboard_write_failed"
            | "clipboard_read_failed"
            | "overlay_failed"
            | "service_start_failed"
            | "room_request_failed"
            | "notification_permission_denied"
            | "camera_permission_denied"
            | "invalid_clipboard_frame"
            | "cli_request_failed"
            | "cli_response_invalid"
            | "launch_at_login_failed"
    )
}

pub fn project_remote(event: &serde_json::Value) -> Option<serde_json::Value> {
    let fault = event.get("fault")?.as_str()?;
    let component = match event.get("component")?.as_str()? {
        "android" => "android",
        "macos_menubar" => "macos_menubar",
        "desktop" => "desktop",
        name if name == "cliprelay" || name.starts_with("cliprelay::") => "desktop",
        _ => return None,
    };
    if !allowed_remote_fault(fault) {
        return None;
    }
    let level = event.get("level")?.as_str()?;
    if !matches!(level, "WARN" | "ERROR") {
        return None;
    }
    let version = event.get("version")?.as_str()?;
    let parts = version.split('.').collect::<Vec<_>>();
    if parts.len() != 3
        || parts.iter().any(|part| {
            part.is_empty() || part.len() > 4 || !part.bytes().all(|b| b.is_ascii_digit())
        })
    {
        return None;
    }
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .ok()?
        .as_millis() as u64;
    let time = event.get("time_ms")?.as_u64()?;
    if time > now + 86_400_000 || now.saturating_sub(time) > 30 * 86_400_000 {
        return None;
    }
    let status = event
        .get("http_status")
        .and_then(serde_json::Value::as_u64)
        .filter(|value| (100..=599).contains(value));
    Some(serde_json::json!({
        "source": component, "time_ms": time, "version": version,
        "level": level, "fault": fault, "http_status": status
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn retains_only_current_and_previous_files() {
        let dir = std::env::temp_dir().join(format!(
            "cliprelay-diag-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        for row in [b"first\n".as_slice(), b"second\n", b"third\n"] {
            append(&dir, row, 8).unwrap();
        }
        assert_eq!(fs::read(dir.join("faults.jsonl")).unwrap(), b"third\n");
        assert_eq!(
            fs::read(dir.join("faults.previous.jsonl")).unwrap(),
            b"second\n"
        );
        fs::remove_dir_all(dir).unwrap();
    }
}

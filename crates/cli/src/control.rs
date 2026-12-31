//! Local control plane for the running agent.
//!
//! Frozen contract: a discovery file (~/.local/state/cliprelay/agent.json, 0600)
//! plus six HTTP endpoints bound to 127.0.0.1 with bearer auth. Everything is
//! hand-rolled HTTP/1.1, so the menu-bar app has one narrow surface to talk to.

use std::{
    collections::VecDeque,
    fs, io,
    io::Write as _,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
        Arc, Mutex, MutexGuard,
    },
};

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
};

use crate::http1;

/// Ring buffer size for recent sync events.
pub const HISTORY_CAP: usize = 50;
/// Ring buffer size for recent directed transfer-event hints.
pub const TRANSFER_EVENT_CAP: usize = 32;
/// How many characters of a text payload end up in the preview.
pub const PREVIEW_CHARS: usize = 40;

/// One directed transfer-event hint received from the relay WebSocket.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferEventItem {
    pub seq: u64,
    pub id: String,
    pub event: String,
    pub ts: i64,
}

/// Discovery file contents, field names are frozen.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AgentInfo {
    pub pid: u32,
    pub port: u16,
    pub token: String,
    pub version: String,
    pub started_at: i64,
    pub server: String,
    pub device: String,
}

/// One entry of the in-memory sync history.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Event {
    pub ts: i64,
    pub dir: String,
    pub kind: String,
    pub bytes: usize,
    pub preview: String,
    pub device: Option<String>,
    pub error: Option<String>,
}

/// One clipboard sync, trimmed for display.
pub fn preview_text(text: &str) -> String {
    let mut out = String::with_capacity(PREVIEW_CHARS);
    for ch in text.chars().take(PREVIEW_CHARS) {
        if ch.is_control() {
            out.push(' ');
        } else {
            out.push(ch);
        }
    }
    out
}

/// Human summary for an image payload, e.g. "图片 2560x1440 PNG".
pub fn preview_image(width: u32, height: u32, mime: &str) -> String {
    let subtype = mime.rsplit('/').next().unwrap_or(mime);
    let format = if subtype.is_empty() {
        "IMAGE".to_string()
    } else {
        subtype.to_ascii_uppercase()
    };
    format!("图片 {width}x{height} {format}")
}

/// Bounded FIFO that drops the oldest entry once full.
#[derive(Debug, Clone)]
pub struct Ring<T> {
    items: VecDeque<T>,
    cap: usize,
}

impl<T> Ring<T> {
    pub fn new(cap: usize) -> Self {
        let cap = cap.max(1);
        Self {
            items: VecDeque::with_capacity(cap),
            cap,
        }
    }

    pub fn push(&mut self, item: T) {
        if self.items.len() == self.cap {
            self.items.pop_front();
        }
        self.items.push_back(item);
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    /// Iterate newest first, which is the order both /history and the CLI use.
    pub fn newest_first(&self) -> impl Iterator<Item = &T> {
        self.items.iter().rev()
    }
}

/// GET /config payload, field names are frozen.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ConfigView {
    pub device: String,
    pub images: bool,
    pub max_bytes: usize,
    pub interval_ms: u64,
    pub server: String,
}

/// GET /state payload, field names are frozen.
#[derive(Debug, Clone, Serialize)]
pub struct StateView<'a> {
    pub state: &'a str,
    pub paused: bool,
    pub device: &'a str,
    pub server: &'a str,
    pub connected_since: Option<i64>,
    pub last_sync_ms: Option<i64>,
    pub pending: usize,
    pub version: &'a str,
}

/// Link state of the websocket session.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Link {
    Reconnecting,
    Connected,
    Stopped,
}

/// Knobs the clipboard thread re-reads every iteration, so PATCH /config takes
/// effect without a restart.
#[derive(Debug, Clone)]
pub struct Atoms {
    images: Arc<AtomicBool>,
    max_bytes: Arc<AtomicUsize>,
    interval_ms: Arc<AtomicU64>,
}

impl Atoms {
    pub fn new(images: bool, max_bytes: usize, interval_ms: u64) -> Self {
        Self {
            images: Arc::new(AtomicBool::new(images)),
            max_bytes: Arc::new(AtomicUsize::new(max_bytes)),
            interval_ms: Arc::new(AtomicU64::new(interval_ms)),
        }
    }

    pub fn images(&self) -> bool {
        self.images.load(Ordering::Relaxed)
    }

    pub fn max_bytes(&self) -> usize {
        self.max_bytes.load(Ordering::Relaxed)
    }

    pub fn interval_ms(&self) -> u64 {
        self.interval_ms.load(Ordering::Relaxed)
    }
}

/// Everything the control endpoints can see or change.
#[derive(Debug)]
pub struct ControlState {
    info: AgentInfo,
    link: Link,
    paused: bool,
    connected_since: Option<i64>,
    last_sync_ms: Option<i64>,
    pending: usize,
    history: Ring<Event>,
    transfer_seq: u64,
    transfer_events: Ring<TransferEventItem>,
    pub transfer_notify: Arc<tokio::sync::Notify>,
    config: ConfigView,
    pub atoms: Atoms,
    pub pause_epoch: u64,
}

impl ControlState {
    pub fn new(info: AgentInfo, atoms: Atoms) -> Self {
        let config = ConfigView {
            device: info.device.clone(),
            images: atoms.images(),
            max_bytes: atoms.max_bytes(),
            interval_ms: atoms.interval_ms(),
            server: info.server.clone(),
        };
        Self {
            info,
            link: Link::Reconnecting,
            paused: false,
            connected_since: None,
            last_sync_ms: None,
            pending: 0,
            history: Ring::new(HISTORY_CAP),
            transfer_seq: 0,
            transfer_events: Ring::new(TRANSFER_EVENT_CAP),
            transfer_notify: Arc::new(tokio::sync::Notify::new()),
            config,
            pause_epoch: 0,
            atoms,
        }
    }

    pub fn token(&self) -> &str {
        &self.info.token
    }

    pub fn paused(&self) -> bool {
        self.paused
    }

    pub fn set_paused(&mut self, paused: bool) {
        if self.paused != paused {
            self.pause_epoch += 1;
        }
        self.paused = paused;
    }

    pub fn set_pending(&mut self, pending: usize) {
        self.pending = pending;
    }

    pub fn set_link(&mut self, link: Link) {
        self.connected_since = match link {
            Link::Connected => Some(self.connected_since.unwrap_or_else(now_ms)),
            _ => None,
        };
        self.link = link;
    }

    pub fn record(&mut self, event: Event) {
        self.last_sync_ms = Some(event.ts);
        self.history.push(event);
        debug_assert!(self.history.len() <= HISTORY_CAP);
    }

    pub fn record_transfer_event(&mut self, id: String, event: String, ts: i64) {
        self.transfer_seq = self.transfer_seq.saturating_add(1);
        let item = TransferEventItem {
            seq: self.transfer_seq,
            id,
            event,
            ts,
        };
        self.transfer_events.push(item);
        self.transfer_notify.notify_waiters();
    }

    pub fn transfer_events_after(&self, after: u64) -> (u64, Vec<TransferEventItem>) {
        let mut items: Vec<TransferEventItem> = self
            .transfer_events
            .newest_first()
            .filter(|e| e.seq > after)
            .cloned()
            .collect();
        items.reverse();
        (self.transfer_seq, items)
    }

    pub fn transfer_seq(&self) -> u64 {
        self.transfer_seq
    }

    pub fn state_name(&self) -> &'static str {
        match (self.link, self.paused) {
            (Link::Stopped, _) => "stopped",
            (_, true) => "paused",
            (Link::Connected, false) => "connected",
            (Link::Reconnecting, false) => "reconnecting",
        }
    }

    pub fn view(&self) -> StateView<'_> {
        StateView {
            state: self.state_name(),
            paused: self.paused,
            device: &self.config.device,
            server: &self.config.server,
            connected_since: self.connected_since,
            last_sync_ms: self.last_sync_ms,
            pending: self.pending,
            version: &self.info.version,
        }
    }

    pub fn config(&self) -> &ConfigView {
        &self.config
    }

    /// Apply a PATCH /config JSON subset. Unknown fields are rejected so a typo
    /// fails loudly instead of silently doing nothing.
    pub fn apply_patch(&mut self, patch: &Value) -> Result<(), String> {
        let object = patch
            .as_object()
            .ok_or_else(|| "body must be a JSON object".to_string())?;
        let mut next = self.config.clone();
        for (key, value) in object {
            match key.as_str() {
                "device" => {
                    next.device = value
                        .as_str()
                        .ok_or_else(|| "device must be a string".to_string())?
                        .to_string();
                }
                "server" => {
                    next.server = value
                        .as_str()
                        .ok_or_else(|| "server must be a string".to_string())?
                        .to_string();
                }
                "images" => {
                    next.images = value
                        .as_bool()
                        .ok_or_else(|| "images must be a boolean".to_string())?;
                }
                "max_bytes" => {
                    let bytes = value
                        .as_u64()
                        .ok_or_else(|| "max_bytes must be a number".to_string())?;
                    if bytes > 2 * 1024 * 1024 {
                        return Err("maximum plaintext size is 2 MiB".into());
                    }
                    next.max_bytes =
                        usize::try_from(bytes).map_err(|_| "max_bytes is too large".to_string())?;
                }
                "interval_ms" => {
                    let ms = value
                        .as_u64()
                        .ok_or_else(|| "interval_ms must be a number".to_string())?;
                    next.interval_ms = ms.clamp(50, 5000);
                }
                other => return Err(format!("unknown field: {other}")),
            }
        }
        if next.device.chars().any(char::is_control) {
            return Err("invalid device name".into());
        }
        self.config = next;
        self.atoms
            .images
            .store(self.config.images, Ordering::Relaxed);
        self.atoms
            .max_bytes
            .store(self.config.max_bytes, Ordering::Relaxed);
        self.atoms
            .interval_ms
            .store(self.config.interval_ms, Ordering::Relaxed);
        Ok(())
    }

    pub fn history_newest(&self, limit: usize) -> Vec<&Event> {
        if self.history.is_empty() {
            return Vec::new();
        }
        self.history.newest_first().take(limit.max(1)).collect()
    }
}

/// Lock the shared state, ignoring poisoning: a panic in one handler must not
/// take the agent down permanently.
pub fn lock(state: &Arc<Mutex<ControlState>>) -> MutexGuard<'_, ControlState> {
    state
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

pub fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub fn home_dir() -> PathBuf {
    std::env::var_os(if cfg!(windows) { "USERPROFILE" } else { "HOME" })
        .map(PathBuf::from)
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| PathBuf::from("."))
}

pub fn state_dir() -> PathBuf {
    home_dir().join(".local").join("state").join("cliprelay")
}

pub fn agent_json_path() -> PathBuf {
    state_dir().join("agent.json")
}

pub fn set_mode(path: &Path, mode: u32) -> io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(mode))
    }
    #[cfg(windows)]
    {
        // Pass the path as data; build an owner-only ACL, inherited by new children.
        let _ = mode;
        let script = r#"$ErrorActionPreference = 'Stop'
$item = Get-Item -LiteralPath $env:CLIPRELAY_ACL_PATH
$user = [System.Security.Principal.WindowsIdentity]::GetCurrent().User
if ($item.PSIsContainer) {
    $acl = New-Object System.Security.AccessControl.DirectorySecurity
    $inherit = [System.Security.AccessControl.InheritanceFlags]'ContainerInherit,ObjectInherit'
} else {
    $acl = New-Object System.Security.AccessControl.FileSecurity
    $inherit = [System.Security.AccessControl.InheritanceFlags]::None
}
$acl.SetOwner($user)
$acl.SetAccessRuleProtection($true, $false)
$acl.AddAccessRule([System.Security.AccessControl.FileSystemAccessRule]::new($user, 'FullControl', $inherit, 'None', 'Allow'))
Set-Acl -LiteralPath $item.FullName -AclObject $acl"#;
        let status = std::process::Command::new("powershell.exe")
            .args(["-NoProfile", "-NonInteractive", "-Command", script])
            // Resolve Windows PowerShell modules, even when launched from PowerShell Core.
            .env_remove("PSModulePath")
            .env("CLIPRELAY_ACL_PATH", path)
            .status()?;
        if !status.success() {
            return Err(io::Error::other("could not restrict control file ACL"));
        }
        Ok(())
    }
}

pub fn write_agent_json_at(dir: &Path, info: &AgentInfo) -> io::Result<PathBuf> {
    fs::create_dir_all(dir)?;
    set_mode(dir, 0o700)?;
    let path = dir.join("agent.json");
    let tmp = dir.join(format!("agent.json.{}.tmp", std::process::id()));
    let body = serde_json::to_vec(info).map_err(io::Error::other)?;
    {
        let mut file = fs::File::create(&tmp)?;
        set_mode(&tmp, 0o600)?;
        file.write_all(&body)?;
        file.flush()?;
    }
    fs::rename(&tmp, &path)?;
    set_mode(&path, 0o600)?;
    Ok(path)
}

pub fn write_agent_json(info: &AgentInfo) -> io::Result<PathBuf> {
    write_agent_json_at(&state_dir(), info)
}

pub fn read_agent_json_at(path: &Path) -> io::Result<AgentInfo> {
    let raw = fs::read(path)?;
    serde_json::from_slice(&raw)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, format!("bad agent.json: {e}")))
}

/// Removes agent.json when the agent exits, however it exits.
pub struct AgentFileGuard {
    path: PathBuf,
}

impl AgentFileGuard {
    pub fn create(info: &AgentInfo) -> io::Result<Self> {
        Ok(Self {
            path: write_agent_json(info)?,
        })
    }
}

impl Drop for AgentFileGuard {
    fn drop(&mut self) {
        if let Err(e) = fs::remove_file(&self.path) {
            tracing::debug!(error = %e, path = %self.path.display(), "agent.json not removed");
        }
    }
}

fn unauthorized() -> (u16, String) {
    (401, json!({ "error": "unauthorized" }).to_string())
}

fn route(request: &http1::Request, state: &Arc<Mutex<ControlState>>) -> (u16, String) {
    let expected = lock(state).token().to_string();
    let authorized = request
        .bearer_token()
        .map(|token| token == expected)
        .unwrap_or(false);
    if !authorized {
        return unauthorized();
    }

    match (request.method.as_str(), request.path.as_str()) {
        ("GET", "/diagnostics") => (200, crate::diagnostics::local().to_string()),
        ("GET", "/state") => {
            let guard = lock(state);
            match serde_json::to_string(&guard.view()) {
                Ok(body) => (200, body),
                Err(e) => (500, json!({ "error": e.to_string() }).to_string()),
            }
        }
        ("GET", "/history") => {
            let limit = request
                .query_usize("limit")
                .unwrap_or(HISTORY_CAP)
                .clamp(1, HISTORY_CAP);
            let guard = lock(state);
            let events = guard.history_newest(limit);
            match serde_json::to_string(&json!({ "events": events })) {
                Ok(body) => (200, body),
                Err(e) => (500, json!({ "error": e.to_string() }).to_string()),
            }
        }
        ("POST", "/pause") => {
            lock(state).set_paused(true);
            (200, json!({ "state": "paused" }).to_string())
        }
        ("POST", "/resume") => {
            lock(state).set_paused(false);
            (200, json!({ "state": "connected" }).to_string())
        }
        ("GET", "/config") => {
            let guard = lock(state);
            match serde_json::to_string(guard.config()) {
                Ok(body) => (200, body),
                Err(e) => (500, json!({ "error": e.to_string() }).to_string()),
            }
        }
        ("PATCH", "/config") => {
            let patch = match request.json() {
                Ok(value) => value,
                Err(e) => return (400, json!({ "error": e.to_string() }).to_string()),
            };
            let mut guard = lock(state);
            match guard.apply_patch(&patch) {
                Ok(()) => match serde_json::to_string(guard.config()) {
                    Ok(body) => (200, body),
                    Err(e) => (500, json!({ "error": e.to_string() }).to_string()),
                },
                Err(e) => (400, json!({ "error": e }).to_string()),
            }
        }
        (_, "/state" | "/history" | "/config" | "/pause" | "/resume") => {
            (405, json!({ "error": "method not allowed" }).to_string())
        }
        _ => (404, json!({ "error": "not found" }).to_string()),
    }
}

/// Accept loop for the control socket. Runs for the lifetime of the agent.
pub async fn serve(listener: TcpListener, state: Arc<Mutex<ControlState>>) {
    loop {
        match listener.accept().await {
            Ok((stream, _peer)) => {
                let state = state.clone();
                tokio::spawn(async move {
                    if let Err(e) = handle(stream, state).await {
                        tracing::debug!(error = %e, "control request failed");
                    }
                });
            }
            Err(e) => {
                tracing::debug!(error = %e, "control accept failed");
                tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            }
        }
    }
}

async fn handle(mut stream: TcpStream, state: Arc<Mutex<ControlState>>) -> io::Result<()> {
    let request = read_request(&mut stream).await?;
    let (status, body) = if request.method == "GET" && request.path == "/transfers/events" {
        handle_transfer_events(&request, &state).await
    } else {
        route(&request, &state)
    };
    stream.write_all(&http1::response(status, &body)).await?;
    stream.flush().await?;
    Ok(())
}

async fn handle_transfer_events(
    request: &http1::Request,
    state: &Arc<Mutex<ControlState>>,
) -> (u16, String) {
    let (expected, notify, current_seq) = {
        let guard = lock(state);
        (
            guard.token().to_string(),
            Arc::clone(&guard.transfer_notify),
            guard.transfer_seq(),
        )
    };
    let authorized = request
        .bearer_token()
        .map(|token| token == expected)
        .unwrap_or(false);
    if !authorized {
        return unauthorized();
    }
    let after = request
        .query_usize("after")
        .map(|n| n as u64)
        .unwrap_or(current_seq);
    let timeout_ms = request
        .query_usize("timeout_ms")
        .map(|n| (n as u64).min(25_000))
        .unwrap_or(20_000);
    if current_seq <= after && timeout_ms > 0 {
        let notified = notify.notified();
        let recheck = lock(state).transfer_seq();
        if recheck <= after {
            let _ =
                tokio::time::timeout(std::time::Duration::from_millis(timeout_ms), notified).await;
        }
    }
    let (seq, events) = lock(state).transfer_events_after(after);
    (200, json!({ "seq": seq, "events": events }).to_string())
}

async fn read_request(stream: &mut TcpStream) -> io::Result<http1::Request> {
    let mut buf = Vec::with_capacity(512);
    let mut chunk = [0u8; 1024];
    loop {
        if http1::find_headers_end(&buf).is_some() {
            break;
        }
        if buf.len() > http1::MAX_HEAD_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "request head too large",
            ));
        }
        let read = stream.read(&mut chunk).await?;
        if read == 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "eof before headers",
            ));
        }
        buf.extend_from_slice(&chunk[..read]);
    }

    let head = http1::parse_head(&buf).map_err(io::Error::from)?;
    let mut body = buf[head.body_offset.min(buf.len())..].to_vec();
    if let Some(length) = head.content_length {
        if length > http1::MAX_BODY_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "request body too large",
            ));
        }
        while body.len() < length {
            let read = stream.read(&mut chunk).await?;
            if read == 0 {
                return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "eof in body"));
            }
            body.extend_from_slice(&chunk[..read]);
        }
        body.truncate(length);
    } else {
        body.clear();
    }

    Ok(http1::Request::from_head(head, body))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::SocketAddr;

    fn info() -> AgentInfo {
        AgentInfo {
            pid: std::process::id(),
            port: 52341,
            token: "0123456789abcdef0123456789abcdef".to_string(),
            version: "0.1.0".to_string(),
            started_at: 1_789_000_000_000,
            server: "wss://clip.example.com/ws".to_string(),
            device: "desktop".to_string(),
        }
    }

    fn temp_dir(tag: &str) -> PathBuf {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let dir =
            std::env::temp_dir().join(format!("cliprelay-{tag}-{}-{nanos}", std::process::id()));
        fs::create_dir_all(&dir).expect("temp dir");
        dir
    }

    #[test]
    fn preview_text_stops_on_a_char_boundary() {
        // A naive 40-byte slice would split these multi-byte characters.
        let cjk = "汉".repeat(80);
        let preview = preview_text(&cjk);
        assert_eq!(preview.chars().count(), PREVIEW_CHARS);
        assert_eq!(preview, "汉".repeat(PREVIEW_CHARS));

        let mixed = format!("{}😀🎉尾巴", "a".repeat(39));
        // Byte offset 40 lands inside the emoji, so a byte slice would panic.
        assert!(!mixed.is_char_boundary(PREVIEW_CHARS));
        let preview = preview_text(&mixed);
        assert_eq!(preview.chars().count(), PREVIEW_CHARS);
        assert!(preview.starts_with(&"a".repeat(39)));
        assert_eq!(preview.chars().last(), Some('😀'));
        assert!(!preview.contains('尾'));
    }

    #[test]
    fn preview_text_keeps_short_text_and_flattens_control_chars() {
        assert_eq!(preview_text("hello"), "hello");
        assert_eq!(preview_text("a\nb\tc"), "a b c");
        assert_eq!(preview_text(""), "");
    }

    #[test]
    fn preview_image_names_the_format() {
        assert_eq!(preview_image(2560, 1440, "image/png"), "图片 2560x1440 PNG");
        assert_eq!(preview_image(8, 8, "image/jpeg"), "图片 8x8 JPEG");
    }

    #[test]
    fn ring_keeps_only_the_latest_entries() {
        let mut ring = Ring::new(HISTORY_CAP);
        for n in 1..=HISTORY_CAP + 10 {
            ring.push(n);
        }
        assert_eq!(ring.len(), HISTORY_CAP);
        let newest: Vec<usize> = ring.newest_first().copied().collect();
        assert_eq!(newest.first().copied(), Some(60));
        assert_eq!(newest.last().copied(), Some(11));
        assert_eq!(newest.len(), HISTORY_CAP);
    }

    #[test]
    fn ring_survives_a_zero_capacity() {
        let mut ring = Ring::new(0);
        ring.push(1);
        ring.push(2);
        assert_eq!(ring.len(), 1);
        assert_eq!(ring.newest_first().copied().collect::<Vec<_>>(), vec![2]);
    }

    #[test]
    fn agent_json_roundtrip_matches_the_contract() {
        let dir = temp_dir("agent-json");
        let info = info();
        let path = write_agent_json_at(&dir, &info).expect("write");
        let raw = fs::read_to_string(&path).expect("read");
        let parsed: AgentInfo = serde_json::from_str(&raw).expect("parse");
        assert_eq!(parsed, info);
        assert!(raw.contains("\"started_at\":1789000000000"));
        assert!(raw.contains("\"port\":52341"));
        assert_eq!(read_agent_json_at(&path).expect("read helper"), info);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(&path).expect("meta").permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
            let dir_mode = fs::metadata(&dir).expect("meta").permissions().mode() & 0o777;
            assert_eq!(dir_mode, 0o700);
        }
        fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn agent_json_rejects_a_broken_file() {
        let dir = temp_dir("agent-json-bad");
        let path = dir.join("agent.json");
        fs::write(&path, b"{\"pid\":1}").expect("write");
        assert!(read_agent_json_at(&path).is_err());
        assert!(read_agent_json_at(&dir.join("missing.json")).is_err());
        fs::remove_dir_all(&dir).ok();
    }

    async fn raw_request(addr: SocketAddr, request: &str) -> (u16, Vec<u8>) {
        let mut stream = TcpStream::connect(addr).await.expect("connect");
        stream.write_all(request.as_bytes()).await.expect("write");
        stream.shutdown().await.ok();
        let mut raw = Vec::new();
        stream.read_to_end(&mut raw).await.expect("read");
        http1::parse_response(&raw).expect("parse response")
    }

    #[tokio::test]
    async fn control_endpoints_require_the_bearer_token() {
        let atoms = Atoms::new(true, 2 * 1024 * 1024, 300);
        let state = Arc::new(Mutex::new(ControlState::new(info(), atoms)));
        let listener = TcpListener::bind(("127.0.0.1", 0)).await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        let task = tokio::spawn(serve(listener, state.clone()));

        let (status, body) = raw_request(addr, "GET /state HTTP/1.1\r\nhost: x\r\n\r\n").await;
        assert_eq!(status, 401);
        assert!(String::from_utf8_lossy(&body).contains("unauthorized"));

        let (status, _) = raw_request(
            addr,
            "GET /state HTTP/1.1\r\nhost: x\r\nauthorization: Bearer deadbeef\r\n\r\n",
        )
        .await;
        assert_eq!(status, 401);

        let (status, body) = raw_request(
            addr,
            "GET /state HTTP/1.1\r\nhost: x\r\nauthorization: Bearer 0123456789abcdef0123456789abcdef\r\n\r\n",
        )
        .await;
        assert_eq!(status, 200);
        let view: Value = serde_json::from_slice(&body).expect("json");
        assert_eq!(view["state"], "reconnecting");
        assert_eq!(view["device"], "desktop");
        assert_eq!(view["paused"], false);

        let (status, _) = raw_request(
            addr,
            "POST /pause HTTP/1.1\r\nhost: x\r\nauthorization: Bearer 0123456789abcdef0123456789abcdef\r\ncontent-length: 0\r\n\r\n",
        )
        .await;
        assert_eq!(status, 200);
        assert!(lock(&state).paused());

        let (status, _) = raw_request(
            addr,
            "POST /resume HTTP/1.1\r\nhost: x\r\nauthorization: Bearer 0123456789abcdef0123456789abcdef\r\ncontent-length: 0\r\n\r\n",
        )
        .await;
        assert_eq!(status, 200);
        assert!(!lock(&state).paused());

        let (status, _) = raw_request(
            addr,
            "GET /nope HTTP/1.1\r\nhost: x\r\nauthorization: Bearer 0123456789abcdef0123456789abcdef\r\n\r\n",
        )
        .await;
        assert_eq!(status, 404);

        task.abort();
    }

    #[test]
    fn patch_config_updates_the_atoms() {
        let atoms = Atoms::new(true, 2 * 1024 * 1024, 300);
        let mut state = ControlState::new(info(), atoms.clone());
        state
            .apply_patch(&json!({ "images": false, "max_bytes": 4096, "interval_ms": 100 }))
            .expect("patch");
        assert!(!atoms.images());
        assert_eq!(atoms.max_bytes(), 4096);
        assert_eq!(atoms.interval_ms(), 100);
        assert!(state.apply_patch(&json!({ "nope": 1 })).is_err());
        assert!(state.apply_patch(&json!({ "images": "yes" })).is_err());
    }

    #[test]
    fn history_is_newest_first_and_limited() {
        let atoms = Atoms::new(true, 2 * 1024 * 1024, 300);
        let mut state = ControlState::new(info(), atoms);
        for n in 0..5 {
            state.record(Event {
                ts: n,
                dir: "out".into(),
                kind: "text".into(),
                bytes: n as usize,
                preview: format!("event-{n}"),
                device: None,
                error: None,
            });
        }
        let recent: Vec<&Event> = state.history_newest(2);
        assert_eq!(recent.len(), 2);
        assert_eq!(recent[0].ts, 4);
        assert_eq!(recent[1].ts, 3);
    }
}

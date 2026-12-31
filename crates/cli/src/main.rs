//! ClipRelay agent and local control CLI.
//!
//! In agent mode it polls the local clipboard, seals changes and ships them over
//! one WebSocket, applies inbound blobs to the clipboard, and serves a tiny
//! localhost control plane (agent.json + six endpoints) for the menu-bar app.
//! Loop protection: the hash of what we just wrote is remembered, so the poller
//! does not echo it back.

mod client;
mod control;
mod diagnostics;
mod envfile;
mod http1;
mod managed;

use std::{
    sync::{mpsc as std_mpsc, Arc, Mutex},
    time::{Duration, Instant},
};

use arboard::{Clipboard, ImageData};
use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use clap::Parser;
use cliprelay_protocol::{ClipPayload, Crypto, Frame, FrameType};
use futures_util::{SinkExt, StreamExt};
use sha2::{Digest, Sha256};
use tokio::sync::{oneshot, watch};
use tokio_tungstenite::tungstenite::{client::IntoClientRequest, http::HeaderValue, Message};

use crate::control::{AgentInfo, ControlState, Event, Link};

#[derive(Parser, Debug, Clone)]
#[command(name = "cliprelay", version, about = "Encrypted clipboard sync agent")]
struct Args {
    /// Optional control subcommand; without one the agent runs in the foreground
    #[command(subcommand)]
    command: Option<client::Command>,

    #[command(flatten)]
    agent: AgentArgs,
}

#[derive(clap::Args, Debug, Clone)]
struct AgentArgs {
    /// Relay WebSocket URL, e.g. wss://clip.example.com/ws
    #[arg(
        long,
        env = "CLIPRELAY_SERVER",
        default_value = "ws://127.0.0.1:8080/ws"
    )]
    server: String,

    /// Room token: everyone in the same room must use the same value.
    #[arg(long, env = "CLIPRELAY_TOKEN", hide_env_values = true)]
    token: Option<String>,

    /// Passphrase used to derive the end-to-end encryption key.
    #[arg(long, env = "CLIPRELAY_PASSPHRASE", hide_env_values = true)]
    passphrase: Option<String>,

    /// Device name shown in server logs.
    #[arg(long, env = "CLIPRELAY_DEVICE")]
    device: Option<String>,

    /// Clipboard poll interval in milliseconds.
    #[arg(long, env = "CLIPRELAY_INTERVAL_MS", default_value_t = 300)]
    interval_ms: u64,

    /// Refuse to send payloads larger than this (bytes, pre-encryption).
    #[arg(long, env = "CLIPRELAY_MAX_BYTES", default_value_t = 2 * 1024 * 1024)]
    max_bytes: usize,

    /// Text only: never touch images.
    #[arg(long)]
    no_images: bool,
}

/// Resolved runtime settings for one agent process.
struct Agent {
    server: String,
    token: String,
    device: String,
    interval_ms: u64,
    max_bytes: usize,
    images: bool,
}

impl Agent {
    fn from_args(args: AgentArgs) -> Result<(Self, Crypto), String> {
        let token = args
            .token
            .filter(|token| !token.is_empty())
            .ok_or_else(|| "missing --token or CLIPRELAY_TOKEN".to_string())?;
        let passphrase = args
            .passphrase
            .ok_or_else(|| "missing --passphrase or CLIPRELAY_PASSPHRASE".to_string())?;
        if managed::room_id(&token).is_some() && managed::socket_url(&args.server).is_none() {
            return Err("Managed rooms require a secure /v2/ws address".to_string());
        }
        let crypto = Crypto::derive(&passphrase, managed::room_id(&token).unwrap_or(&token))
            .map_err(|e| format!("failed to derive key: {e}"))?;
        let device = args
            .device
            .filter(|device| !device.is_empty())
            .unwrap_or_else(default_device_name);
        let images = !args.no_images
            && args.max_bytes >= 64 * 1024
            && env_flag("CLIPRELAY_IMAGES") != Some(false);
        Ok((
            Self {
                server: args.server,
                token,
                device,
                interval_ms: args.interval_ms.clamp(50, 5000),
                max_bytes: args.max_bytes.min(2 * 1024 * 1024),
                images,
            },
            crypto,
        ))
    }
}

fn main() {
    use tracing_subscriber::{prelude::*, EnvFilter};
    // ~/.config/cliprelay/env supplies CLIPRELAY_* for launchd, which has no
    // shell to source it. Must happen before clap reads the environment.
    envfile::load_into_env();

    let args = Args::parse();
    let route = args
        .agent
        .token
        .as_deref()
        .and_then(|token| diagnostics::route(&args.agent.server, token));
    let journal = cliprelay_diagnostics::directory("cliprelay");
    let console = tracing_subscriber::fmt::layer()
        .with_writer(std::io::stderr)
        .with_filter(EnvFilter::try_from_default_env().unwrap_or_else(|_| "cliprelay=info".into()));
    tracing_subscriber::registry()
        .with(console)
        .with(cliprelay_diagnostics::Journal::new(journal).with_route(route))
        .init();
    cliprelay_diagnostics::install_panic_hook();

    // rustls 0.23 refuses to pick a crypto provider on its own when several are
    // linked; install one explicitly or wss:// panics at the first connect.
    if rustls::crypto::aws_lc_rs::default_provider()
        .install_default()
        .is_err()
    {
        tracing::debug!("crypto provider already installed");
    }

    if let Some(command) = args.command {
        std::process::exit(client::run(command));
    }

    let (agent, crypto) = match Agent::from_args(args.agent) {
        Ok(resolved) => resolved,
        Err(message) => {
            tracing::warn!(
                fault = "incomplete_configuration",
                "agent configuration rejected"
            );
            eprintln!("{message}");
            std::process::exit(2);
        }
    };

    let rt = match tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
    {
        Ok(rt) => rt,
        Err(e) => {
            tracing::error!(fault = "runtime_start_failed", "cannot start runtime");
            eprintln!("cannot start runtime: {e}");
            std::process::exit(1);
        }
    };
    std::process::exit(rt.block_on(agent_loop(agent, crypto)));
}

fn env_flag(name: &str) -> Option<bool> {
    let raw = std::env::var(name).ok()?;
    match raw.trim().to_ascii_lowercase().as_str() {
        "1" | "on" | "true" | "yes" | "enable" | "enabled" => Some(true),
        "0" | "off" | "false" | "no" | "disable" | "disabled" => Some(false),
        _ => None,
    }
}

fn default_device_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .ok()
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "device".to_string())
}

async fn agent_loop(agent: Agent, crypto: Crypto) -> i32 {
    let listener = match tokio::net::TcpListener::bind(("127.0.0.1", 0)).await {
        Ok(listener) => listener,
        Err(e) => {
            eprintln!("cannot bind control socket: {e}");
            return 1;
        }
    };
    let port = match listener.local_addr() {
        Ok(addr) => addr.port(),
        Err(e) => {
            eprintln!("cannot read control port: {e}");
            return 1;
        }
    };

    let info = AgentInfo {
        pid: std::process::id(),
        port,
        token: cliprelay_protocol::random_id(),
        version: env!("CARGO_PKG_VERSION").to_string(),
        started_at: control::now_ms(),
        server: agent.server.clone(),
        device: agent.device.clone(),
    };
    let atoms = control::Atoms::new(agent.images, agent.max_bytes, agent.interval_ms);
    let state = Arc::new(Mutex::new(ControlState::new(info.clone(), atoms.clone())));
    let _guard = match control::AgentFileGuard::create(&info) {
        Ok(guard) => guard,
        Err(e) => {
            eprintln!("cannot write {}: {e}", control::agent_json_path().display());
            return 1;
        }
    };
    tracing::info!(port, "control plane listening");

    let server = tokio::spawn(control::serve(listener, state.clone()));
    diagnostics::publish_menu_route(&agent.server, &agent.token);
    let reporter = tokio::spawn(diagnostics::upload_loop(
        agent.server.clone(),
        agent.token.clone(),
    ));

    let (out_tx, mut out_rx) = watch::channel(None);
    let (cmd_tx, cmd_rx) = std_mpsc::channel::<Cmd>();
    let worker_state = state.clone();
    std::thread::Builder::new()
        .name("clipboard".into())
        .spawn(move || clipboard_loop(atoms, out_tx, cmd_rx, worker_state))
        .expect("spawn clipboard thread");

    let shutdown = shutdown_signal();
    tokio::pin!(shutdown);
    let mut backoff = Duration::from_millis(500);

    loop {
        let result = tokio::select! {
            _ = &mut shutdown => {
                tracing::info!("shutdown signal received");
                break;
            }
            result = session(&agent, &crypto, &mut out_rx, &cmd_tx, &state) => result,
        };
        match result {
            Ok(()) => {
                tracing::warn!(fault = "relay_closed", "connection closed by server");
                backoff = Duration::from_millis(500);
            }
            Err(e) if e.is::<MembershipRevoked>() => {
                tracing::warn!(
                    fault = "membership_revoked",
                    "managed room membership revoked"
                );
                control::lock(&state).set_link(Link::Stopped);
                shutdown.as_mut().await;
                break;
            }
            Err(e) => {
                tracing::warn!(fault = "relay_connect_failed", error = %e, "connection failed")
            }
        }
        control::lock(&state).set_link(Link::Reconnecting);
        tokio::select! {
            _ = &mut shutdown => break,
            _ = tokio::time::sleep(backoff) => {}
        }
        backoff = (backoff * 2).min(Duration::from_secs(30));
    }

    control::lock(&state).set_link(Link::Stopped);
    server.abort();
    reporter.abort();
    0
}

async fn shutdown_signal() {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        let mut term = match signal(SignalKind::terminate()) {
            Ok(stream) => Some(stream),
            Err(e) => {
                tracing::warn!(error = %e, "cannot watch SIGTERM");
                None
            }
        };
        let mut int = match signal(SignalKind::interrupt()) {
            Ok(stream) => Some(stream),
            Err(e) => {
                tracing::warn!(error = %e, "cannot watch SIGINT");
                None
            }
        };
        match (term.as_mut(), int.as_mut()) {
            (Some(term), Some(int)) => tokio::select! {
                _ = term.recv() => {},
                _ = int.recv() => {},
            },
            (Some(term), None) => {
                term.recv().await;
            }
            (None, Some(int)) => {
                int.recv().await;
            }
            (None, None) => std::future::pending::<()>().await,
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
}

#[derive(Debug)]
struct MembershipRevoked;

impl std::fmt::Display for MembershipRevoked {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("managed room membership revoked")
    }
}

impl std::error::Error for MembershipRevoked {}

async fn session(
    agent: &Agent,
    crypto: &Crypto,
    out_rx: &mut watch::Receiver<Option<(u64, ClipPayload)>>,
    cmd_tx: &std_mpsc::Sender<Cmd>,
    state: &Arc<Mutex<ControlState>>,
) -> Result<(), Box<dyn std::error::Error>> {
    let mut url = format!("{}?device={}", agent.server, urlencode(&agent.device));
    if !url.contains("://") {
        url = format!("ws://{url}");
    }
    let mut request = url.into_client_request()?;
    request.headers_mut().insert(
        "Authorization",
        HeaderValue::from_str(&format!("Bearer {}", agent.token))?,
    );

    let (stream, _resp) = match tokio_tungstenite::connect_async(request).await {
        Err(tokio_tungstenite::tungstenite::Error::Http(response))
            if managed::room_id(&agent.token).is_some() && response.status().as_u16() == 401 =>
        {
            return Err(Box::new(MembershipRevoked));
        }
        result => result?,
    };
    tracing::info!(server = %agent.server, device = %agent.device, "connected");
    control::lock(state).set_link(Link::Connected);
    let (mut sink, mut incoming) = stream.split();

    // Announce ourselves as alive; the welcome frame carries the last value.
    let mut heartbeat = tokio::time::interval(Duration::from_secs(20));
    heartbeat.tick().await;

    let mut welcomed = false;
    loop {
        tokio::select! {
            changed = out_rx.changed(), if welcomed => {
                changed.map_err(|_| "clipboard worker stopped")?;
                let Some((epoch, payload)) = out_rx.borrow_and_update().clone() else { continue };
                let limit = {
                    let guard = control::lock(state);
                    if guard.paused() || guard.pause_epoch != epoch { continue; }
                    guard.atoms.max_bytes()
                };
                if serde_json::to_vec(&payload)?.len() > limit {
                    tracing::warn!(fault = "payload_too_large", "serialized payload exceeds plaintext limit");
                    continue;
                }
                let blob = match crypto.seal(&payload) {
                    Ok(blob) => blob,
                    Err(e) => { tracing::warn!(fault = "encrypt_failed", error = %e, "seal failed"); continue }
                };
                if blob.wire_len() > 8 * 1024 * 1024 { tracing::warn!(fault = "sealed_payload_too_large", "sealed payload exceeds limit"); continue; }
                let frame = Frame::push(&agent.device, blob);
                let text = serde_json::to_string(&frame)?;
                sink.send(Message::Text(text)).await?;
                let event = describe(&payload, "out", Some(agent.device.clone()), None);
                let mut guard = control::lock(state);
                guard.set_pending(usize::from(out_rx.has_changed().unwrap_or(false)));
                guard.record(event);
                tracing::debug!("pushed local change");
            }
            message = incoming.next() => {
                let Some(message) = message else { return Ok(()) };
                match message? {
                    Message::Text(text) => {
                        let header: serde_json::Value = serde_json::from_str(text.as_str())?;
                        if !matches!(
                            header["type"].as_str(),
                            Some("push" | "welcome" | "error" | "pong" | "transfer_event")
                        ) {
                            continue;
                        }
                        let frame: Frame = serde_json::from_value(header)?;
                        if matches!(frame.kind, FrameType::Welcome) {
                            welcomed = true;
                            let state = control::lock(state);
                            if out_rx.has_changed().unwrap_or(false) && out_rx.borrow().as_ref().is_some_and(|(epoch,_)| *epoch == state.pause_epoch && !state.paused()) {
                                continue;
                            }
                        }
                        match frame.kind {
                            FrameType::Push | FrameType::Welcome => {
                                let Some(blob) = frame.blob else { continue };
                                let paused = {
                                    let mut guard = control::lock(state);
                                    guard.set_pending(usize::from(out_rx.has_changed().unwrap_or(false)));
                                    guard.paused()
                                };
                                if paused {
                                    continue;
                                }
                                match crypto.open(&blob) {
                                    Ok(payload) => {
                                        tracing::debug!(from = ?frame.device, seq = ?frame.seq, "applying remote change");
                                        if serde_json::to_vec(&payload)?.len() > control::lock(state).atoms.max_bytes() { continue; }
                                        let (ack, result) = oneshot::channel();
                                        cmd_tx.send(Cmd::Set(frame.id, payload.clone(), ack)).map_err(|_| "clipboard worker stopped")?;
                                        let Some(delivered) = result.await? else { continue };
                                        if !delivered { tracing::warn!(fault = "clipboard_write_failed", "clipboard write failed"); }
                                        let error = if delivered {
                                            None
                                        } else {
                                            Some("clipboard write failed".to_string())
                                        };
                                        let event = describe(&payload, "in", frame.device.clone(), error);
                                        let mut guard = control::lock(state);
                                        guard.set_pending(usize::from(out_rx.has_changed().unwrap_or(false)));
                                        guard.record(event);
                                    }
                                    Err(e) => {
                                        tracing::warn!(fault = "decrypt_failed", error = %e, "decrypt failed (wrong passphrase?)");
                                        let mut guard = control::lock(state);
                                        guard.record(Event {
                                            ts: control::now_ms(),
                                            dir: "in".to_string(),
                                            kind: "text".to_string(),
                                            bytes: 0,
                                            preview: String::new(),
                                            device: frame.device.clone(),
                                            error: Some(format!("decrypt failed: {e}")),
                                        });
                                    }
                                }
                            }
                            FrameType::TransferEvent => {
                                if let Some(ev) = frame.event {
                                    control::lock(state).record_transfer_event(frame.id, ev, frame.ts);
                                }
                            }
                            FrameType::Pong => {}
                            FrameType::Error => {
                                tracing::warn!(fault = "relay_rejected_frame", error = ?frame.error, "server rejected frame");
                            }
                        }
                    }
                    Message::Ping(payload) => { sink.send(Message::Pong(payload)).await?; }
                    Message::Close(Some(frame)) if u16::from(frame.code) == 4003 && managed::room_id(&agent.token).is_some() => {
                        return Err(Box::new(MembershipRevoked));
                    }
                    Message::Close(_) => return Ok(()),
                    _ => {}
                }
            }
            _ = heartbeat.tick() => {
                sink.send(Message::Ping(Vec::new())).await?;
            }
        }
    }
}

/// History entry for one payload, in the frozen wire shape.
fn describe(
    payload: &ClipPayload,
    dir: &str,
    device: Option<String>,
    error: Option<String>,
) -> Event {
    match payload {
        ClipPayload::Text { t } => Event {
            ts: control::now_ms(),
            dir: dir.to_string(),
            kind: "text".to_string(),
            bytes: t.len(),
            preview: control::preview_text(t),
            device,
            error,
        },
        ClipPayload::Image { b64, w, h, mime } => {
            let bytes = B64
                .decode(b64.as_bytes())
                .map(|raw| raw.len())
                .unwrap_or(b64.len() * 3 / 4);
            Event {
                ts: control::now_ms(),
                dir: dir.to_string(),
                kind: "image".to_string(),
                bytes,
                preview: control::preview_image(*w, *h, mime),
                device,
                error,
            }
        }
    }
}

enum Cmd {
    Set(String, ClipPayload, oneshot::Sender<Option<bool>>),
}

fn clipboard_loop(
    atoms: control::Atoms,
    out: watch::Sender<Option<(u64, ClipPayload)>>,
    cmds: std_mpsc::Receiver<Cmd>,
    state: Arc<Mutex<ControlState>>,
) {
    let mut clipboard = loop {
        match Clipboard::new() {
            Ok(c) => break c,
            Err(e) => {
                tracing::warn!(fault = "clipboard_unavailable", error=%e, "clipboard unavailable");
                std::thread::sleep(Duration::from_secs(2));
            }
        }
    };
    let mut recent = std::collections::VecDeque::new();
    let mut last_hash = String::new();
    #[cfg(target_os = "macos")]
    let mut last_change_count: Option<isize> = None;
    #[cfg(target_os = "macos")]
    let mut pending_settle: Option<(isize, u8)> = None;
    let mut last_check = Instant::now();

    loop {
        while let Ok(cmd) = cmds.try_recv() {
            match cmd {
                Cmd::Set(id, payload, ack) => {
                    if recent.contains(&id) {
                        let _ = ack.send(None);
                        continue;
                    }
                    let hash = apply(&mut clipboard, payload);
                    let applied = hash.is_some();
                    if let Some(hash) = hash {
                        last_hash = hash;
                        #[cfg(target_os = "macos")]
                        {
                            last_change_count = Some(macos_change_count());
                            pending_settle = None;
                        }
                        if recent.len() == 512 {
                            recent.pop_front();
                        }
                        recent.push_back(id);
                    }
                    let _ = ack.send(Some(applied));
                }
            }
        }

        let interval = Duration::from_millis(atoms.interval_ms());
        if last_check.elapsed() >= interval {
            last_check = Instant::now();
            #[cfg(target_os = "macos")]
            let current_change_count = {
                let cc = macos_change_count();
                if last_change_count == Some(cc) {
                    std::thread::sleep(interval.min(Duration::from_millis(50)));
                    continue;
                }
                cc
            };
            let epoch = control::lock(&state).pause_epoch;
            let outcome = poll(
                &mut clipboard,
                atoms.images(),
                atoms.max_bytes(),
                &mut last_hash,
            );
            #[cfg(target_os = "macos")]
            {
                if outcome.settled {
                    last_change_count = Some(current_change_count);
                    pending_settle = None;
                } else {
                    // clearContents() bumps changeCount before setData() finishes;
                    // retry briefly so a non-atomic write is never permanently dropped.
                    let attempts = match pending_settle {
                        Some((cc, n)) if cc == current_change_count => n.saturating_add(1),
                        _ => 1,
                    };
                    if attempts >= 5 {
                        last_change_count = Some(current_change_count);
                        pending_settle = None;
                    } else {
                        pending_settle = Some((current_change_count, attempts));
                    }
                }
            }
            if let Some(payload) = outcome.payload {
                let guard = control::lock(&state);
                if !guard.paused() && epoch == guard.pause_epoch {
                    out.send_replace(Some((epoch, payload)));
                }
            }
        }

        std::thread::sleep(interval.min(Duration::from_millis(50)));
    }
}

struct PollOutcome {
    payload: Option<ClipPayload>,
    #[cfg_attr(not(target_os = "macos"), allow(dead_code))]
    settled: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MacPasteboardKind {
    None,
    Text,
    Image,
}

enum ImagePoll {
    Payload(ClipPayload),
    Duplicate,
    OverLimit,
    ReadFailed,
}

fn is_macos_file_url_type(uti: &str) -> bool {
    matches!(
        uti,
        "public.file-url" | "NSFilenamesPboardType" | "CorePasteboardFlavorType 0x6675726C"
    )
}

fn is_macos_explicit_bitmap_type(uti: &str) -> bool {
    matches!(
        uti,
        "public.png" | "public.jpeg" | "org.webmproject.webp" | "Apple PNG pasteboard type"
    )
}

fn is_macos_image_type(uti: &str) -> bool {
    is_macos_explicit_bitmap_type(uti)
        || matches!(uti, "public.tiff" | "NeXT TIFF v4.0 pasteboard type")
}

fn is_macos_finder_icon_type(uti: &str) -> bool {
    matches!(uti, "com.apple.icns" | "com.apple.finder.noderef")
}

fn is_macos_text_type(uti: &str) -> bool {
    matches!(
        uti,
        "public.utf8-plain-text"
            | "NSStringPboardType"
            | "public.utf16-plain-text"
            | "public.utf16-external-plain-text"
    )
}

fn is_macos_rich_text_type(uti: &str) -> bool {
    matches!(
        uti,
        "public.rtf"
            | "NeXT Rich Text Format v1.0 pasteboard type"
            | "org.openxmlformats.spreadsheetml.sheet"
            | "com.microsoft.Excel.Biff12"
            | "com.apple.iWork.TSPNativeData"
            | "com.apple.notes.richtext"
    )
}

/// Decides whether a macOS pasteboard should be synced as text, image, or ignored.
/// - File URLs (Finder / received file references) are never read as text (§18).
///   Finder file copies carry `com.apple.icns` + icon `public.tiff` alongside `public.file-url`,
///   so TIFF-only previews paired with Finder icon UTIs are ignored; explicit image payloads
///   (e.g. PixPin, WeChat, QQ, Photos, Safari) are still synced as images.
/// - When both image and plain text are present without a file URL, rich-text /
///   spreadsheet copies stay text while browser/app "Copy Image" payloads sync as image.
#[allow(dead_code)]
fn choose_macos_pasteboard_kind(types: &[&str], images_enabled: bool) -> MacPasteboardKind {
    let has_file_url = types.iter().any(|t| is_macos_file_url_type(t));
    let has_explicit_bitmap = types.iter().any(|t| is_macos_explicit_bitmap_type(t));
    let has_image = types.iter().any(|t| is_macos_image_type(t));
    let has_finder_icon = types.iter().any(|t| is_macos_finder_icon_type(t));
    let has_text = types.iter().any(|t| is_macos_text_type(t));
    let has_rich_text = types.iter().any(|t| is_macos_rich_text_type(t));

    if has_file_url {
        let has_real_image = has_explicit_bitmap || (has_image && !has_finder_icon);
        return if images_enabled && has_real_image {
            MacPasteboardKind::Image
        } else {
            MacPasteboardKind::None
        };
    }
    if has_image && has_text {
        if !images_enabled || has_rich_text {
            return MacPasteboardKind::Text;
        }
        return MacPasteboardKind::Image;
    }
    if has_image {
        return if images_enabled {
            MacPasteboardKind::Image
        } else {
            MacPasteboardKind::None
        };
    }
    if has_text {
        return MacPasteboardKind::Text;
    }
    MacPasteboardKind::None
}

fn poll_text(
    clipboard: &mut Clipboard,
    max_bytes: usize,
    last_hash: &mut String,
) -> Option<ClipPayload> {
    let text = clipboard.get_text().ok()?;
    if text.is_empty() {
        return None;
    }
    let hash = hash_text(&text);
    if hash == *last_hash {
        return None;
    }
    *last_hash = hash;
    if text.len() > max_bytes {
        tracing::warn!(bytes = text.len(), "text over limit, skipped");
        return None;
    }
    Some(ClipPayload::Text { t: text })
}

fn poll_image(clipboard: &mut Clipboard, max_bytes: usize, last_hash: &mut String) -> ImagePoll {
    #[cfg(target_os = "macos")]
    let Some(image) = macos_read_image(clipboard) else {
        return ImagePoll::ReadFailed;
    };
    #[cfg(not(target_os = "macos"))]
    let Ok(image) = clipboard.get_image() else {
        return ImagePoll::ReadFailed;
    };
    let hash = pixel_hash(image.width, image.height, image.bytes.as_ref());
    if hash == *last_hash {
        return ImagePoll::Duplicate;
    }
    *last_hash = hash;
    let Some((mime, bytes, w, h)) = encode_image_for_wire(&image, max_bytes) else {
        tracing::warn!(
            width = image.width,
            height = image.height,
            "image over limit after compression, skipped"
        );
        return ImagePoll::OverLimit;
    };
    ImagePoll::Payload(ClipPayload::Image {
        mime: mime.into(),
        w,
        h,
        b64: B64.encode(bytes),
    })
}

fn poll(
    clipboard: &mut Clipboard,
    images: bool,
    max_bytes: usize,
    last_hash: &mut String,
) -> PollOutcome {
    #[cfg(target_os = "macos")]
    {
        let owned_types = macos_pasteboard_types();
        if owned_types.is_empty() {
            return PollOutcome {
                payload: None,
                settled: false,
            };
        }
        let type_refs: Vec<&str> = owned_types.iter().map(String::as_str).collect();
        let has_file_url = type_refs.iter().any(|t| is_macos_file_url_type(t));
        let has_text = type_refs.iter().any(|t| is_macos_text_type(t));
        match choose_macos_pasteboard_kind(&type_refs, images) {
            MacPasteboardKind::None => PollOutcome {
                payload: None,
                settled: true,
            },
            MacPasteboardKind::Text => PollOutcome {
                payload: poll_text(clipboard, max_bytes, last_hash),
                settled: true,
            },
            MacPasteboardKind::Image => match poll_image(clipboard, max_bytes, last_hash) {
                ImagePoll::Payload(payload) => PollOutcome {
                    payload: Some(payload),
                    settled: true,
                },
                ImagePoll::Duplicate | ImagePoll::OverLimit => PollOutcome {
                    payload: None,
                    settled: true,
                },
                ImagePoll::ReadFailed => {
                    if !has_file_url && has_text {
                        PollOutcome {
                            payload: poll_text(clipboard, max_bytes, last_hash),
                            settled: true,
                        }
                    } else {
                        PollOutcome {
                            payload: None,
                            settled: false,
                        }
                    }
                }
            },
        }
    }

    #[cfg(not(target_os = "macos"))]
    {
        if let Some(payload) = poll_text(clipboard, max_bytes, last_hash) {
            return PollOutcome {
                payload: Some(payload),
                settled: true,
            };
        }
        if !images {
            return PollOutcome {
                payload: None,
                settled: true,
            };
        }
        let payload = match poll_image(clipboard, max_bytes, last_hash) {
            ImagePoll::Payload(payload) => Some(payload),
            ImagePoll::Duplicate | ImagePoll::OverLimit | ImagePoll::ReadFailed => None,
        };
        PollOutcome {
            payload,
            settled: true,
        }
    }
}

#[cfg(target_os = "macos")]
fn macos_change_count() -> isize {
    use objc2_app_kit::NSPasteboard;
    objc2::rc::autoreleasepool(|_| NSPasteboard::generalPasteboard().changeCount())
}

#[cfg(target_os = "macos")]
fn macos_pasteboard_types() -> Vec<String> {
    use objc2_app_kit::NSPasteboard;
    objc2::rc::autoreleasepool(|_| {
        let board = NSPasteboard::generalPasteboard();
        let mut out = Vec::new();
        if let Some(items) = board.pasteboardItems() {
            if let Some(first) = items.firstObject() {
                for uti in first.types() {
                    let s = uti.to_string();
                    if !out.contains(&s) {
                        out.push(s);
                    }
                }
            }
        }
        if let Some(types) = board.types() {
            for uti in types {
                let s = uti.to_string();
                if !out.contains(&s) {
                    out.push(s);
                }
            }
        }
        out
    })
}

#[cfg(target_os = "macos")]
fn macos_image_for_type(
    pasteboard_type: &objc2_foundation::NSString,
    format: image::ImageFormat,
) -> Option<ImageData<'static>> {
    use objc2_app_kit::NSPasteboard;
    const MAX_SOURCE_IMAGE_BYTES: usize = 64 * 1024 * 1024;
    objc2::rc::autoreleasepool(|_| {
        let board = NSPasteboard::generalPasteboard();
        let data = board.dataForType(pasteboard_type)?;
        if data.length() > MAX_SOURCE_IMAGE_BYTES {
            return None;
        }
        let pixels = image::load_from_memory_with_format(&data.to_vec(), format)
            .ok()?
            .into_rgba8();
        Some(ImageData {
            width: pixels.width() as usize,
            height: pixels.height() as usize,
            bytes: pixels.into_raw().into(),
        })
    })
}

// Prefer direct PNG (fast, lossless for PixPin/browsers/screenshots), then TIFF
// via arboard, then JPEG/WebP fallbacks for producers that omit TIFF.
#[cfg(target_os = "macos")]
fn macos_read_image(clipboard: &mut Clipboard) -> Option<ImageData<'static>> {
    use objc2_app_kit::NSPasteboardTypePNG;
    use objc2_foundation::ns_string;
    macos_image_for_type(unsafe { NSPasteboardTypePNG }, image::ImageFormat::Png)
        .or_else(|| clipboard.get_image().ok())
        .or_else(|| macos_image_for_type(ns_string!("public.jpeg"), image::ImageFormat::Jpeg))
        .or_else(|| {
            macos_image_for_type(ns_string!("org.webmproject.webp"), image::ImageFormat::WebP)
        })
}

#[cfg(target_os = "macos")]
fn macos_set_text(text: &str) -> bool {
    use objc2_app_kit::{NSPasteboard, NSPasteboardTypeString};
    use objc2_foundation::NSData;
    objc2::rc::autoreleasepool(|_| {
        let board = NSPasteboard::generalPasteboard();
        // Pollers can consume the new changeCount as soon as clearContents returns.
        let data = NSData::with_bytes(text.as_bytes());
        board.clearContents();
        // The immutable AppKit pasteboard type constant is available on supported macOS versions.
        board.setData_forType(Some(&data), unsafe { NSPasteboardTypeString })
    })
}

#[cfg(target_os = "macos")]
fn macos_set_png(png: &[u8]) -> bool {
    use objc2_app_kit::{NSPasteboard, NSPasteboardTypePNG};
    use objc2_foundation::NSData;
    objc2::rc::autoreleasepool(|_| {
        let board = NSPasteboard::generalPasteboard();
        let data = NSData::with_bytes(png);
        board.clearContents();
        // The immutable AppKit pasteboard type constant is available on supported macOS versions.
        board.setData_forType(Some(&data), unsafe { NSPasteboardTypePNG })
    })
}

fn apply(clipboard: &mut Clipboard, payload: ClipPayload) -> Option<String> {
    #[cfg(target_os = "macos")]
    let _ = clipboard;
    match payload {
        ClipPayload::Text { t } => {
            let hash = hash_text(&t);
            #[cfg(target_os = "macos")]
            if !macos_set_text(&t) {
                return None;
            }
            #[cfg(not(target_os = "macos"))]
            clipboard.set_text(t).ok()?;
            Some(hash)
        }
        ClipPayload::Image { b64, mime, .. } => {
            let raw = B64.decode(b64.as_bytes()).ok()?;
            let decoded = image::load_from_memory(&raw).ok()?;
            let rgba = decoded.to_rgba8();
            let (w, h) = rgba.dimensions();
            let hash = pixel_hash(w as usize, h as usize, rgba.as_raw());
            #[cfg(target_os = "macos")]
            {
                let png_owned;
                let png_bytes: &[u8] = if mime.eq_ignore_ascii_case("image/png") {
                    &raw
                } else {
                    let mut out = Vec::new();
                    image::DynamicImage::ImageRgba8(rgba)
                        .write_to(&mut std::io::Cursor::new(&mut out), image::ImageFormat::Png)
                        .ok()?;
                    png_owned = out;
                    &png_owned
                };
                if !macos_set_png(png_bytes) {
                    return None;
                }
                Some(hash)
            }
            #[cfg(not(target_os = "macos"))]
            {
                let _ = mime;
                clipboard
                    .set_image(ImageData {
                        width: w as usize,
                        height: h as usize,
                        bytes: rgba.into_raw().into(),
                    })
                    .ok()?;
                Some(hash)
            }
        }
    }
}

#[cfg(test)]
fn encode_png(image: &ImageData<'_>) -> Option<(Vec<u8>, u32, u32)> {
    let w = u32::try_from(image.width).ok()?;
    let h = u32::try_from(image.height).ok()?;
    let buffer = image::RgbaImage::from_raw(w, h, image.bytes.to_vec())?;
    let mut out = Vec::new();
    image::DynamicImage::ImageRgba8(buffer)
        .write_to(&mut std::io::Cursor::new(&mut out), image::ImageFormat::Png)
        .ok()?;
    Some((out, w, h))
}

fn flatten_alpha_on_white(rgba: &image::RgbaImage) -> image::RgbImage {
    let (w, h) = rgba.dimensions();
    let mut rgb = image::RgbImage::new(w, h);
    for (dst, src) in rgb.pixels_mut().zip(rgba.pixels()) {
        let a = u16::from(src[3]);
        let inv = 255 - a;
        dst[0] = ((u16::from(src[0]) * a + 255 * inv) / 255) as u8;
        dst[1] = ((u16::from(src[1]) * a + 255 * inv) / 255) as u8;
        dst[2] = ((u16::from(src[2]) * a + 255 * inv) / 255) as u8;
    }
    rgb
}

fn encode_jpeg(rgba: &image::RgbaImage, quality: u8) -> Option<Vec<u8>> {
    let rgb = flatten_alpha_on_white(rgba);
    let mut out = Vec::new();
    let mut encoder = image::codecs::jpeg::JpegEncoder::new_with_quality(&mut out, quality);
    encoder.encode_image(&rgb).ok()?;
    Some(out)
}

/// Compresses desktop clipboard images to fit the JSON plaintext budget (after base64 expansion):
/// 1) lossless PNG, 2) lossless WebP, 3) high-quality JPEG (q=92 -> q=86), 4) aspect-ratio resize.
fn encode_image_for_wire(
    image: &ImageData<'_>,
    max_plaintext_bytes: usize,
) -> Option<(&'static str, Vec<u8>, u32, u32)> {
    let w = u32::try_from(image.width).ok()?;
    let h = u32::try_from(image.height).ok()?;
    if w == 0 || h == 0 {
        return None;
    }
    let max_image_bytes = max_plaintext_bytes.saturating_sub(512).max(1024) * 3 / 4;
    let buffer = image::RgbaImage::from_raw(w, h, image.bytes.to_vec())?;
    let pixels = u64::from(w) * u64::from(h);

    if pixels <= 4_000_000 {
        let dynamic = image::DynamicImage::ImageRgba8(buffer.clone());
        let mut png = Vec::new();
        if dynamic
            .write_to(&mut std::io::Cursor::new(&mut png), image::ImageFormat::Png)
            .is_ok()
            && png.len() <= max_image_bytes
        {
            return Some(("image/png", png, w, h));
        }
        let mut webp = Vec::new();
        if dynamic
            .write_to(
                &mut std::io::Cursor::new(&mut webp),
                image::ImageFormat::WebP,
            )
            .is_ok()
            && webp.len() <= max_image_bytes
        {
            return Some(("image/webp", webp, w, h));
        }
    }

    let mut current = if w.max(h) > 2560 {
        let ratio = 2560.0 / f64::from(w.max(h));
        let nw = (f64::from(w) * ratio).round().max(1.0) as u32;
        let nh = (f64::from(h) * ratio).round().max(1.0) as u32;
        image::imageops::resize(&buffer, nw, nh, image::imageops::FilterType::Triangle)
    } else {
        buffer
    };

    for quality in [92u8, 86u8] {
        if let Some(jpeg) = encode_jpeg(&current, quality) {
            if jpeg.len() <= max_image_bytes {
                let (cw, ch) = current.dimensions();
                return Some(("image/jpeg", jpeg, cw, ch));
            }
        }
    }

    loop {
        let (cw, ch) = current.dimensions();
        let jpeg = encode_jpeg(&current, 88)?;
        if jpeg.len() <= max_image_bytes {
            return Some(("image/jpeg", jpeg, cw, ch));
        }
        if cw <= 240 && ch <= 240 {
            return None;
        }
        let ratio = ((max_image_bytes as f64 / jpeg.len() as f64).sqrt()).clamp(0.45, 0.85) * 0.92;
        let nw = ((f64::from(cw) * ratio) as u32)
            .max(1)
            .min(cw.saturating_sub(1).max(1));
        let nh = ((f64::from(ch) * ratio) as u32)
            .max(1)
            .min(ch.saturating_sub(1).max(1));
        current = image::imageops::resize(&current, nw, nh, image::imageops::FilterType::Triangle);
    }
}

fn hash_text(text: &str) -> String {
    hash_bytes(text.as_bytes())
}

fn pixel_hash(width: usize, height: usize, bytes: &[u8]) -> String {
    let mut digest = Sha256::new();
    digest.update(width.to_le_bytes());
    digest.update(height.to_le_bytes());
    digest.update(bytes);
    format!("{:x}", digest.finalize())
}

fn hash_bytes(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    digest.iter().map(|b| format!("{b:02x}")).collect()
}

fn urlencode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn checkerboard(w: u32, h: u32) -> Vec<u8> {
        let mut buf = Vec::with_capacity((w * h * 4) as usize);
        for y in 0..h {
            for x in 0..w {
                buf.extend_from_slice(&[(x % 256) as u8, (y % 256) as u8, 200, 255]);
            }
        }
        buf
    }

    /// Exercises the risky half of the image path without a relay: arboard's
    /// ImageData (Cow<[u8]>) -> PNG -> image 0.25 decode -> RGBA, i.e. exactly
    /// what encode_png and apply() do at runtime.
    #[test]
    fn image_roundtrip_through_png() {
        let (w, h) = (7u32, 5u32);
        let raw = checkerboard(w, h);
        let src = ImageData {
            width: w as usize,
            height: h as usize,
            bytes: raw.into(),
        };

        let (png, ow, oh) = encode_png(&src).expect("encode_png");
        assert_eq!((ow, oh), (w, h));
        assert_eq!(&png[..8], &[0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a]);

        let decoded = image::load_from_memory(&png).expect("decode png");
        let rgba = decoded.to_rgba8();
        assert_eq!(rgba.dimensions(), (w, h));
        let back = ImageData {
            width: w as usize,
            height: h as usize,
            bytes: rgba.into_raw().into(),
        };
        assert_eq!(back.bytes.len(), (w * h * 4) as usize);
    }

    #[test]
    fn decodes_webp_image_payload_bytes() {
        let pixels = checkerboard(8, 6);
        let buffer = image::RgbaImage::from_raw(8, 6, pixels.clone()).unwrap();
        let mut encoded = Vec::new();
        image::DynamicImage::ImageRgba8(buffer)
            .write_to(
                &mut std::io::Cursor::new(&mut encoded),
                image::ImageFormat::WebP,
            )
            .unwrap();
        let decoded = image::load_from_memory(&encoded).unwrap().to_rgba8();
        assert_eq!(decoded.dimensions(), (8, 6));
        assert_eq!(decoded.into_raw(), pixels);
    }

    #[test]
    fn encode_image_for_wire_keeps_small_png_and_compresses_large_images() {
        let small = ImageData {
            width: 8,
            height: 6,
            bytes: checkerboard(8, 6).into(),
        };
        let (mime, bytes, w, h) = encode_image_for_wire(&small, 2 * 1024 * 1024).unwrap();
        assert_eq!(mime, "image/png");
        assert_eq!((w, h), (8, 6));
        assert!(!bytes.is_empty());

        // High-entropy image that exceeds a tight 24 KiB budget as lossless PNG/WebP,
        // verifying automatic JPEG/resize fallback fits cleanly under budget.
        let (lw, lh) = (320u32, 240u32);
        let mut noisy = Vec::with_capacity((lw * lh * 4) as usize);
        let mut state: u32 = 0x1234_5678;
        for _ in 0..(lw * lh) {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            noisy.push((state >> 24) as u8);
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            noisy.push((state >> 24) as u8);
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            noisy.push((state >> 24) as u8);
            noisy.push(255);
        }
        let large = ImageData {
            width: lw as usize,
            height: lh as usize,
            bytes: noisy.into(),
        };
        let budget = 64 * 1024;
        let (mime, bytes, ow, oh) = encode_image_for_wire(&large, budget).unwrap();
        assert_eq!(mime, "image/jpeg");
        assert!(ow <= lw && oh <= lh);
        let payload = ClipPayload::Image {
            mime: mime.into(),
            w: ow,
            h: oh,
            b64: B64.encode(&bytes),
        };
        assert!(serde_json::to_vec(&payload).unwrap().len() <= budget);
        let decoded = image::load_from_memory(&bytes).unwrap().to_rgba8();
        assert_eq!(decoded.dimensions(), (ow, oh));
    }

    #[test]
    fn encode_png_rejects_wrong_buffer_length() {
        let src = ImageData {
            width: 4,
            height: 4,
            bytes: vec![0u8; 10].into(),
        };
        assert!(encode_png(&src).is_none());
    }

    #[test]
    fn urlencode_escapes_non_unreserved_bytes() {
        assert_eq!(urlencode("mac-book_1.2~beta"), "mac-book_1.2~beta");
        assert_eq!(urlencode("a b/c"), "a%20b%2Fc");
    }

    #[test]
    fn hash_is_stable_and_hex() {
        let h = hash_text("hello");
        assert_eq!(h.len(), 64);
        assert_eq!(h, hash_text("hello"));
        assert_ne!(h, hash_text("hellO"));
        assert!(h.chars().all(|c| c.is_ascii_hexdigit()));
    }

    #[test]
    fn describe_text_event_uses_a_safe_preview() {
        let payload = ClipPayload::Text {
            t: "汉".repeat(60)
        };
        let event = describe(&payload, "out", Some("mac".to_string()), None);
        assert_eq!(event.kind, "text");
        assert_eq!(event.dir, "out");
        assert_eq!(event.bytes, "汉".repeat(60).len());
        assert_eq!(event.preview.chars().count(), control::PREVIEW_CHARS);
        assert_eq!(event.device.as_deref(), Some("mac"));
        assert!(event.error.is_none());
    }

    #[test]
    fn describe_image_event_reports_real_bytes() {
        let payload = ClipPayload::Image {
            mime: "image/png".to_string(),
            w: 2560,
            h: 1440,
            b64: B64.encode([1u8, 2, 3, 4]),
        };
        let event = describe(&payload, "in", None, None);
        assert_eq!(event.kind, "image");
        assert_eq!(event.bytes, 4);
        assert_eq!(event.preview, "图片 2560x1440 PNG");
    }

    #[test]
    fn env_flag_reads_common_forms() {
        std::env::set_var("CLIPRELAY_TEST_FLAG", "off");
        assert_eq!(env_flag("CLIPRELAY_TEST_FLAG"), Some(false));
        std::env::set_var("CLIPRELAY_TEST_FLAG", "On");
        assert_eq!(env_flag("CLIPRELAY_TEST_FLAG"), Some(true));
        std::env::set_var("CLIPRELAY_TEST_FLAG", "maybe");
        assert_eq!(env_flag("CLIPRELAY_TEST_FLAG"), None);
        assert_eq!(env_flag("CLIPRELAY_TEST_FLAG_MISSING"), None);
        std::env::remove_var("CLIPRELAY_TEST_FLAG");
    }

    #[test]
    fn macos_pasteboard_kind_syncs_pixpin_and_browser_images_without_leaking_file_urls() {
        // Real PixPin screenshot payload: file-url + png + tiff + metadata.
        let pixpin = [
            "public.file-url",
            "public.png",
            "public.tiff",
            "com.depthpicture.pixpin.metadata",
        ];
        assert_eq!(
            choose_macos_pasteboard_kind(&pixpin, true),
            MacPasteboardKind::Image
        );
        // When images are disabled, file-url payloads must never fall back to text.
        assert_eq!(
            choose_macos_pasteboard_kind(&pixpin, false),
            MacPasteboardKind::None
        );

        // Finder copy or TransfersTab "copy file reference": file-url without bitmap data,
        // or Finder file icon TIFF accompanied by com.apple.icns.
        let finder_file = [
            "public.file-url",
            "NSFilenamesPboardType",
            "public.utf8-plain-text",
        ];
        assert_eq!(
            choose_macos_pasteboard_kind(&finder_file, true),
            MacPasteboardKind::None
        );
        let finder_file_with_icon = [
            "public.file-url",
            "NSFilenamesPboardType",
            "com.apple.icns",
            "public.tiff",
        ];
        assert_eq!(
            choose_macos_pasteboard_kind(&finder_file_with_icon, true),
            MacPasteboardKind::None
        );

        // Safari "Copy Image": TIFF + flat-rtfd attachment + URL plain text.
        let safari_img = [
            "public.tiff",
            "com.apple.flat-rtfd",
            "public.utf8-plain-text",
        ];
        assert_eq!(
            choose_macos_pasteboard_kind(&safari_img, true),
            MacPasteboardKind::Image
        );

        // Browser / chat "Copy Image" with accompanying image URL or alt text.
        let browser_img = ["public.png", "public.utf8-plain-text", "public.html"];
        assert_eq!(
            choose_macos_pasteboard_kind(&browser_img, true),
            MacPasteboardKind::Image
        );
        assert_eq!(
            choose_macos_pasteboard_kind(&browser_img, false),
            MacPasteboardKind::Text
        );

        // Spreadsheet / rich-text selection that also includes a preview TIFF must stay text.
        let office_cells = [
            "public.utf8-plain-text",
            "public.rtf",
            "public.html",
            "public.tiff",
        ];
        assert_eq!(
            choose_macos_pasteboard_kind(&office_cells, true),
            MacPasteboardKind::Text
        );

        // Plain text and pure image cases.
        assert_eq!(
            choose_macos_pasteboard_kind(&["public.utf8-plain-text"], true),
            MacPasteboardKind::Text
        );
        assert_eq!(
            choose_macos_pasteboard_kind(&["public.jpeg"], true),
            MacPasteboardKind::Image
        );
    }
}

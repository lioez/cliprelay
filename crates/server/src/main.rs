//! ClipRelay relay server.
//!
//! Room model: one bearer token == one room. The server never stores a token,
//! only its sha256 prefix (the room id), and never sees plaintext: clients seal
//! payloads with a key derived from (passphrase, token).
//!
//! Deliberately stateless on disk: the only state is "last blob per room", kept
//! in memory so a device that reconnects (phone killed in background) still
//! receives the most recent clipboard value.

mod diagnostics;
mod managed;
mod temp;
mod temp_web;
mod transfers;

use std::{collections::HashMap, net::SocketAddr, sync::Arc, time::Duration};

use axum::{
    extract::{
        ws::{CloseFrame, Message, WebSocket, WebSocketUpgrade},
        DefaultBodyLimit, Query, Request, State,
    },
    http::{HeaderMap, StatusCode},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
    Router,
};
use cliprelay_protocol::{now_ms, room_id, Frame, FrameType, PROTOCOL_VERSION};
use futures_util::{Sink, SinkExt, StreamExt};
use tokio::sync::{watch, Mutex};

const DEFAULT_PORT: u16 = 8080;
const DEFAULT_MAX_BLOB_BYTES: usize = 8 * 1024 * 1024;
const PING_INTERVAL: Duration = Duration::from_secs(25);

struct Peer {
    clipboard: watch::Sender<Option<Arc<Frame>>>,
    events: tokio::sync::mpsc::Sender<Arc<Frame>>,
}

#[derive(Default)]
struct Room {
    seq: u64,
    /// Last value in the room. Deliberately survives an empty peer set: a
    /// single-device room (phone killed by its battery manager) must still get
    /// the value that arrived while it was gone.
    latest: Option<Arc<Frame>>,
    /// Unix ms of the last connect or push. Used to expire cold rooms.
    last_activity: i64,
    peers: HashMap<String, Peer>,
}

impl Room {
    fn welcome(&self) -> Frame {
        Frame::welcome(self.seq, self.latest.as_deref())
    }
}

/// Cold rooms (no peers) keep their last value for this long, then are dropped.
const ROOM_TTL_MS: i64 = 24 * 60 * 60 * 1000;
const PRUNE_INTERVAL: Duration = Duration::from_secs(10 * 60);
const TEMP_PRUNE_INTERVAL: Duration = Duration::from_secs(30);

struct App {
    transfers: transfers::Transfers,
    rooms: Mutex<HashMap<String, Room>>,
    managed: managed::Managed,
    diagnostics: diagnostics::Reports,
    temp: Arc<temp::TempState>,
    max_blob_bytes: usize,
    /// Process start, for the read-only /status card.
    started: std::time::Instant,
    /// Unix ms of the most recent fan-out, or 0 when nothing has been relayed
    /// since this process started. Deliberately aggregate: no room ids, no
    /// device names, so /status can stay unauthenticated.
    last_fanout_ms: std::sync::atomic::AtomicI64,
}

#[tokio::main]
async fn main() {
    // This binary has no argument parser on purpose, but --version / --help are
    // handled explicitly: a deploy script that runs "cliprelay-server --version"
    // would otherwise start a relay and hang the script.
    for arg in std::env::args().skip(1) {
        match arg.as_str() {
            "--version" | "-V" => {
                println!("cliprelay-server {}", env!("CARGO_PKG_VERSION"));
                return;
            }
            "--help" | "-h" => {
                println!(
                    "cliprelay-server {}\n\nEnv: CLIPRELAY_BIND, CLIPRELAY_PORT, CLIPRELAY_MAX_BLOB_BYTES, CLIPRELAY_ROOM_STATE, RUST_LOG\nServes GET /healthz, GET /ws?device=NAME",
                    env!("CARGO_PKG_VERSION")
                );
                return;
            }
            _ => {}
        }
    }

    use tracing_subscriber::{prelude::*, EnvFilter};
    let journal = cliprelay_diagnostics::directory("cliprelay-server");
    let console = tracing_subscriber::fmt::layer().with_filter(
        EnvFilter::try_from_default_env().unwrap_or_else(|_| "cliprelay_server=info".into()),
    );
    tracing_subscriber::registry()
        .with(console)
        .with(cliprelay_diagnostics::Journal::new(journal.clone()))
        .init();
    cliprelay_diagnostics::install_panic_hook();

    let port = std::env::var("CLIPRELAY_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(DEFAULT_PORT);
    let bind = std::env::var("CLIPRELAY_BIND").unwrap_or_else(|_| "0.0.0.0".to_string());
    let max_blob_bytes = std::env::var("CLIPRELAY_MAX_BLOB_BYTES")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(DEFAULT_MAX_BLOB_BYTES)
        .min(DEFAULT_MAX_BLOB_BYTES);

    let app = Arc::new(App {
        transfers: Default::default(),
        rooms: Mutex::new(HashMap::new()),
        diagnostics: diagnostics::Reports::new(journal),
        managed: managed::Managed::load(std::env::var_os("CLIPRELAY_ROOM_STATE").map(Into::into))
            .expect("cannot load room management state"),
        temp: Arc::new(temp::TempState::from_env(max_blob_bytes)),
        max_blob_bytes,
        started: std::time::Instant::now(),
        last_fanout_ms: std::sync::atomic::AtomicI64::new(0),
    });

    // Auth runs as a route layer, not as the first line of `ws_handler`, so a
    // plain HTTP GET /ws (no Upgrade header) still answers 401/400 instead of
    // the bare 400 `WebSocketUpgrade` rejects with before the handler runs.
    let ws_routes = Router::new()
        .route("/ws", get(ws_handler))
        .route_layer(middleware::from_fn(require_token));

    let router = Router::new()
        .route(
            "/v2/transfers",
            post(transfers::handle).layer(DefaultBodyLimit::max(1100000)),
        )
        .route("/v2/rooms", post(managed::manage))
        .route("/v2/ws", get(managed_ws))
        .route(
            "/v2/diagnostics",
            post(diagnostics::ingest)
                .get(diagnostics::room_reports)
                .layer(DefaultBodyLimit::max(24 * 1024)),
        )
        .route("/healthz", get(|| async { "ok" }))
        .route("/status", get(status))
        .route("/", get(root))
        .merge(temp::router())
        .merge(temp_web::router())
        .merge(ws_routes)
        .with_state(Arc::clone(&app));

    let addr: SocketAddr = format!("{bind}:{port}")
        .parse()
        .expect("invalid bind address");
    tracing::info!(
        %addr,
        max_blob_bytes,
        temp_mode = app.temp.config.mode.as_str(),
        protocol = PROTOCOL_VERSION,
        "cliprelay server listening"
    );

    tokio::spawn(prune_rooms(Arc::clone(&app)));
    tokio::spawn(prune_temp(Arc::clone(&app)));
    let diagnostics_port = std::env::var("CLIPRELAY_DIAGNOSTICS_PORT")
        .ok()
        .and_then(|value| value.parse::<u16>().ok())
        .unwrap_or(8081);
    if diagnostics_port > 0 {
        tokio::spawn(diagnostics::serve_local(Arc::clone(&app), diagnostics_port));
    }

    let listener = tokio::net::TcpListener::bind(addr)
        .await
        .expect("failed to bind listener");
    axum::serve(listener, router)
        .with_graceful_shutdown(shutdown_signal())
        .await
        .expect("server error");
}

async fn root() -> impl IntoResponse {
    format!(
        "cliprelay relay v{PROTOCOL_VERSION}
GET /ws?device=NAME
Authorization: Bearer <room-token>
"
    )
}

/// Read-only aggregate view for dashboards. Intentionally unauthenticated, so
/// it must never leak room ids, tokens or device names: counts and timestamps
/// only. Keeping the fields flat and stable makes it trivial to scrape.
async fn status(State(app): State<Arc<App>>) -> impl IntoResponse {
    let (rooms, online_devices, last_activity) = {
        let rooms = app.rooms.lock().await;
        let online: usize = rooms.values().map(|r| r.peers.len()).sum();
        let last = rooms.values().map(|r| r.last_activity).max().unwrap_or(0);
        (rooms.len(), online, last)
    };
    let last_fanout = app
        .last_fanout_ms
        .load(std::sync::atomic::Ordering::Relaxed);
    let now = now_ms();

    let body = serde_json::json!({
        "service": "cliprelay-server",
        "version": env!("CARGO_PKG_VERSION"),
        "protocol": PROTOCOL_VERSION,
        "uptime_s": app.started.elapsed().as_secs(),
        "rooms": rooms,
        "online_devices": online_devices,
        "max_blob_bytes": app.max_blob_bytes,
        // 0 == nothing relayed since process start
        "last_fanout_ms": last_fanout,
        "last_fanout_ago_s": if last_fanout == 0 { None } else { Some((now - last_fanout) / 1000) },
        "last_activity_ago_s": if last_activity == 0 { None } else { Some((now - last_activity) / 1000) },
    });

    (
        [(axum::http::header::CONTENT_TYPE, "application/json")],
        body.to_string(),
    )
}

async fn shutdown_signal() {
    let _ = tokio::signal::ctrl_c().await;
    tracing::info!("shutting down");
}

pub(crate) fn client_ip(headers: &HeaderMap) -> Option<String> {
    for name in ["cf-connecting-ip", "x-real-ip", "x-forwarded-for"] {
        if let Some(raw) = headers.get(name).and_then(|v| v.to_str().ok()) {
            let candidate = raw.split(',').next().unwrap_or("").trim();
            if let Ok(addr) = candidate.parse::<std::net::IpAddr>() {
                return Some(addr.to_string());
            }
        }
    }
    None
}

fn bearer(headers: &HeaderMap) -> Option<String> {
    if let Some(v) = headers.get(axum::http::header::AUTHORIZATION) {
        if let Ok(s) = v.to_str() {
            if let Some(rest) = s.strip_prefix("Bearer ") {
                let t = rest.trim();
                if !t.is_empty() {
                    return Some(t.to_string());
                }
            }
        }
    }
    None
}

/// Shared bearer-token gate for the websocket route.
///
/// Runs before `WebSocketUpgrade` is extracted so that an unauthenticated
/// request never reaches the upgrade path and always sees 401.
async fn require_token(req: Request, next: Next) -> Response {
    if Query::<HashMap<String, String>>::try_from_uri(req.uri())
        .is_ok_and(|params| params.contains_key("token"))
    {
        return (StatusCode::UNAUTHORIZED, "use the Authorization header").into_response();
    }
    match bearer(req.headers()) {
        Some(token) if token.len() >= 16 => next.run(req).await,
        Some(_) => (StatusCode::BAD_REQUEST, "token must be at least 16 chars").into_response(),
        None => (StatusCode::UNAUTHORIZED, "missing bearer token").into_response(),
    }
}

async fn ws_handler(
    ws: WebSocketUpgrade,
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> impl IntoResponse {
    let Some(token) = bearer(&headers) else {
        return (StatusCode::UNAUTHORIZED, "missing bearer token").into_response();
    };
    if token.starts_with("m2.") {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    if token.len() < 16 {
        return (StatusCode::BAD_REQUEST, "token must be at least 16 chars").into_response();
    }
    let device = query
        .get("device")
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty() && s.len() <= 64)
        .unwrap_or_else(|| "unknown".to_string());

    let room = room_id(&token);
    ws.max_message_size(app.max_blob_bytes.saturating_add(64 * 1024))
        .on_upgrade(move |socket| handle_socket(socket, app, room.clone(), device, None, room))
        .into_response()
}

async fn managed_ws(
    ws: WebSocketUpgrade,
    State(app): State<Arc<App>>,
    headers: HeaderMap,
) -> Response {
    let Some(token) = bearer(&headers) else {
        return StatusCode::UNAUTHORIZED.into_response();
    };
    let Ok((room, member, diagnostic_scope)) = app.managed.admit(&token).await else {
        return StatusCode::UNAUTHORIZED.into_response();
    };
    app.managed.record_ip(&member.id, client_ip(&headers)).await;
    ws.max_message_size(app.max_blob_bytes.saturating_add(64 * 1024))
        .on_upgrade(move |socket| {
            handle_socket(
                socket,
                app,
                managed::relay_key(&room),
                member.device,
                Some((member.id, token)),
                diagnostic_scope,
            )
        })
        .into_response()
}

async fn handle_socket(
    socket: WebSocket,
    app: Arc<App>,
    room: String,
    device: String,
    membership: Option<(String, String)>,
    diagnostic_scope: String,
) {
    let (mut sink, mut stream) = socket.split();
    let (tx, mut rx) = watch::channel(None);
    let (event_tx, mut event_rx) = tokio::sync::mpsc::channel(32);
    let peer_owner = membership.as_ref().map_or(device.as_str(), |(id, _)| id);
    let peer_id = format!("{peer_owner}#{}", cliprelay_protocol::random_id());

    let (welcome, peers) = {
        let _admission = if let Some((_, token)) = &membership {
            let Some(guard) = managed::admission_guard(&app, token).await else {
                return;
            };
            Some(guard)
        } else {
            None
        };
        let mut rooms = app.rooms.lock().await;
        if rooms.values().map(|room| room.peers.len()).sum::<usize>() >= 64 {
            return;
        }
        if rooms.len() >= 128 && !rooms.contains_key(&room) {
            let cold = rooms
                .iter()
                .filter(|(_, r)| r.peers.is_empty())
                .min_by_key(|(_, r)| r.last_activity)
                .map(|(key, _)| key.clone());
            if let Some(key) = cold {
                rooms.remove(&key);
            } else {
                return;
            }
        }
        let entry = rooms.entry(room.clone()).or_default();
        entry.peers.insert(
            peer_id.clone(),
            Peer {
                clipboard: tx,
                events: event_tx,
            },
        );
        entry.last_activity = now_ms();
        (entry.welcome(), entry.peers.len())
    };

    tracing::info!(%room, %device, peers, "peer connected");

    if send_frame(&mut sink, &welcome).await.is_err() {
        unregister(&app, &room, &peer_id).await;
        return;
    }

    let mut ping = tokio::time::interval(PING_INTERVAL);
    ping.tick().await;
    let mut last_pong = tokio::time::Instant::now();

    loop {
        tokio::select! {
            incoming = stream.next() => {
                let Some(Ok(msg)) = incoming else { break };
                match msg {
                    Message::Text(text) => {
                        match serde_json::from_str::<Frame>(text.as_str()) {
                            Ok(frame) => {
                                if let Err(reason) = dispatch(&app, &room, &device, &peer_id, frame).await {
                                    tracing::warn!(fault = "clipboard_frame_rejected", "clipboard frame rejected");
                                    app.diagnostics.room_fault(&diagnostic_scope, "clipboard_frame_rejected").await;
                                    let _ = send_frame(&mut sink, &Frame::error(reason)).await;
                                }
                            }
                            Err(e) => {
                                tracing::warn!(fault = "invalid_clipboard_frame", "invalid clipboard frame");
                                app.diagnostics.room_fault(&diagnostic_scope, "invalid_clipboard_frame").await;
                                let _ = send_frame(&mut sink, &Frame::error(format!("bad json: {e}"))).await;
                            }
                        }
                    }
                    Message::Ping(payload) => {
                        let Ok(()) = send_message(&mut sink, Message::Pong(payload)).await else { break };
                    }
                    Message::Pong(_) => last_pong = tokio::time::Instant::now(),
                    Message::Close(_) => break,
                    _ => {}
                }
            }
            outbound = rx.changed() => {
                if outbound.is_err() || rx.has_changed().is_err() {
                    if membership.is_some() {
                        let _ = send_message(&mut sink, Message::Close(Some(CloseFrame {
                            code: 4003,
                            reason: "membership revoked".into(),
                        }))).await;
                    }
                    break;
                }
                let Some(frame) = rx.borrow_and_update().clone() else { continue };
                if send_frame(&mut sink, &frame).await.is_err() {
                    break;
                }
            }
            event = event_rx.recv() => {
                let Some(frame) = event else { continue };
                if send_frame(&mut sink, &frame).await.is_err() {
                    break;
                }
            }
            _ = ping.tick() => {
                if last_pong.elapsed() > PING_INTERVAL * 2 { break; }
                if send_message(&mut sink, Message::Ping(Vec::new().into())).await.is_err() {
                    break;
                }
            }
        }
    }

    unregister(&app, &room, &peer_id).await;
    tracing::info!(%room, %device, "peer disconnected");
}

async fn dispatch(
    app: &Arc<App>,
    room: &str,
    device: &str,
    peer_id: &str,
    mut frame: Frame,
) -> Result<(), String> {
    if frame.v != PROTOCOL_VERSION {
        return Err(format!("unsupported protocol version {}", frame.v));
    }
    match frame.kind {
        FrameType::Push => {
            let Some(blob) = frame.blob.as_ref() else {
                return Err("push without blob".into());
            };
            if blob.wire_len() > app.max_blob_bytes {
                return Err(format!(
                    "payload too large: {} > {} bytes",
                    blob.wire_len(),
                    app.max_blob_bytes
                ));
            }
            let mut rooms = app.rooms.lock().await;
            if frame.id.len() > 64 {
                return Err("frame id too long".into());
            }
            frame.error = None;
            let bytes = blob.wire_len();
            let mut cached: usize = rooms
                .iter()
                .filter(|(key, _)| key.as_str() != room)
                .filter_map(|(_, r)| r.latest.as_ref()?.blob.as_ref())
                .map(|b| b.wire_len())
                .sum();
            while cached.saturating_add(bytes) > 128 * 1024 * 1024 {
                let cold = rooms
                    .iter()
                    .filter(|(_, r)| r.peers.is_empty())
                    .min_by_key(|(_, r)| r.last_activity)
                    .map(|(key, _)| key.clone());
                let Some(key) = cold else {
                    return Err("relay cache full".into());
                };
                if let Some(old) = rooms.remove(&key).and_then(|r| r.latest) {
                    cached -= old.blob.as_ref().map_or(0, |b| b.wire_len());
                }
            }
            let entry = rooms.get_mut(room).ok_or("room closed")?;
            if !entry.peers.contains_key(peer_id) {
                return Err("connection removed".into());
            }
            entry.seq += 1;
            let seq = entry.seq;
            frame.seq = Some(seq);
            frame.device = Some(device.to_string());
            let frame = Arc::new(frame);
            entry.latest = Some(frame.clone());
            entry.last_activity = now_ms();
            for (id, peer) in entry.peers.iter() {
                if id != peer_id {
                    peer.clipboard.send_replace(Some(frame.clone()));
                }
            }
            drop(rooms);
            app.last_fanout_ms
                .store(now_ms(), std::sync::atomic::Ordering::Relaxed);
            tracing::debug!(%room, %device, seq, bytes, "fan-out");
            Ok(())
        }
        FrameType::Pong => Ok(()),
        other => Err(format!("unexpected frame type {other:?}")),
    }
}

async fn send_frame<S>(sink: &mut S, frame: &Frame) -> Result<(), ()>
where
    S: Sink<Message> + Unpin,
{
    let text = serde_json::to_string(frame).map_err(|_| ())?;
    send_message(sink, Message::Text(text.into())).await
}

async fn send_message<S: Sink<Message> + Unpin>(sink: &mut S, message: Message) -> Result<(), ()> {
    tokio::time::timeout(PING_INTERVAL, sink.send(message))
        .await
        .map_err(|_| ())?
        .map_err(|_| ())
}

/// Drops empty rooms whose last activity is older than ROOM_TTL_MS, so an
/// abandoned token cannot pin memory forever.
async fn prune_rooms(app: Arc<App>) {
    let mut ticker = tokio::time::interval(PRUNE_INTERVAL);
    ticker.tick().await;
    loop {
        ticker.tick().await;
        let now = now_ms();
        app.transfers.prune().await;
        app.managed.prune(&app, now).await;
        let mut rooms = app.rooms.lock().await;
        let before = rooms.len();
        rooms.retain(|_, r| !r.peers.is_empty() || now - r.last_activity < ROOM_TTL_MS);
        let after = rooms.len();
        if before != after {
            tracing::info!(
                dropped = before - after,
                remaining = after,
                "pruned cold rooms"
            );
        }
    }
}

/// Independent lightweight sweep for volatile v3 temp sessions so expired
/// unconfirmed slots and handoffs are reclaimed promptly without speeding up
/// persistent room pruning.
async fn prune_temp(app: Arc<App>) {
    let mut ticker = tokio::time::interval(TEMP_PRUNE_INTERVAL);
    ticker.tick().await;
    loop {
        ticker.tick().await;
        app.temp.prune().await;
    }
}

async fn unregister(app: &Arc<App>, room: &str, peer_id: &str) {
    let mut rooms = app.rooms.lock().await;
    if let Some(entry) = rooms.get_mut(room) {
        entry.peers.remove(peer_id);
        entry.last_activity = now_ms();
        // Never drop latest here: the point of the in-memory cache is the
        // "phone was killed, reconnect, catch up" path. Cold-room expiry is the
        // pruner's job, not the disconnect path's.
    }
}

/// Sends a non-blocking directed transfer-event hint to matching member sockets
/// in a managed room without touching clipboard seq/latest.
pub(crate) async fn notify_transfer_members(
    app: &Arc<App>,
    room_id: &str,
    transfer_id: &str,
    event: &str,
    targets: &[String],
    exclude_member: Option<&str>,
) {
    let key = managed::relay_key(room_id);
    let frame = Arc::new(Frame::transfer_event(transfer_id, event));
    let rooms = app.rooms.lock().await;
    let Some(entry) = rooms.get(&key) else {
        return;
    };
    for (peer_id, peer) in entry.peers.iter() {
        let Some((member_id, _)) = peer_id.split_once('#') else {
            continue;
        };
        if exclude_member == Some(member_id) {
            continue;
        }
        if targets.is_empty() || targets.iter().any(|t| t == member_id) {
            let _ = peer.events.try_send(frame.clone());
        }
    }
}

#[cfg(test)]
mod transfer_event_tests {
    use super::*;

    #[tokio::test]
    async fn directed_transfer_event_isolates_third_party_and_preserves_clipboard() {
        let app = Arc::new(App {
            transfers: Default::default(),
            rooms: Mutex::new(HashMap::new()),
            managed: managed::Managed::load(None).expect("load managed"),
            diagnostics: diagnostics::Reports::new(None),
            temp: Arc::new(temp::TempState::new(
                temp::TempConfig::default(),
                Arc::new(temp::SystemClock),
            )),
            max_blob_bytes: DEFAULT_MAX_BLOB_BYTES,
            started: std::time::Instant::now(),
            last_fanout_ms: std::sync::atomic::AtomicI64::new(0),
        });
        let room_id = "1ba3dd5fc35a135184d364180f517d41";
        let key = managed::relay_key(room_id);
        let (clip_a, _) = watch::channel(None);
        let (ev_a, mut rx_a) = tokio::sync::mpsc::channel(8);
        let (clip_b, _) = watch::channel(None);
        let (ev_b, mut rx_b) = tokio::sync::mpsc::channel(8);
        let (clip_c, _) = watch::channel(None);
        let (ev_c, mut rx_c) = tokio::sync::mpsc::channel(8);
        {
            let mut rooms = app.rooms.lock().await;
            let entry = rooms.entry(key.clone()).or_default();
            entry.seq = 7;
            entry.peers.insert(
                "memberA#1".into(),
                Peer {
                    clipboard: clip_a,
                    events: ev_a,
                },
            );
            entry.peers.insert(
                "memberB#2".into(),
                Peer {
                    clipboard: clip_b,
                    events: ev_b,
                },
            );
            entry.peers.insert(
                "memberC#3".into(),
                Peer {
                    clipboard: clip_c,
                    events: ev_c,
                },
            );
        }

        // A -> B offer: only B receives the hint.
        notify_transfer_members(
            &app,
            room_id,
            "00112233445566778899aabbccddeeff",
            "offer",
            &["memberB".into()],
            None,
        )
        .await;

        let got_b = rx_b.try_recv().expect("B should receive offer hint");
        assert_eq!(got_b.kind, FrameType::TransferEvent);
        assert_eq!(got_b.event.as_deref(), Some("offer"));
        assert!(got_b.blob.is_none());
        assert!(rx_a.try_recv().is_err(), "A should not receive offer hint");
        assert!(rx_c.try_recv().is_err(), "C must not receive offer hint");

        // Clipboard seq & latest must remain completely untouched.
        let rooms = app.rooms.lock().await;
        let entry = rooms.get(&key).expect("room exists");
        assert_eq!(entry.seq, 7);
        assert!(entry.latest.is_none());
    }
}

//! ClipRelay v3 temporary session relay module.
//!
//! Completely isolated from persistent v1 (`/ws`) and v2 (`/v2/ws`,
//! `/v2/rooms`, `/v2/transfers`) rooms:
//! - Strictly in-memory (never persisted to disk, never survives restart).
//! - Never mutates `app.rooms`, `room.seq`, `room.latest`, or `transfer_event`.
//! - Fails closed (`CLIPRELAY_TEMP_MODE` defaults to `off`; invalid => `off`).
//! - Uses first-frame auth on `/v3/temp/ws` (5 s timeout) and checks `Origin`.
//! - Enforces absolute deadline, idle lock/end presets, 30 s disconnect freeze,
//!   and terminal dominance on every request, frame, and delivery.

use std::{
    collections::{HashMap, HashSet, VecDeque},
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    },
    time::Duration,
};

use axum::{
    extract::{
        ws::{CloseFrame, Message, WebSocket, WebSocketUpgrade},
        DefaultBodyLimit, Query, State,
    },
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use cliprelay_protocol::{now_ms, random_id, token_salt, Blob};
use futures_util::{Sink, SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::sync::{mpsc, Mutex};

use super::{bearer, client_ip, App};

pub const TEMP_PROTOCOL_VERSION: u8 = 3;
pub const PAIR_QR_TTL_MS: i64 = 120_000;
pub const PAIR_CODE_TTL_MS: i64 = 300_000;
pub const PENDING_CONFIRM_TIMEOUT_MS: i64 = 60_000;
pub const HANDOFF_TTL_MS: i64 = 60_000;
pub const FREEZE_GRACE_MS: i64 = 30_000;
pub const FIRST_FRAME_TIMEOUT: Duration = Duration::from_secs(5);
pub const PING_INTERVAL: Duration = Duration::from_secs(25);
pub const MAX_PENDING_JOINS: usize = 3;
pub const MAX_PAIR_FAILURES: u32 = 5;
pub const PEER_QUEUE_CAPACITY: usize = 16;
pub const TERMINAL_RETENTION_MS: i64 = 60_000;

const DEFAULT_MAX_SESSIONS: usize = 16;
const DEFAULT_MAX_CONNS: usize = 32;
const DEFAULT_MAX_PENDING_PAIRS: usize = 64;
const DEFAULT_MAX_BUFFER_BYTES: usize = 16 * 1024 * 1024;
const DEFAULT_MAX_DURATION_MS: i64 = 2 * 60 * 60 * 1000;
const HARD_MAX_DURATION_MS: i64 = 8 * 60 * 60 * 1000;

const RATE_WINDOW_MS: i64 = 60_000;
const RATE_GENERAL_LIMIT: usize = 120;
const RATE_BAD_CODE_LIMIT: usize = 15;
const RATE_BAD_CODE_COOLDOWN_MS: i64 = 30_000;

/// Clock abstraction so unit tests can fast-forward deterministically.
pub trait Clock: Send + Sync {
    fn now_ms(&self) -> i64;
}

#[derive(Default)]
pub struct SystemClock;

impl Clock for SystemClock {
    fn now_ms(&self) -> i64 {
        now_ms()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TempMode {
    Off,
    ManagedOnly,
    Allowlist,
    Open,
}

impl TempMode {
    pub fn parse(raw: Option<&str>) -> Self {
        let Some(value) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
            return Self::Off;
        };
        match value.to_ascii_lowercase().as_str() {
            "off" => Self::Off,
            "managed_only" => Self::ManagedOnly,
            "allowlist" => Self::Allowlist,
            "open" => Self::Open,
            other => {
                tracing::warn!(mode = %other, "invalid CLIPRELAY_TEMP_MODE; failing closed to off");
                Self::Off
            }
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Off => "off",
            Self::ManagedOnly => "managed_only",
            Self::Allowlist => "allowlist",
            Self::Open => "open",
        }
    }
}

#[derive(Debug, Clone)]
pub struct TempConfig {
    pub mode: TempMode,
    pub allowlist: HashSet<String>,
    pub max_sessions: usize,
    pub max_conns: usize,
    pub max_pending_pairs: usize,
    pub max_buffer_bytes: usize,
    pub max_duration_ms: i64,
    pub allowed_origins: Option<Vec<String>>,
    pub max_blob_bytes: usize,
}

impl Default for TempConfig {
    fn default() -> Self {
        Self {
            mode: TempMode::Off,
            allowlist: HashSet::new(),
            max_sessions: DEFAULT_MAX_SESSIONS,
            max_conns: DEFAULT_MAX_CONNS,
            max_pending_pairs: DEFAULT_MAX_PENDING_PAIRS,
            max_buffer_bytes: DEFAULT_MAX_BUFFER_BYTES,
            max_duration_ms: DEFAULT_MAX_DURATION_MS,
            allowed_origins: None,
            max_blob_bytes: super::DEFAULT_MAX_BLOB_BYTES,
        }
    }
}

impl TempConfig {
    pub fn from_env(max_blob_bytes: usize) -> Self {
        let mode_raw = std::env::var("CLIPRELAY_TEMP_MODE").ok();
        let mode = TempMode::parse(mode_raw.as_deref());
        let allowlist = std::env::var("CLIPRELAY_TEMP_ALLOWLIST")
            .ok()
            .map(|s| {
                s.split(',')
                    .map(|p| p.trim().to_ascii_lowercase())
                    .filter(|p| !p.is_empty())
                    .collect()
            })
            .unwrap_or_default();
        let max_sessions = std::env::var("CLIPRELAY_TEMP_MAX_SESSIONS")
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .unwrap_or(DEFAULT_MAX_SESSIONS)
            .clamp(1, 256);
        let max_conns = std::env::var("CLIPRELAY_TEMP_MAX_CONNS")
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .unwrap_or(DEFAULT_MAX_CONNS)
            .clamp(2, 512);
        let max_pending_pairs = std::env::var("CLIPRELAY_TEMP_MAX_PENDING_PAIRS")
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .unwrap_or(DEFAULT_MAX_PENDING_PAIRS)
            .clamp(1, 512);
        let max_buffer_bytes = std::env::var("CLIPRELAY_TEMP_MAX_BUFFER_BYTES")
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .unwrap_or(DEFAULT_MAX_BUFFER_BYTES)
            .clamp(1024 * 1024, 256 * 1024 * 1024);
        let max_duration_ms = std::env::var("CLIPRELAY_TEMP_MAX_DURATION_MS")
            .ok()
            .and_then(|v| v.parse::<i64>().ok())
            .unwrap_or(DEFAULT_MAX_DURATION_MS)
            .clamp(60_000, HARD_MAX_DURATION_MS);
        let allowed_origins = std::env::var("CLIPRELAY_TEMP_ALLOWED_ORIGINS")
            .ok()
            .map(|s| {
                s.split(',')
                    .map(|p| p.trim().trim_end_matches('/').to_ascii_lowercase())
                    .filter(|p| !p.is_empty())
                    .collect::<Vec<_>>()
            })
            .filter(|v| !v.is_empty());
        Self {
            mode,
            allowlist,
            max_sessions,
            max_conns,
            max_pending_pairs,
            max_buffer_bytes,
            max_duration_ms,
            allowed_origins,
            max_blob_bytes,
        }
    }

    fn allows_member(&self, room_id: &str, member_id: &str) -> bool {
        if self.allowlist.is_empty() {
            return false;
        }
        let room_l = room_id.to_ascii_lowercase();
        let member_l = member_id.to_ascii_lowercase();
        let pair = format!("{room_l}:{member_l}");
        self.allowlist.contains(&room_l)
            || self.allowlist.contains(&member_l)
            || self.allowlist.contains(&pair)
    }
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Preset {
    Quick,
    Class,
    #[default]
    Custom,
}

impl Preset {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Quick => "quick",
            Self::Class => "class",
            Self::Custom => "custom",
        }
    }

    pub fn default_duration_ms(self) -> i64 {
        match self {
            Self::Quick => 10 * 60 * 1000,
            Self::Class => 90 * 60 * 1000,
            Self::Custom => 30 * 60 * 1000,
        }
    }

    pub fn idle_shield_ms(self) -> i64 {
        match self {
            Self::Quick => 60 * 1000,
            Self::Class | Self::Custom => 3 * 60 * 1000,
        }
    }

    pub fn idle_lock_ms(self) -> Option<i64> {
        match self {
            Self::Quick => Some(3 * 60 * 1000),
            Self::Class => Some(10 * 60 * 1000),
            Self::Custom => None,
        }
    }

    pub fn idle_end_ms(self) -> Option<i64> {
        match self {
            Self::Quick => Some(5 * 60 * 1000),
            Self::Class => None,
            Self::Custom => Some(10 * 60 * 1000),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SessionState {
    PendingConfirm,
    Connected,
    Locked,
    Frozen,
    Ended,
    Expired,
}

impl SessionState {
    pub fn is_terminal(self) -> bool {
        matches!(self, Self::Ended | Self::Expired)
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::PendingConfirm => "pending_confirm",
            Self::Connected => "connected",
            Self::Locked => "locked",
            Self::Frozen => "frozen",
            Self::Ended => "ended",
            Self::Expired => "expired",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Role {
    Host,
    Guest,
}

impl Role {
    fn as_str(self) -> &'static str {
        match self {
            Self::Host => "host",
            Self::Guest => "guest",
        }
    }

    fn peer(self) -> Self {
        match self {
            Self::Host => Self::Guest,
            Self::Guest => Self::Host,
        }
    }
}

struct QueuedFrame {
    text: String,
    bytes: usize,
    close_after: bool,
    is_content: bool,
    epoch: u64,
    /// When `Some(from_role)`, marks that `from_role`'s `key_confirm` tag was
    /// written to this peer's socket ONLY after `send_text` returns `Ok(())`.
    confirm_from: Option<Role>,
}

struct PeerHandle {
    conn_id: String,
    tx: mpsc::Sender<QueuedFrame>,
}

struct PendingJoin {
    join_id: String,
    pair_token_digest: String,
    guest_pk: String,
    device_hint: String,
    created_at: i64,
    ws: Option<PeerHandle>,
}

enum PairKind {
    Wait {
        ws: Option<PeerHandle>,
    },
    HostCode {
        host_pk: String,
        short_code: Option<String>,
        joins: Vec<PendingJoin>,
        failed_joins: u32,
        duration_ms: Option<i64>,
        requested_expires_at: Option<i64>,
    },
}

struct PendingPair {
    pair_id: String,
    pair_token_digest: String,
    device_hint: String,
    preset: Preset,
    expires_at: i64,
    kind: PairKind,
}

/// Short-lived in-memory approval handoff (max 60 s).
/// Returned idempotently by `POST /v3/temp/claim` to the original `pair_token`
/// holder until the guest authenticates on `/v3/temp/ws`, the session terminates,
/// or the handoff TTL expires. Never exposed by `GET /v3/temp/status`.
struct ApprovedHandoff {
    pair_token_digest: String,
    session_id: String,
    expires_at: i64,
    payload: Value,
}

struct TempSession {
    session_id: String,
    host_token_digest: String,
    guest_token_digest: String,
    host_device: String,
    guest_device: String,
    host_confirmed: bool,
    guest_confirmed: bool,
    /// Public HMAC confirmation tags cached only during `PendingConfirm` so
    /// the second peer reliably receives the first peer's tag.
    host_confirm_tag: Option<String>,
    guest_confirm_tag: Option<String>,
    /// Tracks the exact `conn_id` of the peer socket to which each confirmation
    /// tag was ACTUALLY written (after `send_text` returned `Ok(())`), never
    /// merely enqueued (A1 / P3).
    host_tag_delivered_to: Option<String>,
    guest_tag_delivered_to: Option<String>,
    /// Monotonic authorization generation counter incremented on every lock,
    /// unlock, freeze, resume, and terminal transition (P4).
    auth_epoch: u64,
    preset: Preset,
    created_at: i64,
    expires_at: i64,
    last_activity_at: i64,
    state: SessionState,
    state_before_freeze: Option<SessionState>,
    frozen_until: Option<i64>,
    terminal_at: Option<i64>,
    end_reason: Option<String>,
    host_ws: Option<PeerHandle>,
    guest_ws: Option<PeerHandle>,
}

impl TempSession {
    fn peer_handle(&self, role: Role) -> Option<&PeerHandle> {
        match role {
            Role::Host => self.host_ws.as_ref(),
            Role::Guest => self.guest_ws.as_ref(),
        }
    }

    fn peer_handle_mut(&mut self, role: Role) -> &mut Option<PeerHandle> {
        match role {
            Role::Host => &mut self.host_ws,
            Role::Guest => &mut self.guest_ws,
        }
    }

    fn auth_role(&self, token: &str) -> Option<Role> {
        if self.state.is_terminal() {
            return None;
        }
        let digest = token_salt(token);
        if token.starts_with("th.") && digest == self.host_token_digest {
            Some(Role::Host)
        } else if token.starts_with("tg.") && digest == self.guest_token_digest {
            Some(Role::Guest)
        } else {
            None
        }
    }

    /// Evaluates clock-based state transitions. Terminal states always win.
    /// Returns true if the state changed.
    fn evaluate_clock(
        &mut self,
        now: i64,
        buffer_bytes: &AtomicUsize,
    ) -> Option<(SessionState, &'static str)> {
        if self.state.is_terminal() {
            return None;
        }
        if now >= self.expires_at {
            self.transition_terminal(SessionState::Expired, "deadline", now, buffer_bytes);
            return Some((SessionState::Expired, "deadline"));
        }
        if self.state == SessionState::PendingConfirm {
            let confirm_deadline = self
                .created_at
                .saturating_add(PENDING_CONFIRM_TIMEOUT_MS)
                .min(self.expires_at);
            if now >= confirm_deadline {
                self.transition_terminal(
                    SessionState::Expired,
                    "confirm_timeout",
                    now,
                    buffer_bytes,
                );
                return Some((SessionState::Expired, "confirm_timeout"));
            }
        }
        if self.state == SessionState::Frozen && self.frozen_until.is_some_and(|u| now >= u) {
            self.transition_terminal(SessionState::Ended, "freeze_timeout", now, buffer_bytes);
            return Some((SessionState::Ended, "freeze_timeout"));
        }
        if matches!(self.state, SessionState::Connected | SessionState::Locked) {
            let idle = now.saturating_sub(self.last_activity_at);
            if let Some(end_after) = self.preset.idle_end_ms() {
                if idle >= end_after {
                    self.transition_terminal(SessionState::Expired, "idle_end", now, buffer_bytes);
                    return Some((SessionState::Expired, "idle_end"));
                }
            }
            if self.state == SessionState::Connected {
                if let Some(lock_after) = self.preset.idle_lock_ms() {
                    if idle >= lock_after {
                        self.state = SessionState::Locked;
                        self.auth_epoch = self.auth_epoch.wrapping_add(1);
                        self.notify_state("idle_lock", now, buffer_bytes);
                        return Some((SessionState::Locked, "idle_lock"));
                    }
                }
            }
        }
        None
    }

    fn transition_terminal(
        &mut self,
        target: SessionState,
        reason: &str,
        now: i64,
        buffer_bytes: &AtomicUsize,
    ) {
        if self.state.is_terminal() {
            return;
        }
        self.state = target;
        self.auth_epoch = self.auth_epoch.wrapping_add(1);
        self.state_before_freeze = None;
        self.frozen_until = None;
        self.terminal_at = Some(now);
        self.end_reason = Some(reason.to_string());
        let msg = json!({
            "v": TEMP_PROTOCOL_VERSION,
            "type": "state",
            "state": target.as_str(),
            "reason": reason,
            "expires_at": self.expires_at,
            "remaining_ms": 0,
        })
        .to_string();
        for handle in [self.host_ws.take(), self.guest_ws.take()]
            .into_iter()
            .flatten()
        {
            let _ = try_enqueue(&handle.tx, msg.clone(), true, buffer_bytes, usize::MAX);
        }
        // Revoke token digests and cached confirmation tags immediately.
        self.host_token_digest.clear();
        self.guest_token_digest.clear();
        self.host_confirm_tag = None;
        self.guest_confirm_tag = None;
        self.host_tag_delivered_to = None;
        self.guest_tag_delivered_to = None;
    }

    fn notify_state(&self, reason: &str, now: i64, buffer_bytes: &AtomicUsize) {
        let msg = json!({
            "v": TEMP_PROTOCOL_VERSION,
            "type": "state",
            "state": self.state.as_str(),
            "reason": reason,
            "expires_at": self.expires_at,
            "remaining_ms": (self.expires_at - now).max(0),
        })
        .to_string();
        for handle in [self.host_ws.as_ref(), self.guest_ws.as_ref()]
            .into_iter()
            .flatten()
        {
            let _ = try_enqueue(&handle.tx, msg.clone(), false, buffer_bytes, usize::MAX);
        }
    }

    fn status_json(&self, role: Role, now: i64) -> Value {
        json!({
            "kind": "session",
            "session_id": self.session_id,
            "role": role.as_str(),
            "state": self.state.as_str(),
            "preset": self.preset.as_str(),
            "expires_at": self.expires_at,
            "remaining_ms": (self.expires_at - now).max(0),
            "idle_shield_ms": self.preset.idle_shield_ms(),
            "idle_lock_ms": self.preset.idle_lock_ms(),
            "idle_end_ms": self.preset.idle_end_ms(),
            "host_confirmed": self.host_confirmed,
            "guest_confirmed": self.guest_confirmed,
            "host_device": self.host_device,
            "guest_device": self.guest_device,
            "reason": self.end_reason,
        })
    }
}

#[derive(Default)]
struct IpBucket {
    hits: VecDeque<i64>,
    bad_codes: VecDeque<i64>,
    cooldown_until: i64,
}

#[derive(Default)]
struct RateLimiter {
    ips: HashMap<String, IpBucket>,
}

impl RateLimiter {
    fn allow_request(&mut self, ip: &str, now: i64) -> bool {
        let bucket = self.ips.entry(ip.to_string()).or_default();
        while bucket
            .hits
            .front()
            .is_some_and(|t| now - *t > RATE_WINDOW_MS)
        {
            bucket.hits.pop_front();
        }
        if bucket.hits.len() >= RATE_GENERAL_LIMIT {
            return false;
        }
        bucket.hits.push_back(now);
        true
    }

    fn allow_bad_code_attempt(&mut self, ip: &str, now: i64) -> bool {
        let bucket = self.ips.entry(ip.to_string()).or_default();
        if bucket.cooldown_until > now {
            return false;
        }
        while bucket
            .bad_codes
            .front()
            .is_some_and(|t| now - *t > RATE_WINDOW_MS)
        {
            bucket.bad_codes.pop_front();
        }
        true
    }

    fn record_bad_code(&mut self, ip: &str, now: i64) {
        let bucket = self.ips.entry(ip.to_string()).or_default();
        bucket.bad_codes.push_back(now);
        if bucket.bad_codes.len() >= RATE_BAD_CODE_LIMIT {
            bucket.cooldown_until = now + RATE_BAD_CODE_COOLDOWN_MS;
            bucket.bad_codes.clear();
        }
    }

    fn prune(&mut self, now: i64) {
        self.ips.retain(|_, b| {
            b.cooldown_until > now
                || b.hits.back().is_some_and(|t| now - *t <= RATE_WINDOW_MS)
                || b.bad_codes
                    .back()
                    .is_some_and(|t| now - *t <= RATE_WINDOW_MS)
        });
    }
}

#[derive(Default)]
struct Inner {
    pairs: HashMap<String, PendingPair>,
    short_codes: HashMap<String, String>,
    handoffs: HashMap<String, ApprovedHandoff>,
    sessions: HashMap<String, TempSession>,
    limiter: RateLimiter,
}

pub struct TempState {
    pub config: TempConfig,
    pub clock: Arc<dyn Clock>,
    inner: Mutex<Inner>,
    active_conns: AtomicUsize,
    buffer_bytes: AtomicUsize,
}

impl TempState {
    pub fn new(config: TempConfig, clock: Arc<dyn Clock>) -> Self {
        Self {
            config,
            clock,
            inner: Mutex::new(Inner::default()),
            active_conns: AtomicUsize::new(0),
            buffer_bytes: AtomicUsize::new(0),
        }
    }

    pub fn from_env(max_blob_bytes: usize) -> Self {
        Self::new(TempConfig::from_env(max_blob_bytes), Arc::new(SystemClock))
    }

    pub async fn prune(&self) {
        let now = self.clock.now_ms();
        let mut inner = self.inner.lock().await;
        reclaim_expired_locked(&mut inner, now, &self.buffer_bytes);
    }

    #[cfg(test)]
    pub(crate) async fn snapshot_counts(&self) -> (usize, usize, usize, usize, usize) {
        let inner = self.inner.lock().await;
        (
            inner.pairs.len(),
            inner.handoffs.len(),
            inner.sessions.len(),
            self.active_conns.load(Ordering::Relaxed),
            self.buffer_bytes.load(Ordering::Relaxed),
        )
    }
}

fn reclaim_expired_locked(inner: &mut Inner, now: i64, buffer_bytes: &AtomicUsize) {
    let expired_pairs: Vec<String> = inner
        .pairs
        .iter()
        .filter(|(_, p)| p.expires_at <= now)
        .map(|(k, _)| k.clone())
        .collect();
    for id in expired_pairs {
        if let Some(pair) = inner.pairs.remove(&id) {
            notify_pair_expired(&mut inner.short_codes, pair, buffer_bytes);
        }
    }
    let mut drop_sessions = Vec::new();
    for (id, s) in inner.sessions.iter_mut() {
        s.evaluate_clock(now, buffer_bytes);
        if s.state.is_terminal() {
            drop_sessions.push((id.clone(), s.terminal_at));
        }
    }
    let terminal_ids: HashSet<String> = drop_sessions.iter().map(|(id, _)| id.clone()).collect();
    inner
        .handoffs
        .retain(|_, h| h.expires_at > now && !terminal_ids.contains(&h.session_id));
    for (id, terminal_at) in drop_sessions {
        if terminal_at.is_some_and(|t| now - t >= TERMINAL_RETENTION_MS) {
            inner.sessions.remove(&id);
        }
    }
    inner.limiter.prune(now);
}

/// Shared A1 helper: records that `from_role`'s `key_confirm` tag was actually
/// written to `receiver_conn_id`, ignoring stale writes from replaced sockets.
/// Transitions `PendingConfirm -> Connected` only when BOTH current live
/// sockets have received the opposite peer's tag.
fn mark_confirm_delivered(
    session: &mut TempSession,
    from_role: Role,
    receiver_conn_id: &str,
    now: i64,
    buffer_bytes: &AtomicUsize,
) -> bool {
    // B0-1: Always re-evaluate absolute deadline, 60 s confirm window, and
    // terminal states under lock using the latest timestamp before advancing.
    session.evaluate_clock(now, buffer_bytes);
    if session.state != SessionState::PendingConfirm {
        return false;
    }
    let receiver_role = from_role.peer();
    if session
        .peer_handle(receiver_role)
        .is_none_or(|h| h.conn_id != receiver_conn_id)
    {
        return false;
    }
    match from_role {
        Role::Host => session.host_tag_delivered_to = Some(receiver_conn_id.to_string()),
        Role::Guest => session.guest_tag_delivered_to = Some(receiver_conn_id.to_string()),
    }
    let host_ok = session.host_confirmed
        && session.guest_ws.as_ref().is_some_and(|h| {
            session
                .host_tag_delivered_to
                .as_deref()
                .is_some_and(|id| id == h.conn_id)
        });
    let guest_ok = session.guest_confirmed
        && session.host_ws.as_ref().is_some_and(|h| {
            session
                .guest_tag_delivered_to
                .as_deref()
                .is_some_and(|id| id == h.conn_id)
        });
    if host_ok && guest_ok {
        session.state = SessionState::Connected;
        session.last_activity_at = now;
        session.host_confirm_tag = None;
        session.guest_confirm_tag = None;
        session.notify_state("confirmed", now, buffer_bytes);
        return true;
    }
    false
}

/// Shared production delivery gate (P4). Used both by the live WS send loop
/// and by unit tests so stale pre-lock / pre-freeze queued content is never
/// delivered after unlock or resume.
fn is_content_delivery_allowed(
    session: &TempSession,
    role: Role,
    conn_id: &str,
    frame_epoch: u64,
) -> bool {
    !session.state.is_terminal()
        && session.state == SessionState::Connected
        && session.auth_epoch == frame_epoch
        && session
            .peer_handle(role)
            .is_some_and(|h| h.conn_id == conn_id)
}

fn try_enqueue(
    tx: &mpsc::Sender<QueuedFrame>,
    text: String,
    close_after: bool,
    buffer_bytes: &AtomicUsize,
    max_buffer_bytes: usize,
) -> Result<(), ()> {
    try_enqueue_kind(
        tx,
        text,
        close_after,
        false,
        0,
        buffer_bytes,
        max_buffer_bytes,
    )
}

fn try_enqueue_kind(
    tx: &mpsc::Sender<QueuedFrame>,
    text: String,
    close_after: bool,
    is_content: bool,
    epoch: u64,
    buffer_bytes: &AtomicUsize,
    max_buffer_bytes: usize,
) -> Result<(), ()> {
    try_enqueue_confirm(
        tx,
        text,
        close_after,
        is_content,
        epoch,
        None,
        buffer_bytes,
        max_buffer_bytes,
    )
}

#[allow(clippy::too_many_arguments)]
fn try_enqueue_confirm(
    tx: &mpsc::Sender<QueuedFrame>,
    text: String,
    close_after: bool,
    is_content: bool,
    epoch: u64,
    confirm_from: Option<Role>,
    buffer_bytes: &AtomicUsize,
    max_buffer_bytes: usize,
) -> Result<(), ()> {
    let bytes = text.len();
    let prev = buffer_bytes.fetch_add(bytes, Ordering::AcqRel);
    if max_buffer_bytes != usize::MAX && prev.saturating_add(bytes) > max_buffer_bytes {
        buffer_bytes.fetch_sub(bytes, Ordering::AcqRel);
        return Err(());
    }
    let frame = QueuedFrame {
        text,
        bytes,
        close_after,
        is_content,
        epoch,
        confirm_from,
    };
    if tx.try_send(frame).is_err() {
        buffer_bytes.fetch_sub(bytes, Ordering::AcqRel);
        return Err(());
    }
    Ok(())
}

fn notify_pair_expired(
    short_codes: &mut HashMap<String, String>,
    pair: PendingPair,
    buffer_bytes: &AtomicUsize,
) {
    let msg = json!({
        "v": TEMP_PROTOCOL_VERSION,
        "type": "pair_expired",
        "pair_id": pair.pair_id,
    })
    .to_string();
    match pair.kind {
        PairKind::Wait { ws, .. } => {
            if let Some(handle) = ws {
                let _ = try_enqueue(&handle.tx, msg, true, buffer_bytes, usize::MAX);
            }
        }
        PairKind::HostCode {
            short_code, joins, ..
        } => {
            if let Some(code) = short_code {
                short_codes.remove(&code);
            }
            for join in joins {
                if let Some(handle) = join.ws {
                    let _ = try_enqueue(&handle.tx, msg.clone(), true, buffer_bytes, usize::MAX);
                }
            }
        }
    }
}

fn notify_pair_cancelled(
    short_codes: &mut HashMap<String, String>,
    pair: PendingPair,
    buffer_bytes: &AtomicUsize,
) {
    let msg = json!({
        "v": TEMP_PROTOCOL_VERSION,
        "type": "pair_cancelled",
        "pair_id": pair.pair_id,
    })
    .to_string();
    match pair.kind {
        PairKind::Wait { ws, .. } => {
            if let Some(handle) = ws {
                let _ = try_enqueue(&handle.tx, msg, true, buffer_bytes, usize::MAX);
            }
        }
        PairKind::HostCode {
            short_code, joins, ..
        } => {
            if let Some(code) = short_code {
                short_codes.remove(&code);
            }
            for join in joins {
                if let Some(handle) = join.ws {
                    let _ = try_enqueue(&handle.tx, msg.clone(), true, buffer_bytes, usize::MAX);
                }
            }
        }
    }
}

fn issue_token(prefix: &str) -> String {
    format!("{prefix}.{}{}", random_id(), random_id())
}

fn valid_hex(s: &str, len: usize) -> bool {
    s.len() == len
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn valid_b64url_32(s: &str) -> bool {
    // Strict canonical RFC 4648 §5 unpadded Base64URL for exactly 32 bytes:
    // 43 chars, alphabet [A-Za-z0-9-_], and zeroed trailing 2 padding bits.
    if s.len() != 43 {
        return false;
    }
    let bytes = s.as_bytes();
    if !bytes
        .iter()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
    {
        return false;
    }
    matches!(
        bytes[42],
        b'A' | b'E'
            | b'I'
            | b'M'
            | b'Q'
            | b'U'
            | b'Y'
            | b'c'
            | b'g'
            | b'k'
            | b'o'
            | b's'
            | b'w'
            | b'0'
            | b'4'
            | b'8'
    )
}

fn valid_pk(s: &str) -> bool {
    valid_b64url_32(s)
}

fn valid_confirm_tag(s: &str) -> bool {
    valid_b64url_32(s)
}

fn clean_device_hint(raw: Option<&str>) -> String {
    raw.map(|s| {
        s.trim()
            .chars()
            .filter(|c| !c.is_control())
            .take(64)
            .collect::<String>()
    })
    .filter(|s| !s.is_empty())
    .unwrap_or_else(|| "unknown".to_string())
}

fn random_u32() -> u32 {
    let hex = random_id();
    u32::from_str_radix(&hex[..8], 16).unwrap_or(0)
}

fn generate_short_code(existing: &HashMap<String, String>) -> String {
    // Rejection sampling avoids modulo bias across 000000..=999999.
    const LIMIT: u32 = 4_294_000_000;
    for _ in 0..64 {
        let val = random_u32();
        if val >= LIMIT {
            continue;
        }
        let code = format!("{:06}", val % 1_000_000);
        if !existing.contains_key(&code) {
            return code;
        }
    }
    format!("{:06}", random_u32() % 1_000_000)
}

fn compute_expires_at(
    now: i64,
    preset: Preset,
    duration_ms: Option<i64>,
    requested_expires_at: Option<i64>,
    max_duration_ms: i64,
) -> Result<i64, (StatusCode, &'static str)> {
    let raw = if let Some(exp) = requested_expires_at {
        if exp <= now {
            return Err((StatusCode::BAD_REQUEST, "expires_at must be in the future"));
        }
        exp
    } else {
        let dur = duration_ms.unwrap_or_else(|| preset.default_duration_ms());
        if dur < 10_000 {
            return Err((StatusCode::BAD_REQUEST, "duration_ms too short"));
        }
        now.saturating_add(dur)
    };
    let max_exp = now.saturating_add(max_duration_ms);
    if raw > max_exp {
        return Err((StatusCode::BAD_REQUEST, "duration exceeds server limit"));
    }
    Ok(raw)
}

fn caller_ip(headers: &HeaderMap) -> String {
    client_ip(headers).unwrap_or_else(|| "local".to_string())
}

fn extract_origin_host(origin: &str) -> Option<&str> {
    let rest = origin
        .strip_prefix("https://")
        .or_else(|| origin.strip_prefix("http://"))?;
    let host = rest.split('/').next()?;
    if host.is_empty() {
        None
    } else {
        Some(host)
    }
}

pub fn origin_allowed(config: &TempConfig, headers: &HeaderMap) -> bool {
    let Some(raw_origin) = headers.get(header::ORIGIN).and_then(|v| v.to_str().ok()) else {
        // Non-browser native clients / CLI tests omit Origin.
        return true;
    };
    let normalized = raw_origin.trim().trim_end_matches('/').to_ascii_lowercase();
    if normalized.is_empty() || normalized == "null" {
        return false;
    }
    if let Some(allowed) = &config.allowed_origins {
        return allowed.iter().any(|a| a == &normalized);
    }
    let Some(host) = headers.get(header::HOST).and_then(|v| v.to_str().ok()) else {
        return false;
    };
    extract_origin_host(&normalized)
        .is_some_and(|origin_host| origin_host.eq_ignore_ascii_case(host.trim()))
}

fn err_json(status: StatusCode, code: &'static str, msg: &'static str) -> Response {
    (status, Json(json!({ "error": msg, "code": code }))).into_response()
}

async fn authorize_creator(app: &App, headers: &HeaderMap) -> Result<(), Response> {
    match app.temp.config.mode {
        TempMode::Off => Err(err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "temp_disabled",
            "temporary sessions are disabled",
        )),
        TempMode::Open => Ok(()),
        TempMode::ManagedOnly => {
            if app.managed.path.is_none() {
                return Err(err_json(
                    StatusCode::FORBIDDEN,
                    "v2_required",
                    "server does not support managed room authorization",
                ));
            }
            let Some(token) = bearer(headers) else {
                return Err(err_json(
                    StatusCode::UNAUTHORIZED,
                    "auth_required",
                    "valid managed room credential required",
                ));
            };
            if app.managed.admit(&token).await.is_err() {
                return Err(err_json(
                    StatusCode::UNAUTHORIZED,
                    "auth_invalid",
                    "invalid or revoked room credential",
                ));
            }
            Ok(())
        }
        TempMode::Allowlist => {
            if app.managed.path.is_none() {
                return Err(err_json(
                    StatusCode::FORBIDDEN,
                    "v2_required",
                    "server does not support managed room authorization",
                ));
            }
            if app.temp.config.allowlist.is_empty() {
                return Err(err_json(
                    StatusCode::FORBIDDEN,
                    "allowlist_empty",
                    "allowlist is empty; creation denied",
                ));
            }
            let Some(token) = bearer(headers) else {
                return Err(err_json(
                    StatusCode::UNAUTHORIZED,
                    "auth_required",
                    "valid managed room credential required",
                ));
            };
            let Ok((room_id, member, _)) = app.managed.admit(&token).await else {
                return Err(err_json(
                    StatusCode::UNAUTHORIZED,
                    "auth_invalid",
                    "invalid or revoked room credential",
                ));
            };
            if !app.temp.config.allows_member(&room_id, &member.id) {
                return Err(err_json(
                    StatusCode::FORBIDDEN,
                    "not_allowlisted",
                    "room or member is not authorized for temporary sessions",
                ));
            }
            Ok(())
        }
    }
}

fn ensure_enabled(app: &App) -> Result<(), Response> {
    if app.temp.config.mode == TempMode::Off {
        return Err(err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "temp_disabled",
            "temporary sessions are disabled",
        ));
    }
    Ok(())
}

pub fn router() -> Router<Arc<App>> {
    let body_limit = DefaultBodyLimit::max(16 * 1024);
    Router::new()
        .route("/v3/temp/pair", post(pair_handler).layer(body_limit))
        .route("/v3/temp/join", post(join_handler).layer(body_limit))
        .route("/v3/temp/approve", post(approve_handler).layer(body_limit))
        .route("/v3/temp/claim", post(claim_handler).layer(body_limit))
        .route("/v3/temp/cancel", post(cancel_handler).layer(body_limit))
        .route("/v3/temp/lock", post(lock_handler).layer(body_limit))
        .route("/v3/temp/unlock", post(unlock_handler).layer(body_limit))
        .route("/v3/temp/extend", post(extend_handler).layer(body_limit))
        .route("/v3/temp/end", post(end_handler).layer(body_limit))
        .route(
            "/v3/temp/status",
            post(status_handler)
                .get(status_get_handler)
                .layer(body_limit),
        )
        .route("/v3/temp/ws", get(ws_handler))
}

#[derive(Deserialize)]
struct PairRequest {
    #[serde(default = "default_pair_mode")]
    mode: String,
    #[serde(default)]
    guest_pk: Option<String>,
    #[serde(default)]
    host_pk: Option<String>,
    #[serde(default)]
    device_hint: Option<String>,
    #[serde(default)]
    preset: Preset,
    #[serde(default)]
    duration_ms: Option<i64>,
    #[serde(default)]
    expires_at: Option<i64>,
    #[serde(default)]
    replace_pair_id: Option<String>,
    #[serde(default)]
    replace_pair_token: Option<String>,
}

fn default_pair_mode() -> String {
    "wait".to_string()
}

async fn pair_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(req): Json<PairRequest>,
) -> Response {
    if let Err(resp) = ensure_enabled(&app) {
        return resp;
    }
    let ip = caller_ip(&headers);
    let now = app.temp.clock.now_ms();
    let mode = req.mode.trim();
    if mode == "host_code" {
        if let Err(resp) = authorize_creator(&app, &headers).await {
            return resp;
        }
    } else if mode != "wait" {
        return err_json(StatusCode::BAD_REQUEST, "bad_mode", "invalid pair mode");
    }

    let mut inner = app.temp.inner.lock().await;
    if !inner.limiter.allow_request(&ip, now) {
        return err_json(
            StatusCode::TOO_MANY_REQUESTS,
            "rate_limited",
            "rate limited",
        );
    }

    // Prune expired pairs before checking capacity.
    let expired: Vec<String> = inner
        .pairs
        .iter()
        .filter(|(_, p)| p.expires_at <= now)
        .map(|(k, _)| k.clone())
        .collect();
    for id in expired {
        if let Some(pair) = inner.pairs.remove(&id) {
            notify_pair_expired(&mut inner.short_codes, pair, &app.temp.buffer_bytes);
        }
    }

    // Optional refresh: invalidate previous pair owned by caller.
    if let (Some(old_id), Some(old_token)) = (
        req.replace_pair_id.as_deref(),
        req.replace_pair_token.as_deref(),
    ) {
        if inner
            .pairs
            .get(old_id)
            .is_some_and(|p| p.pair_token_digest == token_salt(old_token))
        {
            if let Some(old) = inner.pairs.remove(old_id) {
                notify_pair_cancelled(&mut inner.short_codes, old, &app.temp.buffer_bytes);
            }
        }
    }

    if inner.pairs.len() >= app.temp.config.max_pending_pairs {
        return err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "pair_capacity_reached",
            "too many pending pairing requests",
        );
    }

    let pair_id = random_id();
    let pair_token = issue_token("tp");
    let pair_token_digest = token_salt(&pair_token);
    let device_hint = clean_device_hint(req.device_hint.as_deref());

    if mode == "wait" {
        let Some(_guest_pk) = req.guest_pk.filter(|s| valid_pk(s)) else {
            return err_json(
                StatusCode::BAD_REQUEST,
                "invalid_pk",
                "valid guest_pk required",
            );
        };
        let expires_at = now + PAIR_QR_TTL_MS;
        inner.pairs.insert(
            pair_id.clone(),
            PendingPair {
                pair_id: pair_id.clone(),
                pair_token_digest,
                device_hint,
                preset: req.preset,
                expires_at,
                kind: PairKind::Wait { ws: None },
            },
        );
        return (
            StatusCode::OK,
            Json(json!({
                "pair_id": pair_id,
                "pair_token": pair_token,
                "expires_at": expires_at,
                "ttl_ms": PAIR_QR_TTL_MS,
            })),
        )
            .into_response();
    }

    // Host short-code slot
    let Some(host_pk) = req.host_pk.filter(|s| valid_pk(s)) else {
        return err_json(
            StatusCode::BAD_REQUEST,
            "invalid_pk",
            "valid host_pk required",
        );
    };
    if let Err((status, msg)) = compute_expires_at(
        now,
        req.preset,
        req.duration_ms,
        req.expires_at,
        app.temp.config.max_duration_ms,
    ) {
        return err_json(status, "invalid_duration", msg);
    }
    let short_code = generate_short_code(&inner.short_codes);
    let expires_at = now + PAIR_CODE_TTL_MS;
    inner
        .short_codes
        .insert(short_code.clone(), pair_id.clone());
    inner.pairs.insert(
        pair_id.clone(),
        PendingPair {
            pair_id: pair_id.clone(),
            pair_token_digest,
            device_hint,
            preset: req.preset,
            expires_at,
            kind: PairKind::HostCode {
                host_pk,
                short_code: Some(short_code.clone()),
                joins: Vec::new(),
                failed_joins: 0,
                duration_ms: req.duration_ms,
                requested_expires_at: req.expires_at,
            },
        },
    );
    (
        StatusCode::OK,
        Json(json!({
            "pair_id": pair_id,
            "pair_token": pair_token,
            "short_code": short_code,
            "expires_at": expires_at,
            "ttl_ms": PAIR_CODE_TTL_MS,
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct JoinRequest {
    short_code: String,
    guest_pk: String,
    #[serde(default)]
    device_hint: Option<String>,
}

async fn join_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(req): Json<JoinRequest>,
) -> Response {
    if let Err(resp) = ensure_enabled(&app) {
        return resp;
    }
    let ip = caller_ip(&headers);
    let now = app.temp.clock.now_ms();
    let code = req.short_code.trim();
    if code.len() != 6 || !code.bytes().all(|b| b.is_ascii_digit()) {
        let mut inner = app.temp.inner.lock().await;
        inner.limiter.record_bad_code(&ip, now);
        return err_json(
            StatusCode::BAD_REQUEST,
            "invalid_short_code",
            "short_code must be 6 digits",
        );
    }
    if !valid_pk(&req.guest_pk) {
        return err_json(
            StatusCode::BAD_REQUEST,
            "invalid_pk",
            "valid guest_pk required",
        );
    }

    let mut inner = app.temp.inner.lock().await;
    if !inner.limiter.allow_request(&ip, now) || !inner.limiter.allow_bad_code_attempt(&ip, now) {
        return err_json(
            StatusCode::TOO_MANY_REQUESTS,
            "rate_limited",
            "rate limited",
        );
    }

    let Some(pair_id) = inner.short_codes.get(code).cloned() else {
        inner.limiter.record_bad_code(&ip, now);
        return err_json(
            StatusCode::NOT_FOUND,
            "code_not_found",
            "short code not found",
        );
    };
    let Some(pair) = inner.pairs.get_mut(&pair_id) else {
        inner.short_codes.remove(code);
        inner.limiter.record_bad_code(&ip, now);
        return err_json(
            StatusCode::NOT_FOUND,
            "code_not_found",
            "short code not found",
        );
    };
    if pair.expires_at <= now {
        let expired = inner.pairs.remove(&pair_id).unwrap();
        notify_pair_expired(&mut inner.short_codes, expired, &app.temp.buffer_bytes);
        return err_json(StatusCode::GONE, "pair_expired", "short code expired");
    }
    let PairKind::HostCode {
        host_pk,
        short_code,
        joins,
        failed_joins,
        duration_ms,
        requested_expires_at,
    } = &mut pair.kind
    else {
        return err_json(
            StatusCode::NOT_FOUND,
            "code_not_found",
            "short code not found",
        );
    };
    let slot_preset = pair.preset;
    let slot_dur = *duration_ms;
    let slot_req_exp = *requested_expires_at;
    if joins.len() >= MAX_PENDING_JOINS {
        *failed_joins = failed_joins.saturating_add(1);
        if *failed_joins >= MAX_PAIR_FAILURES {
            if let Some(old_code) = short_code.take() {
                inner.short_codes.remove(&old_code);
            }
        }
        return err_json(
            StatusCode::CONFLICT,
            "join_limit_reached",
            "too many pending join requests for this code",
        );
    }
    let join_id = random_id();
    let pair_token = issue_token("tp");
    let host_pk_out = host_pk.clone();
    let expires_at = pair.expires_at;
    joins.push(PendingJoin {
        join_id: join_id.clone(),
        pair_token_digest: token_salt(&pair_token),
        guest_pk: req.guest_pk,
        device_hint: clean_device_hint(req.device_hint.as_deref()),
        created_at: now,
        ws: None,
    });
    (
        StatusCode::OK,
        Json(json!({
            "pair_id": pair_id,
            "join_id": join_id,
            "pair_token": pair_token,
            "host_pk": host_pk_out,
            "preset": slot_preset.as_str(),
            "duration_ms": slot_dur,
            "requested_expires_at": slot_req_exp,
            "expires_at": expires_at,
            "pair_expires_at": expires_at,
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct ApproveRequest {
    pair_id: String,
    #[serde(default)]
    join_id: Option<String>,
    #[serde(default)]
    pair_token: Option<String>,
    host_pk: String,
    host_confirm: String,
    #[serde(default)]
    preset: Option<Preset>,
    #[serde(default)]
    duration_ms: Option<i64>,
    #[serde(default)]
    expires_at: Option<i64>,
    #[serde(default)]
    device_hint: Option<String>,
}

async fn approve_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(req): Json<ApproveRequest>,
) -> Response {
    if let Err(resp) = authorize_creator(&app, &headers).await {
        return resp;
    }
    if !valid_hex(&req.pair_id, 32) {
        return err_json(
            StatusCode::BAD_REQUEST,
            "invalid_pair_id",
            "invalid pair_id",
        );
    }
    if !valid_pk(&req.host_pk) {
        return err_json(
            StatusCode::BAD_REQUEST,
            "invalid_pk",
            "valid host_pk required",
        );
    }
    if !valid_confirm_tag(&req.host_confirm) {
        return err_json(
            StatusCode::BAD_REQUEST,
            "invalid_confirm",
            "host_confirm must be 43-char canonical unpadded base64url",
        );
    }

    let ip = caller_ip(&headers);
    let now = app.temp.clock.now_ms();
    let mut inner = app.temp.inner.lock().await;
    if !inner.limiter.allow_request(&ip, now) {
        return err_json(
            StatusCode::TOO_MANY_REQUESTS,
            "rate_limited",
            "rate limited",
        );
    }
    // M1-F: Proactively reclaim expired pairs/handoffs/unconfirmed sessions
    // before checking capacity so zero-traffic expiry frees slots immediately.
    reclaim_expired_locked(&mut inner, now, &app.temp.buffer_bytes);
    if inner
        .sessions
        .values()
        .filter(|s| !s.state.is_terminal())
        .count()
        >= app.temp.config.max_sessions
    {
        return err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "session_capacity_reached",
            "temporary session limit reached",
        );
    }

    let Some(pair) = inner.pairs.remove(&req.pair_id) else {
        return err_json(
            StatusCode::CONFLICT,
            "pair_unavailable",
            "pairing request not found or already consumed",
        );
    };
    if pair.expires_at <= now {
        notify_pair_expired(&mut inner.short_codes, pair, &app.temp.buffer_bytes);
        return err_json(StatusCode::GONE, "pair_expired", "pairing request expired");
    }

    let (
        guest_token_digest,
        guest_device,
        guest_ws,
        preset,
        duration_ms,
        requested_expires_at,
        host_device,
    ) = match pair.kind {
        PairKind::Wait { ws, .. } => {
            let preset = req.preset.unwrap_or(pair.preset);
            (
                pair.pair_token_digest,
                pair.device_hint,
                ws,
                preset,
                req.duration_ms,
                req.expires_at,
                clean_device_hint(req.device_hint.as_deref()),
            )
        }
        PairKind::HostCode {
            short_code,
            mut joins,
            duration_ms: slot_dur,
            requested_expires_at: slot_exp,
            ..
        } => {
            // Short-code approval must present the host's pair_token.
            let host_tok = req.pair_token.as_deref().unwrap_or("");
            if token_salt(host_tok) != pair.pair_token_digest {
                // Restore pair since caller was not the host.
                inner.pairs.insert(
                    pair.pair_id.clone(),
                    PendingPair {
                        kind: PairKind::HostCode {
                            host_pk: req.host_pk,
                            short_code,
                            joins,
                            failed_joins: 0,
                            duration_ms: slot_dur,
                            requested_expires_at: slot_exp,
                        },
                        ..pair
                    },
                );
                return err_json(
                    StatusCode::UNAUTHORIZED,
                    "auth_invalid",
                    "invalid host pair token",
                );
            }
            let Some(target_join) = req.join_id.as_deref() else {
                if let Some(code) = &short_code {
                    inner.short_codes.insert(code.clone(), pair.pair_id.clone());
                }
                inner.pairs.insert(
                    pair.pair_id.clone(),
                    PendingPair {
                        kind: PairKind::HostCode {
                            host_pk: req.host_pk,
                            short_code,
                            joins,
                            failed_joins: 0,
                            duration_ms: slot_dur,
                            requested_expires_at: slot_exp,
                        },
                        ..pair
                    },
                );
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "join_id_required",
                    "join_id required for short-code approval",
                );
            };
            let Some(idx) = joins.iter().position(|j| j.join_id == target_join) else {
                if let Some(code) = &short_code {
                    inner.short_codes.insert(code.clone(), pair.pair_id.clone());
                }
                inner.pairs.insert(
                    pair.pair_id.clone(),
                    PendingPair {
                        kind: PairKind::HostCode {
                            host_pk: req.host_pk,
                            short_code,
                            joins,
                            failed_joins: 0,
                            duration_ms: slot_dur,
                            requested_expires_at: slot_exp,
                        },
                        ..pair
                    },
                );
                return err_json(
                    StatusCode::CONFLICT,
                    "join_not_found",
                    "join request not found",
                );
            };
            if let Some(code) = short_code {
                inner.short_codes.remove(&code);
            }
            let chosen = joins.remove(idx);
            // Cancel any other pending join attempts on this slot.
            let cancel_msg = json!({
                "v": TEMP_PROTOCOL_VERSION,
                "type": "pair_cancelled",
                "pair_id": pair.pair_id,
            })
            .to_string();
            for other in joins {
                if let Some(handle) = other.ws {
                    let _ = try_enqueue(
                        &handle.tx,
                        cancel_msg.clone(),
                        true,
                        &app.temp.buffer_bytes,
                        usize::MAX,
                    );
                }
            }
            (
                chosen.pair_token_digest,
                chosen.device_hint,
                chosen.ws,
                req.preset.unwrap_or(pair.preset),
                req.duration_ms.or(slot_dur),
                req.expires_at.or(slot_exp),
                pair.device_hint,
            )
        }
    };

    let expires_at = match compute_expires_at(
        now,
        preset,
        duration_ms,
        requested_expires_at,
        app.temp.config.max_duration_ms,
    ) {
        Ok(exp) => exp,
        Err((status, msg)) => return err_json(status, "invalid_duration", msg),
    };

    let session_id = random_id();
    let host_token = issue_token("th");
    let guest_token = issue_token("tg");

    let confirm_deadline = now
        .saturating_add(PENDING_CONFIRM_TIMEOUT_MS)
        .min(expires_at);
    let handoff_expires_at = now.saturating_add(HANDOFF_TTL_MS).min(confirm_deadline);

    let approved_val = json!({
        "v": TEMP_PROTOCOL_VERSION,
        "type": "pair_approved",
        "kind": "pair_approved",
        "pair_id": req.pair_id,
        "session_id": session_id,
        "guest_token": guest_token,
        "host_pk": req.host_pk,
        "host_confirm": req.host_confirm,
        "expires_at": expires_at,
        "confirm_deadline": confirm_deadline,
        "preset": preset.as_str(),
        "idle_shield_ms": preset.idle_shield_ms(),
        "idle_lock_ms": preset.idle_lock_ms(),
        "idle_end_ms": preset.idle_end_ms(),
    });
    // Always store the short-lived handoff so a disconnected, slow, or full
    // waiting WebSocket can never strand the guest. Erased immediately upon
    // guest WS auth, session termination, or handoff TTL expiry (M1-E / M1-H).
    inner.handoffs.insert(
        req.pair_id.clone(),
        ApprovedHandoff {
            pair_token_digest: guest_token_digest,
            session_id: session_id.clone(),
            expires_at: handoff_expires_at,
            payload: approved_val.clone(),
        },
    );
    if let Some(handle) = guest_ws {
        let _ = try_enqueue(
            &handle.tx,
            approved_val.to_string(),
            true,
            &app.temp.buffer_bytes,
            usize::MAX,
        );
    }

    inner.sessions.insert(
        session_id.clone(),
        TempSession {
            session_id: session_id.clone(),
            host_token_digest: token_salt(&host_token),
            guest_token_digest: token_salt(&guest_token),
            host_device,
            guest_device,
            host_confirmed: false,
            guest_confirmed: false,
            host_confirm_tag: None,
            guest_confirm_tag: None,
            host_tag_delivered_to: None,
            guest_tag_delivered_to: None,
            auth_epoch: 0,
            preset,
            created_at: now,
            expires_at,
            last_activity_at: now,
            state: SessionState::PendingConfirm,
            state_before_freeze: None,
            frozen_until: None,
            terminal_at: None,
            end_reason: None,
            host_ws: None,
            guest_ws: None,
        },
    );

    (
        StatusCode::OK,
        Json(json!({
            "session_id": session_id,
            "host_token": host_token,
            "state": SessionState::PendingConfirm.as_str(),
            "preset": preset.as_str(),
            "expires_at": expires_at,
            "confirm_deadline": confirm_deadline,
            "remaining_ms": (expires_at - now).max(0),
            "idle_shield_ms": preset.idle_shield_ms(),
            "idle_lock_ms": preset.idle_lock_ms(),
            "idle_end_ms": preset.idle_end_ms(),
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct CancelRequest {
    pair_id: String,
    #[serde(default)]
    join_id: Option<String>,
}

async fn cancel_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(req): Json<CancelRequest>,
) -> Response {
    if let Err(resp) = ensure_enabled(&app) {
        return resp;
    }
    let Some(token) = bearer(&headers) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_required",
            "missing bearer token",
        );
    };
    let digest = token_salt(&token);
    let mut inner = app.temp.inner.lock().await;
    if let Some(pair) = inner.pairs.get_mut(&req.pair_id) {
        if pair.pair_token_digest == digest {
            let removed = inner.pairs.remove(&req.pair_id).unwrap();
            notify_pair_cancelled(&mut inner.short_codes, removed, &app.temp.buffer_bytes);
            return (StatusCode::OK, Json(json!({ "cancelled": true }))).into_response();
        }
        if let PairKind::HostCode { joins, .. } = &mut pair.kind {
            if let Some(target) = req.join_id.as_deref() {
                if let Some(idx) = joins
                    .iter()
                    .position(|j| j.join_id == target && j.pair_token_digest == digest)
                {
                    let removed = joins.remove(idx);
                    if let Some(handle) = removed.ws {
                        let msg = json!({
                            "v": TEMP_PROTOCOL_VERSION,
                            "type": "pair_cancelled",
                            "pair_id": req.pair_id,
                        })
                        .to_string();
                        let _ =
                            try_enqueue(&handle.tx, msg, true, &app.temp.buffer_bytes, usize::MAX);
                    }
                    return (StatusCode::OK, Json(json!({ "cancelled": true }))).into_response();
                }
            }
        }
        return err_json(
            StatusCode::FORBIDDEN,
            "forbidden",
            "token does not own pair",
        );
    }
    // Idempotent if already gone.
    (StatusCode::OK, Json(json!({ "cancelled": true }))).into_response()
}

#[derive(Deserialize)]
struct SessionOpRequest {
    session_id: String,
    #[serde(default)]
    duration_ms: Option<i64>,
    #[serde(default)]
    expires_at: Option<i64>,
}

async fn lock_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(req): Json<SessionOpRequest>,
) -> Response {
    if let Err(resp) = ensure_enabled(&app) {
        return resp;
    }
    let Some(token) = bearer(&headers) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_required",
            "missing bearer token",
        );
    };
    let now = app.temp.clock.now_ms();
    let mut inner = app.temp.inner.lock().await;
    let Some(session) = inner.sessions.get_mut(&req.session_id) else {
        return err_json(StatusCode::NOT_FOUND, "not_found", "session not found");
    };
    session.evaluate_clock(now, &app.temp.buffer_bytes);
    let Some(role) = session.auth_role(&token) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_invalid",
            "invalid or revoked session token",
        );
    };
    if session.state == SessionState::PendingConfirm {
        return err_json(
            StatusCode::CONFLICT,
            "not_connected",
            "session not yet confirmed",
        );
    }
    if session.state == SessionState::Frozen {
        session.state_before_freeze = Some(SessionState::Locked);
        return (StatusCode::OK, Json(session.status_json(role, now))).into_response();
    }
    if session.state == SessionState::Connected {
        session.state = SessionState::Locked;
        session.auth_epoch = session.auth_epoch.wrapping_add(1);
        session.notify_state("manual_lock", now, &app.temp.buffer_bytes);
    }
    (StatusCode::OK, Json(session.status_json(role, now))).into_response()
}

async fn unlock_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(req): Json<SessionOpRequest>,
) -> Response {
    if let Err(resp) = ensure_enabled(&app) {
        return resp;
    }
    let Some(token) = bearer(&headers) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_required",
            "missing bearer token",
        );
    };
    let now = app.temp.clock.now_ms();
    let mut inner = app.temp.inner.lock().await;
    let Some(session) = inner.sessions.get_mut(&req.session_id) else {
        return err_json(StatusCode::NOT_FOUND, "not_found", "session not found");
    };
    session.evaluate_clock(now, &app.temp.buffer_bytes);
    let Some(role) = session.auth_role(&token) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_invalid",
            "invalid or revoked session token",
        );
    };
    if role != Role::Host {
        return err_json(
            StatusCode::FORBIDDEN,
            "host_required",
            "only host can unlock session",
        );
    }
    if session.state == SessionState::Locked {
        session.state = SessionState::Connected;
        session.auth_epoch = session.auth_epoch.wrapping_add(1);
        session.last_activity_at = now;
        session.notify_state("unlocked", now, &app.temp.buffer_bytes);
    } else if session.state == SessionState::Frozen {
        session.state_before_freeze = Some(SessionState::Connected);
        session.last_activity_at = now;
    }
    (StatusCode::OK, Json(session.status_json(role, now))).into_response()
}

async fn extend_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(req): Json<SessionOpRequest>,
) -> Response {
    if let Err(resp) = ensure_enabled(&app) {
        return resp;
    }
    let Some(token) = bearer(&headers) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_required",
            "missing bearer token",
        );
    };
    let now = app.temp.clock.now_ms();
    let mut inner = app.temp.inner.lock().await;
    let Some(session) = inner.sessions.get_mut(&req.session_id) else {
        return err_json(StatusCode::NOT_FOUND, "not_found", "session not found");
    };
    session.evaluate_clock(now, &app.temp.buffer_bytes);
    let Some(role) = session.auth_role(&token) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_invalid",
            "invalid or revoked session token",
        );
    };
    if role != Role::Host {
        return err_json(
            StatusCode::FORBIDDEN,
            "host_required",
            "only host can extend session",
        );
    }
    let new_exp = if let Some(exp) = req.expires_at {
        exp
    } else if let Some(dur) = req.duration_ms {
        session.expires_at.saturating_add(dur)
    } else {
        return err_json(
            StatusCode::BAD_REQUEST,
            "missing_extension",
            "duration_ms or expires_at required",
        );
    };
    let cap = session
        .created_at
        .saturating_add(app.temp.config.max_duration_ms);
    if new_exp <= session.expires_at {
        return err_json(
            StatusCode::BAD_REQUEST,
            "invalid_extension",
            "extension must move expires_at forward",
        );
    }
    if new_exp > cap {
        return err_json(
            StatusCode::BAD_REQUEST,
            "duration_limit_exceeded",
            "extension exceeds server max duration",
        );
    }
    session.expires_at = new_exp;
    if let Some(until) = session.frozen_until {
        session.frozen_until = Some(until.min(new_exp));
    }
    session.notify_state("extended", now, &app.temp.buffer_bytes);
    (StatusCode::OK, Json(session.status_json(role, now))).into_response()
}

async fn end_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(req): Json<SessionOpRequest>,
) -> Response {
    if let Err(resp) = ensure_enabled(&app) {
        return resp;
    }
    let Some(token) = bearer(&headers) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_required",
            "missing bearer token",
        );
    };
    let now = app.temp.clock.now_ms();
    let mut inner = app.temp.inner.lock().await;
    let Some(session) = inner.sessions.get_mut(&req.session_id) else {
        // Idempotent: already destroyed.
        return (StatusCode::OK, Json(json!({ "state": "ended" }))).into_response();
    };
    if session.state.is_terminal() {
        return (
            StatusCode::OK,
            Json(json!({ "state": session.state.as_str(), "reason": session.end_reason })),
        )
            .into_response();
    }
    let Some(role) = session.auth_role(&token) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_invalid",
            "invalid or revoked session token",
        );
    };
    let reason = if role == Role::Host {
        "ended_by_host"
    } else {
        "ended_by_guest"
    };
    session.transition_terminal(SessionState::Ended, reason, now, &app.temp.buffer_bytes);
    let sid = req.session_id.clone();
    inner.handoffs.retain(|_, h| h.session_id != sid);
    (
        StatusCode::OK,
        Json(json!({ "state": "ended", "reason": reason })),
    )
        .into_response()
}

async fn status_get_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    if query.contains_key("token") {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "token_in_query",
            "use Authorization header",
        );
    }
    let id = query.get("id").cloned();
    status_inner(&app, &headers, id.as_deref()).await
}

#[derive(Deserialize, Default)]
struct StatusRequest {
    #[serde(default)]
    id: Option<String>,
    #[serde(default)]
    pair_id: Option<String>,
    #[serde(default)]
    session_id: Option<String>,
}

async fn status_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    body: Option<Json<StatusRequest>>,
) -> Response {
    let id = body.as_ref().and_then(|b| {
        b.id.as_deref()
            .or(b.session_id.as_deref())
            .or(b.pair_id.as_deref())
    });
    status_inner(&app, &headers, id).await
}

async fn status_inner(app: &Arc<App>, headers: &HeaderMap, id: Option<&str>) -> Response {
    if let Err(resp) = ensure_enabled(app) {
        return resp;
    }
    let Some(token) = bearer(headers) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_required",
            "missing bearer token",
        );
    };
    let now = app.temp.clock.now_ms();
    let digest = token_salt(&token);
    let mut inner = app.temp.inner.lock().await;

    // Session status
    if token.starts_with("th.") || token.starts_with("tg.") {
        let Some(sid) = id else {
            // Find matching session by digest (never leaks other sessions).
            let found = inner
                .sessions
                .iter_mut()
                .find(|(_, s)| {
                    !s.state.is_terminal()
                        && ((token.starts_with("th.") && s.host_token_digest == digest)
                            || (token.starts_with("tg.") && s.guest_token_digest == digest))
                })
                .map(|(_, s)| s);
            let Some(session) = found else {
                return err_json(
                    StatusCode::UNAUTHORIZED,
                    "auth_invalid",
                    "session not found or token revoked",
                );
            };
            session.evaluate_clock(now, &app.temp.buffer_bytes);
            let role = if token.starts_with("th.") {
                Role::Host
            } else {
                Role::Guest
            };
            return (StatusCode::OK, Json(session.status_json(role, now))).into_response();
        };
        let Some(session) = inner.sessions.get_mut(sid) else {
            return err_json(StatusCode::NOT_FOUND, "not_found", "session not found");
        };
        session.evaluate_clock(now, &app.temp.buffer_bytes);
        if session.state.is_terminal() {
            return (
                StatusCode::OK,
                Json(json!({
                    "kind": "session",
                    "session_id": session.session_id,
                    "state": session.state.as_str(),
                    "reason": session.end_reason,
                    "expires_at": session.expires_at,
                    "remaining_ms": 0,
                })),
            )
                .into_response();
        }
        let Some(role) = session.auth_role(&token) else {
            return err_json(
                StatusCode::UNAUTHORIZED,
                "auth_invalid",
                "invalid or revoked session token",
            );
        };
        return (StatusCode::OK, Json(session.status_json(role, now))).into_response();
    }

    // Pair status (strictly read-only: NEVER consumes handoff or exposes guest_token).
    if token.starts_with("tp.") {
        let handoff_info = if let Some(pid) = id {
            inner
                .handoffs
                .get(pid)
                .filter(|h| h.pair_token_digest == digest)
                .map(|h| (pid.to_string(), h.session_id.clone(), h.expires_at))
        } else {
            inner
                .handoffs
                .iter()
                .find(|(_, h)| h.pair_token_digest == digest)
                .map(|(k, h)| (k.clone(), h.session_id.clone(), h.expires_at))
        };
        if let Some((pid, sid, handoff_exp)) = handoff_info {
            let session_alive = inner
                .sessions
                .get(&sid)
                .is_some_and(|s| !s.state.is_terminal());
            if handoff_exp <= now || !session_alive {
                inner.handoffs.remove(&pid);
                return err_json(StatusCode::GONE, "pair_expired", "approval handoff expired");
            }
            return (
                StatusCode::OK,
                Json(json!({
                    "kind": "pair",
                    "pair_id": pid,
                    "session_id": sid,
                    "state": "approved",
                    "claim_available": true,
                    "expires_at": handoff_exp,
                    "remaining_ms": (handoff_exp - now).max(0),
                })),
            )
                .into_response();
        }
        let pair_opt = if let Some(pid) = id {
            inner.pairs.get(pid)
        } else {
            inner.pairs.values().find(|p| p.pair_token_digest == digest)
        };
        let Some(pair) = pair_opt else {
            return err_json(StatusCode::NOT_FOUND, "pair_not_found", "pairing not found");
        };
        if pair.expires_at <= now {
            let pid = pair.pair_id.clone();
            if let Some(expired) = inner.pairs.remove(&pid) {
                notify_pair_expired(&mut inner.short_codes, expired, &app.temp.buffer_bytes);
            }
            return err_json(StatusCode::GONE, "pair_expired", "pairing request expired");
        }
        if pair.pair_token_digest == digest {
            let mut resp = json!({
                "kind": "pair",
                "pair_id": pair.pair_id,
                "state": "waiting",
                "preset": pair.preset.as_str(),
                "expires_at": pair.expires_at,
                "remaining_ms": (pair.expires_at - now).max(0),
            });
            if let PairKind::HostCode {
                short_code,
                joins,
                duration_ms,
                requested_expires_at,
                ..
            } = &pair.kind
            {
                resp["short_code"] = json!(short_code);
                resp["duration_ms"] = json!(duration_ms);
                resp["requested_expires_at"] = json!(requested_expires_at);
                resp["pending_joins"] = json!(joins
                    .iter()
                    .map(|j| json!({
                        "join_id": j.join_id,
                        "guest_pk": j.guest_pk,
                        "device_hint": j.device_hint,
                        "created_at": j.created_at,
                    }))
                    .collect::<Vec<_>>());
            }
            return (StatusCode::OK, Json(resp)).into_response();
        }
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_invalid",
            "token does not match pair",
        );
    }

    err_json(StatusCode::UNAUTHORIZED, "auth_invalid", "invalid token")
}

/// Explicit POST endpoint to claim the approved pairing handoff (M1-E / M1-G).
/// Idempotent for the original `pair_token` holder until the guest authenticates
/// on `/v3/temp/ws` (which immediately erases the handoff), the session ends or
/// expires, or the 60 s claim window expires.
async fn claim_handler(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    body: Option<Json<StatusRequest>>,
) -> Response {
    if let Err(resp) = ensure_enabled(&app) {
        return resp;
    }
    let Some(token) = bearer(&headers) else {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_required",
            "missing bearer token",
        );
    };
    if !token.starts_with("tp.") {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "auth_invalid",
            "pair token required",
        );
    }
    let id = body
        .as_ref()
        .and_then(|b| b.id.as_deref().or(b.pair_id.as_deref()));
    let now = app.temp.clock.now_ms();
    let digest = token_salt(&token);
    let mut inner = app.temp.inner.lock().await;
    let handoff_key = if let Some(pid) = id {
        inner
            .handoffs
            .get(pid)
            .filter(|h| h.pair_token_digest == digest)
            .map(|_| pid.to_string())
    } else {
        inner
            .handoffs
            .iter()
            .find(|(_, h)| h.pair_token_digest == digest)
            .map(|(k, _)| k.clone())
    };
    let Some(key) = handoff_key else {
        return err_json(
            StatusCode::NOT_FOUND,
            "handoff_not_found",
            "approval handoff not found or already claimed",
        );
    };
    let Some(handoff) = inner.handoffs.get(&key) else {
        return err_json(
            StatusCode::NOT_FOUND,
            "handoff_not_found",
            "approval handoff not found or already claimed",
        );
    };
    let sid = handoff.session_id.clone();
    let exp = handoff.expires_at;
    let payload = handoff.payload.clone();
    let session_alive = if let Some(s) = inner.sessions.get_mut(&sid) {
        s.evaluate_clock(now, &app.temp.buffer_bytes);
        !s.state.is_terminal()
    } else {
        false
    };
    if exp <= now || !session_alive {
        inner.handoffs.remove(&key);
        return err_json(StatusCode::GONE, "pair_expired", "approval handoff expired");
    }
    (StatusCode::OK, Json(payload)).into_response()
}

#[derive(Deserialize)]
struct WsAuthFrame {
    v: u8,
    #[serde(rename = "type")]
    kind: String,
    role: String,
    #[serde(default)]
    session_id: Option<String>,
    #[serde(default)]
    pair_id: Option<String>,
    #[serde(default)]
    join_id: Option<String>,
    token: String,
}

#[derive(Deserialize)]
struct WsClientFrame {
    v: u8,
    #[serde(rename = "type")]
    kind: String,
    #[serde(default)]
    id: Option<String>,
    #[serde(default)]
    tag: Option<String>,
    #[serde(default)]
    blob: Option<Blob>,
}

async fn ws_handler(
    ws: WebSocketUpgrade,
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    if let Err(resp) = ensure_enabled(&app) {
        return resp;
    }
    if query.contains_key("token") {
        return err_json(
            StatusCode::UNAUTHORIZED,
            "token_in_query",
            "credentials in query parameters are rejected",
        );
    }
    if !origin_allowed(&app.temp.config, &headers) {
        return err_json(
            StatusCode::FORBIDDEN,
            "origin_rejected",
            "origin not allowed",
        );
    }
    let current = app.temp.active_conns.load(Ordering::Acquire);
    if current >= app.temp.config.max_conns {
        return err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "conn_limit_reached",
            "temporary connection limit reached",
        );
    }
    let max_msg = app.temp.config.max_blob_bytes.saturating_add(64 * 1024);
    ws.max_message_size(max_msg)
        .on_upgrade(move |socket| handle_temp_socket(socket, app))
        .into_response()
}

struct ConnGuard(Arc<TempState>);
impl Drop for ConnGuard {
    fn drop(&mut self) {
        self.0.active_conns.fetch_sub(1, Ordering::AcqRel);
    }
}

async fn handle_temp_socket(socket: WebSocket, app: Arc<App>) {
    let prev = app.temp.active_conns.fetch_add(1, Ordering::AcqRel);
    if prev >= app.temp.config.max_conns {
        app.temp.active_conns.fetch_sub(1, Ordering::AcqRel);
        return;
    }
    let _conn_guard = ConnGuard(Arc::clone(&app.temp));
    let (mut sink, mut stream) = socket.split();

    // First-frame auth with strict 5 s timeout.
    let first = match tokio::time::timeout(FIRST_FRAME_TIMEOUT, stream.next()).await {
        Ok(Some(Ok(Message::Text(text)))) => text,
        _ => {
            let _ = send_text(
                &mut sink,
                &json!({"v": TEMP_PROTOCOL_VERSION, "type": "error", "code": "auth_timeout", "error": "first-frame auth timeout"})
                    .to_string(),
            )
            .await;
            return;
        }
    };
    let Ok(auth) = serde_json::from_str::<WsAuthFrame>(first.as_str()) else {
        let _ = send_text(
            &mut sink,
            &json!({"v": TEMP_PROTOCOL_VERSION, "type": "error", "code": "bad_auth", "error": "invalid auth frame"})
                .to_string(),
        )
        .await;
        return;
    };
    if auth.v != TEMP_PROTOCOL_VERSION || auth.kind != "auth" {
        let _ = send_text(
            &mut sink,
            &json!({"v": TEMP_PROTOCOL_VERSION, "type": "error", "code": "bad_auth", "error": "expected v3 auth frame"})
                .to_string(),
        )
        .await;
        return;
    }

    let (tx, mut rx) = mpsc::channel::<QueuedFrame>(PEER_QUEUE_CAPACITY);
    let conn_id = random_id();

    if auth.role == "pair" {
        let Some(pair_id) = auth.pair_id else {
            return;
        };
        let digest = token_salt(&auth.token);
        let now = app.temp.clock.now_ms();
        let attached = {
            let mut inner = app.temp.inner.lock().await;
            if let Some(pair) = inner.pairs.get_mut(&pair_id) {
                if pair.expires_at <= now {
                    false
                } else {
                    match &mut pair.kind {
                        PairKind::Wait { ws, .. } if pair.pair_token_digest == digest => {
                            *ws = Some(PeerHandle {
                                conn_id: conn_id.clone(),
                                tx,
                            });
                            true
                        }
                        PairKind::HostCode { joins, .. } => {
                            if let Some(jid) = auth.join_id.as_deref() {
                                if let Some(j) = joins
                                    .iter_mut()
                                    .find(|j| j.join_id == jid && j.pair_token_digest == digest)
                                {
                                    j.ws = Some(PeerHandle {
                                        conn_id: conn_id.clone(),
                                        tx,
                                    });
                                    true
                                } else {
                                    false
                                }
                            } else {
                                false
                            }
                        }
                        _ => false,
                    }
                }
            } else {
                false
            }
        };
        if !attached {
            let _ = send_text(
                &mut sink,
                &json!({"v": TEMP_PROTOCOL_VERSION, "type": "error", "code": "auth_invalid", "error": "invalid pair credential"})
                    .to_string(),
            )
            .await;
            return;
        }
        let _ = send_text(
            &mut sink,
            &json!({"v": TEMP_PROTOCOL_VERSION, "type": "authed", "state": "waiting", "pair_id": pair_id})
                .to_string(),
        )
        .await;

        let mut ping = tokio::time::interval(PING_INTERVAL);
        ping.tick().await;
        loop {
            tokio::select! {
                queued = rx.recv() => {
                    let Some(frame) = queued else { break };
                    app.temp.buffer_bytes.fetch_sub(frame.bytes, Ordering::AcqRel);
                    if send_text(&mut sink, &frame.text).await.is_err() {
                        break;
                    }
                    if frame.close_after {
                        let _ = sink.send(Message::Close(None)).await;
                        break;
                    }
                }
                incoming = stream.next() => {
                    let Some(Ok(msg)) = incoming else { break };
                    match msg {
                        Message::Ping(p) => {
                            let Ok(()) = sink.send(Message::Pong(p)).await else { break };
                        }
                        Message::Text(text) => {
                            if let Ok(cf) = serde_json::from_str::<WsClientFrame>(text.as_str()) {
                                if cf.v == TEMP_PROTOCOL_VERSION && cf.kind == "ping" {
                                    let _ = send_text(&mut sink, &json!({"v": TEMP_PROTOCOL_VERSION, "type": "pong"}).to_string()).await;
                                }
                            }
                        }
                        Message::Close(_) => break,
                        _ => {}
                    }
                }
                _ = ping.tick() => {
                    if sink.send(Message::Ping(Vec::new().into())).await.is_err() {
                        break;
                    }
                }
            }
        }
        // Drain any remaining queued bytes accounting.
        while let Ok(frame) = rx.try_recv() {
            app.temp
                .buffer_bytes
                .fetch_sub(frame.bytes, Ordering::AcqRel);
        }
        return;
    }

    // Session socket (host | guest)
    let Some(session_id) = auth.session_id else {
        return;
    };
    let expected_role = match auth.role.as_str() {
        "host" => Role::Host,
        "guest" => Role::Guest,
        _ => return,
    };
    let now = app.temp.clock.now_ms();
    let (authed_payload, pending_peer_confirm) = {
        let mut inner = app.temp.inner.lock().await;
        let Some(session) = inner.sessions.get_mut(&session_id) else {
            return;
        };
        session.evaluate_clock(now, &app.temp.buffer_bytes);
        if session.auth_role(&auth.token) != Some(expected_role) {
            (None, None)
        } else {
            // Replace handle for this role; late close from old socket checks conn_id.
            // A1: Clear any confirmation-delivery receipt bound to the replaced socket.
            if let Some(old) = session.peer_handle_mut(expected_role).replace(PeerHandle {
                conn_id: conn_id.clone(),
                tx,
            }) {
                match expected_role {
                    Role::Guest => {
                        if session.host_tag_delivered_to.as_deref() == Some(old.conn_id.as_str()) {
                            session.host_tag_delivered_to = None;
                        }
                    }
                    Role::Host => {
                        if session.guest_tag_delivered_to.as_deref() == Some(old.conn_id.as_str()) {
                            session.guest_tag_delivered_to = None;
                        }
                    }
                }
                let close_msg = json!({"v": TEMP_PROTOCOL_VERSION, "type": "error", "code": "replaced", "error": "connection replaced"}).to_string();
                let _ = try_enqueue(&old.tx, close_msg, true, &app.temp.buffer_bytes, usize::MAX);
            }
            // M1-C: Only resume from Frozen when BOTH original peers are connected.
            // Never reset frozen_until on single-peer reconnect, and never unlock Locked.
            if session.state == SessionState::Frozen
                && session.host_ws.is_some()
                && session.guest_ws.is_some()
            {
                if let Some(prev_state) = session.state_before_freeze.take() {
                    session.state = prev_state;
                    session.auth_epoch = session.auth_epoch.wrapping_add(1);
                    session.frozen_until = None;
                    session.notify_state("resumed", now, &app.temp.buffer_bytes);
                }
            }
            // M1-B: If still waiting for key confirmation and the peer already sent
            // its public confirmation tag, deliver it immediately after `authed`.
            let peer_confirm = if session.state == SessionState::PendingConfirm {
                let tag = match expected_role.peer() {
                    Role::Host => session.host_confirm_tag.clone(),
                    Role::Guest => session.guest_confirm_tag.clone(),
                };
                tag.map(|t| {
                    json!({
                        "v": TEMP_PROTOCOL_VERSION,
                        "type": "key_confirm",
                        "from": expected_role.peer().as_str(),
                        "tag": t,
                    })
                    .to_string()
                })
            } else {
                None
            };
            let confirm_deadline = session
                .created_at
                .saturating_add(PENDING_CONFIRM_TIMEOUT_MS)
                .min(session.expires_at);
            let payload = json!({
                "v": TEMP_PROTOCOL_VERSION,
                "type": "authed",
                "session_id": session.session_id,
                "role": expected_role.as_str(),
                "state": session.state.as_str(),
                "preset": session.preset.as_str(),
                "expires_at": session.expires_at,
                "confirm_deadline": confirm_deadline,
                "remaining_ms": (session.expires_at - now).max(0),
                "idle_shield_ms": session.preset.idle_shield_ms(),
                "idle_lock_ms": session.preset.idle_lock_ms(),
                "idle_end_ms": session.preset.idle_end_ms(),
                "host_confirmed": session.host_confirmed,
                "guest_confirmed": session.guest_confirmed,
            })
            .to_string();
            // M1-E / M1-H: Erase unclaimed handoff the moment the guest authenticates on WS.
            if expected_role == Role::Guest {
                inner.handoffs.retain(|_, h| h.session_id != session_id);
            }
            (Some(payload), peer_confirm)
        }
    };
    let Some(authed_msg) = authed_payload else {
        let _ = send_text(
            &mut sink,
            &json!({"v": TEMP_PROTOCOL_VERSION, "type": "error", "code": "auth_invalid", "error": "invalid or revoked session token"})
                .to_string(),
        )
        .await;
        return;
    };
    if send_text(&mut sink, &authed_msg).await.is_err() {
        on_session_disconnect(&app, &session_id, expected_role, &conn_id).await;
        return;
    }
    if let Some(tag_msg) = pending_peer_confirm {
        // B0-1: Re-check deadline and socket ownership right before writing the
        // cached peer confirmation tag (authed_msg send may have blocked).
        let still_pending = {
            let now = app.temp.clock.now_ms();
            let mut inner = app.temp.inner.lock().await;
            if let Some(session) = inner.sessions.get_mut(&session_id) {
                session.evaluate_clock(now, &app.temp.buffer_bytes);
                if session.state.is_terminal() {
                    inner.handoffs.retain(|_, h| h.session_id != session_id);
                    false
                } else {
                    session.state == SessionState::PendingConfirm
                        && session
                            .peer_handle(expected_role)
                            .is_some_and(|h| h.conn_id == conn_id)
                }
            } else {
                false
            }
        };
        if still_pending {
            if send_text(&mut sink, &tag_msg).await.is_err() {
                on_session_disconnect(&app, &session_id, expected_role, &conn_id).await;
                return;
            }
            // A1 + B0-1: Re-acquire latest clock and confirm ownership/deadlines
            // under lock before marking delivered.
            let now = app.temp.clock.now_ms();
            let mut inner = app.temp.inner.lock().await;
            if let Some(session) = inner.sessions.get_mut(&session_id) {
                mark_confirm_delivered(
                    session,
                    expected_role.peer(),
                    &conn_id,
                    now,
                    &app.temp.buffer_bytes,
                );
                if session.state.is_terminal() {
                    inner.handoffs.retain(|_, h| h.session_id != session_id);
                }
            }
        }
    }

    let mut ping = tokio::time::interval(PING_INTERVAL);
    ping.tick().await;
    let mut last_pong = tokio::time::Instant::now();

    loop {
        tokio::select! {
            queued = rx.recv() => {
                let Some(frame) = queued else { break };
                app.temp.buffer_bytes.fetch_sub(frame.bytes, Ordering::AcqRel);
                // M1-D: Re-verify session state, deadline, and connection ownership
                // right before writing any queued content (`msg` / `ack`) frame.
                if frame.is_content {
                    let now = app.temp.clock.now_ms();
                    let allowed = {
                        let mut inner = app.temp.inner.lock().await;
                        if let Some(session) = inner.sessions.get_mut(&session_id) {
                            session.evaluate_clock(now, &app.temp.buffer_bytes);
                            if session.state.is_terminal() {
                                inner.handoffs.retain(|_, h| h.session_id != session_id);
                                false
                            } else {
                                is_content_delivery_allowed(
                                    session,
                                    expected_role,
                                    &conn_id,
                                    frame.epoch,
                                )
                            }
                        } else {
                            false
                        }
                    };
                    if !allowed {
                        // Discard stale content; unlocking must never replay it.
                        continue;
                    }
                }
                // B0-1: Re-verify deadline, PendingConfirm state, and socket ownership
                // before writing a queued key_confirm frame.
                if frame.confirm_from.is_some() {
                    let allowed = {
                        let now = app.temp.clock.now_ms();
                        let mut inner = app.temp.inner.lock().await;
                        if let Some(session) = inner.sessions.get_mut(&session_id) {
                            session.evaluate_clock(now, &app.temp.buffer_bytes);
                            if session.state.is_terminal() {
                                inner.handoffs.retain(|_, h| h.session_id != session_id);
                                false
                            } else {
                                session.state == SessionState::PendingConfirm
                                    && session
                                        .peer_handle(expected_role)
                                        .is_some_and(|h| h.conn_id == conn_id)
                            }
                        } else {
                            false
                        }
                    };
                    if !allowed {
                        continue;
                    }
                }
                if send_text(&mut sink, &frame.text).await.is_err() {
                    break;
                }
                if let Some(from_role) = frame.confirm_from {
                    let now = app.temp.clock.now_ms();
                    let mut inner = app.temp.inner.lock().await;
                    if let Some(session) = inner.sessions.get_mut(&session_id) {
                        mark_confirm_delivered(
                            session,
                            from_role,
                            &conn_id,
                            now,
                            &app.temp.buffer_bytes,
                        );
                        if session.state.is_terminal() {
                            inner.handoffs.retain(|_, h| h.session_id != session_id);
                        }
                    }
                }
                if frame.close_after {
                    let _ = sink.send(Message::Close(Some(CloseFrame {
                        code: 4004,
                        reason: "session closed".into(),
                    }))).await;
                    break;
                }
            }
            incoming = stream.next() => {
                let Some(Ok(msg)) = incoming else { break };
                match msg {
                    Message::Text(text) => {
                        let Ok(cf) = serde_json::from_str::<WsClientFrame>(text.as_str()) else {
                            let _ = send_text(&mut sink, &json!({"v": TEMP_PROTOCOL_VERSION, "type": "error", "code": "bad_json", "error": "invalid frame json"}).to_string()).await;
                            continue;
                        };
                        if let Err((code, err, close)) = handle_client_frame(&app, &session_id, expected_role, &conn_id, cf).await {
                            let _ = send_text(&mut sink, &json!({"v": TEMP_PROTOCOL_VERSION, "type": "error", "code": code, "error": err}).to_string()).await;
                            if close {
                                break;
                            }
                        }
                    }
                    Message::Ping(p) => {
                        let Ok(()) = sink.send(Message::Pong(p)).await else { break };
                    }
                    Message::Pong(_) => last_pong = tokio::time::Instant::now(),
                    Message::Close(_) => break,
                    _ => {}
                }
            }
            _ = ping.tick() => {
                // Check deadline / idle state even if no client traffic arrives.
                let now = app.temp.clock.now_ms();
                let should_close = {
                    let mut inner = app.temp.inner.lock().await;
                    if let Some(session) = inner.sessions.get_mut(&session_id) {
                        session.evaluate_clock(now, &app.temp.buffer_bytes);
                        session.state.is_terminal()
                    } else {
                        true
                    }
                };
                if should_close || last_pong.elapsed() > PING_INTERVAL * 2 {
                    break;
                }
                if sink.send(Message::Ping(Vec::new().into())).await.is_err() {
                    break;
                }
            }
        }
    }

    while let Ok(frame) = rx.try_recv() {
        app.temp
            .buffer_bytes
            .fetch_sub(frame.bytes, Ordering::AcqRel);
    }
    on_session_disconnect(&app, &session_id, expected_role, &conn_id).await;
}

async fn handle_client_frame(
    app: &Arc<App>,
    session_id: &str,
    role: Role,
    conn_id: &str,
    cf: WsClientFrame,
) -> Result<(), (&'static str, &'static str, bool)> {
    if cf.v != TEMP_PROTOCOL_VERSION {
        return Err(("bad_version", "unsupported temp protocol version", false));
    }
    let now = app.temp.clock.now_ms();
    let mut inner = app.temp.inner.lock().await;
    let Some(session) = inner.sessions.get_mut(session_id) else {
        return Err(("ended", "session no longer exists", true));
    };
    session.evaluate_clock(now, &app.temp.buffer_bytes);
    if session.state.is_terminal() {
        return Err(("ended", "session ended or expired", true));
    }
    if session
        .peer_handle(role)
        .is_none_or(|h| h.conn_id != conn_id)
    {
        return Err(("replaced", "connection replaced", true));
    }

    match cf.kind.as_str() {
        "ping" => {
            // Heartbeat intentionally does NOT touch last_activity_at.
            if let Some(handle) = session.peer_handle(role) {
                let pong = json!({"v": TEMP_PROTOCOL_VERSION, "type": "pong"}).to_string();
                let _ = try_enqueue(
                    &handle.tx,
                    pong,
                    false,
                    &app.temp.buffer_bytes,
                    app.temp.config.max_buffer_bytes,
                );
            }
            Ok(())
        }
        "activity" => {
            if session.state == SessionState::Connected {
                session.last_activity_at = now;
            }
            Ok(())
        }
        "key_confirm" => {
            let Some(tag) = cf.tag.filter(|t| valid_confirm_tag(t)) else {
                return Err((
                    "bad_confirm",
                    "key_confirm tag must be 43-char canonical unpadded base64url",
                    false,
                ));
            };
            // M1-B: Cache public confirmation tag during PendingConfirm so whichever
            // peer connects second still reliably receives and verifies it.
            match role {
                Role::Host => {
                    session.host_confirmed = true;
                    if session.state == SessionState::PendingConfirm {
                        session.host_confirm_tag = Some(tag.clone());
                    }
                }
                Role::Guest => {
                    session.guest_confirmed = true;
                    if session.state == SessionState::PendingConfirm {
                        session.guest_confirm_tag = Some(tag.clone());
                    }
                }
            }
            if let Some(peer) = session.peer_handle(role.peer()) {
                let fwd = json!({
                    "v": TEMP_PROTOCOL_VERSION,
                    "type": "key_confirm",
                    "from": role.as_str(),
                    "tag": tag,
                })
                .to_string();
                // A1: Do NOT mark delivered at enqueue time — mark only after
                // `send_text` returns `Ok(())` on the target socket's exact conn_id.
                if try_enqueue_confirm(
                    &peer.tx,
                    fwd,
                    false,
                    false,
                    session.auth_epoch,
                    Some(role),
                    &app.temp.buffer_bytes,
                    app.temp.config.max_buffer_bytes,
                )
                .is_err()
                {
                    return Err((
                        "confirm_delivery_failed",
                        "peer confirmation queue full; retry before confirm timeout",
                        false,
                    ));
                }
            }
            Ok(())
        }
        "msg" => {
            if session.state == SessionState::PendingConfirm {
                return Err(("not_connected", "key confirmation incomplete", false));
            }
            if session.state == SessionState::Locked {
                return Err(("locked", "session is locked", false));
            }
            if session.state == SessionState::Frozen {
                return Err(("frozen", "session is frozen while reconnecting", false));
            }
            let Some(blob) = cf.blob else {
                return Err(("missing_blob", "msg requires blob", false));
            };
            if blob.wire_len() > app.temp.config.max_blob_bytes {
                return Err(("payload_too_large", "sealed blob exceeds limit", false));
            }
            // P2: msg.id is bound into formal v3 AAD (`session_id:role:msg_id`).
            // Never silently generate a replacement ID on missing or invalid input.
            let Some(id) = cf.id.filter(|s| valid_hex(s, 32)) else {
                return Err(("bad_id", "msg requires 32-char lowercase hex id", false));
            };
            // Content send counts as explicit user activity (only while connected).
            session.last_activity_at = now;
            if let Some(peer) = session.peer_handle(role.peer()) {
                let fwd = json!({
                    "v": TEMP_PROTOCOL_VERSION,
                    "type": "msg",
                    "id": id,
                    "from": role.as_str(),
                    "ts": now,
                    "blob": blob,
                })
                .to_string();
                if try_enqueue_kind(
                    &peer.tx,
                    fwd,
                    false,
                    true,
                    session.auth_epoch,
                    &app.temp.buffer_bytes,
                    app.temp.config.max_buffer_bytes,
                )
                .is_err()
                {
                    // Slow consumer: drop peer cleanly without stalling other sessions.
                    let slow = session.peer_handle_mut(role.peer()).take();
                    if let Some(slow_peer) = slow {
                        let _ = slow_peer.tx.try_send(QueuedFrame {
                            text: json!({"v": TEMP_PROTOCOL_VERSION, "type": "error", "code": "slow_consumer", "error": "disconnected due to slow read"}).to_string(),
                            bytes: 0,
                            close_after: true,
                            is_content: false,
                            epoch: session.auth_epoch,
                            confirm_from: None,
                        });
                    }
                    session.state_before_freeze = Some(session.state);
                    session.state = SessionState::Frozen;
                    session.auth_epoch = session.auth_epoch.wrapping_add(1);
                    session.frozen_until = Some((now + FREEZE_GRACE_MS).min(session.expires_at));
                    session.notify_state("peer_disconnected", now, &app.temp.buffer_bytes);
                }
            } else {
                return Err(("peer_offline", "peer is not currently connected", false));
            }
            Ok(())
        }
        "ack" => {
            let Some(id) = cf.id.filter(|s| valid_hex(s, 32)) else {
                return Err(("bad_id", "ack requires 32-hex id", false));
            };
            if let Some(peer) = session.peer_handle(role.peer()) {
                let fwd = json!({
                    "v": TEMP_PROTOCOL_VERSION,
                    "type": "ack",
                    "id": id,
                    "from": role.as_str(),
                })
                .to_string();
                let _ = try_enqueue_kind(
                    &peer.tx,
                    fwd,
                    false,
                    true,
                    session.auth_epoch,
                    &app.temp.buffer_bytes,
                    app.temp.config.max_buffer_bytes,
                );
            }
            Ok(())
        }
        _ => Err(("unknown_type", "unsupported temp frame type", false)),
    }
}

async fn on_session_disconnect(app: &Arc<App>, session_id: &str, role: Role, conn_id: &str) {
    let now = app.temp.clock.now_ms();
    let mut inner = app.temp.inner.lock().await;
    let Some(session) = inner.sessions.get_mut(session_id) else {
        return;
    };
    if session
        .peer_handle(role)
        .is_some_and(|h| h.conn_id == conn_id)
    {
        session.peer_handle_mut(role).take();
    } else {
        return;
    }
    session.evaluate_clock(now, &app.temp.buffer_bytes);
    if session.state.is_terminal() {
        return;
    }
    if matches!(
        session.state,
        SessionState::Connected | SessionState::Locked
    ) {
        session.state_before_freeze = Some(session.state);
        session.state = SessionState::Frozen;
        session.auth_epoch = session.auth_epoch.wrapping_add(1);
        session.frozen_until = Some((now + FREEZE_GRACE_MS).min(session.expires_at));
        session.notify_state("peer_disconnected", now, &app.temp.buffer_bytes);
    }
}

async fn send_text<S: Sink<Message> + Unpin>(sink: &mut S, text: &str) -> Result<(), ()> {
    tokio::time::timeout(
        Duration::from_secs(10),
        sink.send(Message::Text(text.into())),
    )
    .await
    .map_err(|_| ())?
    .map_err(|_| ())
}

#[cfg(test)]
#[path = "temp_tests.rs"]
mod temp_tests;

use super::{bearer, managed, App};
use axum::{
    extract::State,
    http::{HeaderMap, StatusCode},
    routing::get,
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::VecDeque,
    path::PathBuf,
    sync::Arc,
    time::{Duration, Instant},
};
use tokio::sync::Mutex;

pub(super) struct Reports {
    dir: Option<PathBuf>,
    budget: Mutex<Budget>,
}

struct Budget {
    window: Instant,
    requests: usize,
    recent: VecDeque<Value>,
}

impl Reports {
    pub fn new(dir: Option<PathBuf>) -> Self {
        Self {
            dir,
            budget: Mutex::new(Budget {
                window: Instant::now(),
                requests: 0,
                recent: VecDeque::new(),
            }),
        }
    }
    pub(super) async fn room_fault(&self, room: &str, fault: &'static str) {
        let Some(dir) = &self.dir else { return };
        let mut budget = self.budget.lock().await;
        if !budget.allow() {
            return;
        }
        let row = json!({
            "room": room, "source": "server", "fault": fault, "level": "WARN",
            "time_ms": cliprelay_protocol::now_ms(), "version": env!("CARGO_PKG_VERSION")
        });
        let _ = cliprelay_diagnostics::record_remote(dir, &row);
    }
}

impl Budget {
    fn allow(&mut self) -> bool {
        if self.window.elapsed() >= Duration::from_secs(60) {
            self.window = Instant::now();
            self.requests = 0;
        }
        if self.requests >= 120 {
            return false;
        }
        self.requests += 1;
        true
    }
}

#[derive(Deserialize)]
pub(super) struct Batch {
    events: Vec<Value>,
}

async fn scope(app: &App, headers: &HeaderMap) -> Result<String, StatusCode> {
    let token = bearer(headers).ok_or(StatusCode::UNAUTHORIZED)?;
    if token.starts_with("m2.") {
        let (room, _) = app
            .managed
            .admit(&token)
            .await
            .map_err(|_| StatusCode::UNAUTHORIZED)?;
        return Ok(managed::relay_key(&room));
    }
    if token.len() < 16 {
        return Err(StatusCode::UNAUTHORIZED);
    }
    let room = cliprelay_protocol::room_id(&token);
    let rooms = app.rooms.lock().await;
    match rooms.get(&room) {
        Some(entry) if !entry.peers.is_empty() => {}
        _ => return Err(StatusCode::UNAUTHORIZED),
    }
    Ok(room)
}

pub(super) async fn room_reports(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
) -> Result<Json<Value>, StatusCode> {
    let room = scope(&app, &headers).await?;
    let dir = app
        .diagnostics
        .dir
        .as_ref()
        .ok_or(StatusCode::SERVICE_UNAVAILABLE)?;
    let _budget = app.diagnostics.budget.lock().await;
    let events =
        cliprelay_diagnostics::read(dir, "reported.jsonl", "reported.previous.jsonl", 4096)
            .into_iter()
            .filter_map(|mut row| {
                if row["room"] != room {
                    return None;
                }
                row.as_object_mut()?.remove("room");
                Some(row)
            })
            .rev()
            .take(100)
            .collect::<Vec<_>>();
    Ok(Json(json!({"events":events})))
}

pub(super) async fn ingest(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
    Json(batch): Json<Batch>,
) -> Result<StatusCode, StatusCode> {
    let Some(dir) = &app.diagnostics.dir else {
        return Err(StatusCode::SERVICE_UNAVAILABLE);
    };
    let room = scope(&app, &headers).await?;
    if batch.events.is_empty() || batch.events.len() > 32 {
        return Err(StatusCode::BAD_REQUEST);
    }
    let mut budget = app.diagnostics.budget.lock().await;
    if !budget.allow() {
        return Err(StatusCode::TOO_MANY_REQUESTS);
    }
    for mut event in batch
        .events
        .iter()
        .filter_map(cliprelay_diagnostics::project_remote)
    {
        event["room"] = Value::String(room.clone());
        if budget.recent.contains(&event) {
            continue;
        }
        cliprelay_diagnostics::record_remote(dir, &event)
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        if budget.recent.len() >= 2048 {
            budget.recent.pop_front();
        }
        budget.recent.push_back(event);
    }
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn serve_local(app: Arc<App>, port: u16) {
    let Ok(listener) = tokio::net::TcpListener::bind(("127.0.0.1", port)).await else {
        tracing::warn!(
            fault = "diagnostics_listener_failed",
            "cannot bind local diagnostics interface"
        );
        return;
    };
    let router = Router::new()
        .route("/diagnostics", get(read_local))
        .with_state(app);
    if axum::serve(listener, router).await.is_err() {
        tracing::warn!(
            fault = "diagnostics_listener_failed",
            "local diagnostics interface stopped"
        );
    }
}

async fn read_local(
    State(app): State<Arc<App>>,
    headers: HeaderMap,
) -> Result<Json<Value>, StatusCode> {
    // Prevent cross-origin pages from reading the loopback endpoint through DNS rebinding.
    let host = headers
        .get(axum::http::header::HOST)
        .and_then(|value| value.to_str().ok());
    if !host.is_some_and(|host| host.starts_with("127.0.0.1:") || host.starts_with("localhost:")) {
        return Err(StatusCode::FORBIDDEN);
    }
    let dir = app
        .diagnostics
        .dir
        .as_ref()
        .ok_or(StatusCode::SERVICE_UNAVAILABLE)?;
    Ok(Json(json!({
        "server": cliprelay_diagnostics::read(dir, "faults.jsonl", "faults.previous.jsonl", 200),
        "reported": cliprelay_diagnostics::read(dir, "reported.jsonl", "reported.previous.jsonl", 200)
    })))
}

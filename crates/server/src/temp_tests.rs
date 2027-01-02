use std::sync::{
    atomic::{AtomicI64, Ordering},
    Arc,
};

use axum::{http::HeaderMap, routing::get, Router};
use cliprelay_protocol::random_id;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio::sync::Mutex;
use tokio_tungstenite::{
    connect_async,
    tungstenite::{client::IntoClientRequest, Message},
};

use super::*;
use crate::{diagnostics, managed, App};

struct FakeClock(AtomicI64);

impl FakeClock {
    fn new(start_ms: i64) -> Self {
        Self(AtomicI64::new(start_ms))
    }
    fn advance(&self, delta_ms: i64) {
        self.0.fetch_add(delta_ms, Ordering::SeqCst);
    }
}

impl Clock for FakeClock {
    fn now_ms(&self) -> i64 {
        self.0.load(Ordering::SeqCst)
    }
}

fn spawn_test_server(
    config: TempConfig,
    managed_path: Option<std::path::PathBuf>,
) -> (
    std::net::SocketAddr,
    Arc<App>,
    Arc<FakeClock>,
    tokio::task::JoinHandle<()>,
) {
    let clock = Arc::new(FakeClock::new(1_800_000_000_000));
    let temp = Arc::new(TempState::new(config, clock.clone()));
    let app = Arc::new(App {
        transfers: Default::default(),
        rooms: Mutex::new(HashMap::new()),
        managed: managed::Managed::load(managed_path).expect("managed load"),
        diagnostics: diagnostics::Reports::new(None),
        temp,
        max_blob_bytes: 1024 * 1024,
        started: std::time::Instant::now(),
        last_fanout_ms: AtomicI64::new(0),
    });
    let router = Router::new()
        .route("/v2/rooms", post(managed::manage))
        .route("/healthz", get(|| async { "ok" }))
        .merge(router())
        .with_state(Arc::clone(&app));

    let std_listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
    std_listener.set_nonblocking(true).expect("nonblocking");
    let addr = std_listener.local_addr().expect("addr");
    let listener = tokio::net::TcpListener::from_std(std_listener).expect("tokio listener");
    let handle = tokio::spawn(async move {
        let _ = axum::serve(listener, router).await;
    });
    (addr, app, clock, handle)
}

async fn http_req(
    addr: std::net::SocketAddr,
    method: &str,
    path: &str,
    bearer_token: Option<&str>,
    body: Option<Value>,
) -> (u16, String) {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let mut stream = tokio::net::TcpStream::connect(addr).await.expect("connect");
    let payload = body.map(|b| b.to_string()).unwrap_or_default();
    let mut req = format!(
        "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nConnection: close\r\n",
        addr.port()
    );
    if let Some(tok) = bearer_token {
        req.push_str(&format!("Authorization: Bearer {tok}\r\n"));
    }
    if !payload.is_empty() {
        req.push_str("Content-Type: application/json\r\n");
        req.push_str(&format!("Content-Length: {}\r\n", payload.len()));
    }
    req.push_str("\r\n");
    req.push_str(&payload);
    stream.write_all(req.as_bytes()).await.expect("write");
    let mut buf = String::new();
    stream.read_to_string(&mut buf).await.expect("read");
    let status: u16 = buf
        .lines()
        .next()
        .and_then(|l| l.split_whitespace().nth(1))
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    let body_str = buf
        .split_once("\r\n\r\n")
        .map(|(_, b)| b.to_string())
        .unwrap_or_default();
    (status, body_str)
}

async fn post_json(
    addr: std::net::SocketAddr,
    path: &str,
    bearer_token: Option<&str>,
    body: Value,
) -> (u16, Value) {
    let (status, raw) = http_req(addr, "POST", path, bearer_token, Some(body)).await;
    let json = serde_json::from_str(&raw).unwrap_or(Value::Null);
    (status, json)
}

async fn ws_connect(
    addr: std::net::SocketAddr,
    path: &str,
    origin: Option<&str>,
) -> Result<
    tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>,
    tokio_tungstenite::tungstenite::Error,
> {
    let url = format!("ws://127.0.0.1:{}{path}", addr.port());
    let mut req = url.into_client_request().expect("ws req");
    if let Some(o) = origin {
        req.headers_mut()
            .insert("Origin", o.parse().expect("origin header"));
    }
    connect_async(req).await.map(|(ws, _)| ws)
}

async fn ws_recv_json(
    ws: &mut tokio_tungstenite::WebSocketStream<
        tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
    >,
) -> Value {
    let msg = tokio::time::timeout(Duration::from_secs(3), ws.next())
        .await
        .expect("ws timeout")
        .expect("ws eof")
        .expect("ws err");
    match msg {
        Message::Text(t) => serde_json::from_str(&t).expect("json frame"),
        other => panic!("expected text frame, got {other:?}"),
    }
}

fn temp_state_path(name: &str) -> std::path::PathBuf {
    std::env::temp_dir().join(format!("cliprelay-temp-test-{name}-{}.json", random_id()))
}

#[test]
fn temp_mode_fails_closed_on_missing_or_invalid() {
    assert_eq!(TempMode::parse(None), TempMode::Off);
    assert_eq!(TempMode::parse(Some("")), TempMode::Off);
    assert_eq!(TempMode::parse(Some("off")), TempMode::Off);
    assert_eq!(TempMode::parse(Some("managed_only")), TempMode::ManagedOnly);
    assert_eq!(TempMode::parse(Some("ALLOWLIST")), TempMode::Allowlist);
    assert_eq!(TempMode::parse(Some("open")), TempMode::Open);
    assert_eq!(TempMode::parse(Some("bogus_mode")), TempMode::Off);
}

#[test]
fn origin_validation_matches_host_or_allowlist() {
    let cfg = TempConfig::default();
    let mut h = HeaderMap::new();
    // Native clients without Origin are allowed.
    assert!(origin_allowed(&cfg, &h));
    // Matching same-origin passes.
    h.insert(header::HOST, "clip.example.com".parse().unwrap());
    h.insert(header::ORIGIN, "https://clip.example.com".parse().unwrap());
    assert!(origin_allowed(&cfg, &h));
    // Mismatching Origin rejected.
    h.insert(header::ORIGIN, "https://evil.example".parse().unwrap());
    assert!(!origin_allowed(&cfg, &h));
    // Explicit null Origin rejected.
    h.insert(header::ORIGIN, "null".parse().unwrap());
    assert!(!origin_allowed(&cfg, &h));
}

#[tokio::test]
async fn default_off_and_get_mutations_rejected() {
    let (addr, _app, _clock, handle) = spawn_test_server(TempConfig::default(), None);
    let (st, body) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}),
    )
    .await;
    assert_eq!(st, 503);
    assert_eq!(body["code"], "temp_disabled");

    for path in [
        "/v3/temp/pair",
        "/v3/temp/join",
        "/v3/temp/approve",
        "/v3/temp/cancel",
        "/v3/temp/lock",
        "/v3/temp/unlock",
        "/v3/temp/extend",
        "/v3/temp/end",
    ] {
        let (st, _) = http_req(addr, "GET", path, None, None).await;
        assert_eq!(st, 405, "GET {path} must return 405");
    }
    handle.abort();
}

#[tokio::test]
async fn managed_only_and_allowlist_enforce_authorization() {
    let path = temp_state_path("allowlist");
    let room_a = random_id();
    let mem_a = random_id();
    let sec_a = format!("{}{}", random_id(), random_id());
    let bearer_a = format!("m2.{room_a}.{mem_a}.{sec_a}");

    let room_b = random_id();
    let mem_b = random_id();
    let sec_b = format!("{}{}", random_id(), random_id());
    let bearer_b = format!("m2.{room_b}.{mem_b}.{sec_b}");

    // 1. managed_only on v1-only server (managed_path = None) rejects approve.
    let (addr_v1, _app_v1, _c, h1) = spawn_test_server(
        TempConfig {
            mode: TempMode::ManagedOnly,
            ..Default::default()
        },
        None,
    );
    let (st, p) = post_json(
        addr_v1,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}),
    )
    .await;
    assert_eq!(st, 200);
    let (st, body) = post_json(
        addr_v1,
        "/v3/temp/approve",
        Some(&bearer_a),
        json!({
            "pair_id": p["pair_id"],
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        }),
    )
    .await;
    assert_eq!(st, 403);
    assert_eq!(body["code"], "v2_required");
    h1.abort();

    // 2. allowlist empty rejects even valid v2 member.
    let (addr_empty, _app_e, _c, h2) = spawn_test_server(
        TempConfig {
            mode: TempMode::Allowlist,
            allowlist: HashSet::new(),
            ..Default::default()
        },
        Some(path.clone()),
    );
    let (st, _) = post_json(
        addr_empty,
        "/v2/rooms",
        None,
        json!({"op":"create","room":room_a,"member":mem_a,"secret":sec_a,"name":"A","device":"Mac"}),
    )
    .await;
    assert_eq!(st, 200);
    let (_, p) = post_json(
        addr_empty,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}),
    )
    .await;
    let (st, body) = post_json(
        addr_empty,
        "/v3/temp/approve",
        Some(&bearer_a),
        json!({
            "pair_id": p["pair_id"],
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        }),
    )
    .await;
    assert_eq!(st, 403);
    assert_eq!(body["code"], "allowlist_empty");
    h2.abort();

    // 3. allowlist with only room_a accepts room_a, rejects self-registered room_b.
    let mut allowlist = HashSet::new();
    allowlist.insert(room_a.clone());
    let (addr_al, _app_al, _c, h3) = spawn_test_server(
        TempConfig {
            mode: TempMode::Allowlist,
            allowlist,
            ..Default::default()
        },
        Some(path.clone()),
    );
    let (st, _) = post_json(
        addr_al,
        "/v2/rooms",
        None,
        json!({"op":"create","room":room_b,"member":mem_b,"secret":sec_b,"name":"B","device":"Other"}),
    )
    .await;
    assert_eq!(st, 200);
    let (_, p) = post_json(
        addr_al,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}),
    )
    .await;
    let (st, body) = post_json(
        addr_al,
        "/v3/temp/approve",
        Some(&bearer_b),
        json!({
            "pair_id": p["pair_id"],
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        }),
    )
    .await;
    assert_eq!(st, 403);
    assert_eq!(body["code"], "not_allowlisted");

    // room_a succeeds.
    let (st, appr) = post_json(
        addr_al,
        "/v3/temp/approve",
        Some(&bearer_a),
        json!({
            "pair_id": p["pair_id"],
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        }),
    )
    .await;
    assert_eq!(st, 200);
    assert_eq!(appr["state"], "pending_confirm");

    // Revoked member (after leave) is rejected.
    let (st, _) = post_json(addr_al, "/v2/rooms", Some(&bearer_a), json!({"op":"leave"})).await;
    assert_eq!(st, 200);
    let (_, p2) = post_json(
        addr_al,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCA"}),
    )
    .await;
    let (st, _) = post_json(
        addr_al,
        "/v3/temp/approve",
        Some(&bearer_a),
        json!({
            "pair_id": p2["pair_id"],
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        }),
    )
    .await;
    assert_eq!(st, 401);
    h3.abort();
    let _ = std::fs::remove_file(path);
}

#[tokio::test]
async fn qr_pair_full_two_client_ws_relay_lock_freeze_and_isolation() {
    let (addr, app, clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            ..Default::default()
        },
        None,
    );

    // Query-param tokens are always rejected.
    let (st, _) = http_req(addr, "GET", "/v3/temp/status?token=tp.abc", None, None).await;
    assert_eq!(st, 401);
    assert!(ws_connect(addr, "/v3/temp/ws?token=th.abc", None)
        .await
        .is_err());
    // Cross-origin browser upgrade rejected.
    assert!(
        ws_connect(addr, "/v3/temp/ws", Some("https://evil.example"))
            .await
            .is_err()
    );

    // Pre-populate a persistent room snapshot to verify complete isolation.
    {
        let mut rooms = app.rooms.lock().await;
        let entry = rooms.entry("managed:persist".into()).or_default();
        entry.seq = 42;
    }

    // 1. Guest registers wait pair; refresh invalidates old code.
    let (st, old_pair) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","device_hint":"Lab PC"}),
    )
    .await;
    assert_eq!(st, 200);
    let (st, pair) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({
            "mode":"wait",
            "guest_pk":"CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCA",
            "device_hint":"Lab PC",
            "preset":"quick",
            "replace_pair_id": old_pair["pair_id"],
            "replace_pair_token": old_pair["pair_token"]
        }),
    )
    .await;
    assert_eq!(st, 200);
    let pair_id = pair["pair_id"].as_str().unwrap().to_string();
    let pair_token = pair["pair_token"].as_str().unwrap().to_string();

    // Old pair is invalidated.
    let (st, _) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({
            "pair_id": old_pair["pair_id"],
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        }),
    )
    .await;
    assert_eq!(st, 409);

    // 2. Host approves atomically; duplicate approve fails with 409.
    let (st, appr) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({
            "pair_id": pair_id,
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "device_hint": "X100U"
        }),
    )
    .await;
    assert_eq!(st, 200);
    let session_id = appr["session_id"].as_str().unwrap().to_string();
    let host_token = appr["host_token"].as_str().unwrap().to_string();

    let (st_dup, _) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({
            "pair_id": pair_id,
            "host_pk": "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDA",
            "host_confirm": "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCA"
        }),
    )
    .await;
    assert_eq!(st_dup, 409);

    // 3. Read-only status reports approved without leaking guest_token;
    //    GET twice does NOT consume the handoff (M1-G).
    for _ in 0..2 {
        let (st, raw) = http_req(
            addr,
            "GET",
            &format!("/v3/temp/status?id={pair_id}"),
            Some(&pair_token),
            None,
        )
        .await;
        assert_eq!(st, 200);
        let j: Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(j["state"], "approved");
        assert_eq!(j["claim_available"], true);
        assert!(
            j.get("guest_token").is_none(),
            "GET status must never leak guest_token"
        );
    }

    // Explicit POST /v3/temp/claim is idempotent before guest WS auth (M1-E).
    let (st, handoff) = post_json(
        addr,
        "/v3/temp/claim",
        Some(&pair_token),
        json!({"id": pair_id}),
    )
    .await;
    assert_eq!(st, 200);
    assert_eq!(handoff["kind"], "pair_approved");
    let guest_token = handoff["guest_token"].as_str().unwrap().to_string();

    let (st_retry, handoff2) = post_json(
        addr,
        "/v3/temp/claim",
        Some(&pair_token),
        json!({"id": pair_id}),
    )
    .await;
    assert_eq!(st_retry, 200);
    assert_eq!(handoff2["guest_token"], guest_token);

    // 4. Both connect to /v3/temp/ws with first-frame auth.
    let mut host_ws = ws_connect(addr, "/v3/temp/ws", None)
        .await
        .expect("host ws");
    host_ws
        .send(Message::Text(
            json!({"v":3,"type":"auth","role":"host","session_id":session_id,"token":host_token})
                .to_string(),
        ))
        .await
        .unwrap();
    let authed_h = ws_recv_json(&mut host_ws).await;
    assert_eq!(authed_h["type"], "authed");
    assert_eq!(authed_h["state"], "pending_confirm");

    let mut guest_ws = ws_connect(addr, "/v3/temp/ws", None)
        .await
        .expect("guest ws");
    guest_ws
        .send(Message::Text(
            json!({"v":3,"type":"auth","role":"guest","session_id":session_id,"token":guest_token})
                .to_string(),
        ))
        .await
        .unwrap();
    let authed_g = ws_recv_json(&mut guest_ws).await;
    assert_eq!(authed_g["type"], "authed");
    assert_eq!(authed_g["state"], "pending_confirm");

    // Once guest authenticated on WS, handoff is immediately erased (M1-E / M1-H).
    let (st_after, _) = post_json(
        addr,
        "/v3/temp/claim",
        Some(&pair_token),
        json!({"id": pair_id}),
    )
    .await;
    assert_eq!(st_after, 404);

    // Content before key_confirm is rejected.
    host_ws
        .send(Message::Text(
            json!({"v":3,"type":"msg","id":random_id(),"blob":{"n":"bm9uY2U=","c":"Y3Q="}})
                .to_string(),
        ))
        .await
        .unwrap();
    let err = ws_recv_json(&mut host_ws).await;
    assert_eq!(err["type"], "error");
    assert_eq!(err["code"], "not_connected");

    // Both exchange key_confirm -> connected.
    host_ws
        .send(Message::Text(
            json!({"v":3,"type":"key_confirm","tag":"IIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIIA"})
                .to_string(),
        ))
        .await
        .unwrap();
    assert_eq!(ws_recv_json(&mut guest_ws).await["type"], "key_confirm");
    guest_ws
        .send(Message::Text(
            json!({"v":3,"type":"key_confirm","tag":"JJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJJA"})
                .to_string(),
        ))
        .await
        .unwrap();
    assert_eq!(ws_recv_json(&mut host_ws).await["type"], "key_confirm");
    assert_eq!(ws_recv_json(&mut host_ws).await["state"], "connected");
    assert_eq!(ws_recv_json(&mut guest_ws).await["state"], "connected");

    // 5. Bidirectional ciphertext relay + ack.
    let msg_id = random_id();
    host_ws
        .send(Message::Text(
            json!({"v":3,"type":"msg","id":msg_id,"blob":{"n":"bm9uY2U=","c":"c2VjcmV0"}})
                .to_string(),
        ))
        .await
        .unwrap();
    let got_g = ws_recv_json(&mut guest_ws).await;
    assert_eq!(got_g["type"], "msg");
    assert_eq!(got_g["from"], "host");
    assert_eq!(got_g["id"], msg_id);
    guest_ws
        .send(Message::Text(
            json!({"v":3,"type":"ack","id":msg_id}).to_string(),
        ))
        .await
        .unwrap();
    let ack_h = ws_recv_json(&mut host_ws).await;
    assert_eq!(ack_h["type"], "ack");
    assert_eq!(ack_h["id"], msg_id);

    // 6. Lock blocks msg; guest cannot unlock; host unlocks.
    let (st, _) = post_json(
        addr,
        "/v3/temp/lock",
        Some(&guest_token),
        json!({"session_id":session_id}),
    )
    .await;
    assert_eq!(st, 200);
    assert_eq!(ws_recv_json(&mut host_ws).await["state"], "locked");
    assert_eq!(ws_recv_json(&mut guest_ws).await["state"], "locked");

    let (st, _) = post_json(
        addr,
        "/v3/temp/unlock",
        Some(&guest_token),
        json!({"session_id":session_id}),
    )
    .await;
    assert_eq!(st, 403);

    host_ws
        .send(Message::Text(
            json!({"v":3,"type":"msg","id":random_id(),"blob":{"n":"bm9uY2U=","c":"Y3Q="}})
                .to_string(),
        ))
        .await
        .unwrap();
    let err = ws_recv_json(&mut host_ws).await;
    assert_eq!(err["code"], "locked");

    // 7. Disconnect while locked enters frozen; reconnect preserves locked!
    drop(guest_ws);
    let frozen = ws_recv_json(&mut host_ws).await;
    assert_eq!(frozen["state"], "frozen");

    clock.advance(10_000); // within 30 s grace
    let mut guest_ws2 = ws_connect(addr, "/v3/temp/ws", None)
        .await
        .expect("guest reconnect");
    guest_ws2
        .send(Message::Text(
            json!({"v":3,"type":"auth","role":"guest","session_id":session_id,"token":guest_token})
                .to_string(),
        ))
        .await
        .unwrap();
    let resumed_g = ws_recv_json(&mut guest_ws2).await;
    assert_eq!(resumed_g["type"], "authed");
    assert_eq!(resumed_g["state"], "locked");
    let _ = ws_recv_json(&mut host_ws).await; // resumed state frame

    // 8. Guest cannot extend; host can unlock and end; old token revoked.
    let (st, _) = post_json(
        addr,
        "/v3/temp/extend",
        Some(&guest_token),
        json!({"session_id":session_id,"duration_ms":60_000}),
    )
    .await;
    assert_eq!(st, 403);
    let (st, _) = post_json(
        addr,
        "/v3/temp/unlock",
        Some(&host_token),
        json!({"session_id":session_id}),
    )
    .await;
    assert_eq!(st, 200);
    let (st, _) = post_json(
        addr,
        "/v3/temp/end",
        Some(&host_token),
        json!({"session_id":session_id}),
    )
    .await;
    assert_eq!(st, 200);
    // Idempotent second end.
    let (st, _) = post_json(
        addr,
        "/v3/temp/end",
        Some(&host_token),
        json!({"session_id":session_id}),
    )
    .await;
    assert_eq!(st, 200);
    // Old token cannot unlock or extend after terminal state.
    let (st, _) = post_json(
        addr,
        "/v3/temp/extend",
        Some(&host_token),
        json!({"session_id":session_id,"duration_ms":60_000}),
    )
    .await;
    assert_eq!(st, 401);

    // 9. Persistent room state is 100% untouched.
    {
        let rooms = app.rooms.lock().await;
        let entry = rooms.get("managed:persist").expect("persist room intact");
        assert_eq!(entry.seq, 42);
        assert!(entry.latest.is_none());
    }
    handle.abort();
}

#[tokio::test]
async fn class_preset_locks_on_idle_and_hard_expires_at_deadline() {
    let (addr, app, clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            max_duration_ms: 2 * 60 * 60 * 1000,
            ..Default::default()
        },
        None,
    );
    let (_, pair) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","preset":"class"}),
    )
    .await;
    let deadline = clock.now_ms() + 40 * 60 * 1000;
    let (st, appr) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({
            "pair_id": pair["pair_id"],
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "preset": "class",
            "expires_at": deadline
        }),
    )
    .await;
    assert_eq!(st, 200);
    let sid = appr["session_id"].as_str().unwrap().to_string();
    let htok = appr["host_token"].as_str().unwrap().to_string();
    let (_, handoff) = post_json(
        addr,
        "/v3/temp/claim",
        Some(pair["pair_token"].as_str().unwrap()),
        json!({"id": pair["pair_id"]}),
    )
    .await;
    let gtok = handoff["guest_token"].as_str().unwrap().to_string();

    // Confirm both via WS.
    let mut hws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    let mut gws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    hws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
    ))
    .await
    .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"guest","session_id":sid,"token":gtok}).to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;
    hws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":"DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDA"})
            .to_string(),
    ))
    .await
    .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":"EEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEE"})
            .to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;

    // 10 min idle with pings does NOT destroy class session — only locks!
    clock.advance(5 * 60 * 1000);
    hws.send(Message::Text(json!({"v":3,"type":"ping"}).to_string()))
        .await
        .unwrap();
    assert_eq!(ws_recv_json(&mut hws).await["type"], "pong");
    clock.advance(5 * 60 * 1000);
    let (_, status) = post_json(addr, "/v3/temp/status", Some(&htok), json!({"id": sid})).await;
    assert_eq!(status["state"], "locked");

    // Host unlocks and continues.
    let (st, unlocked) = post_json(
        addr,
        "/v3/temp/unlock",
        Some(&htok),
        json!({"session_id": sid}),
    )
    .await;
    assert_eq!(st, 200);
    assert_eq!(unlocked["state"], "connected");

    // At hard deadline, even recent activity cannot prevent expiry.
    clock.advance(31 * 60 * 1000);
    let (_, status) = post_json(addr, "/v3/temp/status", Some(&htok), json!({"id": sid})).await;
    assert_eq!(status["state"], "expired");
    assert_eq!(status["reason"], "deadline");

    // Prune clears terminal session after retention window.
    clock.advance(TERMINAL_RETENTION_MS + 1000);
    app.temp.prune().await;
    let (pairs, handoffs, sessions, _, _) = app.temp.snapshot_counts().await;
    assert_eq!(pairs, 0);
    assert_eq!(handoffs, 0);
    assert_eq!(sessions, 0);
    handle.abort();
}

#[tokio::test]
async fn short_code_join_limit_and_disconnect_freeze_timeout() {
    let (addr, _app, clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            ..Default::default()
        },
        None,
    );
    let (st, slot) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"host_code","host_pk":"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA","preset":"custom"}),
    )
    .await;
    assert_eq!(st, 200);
    let code = slot["short_code"].as_str().unwrap().to_string();
    assert_eq!(code.len(), 6);
    let pair_id = slot["pair_id"].as_str().unwrap().to_string();
    let host_pair_tok = slot["pair_token"].as_str().unwrap().to_string();

    // First 3 joins succeed, 4th is capped.
    let mut join1 = Value::Null;
    for i in 0..4 {
        let (st, j) = post_json(
            addr,
            "/v3/temp/join",
            None,
            json!({"short_code": code, "guest_pk": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "device_hint": format!("PC-{i}")}),
        )
        .await;
        if i == 0 {
            join1 = j;
            assert_eq!(st, 200);
        } else if i < 3 {
            assert_eq!(st, 200);
        } else {
            assert_eq!(st, 409);
        }
    }

    // Wrong pair_token cannot approve host_code slot; slot remains intact.
    let (st, _) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({
            "pair_id": pair_id,
            "join_id": join1["join_id"],
            "pair_token": "tp.wrong",
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        }),
    )
    .await;
    assert_eq!(st, 401);

    // Real host approves join1.
    let (st, appr) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({
            "pair_id": pair_id,
            "join_id": join1["join_id"],
            "pair_token": host_pair_tok,
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        }),
    )
    .await;
    assert_eq!(st, 200);
    let sid = appr["session_id"].as_str().unwrap().to_string();
    let htok = appr["host_token"].as_str().unwrap().to_string();
    let (_, handoff) = post_json(
        addr,
        "/v3/temp/claim",
        Some(join1["pair_token"].as_str().unwrap()),
        json!({"id": pair_id}),
    )
    .await;
    let gtok = handoff["guest_token"].as_str().unwrap().to_string();

    // Connect both, confirm, then drop guest and advance past 30 s grace.
    let mut hws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    let mut gws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    hws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
    ))
    .await
    .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"guest","session_id":sid,"token":gtok}).to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;
    hws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":"DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDA"})
            .to_string(),
    ))
    .await
    .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":"EEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEE"})
            .to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;

    drop(gws);
    assert_eq!(ws_recv_json(&mut hws).await["state"], "frozen");
    clock.advance(FREEZE_GRACE_MS + 1);
    let (_, status) = post_json(addr, "/v3/temp/status", Some(&htok), json!({"id": sid})).await;
    assert_eq!(status["state"], "ended");
    assert_eq!(status["reason"], "freeze_timeout");
    handle.abort();
}

#[tokio::test]
async fn pending_pair_capacity_is_enforced() {
    let (addr, _app, _clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            max_pending_pairs: 2,
            ..Default::default()
        },
        None,
    );
    for expected in [200, 200, 503] {
        let (st, _) = post_json(
            addr,
            "/v3/temp/pair",
            None,
            json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}),
        )
        .await;
        assert_eq!(st, expected);
    }
    handle.abort();
}

#[tokio::test]
async fn quick_preset_idle_expiry_and_oversized_blob_rejected() {
    let (addr, _app, clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            max_blob_bytes: 128,
            ..Default::default()
        },
        None,
    );
    let (_, pair) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","preset":"quick"}),
    )
    .await;
    let (_, appr) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({
            "pair_id": pair["pair_id"],
            "host_pk": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA",
            "host_confirm": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "preset": "quick"
        }),
    )
    .await;
    let sid = appr["session_id"].as_str().unwrap().to_string();
    let htok = appr["host_token"].as_str().unwrap().to_string();
    let (_, handoff) = post_json(
        addr,
        "/v3/temp/claim",
        Some(pair["pair_token"].as_str().unwrap()),
        json!({"id": pair["pair_id"]}),
    )
    .await;
    let gtok = handoff["guest_token"].as_str().unwrap().to_string();

    let mut hws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    let mut gws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    hws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
    ))
    .await
    .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"guest","session_id":sid,"token":gtok}).to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;
    hws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":"DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDA"})
            .to_string(),
    ))
    .await
    .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":"EEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEE"})
            .to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;

    // Oversized blob rejected.
    let big = "A".repeat(200);
    hws.send(Message::Text(
        json!({"v":3,"type":"msg","id":random_id(),"blob":{"n":"bm9uY2U=","c":big}}).to_string(),
    ))
    .await
    .unwrap();
    let err = ws_recv_json(&mut hws).await;
    assert_eq!(err["code"], "payload_too_large");

    // 4 min idle locks quick preset (3 min threshold); ping still does not extend idle_end.
    clock.advance(4 * 60 * 1000);
    hws.send(Message::Text(json!({"v":3,"type":"ping"}).to_string()))
        .await
        .unwrap();
    let lock_ev = ws_recv_json(&mut hws).await;
    assert_eq!(lock_ev["state"], "locked");
    assert_eq!(lock_ev["reason"], "idle_lock");
    assert_eq!(ws_recv_json(&mut hws).await["type"], "pong");
    // 5 min idle expires quick preset despite being locked and receiving pings.
    clock.advance(60 * 1000);
    let (_, status) = post_json(addr, "/v3/temp/status", Some(&htok), json!({"id": sid})).await;
    assert_eq!(status["state"], "expired");
    assert_eq!(status["reason"], "idle_end");
    handle.abort();
}

// ============================================================================
// M1.1 Reliability, Crypto Interop, and Resource-Recycling Tests (M1-A..M1-I)
// ============================================================================

struct HkdfLen(usize);
impl ring::hkdf::KeyType for HkdfLen {
    fn len(&self) -> usize {
        self.0
    }
}

fn b64_std(bytes: &[u8]) -> String {
    const TABLE: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
        let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        out.push(if chunk.len() > 1 {
            TABLE[((n >> 6) & 63) as usize] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            TABLE[(n & 63) as usize] as char
        } else {
            '='
        });
    }
    out
}

fn b64_dec(s: &str) -> Vec<u8> {
    fn val(b: u8) -> Option<u8> {
        match b {
            b'A'..=b'Z' => Some(b - b'A'),
            b'a'..=b'z' => Some(b - b'a' + 26),
            b'0'..=b'9' => Some(b - b'0' + 52),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let bytes: Vec<u8> = s.bytes().filter(|&b| b != b'=').collect();
    let mut out = Vec::with_capacity(bytes.len() * 3 / 4);
    for chunk in bytes.chunks(4) {
        let mut n = 0u32;
        for (i, &c) in chunk.iter().enumerate() {
            n |= (val(c).expect("b64") as u32) << (18 - i * 6);
        }
        out.push((n >> 16) as u8);
        if chunk.len() > 2 {
            out.push((n >> 8) as u8);
        }
        if chunk.len() > 3 {
            out.push(n as u8);
        }
    }
    out
}

fn lp_append(buf: &mut Vec<u8>, data: &[u8]) {
    buf.extend_from_slice(&(data.len() as u32).to_be_bytes());
    buf.extend_from_slice(data);
}

fn transcript_hash(
    server_origin: &str,
    pair_id: &str,
    host_pk: &[u8],
    guest_pk: &[u8],
    preset: &str,
    expires_at: i64,
) -> Vec<u8> {
    let mut buf = Vec::new();
    buf.extend_from_slice(b"cliprelay-temp-v3-transcript");
    lp_append(&mut buf, server_origin.as_bytes());
    lp_append(&mut buf, pair_id.as_bytes());
    lp_append(&mut buf, host_pk);
    lp_append(&mut buf, guest_pk);
    lp_append(&mut buf, preset.as_bytes());
    buf.extend_from_slice(&(expires_at as u64).to_be_bytes());
    ring::digest::digest(&ring::digest::SHA256, &buf)
        .as_ref()
        .to_vec()
}

struct DerivedKeys {
    k_h2g: [u8; 32],
    k_g2h: [u8; 32],
    k_confirm: [u8; 32],
    sas: u32,
    th: Vec<u8>,
}

fn derive_temp_keys(
    my_priv: ring::agreement::EphemeralPrivateKey,
    peer_pk_bytes: &[u8],
    th: Vec<u8>,
) -> DerivedKeys {
    let peer_pk = ring::agreement::UnparsedPublicKey::new(&ring::agreement::X25519, peer_pk_bytes);
    ring::agreement::agree_ephemeral(my_priv, &peer_pk, |ss| {
        let salt = ring::hkdf::Salt::new(ring::hkdf::HKDF_SHA256, &th);
        let prk = salt.extract(ss);
        let mut k_h2g = [0u8; 32];
        let mut k_g2h = [0u8; 32];
        let mut k_confirm = [0u8; 32];
        let mut sas_b = [0u8; 4];
        prk.expand(&[b"cliprelay-temp-v3-h2g"], HkdfLen(32))
            .unwrap()
            .fill(&mut k_h2g)
            .unwrap();
        prk.expand(&[b"cliprelay-temp-v3-g2h"], HkdfLen(32))
            .unwrap()
            .fill(&mut k_g2h)
            .unwrap();
        prk.expand(&[b"cliprelay-temp-v3-confirm"], HkdfLen(32))
            .unwrap()
            .fill(&mut k_confirm)
            .unwrap();
        prk.expand(&[b"cliprelay-temp-v3-sas"], HkdfLen(4))
            .unwrap()
            .fill(&mut sas_b)
            .unwrap();
        DerivedKeys {
            k_h2g,
            k_g2h,
            k_confirm,
            sas: u32::from_be_bytes(sas_b) % 10000,
            th,
        }
    })
    .expect("x25519 agree")
}

fn hmac_tag(key: &[u8; 32], label: &[u8], th: &[u8]) -> Vec<u8> {
    let k = ring::hmac::Key::new(ring::hmac::HMAC_SHA256, key);
    let mut ctx = ring::hmac::Context::with_key(&k);
    ctx.update(label);
    ctx.update(th);
    ctx.sign().as_ref().to_vec()
}

fn hmac_verify(key: &[u8; 32], label: &[u8], th: &[u8], tag: &[u8]) -> bool {
    let k = ring::hmac::Key::new(ring::hmac::HMAC_SHA256, key);
    let mut data = Vec::with_capacity(label.len() + th.len());
    data.extend_from_slice(label);
    data.extend_from_slice(th);
    ring::hmac::verify(&k, &data, tag).is_ok()
}

#[tokio::test]
async fn m1a_real_x25519_hkdf_hmac_xchacha20_two_client_interop() {
    let (addr, _app, clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            ..Default::default()
        },
        None,
    );
    let rng = ring::rand::SystemRandom::new();
    let origin = format!("http://127.0.0.1:{}", addr.port());

    // Guest generates ephemeral X25519 keypair and creates QR wait pair.
    let g_priv = ring::agreement::EphemeralPrivateKey::generate(&ring::agreement::X25519, &rng)
        .expect("guest key");
    let g_pub = g_priv.compute_public_key().unwrap().as_ref().to_vec();
    let (st, pair) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk": b64url_nopad(&g_pub), "preset":"class", "device_hint":"Browser"}),
    )
    .await;
    assert_eq!(st, 200);
    let pair_id = pair["pair_id"].as_str().unwrap().to_string();
    let pair_token = pair["pair_token"].as_str().unwrap().to_string();

    // Host scans QR, generates ephemeral X25519 keypair, picks explicit session deadline.
    let h_priv = ring::agreement::EphemeralPrivateKey::generate(&ring::agreement::X25519, &rng)
        .expect("host key");
    let h_pub = h_priv.compute_public_key().unwrap().as_ref().to_vec();
    let session_deadline = clock.now_ms() + 45 * 60 * 1000;
    let h_th = transcript_hash(&origin, &pair_id, &h_pub, &g_pub, "class", session_deadline);
    let h_keys = derive_temp_keys(h_priv, &g_pub, h_th);
    let h_tag = hmac_tag(&h_keys.k_confirm, b"host", &h_keys.th);

    let (st, appr) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({
            "pair_id": pair_id,
            "host_pk": b64url_nopad(&h_pub),
            "host_confirm": b64url_nopad(&h_tag),
            "preset": "class",
            "expires_at": session_deadline,
            "device_hint": "X100U"
        }),
    )
    .await;
    assert_eq!(st, 200);
    assert_eq!(appr["expires_at"], session_deadline);
    let sid = appr["session_id"].as_str().unwrap().to_string();
    let htok = appr["host_token"].as_str().unwrap().to_string();

    // Guest claims handoff via POST /v3/temp/claim and derives matching keys.
    let (st, handoff) = post_json(
        addr,
        "/v3/temp/claim",
        Some(&pair_token),
        json!({"id": pair_id}),
    )
    .await;
    assert_eq!(st, 200);
    let gtok = handoff["guest_token"].as_str().unwrap().to_string();
    let rx_h_pub = b64_dec(
        &handoff["host_pk"]
            .as_str()
            .unwrap()
            .replace('-', "+")
            .replace('_', "/"),
    );
    let rx_h_tag = b64_dec(
        &handoff["host_confirm"]
            .as_str()
            .unwrap()
            .replace('-', "+")
            .replace('_', "/"),
    );
    let rx_exp = handoff["expires_at"].as_i64().unwrap();
    let rx_preset = handoff["preset"].as_str().unwrap();

    // Tampered parameter MUST fail HMAC verification.
    let bad_th = transcript_hash(&origin, &pair_id, &rx_h_pub, &g_pub, "quick", rx_exp);
    assert_ne!(bad_th, h_keys.th);

    let g_th = transcript_hash(&origin, &pair_id, &rx_h_pub, &g_pub, rx_preset, rx_exp);
    let g_keys = derive_temp_keys(g_priv, &rx_h_pub, g_th);
    assert_eq!(h_keys.sas, g_keys.sas, "SAS must match on both ends");
    assert_eq!(h_keys.k_h2g, g_keys.k_h2g);
    assert_eq!(h_keys.k_g2h, g_keys.k_g2h);
    assert!(
        hmac_verify(&g_keys.k_confirm, b"host", &g_keys.th, &rx_h_tag),
        "guest must verify host_confirm HMAC"
    );
    assert!(
        !hmac_verify(&g_keys.k_confirm, b"host", &bad_th, &rx_h_tag),
        "tampered transcript must fail HMAC verification"
    );
    let g_tag = hmac_tag(&g_keys.k_confirm, b"guest", &g_keys.th);

    // Connect both clients: HOST FIRST, sends key_confirm BEFORE guest connects (M1-B).
    let mut hws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    hws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
    ))
    .await
    .unwrap();
    assert_eq!(ws_recv_json(&mut hws).await["state"], "pending_confirm");
    hws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag": b64url_nopad(&h_tag)}).to_string(),
    ))
    .await
    .unwrap();

    // Guest connects SECOND and MUST receive cached host key_confirm immediately after authed.
    let mut gws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"guest","session_id":sid,"token":gtok}).to_string(),
    ))
    .await
    .unwrap();
    assert_eq!(ws_recv_json(&mut gws).await["state"], "pending_confirm");
    let cached_kc = ws_recv_json(&mut gws).await;
    assert_eq!(cached_kc["type"], "key_confirm");
    assert_eq!(cached_kc["from"], "host");
    assert!(hmac_verify(
        &g_keys.k_confirm,
        b"host",
        &g_keys.th,
        &b64_dec(
            &cached_kc["tag"]
                .as_str()
                .unwrap()
                .replace('-', "+")
                .replace('_', "/")
        )
    ));

    // Guest sends key_confirm -> Host verifies and both enter connected.
    gws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag": b64url_nopad(&g_tag)}).to_string(),
    ))
    .await
    .unwrap();
    let h_got_kc = ws_recv_json(&mut hws).await;
    assert_eq!(h_got_kc["type"], "key_confirm");
    assert!(hmac_verify(
        &h_keys.k_confirm,
        b"guest",
        &h_keys.th,
        &b64_dec(
            &h_got_kc["tag"]
                .as_str()
                .unwrap()
                .replace('-', "+")
                .replace('_', "/")
        )
    ));
    assert_eq!(ws_recv_json(&mut hws).await["state"], "connected");
    assert_eq!(ws_recv_json(&mut gws).await["state"], "connected");

    // Real XChaCha20-Poly1305 directional encryption (leading zeros, CJK, spaces, newlines, image).
    let h_tx = cliprelay_protocol::Crypto::from_key_bytes(h_keys.k_h2g);
    let g_rx = cliprelay_protocol::Crypto::from_key_bytes(g_keys.k_h2g);
    let sample_text = "0042  你好 世界\nline 2  🚀";
    let blob = h_tx
        .seal(&cliprelay_protocol::ClipPayload::Text {
            t: sample_text.into(),
        })
        .unwrap();
    hws.send(Message::Text(
        json!({"v":3,"type":"msg","id":random_id(),"blob":blob}).to_string(),
    ))
    .await
    .unwrap();
    let fwd = ws_recv_json(&mut gws).await;
    let rx_blob: cliprelay_protocol::Blob = serde_json::from_value(fwd["blob"].clone()).unwrap();
    match g_rx.open(&rx_blob).unwrap() {
        cliprelay_protocol::ClipPayload::Text { t } => assert_eq!(t, sample_text),
        _ => panic!("expected text"),
    }

    // Guest -> Host simulated PNG image payload.
    let g_tx = cliprelay_protocol::Crypto::from_key_bytes(g_keys.k_g2h);
    let h_rx = cliprelay_protocol::Crypto::from_key_bytes(h_keys.k_g2h);
    let img_bytes = vec![137u8, 80, 78, 71, 13, 10, 26, 10, 0, 1, 2, 3];
    let img_blob = g_tx
        .seal(&cliprelay_protocol::ClipPayload::Image {
            mime: "image/png".into(),
            w: 1,
            h: 1,
            b64: b64_std(&img_bytes),
        })
        .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"msg","id":random_id(),"blob":img_blob}).to_string(),
    ))
    .await
    .unwrap();
    let fwd_img = ws_recv_json(&mut hws).await;
    let rx_img_blob: cliprelay_protocol::Blob =
        serde_json::from_value(fwd_img["blob"].clone()).unwrap();
    assert_eq!(
        h_rx.open(&rx_img_blob).unwrap().into_image().unwrap().0,
        img_bytes
    );
    handle.abort();
}

#[tokio::test]
async fn m1c_frozen_requires_both_peers_and_keeps_original_deadline() {
    let (addr, app, clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            ..Default::default()
        },
        None,
    );
    let (_, pair) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","preset":"custom"}),
    )
    .await;
    let (_, appr) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({"pair_id": pair["pair_id"], "host_pk":"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA", "host_confirm":"FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFA"}),
    )
    .await;
    let sid = appr["session_id"].as_str().unwrap().to_string();
    let htok = appr["host_token"].as_str().unwrap().to_string();
    let (_, handoff) = post_json(
        addr,
        "/v3/temp/claim",
        Some(pair["pair_token"].as_str().unwrap()),
        json!({"id": pair["pair_id"]}),
    )
    .await;
    let gtok = handoff["guest_token"].as_str().unwrap().to_string();

    let mut hws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    let mut gws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    hws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
    ))
    .await
    .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"guest","session_id":sid,"token":gtok}).to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;
    hws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":"DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDA"})
            .to_string(),
    ))
    .await
    .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":"EEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEE"})
            .to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;

    // Guest drops -> Frozen. Host reconnects repeatedly -> MUST remain Frozen!
    drop(gws);
    assert_eq!(ws_recv_json(&mut hws).await["state"], "frozen");
    clock.advance(15_000);
    let mut hws2 = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    hws2.send(Message::Text(
        json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
    ))
    .await
    .unwrap();
    let authed_h2 = ws_recv_json(&mut hws2).await;
    assert_eq!(
        authed_h2["state"], "frozen",
        "single peer must not unfreeze session"
    );

    // Late close of replaced old host socket must NOT affect hws2.
    drop(hws);
    tokio::time::sleep(Duration::from_millis(50)).await;
    let (_, st_mid) = post_json(addr, "/v3/temp/status", Some(&htok), json!({"id": sid})).await;
    assert_eq!(st_mid["state"], "frozen");

    // Original freeze deadline is NOT reset by host reconnect: +16 s > 30 s total -> Ended!
    clock.advance(16_000);
    let (_, st_end) = post_json(addr, "/v3/temp/status", Some(&htok), json!({"id": sid})).await;
    assert_eq!(st_end["state"], "ended");
    assert_eq!(st_end["reason"], "freeze_timeout");

    // Prune cleans up everything.
    clock.advance(TERMINAL_RETENTION_MS + 1000);
    drop(hws2);
    tokio::time::sleep(Duration::from_millis(50)).await;
    app.temp.prune().await;
    assert_eq!(app.temp.snapshot_counts().await, (0, 0, 0, 0, 0));
    handle.abort();
}

#[tokio::test]
async fn m1e_concurrent_approve_creates_single_session_and_m1f_confirm_timeout() {
    let (addr, app, clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            ..Default::default()
        },
        None,
    );
    let (_, pair) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","preset":"class"}),
    )
    .await;
    let pid = pair["pair_id"].as_str().unwrap().to_string();
    let ptok = pair["pair_token"].as_str().unwrap().to_string();

    // Two concurrent approve calls -> exactly 1 succeeds (200), 1 fails (409).
    let (r1, r2) = tokio::join!(
        post_json(
            addr,
            "/v3/temp/approve",
            None,
            json!({"pair_id": pid, "host_pk":"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA", "host_confirm":"GGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGGA"})
        ),
        post_json(
            addr,
            "/v3/temp/approve",
            None,
            json!({"pair_id": pid, "host_pk":"CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCA", "host_confirm":"HHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHHA"})
        )
    );
    let mut codes = vec![r1.0, r2.0];
    codes.sort();
    assert_eq!(codes, vec![200, 409]);

    // M1-F: Unconfirmed class session (90 min duration) expires after 60 s confirm timeout.
    clock.advance(PENDING_CONFIRM_TIMEOUT_MS + 1);
    let (st, _) = post_json(addr, "/v3/temp/claim", Some(&ptok), json!({"id": pid})).await;
    assert_eq!(st, 410);
    clock.advance(TERMINAL_RETENTION_MS + 1);
    app.temp.prune().await;
    assert_eq!(app.temp.snapshot_counts().await, (0, 0, 0, 0, 0));
    handle.abort();
}

#[tokio::test]
async fn m1i_slow_consumer_does_not_block_healthy_session_and_auth_timeout() {
    let (addr, app, _clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            ..Default::default()
        },
        None,
    );

    // Helper to open & confirm a session.
    async fn open_session(
        addr: std::net::SocketAddr,
    ) -> (
        tokio_tungstenite::WebSocketStream<
            tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
        >,
        tokio_tungstenite::WebSocketStream<
            tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
        >,
        String,
        String,
    ) {
        let (_, pair) = post_json(
            addr,
            "/v3/temp/pair",
            None,
            json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}),
        )
        .await;
        let (_, appr) = post_json(
            addr,
            "/v3/temp/approve",
            None,
            json!({"pair_id": pair["pair_id"], "host_pk":"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA", "host_confirm":"FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFA"}),
        )
        .await;
        let sid = appr["session_id"].as_str().unwrap().to_string();
        let htok = appr["host_token"].as_str().unwrap().to_string();
        let (_, handoff) = post_json(
            addr,
            "/v3/temp/claim",
            Some(pair["pair_token"].as_str().unwrap()),
            json!({"id": pair["pair_id"]}),
        )
        .await;
        let gtok = handoff["guest_token"].as_str().unwrap().to_string();
        let mut hws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
        let mut gws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
        hws.send(Message::Text(
            json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
        ))
        .await
        .unwrap();
        gws.send(Message::Text(
            json!({"v":3,"type":"auth","role":"guest","session_id":sid,"token":gtok}).to_string(),
        ))
        .await
        .unwrap();
        let _ = ws_recv_json(&mut hws).await;
        let _ = ws_recv_json(&mut gws).await;
        hws.send(Message::Text(
            json!({"v":3,"type":"key_confirm","tag":"DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDA"})
                .to_string(),
        ))
        .await
        .unwrap();
        gws.send(Message::Text(
            json!({"v":3,"type":"key_confirm","tag":"EEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEE"})
                .to_string(),
        ))
        .await
        .unwrap();
        let _ = ws_recv_json(&mut hws).await;
        let _ = ws_recv_json(&mut gws).await;
        let _ = ws_recv_json(&mut hws).await;
        let _ = ws_recv_json(&mut gws).await;
        (hws, gws, sid, htok)
    }

    // 1. Healthy session works while another session's peer stalls.
    let (mut slow_h, _slow_g_unread, slow_sid, slow_htok) = open_session(addr).await;
    let (mut ok_h, mut ok_g, ok_sid, ok_htok) = open_session(addr).await;
    for _ in 0..3 {
        let _ = slow_h
            .send(Message::Text(
                json!({"v":3,"type":"msg","id":random_id(),"blob":{"n":"bm9uY2U=","c":"Y3Q="}})
                    .to_string(),
            ))
            .await;
    }
    ok_h.send(Message::Text(
        json!({"v":3,"type":"msg","id":random_id(),"blob":{"n":"bm9uY2U=","c":"aGVhbHRoeQ=="}})
            .to_string(),
    ))
    .await
    .unwrap();
    let got_ok = ws_recv_json(&mut ok_g).await;
    assert_eq!(got_ok["blob"]["c"], "aGVhbHRoeQ==");

    // 2. Real 5 s first-frame auth timeout closes unauthenticated socket.
    let mut idle_ws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    let timeout_frame = tokio::time::timeout(Duration::from_secs(7), idle_ws.next())
        .await
        .expect("server must close within 7 s")
        .expect("frame")
        .expect("ok");
    if let Message::Text(t) = timeout_frame {
        let j: Value = serde_json::from_str(&t).unwrap();
        assert_eq!(j["code"], "auth_timeout");
    } else {
        panic!("expected auth_timeout text frame");
    }

    // Cleanup both sessions and verify zero leaked connections / buffer bytes.
    let _ = post_json(
        addr,
        "/v3/temp/end",
        Some(&slow_htok),
        json!({"session_id": slow_sid}),
    )
    .await;
    let _ = post_json(
        addr,
        "/v3/temp/end",
        Some(&ok_htok),
        json!({"session_id": ok_sid}),
    )
    .await;
    drop(slow_h);
    drop(_slow_g_unread);
    drop(ok_h);
    drop(ok_g);
    tokio::time::sleep(Duration::from_millis(80)).await;
    let (_, _, _, conns, buf) = app.temp.snapshot_counts().await;
    assert_eq!(conns, 0);
    assert_eq!(buf, 0);
    handle.abort();
}

#[tokio::test]
async fn m1d_stale_queued_content_blocked_and_handoff_erased_on_end() {
    let (addr, _app, clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            ..Default::default()
        },
        None,
    );
    let (_, pair) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}),
    )
    .await;
    let pid = pair["pair_id"].as_str().unwrap().to_string();
    let ptok = pair["pair_token"].as_str().unwrap().to_string();
    let (_, appr) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({"pair_id": pid, "host_pk":"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA", "host_confirm":"FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFA"}),
    )
    .await;
    let sid = appr["session_id"].as_str().unwrap().to_string();
    let htok = appr["host_token"].as_str().unwrap().to_string();

    // M1-H: Ending session before guest claims erases unclaimed handoff immediately.
    let (st, _) = post_json(
        addr,
        "/v3/temp/end",
        Some(&htok),
        json!({"session_id": sid}),
    )
    .await;
    assert_eq!(st, 200);
    let (st_claim, _) = post_json(addr, "/v3/temp/claim", Some(&ptok), json!({"id": pid})).await;
    assert!(matches!(st_claim, 404 | 410));

    // M1-D: Re-verify dequeue gate drops stale content frames on lock/expiry and frees buffer_bytes.
    let (tx, mut rx) = mpsc::channel::<QueuedFrame>(4);
    let buf = AtomicUsize::new(0);
    let mut session = TempSession {
        session_id: "s1".into(),
        host_token_digest: "h".into(),
        guest_token_digest: "g".into(),
        host_device: "H".into(),
        guest_device: "G".into(),
        host_confirmed: true,
        guest_confirmed: true,
        host_confirm_tag: None,
        guest_confirm_tag: None,
        host_tag_delivered_to: None,
        guest_tag_delivered_to: None,
        auth_epoch: 0,
        preset: Preset::Class,
        created_at: clock.now_ms(),
        expires_at: clock.now_ms() + 10_000,
        last_activity_at: clock.now_ms(),
        state: SessionState::Connected,
        state_before_freeze: None,
        frozen_until: None,
        terminal_at: None,
        end_reason: None,
        host_ws: None,
        guest_ws: Some(PeerHandle {
            conn_id: "conn-1".into(),
            tx: tx.clone(),
        }),
    };
    try_enqueue_kind(
        &tx,
        "secret-content".into(),
        false,
        true,
        session.auth_epoch,
        &buf,
        usize::MAX,
    )
    .unwrap();
    assert_eq!(buf.load(Ordering::Relaxed), 14);
    // Session locks while frame is still queued.
    session.state = SessionState::Locked;
    session.auth_epoch = session.auth_epoch.wrapping_add(1);
    let frame = rx.try_recv().unwrap();
    buf.fetch_sub(frame.bytes, Ordering::AcqRel);
    assert!(
        !is_content_delivery_allowed(&session, Role::Guest, "conn-1", frame.epoch),
        "locked session must discard queued content frame"
    );
    assert_eq!(buf.load(Ordering::Relaxed), 0);

    // P4: Unlocking immediately must STILL reject the pre-lock frame (auth_epoch mismatch)!
    session.state = SessionState::Connected;
    session.auth_epoch = session.auth_epoch.wrapping_add(1);
    assert!(
        !is_content_delivery_allowed(&session, Role::Guest, "conn-1", frame.epoch),
        "pre-lock frame must never replay after unlock"
    );

    // Same check across freeze -> resume.
    try_enqueue_kind(
        &tx,
        "pre-freeze-msg".into(),
        false,
        true,
        session.auth_epoch,
        &buf,
        usize::MAX,
    )
    .unwrap();
    let pre_freeze = rx.try_recv().unwrap();
    buf.fetch_sub(pre_freeze.bytes, Ordering::AcqRel);
    session.state = SessionState::Frozen;
    session.auth_epoch = session.auth_epoch.wrapping_add(1);
    session.state = SessionState::Connected;
    session.auth_epoch = session.auth_epoch.wrapping_add(1);
    assert!(
        !is_content_delivery_allowed(&session, Role::Guest, "conn-1", pre_freeze.epoch),
        "pre-freeze frame must never replay after resume"
    );

    // Fresh frame stamped with the new epoch MUST be allowed.
    try_enqueue_kind(
        &tx,
        "fresh-msg".into(),
        false,
        true,
        session.auth_epoch,
        &buf,
        usize::MAX,
    )
    .unwrap();
    let fresh = rx.try_recv().unwrap();
    buf.fetch_sub(fresh.bytes, Ordering::AcqRel);
    assert!(is_content_delivery_allowed(
        &session,
        Role::Guest,
        "conn-1",
        fresh.epoch
    ));

    // Same check after hard deadline expiry.
    try_enqueue_kind(
        &tx,
        "late-msg".into(),
        false,
        true,
        session.auth_epoch,
        &buf,
        usize::MAX,
    )
    .unwrap();
    session.state = SessionState::Connected;
    clock.advance(20_000);
    session.evaluate_clock(clock.now_ms(), &buf);
    let frame2 = rx.try_recv().unwrap();
    buf.fetch_sub(frame2.bytes, Ordering::AcqRel);
    assert!(session.state.is_terminal());
    assert_eq!(session.end_reason.as_deref(), Some("deadline"));
    // Drain the queued terminal control frame (104 B) and confirm accounting returns to 0.
    let ctrl = rx.try_recv().unwrap();
    assert!(!ctrl.is_content);
    assert!(ctrl.close_after);
    buf.fetch_sub(ctrl.bytes, Ordering::AcqRel);
    assert_eq!(buf.load(Ordering::Relaxed), 0);
    handle.abort();
}

// ============================================================================
// Final M1.1 Closure Tests: P1, P2, P3, M1-F, M1-I
// ============================================================================

fn b64url_nopad(bytes: &[u8]) -> String {
    b64_std(bytes)
        .replace('+', "-")
        .replace('/', "_")
        .trim_end_matches('=')
        .to_string()
}

#[test]
fn p2_valid_pk_enforces_strict_unpadded_base64url() {
    let raw = [0xABu8; 32];
    let good = b64url_nopad(&raw);
    assert_eq!(good.len(), 43);
    assert!(valid_pk(&good));
    assert!(!valid_pk(&b64_std(&raw))); // padded standard base64 rejected
    assert!(!valid_pk("short"));
    assert!(!valid_pk(&format!("{good}=")));
}

#[tokio::test]
async fn p1_p2_all_six_pairing_modes_and_v3_aad_interop() {
    let (addr, _app, clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            max_duration_ms: 2 * 60 * 60 * 1000,
            ..Default::default()
        },
        None,
    );
    let rng = ring::rand::SystemRandom::new();
    let origin = format!("http://127.0.0.1:{}", addr.port());

    let cases: Vec<(&str, &str, Option<i64>, Option<i64>)> = vec![
        ("wait", "custom", None, None),
        ("wait", "quick", Some(180_000), None),
        ("wait", "class", None, Some(clock.now_ms() + 45 * 60_000)),
        ("host_code", "custom", None, None),
        ("host_code", "quick", Some(240_000), None),
        (
            "host_code",
            "class",
            None,
            Some(clock.now_ms() + 50 * 60_000),
        ),
    ];

    for (mode, preset, dur_ms, abs_exp) in cases {
        let g_priv =
            ring::agreement::EphemeralPrivateKey::generate(&ring::agreement::X25519, &rng).unwrap();
        let g_pub = g_priv.compute_public_key().unwrap().as_ref().to_vec();
        let g_pub_u = b64url_nopad(&g_pub);

        let h_priv =
            ring::agreement::EphemeralPrivateKey::generate(&ring::agreement::X25519, &rng).unwrap();
        let h_pub = h_priv.compute_public_key().unwrap().as_ref().to_vec();
        let h_pub_u = b64url_nopad(&h_pub);

        let (pair_id, guest_pair_tok, host_pair_tok, join_id) = if mode == "wait" {
            let (st, p) = post_json(
                addr,
                "/v3/temp/pair",
                None,
                json!({"mode":"wait","guest_pk":g_pub_u,"preset":preset}),
            )
            .await;
            assert_eq!(st, 200);
            (
                p["pair_id"].as_str().unwrap().to_string(),
                p["pair_token"].as_str().unwrap().to_string(),
                None,
                None,
            )
        } else {
            let mut slot_req = json!({"mode":"host_code","host_pk":h_pub_u,"preset":preset});
            if let Some(d) = dur_ms {
                slot_req["duration_ms"] = json!(d);
            }
            if let Some(e) = abs_exp {
                slot_req["expires_at"] = json!(e);
            }
            let (st, slot) = post_json(addr, "/v3/temp/pair", None, slot_req).await;
            assert_eq!(st, 200);
            let code = slot["short_code"].as_str().unwrap().to_string();
            let pid = slot["pair_id"].as_str().unwrap().to_string();
            let hptok = slot["pair_token"].as_str().unwrap().to_string();
            let (st, j) = post_json(
                addr,
                "/v3/temp/join",
                None,
                json!({"short_code":code,"guest_pk":g_pub_u,"device_hint":"Browser"}),
            )
            .await;
            assert_eq!(st, 200);
            // P1: join MUST distinguish pair_expires_at and expose preset / requested duration.
            assert!(j.get("pair_expires_at").is_some());
            assert_eq!(j["preset"], preset);
            (
                pid,
                j["pair_token"].as_str().unwrap().to_string(),
                Some(hptok),
                Some(j["join_id"].as_str().unwrap().to_string()),
            )
        };

        // Simulate realistic approval delay before host signs transcript.
        clock.advance(2_000);
        let session_exp = abs_exp.unwrap_or_else(|| {
            clock.now_ms()
                + dur_ms.unwrap_or(match preset {
                    "quick" => 600_000,
                    "class" => 5_400_000,
                    _ => 1_800_000,
                })
        });
        let h_th = transcript_hash(&origin, &pair_id, &h_pub, &g_pub, preset, session_exp);
        let h_keys = derive_temp_keys(h_priv, &g_pub, h_th);
        let h_tag = hmac_tag(&h_keys.k_confirm, b"host", &h_keys.th);

        let mut appr_req = json!({
            "pair_id": pair_id,
            "host_pk": h_pub_u,
            "host_confirm": b64url_nopad(&h_tag),
            "preset": preset,
            "expires_at": session_exp,
        });
        if let Some(j) = &join_id {
            appr_req["join_id"] = json!(j);
        }
        if let Some(t) = &host_pair_tok {
            appr_req["pair_token"] = json!(t);
        }
        let (st, appr) = post_json(addr, "/v3/temp/approve", None, appr_req).await;
        assert_eq!(st, 200, "approve failed for {mode}/{preset}");
        let sid = appr["session_id"].as_str().unwrap().to_string();
        let htok = appr["host_token"].as_str().unwrap().to_string();

        let (st, claim) = post_json(
            addr,
            "/v3/temp/claim",
            Some(&guest_pair_tok),
            json!({"id": pair_id}),
        )
        .await;
        assert_eq!(st, 200);
        let gtok = claim["guest_token"].as_str().unwrap().to_string();
        let rx_exp = claim["expires_at"].as_i64().unwrap();
        let rx_preset = claim["preset"].as_str().unwrap();
        let g_th = transcript_hash(&origin, &pair_id, &h_pub, &g_pub, rx_preset, rx_exp);
        let g_keys = derive_temp_keys(g_priv, &h_pub, g_th);
        assert_eq!(h_keys.sas, g_keys.sas);
        assert!(hmac_verify(&g_keys.k_confirm, b"host", &g_keys.th, &h_tag));
        let g_tag = hmac_tag(&g_keys.k_confirm, b"guest", &g_keys.th);

        // Connect both & exchange confirmations.
        let mut hws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
        let mut gws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
        hws.send(Message::Text(
            json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
        ))
        .await
        .unwrap();
        gws.send(Message::Text(
            json!({"v":3,"type":"auth","role":"guest","session_id":sid,"token":gtok}).to_string(),
        ))
        .await
        .unwrap();
        let _ = ws_recv_json(&mut hws).await;
        let _ = ws_recv_json(&mut gws).await;
        hws.send(Message::Text(
            json!({"v":3,"type":"key_confirm","tag": b64url_nopad(&h_tag)}).to_string(),
        ))
        .await
        .unwrap();
        gws.send(Message::Text(
            json!({"v":3,"type":"key_confirm","tag": b64url_nopad(&g_tag)}).to_string(),
        ))
        .await
        .unwrap();
        let _ = ws_recv_json(&mut hws).await;
        let _ = ws_recv_json(&mut gws).await;
        assert_eq!(ws_recv_json(&mut hws).await["state"], "connected");
        assert_eq!(ws_recv_json(&mut gws).await["state"], "connected");

        // P2: Formal v3 AAD message encryption (`session_id:role:msg_id`).
        let msg_id = random_id();
        let aad = cliprelay_protocol::temp_v3_aad(&sid, "host", &msg_id);
        let h_tx = cliprelay_protocol::Crypto::from_key_bytes(h_keys.k_h2g);
        let g_rx = cliprelay_protocol::Crypto::from_key_bytes(g_keys.k_h2g);
        let payload_text = format!("0042 {mode}/{preset}\n  中文 🚀");
        let blob = h_tx
            .seal_with_aad(
                &cliprelay_protocol::ClipPayload::Text {
                    t: payload_text.clone(),
                },
                aad.as_bytes(),
            )
            .unwrap();
        hws.send(Message::Text(
            json!({"v":3,"type":"msg","id":msg_id,"blob":blob}).to_string(),
        ))
        .await
        .unwrap();
        let fwd = ws_recv_json(&mut gws).await;
        let rx_id = fwd["id"].as_str().unwrap();
        let rx_role = fwd["from"].as_str().unwrap();
        let rx_aad = cliprelay_protocol::temp_v3_aad(&sid, rx_role, rx_id);
        let rx_blob: cliprelay_protocol::Blob =
            serde_json::from_value(fwd["blob"].clone()).unwrap();
        match g_rx.open_with_aad(&rx_blob, rx_aad.as_bytes()).unwrap() {
            cliprelay_protocol::ClipPayload::Text { t } => assert_eq!(t, payload_text),
            _ => panic!("expected text"),
        }
        // Wrong AAD role must fail decryption.
        assert!(g_rx
            .open_with_aad(
                &rx_blob,
                cliprelay_protocol::temp_v3_aad(&sid, "guest", rx_id).as_bytes()
            )
            .is_err());

        let _ = post_json(
            addr,
            "/v3/temp/end",
            Some(&htok),
            json!({"session_id": sid}),
        )
        .await;
    }
    handle.abort();
}

#[tokio::test]
async fn p3_guest_first_disconnect_and_reconnect_completes_confirmation() {
    let (addr, _app, _clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            ..Default::default()
        },
        None,
    );
    let (_, pair) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":b64url_nopad(&[1u8;32])}),
    )
    .await;
    let (_, appr) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({"pair_id":pair["pair_id"],"host_pk":b64url_nopad(&[2u8;32]),"host_confirm":b64url_nopad(&[3u8;32])}),
    )
    .await;
    let sid = appr["session_id"].as_str().unwrap().to_string();
    let htok = appr["host_token"].as_str().unwrap().to_string();
    let (_, claim) = post_json(
        addr,
        "/v3/temp/claim",
        Some(pair["pair_token"].as_str().unwrap()),
        json!({"id": pair["pair_id"]}),
    )
    .await;
    let gtok = claim["guest_token"].as_str().unwrap().to_string();

    // Guest connects first, sends confirmation, then disconnects BEFORE host connects.
    let mut gws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"guest","session_id":sid,"token":gtok}).to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut gws).await;
    gws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":b64url_nopad(&[4u8;32])}).to_string(),
    ))
    .await
    .unwrap();
    drop(gws);
    tokio::time::sleep(Duration::from_millis(40)).await;

    // Host connects, receives guest's cached tag, sends host tag (guest offline).
    let mut hws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    hws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
    ))
    .await
    .unwrap();
    assert_eq!(ws_recv_json(&mut hws).await["state"], "pending_confirm");
    let got_g = ws_recv_json(&mut hws).await;
    assert_eq!(got_g["type"], "key_confirm");
    assert_eq!(got_g["from"], "guest");
    hws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":b64url_nopad(&[5u8;32])}).to_string(),
    ))
    .await
    .unwrap();
    // Guest has NOT yet received host's tag -> must still be pending_confirm!
    let (_, st) = post_json(addr, "/v3/temp/status", Some(&htok), json!({"id": sid})).await;
    assert_eq!(st["state"], "pending_confirm");

    // Guest reconnects -> receives host's cached tag -> NOW transitions to connected!
    let mut gws2 = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    gws2.send(Message::Text(
        json!({"v":3,"type":"auth","role":"guest","session_id":sid,"token":gtok}).to_string(),
    ))
    .await
    .unwrap();
    assert_eq!(ws_recv_json(&mut gws2).await["state"], "pending_confirm");
    let got_h = ws_recv_json(&mut gws2).await;
    assert_eq!(got_h["type"], "key_confirm");
    assert_eq!(got_h["from"], "host");
    assert_eq!(ws_recv_json(&mut hws).await["state"], "connected");
    assert_eq!(ws_recv_json(&mut gws2).await["state"], "connected");
    handle.abort();
}

#[tokio::test]
async fn m1f_zero_traffic_capacity_reclaim_without_manual_prune() {
    let (addr, _app, clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            max_sessions: 2,
            ..Default::default()
        },
        None,
    );
    // Fill max_sessions = 2 with unconfirmed sessions; no WS, no status, no prune().
    for _ in 0..2 {
        let (_, p) = post_json(
            addr,
            "/v3/temp/pair",
            None,
            json!({"mode":"wait","guest_pk":b64url_nopad(&[7u8;32]),"preset":"class"}),
        )
        .await;
        let (st, _) = post_json(
            addr,
            "/v3/temp/approve",
            None,
            json!({"pair_id":p["pair_id"],"host_pk":b64url_nopad(&[8u8;32]),"host_confirm":b64url_nopad(&[9u8;32])}),
        )
        .await;
        assert_eq!(st, 200);
    }
    // 3rd approval is rejected while within confirm window.
    let (_, p3) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":b64url_nopad(&[10u8;32])}),
    )
    .await;
    let (st_full, _) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({"pair_id":p3["pair_id"],"host_pk":b64url_nopad(&[11u8;32]),"host_confirm":b64url_nopad(&[12u8;32])}),
    )
    .await;
    assert_eq!(st_full, 503);

    // Advance past 60 s confirm deadline with NO manual prune() and NO WS/status traffic.
    clock.advance(PENDING_CONFIRM_TIMEOUT_MS + 1_000);
    let (st_ok, _) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({"pair_id":p3["pair_id"],"host_pk":b64url_nopad(&[11u8;32]),"host_confirm":b64url_nopad(&[12u8;32])}),
    )
    .await;
    assert_eq!(
        st_ok, 200,
        "expired unconfirmed slots must be reclaimed automatically"
    );
    handle.abort();
}

#[test]
fn m1i_queue_saturation_and_global_buffer_budget_trigger_accurately() {
    // 1. Exact 16-frame queue saturation.
    let (tx, mut rx) = mpsc::channel::<QueuedFrame>(PEER_QUEUE_CAPACITY);
    let buf = AtomicUsize::new(0);
    for i in 0..PEER_QUEUE_CAPACITY {
        assert!(try_enqueue_kind(&tx, format!("m{i:02}"), false, true, 0, &buf, 10_000).is_ok());
    }
    // 17th frame must fail and NOT leak buffer_bytes.
    let before = buf.load(Ordering::Relaxed);
    assert!(try_enqueue_kind(&tx, "overflow".into(), false, true, 0, &buf, 10_000).is_err());
    assert_eq!(buf.load(Ordering::Relaxed), before);
    while let Ok(f) = rx.try_recv() {
        buf.fetch_sub(f.bytes, Ordering::AcqRel);
    }
    assert_eq!(buf.load(Ordering::Relaxed), 0);

    // 2. Global byte budget saturation.
    let (tx2, mut rx2) = mpsc::channel::<QueuedFrame>(PEER_QUEUE_CAPACITY);
    let tiny_budget = 25;
    assert!(try_enqueue_kind(&tx2, "a".repeat(20), false, true, 0, &buf, tiny_budget).is_ok());
    assert!(try_enqueue_kind(&tx2, "b".repeat(10), false, true, 0, &buf, tiny_budget).is_err());
    assert_eq!(buf.load(Ordering::Relaxed), 20);
    let f = rx2.try_recv().unwrap();
    buf.fetch_sub(f.bytes, Ordering::AcqRel);
    assert_eq!(buf.load(Ordering::Relaxed), 0);
}

#[tokio::test]
async fn p2_rejects_non_canonical_confirm_and_missing_msg_id() {
    assert!(!valid_b64url_32(
        "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
    ));
    assert!(valid_b64url_32(
        "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA"
    ));

    let (addr, _app, _clock, handle) = spawn_test_server(
        TempConfig {
            mode: TempMode::Open,
            ..Default::default()
        },
        None,
    );
    let (_, pair) = post_json(
        addr,
        "/v3/temp/pair",
        None,
        json!({"mode":"wait","guest_pk":b64url_nopad(&[1u8;32])}),
    )
    .await;
    // Non-canonical / padded host_confirm rejected with 400.
    let (st, bad) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({"pair_id":pair["pair_id"],"host_pk":b64url_nopad(&[2u8;32]),"host_confirm":"dGVzdA=="}),
    )
    .await;
    assert_eq!(st, 400);
    assert_eq!(bad["code"], "invalid_confirm");

    // Approve with valid canonical confirm tag, confirm both, then test missing/bad msg.id.
    let (_, appr) = post_json(
        addr,
        "/v3/temp/approve",
        None,
        json!({"pair_id":pair["pair_id"],"host_pk":b64url_nopad(&[2u8;32]),"host_confirm":b64url_nopad(&[3u8;32])}),
    )
    .await;
    let sid = appr["session_id"].as_str().unwrap().to_string();
    let htok = appr["host_token"].as_str().unwrap().to_string();
    let (_, claim) = post_json(
        addr,
        "/v3/temp/claim",
        Some(pair["pair_token"].as_str().unwrap()),
        json!({"id": pair["pair_id"]}),
    )
    .await;
    let gtok = claim["guest_token"].as_str().unwrap().to_string();
    let mut hws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    let mut gws = ws_connect(addr, "/v3/temp/ws", None).await.unwrap();
    hws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
    ))
    .await
    .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"guest","session_id":sid,"token":gtok}).to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;
    hws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":b64url_nopad(&[3u8;32])}).to_string(),
    ))
    .await
    .unwrap();
    gws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":b64url_nopad(&[4u8;32])}).to_string(),
    ))
    .await
    .unwrap();
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;
    let _ = ws_recv_json(&mut hws).await;
    let _ = ws_recv_json(&mut gws).await;

    // Missing msg.id must be rejected with bad_id.
    hws.send(Message::Text(
        json!({"v":3,"type":"msg","blob":{"n":"bm9uY2U=","c":"Y3Q="}}).to_string(),
    ))
    .await
    .unwrap();
    assert_eq!(ws_recv_json(&mut hws).await["code"], "bad_id");

    // Uppercase msg.id must be rejected with bad_id.
    hws.send(Message::Text(
        json!({"v":3,"type":"msg","id":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","blob":{"n":"bm9uY2U=","c":"Y3Q="}}).to_string(),
    ))
    .await
    .unwrap();
    assert_eq!(ws_recv_json(&mut hws).await["code"], "bad_id");
    handle.abort();
}

#[test]
fn a1_confirm_delivery_bound_to_conn_id_and_ignores_stale_write() {
    let (h_tx, _h_rx) = mpsc::channel::<QueuedFrame>(4);
    let (g1_tx, _g1_rx) = mpsc::channel::<QueuedFrame>(4);
    let (g2_tx, _g2_rx) = mpsc::channel::<QueuedFrame>(4);
    let buf = AtomicUsize::new(0);
    let now = 1_800_000_000_000;
    let mut session = TempSession {
        session_id: "s-a1".into(),
        host_token_digest: "h".into(),
        guest_token_digest: "g".into(),
        host_device: "H".into(),
        guest_device: "G".into(),
        host_confirmed: true,
        guest_confirmed: true,
        host_confirm_tag: Some("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA".into()),
        guest_confirm_tag: Some("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA".into()),
        host_tag_delivered_to: None,
        guest_tag_delivered_to: None,
        auth_epoch: 0,
        preset: Preset::Custom,
        created_at: now,
        expires_at: now + 600_000,
        last_activity_at: now,
        state: SessionState::PendingConfirm,
        state_before_freeze: None,
        frozen_until: None,
        terminal_at: None,
        end_reason: None,
        host_ws: Some(PeerHandle {
            conn_id: "host-1".into(),
            tx: h_tx,
        }),
        guest_ws: Some(PeerHandle {
            conn_id: "guest-1".into(),
            tx: g1_tx,
        }),
    };

    // Enqueueing alone does NOT advance state.
    assert_eq!(session.state, SessionState::PendingConfirm);

    // Host actually receives guest's tag -> still PendingConfirm (guest hasn't received host's yet).
    assert!(!mark_confirm_delivered(
        &mut session,
        Role::Guest,
        "host-1",
        now,
        &buf
    ));
    assert_eq!(session.state, SessionState::PendingConfirm);

    // Guest connection replaced BEFORE host's tag write finishes on guest-1.
    session.guest_ws = Some(PeerHandle {
        conn_id: "guest-2".into(),
        tx: g2_tx,
    });
    // Late write completion from replaced guest-1 MUST be ignored.
    assert!(!mark_confirm_delivered(
        &mut session,
        Role::Host,
        "guest-1",
        now,
        &buf
    ));
    assert_eq!(session.state, SessionState::PendingConfirm);
    assert!(session.host_confirm_tag.is_some());

    // Actual write completion on current guest-2 advances to Connected and clears cached tags.
    assert!(mark_confirm_delivered(
        &mut session,
        Role::Host,
        "guest-2",
        now,
        &buf
    ));
    assert_eq!(session.state, SessionState::Connected);
    assert!(session.host_confirm_tag.is_none());
    assert!(session.guest_confirm_tag.is_none());
}

fn make_pending_confirm_session(
    now: i64,
    expires_at: i64,
) -> (
    TempSession,
    mpsc::Sender<QueuedFrame>,
    mpsc::Sender<QueuedFrame>,
) {
    let (h_tx, _h_rx) = mpsc::channel::<QueuedFrame>(4);
    let (g_tx, _g_rx) = mpsc::channel::<QueuedFrame>(4);
    let session = TempSession {
        session_id: "s-b01".into(),
        host_token_digest: "h".into(),
        guest_token_digest: "g".into(),
        host_device: "H".into(),
        guest_device: "G".into(),
        host_confirmed: true,
        guest_confirmed: true,
        host_confirm_tag: Some("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA".into()),
        guest_confirm_tag: Some("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA".into()),
        host_tag_delivered_to: None,
        guest_tag_delivered_to: None,
        auth_epoch: 0,
        preset: Preset::Custom,
        created_at: now,
        expires_at,
        last_activity_at: now,
        state: SessionState::PendingConfirm,
        state_before_freeze: None,
        frozen_until: None,
        terminal_at: None,
        end_reason: None,
        host_ws: Some(PeerHandle {
            conn_id: "host-1".into(),
            tx: h_tx.clone(),
        }),
        guest_ws: Some(PeerHandle {
            conn_id: "guest-1".into(),
            tx: g_tx.clone(),
        }),
    };
    (session, h_tx, g_tx)
}

#[test]
fn b01_confirm_delivery_enforces_deadlines_and_terminal_state() {
    let buf = AtomicUsize::new(0);
    let base = 1_800_000_000_000;

    // 1. Before 60 s confirm_deadline (59_999 ms) -> transitions cleanly to Connected.
    let (mut s, _htx, _gtx) = make_pending_confirm_session(base, base + 600_000);
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Guest,
        "host-1",
        base + 1_000,
        &buf
    ));
    assert!(mark_confirm_delivered(
        &mut s,
        Role::Host,
        "guest-1",
        base + PENDING_CONFIRM_TIMEOUT_MS - 1,
        &buf
    ));
    assert_eq!(s.state, SessionState::Connected);

    // 2. Exactly at 60 s confirm_deadline -> Expired(confirm_timeout), never Connected.
    let (mut s, _htx, _gtx) = make_pending_confirm_session(base, base + 600_000);
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Guest,
        "host-1",
        base + 1_000,
        &buf
    ));
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Host,
        "guest-1",
        base + PENDING_CONFIRM_TIMEOUT_MS,
        &buf
    ));
    assert_eq!(s.state, SessionState::Expired);
    assert_eq!(s.end_reason.as_deref(), Some("confirm_timeout"));
    assert!(s.host_confirm_tag.is_none());
    assert!(s.guest_confirm_tag.is_none());

    // 3. Write started before deadline (59_000 ms) but completed after (60_500 ms) -> Expired.
    let (mut s, _htx, _gtx) = make_pending_confirm_session(base, base + 600_000);
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Guest,
        "host-1",
        base + 59_000,
        &buf
    ));
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Host,
        "guest-1",
        base + 60_500,
        &buf
    ));
    assert_eq!(s.state, SessionState::Expired);
    assert_eq!(s.end_reason.as_deref(), Some("confirm_timeout"));

    // 4. Absolute session expires_at earlier than 60 s confirm window (20_000 ms).
    let (mut s, _htx, _gtx) = make_pending_confirm_session(base, base + 20_000);
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Guest,
        "host-1",
        base + 19_000,
        &buf
    ));
    assert!(mark_confirm_delivered(
        &mut s,
        Role::Host,
        "guest-1",
        base + 19_999,
        &buf
    ));
    assert_eq!(s.state, SessionState::Connected);

    let (mut s, _htx, _gtx) = make_pending_confirm_session(base, base + 20_000);
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Guest,
        "host-1",
        base + 19_000,
        &buf
    ));
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Host,
        "guest-1",
        base + 20_000,
        &buf
    ));
    assert_eq!(s.state, SessionState::Expired);
    assert_eq!(s.end_reason.as_deref(), Some("deadline"));

    // 5. Already Ended session cannot resurrect to Connected.
    let (mut s, _htx, _gtx) = make_pending_confirm_session(base, base + 600_000);
    s.transition_terminal(SessionState::Ended, "host_end", base + 2_000, &buf);
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Host,
        "guest-1",
        base + 2_001,
        &buf
    ));
    assert_eq!(s.state, SessionState::Ended);

    // 6. Disconnect + replace crossing deadline: old callback ignored AND session expires.
    let (mut s, _htx, _gtx) = make_pending_confirm_session(base, base + 600_000);
    let (g2_tx, _g2_rx) = mpsc::channel::<QueuedFrame>(4);
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Guest,
        "host-1",
        base + 55_000,
        &buf
    ));
    s.guest_ws = Some(PeerHandle {
        conn_id: "guest-2".into(),
        tx: g2_tx,
    });
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Host,
        "guest-1",
        base + 61_000,
        &buf
    ));
    assert_eq!(s.state, SessionState::Expired);
    assert!(!mark_confirm_delivered(
        &mut s,
        Role::Host,
        "guest-2",
        base + 61_001,
        &buf
    ));
    assert_eq!(s.state, SessionState::Expired);
}

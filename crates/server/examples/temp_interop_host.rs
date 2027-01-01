//! Standalone Rust host client for M2-A independent TS <-> Rust v3 interop.
//! Uses ONLY public HTTP/WS endpoints of a running local `cliprelay-server`
//! and communicates only public pairing inputs (QR payload or 6-digit code) via
//! stdin/stdout JSON. No shared memory with the TypeScript guest client.

use std::io::{self, BufRead, Write};

use cliprelay_protocol::{random_id, temp_v3_aad, Blob, ClipPayload, Crypto};
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio_tungstenite::{connect_async, tungstenite::Message};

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

fn b64url_nopad(bytes: &[u8]) -> String {
    b64_std(bytes)
        .replace('+', "-")
        .replace('/', "_")
        .trim_end_matches('=')
        .to_string()
}

fn b64url_dec(s: &str) -> Vec<u8> {
    fn val(b: u8) -> u8 {
        match b {
            b'A'..=b'Z' => b - b'A',
            b'a'..=b'z' => b - b'a' + 26,
            b'0'..=b'9' => b - b'0' + 52,
            b'-' => 62,
            b'_' => 63,
            _ => panic!("bad b64url char"),
        }
    }
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len() * 3 / 4);
    for chunk in bytes.chunks(4) {
        let mut n = 0u32;
        for (i, &c) in chunk.iter().enumerate() {
            n |= (val(c) as u32) << (18 - i * 6);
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

fn lp(buf: &mut Vec<u8>, data: &[u8]) {
    buf.extend_from_slice(&(data.len() as u32).to_be_bytes());
    buf.extend_from_slice(data);
}

fn transcript_hash(
    origin: &str,
    pair_id: &str,
    host_pk: &[u8],
    guest_pk: &[u8],
    preset: &str,
    expires_at: i64,
) -> Vec<u8> {
    let mut buf = Vec::new();
    buf.extend_from_slice(b"cliprelay-temp-v3-transcript");
    lp(&mut buf, origin.trim_end_matches('/').as_bytes());
    lp(&mut buf, pair_id.as_bytes());
    lp(&mut buf, host_pk);
    lp(&mut buf, guest_pk);
    lp(&mut buf, preset.as_bytes());
    buf.extend_from_slice(&(expires_at as u64).to_be_bytes());
    ring::digest::digest(&ring::digest::SHA256, &buf)
        .as_ref()
        .to_vec()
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

async fn http_post(base: &str, path: &str, token: Option<&str>, body: Value) -> (u16, Value) {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let host_port = base.strip_prefix("http://").expect("http:// base required");
    let mut stream = tokio::net::TcpStream::connect(host_port)
        .await
        .expect("tcp connect");
    let payload = body.to_string();
    let mut req = format!(
        "POST {path} HTTP/1.1\r\nHost: {host_port}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n",
        payload.len()
    );
    if let Some(t) = token {
        req.push_str(&format!("Authorization: Bearer {t}\r\n"));
    }
    req.push_str("\r\n");
    req.push_str(&payload);
    stream.write_all(req.as_bytes()).await.unwrap();
    let mut raw = String::new();
    stream.read_to_string(&mut raw).await.unwrap();
    let status: u16 = raw
        .lines()
        .next()
        .and_then(|l| l.split_whitespace().nth(1))
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    let body_str = raw.split_once("\r\n\r\n").map(|(_, b)| b).unwrap_or("{}");
    (
        status,
        serde_json::from_str(body_str).unwrap_or(Value::Null),
    )
}

fn emit(v: Value) {
    let mut out = io::stdout().lock();
    writeln!(out, "{v}").unwrap();
    out.flush().unwrap();
}

fn read_cmd(lines: &mut io::Lines<io::StdinLock<'_>>) -> Value {
    let line = lines.next().expect("stdin eof").expect("stdin read");
    serde_json::from_str(&line).expect("cmd json")
}

// Minimal valid 1x1 transparent PNG (67 bytes).
const PNG_1X1: &[u8] = &[
    137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0,
    0, 0, 31, 21, 196, 137, 0, 0, 0, 10, 73, 68, 65, 84, 120, 156, 99, 0, 1, 0, 0, 5, 0, 1, 13, 10,
    45, 180, 0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130,
];

#[tokio::main]
async fn main() {
    let stdin = io::stdin();
    let mut lines = stdin.lock().lines();
    let cfg = read_cmd(&mut lines);
    let base = cfg["server"].as_str().unwrap().trim_end_matches('/');
    let mode = cfg["mode"].as_str().unwrap();
    let preset = cfg["preset"].as_str().unwrap();
    let approve_preset = cfg["approve_preset"].as_str().unwrap_or(preset);
    let dur_ms = cfg["duration_ms"].as_i64();
    let approve_dur_ms = cfg["approve_duration_ms"].as_i64().or(dur_ms);
    let abs_exp = cfg["expires_at"].as_i64();
    let sample_text = cfg["sample_text"].as_str().unwrap();
    let expected_guest_text = cfg["expected_guest_text"].as_str().unwrap();

    let rng = ring::rand::SystemRandom::new();
    let h_priv =
        ring::agreement::EphemeralPrivateKey::generate(&ring::agreement::X25519, &rng).unwrap();
    let h_pub = h_priv.compute_public_key().unwrap().as_ref().to_vec();
    let h_pub_u = b64url_nopad(&h_pub);

    let (pair_id, join_id, host_pair_tok, guest_pk_bytes) = if mode == "wait" {
        let qr = read_cmd(&mut lines);
        let pid = qr["pair_id"].as_str().unwrap().to_string();
        let g_pk = b64url_dec(qr["guest_pk"].as_str().unwrap());
        (pid, None, None, g_pk)
    } else {
        let mut req =
            json!({"mode":"host_code","host_pk":h_pub_u,"preset":preset,"device_hint":"RustHost"});
        if let Some(d) = dur_ms {
            req["duration_ms"] = json!(d);
        }
        if let Some(e) = abs_exp {
            req["expires_at"] = json!(e);
        }
        let (st, slot) = http_post(base, "/v3/temp/pair", None, req).await;
        assert_eq!(st, 200, "host_code pair failed: {slot}");
        let pid = slot["pair_id"].as_str().unwrap().to_string();
        let ptok = slot["pair_token"].as_str().unwrap().to_string();
        let code = slot["short_code"].as_str().unwrap().to_string();
        emit(json!({"event":"short_code","short_code":code}));
        // Poll host pair status until guest joins with short_code.
        let (jid, g_pk) = loop {
            let (st, status) =
                http_post(base, "/v3/temp/status", Some(&ptok), json!({"id":pid})).await;
            assert_eq!(st, 200);
            if let Some(arr) = status["pending_joins"].as_array() {
                if let Some(j) = arr.first() {
                    break (
                        j["join_id"].as_str().unwrap().to_string(),
                        b64url_dec(j["guest_pk"].as_str().unwrap()),
                    );
                }
            }
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
        };
        (pid, Some(jid), Some(ptok), g_pk)
    };

    let now_ms = cliprelay_protocol::now_ms();
    let final_exp = abs_exp.unwrap_or_else(|| {
        now_ms
            + approve_dur_ms.unwrap_or(match approve_preset {
                "quick" => 600_000,
                "class" => 5_400_000,
                _ => 1_800_000,
            })
    });
    let th = transcript_hash(
        base,
        &pair_id,
        &h_pub,
        &guest_pk_bytes,
        approve_preset,
        final_exp,
    );
    let peer_pk =
        ring::agreement::UnparsedPublicKey::new(&ring::agreement::X25519, &guest_pk_bytes);
    let (k_h2g, k_g2h, k_confirm, sas) = ring::agreement::agree_ephemeral(h_priv, &peer_pk, |ss| {
        let salt = ring::hkdf::Salt::new(ring::hkdf::HKDF_SHA256, &th);
        let prk = salt.extract(ss);
        let mut h2g = [0u8; 32];
        let mut g2h = [0u8; 32];
        let mut kc = [0u8; 32];
        let mut sb = [0u8; 4];
        prk.expand(&[b"cliprelay-temp-v3-h2g"], HkdfLen(32))
            .unwrap()
            .fill(&mut h2g)
            .unwrap();
        prk.expand(&[b"cliprelay-temp-v3-g2h"], HkdfLen(32))
            .unwrap()
            .fill(&mut g2h)
            .unwrap();
        prk.expand(&[b"cliprelay-temp-v3-confirm"], HkdfLen(32))
            .unwrap()
            .fill(&mut kc)
            .unwrap();
        prk.expand(&[b"cliprelay-temp-v3-sas"], HkdfLen(4))
            .unwrap()
            .fill(&mut sb)
            .unwrap();
        (
            h2g,
            g2h,
            kc,
            format!("{:04}", u32::from_be_bytes(sb) % 10000),
        )
    })
    .unwrap();
    let h_tag = hmac_tag(&k_confirm, b"host", &th);

    let mut appr_req = json!({
        "pair_id": pair_id,
        "host_pk": h_pub_u,
        "host_confirm": b64url_nopad(&h_tag),
        "preset": approve_preset,
        "expires_at": final_exp,
        "device_hint": "RustHost",
    });
    if let Some(j) = join_id {
        appr_req["join_id"] = json!(j);
    }
    if let Some(t) = host_pair_tok {
        appr_req["pair_token"] = json!(t);
    }
    let (st, appr) = http_post(base, "/v3/temp/approve", None, appr_req).await;
    assert_eq!(st, 200, "approve failed: {appr}");
    let sid = appr["session_id"].as_str().unwrap().to_string();
    let htok = appr["host_token"].as_str().unwrap().to_string();

    let ws_url = format!("{}/v3/temp/ws", base.replace("http://", "ws://"));
    let (mut ws, _) = connect_async(&ws_url).await.expect("ws connect");
    ws.send(Message::Text(
        json!({"v":3,"type":"auth","role":"host","session_id":sid,"token":htok}).to_string(),
    ))
    .await
    .unwrap();
    let _authed = ws.next().await.unwrap().unwrap();
    ws.send(Message::Text(
        json!({"v":3,"type":"key_confirm","tag":b64url_nopad(&h_tag)}).to_string(),
    ))
    .await
    .unwrap();

    let mut guest_verified = false;
    let mut connected = false;
    let mut got_guest_text = false;
    let mut got_guest_img = false;
    let h_tx = Crypto::from_key_bytes(k_h2g);
    let h_rx = Crypto::from_key_bytes(k_g2h);

    while let Some(Ok(Message::Text(text))) = ws.next().await {
        let f: Value = serde_json::from_str(&text).unwrap();
        match f["type"].as_str() {
            Some("key_confirm") if f["from"] == "guest" => {
                let tag = b64url_dec(f["tag"].as_str().unwrap());
                assert!(
                    hmac_verify(&k_confirm, b"guest", &th, &tag),
                    "bad guest confirm"
                );
                guest_verified = true;
            }
            Some("state") if f["state"] == "connected" => {
                connected = true;
            }
            Some("msg") if f["from"] == "guest" => {
                let mid = f["id"].as_str().unwrap();
                let aad = temp_v3_aad(&sid, "guest", mid);
                let blob: Blob = serde_json::from_value(f["blob"].clone()).unwrap();
                match h_rx.open_with_aad(&blob, aad.as_bytes()).unwrap() {
                    ClipPayload::Text { t } => {
                        assert_eq!(t, expected_guest_text, "guest text mismatch");
                        got_guest_text = true;
                    }
                    ClipPayload::Image { mime, w, h, b64 } => {
                        assert_eq!(mime, "image/png");
                        assert_eq!((w, h), (1, 1));
                        assert_eq!(b64, b64_std(PNG_1X1));
                        got_guest_img = true;
                    }
                }
                if got_guest_text && got_guest_img {
                    break;
                }
            }
            _ => {}
        }
        if guest_verified && connected {
            // Send text + image to TS guest once.
            guest_verified = false;
            let mid1 = random_id();
            let aad1 = temp_v3_aad(&sid, "host", &mid1);
            let b1 = h_tx
                .seal_with_aad(
                    &ClipPayload::Text {
                        t: sample_text.into(),
                    },
                    aad1.as_bytes(),
                )
                .unwrap();
            ws.send(Message::Text(
                json!({"v":3,"type":"msg","id":mid1,"blob":b1}).to_string(),
            ))
            .await
            .unwrap();

            let mid2 = random_id();
            let aad2 = temp_v3_aad(&sid, "host", &mid2);
            let b2 = h_tx
                .seal_with_aad(
                    &ClipPayload::Image {
                        mime: "image/png".into(),
                        w: 1,
                        h: 1,
                        b64: b64_std(PNG_1X1),
                    },
                    aad2.as_bytes(),
                )
                .unwrap();
            ws.send(Message::Text(
                json!({"v":3,"type":"msg","id":mid2,"blob":b2}).to_string(),
            ))
            .await
            .unwrap();
        }
    }

    let (st, _) = http_post(base, "/v3/temp/end", Some(&htok), json!({"session_id":sid})).await;
    assert_eq!(st, 200);
    emit(
        json!({"event":"done","sas":sas,"expires_at":final_exp,"got_text":got_guest_text,"got_img":got_guest_img}),
    );
}

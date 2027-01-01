//! ClipRelay wire protocol, v1.
//!
//! The relay is a dumb encrypted-blob fan-out. Everything the server sees is an
//! opaque sealed blob, so clipboard content never leaves a client in plaintext.
//!
//! Frame flow:
//!   client -> server : push
//!   server -> client : welcome (once) | push (fan-out) | pong | error

use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use chacha20poly1305::{
    aead::{Aead, AeadCore, KeyInit, OsRng, Payload},
    Key, XChaCha20Poly1305, XNonce,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub mod lan2;

pub const PROTOCOL_VERSION: u8 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum FrameType {
    Push,
    Welcome,
    Pong,
    Error,
    TransferEvent,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Blob {
    /// base64 of the 24-byte XChaCha20-Poly1305 nonce.
    pub n: String,
    /// base64 of ciphertext + 16-byte tag.
    pub c: String,
}

impl Blob {
    pub fn wire_len(&self) -> usize {
        self.n.len() + self.c.len()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Frame {
    pub v: u8,
    #[serde(rename = "type")]
    pub kind: FrameType,
    /// Message id, hex, 128 bit. For idempotency and log correlation only.
    pub id: String,
    /// Unix epoch milliseconds.
    pub ts: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device: Option<String>,
    /// Monotonic per-room counter, assigned by the server on fan-out.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub seq: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub blob: Option<Blob>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// Directed file-transfer event hint ("offer"|"accepted"|"rejected"|"cancelled"|"done"|"expired").
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub event: Option<String>,
}

impl Frame {
    pub fn push(device: &str, blob: Blob) -> Self {
        Self {
            v: PROTOCOL_VERSION,
            kind: FrameType::Push,
            id: random_id(),
            ts: now_ms(),
            device: Some(device.to_string()),
            seq: None,
            blob: Some(blob),
            error: None,
            event: None,
        }
    }

    /// Build a welcome frame, carrying cached push metadata when available.
    /// Reusing the push id lets clients suppress duplicate clipboard writes.
    pub fn welcome(seq: u64, latest: Option<&Frame>) -> Self {
        Self {
            v: PROTOCOL_VERSION,
            kind: FrameType::Welcome,
            id: latest.map_or_else(random_id, |frame| frame.id.clone()),
            ts: latest.map_or_else(now_ms, |frame| frame.ts),
            device: latest.and_then(|frame| frame.device.clone()),
            seq: Some(seq),
            blob: latest.and_then(|frame| frame.blob.clone()),
            error: None,
            event: None,
        }
    }

    pub fn pong() -> Self {
        Self {
            v: PROTOCOL_VERSION,
            kind: FrameType::Pong,
            id: random_id(),
            ts: now_ms(),
            device: None,
            seq: None,
            blob: None,
            error: None,
            event: None,
        }
    }

    pub fn error(msg: impl Into<String>) -> Self {
        Self {
            v: PROTOCOL_VERSION,
            kind: FrameType::Error,
            id: random_id(),
            ts: now_ms(),
            device: None,
            seq: None,
            blob: None,
            error: Some(msg.into()),
            event: None,
        }
    }

    /// Build a directed transfer-event hint carrying no sensitive metadata.
    pub fn transfer_event(transfer_id: impl Into<String>, event: impl Into<String>) -> Self {
        Self {
            v: PROTOCOL_VERSION,
            kind: FrameType::TransferEvent,
            id: transfer_id.into(),
            ts: now_ms(),
            device: None,
            seq: None,
            blob: None,
            error: None,
            event: Some(event.into()),
        }
    }
}

/// Decrypted clipboard payload.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "k", rename_all = "lowercase")]
pub enum ClipPayload {
    /// UTF-8 text.
    Text { t: String },
    /// PNG bytes, base64 encoded.
    Image {
        mime: String,
        w: u32,
        h: u32,
        b64: String,
    },
}

impl ClipPayload {
    pub fn into_image(self) -> Option<(Vec<u8>, u32, u32)> {
        match self {
            ClipPayload::Image { b64, w, h, .. } => B64.decode(b64).ok().map(|d| (d, w, h)),
            _ => None,
        }
    }
}

#[derive(Debug, thiserror::Error)]
pub enum CryptoError {
    #[error("key derivation failed")]
    Kdf,
    #[error("seal failed")]
    Seal,
    #[error("open failed: wrong passphrase or corrupted blob")]
    Open,
    #[error("invalid base64: {0}")]
    Base64(String),
    #[error("payload decode failed: {0}")]
    Payload(String),
}

/// Key material shared by every device in one room.
///
/// salt = sha256(token) hex, so a device never carries a second secret: the
/// token that authenticates to the relay also salts the KDF.
pub struct Crypto {
    cipher: XChaCha20Poly1305,
}

impl Crypto {
    pub fn derive(passphrase: &str, room_token: &str) -> Result<Self, CryptoError> {
        let key = derive_key_bytes(passphrase, room_token)?;
        Ok(Self::from_key_bytes(key))
    }

    pub fn from_key_bytes(key: [u8; 32]) -> Self {
        Self {
            cipher: XChaCha20Poly1305::new(Key::from_slice(&key)),
        }
    }

    pub fn seal(&self, payload: &ClipPayload) -> Result<Blob, CryptoError> {
        let plain = serde_json::to_vec(payload).map_err(|e| CryptoError::Payload(e.to_string()))?;
        let nonce = XChaCha20Poly1305::generate_nonce(&mut OsRng);
        let ct = self
            .cipher
            .encrypt(&nonce, plain.as_ref())
            .map_err(|_| CryptoError::Seal)?;
        Ok(Blob {
            n: B64.encode(nonce),
            c: B64.encode(ct),
        })
    }

    pub fn open(&self, blob: &Blob) -> Result<ClipPayload, CryptoError> {
        let nonce = B64
            .decode(&blob.n)
            .map_err(|e| CryptoError::Base64(e.to_string()))?;
        let ct = B64
            .decode(&blob.c)
            .map_err(|e| CryptoError::Base64(e.to_string()))?;
        if nonce.len() != 24 {
            return Err(CryptoError::Open);
        }
        let plain = self
            .cipher
            .decrypt(XNonce::from_slice(&nonce), ct.as_ref())
            .map_err(|_| CryptoError::Open)?;
        serde_json::from_slice(&plain).map_err(|e| CryptoError::Payload(e.to_string()))
    }

    /// Formal v3 temporary-session AEAD sealing with explicit AAD binding
    /// (`session_id:role:msg_id`). Does not alter v1/v2 `seal`.
    pub fn seal_with_aad(&self, payload: &ClipPayload, aad: &[u8]) -> Result<Blob, CryptoError> {
        let plain = serde_json::to_vec(payload).map_err(|e| CryptoError::Payload(e.to_string()))?;
        let nonce = XChaCha20Poly1305::generate_nonce(&mut OsRng);
        let ct = self
            .cipher
            .encrypt(
                &nonce,
                Payload {
                    msg: plain.as_ref(),
                    aad,
                },
            )
            .map_err(|_| CryptoError::Seal)?;
        Ok(Blob {
            n: B64.encode(nonce),
            c: B64.encode(ct),
        })
    }

    /// Formal v3 temporary-session AEAD opening with explicit AAD verification.
    /// Does not alter v1/v2 `open`.
    pub fn open_with_aad(&self, blob: &Blob, aad: &[u8]) -> Result<ClipPayload, CryptoError> {
        let nonce = B64
            .decode(&blob.n)
            .map_err(|e| CryptoError::Base64(e.to_string()))?;
        let ct = B64
            .decode(&blob.c)
            .map_err(|e| CryptoError::Base64(e.to_string()))?;
        if nonce.len() != 24 {
            return Err(CryptoError::Open);
        }
        let plain = self
            .cipher
            .decrypt(
                XNonce::from_slice(&nonce),
                Payload {
                    msg: ct.as_ref(),
                    aad,
                },
            )
            .map_err(|_| CryptoError::Open)?;
        serde_json::from_slice(&plain).map_err(|e| CryptoError::Payload(e.to_string()))
    }
}

/// Canonical AAD bytes for v3 temporary-session messages: `session_id:role:msg_id`.
pub fn temp_v3_aad(session_id: &str, role: &str, msg_id: &str) -> String {
    format!("{session_id}:{role}:{msg_id}")
}

pub fn derive_key_bytes(passphrase: &str, room_token: &str) -> Result<[u8; 32], CryptoError> {
    let salt = token_salt(room_token);
    let mut key = [0u8; 32];
    // Argon2id, 64 MiB / 3 passes / 1 lane: ~100 ms on a laptop, painful
    // to brute force offline, paid once per connection.
    let params = argon2::Params::new(64 * 1024, 3, 1, Some(32)).map_err(|_| CryptoError::Kdf)?;
    argon2::Argon2::new(argon2::Algorithm::Argon2id, argon2::Version::V0x13, params)
        .hash_password_into(passphrase.as_bytes(), salt.as_bytes(), &mut key)
        .map_err(|_| CryptoError::Kdf)?;
    Ok(key)
}

pub fn token_salt(token: &str) -> String {
    hex(&Sha256::digest(token.as_bytes()))
}

pub fn room_id(token: &str) -> String {
    hex(&Sha256::digest(token.as_bytes()))[..24].to_string()
}

pub fn random_id() -> String {
    let bytes: [u8; 16] = rand::random();
    hex(&bytes)
}

pub fn now_ms() -> i64 {
    use std::time::{SystemTime, UNIX_EPOCH};
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn hex(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push_str(&format!("{b:02x}"));
    }
    s
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_text() {
        let c = Crypto::derive("correct horse", "test-token").unwrap();
        let blob = c
            .seal(&ClipPayload::Text {
                t: "hello 世界".into(),
            })
            .unwrap();
        match c.open(&blob).unwrap() {
            ClipPayload::Text { t } => assert_eq!(t, "hello 世界"),
            _ => panic!("wrong variant"),
        }
    }

    #[test]
    fn wrong_passphrase_fails() {
        let a = Crypto::derive("one", "tok").unwrap();
        let b = Crypto::derive("two", "tok").unwrap();
        let blob = a.seal(&ClipPayload::Text { t: "x".into() }).unwrap();
        assert!(b.open(&blob).is_err());
    }

    #[test]
    fn room_id_is_stable_and_short() {
        let a = room_id("same-token");
        assert_eq!(a.len(), 24);
        assert_eq!(a, room_id("same-token"));
        assert_ne!(a, room_id("other-token"));
    }

    #[test]
    fn v3_aad_binds_session_role_and_msg_id() {
        let c = Crypto::from_key_bytes([7u8; 32]);
        let aad = temp_v3_aad(
            "0123456789abcdef0123456789abcdef",
            "host",
            "fedcba9876543210fedcba9876543210",
        );
        let blob = c
            .seal_with_aad(
                &ClipPayload::Text {
                    t: "0042 你好\n  🚀".into(),
                },
                aad.as_bytes(),
            )
            .unwrap();
        match c.open_with_aad(&blob, aad.as_bytes()).unwrap() {
            ClipPayload::Text { t } => assert_eq!(t, "0042 你好\n  🚀"),
            _ => panic!("wrong variant"),
        }
        // Any mismatch in session_id, role, or msg_id must fail AEAD open.
        assert!(c
            .open_with_aad(
                &blob,
                temp_v3_aad(
                    "0123456789abcdef0123456789abcdef",
                    "guest",
                    "fedcba9876543210fedcba9876543210",
                )
                .as_bytes()
            )
            .is_err());
        assert!(c
            .open_with_aad(
                &blob,
                temp_v3_aad(
                    "00000000000000000000000000000000",
                    "host",
                    "fedcba9876543210fedcba9876543210",
                )
                .as_bytes()
            )
            .is_err());
        assert!(c
            .open_with_aad(
                &blob,
                temp_v3_aad(
                    "0123456789abcdef0123456789abcdef",
                    "host",
                    "11111111111111111111111111111111",
                )
                .as_bytes()
            )
            .is_err());
    }
}

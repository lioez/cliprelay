//! Direct LAN persistent encrypted binary stream (`lan2`).
//!
//! Multiplexed on the sender's existing TCP listener: clients send the 4-byte
//! magic `CRL2` followed by a 40-byte handshake. All frames are sealed with
//! RFC 8439 ChaCha20-Poly1305 using a per-connection session key derived from
//! the existing `transfer-v1/<room>` Argon2id key.

use chacha20poly1305::{
    aead::{Aead, KeyInit, Payload},
    ChaCha20Poly1305, Key, Nonce,
};
use sha2::{Digest, Sha256};

use crate::CryptoError;

pub const MAGIC: &[u8; 4] = b"CRL2";
pub const HANDSHAKE_LEN: usize = 44; // 4 magic + 16 cap + 8 start_block + 4 block_size + 12 client_nonce
pub const FRAME_HEADER_LEN: usize = 13; // 1 tag + 8 seq + 4 ct_len
pub const TAG_LEN: usize = 16;

pub const DEFAULT_BLOCK_SIZE: usize = 512 * 1024;
pub const MIN_BLOCK_SIZE: usize = 64 * 1024;
pub const MAX_BLOCK_SIZE: usize = 2 * 1024 * 1024;

pub const FRAME_DATA: u8 = 0x01;
pub const FRAME_EOF: u8 = 0x02;
pub const FRAME_ERR: u8 = 0x03;
pub const ACK_OK: u8 = 0xAC;

pub const MAX_ERR_PAYLOAD: usize = 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Handshake {
    pub cap: [u8; 16],
    pub start_block: u64,
    pub block_size: u32,
    pub client_nonce: [u8; 12],
}

impl Handshake {
    pub fn encode(&self) -> [u8; HANDSHAKE_LEN] {
        let mut out = [0u8; HANDSHAKE_LEN];
        out[0..4].copy_from_slice(MAGIC);
        out[4..20].copy_from_slice(&self.cap);
        out[20..28].copy_from_slice(&self.start_block.to_be_bytes());
        out[28..32].copy_from_slice(&self.block_size.to_be_bytes());
        out[32..44].copy_from_slice(&self.client_nonce);
        out
    }

    /// Decode the 40 bytes following `MAGIC`.
    pub fn decode_body(body: &[u8; HANDSHAKE_LEN - 4]) -> Option<Self> {
        let mut cap = [0u8; 16];
        cap.copy_from_slice(&body[0..16]);
        let start_block = u64::from_be_bytes(body[16..24].try_into().ok()?);
        let block_size = u32::from_be_bytes(body[24..28].try_into().ok()?);
        if (block_size as usize) < MIN_BLOCK_SIZE || (block_size as usize) > MAX_BLOCK_SIZE {
            return None;
        }
        let mut client_nonce = [0u8; 12];
        client_nonce.copy_from_slice(&body[28..40]);
        Some(Self {
            cap,
            start_block,
            block_size,
            client_nonce,
        })
    }
}

pub fn random_nonce12() -> [u8; 12] {
    rand::random()
}

pub fn decode_hex16(s: &str) -> Option<[u8; 16]> {
    if s.len() != 32 {
        return None;
    }
    let bytes = s.as_bytes();
    let mut out = [0u8; 16];
    for i in 0..16 {
        let hi = hex_nibble(bytes[i * 2])?;
        let lo = hex_nibble(bytes[i * 2 + 1])?;
        out[i] = (hi << 4) | lo;
    }
    Some(out)
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

pub fn derive_session_key(
    transfer_key: &[u8; 32],
    id: &[u8; 16],
    from: &[u8; 16],
    to: &[u8; 16],
    cap: &[u8; 16],
    client_nonce: &[u8; 12],
) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(b"cliprelay-lan2-v1");
    h.update(transfer_key);
    h.update(id);
    h.update(from);
    h.update(to);
    h.update(cap);
    h.update(client_nonce);
    h.finalize().into()
}

pub fn frame_nonce(seq: u64) -> [u8; 12] {
    let mut n = [0u8; 12];
    n[4..12].copy_from_slice(&seq.to_be_bytes());
    n
}

pub fn frame_aad(
    id: &[u8; 16],
    from: &[u8; 16],
    to: &[u8; 16],
    block_index: u64,
    tag: u8,
    seq: u64,
) -> [u8; 65] {
    let mut aad = [0u8; 65];
    aad[0..16].copy_from_slice(id);
    aad[16..32].copy_from_slice(from);
    aad[32..48].copy_from_slice(to);
    aad[48..56].copy_from_slice(&block_index.to_be_bytes());
    aad[56] = tag;
    aad[57..65].copy_from_slice(&seq.to_be_bytes());
    aad
}

pub struct SessionCipher {
    cipher: ChaCha20Poly1305,
    id: [u8; 16],
    from: [u8; 16],
    to: [u8; 16],
}

impl SessionCipher {
    pub fn new(
        transfer_key: &[u8; 32],
        id: [u8; 16],
        from: [u8; 16],
        to: [u8; 16],
        cap: &[u8; 16],
        client_nonce: &[u8; 12],
    ) -> Self {
        let sk = derive_session_key(transfer_key, &id, &from, &to, cap, client_nonce);
        Self {
            cipher: ChaCha20Poly1305::new(Key::from_slice(&sk)),
            id,
            from,
            to,
        }
    }

    pub fn seal(
        &self,
        tag: u8,
        seq: u64,
        block_index: u64,
        plaintext: &[u8],
    ) -> Result<Vec<u8>, CryptoError> {
        let nonce = frame_nonce(seq);
        let aad = frame_aad(&self.id, &self.from, &self.to, block_index, tag, seq);
        self.cipher
            .encrypt(
                Nonce::from_slice(&nonce),
                Payload {
                    msg: plaintext,
                    aad: &aad,
                },
            )
            .map_err(|_| CryptoError::Seal)
    }

    pub fn open(
        &self,
        tag: u8,
        seq: u64,
        block_index: u64,
        ciphertext: &[u8],
    ) -> Result<Vec<u8>, CryptoError> {
        let nonce = frame_nonce(seq);
        let aad = frame_aad(&self.id, &self.from, &self.to, block_index, tag, seq);
        self.cipher
            .decrypt(
                Nonce::from_slice(&nonce),
                Payload {
                    msg: ciphertext,
                    aad: &aad,
                },
            )
            .map_err(|_| CryptoError::Open)
    }
}

pub fn encode_header(tag: u8, seq: u64, ct_len: u32) -> [u8; FRAME_HEADER_LEN] {
    let mut hdr = [0u8; FRAME_HEADER_LEN];
    hdr[0] = tag;
    hdr[1..9].copy_from_slice(&seq.to_be_bytes());
    hdr[9..13].copy_from_slice(&ct_len.to_be_bytes());
    hdr
}

pub fn decode_header(hdr: &[u8; FRAME_HEADER_LEN]) -> (u8, u64, u32) {
    let tag = hdr[0];
    let seq = u64::from_be_bytes(hdr[1..9].try_into().unwrap());
    let ct_len = u32::from_be_bytes(hdr[9..13].try_into().unwrap());
    (tag, seq, ct_len)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lan2_handshake_roundtrip() {
        let hs = Handshake {
            cap: [0xAB; 16],
            start_block: 7,
            block_size: DEFAULT_BLOCK_SIZE as u32,
            client_nonce: [0x12; 12],
        };
        let raw = hs.encode();
        assert_eq!(&raw[0..4], MAGIC);
        let body: &[u8; HANDSHAKE_LEN - 4] = raw[4..].try_into().unwrap();
        assert_eq!(Handshake::decode_body(body), Some(hs));
    }

    #[test]
    fn lan2_rejects_bad_block_size() {
        let mut raw = Handshake {
            cap: [1; 16],
            start_block: 0,
            block_size: 1024,
            client_nonce: [2; 12],
        }
        .encode();
        let body: &[u8; HANDSHAKE_LEN - 4] = raw[4..].try_into().unwrap();
        assert!(Handshake::decode_body(body).is_none());
        raw[28..32].copy_from_slice(&((MAX_BLOCK_SIZE as u32) + 1).to_be_bytes());
        let body: &[u8; HANDSHAKE_LEN - 4] = raw[4..].try_into().unwrap();
        assert!(Handshake::decode_body(body).is_none());
    }

    #[test]
    fn lan2_cipher_vector_and_aad_binding() {
        let tk = [0x11u8; 32];
        let id = [0x22u8; 16];
        let from = [0x33u8; 16];
        let to = [0x44u8; 16];
        let cap = [0x55u8; 16];
        let cn = [0x66u8; 12];
        let sk = derive_session_key(&tk, &id, &from, &to, &cap, &cn);
        assert_eq!(
            crate::hex(&sk),
            "a004a9e178f1afeb5dd075e68dc7a86d1f29b3d83aaa868fc5f6eb95fd86190f"
        );
        let c = SessionCipher::new(&tk, id, from, to, &cap, &cn);
        let ct = c.seal(FRAME_DATA, 0, 5, b"hello lan2").unwrap();
        assert_eq!(
            crate::hex(&ct),
            "b25d9ea6d066841dda1a5f4e8d56ff2fef02e7f97a3078dd90ba"
        );
        assert_eq!(ct.len(), 10 + TAG_LEN);
        assert_eq!(c.open(FRAME_DATA, 0, 5, &ct).unwrap(), b"hello lan2");
        assert!(c.open(FRAME_DATA, 1, 5, &ct).is_err());
        assert!(c.open(FRAME_DATA, 0, 6, &ct).is_err());
        assert!(c.open(FRAME_EOF, 0, 5, &ct).is_err());
    }
}

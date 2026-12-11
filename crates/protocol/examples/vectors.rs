//! Prints fixed test vectors so non-Rust clients (the Android app) can prove
//! byte-level compatibility with this implementation.
//!
//! Run: cargo run -p cliprelay-protocol --example vectors

use base64::{engine::general_purpose::STANDARD as B64, Engine as _};
use chacha20poly1305::{
    aead::{Aead, KeyInit},
    Key, XChaCha20Poly1305, XNonce,
};
use cliprelay_protocol::{room_id, token_salt};
use sha2::{Digest, Sha256};

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn main() {
    let passphrase = "test-passphrase";
    let token = "test-token-0123456789";
    let salt = token_salt(token);

    let mut key = [0u8; 32];
    let params = argon2::Params::new(64 * 1024, 3, 1, Some(32)).unwrap();
    argon2::Argon2::new(argon2::Algorithm::Argon2id, argon2::Version::V0x13, params)
        .hash_password_into(passphrase.as_bytes(), salt.as_bytes(), &mut key)
        .unwrap();

    // Deterministic nonce for the vector only; production uses a random one.
    let nonce = [7u8; 24];
    let plaintext = "{\"k\":\"text\",\"t\":\"hello 世界\"}".as_bytes();
    let cipher = XChaCha20Poly1305::new(Key::from_slice(&key));
    let ct = cipher
        .encrypt(XNonce::from_slice(&nonce), plaintext.as_ref())
        .unwrap();

    println!("passphrase      = {passphrase}");
    println!("token           = {token}");
    println!("salt(sha256)    = {salt}");
    println!("room_id         = {}", room_id(token));
    println!("key_hex         = {}", hex(&key));
    println!("nonce_hex       = {}", hex(&nonce));
    println!("plaintext       = {}", String::from_utf8_lossy(plaintext));
    println!("plaintext_hex   = {}", hex(plaintext));
    println!("ciphertext_hex  = {}", hex(&ct));
    println!("blob_n_b64      = {}", B64.encode(nonce));
    println!("blob_c_b64      = {}", B64.encode(&ct));

    // Sanity: sha256 of a known string, used by the Kotlin side for salt checks.
    println!("sha256_abc_hex  = {}", hex(&Sha256::digest(b"abc")));
}

/**
 * ClipRelay v3 temporary-session protocol & E2E crypto module.
 * Shared between the future M2-B browser client and the M2-A standalone
 * Node.js ↔ Rust interoperability test suite.
 *
 * Uses audited @noble/* primitives exclusively; zero Node-only APIs.
 */
import { x25519 } from "@noble/curves/ed25519";
import { xchacha20poly1305 } from "@noble/ciphers/chacha";
import { randomBytes } from "@noble/ciphers/webcrypto";
import { hkdf } from "@noble/hashes/hkdf";
import { hmac } from "@noble/hashes/hmac";
import { sha256 } from "@noble/hashes/sha2";

export const TEMP_PROTOCOL_VERSION = 3;
export const MAX_PLAINTEXT_BYTES = 2 * 1024 * 1024;
export const MAX_SEALED_WIRE_BYTES = 8 * 1024 * 1024;
export const MAX_IMAGE_DIMENSION = 16384;
export const MAX_IMAGE_PIXELS = 40_000_000;
const ALLOWED_IMAGE_MIMES = new Set(["image/png", "image/webp", "image/jpeg"]);
const LOWER_HEX_32 = /^[0-9a-f]{32}$/;
const B64_STD_RE = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/;
const CANONICAL_B64URL_32_RE = /^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$/;

export function isValidLowerHex32(s: string): boolean {
  return LOWER_HEX_32.test(s);
}

export function isValidCanonicalBase64Url32(s: string): boolean {
  return CANONICAL_B64URL_32_RE.test(s);
}

export function validateClipPayload(raw: unknown): ClipPayload {
  if (typeof raw !== "object" || raw === null || Array.isArray(raw)) {
    throw new Error("invalid payload object");
  }
  const obj = raw as Record<string, unknown>;
  if (obj.k === "text") {
    if (typeof obj.t !== "string") {
      throw new Error("invalid text payload field");
    }
    return { k: "text", t: obj.t };
  }
  if (obj.k === "image") {
    const mime = obj.mime;
    const w = obj.w;
    const h = obj.h;
    const b64 = obj.b64;
    if (typeof mime !== "string" || !ALLOWED_IMAGE_MIMES.has(mime)) {
      throw new Error("unsupported image MIME");
    }
    if (
      typeof w !== "number" ||
      typeof h !== "number" ||
      !Number.isInteger(w) ||
      !Number.isInteger(h) ||
      w <= 0 ||
      h <= 0 ||
      w > MAX_IMAGE_DIMENSION ||
      h > MAX_IMAGE_DIMENSION ||
      w * h > MAX_IMAGE_PIXELS
    ) {
      throw new Error("image dimensions out of allowed bounds");
    }
    if (typeof b64 !== "string" || b64.length === 0 || !B64_STD_RE.test(b64)) {
      throw new Error("invalid image base64 encoding");
    }
    return {
      k: "image",
      mime: mime as "image/png" | "image/webp" | "image/jpeg",
      w,
      h,
      b64,
    };
  }
  throw new Error("unsupported payload kind");
}

export type TempPreset = "quick" | "class" | "custom";
export type TempRole = "host" | "guest";

export interface WireBlob {
  n: string; // standard padded base64 (24 bytes)
  c: string; // standard padded base64 (ciphertext + 16-byte tag)
}

export type ClipPayload =
  | { k: "text"; t: string }
  | { k: "image"; mime: "image/png" | "image/webp" | "image/jpeg"; w: number; h: number; b64: string };

export interface DerivedTempKeys {
  kH2G: Uint8Array;
  kG2H: Uint8Array;
  kConfirm: Uint8Array;
  sas: string; // 4-digit zero-padded decimal string
  th: Uint8Array;
}

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder("utf-8", { fatal: true });

export function bytesToHex(bytes: Uint8Array): string {
  let out = "";
  for (let i = 0; i < bytes.length; i++) {
    out += bytes[i].toString(16).padStart(2, "0");
  }
  return out;
}

export function hexToBytes(hex: string): Uint8Array {
  if (hex.length % 2 !== 0 || !/^[0-9a-f]+$/.test(hex)) {
    throw new Error("expected lowercase hex string");
  }
  const out = new Uint8Array(hex.length / 2);
  for (let i = 0; i < out.length; i++) {
    out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
}

export function randomIdHex(): string {
  return bytesToHex(randomBytes(16));
}

export function bytesToBase64(bytes: Uint8Array): string {
  let bin = "";
  const chunkSize = 0x8000;
  for (let i = 0; i < bytes.length; i += chunkSize) {
    bin += String.fromCharCode(...bytes.subarray(i, i + chunkSize));
  }
  return btoa(bin);
}

export function base64ToBytes(b64: string): Uint8Array {
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) {
    out[i] = bin.charCodeAt(i);
  }
  return out;
}

export function bytesToBase64Url(bytes: Uint8Array): string {
  return bytesToBase64(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

export function base64UrlToBytes(b64u: string): Uint8Array {
  if (!/^[A-Za-z0-9_-]+$/.test(b64u)) {
    throw new Error("invalid unpadded base64url");
  }
  const padLen = (4 - (b64u.length % 4)) % 4;
  const std = b64u.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat(padLen);
  return base64ToBytes(std);
}

export function constantTimeEqual(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a[i] ^ b[i];
  }
  return diff === 0;
}

export function generateEphemeralKeyPair(): { privateKey: Uint8Array; publicKey: Uint8Array } {
  const privateKey = x25519.utils.randomPrivateKey();
  const publicKey = x25519.getPublicKey(privateKey);
  return { privateKey, publicKey };
}

function lpBytes(data: Uint8Array): Uint8Array {
  const out = new Uint8Array(4 + data.length);
  new DataView(out.buffer).setUint32(0, data.length, false);
  out.set(data, 4);
  return out;
}

function concatBytes(parts: Uint8Array[]): Uint8Array {
  let total = 0;
  for (const p of parts) total += p.length;
  const out = new Uint8Array(total);
  let offset = 0;
  for (const p of parts) {
    out.set(p, offset);
    offset += p.length;
  }
  return out;
}

export function normalizeOrigin(raw: string): string {
  const u = new URL(raw);
  return `${u.protocol.toLowerCase()}//${u.host.toLowerCase()}`;
}

export function computeTranscriptHash(params: {
  serverOrigin: string;
  pairId: string;
  hostPk: Uint8Array;
  guestPk: Uint8Array;
  preset: TempPreset;
  expiresAt: number;
}): Uint8Array {
  const expBuf = new Uint8Array(8);
  new DataView(expBuf.buffer).setBigUint64(0, BigInt(params.expiresAt), false);
  const input = concatBytes([
    textEncoder.encode("cliprelay-temp-v3-transcript"),
    lpBytes(textEncoder.encode(normalizeOrigin(params.serverOrigin))),
    lpBytes(textEncoder.encode(params.pairId)),
    lpBytes(params.hostPk),
    lpBytes(params.guestPk),
    lpBytes(textEncoder.encode(params.preset)),
    expBuf,
  ]);
  return sha256(input);
}

export function deriveTempKeys(
  myPrivateKey: Uint8Array,
  peerPublicKey: Uint8Array,
  th: Uint8Array,
): DerivedTempKeys {
  const ss = x25519.getSharedSecret(myPrivateKey, peerPublicKey);
  const kH2G = hkdf(sha256, ss, th, textEncoder.encode("cliprelay-temp-v3-h2g"), 32);
  const kG2H = hkdf(sha256, ss, th, textEncoder.encode("cliprelay-temp-v3-g2h"), 32);
  const kConfirm = hkdf(sha256, ss, th, textEncoder.encode("cliprelay-temp-v3-confirm"), 32);
  const sasBytes = hkdf(sha256, ss, th, textEncoder.encode("cliprelay-temp-v3-sas"), 4);
  const sasNum = new DataView(sasBytes.buffer, sasBytes.byteOffset, 4).getUint32(0, false) % 10000;
  return {
    kH2G,
    kG2H,
    kConfirm,
    sas: sasNum.toString().padStart(4, "0"),
    th,
  };
}

export function computeConfirmTag(kConfirm: Uint8Array, role: TempRole, th: Uint8Array): Uint8Array {
  return hmac(sha256, kConfirm, concatBytes([textEncoder.encode(role), th]));
}

export function verifyConfirmTag(
  kConfirm: Uint8Array,
  role: TempRole,
  th: Uint8Array,
  tag: Uint8Array,
): boolean {
  const expected = computeConfirmTag(kConfirm, role, th);
  return constantTimeEqual(expected, tag);
}

export function tempV3Aad(sessionId: string, role: TempRole, msgId: string): Uint8Array {
  return textEncoder.encode(`${sessionId}:${role}:${msgId}`);
}

export function sealTempMessage(
  directionalKey: Uint8Array,
  sessionId: string,
  senderRole: TempRole,
  payload: ClipPayload,
  msgId = randomIdHex(),
): { id: string; blob: WireBlob } {
  const plain = textEncoder.encode(JSON.stringify(payload));
  if (plain.length > MAX_PLAINTEXT_BYTES) {
    throw new Error(`payload exceeds ${MAX_PLAINTEXT_BYTES} bytes`);
  }
  const nonce = randomBytes(24);
  const aad = tempV3Aad(sessionId, senderRole, msgId);
  const cipher = xchacha20poly1305(directionalKey, nonce, aad);
  const ct = cipher.encrypt(plain);
  const blob: WireBlob = {
    n: bytesToBase64(nonce),
    c: bytesToBase64(ct),
  };
  if (blob.n.length + blob.c.length > MAX_SEALED_WIRE_BYTES) {
    throw new Error("sealed blob exceeds wire limit");
  }
  return { id: msgId, blob };
}

export function openTempMessage(
  directionalKey: Uint8Array,
  sessionId: string,
  senderRole: TempRole,
  msgId: string,
  blob: WireBlob,
): ClipPayload {
  // A5: Strict pre-decrypt validation (never rely on TypeScript assertions alone).
  if (!isValidLowerHex32(sessionId) || !isValidLowerHex32(msgId)) {
    throw new Error("invalid session or message id format");
  }
  if (senderRole !== "host" && senderRole !== "guest") {
    throw new Error("invalid sender role");
  }
  if (
    typeof blob !== "object" ||
    blob === null ||
    typeof blob.n !== "string" ||
    typeof blob.c !== "string"
  ) {
    throw new Error("invalid wire blob shape");
  }
  const wireLen = blob.n.length + blob.c.length;
  if (wireLen === 0 || wireLen > MAX_SEALED_WIRE_BYTES) {
    throw new Error("sealed blob exceeds wire limit");
  }
  if (!B64_STD_RE.test(blob.n) || !B64_STD_RE.test(blob.c)) {
    throw new Error("invalid wire base64 encoding");
  }
  const nonce = base64ToBytes(blob.n);
  if (nonce.length !== 24) {
    throw new Error("invalid nonce length");
  }
  const ct = base64ToBytes(blob.c);
  if (ct.length < 16) {
    throw new Error("ciphertext too short");
  }
  const aad = tempV3Aad(sessionId, senderRole, msgId);
  const cipher = xchacha20poly1305(directionalKey, nonce, aad);
  const plain = cipher.decrypt(ct);
  if (plain.length > MAX_PLAINTEXT_BYTES) {
    throw new Error("decrypted plaintext exceeds limit");
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(textDecoder.decode(plain));
  } catch {
    throw new Error("invalid decrypted payload json");
  }
  return validateClipPayload(parsed);
}

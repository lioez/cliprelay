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

export type AllowedImageMime = "image/png" | "image/webp" | "image/jpeg";

export interface ImageInfo {
  mime: AllowedImageMime;
  width: number;
  height: number;
}

export function isValidLowerHex32(s: string): boolean {
  return LOWER_HEX_32.test(s);
}

export function isValidCanonicalBase64Url32(s: string): boolean {
  return CANONICAL_B64URL_32_RE.test(s);
}

export function parseCanonicalBase64Url32(s: unknown, label = "value"): Uint8Array {
  if (typeof s !== "string" || !isValidCanonicalBase64Url32(s)) {
    throw new Error(`invalid canonical 32-byte base64url ${label}`);
  }
  const bytes = base64UrlToBytes(s);
  if (bytes.length !== 32) {
    throw new Error(`decoded ${label} must be 32 bytes`);
  }
  return bytes;
}

function readAscii4(bytes: Uint8Array, offset: number): string {
  return String.fromCharCode(
    bytes[offset],
    bytes[offset + 1],
    bytes[offset + 2],
    bytes[offset + 3],
  );
}

function parsePngInfo(bytes: Uint8Array): ImageInfo | null {
  if (bytes.length < 33) return null;
  if (
    bytes[0] !== 0x89 ||
    bytes[1] !== 0x50 ||
    bytes[2] !== 0x4e ||
    bytes[3] !== 0x47 ||
    bytes[4] !== 0x0d ||
    bytes[5] !== 0x0a ||
    bytes[6] !== 0x1a ||
    bytes[7] !== 0x0a
  ) {
    return null;
  }
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  if (view.getUint32(8, false) !== 13 || readAscii4(bytes, 12) !== "IHDR") {
    return null;
  }
  const width = view.getUint32(16, false);
  const height = view.getUint32(20, false);
  const bitDepth = bytes[24];
  const colorType = bytes[25];
  if (![1, 2, 4, 8, 16].includes(bitDepth)) return null;
  if (![0, 2, 3, 4, 6].includes(colorType)) return null;
  if (width === 0 || height === 0) return null;

  // Walk chunk boundaries without decompressing pixels to reject truncated or spoofed files.
  let offset = 8;
  let sawIend = false;
  let sawIdat = false;
  let steps = 0;
  while (offset + 12 <= bytes.length && steps < 10_000) {
    steps++;
    const chunkLen = view.getUint32(offset, false);
    const chunkType = readAscii4(bytes, offset + 4);
    const next = offset + 12 + chunkLen;
    if (next > bytes.length || next < offset) return null;
    if (chunkType === "IDAT") sawIdat = true;
    if (chunkType === "IEND") {
      if (chunkLen !== 0) return null;
      sawIend = true;
      break;
    }
    offset = next;
  }
  if (!sawIend || !sawIdat) return null;
  return { mime: "image/png", width, height };
}

function parseJpegInfo(bytes: Uint8Array): ImageInfo | null {
  if (bytes.length < 4 || bytes[0] !== 0xff || bytes[1] !== 0xd8) return null;
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  let offset = 2;
  let steps = 0;
  while (offset + 1 < bytes.length && steps < 10_000) {
    steps++;
    if (bytes[offset] !== 0xff) return null;
    while (offset < bytes.length && bytes[offset] === 0xff) offset++;
    if (offset >= bytes.length) return null;
    const marker = bytes[offset++];
    if (marker === 0x00 || marker === 0xd8) return null;
    if (marker === 0xd9 || marker === 0xda) break; // EOI or SOS
    if (marker === 0x01 || (marker >= 0xd0 && marker <= 0xd7)) continue;
    if (offset + 2 > bytes.length) return null;
    const segLen = view.getUint16(offset, false);
    if (segLen < 2 || offset + segLen > bytes.length) return null;
    const isSof =
      marker === 0xc0 ||
      marker === 0xc1 ||
      marker === 0xc2 ||
      marker === 0xc3 ||
      marker === 0xc5 ||
      marker === 0xc6 ||
      marker === 0xc7 ||
      marker === 0xc9 ||
      marker === 0xca ||
      marker === 0xcb ||
      marker === 0xcd ||
      marker === 0xce ||
      marker === 0xcf;
    if (isSof) {
      if (segLen < 8) return null;
      const height = view.getUint16(offset + 3, false);
      const width = view.getUint16(offset + 5, false);
      if (width === 0 || height === 0) return null;
      return { mime: "image/jpeg", width, height };
    }
    offset += segLen;
  }
  return null;
}

function parseWebpInfo(bytes: Uint8Array): ImageInfo | null {
  if (bytes.length < 21) return null;
  if (readAscii4(bytes, 0) !== "RIFF" || readAscii4(bytes, 8) !== "WEBP") return null;
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const riffSize = view.getUint32(4, true);
  if (riffSize < 12 || riffSize + 8 > bytes.length) return null;
  const tag = readAscii4(bytes, 12);
  const chunkSize = view.getUint32(16, true);
  if (20 + chunkSize > bytes.length) return null;

  if (tag === "VP8X") {
    if (chunkSize < 10 || bytes.length < 30) return null;
    const width = 1 + (bytes[24] | (bytes[25] << 8) | (bytes[26] << 16));
    const height = 1 + (bytes[27] | (bytes[28] << 8) | (bytes[29] << 16));
    return width > 0 && height > 0 ? { mime: "image/webp", width, height } : null;
  }
  if (tag === "VP8 ") {
    if (chunkSize < 10 || bytes.length < 30) return null;
    if (bytes[23] !== 0x9d || bytes[24] !== 0x01 || bytes[25] !== 0x2a) return null;
    const width = view.getUint16(26, true) & 0x3fff;
    const height = view.getUint16(28, true) & 0x3fff;
    return width > 0 && height > 0 ? { mime: "image/webp", width, height } : null;
  }
  if (tag === "VP8L") {
    if (chunkSize < 5 || bytes.length < 25) return null;
    if (bytes[20] !== 0x2f) return null;
    const bits = view.getUint32(21, true);
    const width = (bits & 0x3fff) + 1;
    const height = ((bits >>> 14) & 0x3fff) + 1;
    return width > 0 && height > 0 ? { mime: "image/webp", width, height } : null;
  }
  return null;
}

/**
 * Bounded header/structure parser for PNG, JPEG, and WebP.
 * Validates real format and extracts actual dimensions BEFORE full pixel decode.
 */
export function inspectImageBytes(bytes: Uint8Array): ImageInfo | null {
  if (bytes.length === 0 || bytes.length > MAX_PLAINTEXT_BYTES) return null;
  const info = parsePngInfo(bytes) ?? parseJpegInfo(bytes) ?? parseWebpInfo(bytes);
  if (!info) return null;
  if (
    info.width <= 0 ||
    info.height <= 0 ||
    info.width > MAX_IMAGE_DIMENSION ||
    info.height > MAX_IMAGE_DIMENSION ||
    info.width * info.height > MAX_IMAGE_PIXELS
  ) {
    return null;
  }
  return info;
}

const CRC32_TABLE = (() => {
  const table = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let j = 0; j < 8; j++) {
      c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    }
    table[i] = c >>> 0;
  }
  return table;
})();

function crc32(bytes: Uint8Array): number {
  let c = 0xffffffff;
  for (let i = 0; i < bytes.length; i++) {
    c = CRC32_TABLE[(c ^ bytes[i]) & 0xff] ^ (c >>> 8);
  }
  return (c ^ 0xffffffff) >>> 0;
}

async function verifyPngChunksAndZlib(bytes: Uint8Array): Promise<void> {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const idatParts: Uint8Array[] = [];
  let totalIdat = 0;
  let offset = 8;
  let steps = 0;
  while (offset + 12 <= bytes.length && steps < 10_000) {
    steps++;
    const chunkLen = view.getUint32(offset, false);
    const chunkType = readAscii4(bytes, offset + 4);
    const next = offset + 12 + chunkLen;
    if (next > bytes.length || next < offset) {
      throw new Error("corrupt png chunk boundary");
    }
    const storedCrc = view.getUint32(offset + 8 + chunkLen, false);
    const actualCrc = crc32(bytes.subarray(offset + 4, offset + 8 + chunkLen));
    if (storedCrc !== actualCrc) {
      throw new Error(`png chunk CRC mismatch in ${chunkType}`);
    }
    if (chunkType === "IDAT") {
      totalIdat += chunkLen;
      if (totalIdat > MAX_PLAINTEXT_BYTES) {
        throw new Error("png IDAT exceeds budget");
      }
      idatParts.push(bytes.subarray(offset + 8, offset + 8 + chunkLen));
    }
    if (chunkType === "IEND") break;
    offset = next;
  }
  if (totalIdat === 0) {
    throw new Error("png missing IDAT data");
  }
  if (typeof DecompressionStream === "function") {
    const joined = concatBytes(idatParts);
    const ds = new DecompressionStream("deflate");
    const writer = ds.writable.getWriter();
    const writePromise = writer
      .write(joined.buffer.slice(joined.byteOffset, joined.byteOffset + joined.byteLength) as ArrayBuffer)
      .then(() => writer.close());
    const reader = ds.readable.getReader();
    let inflatedBytes = 0;
    const maxInflated = 64 * 1024 * 1024;
    try {
      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        inflatedBytes += value.byteLength;
        if (inflatedBytes > maxInflated) {
          await reader.cancel();
          throw new Error("png decompressed data exceeds memory budget");
        }
      }
      await writePromise;
    } catch (err) {
      await writePromise.catch(() => {});
      throw err instanceof Error ? err : new Error("png zlib stream corrupt");
    }
    if (inflatedBytes === 0) {
      throw new Error("png decompressed stream is empty");
    }
  }
}

/**
 * C2: Bounded real image decode verification before accepting or sending an image.
 * Always runs header/dimension/pixel-budget checks BEFORE invoking any decoder.
 * - Verifies PNG chunk CRC-32 + bounded zlib inflation (works in both Node and browsers).
 * - In browsers, also runs createImageBitmap(blob) and closes the bitmap immediately.
 */
export async function verifyImageDecodable(
  bytes: Uint8Array,
  declaredMime?: string,
  declaredWidth?: number,
  declaredHeight?: number,
): Promise<ImageInfo> {
  if (bytes.length === 0) {
    throw new Error("图片数据为空");
  }
  if (bytes.length > MAX_PLAINTEXT_BYTES) {
    throw new Error(`图片文件过大（${(bytes.length / 1024 / 1024).toFixed(2)} MiB，上限 2 MiB）`);
  }
  const info = inspectImageBytes(bytes);
  if (!info) {
    throw new Error("无法识别为有效的 PNG/JPEG/WebP 格式，或图片尺寸超出安全限制");
  }
  if (declaredMime && declaredMime !== info.mime) {
    throw new Error(`image MIME mismatch: declared ${declaredMime}, actual ${info.mime}`);
  }
  if (
    (declaredWidth !== undefined && declaredWidth !== info.width) ||
    (declaredHeight !== undefined && declaredHeight !== info.height)
  ) {
    throw new Error(
      `image dimensions mismatch: declared ${declaredWidth}x${declaredHeight}, actual ${info.width}x${info.height}`,
    );
  }
  if (info.mime === "image/png") {
    await verifyPngChunksAndZlib(bytes);
  }
  if (typeof createImageBitmap === "function") {
    const ab = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer;
    const blob = new Blob([ab], { type: info.mime });
    let bitmap: ImageBitmap | null = null;
    try {
      bitmap = await createImageBitmap(blob);
      if (bitmap.width !== info.width || bitmap.height !== info.height) {
        throw new Error(
          `decoded bitmap dimensions mismatch: header ${info.width}x${info.height}, bitmap ${bitmap.width}x${bitmap.height}`,
        );
      }
    } catch (err) {
      throw new Error(
        err instanceof Error ? `image decode failed: ${err.message}` : "image decode failed",
      );
    } finally {
      bitmap?.close();
    }
  }
  return info;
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
    if (
      typeof b64 !== "string" ||
      b64.length === 0 ||
      b64.length > MAX_PLAINTEXT_BYTES ||
      !B64_STD_RE.test(b64)
    ) {
      throw new Error("invalid image base64 encoding");
    }
    const bytes = base64ToBytes(b64);
    const info = inspectImageBytes(bytes);
    if (!info) {
      throw new Error("invalid, corrupt, or oversized image content");
    }
    if (info.mime !== mime) {
      throw new Error(`image MIME mismatch: declared ${mime}, actual ${info.mime}`);
    }
    if (info.width !== w || info.height !== h) {
      throw new Error(
        `image dimensions mismatch: declared ${w}x${h}, actual ${info.width}x${info.height}`,
      );
    }
    return {
      k: "image",
      mime: info.mime,
      w: info.width,
      h: info.height,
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

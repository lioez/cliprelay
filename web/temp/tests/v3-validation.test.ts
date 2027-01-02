/**
 * Runtime validation tests for A5, B0-2, and B0-3 (web/temp/src/protocol/v3.ts).
 */
import assert from "node:assert/strict";
import {
  MAX_SEALED_WIRE_BYTES,
  bytesToBase64,
  inspectImageBytes,
  isValidCanonicalBase64Url32,
  isValidLowerHex32,
  openTempMessage,
  parseCanonicalBase64Url32,
  sealTempMessage,
  validateClipPayload,
  verifyImageDecodable,
} from "../src/protocol/v3.ts";

const PNG_1X1 = new Uint8Array([
  137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0,
  0, 0, 31, 21, 196, 137, 0, 0, 0, 10, 73, 68, 65, 84, 120, 156, 99, 0, 1, 0, 0, 5, 0, 1, 13, 10,
  45, 180, 0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130,
]);

// Minimal valid JPEG header (SOI + SOF0 2x3 + EOI) for parser unit testing.
const JPEG_2X3 = new Uint8Array([
  0xff, 0xd8, // SOI
  0xff, 0xc0, 0x00, 0x0b, 0x08, 0x00, 0x03, 0x00, 0x02, 0x01, 0x01, 0x11, 0x00, // SOF0: h=3, w=2
  0xff, 0xd9, // EOI
]);

// Minimal valid WebP VP8L header (4x5) for parser unit testing.
const WEBP_VP8L_4X5 = new Uint8Array([
  0x52, 0x49, 0x46, 0x46, // RIFF
  0x11, 0x00, 0x00, 0x00, // file size - 8 = 17
  0x57, 0x45, 0x42, 0x50, // WEBP
  0x56, 0x50, 0x38, 0x4c, // VP8L
  0x05, 0x00, 0x00, 0x00, // chunk size = 5
  0x2f, // signature
  0x03, 0x00, 0x01, 0x00, // (w-1)=3, (h-1)=4 -> bits = 3 | (4 << 14) = 0x10003
]);

const key = new Uint8Array(32).fill(9);
const sid = "0123456789abcdef0123456789abcdef";
const mid = "fedcba9876543210fedcba9876543210";

// Format & B0-3 strict canonical Base64URL-32 checks.
assert.equal(isValidLowerHex32(sid), true);
assert.equal(isValidLowerHex32(sid.toUpperCase()), false);
assert.equal(isValidLowerHex32("short"), false);
assert.equal(isValidCanonicalBase64Url32("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"), true);
assert.equal(isValidCanonicalBase64Url32("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"), false);
assert.equal(parseCanonicalBase64Url32("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "pk").length, 32);
assert.throws(() => parseCanonicalBase64Url32("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB", "pk"));
assert.throws(() => parseCanonicalBase64Url32("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", "pk"));
assert.throws(() => parseCanonicalBase64Url32("short", "tag"));
assert.throws(() => parseCanonicalBase64Url32(null, "pk"));

// Pre-decrypt wire bounds & encoding checks.
assert.throws(() =>
  openTempMessage(key, sid, "host", mid, { n: "A", c: "A".repeat(MAX_SEALED_WIRE_BYTES) }),
);
assert.throws(() => openTempMessage(key, "BAD", "host", mid, { n: "AAAA", c: "AAAA" }));
assert.throws(() => openTempMessage(key, sid, "host", "BAD", { n: "AAAA", c: "AAAA" }));
assert.throws(() => openTempMessage(key, sid, "host", mid, { n: "not-b64!!", c: "AAAA" }));
assert.throws(() => openTempMessage(key, sid, "host", mid, { n: "AAAA", c: "AAAA" }));

// Payload runtime validation (never trust TS casts alone).
assert.throws(() => validateClipPayload(null));
assert.throws(() => validateClipPayload([]));
assert.throws(() => validateClipPayload({ k: "text", t: 123 }));
assert.throws(() => validateClipPayload({ k: "unknown" }));
assert.throws(() =>
  validateClipPayload({ k: "image", mime: "image/svg+xml", w: 10, h: 10, b64: "AAAA" }),
);
assert.throws(() =>
  validateClipPayload({ k: "image", mime: "image/png", w: 20000, h: 10, b64: "AAAA" }),
);
assert.throws(() =>
  validateClipPayload({ k: "image", mime: "image/png", w: 8000, h: 8000, b64: "AAAA" }),
);
assert.throws(() =>
  validateClipPayload({ k: "image", mime: "image/png", w: 1, h: 1, b64: "bad!!!" }),
);

// B0-2: Real image content, format, MIME, and dimension checks.
// Spoofed plain text claiming to be PNG MUST fail!
const spoofedTextB64 = bytesToBase64(new TextEncoder().encode("not a real png image at all"));
assert.throws(() =>
  validateClipPayload({ k: "image", mime: "image/png", w: 1, h: 1, b64: spoofedTextB64 }),
);
// Truncated PNG (missing IEND) MUST fail!
assert.throws(() =>
  validateClipPayload({
    k: "image",
    mime: "image/png",
    w: 1,
    h: 1,
    b64: bytesToBase64(PNG_1X1.subarray(0, 30)),
  }),
);
// Valid PNG with mismatched MIME MUST fail!
assert.throws(() =>
  validateClipPayload({
    k: "image",
    mime: "image/jpeg",
    w: 1,
    h: 1,
    b64: bytesToBase64(PNG_1X1),
  }),
);
// Valid PNG with mismatched declared dimensions MUST fail!
assert.throws(() =>
  validateClipPayload({
    k: "image",
    mime: "image/png",
    w: 2,
    h: 1,
    b64: bytesToBase64(PNG_1X1),
  }),
);
// Real valid PNG, JPEG, and WebP headers pass.
assert.deepEqual(inspectImageBytes(PNG_1X1), { mime: "image/png", width: 1, height: 1 });
assert.deepEqual(inspectImageBytes(JPEG_2X3), { mime: "image/jpeg", width: 2, height: 3 });
assert.deepEqual(inspectImageBytes(WEBP_VP8L_4X5), { mime: "image/webp", width: 4, height: 5 });
assert.doesNotThrow(() =>
  validateClipPayload({ k: "image", mime: "image/png", w: 1, h: 1, b64: bytesToBase64(PNG_1X1) }),
);
assert.doesNotThrow(() =>
  validateClipPayload({ k: "image", mime: "image/jpeg", w: 2, h: 3, b64: bytesToBase64(JPEG_2X3) }),
);
assert.doesNotThrow(() =>
  validateClipPayload({
    k: "image",
    mime: "image/webp",
    w: 4,
    h: 5,
    b64: bytesToBase64(WEBP_VP8L_4X5),
  }),
);

// Valid message still round-trips cleanly after rejections.
const sealed = sealTempMessage(key, sid, "host", { k: "text", t: "0042 你好\n🚀" }, mid);
const opened = openTempMessage(key, sid, "host", mid, sealed.blob);
assert.deepEqual(opened, { k: "text", t: "0042 你好\n🚀" });
// Wrong role AAD must fail.
assert.throws(() => openTempMessage(key, sid, "guest", mid, sealed.blob));

// C2: Corrupt PNG IDAT stream MUST fail verifyImageDecodable (both bad CRC and valid CRC + bad zlib).
await verifyImageDecodable(PNG_1X1, "image/png", 1, 1);

const corruptNoCrc = PNG_1X1.slice();
corruptNoCrc[45] ^= 0xff; // flip byte inside IDAT
await assert.rejects(() => verifyImageDecodable(corruptNoCrc, "image/png", 1, 1));

// Recompute CRC-32 for the corrupted IDAT chunk so header + structure + CRC all pass,
// forcing zlib inflation to detect the broken stream!
function testCrc32(data: Uint8Array): number {
  let c = 0xffffffff;
  for (let i = 0; i < data.length; i++) {
    c ^= data[i];
    for (let j = 0; j < 8; j++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  }
  return (c ^ 0xffffffff) >>> 0;
}
const corruptValidCrc = PNG_1X1.slice();
corruptValidCrc[44] ^= 0x55; // corrupt zlib payload inside IDAT (chunk starts at 33, type at 37, data 41..51, crc 51..55)
const newCrc = testCrc32(corruptValidCrc.subarray(37, 51));
new DataView(corruptValidCrc.buffer).setUint32(51, newCrc, false);
await assert.rejects(() => verifyImageDecodable(corruptValidCrc, "image/png", 1, 1));

console.log("PASS: A5 / B0-2 / B0-3 / C2 v3 runtime & image decode validation tests (all assertions green)");

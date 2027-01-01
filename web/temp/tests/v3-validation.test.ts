/**
 * Runtime validation tests for A5 (web/temp/src/protocol/v3.ts).
 */
import assert from "node:assert/strict";
import {
  MAX_SEALED_WIRE_BYTES,
  isValidCanonicalBase64Url32,
  isValidLowerHex32,
  openTempMessage,
  sealTempMessage,
  validateClipPayload,
} from "../src/protocol/v3.ts";

const key = new Uint8Array(32).fill(9);
const sid = "0123456789abcdef0123456789abcdef";
const mid = "fedcba9876543210fedcba9876543210";

// Format checks.
assert.equal(isValidLowerHex32(sid), true);
assert.equal(isValidLowerHex32(sid.toUpperCase()), false);
assert.equal(isValidLowerHex32("short"), false);
assert.equal(isValidCanonicalBase64Url32("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"), true);
assert.equal(isValidCanonicalBase64Url32("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"), false);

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

// Valid message still round-trips cleanly after rejections.
const sealed = sealTempMessage(key, sid, "host", { k: "text", t: "0042 你好\n🚀" }, mid);
const opened = openTempMessage(key, sid, "host", mid, sealed.blob);
assert.deepEqual(opened, { k: "text", t: "0042 你好\n🚀" });
// Wrong role AAD must fail.
assert.throws(() => openTempMessage(key, sid, "guest", mid, sealed.blob));

console.log("PASS: A5 v3 runtime validation tests (all assertions green)");

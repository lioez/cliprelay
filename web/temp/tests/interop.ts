/**
 * Independent TypeScript (Node.js) guest client ↔ live cliprelay-server ↔
 * independent Rust host client interoperability suite (M2-A Task 3).
 *
 * Strictly zero shared memory between clients: only public QR JSON / 6-digit
 * short code and formal HTTP/WS endpoints are exchanged.
 */
import assert from "node:assert/strict";
import { spawn, spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import WebSocket from "ws";
import {
  bytesToBase64,
  bytesToBase64Url,
  computeConfirmTag,
  computeTranscriptHash,
  deriveTempKeys,
  generateEphemeralKeyPair,
  isValidLowerHex32,
  openTempMessage,
  parseCanonicalBase64Url32,
  sealTempMessage,
  verifyConfirmTag,
  type ClipPayload,
  type TempPreset,
  type WireBlob,
} from "../src/protocol/v3.ts";

const REPO_ROOT = path.resolve(import.meta.dirname, "../../..");
const SERVER_BIN = path.join(REPO_ROOT, "target/debug/cliprelay-server");
const HOST_BIN = path.join(REPO_ROOT, "target/debug/examples/temp_interop_host");
const PORT = 18219;
const BASE = `http://127.0.0.1:${PORT}`;

const PNG_1X1 = new Uint8Array([
  137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0,
  0, 0, 31, 21, 196, 137, 0, 0, 0, 10, 73, 68, 65, 84, 120, 156, 99, 0, 1, 0, 0, 5, 0, 1, 13, 10,
  45, 180, 0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130,
]);

const RICH_HOST_TEXT = "0042  你好世界\n\tconst x = 1; // 🚀 Rust→TS";
const RICH_GUEST_TEXT = "0007  剪贴桥\n  def ok():\n    return 'TS→Rust 🎉'";

async function httpJson(
  method: string,
  urlPath: string,
  token?: string,
  body?: unknown,
): Promise<{ status: number; json: Record<string, unknown> }> {
  const headers: Record<string, string> = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers["Content-Type"] = "application/json";
  const res = await fetch(`${BASE}${urlPath}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  return { status: res.status, json: text ? JSON.parse(text) : {} };
}

function readLine(proc: ReturnType<typeof spawn>): Promise<Record<string, unknown>> {
  return new Promise((resolve, reject) => {
    let buf = "";
    const onData = (chunk: Buffer) => {
      buf += chunk.toString("utf8");
      const idx = buf.indexOf("\n");
      if (idx !== -1) {
        proc.stdout!.off("data", onData);
        resolve(JSON.parse(buf.slice(0, idx)));
      }
    };
    proc.stdout!.on("data", onData);
    proc.once("exit", (code) => {
      reject(new Error(`host exited early (${code}), buf=${buf}`));
    });
  });
}

async function waitHealth(): Promise<void> {
  for (let i = 0; i < 40; i++) {
    try {
      const r = await fetch(`${BASE}/healthz`);
      if (r.ok && (await r.text()) === "ok") return;
    } catch {
      // retry
    }
    await new Promise((r) => setTimeout(r, 100));
  }
  throw new Error("server did not start");
}

async function runCase(
  label: string,
  mode: "wait" | "host_code",
  preset: TempPreset,
  durationMs?: number,
  expiresAt?: number,
  approvePreset?: TempPreset,
  approveDurationMs?: number,
): Promise<void> {
  const host = spawn(HOST_BIN, [], { stdio: ["pipe", "pipe", "inherit"] });
  host.stdin!.write(
    JSON.stringify({
      server: BASE,
      mode,
      preset,
      duration_ms: durationMs ?? null,
      approve_preset: approvePreset ?? null,
      approve_duration_ms: approveDurationMs ?? null,
      expires_at: expiresAt ?? null,
      sample_text: RICH_HOST_TEXT,
      expected_guest_text: RICH_GUEST_TEXT,
    }) + "\n",
  );

  const gKp = generateEphemeralKeyPair();
  const gPubUrl = bytesToBase64Url(gKp.publicKey);
  let pairId = "";
  let pairToken = "";

  if (mode === "wait") {
    const p = await httpJson("POST", "/v3/temp/pair", undefined, {
      mode: "wait",
      guest_pk: gPubUrl,
      preset,
      duration_ms: durationMs,
      device_hint: "TsGuest",
    });
    assert.equal(p.status, 200);
    pairId = String(p.json.pair_id);
    pairToken = String(p.json.pair_token);
    // Send ONLY public QR fields to independent Rust host process.
    host.stdin!.write(JSON.stringify({ pair_id: pairId, guest_pk: gPubUrl }) + "\n");
  } else {
    const slotMsg = await readLine(host);
    const shortCode = String(slotMsg.short_code);
    assert.equal(shortCode.length, 6);
    const j = await httpJson("POST", "/v3/temp/join", undefined, {
      short_code: shortCode,
      guest_pk: gPubUrl,
      device_hint: "TsGuest",
    });
    assert.equal(j.status, 200);
    assert.ok(j.json.pair_expires_at, "join must expose pair_expires_at");
    assert.equal(j.json.preset, preset);
    if (durationMs !== undefined) {
      assert.equal(j.json.duration_ms, durationMs, "join must expose initial host slot duration_ms");
    }
    pairId = String(j.json.pair_id);
    pairToken = String(j.json.pair_token);
  }
  const tBeforeClaim = Date.now();

  // Poll strictly read-only GET /v3/temp/status until approved.
  for (let i = 0; i < 60; i++) {
    const st = await httpJson("GET", `/v3/temp/status?id=${pairId}`, pairToken);
    if (st.status === 200 && st.json.state === "approved") {
      assert.equal("guest_token" in st.json, false, "GET status must never leak guest_token");
      break;
    }
    await new Promise((r) => setTimeout(r, 50));
  }

  // Claim handoff via explicit POST /v3/temp/claim (verify idempotency).
  const claim1 = await httpJson("POST", "/v3/temp/claim", pairToken, { id: pairId });
  const claim2 = await httpJson("POST", "/v3/temp/claim", pairToken, { id: pairId });
  assert.equal(claim1.status, 200);
  assert.equal(claim2.status, 200);
  assert.equal(claim1.json.guest_token, claim2.json.guest_token);

  const sessionId = String(claim1.json.session_id);
  assert.equal(isValidLowerHex32(sessionId), true, "session_id must be 32-char lowercase hex");
  const guestToken = String(claim1.json.guest_token);
  const hostPk = parseCanonicalBase64Url32(claim1.json.host_pk, "host_pk");
  const hostConfirmTag = parseCanonicalBase64Url32(claim1.json.host_confirm, "host_confirm");
  const finalPreset = String(claim1.json.preset) as TempPreset;
  const finalExp = Number(claim1.json.expires_at);
  if (approvePreset) {
    assert.equal(finalPreset, approvePreset, "guest must adopt host-overridden final preset");
  }
  // B0-4: Independently assert final expires_at reflects approved target duration,
  // not merely that both clients agreed on the same number.
  if (approveDurationMs !== undefined) {
    const delta = Math.abs(finalExp - (tBeforeClaim + approveDurationMs));
    assert.ok(
      delta < 10_000,
      `expected final expires_at ≈ +${approveDurationMs} ms, got drift ${delta} ms`,
    );
  } else if (expiresAt !== undefined) {
    assert.equal(finalExp, expiresAt, "expected exact absolute expires_at");
  }

  const th = computeTranscriptHash({
    serverOrigin: BASE,
    pairId,
    hostPk,
    guestPk: gKp.publicKey,
    preset: finalPreset,
    expiresAt: finalExp,
  });
  const keys = deriveTempKeys(gKp.privateKey, hostPk, th);
  assert.equal(verifyConfirmTag(keys.kConfirm, "host", th, hostConfirmTag), true);
  const guestTag = computeConfirmTag(keys.kConfirm, "guest", th);

  const wsUrl = `${BASE.replace("http://", "ws://")}/v3/temp/ws`;
  const ws = new WebSocket(wsUrl);
  let hostKcVerified = false;
  let connected = false;
  let gotHostText = false;
  let gotHostImg = false;
  let sent = false;

  await new Promise<void>((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`${label}: WS timeout`)), 8000);
    ws.on("open", () => {
      ws.send(
        JSON.stringify({
          v: 3,
          type: "auth",
          role: "guest",
          session_id: sessionId,
          token: guestToken,
        }),
      );
      ws.send(
        JSON.stringify({
          v: 3,
          type: "key_confirm",
          tag: bytesToBase64Url(guestTag),
        }),
      );
    });
    ws.on("message", (raw) => {
      const f = JSON.parse(raw.toString("utf8")) as Record<string, unknown>;
      if (f.type === "key_confirm" && f.from === "host") {
        assert.equal(
          verifyConfirmTag(keys.kConfirm, "host", th, parseCanonicalBase64Url32(f.tag, "key_confirm.tag")),
          true,
        );
        hostKcVerified = true;
      } else if (f.type === "state" && f.state === "connected") {
        connected = true;
      } else if (f.type === "msg" && f.from === "host") {
        const msgId = String(f.id);
        const blob = f.blob as WireBlob;
        const payload = openTempMessage(keys.kH2G, sessionId, "host", msgId, blob);
        // Verify wrong AAD role is rejected!
        assert.throws(() => openTempMessage(keys.kH2G, sessionId, "guest", msgId, blob));
        if (payload.k === "text") {
          assert.equal(payload.t, RICH_HOST_TEXT);
          gotHostText = true;
        } else if (payload.k === "image") {
          assert.equal(payload.mime, "image/png");
          assert.equal(payload.w, 1);
          assert.equal(payload.h, 1);
          assert.equal(payload.b64, bytesToBase64(PNG_1X1));
          gotHostImg = true;
        }
        if (gotHostText && gotHostImg) {
          clearTimeout(timer);
          ws.close();
          resolve();
        }
      }
      if (hostKcVerified && connected && !sent) {
        sent = true;
        const tSealed = sealTempMessage(keys.kG2H, sessionId, "guest", {
          k: "text",
          t: RICH_GUEST_TEXT,
        });
        ws.send(JSON.stringify({ v: 3, type: "msg", id: tSealed.id, blob: tSealed.blob }));
        const imgPayload: ClipPayload = {
          k: "image",
          mime: "image/png",
          w: 1,
          h: 1,
          b64: bytesToBase64(PNG_1X1),
        };
        const iSealed = sealTempMessage(keys.kG2H, sessionId, "guest", imgPayload);
        ws.send(JSON.stringify({ v: 3, type: "msg", id: iSealed.id, blob: iSealed.blob }));
      }
    });
    ws.on("error", reject);
  });

  const hostDone = await readLine(host);
  assert.equal(hostDone.event, "done");
  assert.equal(hostDone.sas, keys.sas, "SAS must match between independent TS and Rust processes");
  assert.equal(hostDone.expires_at, finalExp);
  assert.equal(hostDone.got_text, true);
  assert.equal(hostDone.got_img, true);
  console.log(`PASS [${label}] SAS=${keys.sas} exp=${finalExp} text=OK img=OK aad_neg=OK`);
}

// Build binaries cleanly.
console.log("Building cliprelay-server and temp_interop_host...");
const build = spawnSync(
  "cargo",
  ["build", "-q", "-p", "cliprelay-server", "--bin", "cliprelay-server", "--example", "temp_interop_host"],
  { cwd: REPO_ROOT, stdio: "inherit" },
);
assert.equal(build.status, 0);

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "cliprelay-m2a-interop-"));
const server = spawn(SERVER_BIN, [], {
  env: {
    ...process.env,
    CLIPRELAY_BIND: "127.0.0.1",
    CLIPRELAY_PORT: String(PORT),
    CLIPRELAY_DIAGNOSTICS_PORT: "0",
    CLIPRELAY_TEMP_MODE: "open",
    CLIPRELAY_ROOM_STATE: path.join(tmp, "rooms.json"),
  },
  stdio: "ignore",
});

try {
  await waitHealth();
  const now = Date.now();
  await runCase("QR + default (custom 30m)", "wait", "custom");
  await runCase("QR + relative (quick 4m)", "wait", "quick", 240_000);
  await runCase("QR + absolute (class +45m)", "wait", "class", undefined, now + 45 * 60_000);
  await runCase("6-digit + default (custom 30m)", "host_code", "custom");
  await runCase("6-digit + relative (quick 3m)", "host_code", "quick", 180_000);
  await runCase("6-digit + absolute (class +50m)", "host_code", "class", undefined, now + 50 * 60_000);
  // A8 + B0-4: Host overrides preset & duration at approval on BOTH QR and 6-digit flows.
  await runCase("QR override 30m -> 90m", "wait", "custom", 30 * 60_000, undefined, "custom", 90 * 60_000);
  await runCase("QR override quick -> class", "wait", "quick", undefined, undefined, "class", 90 * 60_000);
  await runCase("6-digit override 30m -> 90m", "host_code", "custom", 30 * 60_000, undefined, "custom", 90 * 60_000);
  await runCase("6-digit override quick -> class", "host_code", "quick", undefined, undefined, "class", 90 * 60_000);
  assert.equal(fs.existsSync(path.join(tmp, "rooms.json")), false, "rooms.json must never be created");
  console.log("ALL_10_INDEPENDENT_TS_RUST_INTEROP_CASES_PASSED");
} finally {
  server.kill();
  fs.rmSync(tmp, { recursive: true, force: true });
}

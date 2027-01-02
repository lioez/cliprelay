/**
 * Live ClipRelay v3 temporary-session client controller.
 *
 * Strictly memory-only: tokens, ephemeral X25519 keys, and derived directional
 * keys are never written to localStorage, sessionStorage, cookies, or URLs.
 */
import {
  MAX_PLAINTEXT_BYTES,
  TEMP_PROTOCOL_VERSION,
  base64ToBytes,
  bytesToBase64,
  bytesToBase64Url,
  computeConfirmTag,
  computeTranscriptHash,
  deriveTempKeys,
  generateEphemeralKeyPair,
  isValidLowerHex32,
  normalizeOrigin,
  openTempMessage,
  parseCanonicalBase64Url32,
  randomIdHex,
  sealTempMessage,
  verifyConfirmTag,
  verifyImageDecodable,
  type AllowedImageMime,
  type ClipPayload,
  type DerivedTempKeys,
  type TempPreset,
  type TempRole,
  type WireBlob,
} from "./protocol/v3";

export type LivePhase =
  | "idle"
  | "waiting_qr"
  | "host_code_waiting"
  | "joining"
  | "confirming"
  | "connected"
  | "locked"
  | "frozen"
  | "expired"
  | "ended"
  | "error";

export interface PendingJoinInfo {
  joinId: string;
  guestPk: string;
  deviceHint: string;
}

export interface Snapshot {
  phase: LivePhase;
  role: TempRole | null;
  serverOrigin: string;
  preset: TempPreset;
  pairId: string | null;
  qrPayload: string | null;
  shortCode: string | null;
  pairExpiresAt: number | null;
  pendingJoins: PendingJoinInfo[];
  sessionId: string | null;
  sessionExpiresAt: number | null;
  confirmDeadline: number | null;
  frozenUntil: number | null;
  sas: string | null;
  peerDevice: string;
  errorCode: string;
  errorMessage: string;
  endReason: string;
  canUnlock: boolean;
  clockOffsetMs: number;
  hostConfirmed: boolean;
  guestConfirmed: boolean;
  userConfirmedSas: boolean;
  idleShieldMs: number;
  idleLockMs: number | null;
  idleEndMs: number | null;
  lastUserActivityMs: number;
}

export type SessionEvent =
  | { type: "snapshot"; snapshot: Snapshot }
  | { type: "message"; id: string; from: TempRole; ts: number; payload: ClipPayload }
  | { type: "ack"; id: string }
  | { type: "send_failed"; id: string; code: string; message: string }
  | { type: "bad_message"; code: string; message: string };

export function normalizeShortCode(raw: string): string {
  return raw.replace(/[\s-]/g, "");
}

export function extractBaseError(err: unknown): { code: string; message: string } {
  if (err && typeof err === "object" && "code" in err && "message" in err) {
    return {
      code: String((err as { code: unknown }).code),
      message: String((err as { message: unknown }).message),
    };
  }
  if (err instanceof Error) {
    return { code: "network_error", message: err.message };
  }
  return { code: "network_error", message: String(err) };
}

interface HttpResult {
  status: number;
  json: Record<string, unknown>;
}

function defaultDeviceHint(): string {
  const ua = navigator.userAgent || "";
  let os = "浏览器";
  if (/Mac OS X|Macintosh/i.test(ua)) os = "macOS";
  else if (/Windows/i.test(ua)) os = "Windows";
  else if (/Android/i.test(ua)) os = "Android";
  else if (/iPhone|iPad/i.test(ua)) os = "iOS";
  else if (/Linux/i.test(ua)) os = "Linux";
  let br = "Web";
  if (/Edg\//i.test(ua)) br = "Edge";
  else if (/Chrome\//i.test(ua) && !/Edg\//i.test(ua)) br = "Chrome";
  else if (/Firefox\//i.test(ua)) br = "Firefox";
  else if (/Safari\//i.test(ua) && !/Chrome\//i.test(ua)) br = "Safari";
  return `${os} ${br}`;
}

export class TempSessionClient {
  private readonly serverOrigin: string;
  private readonly onEvent: (ev: SessionEvent) => void;
  private phase: LivePhase = "idle";
  private role: TempRole | null = null;
  private preset: TempPreset = "custom";
  private pairId: string | null = null;
  private pairToken: string | null = null;
  private joinId: string | null = null;
  private qrPayload: string | null = null;
  private shortCode: string | null = null;
  private pairExpiresAt: number | null = null;
  private pendingJoins: PendingJoinInfo[] = [];

  private sessionId: string | null = null;
  private sessionToken: string | null = null;
  private sessionExpiresAt: number | null = null;
  private confirmDeadline: number | null = null;
  private frozenUntil: number | null = null;
  private stateBeforeFreeze: "connected" | "locked" | null = null;
  private peerDevice = "对端设备";
  private errorCode = "";
  private errorMessage = "";
  private endReason = "";
  private clockOffsetMs = 0;

  private idleShieldMs = 3 * 60_000;
  private idleLockMs: number | null = null;
  private idleEndMs: number | null = 10 * 60_000;
  private lastUserActivityMs = Date.now();
  private lastActivitySentMs = 0;
  private lockInFlight = false;

  private myKp: { privateKey: Uint8Array; publicKey: Uint8Array } | null = null;
  private th: Uint8Array | null = null;
  private keys: DerivedTempKeys | null = null;
  private peerKcVerified = false;
  private serverConnected = false;
  private userConfirmedSas = false;
  private sentConfirm = false;
  private confirmRetries = 0;
  private confirmRetryTimer: number | null = null;
  private hostConfirmed = false;
  private guestConfirmed = false;
  private hadSessionAuthed = false;

  private ws: WebSocket | null = null;
  private pollTimer: number | null = null;
  private pingTimer: number | null = null;
  private reconnectTimer: number | null = null;
  private generation = 0;

  constructor(onEvent: (ev: SessionEvent) => void) {
    this.serverOrigin = normalizeOrigin(window.location.origin);
    this.onEvent = onEvent;
  }

  nowMs(): number {
    return Date.now() + this.clockOffsetMs;
  }

  /**
   * P0-1: Always returns live elapsed ms since the latest genuine local user
   * activity — never a stale Snapshot field.
   */
  getIdleMs(): number {
    return Math.max(0, Date.now() - this.lastUserActivityMs);
  }

  /**
   * P0-1: Called when user explicitly returns from shield and server confirms
   * session is still active & unlocked.
   */
  resetIdleClock(): void {
    this.lastUserActivityMs = Date.now();
  }

  getSnapshot(): Snapshot {
    return {
      phase: this.phase,
      role: this.role,
      serverOrigin: this.serverOrigin,
      preset: this.preset,
      pairId: this.pairId,
      qrPayload: this.qrPayload,
      shortCode: this.shortCode,
      pairExpiresAt: this.pairExpiresAt,
      pendingJoins: [...this.pendingJoins],
      sessionId: this.sessionId,
      sessionExpiresAt: this.sessionExpiresAt,
      confirmDeadline: this.confirmDeadline,
      frozenUntil: this.frozenUntil,
      sas: this.keys?.sas ?? null,
      peerDevice: this.peerDevice,
      errorCode: this.errorCode,
      errorMessage: this.errorMessage,
      endReason: this.endReason,
      canUnlock: this.role === "host",
      clockOffsetMs: this.clockOffsetMs,
      hostConfirmed: this.hostConfirmed,
      guestConfirmed: this.guestConfirmed,
      userConfirmedSas: this.userConfirmedSas,
      idleShieldMs: this.idleShieldMs,
      idleLockMs: this.idleLockMs,
      idleEndMs: this.idleEndMs,
      lastUserActivityMs: this.lastUserActivityMs,
    };
  }

  private emitSnapshot() {
    this.onEvent({ type: "snapshot", snapshot: this.getSnapshot() });
  }

  private clearTimers() {
    if (this.pollTimer !== null) {
      window.clearInterval(this.pollTimer);
      this.pollTimer = null;
    }
    if (this.pingTimer !== null) {
      window.clearInterval(this.pingTimer);
      this.pingTimer = null;
    }
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.confirmRetryTimer !== null) {
      window.clearTimeout(this.confirmRetryTimer);
      this.confirmRetryTimer = null;
    }
  }

  private closeSocket() {
    if (this.ws) {
      const s = this.ws;
      this.ws = null;
      s.onopen = null;
      s.onmessage = null;
      s.onerror = null;
      s.onclose = null;
      try {
        s.close();
      } catch {
        // ignore close failure
      }
    }
  }

  private clearSecrets() {
    if (this.myKp) {
      this.myKp.privateKey.fill(0);
      this.myKp = null;
    }
    if (this.keys) {
      this.keys.kH2G.fill(0);
      this.keys.kG2H.fill(0);
      this.keys.kConfirm.fill(0);
      this.keys = null;
    }
    this.th = null;
    this.pairToken = null;
    this.sessionToken = null;
    this.peerKcVerified = false;
    this.serverConnected = false;
    this.userConfirmedSas = false;
    this.sentConfirm = false;
    this.confirmRetries = 0;
    this.hostConfirmed = false;
    this.guestConfirmed = false;
    this.hadSessionAuthed = false;
  }

  reset(nextPhase: LivePhase = "idle") {
    this.generation++;
    this.clearTimers();
    this.closeSocket();
    this.clearSecrets();
    this.phase = nextPhase;
    this.role = null;
    this.pairId = null;
    this.joinId = null;
    this.qrPayload = null;
    this.shortCode = null;
    this.pairExpiresAt = null;
    this.pendingJoins = [];
    this.sessionId = null;
    this.sessionExpiresAt = null;
    this.confirmDeadline = null;
    this.frozenUntil = null;
    this.stateBeforeFreeze = null;
    this.peerDevice = "对端设备";
    this.errorCode = "";
    this.errorMessage = "";
    this.endReason = "";
    this.lastUserActivityMs = Date.now();
    this.emitSnapshot();
  }

  private failTerminal(phase: "expired" | "ended" | "error", code: string, message: string) {
    this.generation++;
    this.clearTimers();
    this.closeSocket();
    this.clearSecrets();
    this.phase = phase;
    this.errorCode = code;
    this.errorMessage = message;
    this.endReason = code;
    this.qrPayload = null;
    this.shortCode = null;
    this.pendingJoins = [];
    this.frozenUntil = null;
    this.emitSnapshot();
  }

  private async httpJson(
    method: "GET" | "POST",
    urlPath: string,
    token?: string | null,
    body?: unknown,
  ): Promise<HttpResult> {
    const headers: Record<string, string> = {};
    if (token) headers.Authorization = `Bearer ${token}`;
    if (body !== undefined) headers["Content-Type"] = "application/json";
    const res = await fetch(`${this.serverOrigin}${urlPath}`, {
      method,
      headers,
      cache: "no-store",
      credentials: "omit",
      referrerPolicy: "no-referrer",
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    const dateHdr = res.headers.get("date");
    if (dateHdr) {
      const serverDate = Date.parse(dateHdr);
      if (Number.isFinite(serverDate)) {
        this.clockOffsetMs = serverDate - Date.now();
      }
    }
    const text = await res.text();
    let json: Record<string, unknown> = {};
    try {
      json = text ? (JSON.parse(text) as Record<string, unknown>) : {};
    } catch {
      json = { error: text || `HTTP ${res.status}` };
    }
    return { status: res.status, json };
  }

  private wsUrl(): string {
    const proto = this.serverOrigin.startsWith("https://") ? "wss://" : "ws://";
    const host = this.serverOrigin.replace(/^https?:\/\//, "");
    return `${proto}${host}/v3/temp/ws`;
  }

  private applyIdlePolicyFromJson(json: Record<string, unknown>) {
    if (typeof json.idle_shield_ms === "number" && json.idle_shield_ms > 0) {
      this.idleShieldMs = json.idle_shield_ms;
    }
    if (json.idle_lock_ms === null) {
      this.idleLockMs = null;
    } else if (typeof json.idle_lock_ms === "number" && json.idle_lock_ms > 0) {
      this.idleLockMs = json.idle_lock_ms;
    }
    if (json.idle_end_ms === null) {
      this.idleEndMs = null;
    } else if (typeof json.idle_end_ms === "number" && json.idle_end_ms > 0) {
      this.idleEndMs = json.idle_end_ms;
    }
  }

  /**
   * C3: Records genuine user interaction only while connected & unshielded.
   * Heartbeats, status polls, and background timers NEVER call this.
   */
  recordUserActivity() {
    if (this.phase !== "connected") return;
    const now = Date.now();
    this.lastUserActivityMs = now;
    if (now - this.lastActivitySentMs >= 15_000 && this.ws?.readyState === WebSocket.OPEN) {
      this.lastActivitySentMs = now;
      this.ws.send(JSON.stringify({ v: TEMP_PROTOCOL_VERSION, type: "activity" }));
    }
  }

  /**
   * Starts preferred QR wait-for-scan pairing (anonymous guest).
   */
  async startQrWait(preset: TempPreset = "custom", durationMs?: number): Promise<void> {
    const oldPairId = this.pairId;
    const oldPairToken = this.pairToken;
    this.reset("waiting_qr");
    const gen = this.generation;
    this.role = "guest";
    this.preset = preset;
    const kp = generateEphemeralKeyPair();
    this.myKp = kp;
    const guestPkB64 = bytesToBase64Url(kp.publicKey);
    try {
      const body: Record<string, unknown> = {
        mode: "wait",
        guest_pk: guestPkB64,
        preset,
        device_hint: defaultDeviceHint(),
      };
      if (durationMs !== undefined) body.duration_ms = durationMs;
      if (oldPairId && oldPairToken) {
        body.replace_pair_id = oldPairId;
        body.replace_pair_token = oldPairToken;
      }
      const res = await this.httpJson("POST", "/v3/temp/pair", null, body);
      if (gen !== this.generation) return;
      if (res.status !== 200) {
        this.failTerminal(
          "error",
          String(res.json.code ?? "temp_disabled"),
          String(res.json.error ?? `HTTP ${res.status}`),
        );
        return;
      }
      const pairId = String(res.json.pair_id ?? "");
      if (!isValidLowerHex32(pairId)) {
        throw { code: "bad_pair_id", message: "服务端返回了无效配对标识" };
      }
      this.pairId = pairId;
      this.pairToken = String(res.json.pair_token ?? "");
      this.pairExpiresAt = Number(res.json.expires_at ?? 0);
      this.qrPayload = JSON.stringify({
        v: TEMP_PROTOCOL_VERSION,
        server: this.serverOrigin,
        pair_id: pairId,
        guest_pk: guestPkB64,
      });
      this.phase = "waiting_qr";
      this.emitSnapshot();
      this.attachWaitingSocket(gen);
      this.startPairPolling(gen);
    } catch (err) {
      if (gen !== this.generation) return;
      const e = extractBaseError(err);
      this.failTerminal("error", e.code, e.message);
    }
  }

  /**
   * Creates a 6-digit host short-code slot (allowed only when server policy permits).
   */
  async startHostCode(
    preset: TempPreset = "custom",
    durationMs = 30 * 60_000,
    explicitExpiresAt?: number,
  ): Promise<void> {
    this.reset("host_code_waiting");
    const gen = this.generation;
    this.role = "host";
    this.preset = preset;
    const kp = generateEphemeralKeyPair();
    this.myKp = kp;
    const hostPkB64 = bytesToBase64Url(kp.publicKey);
    try {
      const body: Record<string, unknown> = {
        mode: "host_code",
        host_pk: hostPkB64,
        preset,
        device_hint: defaultDeviceHint(),
      };
      if (explicitExpiresAt !== undefined) body.expires_at = explicitExpiresAt;
      else body.duration_ms = durationMs;

      const res = await this.httpJson("POST", "/v3/temp/pair", null, body);
      if (gen !== this.generation) return;
      if (res.status !== 200) {
        this.failTerminal(
          "error",
          String(res.json.code ?? "v2_required"),
          String(res.json.error ?? `HTTP ${res.status}`),
        );
        return;
      }
      const pairId = String(res.json.pair_id ?? "");
      if (!isValidLowerHex32(pairId)) {
        throw { code: "bad_pair_id", message: "服务端返回了无效配对标识" };
      }
      this.pairId = pairId;
      this.pairToken = String(res.json.pair_token ?? "");
      this.shortCode = String(res.json.short_code ?? "");
      this.pairExpiresAt = Number(res.json.expires_at ?? 0);
      this.phase = "host_code_waiting";
      this.emitSnapshot();
      this.startHostPolling(gen);
    } catch (err) {
      if (gen !== this.generation) return;
      const e = extractBaseError(err);
      this.failTerminal("error", e.code, e.message);
    }
  }

  /**
   * Host approves a pending guest join request on a short-code slot.
   * After approval, BOTH peers still must manually confirm the 4-digit SAS (C1).
   */
  async approveHostJoin(
    join: PendingJoinInfo,
    preset: TempPreset = this.preset,
    durationMs = 30 * 60_000,
    explicitExpiresAt?: number,
  ): Promise<void> {
    if (!this.pairId || !this.pairToken || !this.myKp) return;
    const gen = this.generation;
    try {
      const guestPkBytes = parseCanonicalBase64Url32(join.guestPk, "guest_pk");
      const finalExpiresAt = explicitExpiresAt ?? this.nowMs() + durationMs;
      const th = computeTranscriptHash({
        serverOrigin: this.serverOrigin,
        pairId: this.pairId,
        hostPk: this.myKp.publicKey,
        guestPk: guestPkBytes,
        preset,
        expiresAt: finalExpiresAt,
      });
      const derived = deriveTempKeys(this.myKp.privateKey, guestPkBytes, th);
      const hostConfirm = computeConfirmTag(derived.kConfirm, "host", th);

      const res = await this.httpJson("POST", "/v3/temp/approve", null, {
        pair_id: this.pairId,
        join_id: join.joinId,
        pair_token: this.pairToken,
        host_pk: bytesToBase64Url(this.myKp.publicKey),
        host_confirm: bytesToBase64Url(hostConfirm),
        preset,
        expires_at: finalExpiresAt,
        device_hint: defaultDeviceHint(),
      });
      if (gen !== this.generation) return;
      if (res.status !== 200) {
        this.failTerminal(
          "error",
          String(res.json.code ?? "pair_unavailable"),
          String(res.json.error ?? `HTTP ${res.status}`),
        );
        return;
      }
      this.clearTimers();
      this.sessionId = String(res.json.session_id ?? "");
      this.sessionToken = String(res.json.host_token ?? "");
      this.sessionExpiresAt = Number(res.json.expires_at ?? finalExpiresAt);
      this.confirmDeadline = Number(res.json.confirm_deadline ?? this.nowMs() + 60_000);
      this.preset = String(res.json.preset ?? preset) as TempPreset;
      this.applyIdlePolicyFromJson(res.json);
      this.peerDevice = join.deviceHint || "访客设备";
      this.th = th;
      this.keys = derived;
      this.shortCode = null;
      this.pendingJoins = [];
      this.userConfirmedSas = false;
      this.sentConfirm = false;
      this.phase = "confirming";
      this.emitSnapshot();
      this.connectSessionSocket(gen);
    } catch (err) {
      if (gen !== this.generation) return;
      const e = extractBaseError(err);
      this.failTerminal("error", e.code, e.message);
    }
  }

  /**
   * Guest joins an existing 6-digit short-code slot (accepts 004291 / 004-291 / 004 291).
   */
  async joinWithShortCode(rawCode: string): Promise<void> {
    const code = normalizeShortCode(rawCode);
    if (!/^\d{6}$/.test(code)) {
      this.errorCode = "invalid_short_code";
      this.errorMessage = "请输入完整的 6 位数字连接码（保留前导零）。";
      this.emitSnapshot();
      return;
    }
    this.reset("joining");
    const gen = this.generation;
    this.role = "guest";
    const kp = generateEphemeralKeyPair();
    this.myKp = kp;
    try {
      const res = await this.httpJson("POST", "/v3/temp/join", null, {
        short_code: code,
        guest_pk: bytesToBase64Url(kp.publicKey),
        device_hint: defaultDeviceHint(),
      });
      if (gen !== this.generation) return;
      if (res.status !== 200) {
        this.failTerminal(
          "error",
          String(res.json.code ?? "code_not_found"),
          String(res.json.error ?? `HTTP ${res.status}`),
        );
        return;
      }
      const pairId = String(res.json.pair_id ?? "");
      if (!isValidLowerHex32(pairId)) {
        throw { code: "bad_pair_id", message: "服务端返回了无效配对标识" };
      }
      parseCanonicalBase64Url32(res.json.host_pk, "host_pk");
      this.pairId = pairId;
      this.joinId = String(res.json.join_id ?? "");
      this.pairToken = String(res.json.pair_token ?? "");
      this.preset = String(res.json.preset ?? "custom") as TempPreset;
      this.pairExpiresAt = Number(res.json.pair_expires_at ?? res.json.expires_at ?? 0);
      this.phase = "joining";
      this.emitSnapshot();
      this.attachWaitingSocket(gen);
      this.startPairPolling(gen);
    } catch (err) {
      if (gen !== this.generation) return;
      const e = extractBaseError(err);
      this.failTerminal("error", e.code, e.message);
    }
  }

  /**
   * C1: Explicit user confirmation that both devices display the exact same
   * 4-digit SAS code. Sends `key_confirm` ONLY after the user clicks confirm.
   */
  confirmSasMatch(): void {
    if (this.phase !== "confirming" || !this.keys || !this.th || !this.role) return;
    if (this.confirmDeadline && this.nowMs() >= this.confirmDeadline) {
      this.failTerminal("expired", "confirm_timeout", "配对确认已超时，请重新配对。");
      return;
    }
    this.userConfirmedSas = true;
    this.sendKeyConfirmNow();
    if (this.serverConnected && this.peerKcVerified && this.userConfirmedSas) {
      this.phase = "connected";
      this.lastUserActivityMs = Date.now();
    }
    this.emitSnapshot();
  }

  /**
   * C1: Explicit user rejection when the 4-digit SAS codes do not match.
   */
  async rejectSasMismatch(): Promise<void> {
    await this.endSession("sas_mismatch");
  }

  private sendKeyConfirmNow() {
    if (
      !this.keys ||
      !this.th ||
      !this.role ||
      !this.ws ||
      this.ws.readyState !== WebSocket.OPEN
    ) {
      return;
    }
    const myTag = computeConfirmTag(this.keys.kConfirm, this.role, this.th);
    this.ws.send(
      JSON.stringify({
        v: TEMP_PROTOCOL_VERSION,
        type: "key_confirm",
        tag: bytesToBase64Url(myTag),
      }),
    );
    this.sentConfirm = true;
  }

  private attachWaitingSocket(gen: number) {
    if (!this.pairId || !this.pairToken) return;
    this.closeSocket();
    const ws = new WebSocket(this.wsUrl());
    this.ws = ws;
    ws.onopen = () => {
      if (gen !== this.generation) {
        ws.close();
        return;
      }
      ws.send(
        JSON.stringify({
          v: TEMP_PROTOCOL_VERSION,
          type: "auth",
          role: "pair",
          pair_id: this.pairId,
          join_id: this.joinId ?? undefined,
          token: this.pairToken,
        }),
      );
    };
    ws.onmessage = (ev) => {
      if (gen !== this.generation || typeof ev.data !== "string") return;
      let frame: Record<string, unknown>;
      try {
        frame = JSON.parse(ev.data) as Record<string, unknown>;
      } catch {
        return;
      }
      if (frame.type === "pair_approved") {
        void this.claimApproved(gen);
      } else if (frame.type === "pair_expired") {
        this.failTerminal("expired", "pair_expired", "配对码已过期，请刷新重新配对。");
      } else if (frame.type === "pair_cancelled") {
        this.failTerminal("error", "pair_cancelled", "配对已取消或被房主拒绝。");
      } else if (frame.type === "error" && frame.code === "origin_rejected") {
        this.failTerminal("error", "origin_rejected", "来源地址不匹配，请从本服务器 /t 打开。");
      }
    };
  }

  private startPairPolling(gen: number) {
    if (this.pollTimer !== null) window.clearInterval(this.pollTimer);
    this.pollTimer = window.setInterval(() => {
      if (gen !== this.generation || !this.pairId || !this.pairToken) return;
      void this.pollGuestPairStatus(gen);
    }, 1000);
  }

  private async pollGuestPairStatus(gen: number) {
    if (!this.pairId || !this.pairToken) return;
    try {
      const res = await this.httpJson(
        "GET",
        `/v3/temp/status?id=${encodeURIComponent(this.pairId)}`,
        this.pairToken,
      );
      if (gen !== this.generation) return;
      if (res.status === 200 && res.json.state === "approved") {
        await this.claimApproved(gen);
      } else if (res.status === 410 || res.json.code === "pair_expired") {
        this.failTerminal("expired", "pair_expired", "配对码已过期，请刷新重新配对。");
      } else if (res.status === 404) {
        this.failTerminal("error", "pair_cancelled", "配对请求已失效或被取消。");
      }
    } catch {
      // keep polling while within TTL
    }
  }

  private startHostPolling(gen: number) {
    if (this.pollTimer !== null) window.clearInterval(this.pollTimer);
    this.pollTimer = window.setInterval(() => {
      if (gen !== this.generation || !this.pairId || !this.pairToken) return;
      void this.pollHostPairStatus(gen);
    }, 800);
  }

  private async pollHostPairStatus(gen: number) {
    if (!this.pairId || !this.pairToken) return;
    try {
      const res = await this.httpJson(
        "GET",
        `/v3/temp/status?id=${encodeURIComponent(this.pairId)}`,
        this.pairToken,
      );
      if (gen !== this.generation) return;
      if (res.status === 200 && Array.isArray(res.json.pending_joins)) {
        const nextJoins = (res.json.pending_joins as Array<Record<string, unknown>>).map((j) => ({
          joinId: String(j.join_id ?? ""),
          guestPk: String(j.guest_pk ?? ""),
          deviceHint: String(j.device_hint ?? "访客设备"),
        }));
        const prevKey = this.pendingJoins.map((j) => j.joinId).join(",");
        const nextKey = nextJoins.map((j) => j.joinId).join(",");
        this.pendingJoins = nextJoins;
        if (nextKey !== prevKey) {
          this.emitSnapshot();
        }
      } else if (res.status === 410) {
        this.failTerminal("expired", "pair_expired", "六位连接码已过期，请重新发起。");
      }
    } catch {
      // transient poll error ignored
    }
  }

  private async claimApproved(gen: number) {
    if (!this.pairId || !this.pairToken || !this.myKp || this.sessionId) return;
    try {
      const res = await this.httpJson("POST", "/v3/temp/claim", this.pairToken, {
        id: this.pairId,
      });
      if (gen !== this.generation || this.sessionId) return;
      if (res.status === 404 || res.status === 410) {
        this.failTerminal("expired", "pair_expired", "批准结果已过期或被消费，请重新配对。");
        return;
      }
      if (res.status !== 200) return;

      const sessionId = String(res.json.session_id ?? "");
      if (!isValidLowerHex32(sessionId)) {
        throw { code: "bad_session_id", message: "服务端返回了无效会话标识" };
      }
      const hostPk = parseCanonicalBase64Url32(res.json.host_pk, "host_pk");
      const hostConfirmTag = parseCanonicalBase64Url32(res.json.host_confirm, "host_confirm");
      const finalPreset = String(res.json.preset ?? "custom") as TempPreset;
      const finalExp = Number(res.json.expires_at ?? 0);
      if (!Number.isFinite(finalExp) || finalExp <= 0) {
        throw { code: "bad_expiry", message: "服务端返回了无效会话截止时间" };
      }

      const th = computeTranscriptHash({
        serverOrigin: this.serverOrigin,
        pairId: this.pairId,
        hostPk,
        guestPk: this.myKp.publicKey,
        preset: finalPreset,
        expiresAt: finalExp,
      });
      const derived = deriveTempKeys(this.myKp.privateKey, hostPk, th);
      if (!verifyConfirmTag(derived.kConfirm, "host", th, hostConfirmTag)) {
        this.failTerminal("error", "confirm_mismatch", "安全核对失败：对端确认标签不匹配。");
        return;
      }

      this.clearTimers();
      this.closeSocket();
      this.sessionId = sessionId;
      this.sessionToken = String(res.json.guest_token ?? "");
      this.sessionExpiresAt = finalExp;
      this.confirmDeadline = Number(res.json.confirm_deadline ?? this.nowMs() + 60_000);
      this.preset = finalPreset;
      this.applyIdlePolicyFromJson(res.json);
      this.peerDevice = String(res.json.host_device ?? "受信任房主");
      this.th = th;
      this.keys = derived;
      this.qrPayload = null;
      this.pairToken = null;
      this.userConfirmedSas = false;
      this.sentConfirm = false;
      this.phase = "confirming";
      this.emitSnapshot();
      this.connectSessionSocket(gen);
    } catch (err) {
      if (gen !== this.generation) return;
      const e = extractBaseError(err);
      this.failTerminal("error", e.code, e.message);
    }
  }

  private connectSessionSocket(gen: number) {
    if (!this.sessionId || !this.sessionToken || !this.role || !this.keys || !this.th) return;
    this.closeSocket();
    const ws = new WebSocket(this.wsUrl());
    this.ws = ws;
    const role = this.role;
    const sessionId = this.sessionId;
    const token = this.sessionToken;
    this.hadSessionAuthed = false;

    ws.onopen = () => {
      if (gen !== this.generation) {
        ws.close();
        return;
      }
      ws.send(
        JSON.stringify({
          v: TEMP_PROTOCOL_VERSION,
          type: "auth",
          role,
          session_id: sessionId,
          token,
        }),
      );
      if (this.pingTimer !== null) window.clearInterval(this.pingTimer);
      this.pingTimer = window.setInterval(() => {
        if (gen !== this.generation || !this.ws || this.ws.readyState !== WebSocket.OPEN) return;
        this.ws.send(JSON.stringify({ v: TEMP_PROTOCOL_VERSION, type: "ping" }));
      }, 20_000);
    };

    ws.onmessage = (ev) => {
      if (gen !== this.generation || typeof ev.data !== "string") return;
      let frame: Record<string, unknown>;
      try {
        frame = JSON.parse(ev.data) as Record<string, unknown>;
      } catch {
        return;
      }
      this.handleSessionFrame(gen, frame);
    };

    ws.onclose = () => {
      if (gen !== this.generation) return;
      if (this.pingTimer !== null) {
        window.clearInterval(this.pingTimer);
        this.pingTimer = null;
      }
      if (
        this.phase === "connected" ||
        this.phase === "locked" ||
        this.phase === "frozen" ||
        this.phase === "confirming"
      ) {
        // C7: If we never authed on this reconnect attempt, probe HTTP status
        // right away so a server restart ends immediately instead of waiting 30s.
        if (!this.hadSessionAuthed && this.phase === "frozen") {
          void this.verifyStatusNow().then((alive) => {
            if (!alive && gen === this.generation && this.phase === "frozen") {
              this.failTerminal("ended", "server_restarted", "会话已失效或服务端已重启，请重新配对。");
            }
          });
          return;
        }
        if (this.sessionExpiresAt && this.nowMs() >= this.sessionExpiresAt) {
          this.failTerminal("expired", "deadline", "已到达会话截止时间。");
          return;
        }
        if (!this.frozenUntil) {
          this.stateBeforeFreeze = this.phase === "locked" ? "locked" : "connected";
          this.frozenUntil = Math.min(
            this.nowMs() + 30_000,
            this.sessionExpiresAt ?? this.nowMs() + 30_000,
          );
        }
        this.phase = "frozen";
        this.emitSnapshot();
        this.scheduleReconnect(gen);
        // Also immediately probe HTTP status to detect server restart fast!
        void this.verifyStatusNow();
      }
    };
  }

  private scheduleReconnect(gen: number) {
    if (this.reconnectTimer !== null) window.clearTimeout(this.reconnectTimer);
    if (!this.frozenUntil || this.nowMs() >= this.frozenUntil) {
      this.failTerminal("ended", "freeze_timeout", "网络中断超过 30 秒，会话已销毁。");
      return;
    }
    this.reconnectTimer = window.setTimeout(() => {
      if (gen !== this.generation) return;
      if (this.frozenUntil && this.nowMs() >= this.frozenUntil) {
        this.failTerminal("ended", "freeze_timeout", "网络中断超过 30 秒，会话已销毁。");
        return;
      }
      this.connectSessionSocket(gen);
    }, 1500);
  }

  private handleSessionFrame(gen: number, frame: Record<string, unknown>) {
    const type = String(frame.type ?? "");
    if (type === "authed") {
      this.hadSessionAuthed = true;
      if (typeof frame.expires_at === "number") this.sessionExpiresAt = frame.expires_at;
      if (typeof frame.confirm_deadline === "number") this.confirmDeadline = frame.confirm_deadline;
      this.applyIdlePolicyFromJson(frame);
      this.hostConfirmed = Boolean(frame.host_confirmed);
      this.guestConfirmed = Boolean(frame.guest_confirmed);
      const st = String(frame.state ?? "");
      if (st === "connected") {
        this.serverConnected = true;
        this.frozenUntil = null;
        if (this.userConfirmedSas && (this.peerKcVerified || this.stateBeforeFreeze === "connected")) {
          this.phase = "connected";
          this.stateBeforeFreeze = null;
          this.lastUserActivityMs = Date.now();
        }
      } else if (st === "locked") {
        this.phase = "locked";
        this.frozenUntil = null;
        this.stateBeforeFreeze = null;
      } else if (st === "pending_confirm") {
        // C1: Only send key_confirm on reconnect if user ALREADY explicitly confirmed SAS.
        if (this.userConfirmedSas && !this.sentConfirm) {
          this.sendKeyConfirmNow();
        }
      } else if (st === "frozen") {
        this.phase = "frozen";
        if (typeof frame.frozen_until === "number") {
          this.frozenUntil = frame.frozen_until;
        } else if (!this.frozenUntil) {
          this.frozenUntil = Math.min(
            this.nowMs() + 30_000,
            this.sessionExpiresAt ?? this.nowMs() + 30_000,
          );
        }
      }
      this.emitSnapshot();
      return;
    }

    if (type === "key_confirm") {
      if (!this.keys || !this.th || !this.role) return;
      const from = String(frame.from ?? "");
      const peerRole: TempRole = this.role === "host" ? "guest" : "host";
      if (from !== peerRole) return;
      try {
        const tag = parseCanonicalBase64Url32(frame.tag, "key_confirm.tag");
        if (!verifyConfirmTag(this.keys.kConfirm, peerRole, this.th, tag)) {
          this.failTerminal("error", "confirm_mismatch", "安全核对失败：对端确认标签不匹配。");
          return;
        }
        this.peerKcVerified = true;
        if (peerRole === "host") this.hostConfirmed = true;
        else this.guestConfirmed = true;
        // C1: Require explicit user SAS confirmation before entering connected.
        if (this.serverConnected && this.peerKcVerified && this.userConfirmedSas && this.phase === "confirming") {
          this.phase = "connected";
          this.lastUserActivityMs = Date.now();
        }
        this.emitSnapshot();
      } catch {
        this.failTerminal("error", "bad_confirm", "收到非规范的对端确认标签，已中止配对。");
      }
      return;
    }

    if (type === "state") {
      const st = String(frame.state ?? "");
      const reason = String(frame.reason ?? "");
      if (typeof frame.expires_at === "number") this.sessionExpiresAt = frame.expires_at;
      if (st === "connected") {
        this.serverConnected = true;
        this.frozenUntil = null;
        this.stateBeforeFreeze = null;
        if (this.peerKcVerified && this.userConfirmedSas) {
          this.phase = "connected";
          this.lastUserActivityMs = Date.now();
        }
        this.emitSnapshot();
      } else if (st === "locked") {
        this.phase = "locked";
        this.emitSnapshot();
      } else if (st === "frozen") {
        if (!this.frozenUntil) {
          this.stateBeforeFreeze = this.phase === "locked" ? "locked" : "connected";
          this.frozenUntil = Math.min(
            this.nowMs() + 30_000,
            this.sessionExpiresAt ?? this.nowMs() + 30_000,
          );
        }
        this.phase = "frozen";
        this.emitSnapshot();
      } else if (st === "expired") {
        this.failTerminal(
          "expired",
          reason || "deadline",
          reason === "confirm_timeout"
            ? "配对确认已超时，请重新配对。"
            : "已到达截止时间，临时会话已销毁。",
        );
      } else if (st === "ended") {
        this.failTerminal("ended", reason || "ended", "会话已结束并清空。");
      }
      return;
    }

    if (type === "msg") {
      if (
        this.phase !== "connected" ||
        !this.peerKcVerified ||
        !this.userConfirmedSas ||
        !this.keys ||
        !this.sessionId ||
        !this.role
      ) {
        return;
      }
      const peerRole: TempRole = this.role === "host" ? "guest" : "host";
      if (frame.from !== peerRole) return;
      const msgId = String(frame.id ?? "");
      const blob = frame.blob as WireBlob;
      const recvKey = peerRole === "host" ? this.keys.kH2G : this.keys.kG2H;
      const activeSessionId = this.sessionId;
      try {
        const payload = openTempMessage(recvKey, activeSessionId, peerRole, msgId, blob);
        const ts = typeof frame.ts === "number" ? frame.ts : this.nowMs();
        if (payload.k === "image") {
          void this.handleInboundImage(gen, activeSessionId, msgId, peerRole, ts, payload);
          return;
        }
        this.onEvent({ type: "message", id: msgId, from: peerRole, ts, payload });
        if (this.ws?.readyState === WebSocket.OPEN) {
          this.ws.send(JSON.stringify({ v: TEMP_PROTOCOL_VERSION, type: "ack", id: msgId }));
        }
      } catch (err) {
        const e = extractBaseError(err);
        this.onEvent({ type: "bad_message", code: "invalid_payload", message: e.message });
      }
      return;
    }

    if (type === "ack") {
      const id = String(frame.id ?? "");
      if (isValidLowerHex32(id)) {
        this.onEvent({ type: "ack", id });
      }
      return;
    }

    if (type === "error") {
      const code = String(frame.code ?? "error");
      const msg = String(frame.error ?? code);
      if (code === "ended" || code === "auth_invalid" || code === "replaced") {
        this.failTerminal("ended", code, code === "auth_invalid" ? "会话已失效或服务端已重启，请重新配对。" : msg);
      } else if (code === "confirm_delivery_failed") {
        // C7: Real bounded retry before confirm_deadline instead of empty promise.
        if (
          this.phase === "confirming" &&
          this.userConfirmedSas &&
          this.confirmRetries < 3 &&
          (!this.confirmDeadline || this.nowMs() < this.confirmDeadline - 1500)
        ) {
          this.confirmRetries += 1;
          this.onEvent({
            type: "bad_message",
            code,
            message: `对端确认队列拥塞，正在进行第 ${this.confirmRetries}/3 次重试…`,
          });
          if (this.confirmRetryTimer !== null) window.clearTimeout(this.confirmRetryTimer);
          this.confirmRetryTimer = window.setTimeout(() => {
            if (gen === this.generation && this.phase === "confirming" && this.userConfirmedSas) {
              this.sendKeyConfirmNow();
            }
          }, 1500);
        } else {
          this.failTerminal("error", code, "无法将确认消息送达对端，请重新配对。");
        }
      } else if (code === "locked") {
        this.phase = "locked";
        this.emitSnapshot();
      }
    }
  }

  private async handleInboundImage(
    gen: number,
    activeSessionId: string,
    msgId: string,
    peerRole: TempRole,
    ts: number,
    payload: Extract<ClipPayload, { k: "image" }>,
  ) {
    try {
      const raw = base64ToBytes(payload.b64);
      await verifyImageDecodable(raw, payload.mime, payload.w, payload.h);
      // C2: Guard against session end, lock, expiry, or replacement during async decode.
      if (
        gen !== this.generation ||
        this.sessionId !== activeSessionId ||
        this.phase !== "connected" ||
        !this.peerKcVerified ||
        !this.userConfirmedSas
      ) {
        return;
      }
      this.onEvent({ type: "message", id: msgId, from: peerRole, ts, payload });
      if (this.ws?.readyState === WebSocket.OPEN) {
        this.ws.send(JSON.stringify({ v: TEMP_PROTOCOL_VERSION, type: "ack", id: msgId }));
      }
    } catch (err) {
      if (gen !== this.generation || this.sessionId !== activeSessionId || this.phase !== "connected") {
        return;
      }
      const e = extractBaseError(err);
      // C2: Never send `ack` for a corrupt or undecodable image!
      this.onEvent({
        type: "bad_message",
        code: "invalid_image",
        message: `收到损坏或无法解码的图片，已拒收：${e.message}`,
      });
    }
  }

  sendText(text: string): { id: string; serializedBytes: number } {
    if (
      this.phase !== "connected" ||
      !this.peerKcVerified ||
      !this.userConfirmedSas ||
      !this.keys ||
      !this.sessionId ||
      !this.role ||
      !this.ws ||
      this.ws.readyState !== WebSocket.OPEN
    ) {
      throw { code: "not_connected", message: "当前会话未就绪，无法发送。" };
    }
    const payload: ClipPayload = { k: "text", t: text };
    const serializedBytes = new TextEncoder().encode(JSON.stringify(payload)).length;
    if (serializedBytes > MAX_PLAINTEXT_BYTES) {
      throw {
        code: "payload_too_large",
        message: `文字 JSON 序列化后为 ${(serializedBytes / 1024 / 1024).toFixed(2)} MiB，超过 2 MiB 上限，已拒绝发送且未截断。`,
      };
    }
    this.lastUserActivityMs = Date.now();
    const sendKey = this.role === "host" ? this.keys.kH2G : this.keys.kG2H;
    const msgId = randomIdHex();
    const sealed = sealTempMessage(sendKey, this.sessionId, this.role, payload, msgId);
    this.ws.send(
      JSON.stringify({ v: TEMP_PROTOCOL_VERSION, type: "msg", id: sealed.id, blob: sealed.blob }),
    );
    return { id: sealed.id, serializedBytes };
  }

  /**
   * C2 + U7: Async real-decode verification BEFORE encrypting or sending.
   */
  async sendImage(
    bytes: Uint8Array,
    declaredMime?: string,
  ): Promise<{
    id: string;
    mime: AllowedImageMime;
    width: number;
    height: number;
    serializedBytes: number;
  }> {
    if (
      this.phase !== "connected" ||
      !this.peerKcVerified ||
      !this.userConfirmedSas ||
      !this.keys ||
      !this.sessionId ||
      !this.role ||
      !this.ws ||
      this.ws.readyState !== WebSocket.OPEN
    ) {
      throw { code: "not_connected", message: "当前会话未就绪，无法发送。" };
    }
    const gen = this.generation;
    const activeSessionId = this.sessionId;
    const info = await verifyImageDecodable(bytes, declaredMime).catch((err) => {
      throw {
        code: "invalid_image",
        message:
          err instanceof Error
            ? `图片无法通过完整性或解码验证，已拒发：${err.message}`
            : "图片损坏或格式不支持，已拒发。",
      };
    });
    if (gen !== this.generation || this.sessionId !== activeSessionId || this.phase !== "connected") {
      throw { code: "not_connected", message: "会话已变化，已取消本次图片发送。" };
    }
    const b64 = bytesToBase64(bytes);
    const payload: ClipPayload = {
      k: "image",
      mime: info.mime,
      w: info.width,
      h: info.height,
      b64,
    };
    const serializedBytes = new TextEncoder().encode(JSON.stringify(payload)).length;
    if (serializedBytes > MAX_PLAINTEXT_BYTES) {
      throw {
        code: "payload_too_large",
        message: `图片经 Base64 与 JSON 封装后为 ${(serializedBytes / 1024 / 1024).toFixed(2)} MiB，超过 2 MiB 上限。请重新选择更小的图片。`,
      };
    }
    this.lastUserActivityMs = Date.now();
    const sendKey = this.role === "host" ? this.keys.kH2G : this.keys.kG2H;
    const msgId = randomIdHex();
    const sealed = sealTempMessage(sendKey, this.sessionId, this.role, payload, msgId);
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      throw { code: "not_connected", message: "连接已中断，未能发送图片。" };
    }
    this.ws.send(
      JSON.stringify({ v: TEMP_PROTOCOL_VERSION, type: "msg", id: sealed.id, blob: sealed.blob }),
    );
    return {
      id: sealed.id,
      mime: info.mime,
      width: info.width,
      height: info.height,
      serializedBytes,
    };
  }

  async verifyStatusNow(): Promise<boolean> {
    if (!this.sessionId || !this.sessionToken) {
      return this.phase === "idle" || this.phase === "waiting_qr";
    }
    if (this.sessionExpiresAt && this.nowMs() >= this.sessionExpiresAt) {
      this.failTerminal("expired", "deadline", "已到达截止时间，临时会话已销毁。");
      return false;
    }
    try {
      const res = await this.httpJson(
        "GET",
        `/v3/temp/status?id=${encodeURIComponent(this.sessionId)}`,
        this.sessionToken,
      );
      if (res.status === 401 || res.status === 404 || res.status === 410) {
        this.failTerminal("ended", "session_gone", "会话已结束、到期或服务端已重启，请重新配对。");
        return false;
      }
      if (res.status === 200) {
        const st = String(res.json.state ?? "");
        if (typeof res.json.expires_at === "number") this.sessionExpiresAt = res.json.expires_at;
        this.applyIdlePolicyFromJson(res.json);
        if (st === "locked") {
          this.phase = "locked";
          this.emitSnapshot();
          return true;
        }
        if (st === "ended" || st === "expired") {
          this.failTerminal(st === "expired" ? "expired" : "ended", st, "会话已结束并清空。");
          return false;
        }
        if (st === "connected" && this.peerKcVerified && this.userConfirmedSas) {
          this.phase = "connected";
          this.emitSnapshot();
          return true;
        }
      }
    } catch {
      return false;
    }
    return this.phase === "connected";
  }

  async lockSession(): Promise<void> {
    if (!this.sessionId || !this.sessionToken || this.lockInFlight || this.phase === "locked") {
      return;
    }
    this.lockInFlight = true;
    try {
      const res = await this.httpJson("POST", "/v3/temp/lock", this.sessionToken, {
        session_id: this.sessionId,
      });
      if (res.status === 200) {
        this.phase = "locked";
        this.emitSnapshot();
      }
    } finally {
      this.lockInFlight = false;
    }
  }

  async unlockSession(): Promise<void> {
    if (!this.sessionId || !this.sessionToken || this.role !== "host") return;
    const res = await this.httpJson("POST", "/v3/temp/unlock", this.sessionToken, {
      session_id: this.sessionId,
    });
    if (res.status === 200) {
      this.phase = "connected";
      this.lastUserActivityMs = Date.now();
      this.emitSnapshot();
    }
  }

  async cancelPairing(): Promise<void> {
    const pid = this.pairId;
    const ptok = this.pairToken;
    this.reset("idle");
    if (pid && ptok) {
      try {
        await this.httpJson("POST", "/v3/temp/cancel", ptok, { pair_id: pid });
      } catch {
        // best effort
      }
    }
  }

  async endSession(reason = "local_end"): Promise<void> {
    const sid = this.sessionId;
    const stok = this.sessionToken;
    this.failTerminal(
      "ended",
      reason,
      reason === "sas_mismatch"
        ? "核对码不一致，已取消连接并清空临时状态。"
        : "已主动结束并清空本机临时记录。",
    );
    if (sid && stok) {
      try {
        await this.httpJson("POST", "/v3/temp/end", stok, { session_id: sid });
      } catch {
        // best effort
      }
    }
  }
}

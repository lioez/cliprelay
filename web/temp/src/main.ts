import "./style.css";
import { ERROR_CATALOG } from "./errors";
import { renderQrSvg } from "./qr";
import {
  MAX_PLAINTEXT_BYTES,
  base64ToBytes,
  type AllowedImageMime,
  type ClipPayload,
  type TempPreset,
} from "./protocol/v3";
import {
  TempSessionClient,
  extractBaseError,
  normalizeShortCode,
  type LivePhase,
  type Snapshot,
} from "./session";

type ThemeMode = "system" | "light" | "dark";
type DeliveryState = "sending" | "sent" | "delivered" | "failed" | "received";

const MAX_HISTORY_ITEMS = 20;
const MAX_HISTORY_BYTES = 16 * 1024 * 1024;
const DURATION_OPTIONS = [10, 15, 30, 40, 60, 90, 120];
const textEncoder = new TextEncoder();

interface LiveMessage {
  id: string;
  from: "peer" | "self";
  senderLabel: string;
  time: string;
  kind: "text" | "image";
  byteSize: number;
  status: DeliveryState;
  text?: string;
  imageUrl?: string;
  imageName?: string;
  imageMeta?: string;
  objectUrl?: boolean;
}

const appEl = document.getElementById("app") as HTMLDivElement;

let theme: ThemeMode = "system";
let shortCodeDraft = "";
let draftText = "";
let inputError = "";
let isComposing = false;
let shielded = false;
let verifyingReturn = false;
let lightboxUrl: string | null = null;
let messages: LiveMessage[] = [];
let toastTimer: number | null = null;
let renderedPhase: LivePhase | null = null;
let unreadNewMsg = false;

// C6: Host preset & duration state (default: custom 30 min).
let selectedPreset: TempPreset = "custom";
let selectedMinutes = 30;
let customEndTimeHHMM = "";

// C4: Keep stable DOM node map so incremental updates never destroy selected nodes.
const messageNodes = new Map<string, HTMLElement>();

const toastNode = document.createElement("div");
toastNode.className = "toast toast-hidden";
toastNode.setAttribute("role", "status");
toastNode.setAttribute("aria-live", "polite");
document.body.appendChild(toastNode);

function el<K extends keyof HTMLElementTagNameMap>(
  tag: K,
  className?: string,
  text?: string,
): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

function showToast(msg: string) {
  toastNode.textContent = msg;
  toastNode.classList.remove("toast-hidden");
  if (toastTimer !== null) window.clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => {
    toastNode.classList.add("toast-hidden");
    toastNode.textContent = "";
    toastTimer = null;
  }, 2800);
}

function formatClock(sec: number): string {
  const clamped = Math.max(0, Math.floor(sec));
  const m = Math.floor(clamped / 60);
  const s = clamped % 60;
  return `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
}

function formatTime(ts: number): string {
  const d = new Date(ts);
  return [d.getHours(), d.getMinutes(), d.getSeconds()]
    .map((n) => String(n).padStart(2, "0"))
    .join(":");
}

function presetLabel(p: TempPreset): string {
  if (p === "quick") return "快捷互传";
  if (p === "class") return "机房上课";
  return "自定义";
}

function resolveRequestedExpiry(): {
  durationMs: number;
  explicitExpiresAt?: number;
  warning: string;
  valid: boolean;
} {
  if (customEndTimeHHMM && /^\d{2}:\d{2}$/.test(customEndTimeHHMM)) {
    const [hh, mm] = customEndTimeHHMM.split(":").map(Number);
    const now = Date.now();
    const target = new Date(now);
    target.setHours(hh, mm, 0, 0);
    let warning = "";
    if (target.getTime() <= now) {
      target.setDate(target.getDate() + 1);
      warning = `所选时间 ${customEndTimeHHMM} 今日已过，将自动顺延至明日 ${customEndTimeHHMM}。`;
    }
    const diffMs = target.getTime() - now;
    if (diffMs < 60_000) {
      return {
        durationMs: diffMs,
        explicitExpiresAt: target.getTime(),
        warning: "结束时间距离当前不足 1 分钟，请重新选择。",
        valid: false,
      };
    }
    if (diffMs > 8 * 60 * 60_000) {
      return {
        durationMs: diffMs,
        explicitExpiresAt: target.getTime(),
        warning: "结束时间超过服务端允许的最长 8 小时上限，请调短。",
        valid: false,
      };
    }
    return {
      durationMs: diffMs,
      explicitExpiresAt: target.getTime(),
      warning,
      valid: true,
    };
  }
  return { durationMs: selectedMinutes * 60_000, warning: "", valid: true };
}

function totalHistoryBytes(): number {
  let sum = 0;
  for (const m of messages) sum += m.byteSize;
  return sum;
}

function revokeObjectUrls(list: LiveMessage[]) {
  for (const m of list) {
    if (m.objectUrl && m.imageUrl) {
      URL.revokeObjectURL(m.imageUrl);
    }
  }
}

function resetLocalSessionState() {
  revokeObjectUrls(messages);
  messages = [];
  messageNodes.clear();
  draftText = "";
  shortCodeDraft = "";
  inputError = "";
  isComposing = false;
  lightboxUrl = null;
  shielded = false;
  verifyingReturn = false;
  unreadNewMsg = false;
  window.getSelection()?.removeAllRanges();
}

function appendMessage(msg: LiveMessage): { evictedIds: string[]; evictedCount: number } {
  const evictedIds: string[] = [];
  const next = [...messages, msg];
  const bytesSum = () => next.reduce((acc, m) => acc + m.byteSize, 0);
  while (next.length > MAX_HISTORY_ITEMS || bytesSum() > MAX_HISTORY_BYTES) {
    const old = next.shift();
    if (!old) break;
    evictedIds.push(old.id);
    if (old.objectUrl && old.imageUrl) {
      URL.revokeObjectURL(old.imageUrl);
    }
  }
  messages = next;
  return { evictedIds, evictedCount: evictedIds.length };
}

function statusLabel(s: DeliveryState): string {
  if (s === "sending") return "发送中";
  if (s === "sent") return "已发送";
  if (s === "delivered") return "对端已收到";
  if (s === "failed") return "发送失败";
  return "";
}

function mimeExt(mime: AllowedImageMime): string {
  if (mime === "image/jpeg") return "jpg";
  if (mime === "image/webp") return "webp";
  return "png";
}

function shouldShield(phase: LivePhase): boolean {
  return phase === "confirming" || phase === "connected" || messages.length > 0 || draftText.trim().length > 0;
}

function applyTheme() {
  if (theme === "system") {
    document.documentElement.removeAttribute("data-theme");
  } else {
    document.documentElement.setAttribute("data-theme", theme);
  }
}

function makeBrandIcon(): SVGSVGElement {
  // Exact official ClipRelay brand mark from android/app/src/main/res/drawable/relay_mark.xml.
  const ns = "http://www.w3.org/2000/svg";
  const svg = document.createElementNS(ns, "svg");
  svg.setAttribute("viewBox", "0 0 100 100");
  svg.setAttribute("width", "22");
  svg.setAttribute("height", "22");
  svg.setAttribute("fill", "none");
  svg.setAttribute("stroke", "currentColor");
  svg.setAttribute("stroke-width", "6");
  svg.setAttribute("stroke-linecap", "round");
  svg.setAttribute("stroke-linejoin", "round");
  svg.setAttribute("aria-hidden", "true");
  const p = document.createElementNS(ns, "path");
  p.setAttribute(
    "d",
    "M42,14H58Q63,14 63,19V22Q63,27 58,27H42Q37,27 37,22V19Q37,14 42,14Z M37,21H34Q22,21 22,33V73Q22,85 34,85H35C35,60 65,60 65,85H66Q78,85 78,73V33Q78,21 66,21H63",
  );
  svg.appendChild(p);
  return svg;
}

async function copyText(text: string) {
  try {
    if (!navigator.clipboard || !navigator.clipboard.writeText) {
      throw new Error("clipboard API unavailable");
    }
    await navigator.clipboard.writeText(text);
    showToast("浏览器已报告复制成功。若粘贴异常，请点「选中全文」后手动复制。");
  } catch {
    showToast("无法自动写入剪贴板，请点「选中全文」后按 Ctrl+C / ⌘C 手动复制。");
  }
}

function selectElementText(node: HTMLElement) {
  const range = document.createRange();
  range.selectNodeContents(node);
  const sel = window.getSelection();
  if (sel) {
    sel.removeAllRanges();
    sel.addRange(range);
  }
  showToast("已选中全文，请按 Ctrl+C（Mac 用 ⌘C）复制");
}

let snap: Snapshot;

let lastRenderedQrPayload = "";
let lastRenderedPairError = "";
let lastRenderedHostKey = "";

const client = new TempSessionClient((ev) => {
  if (ev.type === "snapshot") {
    const prevPhase = renderedPhase;
    snap = ev.snapshot;
    if (snap.phase === "expired" || snap.phase === "ended" || snap.phase === "idle") {
      if (prevPhase !== snap.phase) resetLocalSessionState();
    } else if (snap.phase === "locked") {
      lightboxUrl = null;
      messageNodes.clear();
      window.getSelection()?.removeAllRanges();
    }
    if (prevPhase === "connected" && snap.phase === "connected" && !shielded) {
      updateConnectedHeader();
      return;
    }
    // Avoid tearing down the QR / code input DOM (and flashing or losing focus) on unchanged waiting polls.
    if (
      prevPhase === "waiting_qr" &&
      snap.phase === "waiting_qr" &&
      (snap.qrPayload ?? "") === lastRenderedQrPayload &&
      (snap.errorMessage ?? "") === lastRenderedPairError
    ) {
      const cd = document.getElementById("pair-countdown");
      if (cd && snap.pairExpiresAt) {
        const sec = Math.max(0, Math.floor((snap.pairExpiresAt - client.nowMs()) / 1000));
        cd.textContent = formatClock(sec);
      }
      return;
    }
    const hostKey = `${snap.shortCode ?? ""}|${snap.pendingJoins.map((j) => j.joinId).join(",")}|${snap.errorMessage ?? ""}`;
    if (prevPhase === "host_code_waiting" && snap.phase === "host_code_waiting" && hostKey === lastRenderedHostKey) {
      const cd = document.getElementById("pair-countdown");
      if (cd && snap.pairExpiresAt) {
        const sec = Math.max(0, Math.floor((snap.pairExpiresAt - client.nowMs()) / 1000));
        cd.textContent = `有效期 ${formatClock(sec)}`;
      }
      return;
    }
    lastRenderedQrPayload = snap.qrPayload ?? "";
    lastRenderedPairError = snap.errorMessage ?? "";
    lastRenderedHostKey = hostKey;
    render();
    return;
  }

  if (ev.type === "message") {
    const p: ClipPayload = ev.payload;
    let added: LiveMessage;
    if (p.k === "text") {
      added = {
        id: ev.id,
        from: "peer",
        senderLabel: snap.peerDevice,
        time: formatTime(ev.ts),
        kind: "text",
        byteSize: textEncoder.encode(p.t).length,
        status: "received",
        text: p.t,
      };
    } else {
      const raw = base64ToBytes(p.b64);
      const blob = new Blob([raw.buffer.slice(raw.byteOffset, raw.byteOffset + raw.byteLength) as ArrayBuffer], {
        type: p.mime,
      });
      const url = URL.createObjectURL(blob);
      added = {
        id: ev.id,
        from: "peer",
        senderLabel: snap.peerDevice,
        time: formatTime(ev.ts),
        kind: "image",
        byteSize: raw.byteLength,
        status: "received",
        imageUrl: url,
        imageName: `cliprelay-${ev.id.slice(0, 8)}.${mimeExt(p.mime)}`,
        imageMeta: `${p.w} × ${p.h} · ${(raw.byteLength / 1024).toFixed(1)} KiB`,
        objectUrl: true,
      };
    }
    const { evictedIds, evictedCount } = appendMessage(added);
    // C4: Incremental DOM append/remove preserves existing selection, IME, and scroll!
    if (renderedPhase === "connected" && !shielded) {
      updateConnectedHeader();
      patchMessageListIncremental(added, evictedIds, false);
    } else {
      render();
    }
    if (evictedCount > 0) {
      showToast(`收到新内容，已移除最早的 ${evictedCount} 条记录`);
    }
    return;
  }

  if (ev.type === "ack") {
    const target = messages.find((m) => m.id === ev.id);
    if (target) {
      target.status = "delivered";
      updateMessageStatusDom(ev.id, "delivered");
    }
    return;
  }

  if (ev.type === "bad_message") {
    showToast(`已拒收一条异常内容：${ev.message}`);
  }
});

snap = client.getSnapshot();

function updateConnectedHeader() {
  const histPill = document.getElementById("hist-pill");
  if (histPill) {
    histPill.textContent = `${messages.length}/${MAX_HISTORY_ITEMS} 条 · ${(totalHistoryBytes() / 1024).toFixed(1)} KiB`;
  }
  const remPill = document.getElementById("session-countdown");
  if (remPill && snap.sessionExpiresAt) {
    const sec = Math.max(0, Math.floor((snap.sessionExpiresAt - client.nowMs()) / 1000));
    remPill.textContent = `剩余 ${formatClock(sec)}`;
  }
}

function updateMessageStatusDom(msgId: string, status: DeliveryState) {
  const badge = document.querySelector(`[data-status-for="${msgId}"]`);
  if (!badge) return;
  badge.textContent = statusLabel(status);
  badge.className = `msg-status ${status === "delivered" ? "delivered" : status === "failed" ? "failed" : ""}`;
}

function updateNewMsgIndicator() {
  const pill = document.getElementById("new-msg-pill");
  if (!pill) return;
  if (unreadNewMsg) pill.classList.remove("toast-hidden");
  else pill.classList.add("toast-hidden");
}

function buildMessageCard(m: LiveMessage): HTMLElement {
  const card = el("article", `msg-card ${m.from === "self" ? "from-self" : "from-peer"}`);
  card.setAttribute("data-msg-id", m.id);
  const meta = el("div", "msg-meta");
  const left = el("div", "row");
  left.appendChild(el("span", undefined, `${m.senderLabel} · ${m.time}`));
  if (m.from === "self") {
    const badge = el(
      "span",
      `msg-status ${m.status === "delivered" ? "delivered" : m.status === "failed" ? "failed" : ""}`,
      statusLabel(m.status),
    );
    badge.setAttribute("data-status-for", m.id);
    left.appendChild(badge);
  }
  const actions = el("div", "row");

  if (m.kind === "text" && m.text !== undefined) {
    const contentNode = el("pre", "msg-text", m.text);
    const copyBtn = el("button", "btn btn-primary btn-sm", "复制");
    copyBtn.addEventListener("click", () => {
      client.recordUserActivity();
      void copyText(m.text!);
    });
    const selBtn = el("button", "btn btn-sm", "选中全文");
    selBtn.addEventListener("click", () => {
      client.recordUserActivity();
      selectElementText(contentNode);
    });
    const delBtn = el("button", "btn btn-sm", "移除");
    delBtn.addEventListener("click", () => {
      messages = messages.filter((x) => x.id !== m.id);
      const node = messageNodes.get(m.id);
      node?.remove();
      messageNodes.delete(m.id);
      updateConnectedHeader();
      ensureEmptyCardState();
    });
    actions.append(copyBtn, selBtn, delBtn);
    meta.append(left, actions);
    card.append(meta, contentNode);
  } else if (m.kind === "image" && m.imageUrl) {
    const wrap = el("div", "msg-img-wrap");
    const img = el("img", "msg-img");
    img.src = m.imageUrl;
    img.alt = m.imageName || "临时图片";
    img.addEventListener("click", () => {
      client.recordUserActivity();
      lightboxUrl = m.imageUrl!;
      render();
    });
    const saveLink = el("a", "btn btn-sm", "保存图片");
    saveLink.href = m.imageUrl;
    saveLink.download = m.imageName || "cliprelay-image.png";
    const delBtn = el("button", "btn btn-sm", "移除");
    delBtn.addEventListener("click", () => {
      if (m.objectUrl && m.imageUrl) URL.revokeObjectURL(m.imageUrl);
      messages = messages.filter((x) => x.id !== m.id);
      const node = messageNodes.get(m.id);
      node?.remove();
      messageNodes.delete(m.id);
      updateConnectedHeader();
      ensureEmptyCardState();
    });
    actions.append(saveLink, delBtn);
    meta.append(left, actions);
    wrap.append(img, el("span", "brand-sub", m.imageMeta || "点击图片放大查看"));
    card.append(meta, wrap);
  }
  return card;
}

function ensureEmptyCardState() {
  const list = document.getElementById("msg-list");
  if (!list) return;
  const existingEmpty = document.getElementById("msg-empty-card");
  if (messages.length === 0) {
    if (!existingEmpty) {
      const empty = el("div", "card state-card empty-card");
      empty.id = "msg-empty-card";
      empty.appendChild(el("div", "section-title", "会话已就绪，等待手动收发"));
      empty.appendChild(
        el("p", "section-desc", "复制后的卡片不会自动删除，可在会话有效期内反复复制。"),
      );
      list.appendChild(empty);
    }
  } else {
    existingEmpty?.remove();
  }
}

/**
 * C4: Append only the new message node and remove only evicted nodes.
 * Untouched DOM nodes stay mounted so window.getSelection(), manual copy,
 * and scroll position are NEVER interrupted by incoming messages.
 */
function patchMessageListIncremental(
  added: LiveMessage,
  evictedIds: string[],
  forceScrollBottom: boolean,
) {
  const list = document.getElementById("msg-list");
  if (!list) return;
  const nearBottom = list.scrollHeight - list.scrollTop - list.clientHeight < 72;

  for (const oldId of evictedIds) {
    const oldNode = messageNodes.get(oldId);
    oldNode?.remove();
    messageNodes.delete(oldId);
  }
  ensureEmptyCardState();

  const card = buildMessageCard(added);
  messageNodes.set(added.id, card);
  list.appendChild(card);

  if (forceScrollBottom || nearBottom) {
    list.scrollTop = list.scrollHeight;
    unreadNewMsg = false;
  } else {
    unreadNewMsg = true;
  }
  updateNewMsgIndicator();
}

function populateFullMessageList() {
  const list = document.getElementById("msg-list");
  if (!list) return;
  list.replaceChildren();
  messageNodes.clear();
  for (const m of messages) {
    const card = buildMessageCard(m);
    messageNodes.set(m.id, card);
    list.appendChild(card);
  }
  ensureEmptyCardState();
  list.scrollTop = list.scrollHeight;
  unreadNewMsg = false;
  updateNewMsgIndicator();
}

function updateComposerError(msg: string) {
  inputError = msg;
  const banner = document.getElementById("composer-error");
  if (!banner) return;
  banner.textContent = msg;
  if (msg) banner.classList.remove("toast-hidden");
  else banner.classList.add("toast-hidden");
}

function sendDraftText() {
  if (!draftText.trim()) {
    updateComposerError("请输入要发送的文字，或粘贴/拖入图片。");
    return;
  }
  if (snap.sessionExpiresAt && client.nowMs() >= snap.sessionExpiresAt) {
    void client.verifyStatusNow();
    return;
  }
  try {
    const { id, serializedBytes } = client.sendText(draftText);
    const textToStore = draftText;
    updateComposerError("");
    const added: LiveMessage = {
      id,
      from: "self",
      senderLabel: "本机浏览器",
      time: formatTime(client.nowMs()),
      kind: "text",
      byteSize: serializedBytes,
      status: "sent",
      text: textToStore,
    };
    const { evictedIds, evictedCount } = appendMessage(added);
    draftText = "";
    const ta = document.getElementById("composer-input") as HTMLTextAreaElement | null;
    if (ta) {
      ta.value = "";
      ta.focus();
    }
    updateConnectedHeader();
    patchMessageListIncremental(added, evictedIds, true);
    showToast(evictedCount > 0 ? `已发送，已移除最早的 ${evictedCount} 条记录` : "已发送，等待对端确认收到");
  } catch (err) {
    const e = extractBaseError(err);
    updateComposerError(e.message);
  }
}

async function sendImageFile(file: File) {
  const allowed = ["image/png", "image/jpeg", "image/webp"];
  if (!allowed.includes(file.type)) {
    updateComposerError(`不支持的图片格式（${file.type || "未知"}），请选择 PNG、JPEG 或 WebP。`);
    return;
  }
  if (file.size > MAX_PLAINTEXT_BYTES) {
    updateComposerError(`图片超过 2 MiB 上限（当前 ${(file.size / 1024 / 1024).toFixed(2)} MiB），已拒发。`);
    return;
  }
  try {
    const buf = await file.arrayBuffer();
    const bytes = new Uint8Array(buf);
    const sent = await client.sendImage(bytes, file.type);
    const url = URL.createObjectURL(new Blob([bytes], { type: sent.mime }));
    updateComposerError("");
    const added: LiveMessage = {
      id: sent.id,
      from: "self",
      senderLabel: "本机浏览器",
      time: formatTime(client.nowMs()),
      kind: "image",
      byteSize: bytes.byteLength,
      status: "sent",
      imageUrl: url,
      imageName: file.name || `cliprelay.${mimeExt(sent.mime)}`,
      imageMeta: `${sent.width} × ${sent.height} · ${(bytes.byteLength / 1024).toFixed(1)} KiB`,
      objectUrl: true,
    };
    const { evictedIds, evictedCount } = appendMessage(added);
    updateConnectedHeader();
    patchMessageListIncremental(added, evictedIds, true);
    showToast(
      evictedCount > 0 ? `图片已发送，已移除最早的 ${evictedCount} 条记录` : "图片已发送，等待对端确认收到",
    );
  } catch (err) {
    const e = extractBaseError(err);
    updateComposerError(e.message);
  }
}

function buildPresetDetails(): HTMLElement {
  const details = el("details", "preset-details");
  const summary = el("summary");
  const warnEl = el("div", "brand-sub toast-hidden");
  const panel = el("div", "preset-panel");

  selectedPreset = "custom";

  const durSection = el("div", "preset-section");
  durSection.appendChild(el("span", "preset-label", "有效时长"));
  const chipRow = el("div", "chip-row");
  chipRow.setAttribute("role", "group");
  chipRow.setAttribute("aria-label", "会话时长");
  const durBtns = new Map<number, HTMLButtonElement>();
  for (const min of DURATION_OPTIONS) {
    const btn = el("button", "dur-chip", `${min} 分钟`);
    btn.type = "button";
    btn.dataset.minutes = String(min);
    btn.addEventListener("click", () => {
      selectedMinutes = min;
      customEndTimeHHMM = "";
      syncPresetUi();
    });
    durBtns.set(min, btn);
    chipRow.appendChild(btn);
  }
  durSection.appendChild(chipRow);

  const endRow = el("div", "preset-end-row");
  endRow.appendChild(el("span", "preset-label", "或指定截止时间"));
  const endInput = el("input", "preset-time-input");
  endInput.type = "time";
  endInput.setAttribute("aria-label", "指定结束时间");
  endInput.value = customEndTimeHHMM;
  endInput.addEventListener("change", () => {
    customEndTimeHHMM = endInput.value;
    syncPresetUi();
  });
  const clearEndBtn = el("button", "link-btn link-btn-muted", "清除");
  clearEndBtn.type = "button";
  clearEndBtn.addEventListener("click", () => {
    customEndTimeHHMM = "";
    syncPresetUi();
  });
  endRow.append(endInput, clearEndBtn);

  // P0-2: Single sync function keeps summary, chips, time input, and warning aligned.
  const syncPresetUi = () => {
    for (const [min, btn] of durBtns) {
      const active = !customEndTimeHHMM && selectedMinutes === min;
      btn.classList.toggle("is-active", active);
      btn.setAttribute("aria-pressed", String(active));
    }
    endInput.value = customEndTimeHHMM;
    clearEndBtn.classList.toggle("toast-hidden", !customEndTimeHHMM);
    const effLabel = customEndTimeHHMM
      ? `截止 ${customEndTimeHHMM}`
      : `${selectedMinutes} 分钟`;
    summary.textContent = `发起选项：${effLabel}`;
    const info = resolveRequestedExpiry();
    if (info.warning) {
      warnEl.textContent = info.warning;
      warnEl.classList.remove("toast-hidden");
    } else {
      warnEl.textContent = "";
      warnEl.classList.add("toast-hidden");
    }
  };

  syncPresetUi();
  panel.append(durSection, endRow, warnEl);
  details.append(summary, panel);
  return details;
}

function renderTopbar(): HTMLElement {
  const header = el("header", "topbar");
  const inner = el("div", "topbar-inner");
  const brand = el("div", "brand");
  const mark = el("div", "brand-mark");
  mark.appendChild(makeBrandIcon());
  const textWrap = el("div", "brand-text");
  textWrap.appendChild(el("span", "brand-title", "剪贴桥"));
  textWrap.appendChild(el("span", "brand-divider", "·"));
  textWrap.appendChild(el("span", "brand-sub-inline", "临时互传"));
  brand.append(mark, textWrap);

  const right = el("div", "topbar-right");
  const originPill = el("span", "pill mono", snap.serverOrigin.replace(/^https?:\/\//, ""));
  originPill.title = "当前服务器来源";
  const themeSel = el("select", "theme-select");
  themeSel.setAttribute("aria-label", "外观主题");
  for (const [val, label] of [
    ["system", "跟随系统"],
    ["light", "浅色"],
    ["dark", "深色"],
  ] as const) {
    const opt = el("option", undefined, label);
    opt.value = val;
    if (theme === val) opt.selected = true;
    themeSel.appendChild(opt);
  }
  themeSel.addEventListener("change", () => {
    theme = themeSel.value as ThemeMode;
    applyTheme();
  });
  right.append(originPill, themeSel);
  inner.append(brand, right);
  header.appendChild(inner);
  return header;
}

function renderUnpaired(): HTMLElement {
  const wrap = el("div");
  const grid = el("div", "pair-grid");

  // Left: Minimal QR card with concise "手机扫一扫" label.
  const qrCard = el("section", "card qr-panel");
  const qrBox = el("div", "qr-box");
  if (snap.qrPayload) {
    qrBox.appendChild(renderQrSvg(snap.qrPayload, "剪贴桥临时配对二维码"));
  } else {
    qrBox.appendChild(el("span", "brand-sub", "正在生成…"));
  }
  qrCard.appendChild(qrBox);
  qrCard.appendChild(el("div", "qr-hint", "手机扫一扫"));

  const metaLine = el("div", "qr-meta-line");
  const cdPill = el("span", "mono", "--:--");
  cdPill.id = "pair-countdown";
  if (snap.pairExpiresAt) {
    const sec = Math.max(0, Math.floor((snap.pairExpiresAt - client.nowMs()) / 1000));
    cdPill.textContent = formatClock(sec);
  }
  const refreshBtn = el("button", "link-btn", "刷新");
  refreshBtn.type = "button";
  refreshBtn.addEventListener("click", () => {
    const { durationMs } = resolveRequestedExpiry();
    void client.startQrWait(selectedPreset, durationMs);
  });
  metaLine.append(cdPill, el("span", undefined, "·"), refreshBtn);
  qrCard.appendChild(metaLine);

  // Right: Minimal 6-digit code entry for non-camera / other web devices.
  const codeWrap = el("section", "code-minimal");
  codeWrap.appendChild(el("h1", "section-title", "输入连接码"));
  codeWrap.appendChild(el("p", "section-desc", "不便扫码的设备，可输入六位码"));

  const form = el("form", "code-minimal");
  form.addEventListener("submit", (e) => {
    e.preventDefault();
    void client.joinWithShortCode(shortCodeDraft);
  });
  const input = el("input", "code-input");
  input.type = "text";
  input.inputMode = "numeric";
  input.maxLength = 10;
  input.placeholder = "例如 004291";
  input.autocomplete = "one-time-code";
  input.setAttribute("aria-label", "六位连接码");
  input.value = shortCodeDraft;
  input.addEventListener("input", () => {
    const digits = normalizeShortCode(input.value).replace(/\D/g, "").slice(0, 6);
    shortCodeDraft = digits;
    input.value = digits;
  });
  input.addEventListener("paste", (e) => {
    const pasted = e.clipboardData?.getData("text") ?? "";
    const digits = normalizeShortCode(pasted).replace(/\D/g, "").slice(0, 6);
    if (digits) {
      e.preventDefault();
      shortCodeDraft = digits;
      input.value = digits;
    }
  });
  const joinBtn = el("button", "btn btn-primary btn-block", "连接");
  joinBtn.type = "submit";
  const hostBtn = el("button", "link-btn link-btn-muted", "本机发起连接码");
  hostBtn.type = "button";
  hostBtn.addEventListener("click", () => {
    const { durationMs, explicitExpiresAt } = resolveRequestedExpiry();
    void client.startHostCode(selectedPreset, durationMs, explicitExpiresAt);
  });
  const hostRow = el("div", "row-between");
  hostRow.appendChild(hostBtn);
  form.append(input, joinBtn, hostRow);
  codeWrap.appendChild(form);
  codeWrap.appendChild(buildPresetDetails());

  if (snap.errorMessage) {
    codeWrap.appendChild(el("div", "error-banner", snap.errorMessage));
  }

  const orDivider = el("div", "pair-or");
  orDivider.setAttribute("aria-hidden", "true");
  orDivider.appendChild(el("span", "pair-or-text", "或者"));

  grid.append(qrCard, orDivider, codeWrap);
  wrap.appendChild(grid);
  wrap.appendChild(el("div", "minimal-footer", "仅内存暂存，关闭即清空"));
  return wrap;
}

function renderHostCodeWaiting(): HTMLElement {
  const card = el("section", "card state-card");
  card.appendChild(el("span", "pill pill-ok", "等待访客加入"));
  card.appendChild(el("h1", "section-title", "六位连接码已生成"));
  card.appendChild(el("div", "sas-box", snap.shortCode || "生成中"));
  const cdPill = el("span", "pill mono", "有效期 --:--");
  cdPill.id = "pair-countdown";
  if (snap.pairExpiresAt) {
    const sec = Math.max(0, Math.floor((snap.pairExpiresAt - client.nowMs()) / 1000));
    cdPill.textContent = `有效期 ${formatClock(sec)}`;
  }
  card.appendChild(cdPill);

  if (snap.pendingJoins.length === 0) {
    card.appendChild(el("p", "section-desc", "请在另一台设备打开本服务器 /t 并输入上方 6 位数字。"));
  } else {
    card.appendChild(el("p", "section-desc", "收到连接申请，可在批准前调整最终预设与截止时间："));
    card.appendChild(buildPresetDetails());
    for (const j of snap.pendingJoins) {
      const row = el("div", "join-row");
      const info = el("div");
      info.appendChild(el("strong", undefined, j.deviceHint));
      info.appendChild(el("div", "brand-sub mono", `ID: ${j.joinId.slice(0, 8)}`));
      const approveBtn = el("button", "btn btn-primary btn-sm", "批准连接");
      approveBtn.addEventListener("click", () => {
        const { durationMs, explicitExpiresAt } = resolveRequestedExpiry();
        void client.approveHostJoin(j, selectedPreset, durationMs, explicitExpiresAt);
      });
      row.append(info, approveBtn);
      card.appendChild(row);
    }
  }

  const cancelBtn = el("button", "btn btn-danger", "取消并销毁");
  cancelBtn.addEventListener("click", () => {
    void client.cancelPairing().then(() => client.startQrWait(selectedPreset));
  });
  card.appendChild(cancelBtn);
  return card;
}

function renderJoiningOrConfirming(): HTMLElement {
  const card = el("section", "card state-card");
  if (snap.phase === "joining") {
    card.appendChild(el("span", "pill", "等待房主批准"));
    card.appendChild(el("h1", "section-title", "已提交连接申请"));
    card.appendChild(el("p", "section-desc", "请在房主设备上确认本次连接请求。"));
    const cancelBtn = el("button", "btn btn-danger", "取消连接");
    cancelBtn.addEventListener("click", () => void client.cancelPairing());
    card.appendChild(cancelBtn);
    return card;
  }

  // C1: Explicit manual 4-digit SAS verification before sending key_confirm!
  card.appendChild(
    el(
      "span",
      `pill ${snap.userConfirmedSas ? "pill-ok" : "pill-ok"}`,
      snap.userConfirmedSas ? "已确认核对码，等待对方确认…" : "已扫码 · 已收到手机授权，请核对安全码",
    ),
  );
  card.appendChild(el("h1", "section-title", "请确认手机与电脑显示相同的四位数字"));
  card.appendChild(el("div", "sas-box", snap.sas || "----"));
  const kv = el("div", "kv-list");
  kv.append(el("span", "kv-key", "服务器来源"), el("span", "kv-val mono", snap.serverOrigin));
  kv.append(el("span", "kv-key", "对端设备"), el("span", "kv-val", snap.peerDevice));
  kv.append(el("span", "kv-key", "最终预设"), el("span", "kv-val", presetLabel(snap.preset)));
  if (snap.sessionExpiresAt) {
    kv.append(
      el("span", "kv-key", "最终截止时间"),
      el("span", "kv-val mono", new Date(snap.sessionExpiresAt).toLocaleString()),
    );
  }
  card.appendChild(kv);
  card.appendChild(
    el("p", "section-desc", "在双方人工确认核对码一致并完成密钥确认前，禁止收发任何正文。"),
  );

  const btnRow = el("div", "row");
  const rejectBtn = el("button", "btn btn-danger", "不一致，取消连接");
  rejectBtn.addEventListener("click", () => void client.rejectSasMismatch());
  btnRow.appendChild(rejectBtn);

  if (!snap.userConfirmedSas) {
    const confirmBtn = el("button", "btn btn-primary", "核对一致，继续连接");
    confirmBtn.addEventListener("click", () => client.confirmSasMatch());
    btnRow.appendChild(confirmBtn);
  }
  card.appendChild(btnRow);
  return card;
}

function renderConnected(): HTMLElement {
  const wrap = el("div", "connected-layout");
  const bar = el("div", "session-header");
  const left = el("div", "row");
  left.appendChild(el("span", "pill pill-ok", "已连接"));
  left.appendChild(el("strong", undefined, snap.peerDevice));
  const remPill = el("span", "pill mono", "剩余 --:--");
  remPill.id = "session-countdown";
  left.appendChild(remPill);
  const histPill = el(
    "span",
    "pill mono",
    `${messages.length}/${MAX_HISTORY_ITEMS} 条 · ${(totalHistoryBytes() / 1024).toFixed(1)} KiB`,
  );
  histPill.id = "hist-pill";
  left.appendChild(histPill);

  const right = el("div", "sec-actions");
  const clearBtn = el("button", "btn btn-sm", "清空记录");
  clearBtn.addEventListener("click", () => {
    revokeObjectUrls(messages);
    messages = [];
    messageNodes.clear();
    window.getSelection()?.removeAllRanges();
    updateConnectedHeader();
    populateFullMessageList();
    showToast("已清空本机消息记录（会话仍保持连接）");
  });
  const lockBtn = el("button", "btn btn-sm", "锁定会话");
  lockBtn.addEventListener("click", () => void client.lockSession());
  const endBtn = el("button", "btn btn-danger btn-sm", "结束并清空");
  endBtn.addEventListener("click", () => void client.endSession());
  right.append(clearBtn, lockBtn, endBtn);
  bar.append(left, right);
  wrap.appendChild(bar);

  const list = el("div", "msg-list");
  list.id = "msg-list";
  list.addEventListener("scroll", () => {
    const nearBottom = list.scrollHeight - list.scrollTop - list.clientHeight < 72;
    if (nearBottom && unreadNewMsg) {
      unreadNewMsg = false;
      updateNewMsgIndicator();
    }
  });
  wrap.appendChild(list);

  const newMsgBtn = el("button", "btn btn-primary btn-sm new-msg-pill toast-hidden", "有新消息 ↓");
  newMsgBtn.id = "new-msg-pill";
  newMsgBtn.addEventListener("click", () => {
    list.scrollTop = list.scrollHeight;
    unreadNewMsg = false;
    updateNewMsgIndicator();
  });
  wrap.appendChild(newMsgBtn);

  const composer = el("section", "composer");
  const errBanner = el("div", `error-banner ${inputError ? "" : "toast-hidden"}`, inputError);
  errBanner.id = "composer-error";

  const textarea = el("textarea");
  textarea.id = "composer-input";
  textarea.placeholder = "输入文字，或 Ctrl/⌘+V 粘贴文字与截图（支持拖入 PNG/JPEG/WebP）";
  textarea.value = draftText;
  textarea.addEventListener("input", () => {
    draftText = textarea.value;
    client.recordUserActivity();
    if (inputError) updateComposerError("");
  });
  textarea.addEventListener("compositionstart", () => {
    isComposing = true;
  });
  textarea.addEventListener("compositionend", () => {
    isComposing = false;
  });
  textarea.addEventListener("keydown", (e) => {
    if (isComposing || e.isComposing) return;
    if ((e.ctrlKey || e.metaKey) && e.key === "Enter") {
      e.preventDefault();
      sendDraftText();
    }
  });
  textarea.addEventListener("paste", (e) => {
    const items = e.clipboardData?.items;
    if (!items) return;
    for (const item of items) {
      if (item.type.startsWith("image/")) {
        const file = item.getAsFile();
        if (file) {
          e.preventDefault();
          void sendImageFile(file);
          return;
        }
      }
    }
  });
  composer.addEventListener("dragover", (e) => {
    e.preventDefault();
    composer.classList.add("dragover");
  });
  composer.addEventListener("dragleave", () => {
    composer.classList.remove("dragover");
  });
  composer.addEventListener("drop", (e) => {
    e.preventDefault();
    composer.classList.remove("dragover");
    const file = e.dataTransfer?.files?.[0];
    if (file) void sendImageFile(file);
  });

  const controls = el("div", "row-between");
  const leftCtrl = el("div", "row");
  const fileInput = el("input", "sr-only");
  fileInput.type = "file";
  fileInput.accept = "image/png,image/jpeg,image/webp";
  fileInput.addEventListener("change", () => {
    const file = fileInput.files?.[0];
    if (file) void sendImageFile(file);
    fileInput.value = "";
  });
  const pickBtn = el("button", "btn btn-sm", "选择图片");
  pickBtn.addEventListener("click", () => fileInput.click());
  leftCtrl.append(fileInput, pickBtn, el("span", "brand-sub composer-hint", "Ctrl/⌘+Enter 发送"));
  const sendBtn = el("button", "btn btn-primary", "发送");
  sendBtn.addEventListener("click", sendDraftText);
  controls.append(leftCtrl, sendBtn);
  composer.append(errBanner, textarea, controls);
  wrap.appendChild(composer);

  return wrap;
}

function renderLocked(): HTMLElement {
  const card = el("section", "card state-card");
  card.appendChild(el("span", "pill pill-danger", "会话已锁定"));
  card.appendChild(el("h1", "section-title", "内容已隐藏，等待房主重新授权"));
  card.appendChild(
    el("p", "section-desc", "锁定期间原文已从当前页面移除，无法查看、选择、复制或继续收发。访客无法自行解锁。"),
  );
  const row = el("div", "row");
  const endBtn = el("button", "btn btn-danger", "结束并清空");
  endBtn.addEventListener("click", () => void client.endSession());
  row.appendChild(endBtn);
  if (snap.canUnlock) {
    const unlockBtn = el("button", "btn btn-primary", "房主解锁");
    unlockBtn.addEventListener("click", () => void client.unlockSession());
    row.appendChild(unlockBtn);
  }
  card.appendChild(row);
  return card;
}

function renderFrozen(): HTMLElement {
  const card = el("section", "card state-card");
  const initSec = snap.frozenUntil
    ? Math.max(0, Math.floor((snap.frozenUntil - client.nowMs()) / 1000))
    : 30;
  const freezePill = el("span", "pill pill-demo", `网络波动 · 等待恢复 ${formatClock(initSec)}`);
  freezePill.id = "freeze-countdown";
  card.appendChild(freezePill);
  card.appendChild(el("h1", "section-title", "连接暂时中断，已暂停收发"));
  card.appendChild(
    el("p", "section-desc", "宽限期内最多等待 30 秒，不延长到期时间，也不会自动补发离线内容。"),
  );
  const endBtn = el("button", "btn btn-danger", "立即结束");
  endBtn.addEventListener("click", () => void client.endSession());
  card.appendChild(endBtn);
  return card;
}

function renderTerminal(kind: "expired" | "ended"): HTMLElement {
  const card = el("section", "card state-card");
  card.appendChild(el("span", "pill pill-danger", kind === "expired" ? "会话已到期" : "会话已结束"));
  card.appendChild(
    el(
      "h1",
      "section-title",
      kind === "expired"
        ? "已到达截止时间，临时会话已销毁"
        : snap.endReason === "sas_mismatch"
          ? "核对码不一致，已取消本次配对"
          : snap.endReason === "server_restarted" || snap.endReason === "session_gone"
            ? "会话已失效或服务端已重启"
            : "已结束并清空本机临时记录",
    ),
  );
  card.appendChild(
    el(
      "p",
      "section-desc",
      "旧二维码、连接码与临时授权均已失效，无法恢复。请注意：已经复制到系统剪贴板、保存或下载的文件不会自动消失，离开公共电脑前请自行检查。",
    ),
  );
  const btn = el("button", "btn btn-primary", "重新配对");
  btn.addEventListener("click", () => void client.startQrWait(selectedPreset));
  card.appendChild(btn);
  return card;
}

function renderError(): HTMLElement {
  const entry = ERROR_CATALOG[snap.errorCode] ?? {
    code: snap.errorCode || "network_error",
    title: "连接出错",
    detail: snap.errorMessage || "暂时无法完成操作。",
    action: "请检查网络或重新发起配对。",
  };
  const card = el("section", "card state-card");
  card.appendChild(el("span", "pill pill-danger", `错误 · ${entry.code}`));
  card.appendChild(el("h1", "section-title", entry.title));
  card.appendChild(el("p", "section-desc", entry.detail));
  card.appendChild(el("div", "help-box", entry.action));
  const btn = el("button", "btn btn-primary", "重新配对");
  btn.addEventListener("click", () => void client.startQrWait(selectedPreset));
  card.appendChild(btn);
  return card;
}

function render() {
  applyTheme();
  renderedPhase = snap.phase;
  appEl.replaceChildren();
  const isConn = snap.phase === "connected";
  const shell = el("div", `app-shell ${isConn ? "is-connected" : ""}`);
  shell.appendChild(renderTopbar());
  const main = el("main", "main");

  if (snap.phase === "idle" || snap.phase === "waiting_qr") main.appendChild(renderUnpaired());
  else if (snap.phase === "host_code_waiting") main.appendChild(renderHostCodeWaiting());
  else if (snap.phase === "joining" || snap.phase === "confirming") {
    main.appendChild(renderJoiningOrConfirming());
  } else if (snap.phase === "connected") {
    main.appendChild(renderConnected());
  } else if (snap.phase === "locked") main.appendChild(renderLocked());
  else if (snap.phase === "frozen") main.appendChild(renderFrozen());
  else if (snap.phase === "expired") main.appendChild(renderTerminal("expired"));
  else if (snap.phase === "ended") main.appendChild(renderTerminal("ended"));
  else main.appendChild(renderError());

  shell.appendChild(main);

  if (shielded && shouldShield(snap.phase)) {
    main.setAttribute("inert", "");
    main.setAttribute("aria-hidden", "true");
    lightboxUrl = null;
    const overlay = el("div", "shield-overlay");
    const box = el("div", "card state-card");
    box.appendChild(el("span", "pill pill-demo", "隐私遮挡已启用"));
    box.appendChild(el("h2", "section-title", "你已离开当前标签页"));
    box.appendChild(
      el(
        "p",
        "section-desc",
        verifyingReturn
          ? "正在向服务器核实会话授权与有效期…"
          : "返回时先隐藏临时内容并核实会话授权。若已超时或锁定，将无法直接恢复查看。",
      ),
    );
    const btn = el("button", "btn btn-primary", verifyingReturn ? "核实中…" : "返回并核实授权");
    btn.disabled = verifyingReturn;
    btn.addEventListener("click", () => {
      verifyingReturn = true;
      render();
      void client.verifyStatusNow().then((ok) => {
        verifyingReturn = false;
        if (ok) {
          shielded = false;
          client.resetIdleClock();
        }
        render();
      });
    });
    box.appendChild(btn);
    overlay.appendChild(box);
    shell.appendChild(overlay);
  }

  if (lightboxUrl) {
    const lb = el("div", "lightbox");
    const img = el("img");
    img.src = lightboxUrl;
    img.alt = "图片放大预览";
    lb.appendChild(img);
    lb.addEventListener("click", () => {
      lightboxUrl = null;
      render();
    });
    shell.appendChild(lb);
  }

  appEl.appendChild(shell);

  if (snap.phase === "connected") {
    updateConnectedHeader();
    populateFullMessageList();
  }
}

// Local countdown ticks + C3 idle protection (never steals focus).
window.setInterval(() => {
  const now = client.nowMs();
  if ((snap.phase === "waiting_qr" || snap.phase === "host_code_waiting") && snap.pairExpiresAt) {
    const sec = Math.max(0, Math.floor((snap.pairExpiresAt - now) / 1000));
    const pill = document.getElementById("pair-countdown");
    if (pill) {
      pill.textContent =
        snap.phase === "host_code_waiting" ? `有效期 ${formatClock(sec)}` : formatClock(sec);
    }
    if (sec === 0 && snap.phase === "waiting_qr") {
      void client.startQrWait(selectedPreset);
    }
  } else if (snap.phase === "frozen" && snap.frozenUntil) {
    const sec = Math.max(0, Math.floor((snap.frozenUntil - now) / 1000));
    const pill = document.getElementById("freeze-countdown");
    if (pill) pill.textContent = `网络波动 · 等待恢复 ${formatClock(sec)}`;
  } else if (snap.phase === "connected" && snap.sessionExpiresAt) {
    const sec = Math.max(0, Math.floor((snap.sessionExpiresAt - now) / 1000));
    const pill = document.getElementById("session-countdown");
    if (pill) pill.textContent = `剩余 ${formatClock(sec)}`;
    if (sec === 0) {
      void client.verifyStatusNow();
      return;
    }
    // P0-1: Always read live elapsed idle time directly from client (never stale snapshot).
    const idleMs = client.getIdleMs();
    if (snap.idleLockMs !== null && idleMs >= snap.idleLockMs) {
      void client.lockSession();
    } else if (!shielded && idleMs >= snap.idleShieldMs) {
      shielded = true;
      lightboxUrl = null;
      window.getSelection()?.removeAllRanges();
      render();
    }
  }
}, 1000);

// Privacy shield on tab switch & bfcache restore.
document.addEventListener("visibilitychange", () => {
  if (document.hidden && shouldShield(snap.phase)) {
    shielded = true;
    lightboxUrl = null;
    window.getSelection()?.removeAllRanges();
    render();
  }
});
window.addEventListener("pageshow", (e) => {
  if (e.persisted && shouldShield(snap.phase)) {
    shielded = true;
    lightboxUrl = null;
    window.getSelection()?.removeAllRanges();
    render();
    void client.verifyStatusNow();
  }
});

render();
void client.startQrWait(selectedPreset);

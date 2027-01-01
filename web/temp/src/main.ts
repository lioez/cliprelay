import "./style.css";
import { ERROR_CATALOG } from "./errors";
import { MAX_PLAINTEXT_BYTES } from "./protocol/v3";

type ThemeMode = "system" | "light" | "dark";
type ViewState =
  | "unpaired"
  | "waiting"
  | "confirm"
  | "connected_empty"
  | "connected_text"
  | "connected_media"
  | "locked"
  | "frozen"
  | "expired"
  | "ended"
  | "error";

const MAX_HISTORY_ITEMS = 20;
const MAX_HISTORY_BYTES = 16 * 1024 * 1024;
const textEncoder = new TextEncoder();

interface DemoMessage {
  id: string;
  from: "peer" | "self";
  senderLabel: string;
  time: string;
  kind: "text" | "image";
  byteSize: number;
  text?: string;
  imageUrl?: string;
  imageName?: string;
  imageMeta?: string;
  objectUrl?: boolean;
}

const DEMO_SAMPLE_PNG_SVG =
  "data:image/svg+xml;charset=utf-8," +
  encodeURIComponent(
    `<svg xmlns="http://www.w3.org/2000/svg" width="640" height="320" viewBox="0 0 640 320">
      <rect width="640" height="320" fill="#eef2f6"/>
      <rect x="28" y="28" width="584" height="264" rx="18" fill="#ffffff" stroke="#d5dde8" stroke-width="2"/>
      <circle cx="96" cy="96" r="24" fill="#2563eb"/>
      <path d="M84 96h24M96 84v24" stroke="#ffffff" stroke-width="4" stroke-linecap="round"/>
      <text x="140" y="92" font-family="sans-serif" font-size="22" font-weight="700" fill="#18181b">ClipRelay 样例图片</text>
      <text x="140" y="120" font-family="sans-serif" font-size="14" fill="#5c5b57">无敏感信息 · 640 × 320 · 仅本地预览</text>
      <rect x="64" y="156" width="512" height="96" rx="12" fill="#f6f4ef" stroke="#e3dfd7"/>
      <text x="88" y="198" font-family="monospace" font-size="18" fill="#047857">验证码样例：0042 8819</text>
      <text x="88" y="226" font-family="sans-serif" font-size="13" fill="#5c5b57">点击可放大查看或保存副本</text>
    </svg>`,
  );

const DEMO_TEXT_MESSAGES: DemoMessage[] = [
  {
    id: "m1",
    from: "peer",
    senderLabel: "vivo X100 Ultra（演示）",
    time: "08:05:12",
    kind: "text",
    byteSize: 4,
    text: "0042",
  },
  {
    id: "m2",
    from: "peer",
    senderLabel: "vivo X100 Ultra（演示）",
    time: "08:06:03",
    kind: "text",
    byteSize: 162,
    text: "今天机房测试链接：\nhttps://clip.example.edu/very/long/path/with/parameters?course=bio2027&section=lab-03&note=demo\n中文与 Emoji：临时互传 🚀，无需安装客户端。",
  },
  {
    id: "m3",
    from: "self",
    senderLabel: "本机浏览器（演示）",
    time: "08:06:48",
    kind: "text",
    byteSize: 98,
    text: "def hello(name: str) -> str:\n    # 保留缩进与换行\n    return f\"你好，{name} (0042)\"",
  },
];

const DEMO_MEDIA_MESSAGES: DemoMessage[] = [
  ...DEMO_TEXT_MESSAGES.slice(0, 1),
  {
    id: "m-img-1",
    from: "peer",
    senderLabel: "vivo X100 Ultra（演示）",
    time: "08:07:20",
    kind: "image",
    byteSize: DEMO_SAMPLE_PNG_SVG.length,
    imageUrl: DEMO_SAMPLE_PNG_SVG,
    imageName: "cliprelay-demo-card.svg",
    imageMeta: "640 × 320 · 本地样例",
  },
];

const STATE_OPTIONS: { id: ViewState; label: string }[] = [
  { id: "unpaired", label: "未连接" },
  { id: "waiting", label: "等待审批" },
  { id: "confirm", label: "安全确认" },
  { id: "connected_empty", label: "已连接·空" },
  { id: "connected_text", label: "已连接·文字" },
  { id: "connected_media", label: "已连接·图文" },
  { id: "locked", label: "已锁定" },
  { id: "frozen", label: "断线冻结" },
  { id: "expired", label: "已到期" },
  { id: "ended", label: "已结束" },
  { id: "error", label: "错误状态" },
];

const appEl = document.getElementById("app") as HTMLDivElement;

let theme: ThemeMode = "system";
let view: ViewState = "unpaired";
let shortCode = "";
let pairCountdown = 120;
let sessionRemainingSec = 29 * 60 + 48;
let freezeRemainingSec = 28;
let errorCode = "code_not_found";
let inputError = "";
let draftText = "";
let isComposing = false;
let shielded = false;
let toastTimer: number | null = null;
const toastNode = document.createElement("div");
toastNode.className = "toast";
toastNode.setAttribute("role", "status");
toastNode.setAttribute("aria-live", "polite");
toastNode.style.display = "none";
document.body.appendChild(toastNode);

let lightboxUrl: string | null = null;
let messages: DemoMessage[] = [];
let messageSeq = 1;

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

// A2 / A6: Toast lives outside #app so appearing and disappearing NEVER
// calls render(), preserving selection, focus, cursor, scroll, and IME state.
function showToast(msg: string) {
  toastNode.textContent = msg;
  toastNode.style.display = "block";
  if (toastTimer !== null) window.clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => {
    toastNode.style.display = "none";
    toastNode.textContent = "";
    toastTimer = null;
  }, 2800);
}

function shouldShieldView(v: ViewState): boolean {
  return (
    v === "confirm" ||
    v === "connected_empty" ||
    v === "connected_text" ||
    v === "connected_media" ||
    messages.length > 0 ||
    draftText.trim().length > 0
  );
}

function totalHistoryBytes(): number {
  let sum = 0;
  for (const m of messages) sum += m.byteSize;
  return sum;
}

function appendMessage(msg: DemoMessage) {
  let evicted = 0;
  const next = [...messages, msg];
  const bytesSum = () => next.reduce((acc, m) => acc + m.byteSize, 0);
  while (next.length > MAX_HISTORY_ITEMS || bytesSum() > MAX_HISTORY_BYTES) {
    const old = next.shift();
    if (!old) break;
    if (old.objectUrl && old.imageUrl) {
      URL.revokeObjectURL(old.imageUrl);
    }
    evicted += 1;
  }
  messages = next;
  if (evicted > 0) {
    showToast(`已达到历史上限（${MAX_HISTORY_ITEMS} 条 / 16 MiB），已自动移除最早的 ${evicted} 条记录`);
  }
}

// A3: Single unified cleanup for end / expiry / revoke / fresh session.
function resetSessionState() {
  revokeObjectUrls(messages);
  messages = [];
  draftText = "";
  shortCode = "";
  inputError = "";
  isComposing = false;
  lightboxUrl = null;
  shielded = false;
  sessionRemainingSec = 29 * 60 + 48;
  window.getSelection()?.removeAllRanges();
}

function formatClock(sec: number): string {
  const clamped = Math.max(0, Math.floor(sec));
  const m = Math.floor(clamped / 60);
  const s = clamped % 60;
  return `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
}

function revokeObjectUrls(list: DemoMessage[]) {
  for (const m of list) {
    if (m.objectUrl && m.imageUrl) {
      URL.revokeObjectURL(m.imageUrl);
    }
  }
}

function setState(next: ViewState) {
  if (next === "expired" || next === "ended" || next === "unpaired") {
    resetSessionState();
  } else if (next === "connected_empty") {
    resetSessionState();
  } else if (next === "connected_text") {
    revokeObjectUrls(messages);
    messages = DEMO_TEXT_MESSAGES.map((m) => ({ ...m }));
    draftText = "";
    lightboxUrl = null;
    shielded = false;
  } else if (next === "connected_media") {
    revokeObjectUrls(messages);
    messages = DEMO_MEDIA_MESSAGES.map((m) => ({ ...m }));
    draftText = "";
    lightboxUrl = null;
    shielded = false;
  } else if (next === "locked") {
    lightboxUrl = null;
    window.getSelection()?.removeAllRanges();
    shielded = false;
  } else {
    shielded = false;
  }
  if (next === "unpaired") pairCountdown = 120;
  if (next === "frozen") freezeRemainingSec = 28;
  inputError = "";
  view = next;
  render();
}

function applyTheme() {
  if (theme === "system") {
    document.documentElement.removeAttribute("data-theme");
  } else {
    document.documentElement.setAttribute("data-theme", theme);
  }
}

function makeBrandIcon(): SVGSVGElement {
  const ns = "http://www.w3.org/2000/svg";
  const svg = document.createElementNS(ns, "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("width", "18");
  svg.setAttribute("height", "18");
  svg.setAttribute("fill", "none");
  svg.setAttribute("stroke", "currentColor");
  svg.setAttribute("stroke-width", "2.2");
  svg.setAttribute("stroke-linecap", "round");
  svg.setAttribute("stroke-linejoin", "round");
  const p = document.createElementNS(ns, "path");
  p.setAttribute("d", "M7 16V8a5 5 0 0 1 10 0v8M4 16h16M9 12h6");
  svg.appendChild(p);
  return svg;
}

function makeDemoQrSvg(): SVGSVGElement {
  const ns = "http://www.w3.org/2000/svg";
  const size = 21;
  const svg = document.createElementNS(ns, "svg");
  svg.setAttribute("viewBox", `0 0 ${size} ${size}`);
  svg.setAttribute("aria-label", "本地演示样例二维码（不可真实扫码）");
  const drawFinder = (ox: number, oy: number) => {
    for (let y = 0; y < 7; y++) {
      for (let x = 0; x < 7; x++) {
        const border = x === 0 || x === 6 || y === 0 || y === 6;
        const inner = x >= 2 && x <= 4 && y >= 2 && y <= 4;
        if (border || inner) {
          const r = document.createElementNS(ns, "rect");
          r.setAttribute("x", String(ox + x));
          r.setAttribute("y", String(oy + y));
          r.setAttribute("width", "1");
          r.setAttribute("height", "1");
          r.setAttribute("fill", "#18181b");
          svg.appendChild(r);
        }
      }
    }
  };
  drawFinder(0, 0);
  drawFinder(size - 7, 0);
  drawFinder(0, size - 7);
  // Deterministic decorative pattern explicitly non-scannable as a real credential.
  for (let y = 8; y < size - 1; y++) {
    for (let x = 8; x < size - 1; x++) {
      if ((x * 7 + y * 13 + pairCountdown) % 3 === 0) {
        const r = document.createElementNS(ns, "rect");
        r.setAttribute("x", String(x));
        r.setAttribute("y", String(y));
        r.setAttribute("width", "1");
        r.setAttribute("height", "1");
        r.setAttribute("fill", "#18181b");
        svg.appendChild(r);
      }
    }
  }
  return svg;
}

function nowTimeString(): string {
  const d = new Date();
  return [d.getHours(), d.getMinutes(), d.getSeconds()]
    .map((n) => String(n).padStart(2, "0"))
    .join(":");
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

function sendDraft() {
  const trimmed = draftText;
  if (!trimmed.trim()) {
    inputError = "请输入要发送的文字，或粘贴/拖入图片。";
    render();
    return;
  }
  const bytes = textEncoder.encode(trimmed).length;
  if (bytes > MAX_PLAINTEXT_BYTES) {
    inputError = `文字超过 2 MiB 上限（当前 ${(bytes / 1024 / 1024).toFixed(2)} MiB），已拒绝发送且未截断。`;
    render();
    return;
  }
  inputError = "";
  appendMessage({
    id: `local-${messageSeq++}`,
    from: "self",
    senderLabel: "本机浏览器（演示）",
    time: nowTimeString(),
    kind: "text",
    byteSize: bytes,
    text: trimmed,
  });
  draftText = "";
  render();
  showToast("已在本地演示列表中添加（未向服务器发送）");
}

function acceptImageFile(file: File) {
  const allowed = ["image/png", "image/jpeg", "image/webp"];
  if (!allowed.includes(file.type)) {
    inputError = `不支持的图片格式（${file.type || "未知"}），请选择 PNG、JPEG 或 WebP。`;
    render();
    return;
  }
  if (file.size > MAX_PLAINTEXT_BYTES) {
    inputError = `图片超过 2 MiB 上限（当前 ${(file.size / 1024 / 1024).toFixed(2)} MiB），已拒绝添加。`;
    render();
    return;
  }
  inputError = "";
  const url = URL.createObjectURL(file);
  appendMessage({
    id: `local-img-${messageSeq++}`,
    from: "self",
    senderLabel: "本机浏览器（演示）",
    time: nowTimeString(),
    kind: "image",
    byteSize: file.size,
    imageUrl: url,
    imageName: file.name || "pasted-image.png",
    imageMeta: `${(file.size / 1024).toFixed(1)} KiB · 本地预览`,
    objectUrl: true,
  });
  render();
  showToast("已添加本地图片预览（未上传到服务器）");
}

function renderTopbar(): HTMLElement {
  const header = el("header", "topbar");
  const inner = el("div", "topbar-inner");
  const brand = el("div", "brand");
  const mark = el("div", "brand-mark");
  mark.appendChild(makeBrandIcon());
  const textWrap = el("div");
  textWrap.appendChild(el("div", "brand-title", "剪贴桥 ClipRelay"));
  textWrap.appendChild(el("div", "brand-sub", "临时互传 · 免安装网页版"));
  brand.append(mark, textWrap);

  const right = el("div", "topbar-right");
  right.appendChild(el("span", "pill pill-demo", "本地演示 · 非真实连接"));
  right.appendChild(el("span", "pill mono", window.location.origin));
  const themeSel = el("select", "theme-select");
  themeSel.setAttribute("aria-label", "界面主题");
  for (const [val, label] of [
    ["system", "跟随系统"],
    ["light", "浅色"],
    ["dark", "深色"],
  ]) {
    const opt = el("option", undefined, label);
    opt.value = val;
    if (theme === val) opt.selected = true;
    themeSel.appendChild(opt);
  }
  themeSel.addEventListener("change", () => {
    theme = themeSel.value as ThemeMode;
    applyTheme();
  });
  right.appendChild(themeSel);

  inner.append(brand, right);
  header.appendChild(inner);
  return header;
}

function renderUnpaired(): HTMLElement {
  const grid = el("div", "pair-grid");

  const qrCard = el("section", "card qr-panel");
  qrCard.appendChild(el("h1", "section-title", "手机扫码，快速建立临时连接"));
  qrCard.appendChild(
    el("p", "section-desc", "打开手机版剪贴桥扫一扫，核对服务器与时间后即可手动互传文字和图片。"),
  );
  const qrBox = el("div", "qr-box");
  qrBox.appendChild(makeDemoQrSvg());
  qrCard.appendChild(qrBox);
  qrCard.appendChild(
    el("span", "pill pill-demo", "样例二维码 · 仅供界面预览，不可真实扫码"),
  );
  const qrRow = el("div", "row");
  const countdownPill = el("span", "pill mono", `刷新倒计时 ${formatClock(pairCountdown)}`);
  countdownPill.id = "pair-countdown";
  qrRow.appendChild(countdownPill);
  const refreshBtn = el("button", "btn btn-sm", "手动刷新");
  refreshBtn.addEventListener("click", () => {
    pairCountdown = 120;
    showToast("已刷新本地样例码");
  });
  qrRow.appendChild(refreshBtn);
  qrCard.appendChild(qrRow);

  const codeCard = el("section", "card code-panel");
  const top = el("div");
  top.style.display = "flex";
  top.style.flexDirection = "column";
  top.style.gap = "12px";
  top.appendChild(el("h2", "section-title", "没有摄像头？输入六位连接码"));
  top.appendChild(
    el("p", "section-desc", "在手机上点击「发起临时连接」后，把 6 位数字填到下方即可申请加入。"),
  );
  const input = el("input", "code-input");
  input.type = "text";
  input.inputMode = "numeric";
  input.maxLength = 6;
  input.placeholder = "000000";
  input.value = shortCode;
  input.setAttribute("aria-label", "六位连接码");
  input.addEventListener("input", () => {
    shortCode = input.value.replace(/\D/g, "").slice(0, 6);
    input.value = shortCode;
    inputError = "";
  });
  input.addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      connectBtn.click();
    }
  });
  top.appendChild(input);
  if (inputError) {
    top.appendChild(el("div", "error-banner", inputError));
  }
  const connectBtn = el("button", "btn btn-primary", "申请连接（演示）");
  connectBtn.addEventListener("click", () => {
    if (shortCode.length !== 6) {
      inputError = "请输入完整的 6 位数字连接码（保留前导零）。";
      render();
      return;
    }
    setState("waiting");
  });
  top.appendChild(connectBtn);

  const help = el(
    "div",
    "help-box",
    "公共电脑提示：临时网页仅本次会话有效，不会保存长期凭据，不会后台读取系统剪贴板。下课或离开前请点「结束并清空」。",
  );
  codeCard.append(top, help);

  grid.append(qrCard, codeCard);
  return grid;
}

function renderWaiting(): HTMLElement {
  const card = el("section", "card state-card");
  card.appendChild(el("span", "pill pill-demo", "等待房主批准（演示）"));
  card.appendChild(el("h1", "section-title", "已提交连接申请，请在手机上确认"));
  card.appendChild(
    el("p", "section-desc", "六位连接码仅用于定位申请。房主确认最终时长并批准后，才会进入安全核对步骤。"),
  );
  const kv = el("div", "kv-list");
  for (const [k, v] of [
    ["服务器来源", window.location.origin],
    ["连接码（仅演示）", shortCode || "004281"],
    ["申请状态", "等待手机确认"],
  ]) {
    kv.append(el("div", "kv-key", k), el("div", "kv-val mono", v));
  }
  card.appendChild(kv);
  const row = el("div", "row");
  const nextBtn = el("button", "btn btn-primary", "预览「安全确认」");
  nextBtn.addEventListener("click", () => setState("confirm"));
  const cancelBtn = el("button", "btn", "取消申请");
  cancelBtn.addEventListener("click", () => setState("unpaired"));
  row.append(cancelBtn, nextBtn);
  card.appendChild(row);
  return card;
}

function renderConfirm(): HTMLElement {
  const card = el("section", "card state-card");
  card.appendChild(el("span", "pill pill-ok", "参数已收到 · 待核对"));
  card.appendChild(el("h1", "section-title", "请核对两端显示的 4 位确认码"));
  card.appendChild(
    el("p", "section-desc", "只有最终预设与到期时间确定后才计算核对码。确认一致后再开始收发内容。"),
  );
  card.appendChild(el("div", "sas-box", "4829"));
  const kv = el("div", "kv-list");
  for (const [k, v] of [
    ["对端设备", "vivo X100 Ultra（演示）"],
    ["使用预设", "上课使用"],
    ["正式截止时间", "今日 09:30（绝对到期）"],
    ["确认期限", "60 秒内完成"],
  ]) {
    kv.append(el("div", "kv-key", k), el("div", "kv-val", v));
  }
  card.appendChild(kv);
  const row = el("div", "row");
  const rejectBtn = el("button", "btn btn-danger", "不一致，取消连接");
  rejectBtn.addEventListener("click", () => setState("unpaired"));
  const okBtn = el("button", "btn btn-primary", "确认一致并进入（演示）");
  okBtn.addEventListener("click", () => setState("connected_text"));
  row.append(rejectBtn, okBtn);
  card.appendChild(row);
  return card;
}

function renderSessionHeader(statusLabel: string, pillClass: string): HTMLElement {
  const bar = el("div", "session-header");
  const left = el("div", "row");
  left.appendChild(el("span", `pill ${pillClass}`, statusLabel));
  left.appendChild(el("strong", undefined, "vivo X100 Ultra（演示）"));
  const remPill = el("span", "pill mono", `剩余 ${formatClock(sessionRemainingSec)}`);
  remPill.id = "session-countdown";
  left.appendChild(remPill);
  const histPill = el(
    "span",
    "pill mono",
    `${messages.length}/${MAX_HISTORY_ITEMS} 条 · ${(totalHistoryBytes() / 1024).toFixed(1)} KiB`,
  );
  left.appendChild(histPill);
  const right = el("div", "row");
  const clearBtn = el("button", "btn btn-sm", "清空记录");
  clearBtn.addEventListener("click", () => {
    revokeObjectUrls(messages);
    messages = [];
    window.getSelection()?.removeAllRanges();
    render();
    showToast("已清空本机消息记录（会话仍保持连接）");
  });
  const lockBtn = el("button", "btn btn-sm", "锁定会话");
  lockBtn.addEventListener("click", () => setState("locked"));
  const endBtn = el("button", "btn btn-danger btn-sm", "结束并清空");
  endBtn.addEventListener("click", () => setState("ended"));
  right.append(clearBtn, lockBtn, endBtn);
  bar.append(left, right);
  return bar;
}

function renderMessageCard(m: DemoMessage): HTMLElement {
  const card = el("article", `msg-card ${m.from === "self" ? "from-self" : "from-peer"}`);
  const meta = el("div", "msg-meta");
  const left = el("span", undefined, `${m.senderLabel} · ${m.time}`);
  const actions = el("div", "row");
  if (m.kind === "text" && m.text !== undefined) {
    const contentNode = el("pre", "msg-text", m.text);
    const copyBtn = el("button", "btn btn-primary btn-sm", "复制");
    copyBtn.addEventListener("click", () => void copyText(m.text!));
    const selBtn = el("button", "btn btn-sm", "选中全文");
    selBtn.addEventListener("click", () => selectElementText(contentNode));
    const delBtn = el("button", "btn btn-sm", "移除");
    delBtn.addEventListener("click", () => {
      messages = messages.filter((x) => x.id !== m.id);
      render();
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
      render();
    });
    actions.append(saveLink, delBtn);
    meta.append(left, actions);
    wrap.append(img, el("span", "brand-sub", m.imageMeta || "点击图片放大查看"));
    card.append(meta, wrap);
  }
  return card;
}

function renderConnected(): HTMLElement {
  const frag = document.createElement("div");
  frag.appendChild(renderSessionHeader("已连接（演示）", "pill-ok"));

  const list = el("div", "msg-list");
  if (messages.length === 0) {
    const empty = el("div", "card state-card");
    empty.style.maxWidth = "100%";
    empty.style.margin = "0";
    empty.appendChild(el("div", "section-title", "会话已就绪，等待手动收发"));
    empty.appendChild(
      el("p", "section-desc", "复制后的卡片不会自动删除，可在会话有效期内反复复制。"),
    );
    list.appendChild(empty);
  } else {
    for (const m of messages) {
      list.appendChild(renderMessageCard(m));
    }
  }
  frag.appendChild(list);

  const composer = el("section", "composer");
  const textarea = el("textarea");
  textarea.placeholder = "输入文字，或直接 Ctrl/⌘+V 粘贴文字与截图（支持拖入 PNG/JPEG/WebP，单条上限 2 MiB）";
  textarea.value = draftText;
  textarea.addEventListener("input", () => {
    draftText = textarea.value;
    if (inputError) {
      inputError = "";
      render();
    }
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
      sendDraft();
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
          acceptImageFile(file);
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
    if (file) acceptImageFile(file);
  });

  if (inputError) {
    composer.appendChild(el("div", "error-banner", inputError));
  }
  const controls = el("div", "row-between");
  const leftCtrl = el("div", "row");
  const fileInput = el("input", "sr-only");
  fileInput.type = "file";
  fileInput.accept = "image/png,image/jpeg,image/webp";
  fileInput.addEventListener("change", () => {
    const file = fileInput.files?.[0];
    if (file) acceptImageFile(file);
    fileInput.value = "";
  });
  const pickBtn = el("button", "btn btn-sm", "选择图片");
  pickBtn.addEventListener("click", () => fileInput.click());
  leftCtrl.append(fileInput, pickBtn, el("span", "brand-sub", "Ctrl/⌘+Enter 发送 · 中文组词不会误发"));
  const sendBtn = el("button", "btn btn-primary", "发送（本地演示）");
  sendBtn.addEventListener("click", sendDraft);
  controls.append(leftCtrl, sendBtn);
  composer.append(textarea, controls);
  frag.appendChild(composer);
  return frag;
}

function renderLocked(): HTMLElement {
  const card = el("section", "card state-card");
  card.appendChild(el("span", "pill pill-danger", "会话已锁定"));
  card.appendChild(el("h1", "section-title", "内容已隐藏，等待房主解锁"));
  card.appendChild(
    el("p", "section-desc", "锁定状态下原文已从当前页面移除，无法查看、选择、复制或继续收发。"),
  );
  const row = el("div", "row");
  const unlockBtn = el("button", "btn btn-primary", "模拟房主解锁");
  unlockBtn.addEventListener("click", () => setState("connected_text"));
  const endBtn = el("button", "btn btn-danger", "结束并清空");
  endBtn.addEventListener("click", () => setState("ended"));
  row.append(endBtn, unlockBtn);
  card.appendChild(row);
  return card;
}

function renderFrozen(): HTMLElement {
  const card = el("section", "card state-card");
  const freezePill = el("span", "pill pill-demo", `网络波动 · 等待恢复 ${formatClock(freezeRemainingSec)}`);
  freezePill.id = "freeze-countdown";
  card.appendChild(freezePill);
  card.appendChild(el("h1", "section-title", "连接暂时中断，已暂停收发"));
  card.appendChild(
    el("p", "section-desc", "宽限期内最多等待 30 秒，不延长到期时间，也不会自动补发离线内容。"),
  );
  const row = el("div", "row");
  const resumeBtn = el("button", "btn btn-primary", "模拟恢复连接");
  resumeBtn.addEventListener("click", () => setState("connected_text"));
  const endBtn = el("button", "btn btn-danger", "立即结束");
  endBtn.addEventListener("click", () => setState("ended"));
  row.append(endBtn, resumeBtn);
  card.appendChild(row);
  return card;
}

function renderTerminal(kind: "expired" | "ended"): HTMLElement {
  const card = el("section", "card state-card");
  card.appendChild(el("span", "pill pill-danger", kind === "expired" ? "会话已到期" : "会话已结束"));
  card.appendChild(
    el(
      "h1",
      "section-title",
      kind === "expired" ? "已到达截止时间，临时会话已销毁" : "已结束并清空本机临时记录",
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
  btn.addEventListener("click", () => setState("unpaired"));
  card.appendChild(btn);
  return card;
}

function renderError(): HTMLElement {
  const entry = ERROR_CATALOG[errorCode] ?? ERROR_CATALOG.network_error;
  const card = el("section", "card state-card");
  card.appendChild(el("span", "pill pill-danger", `错误 · ${entry.code}`));
  card.appendChild(el("h1", "section-title", entry.title));
  card.appendChild(el("p", "section-desc", entry.detail));
  card.appendChild(el("div", "help-box", entry.action));
  const sel = el("select", "theme-select");
  sel.setAttribute("aria-label", "切换错误样例");
  for (const k of Object.keys(ERROR_CATALOG)) {
    const opt = el("option", undefined, `${ERROR_CATALOG[k].title} (${k})`);
    opt.value = k;
    if (k === errorCode) opt.selected = true;
    sel.appendChild(opt);
  }
  sel.addEventListener("change", () => {
    errorCode = sel.value;
    render();
  });
  const row = el("div", "row");
  const backBtn = el("button", "btn btn-primary", "返回配对页");
  backBtn.addEventListener("click", () => setState("unpaired"));
  row.append(sel, backBtn);
  card.appendChild(row);
  return card;
}

function renderDemoDock(): HTMLElement {
  const dock = el("nav", "demo-dock");
  dock.setAttribute("aria-label", "本地状态预览切换");
  const inner = el("div", "demo-dock-inner");
  inner.appendChild(el("span", "brand-sub demo-dock-label", "预览状态："));
  for (const opt of STATE_OPTIONS) {
    const chip = el("button", `demo-chip ${view === opt.id ? "active" : ""}`, opt.label);
    chip.addEventListener("click", () => setState(opt.id));
    inner.appendChild(chip);
  }
  dock.appendChild(inner);
  return dock;
}

function render() {
  applyTheme();
  appEl.replaceChildren();
  const shell = el("div", "app-shell");
  shell.appendChild(renderTopbar());
  const main = el("main", "main");
  if (view === "unpaired") main.appendChild(renderUnpaired());
  else if (view === "waiting") main.appendChild(renderWaiting());
  else if (view === "confirm") main.appendChild(renderConfirm());
  else if (
    view === "connected_empty" ||
    view === "connected_text" ||
    view === "connected_media"
  ) {
    main.appendChild(renderConnected());
  } else if (view === "locked") main.appendChild(renderLocked());
  else if (view === "frozen") main.appendChild(renderFrozen());
  else if (view === "expired") main.appendChild(renderTerminal("expired"));
  else if (view === "ended") main.appendChild(renderTerminal("ended"));
  else main.appendChild(renderError());

  shell.append(main, renderDemoDock());

  if (shielded && shouldShieldView(view)) {
    main.setAttribute("inert", "");
    main.setAttribute("aria-hidden", "true");
    lightboxUrl = null;
    const overlay = el("div", "shield-overlay");
    const box = el("div", "card state-card");
    box.appendChild(el("span", "pill pill-demo", "隐私遮挡已启用"));
    box.appendChild(el("h2", "section-title", "你已离开当前标签页"));
    box.appendChild(
      el("p", "section-desc", "返回时先隐藏临时内容并核实会话授权，确认安全后再继续查看。"),
    );
    const btn = el("button", "btn btn-primary", "返回并核实授权");
    btn.addEventListener("click", () => {
      shielded = false;
      render();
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
}

// Local countdown ticks (demo clock only): update only the countdown pill
// text in-place so typing in the 6-digit input or composer never loses focus.
window.setInterval(() => {
  if (view === "unpaired" && pairCountdown > 0) {
    pairCountdown -= 1;
    if (pairCountdown === 0) {
      pairCountdown = 120;
      render();
      return;
    }
    const pill = document.getElementById("pair-countdown");
    if (pill) pill.textContent = `刷新倒计时 ${formatClock(pairCountdown)}`;
  } else if (view === "frozen" && freezeRemainingSec > 0) {
    freezeRemainingSec -= 1;
    if (freezeRemainingSec === 0) {
      setState("ended");
      return;
    }
    const pill = document.getElementById("freeze-countdown");
    if (pill) pill.textContent = `网络波动 · 等待恢复 ${formatClock(freezeRemainingSec)}`;
  } else if (
    (view === "connected_empty" ||
      view === "connected_text" ||
      view === "connected_media") &&
    sessionRemainingSec > 0
  ) {
    sessionRemainingSec -= 1;
    const pill = document.getElementById("session-countdown");
    if (pill) pill.textContent = `剩余 ${formatClock(sessionRemainingSec)}`;
  }
}, 1000);

// Tab-blur privacy shield & bfcache check (A4: covers all sensitive states).
document.addEventListener("visibilitychange", () => {
  if (document.hidden && shouldShieldView(view)) {
    shielded = true;
    lightboxUrl = null;
    window.getSelection()?.removeAllRanges();
    render();
  }
});
window.addEventListener("pageshow", (e) => {
  if (e.persisted && shouldShieldView(view)) {
    shielded = true;
    lightboxUrl = null;
    window.getSelection()?.removeAllRanges();
    render();
  }
});

// Expose a tiny read-only hook for local automated screenshot QA.
(window as unknown as { __cliprelayPreview?: { setState: (s: ViewState) => void; setTheme: (t: ThemeMode) => void } }).__cliprelayPreview = {
  setState,
  setTheme: (t: ThemeMode) => {
    theme = t;
    render();
  },
};

render();

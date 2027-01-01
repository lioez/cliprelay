export interface ErrorEntry {
  code: string;
  title: string;
  detail: string;
  action: string;
}

export const ERROR_CATALOG: Record<string, ErrorEntry> = {
  temp_disabled: {
    code: "temp_disabled",
    title: "当前中转未开启临时互传",
    detail: "服务器管理员尚未启用临时会话服务（CLIPRELAY_TEMP_MODE=off）。",
    action: "请联系管理员开启，或改用已启用临时互传的自建地址。",
  },
  pair_expired: {
    code: "pair_expired",
    title: "二维码或连接码已过期",
    detail: "配对申请已超过有效时间，不能继续使用。",
    action: "请刷新生成新的二维码，或请房主重新发起六位连接码。",
  },
  code_not_found: {
    code: "code_not_found",
    title: "六位连接码错误或已失效",
    detail: "在当前服务器上没有找到匹配的待连接申请。",
    action: "请核对前导零与每位数字，或确认手机与电脑打开的是同一服务器。",
  },
  pair_cancelled: {
    code: "pair_cancelled",
    title: "房主拒绝或取消了连接",
    detail: "对方未批准本次配对请求。",
    action: "如需继续使用，请重新申请连接。",
  },
  confirm_timeout: {
    code: "confirm_timeout",
    title: "配对确认失败或已超时",
    detail: "双端未在 60 秒内完成安全核对与密钥确认。",
    action: "请重新配对，确保两台设备网络畅通并核对相同的 4 位确认码。",
  },
  session_capacity_reached: {
    code: "session_capacity_reached",
    title: "当前服务器容量已满",
    detail: "同时在线的临时会话数量已达上限。",
    action: "请稍后再试，或结束不再使用的旧会话。",
  },
  rate_limited: {
    code: "rate_limited",
    title: "操作过于频繁",
    detail: "短时间内请求或输错连接码次数过多，已暂时限流保护。",
    action: "请等待 30 秒后再试。",
  },
  origin_rejected: {
    code: "origin_rejected",
    title: "来源地址不匹配",
    detail: "当前网页来源与服务器允许的地址不一致，已拒绝连接。",
    action: "请直接从目标剪贴桥服务器的 /t 地址打开本页面。",
  },
  clipboard_denied: {
    code: "clipboard_denied",
    title: "无法自动写入系统剪贴板",
    detail: "浏览器拒绝了剪贴板权限，或当前处于非安全上下文。",
    action: "请点击「选中全文」或直接拖选原文，再按 Ctrl+C / ⌘C 手动复制。",
  },
  network_error: {
    code: "network_error",
    title: "网络连接失败",
    detail: "暂时无法连接到当前剪贴桥服务器。",
    action: "请检查校园网/Wi-Fi 连接与防火墙策略，然后重试。",
  },
};

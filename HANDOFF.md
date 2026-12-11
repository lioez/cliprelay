# HANDOFF — 多工具接力状态单

> **维护规则**：每次切换工具（DSh / Codex / Antigravity）前**覆盖更新**本文件，总长度保持在 **50 行以内**。只写当前有效状态，不写历史流水账。

- **最后更新**：2026-12-12
- **更新工具**：Antigravity
- **基线提交**：`v0.2.3` 发布态 (`main`)

## 1. 当前目标与状态

- **阶段**：`v0.2.3` 已完成全端验证、本机 Mac/vivo 真机验收、敏感信息扫描、代码提交与 GitHub Release 发布。

## 2. 最近改动（v0.2.3）

- **macOS 独立一体化客户端**：`build-app.sh` 将 Rust `cliprelay` 内核打包进 `剪贴桥.app/Contents/MacOS/cliprelay`；新增 `127.0.0.1` HTTP 直连（消除菜单卡顿）、原生 4 标签 SwiftUI 主面板（概览 / 房间与内嵌高清二维码 / 设置 / 故障日志）及 Clash 式「轻量模式」（退出 UI 释放内存，仅留 Rust 后台内核静默同步，支持关窗后定时自动进入）。
- **Android 体验与图片管线**：竖屏扫码（覆盖 ZXing `CaptureActivity` 为 `portrait`）；扫码加入可自定义设备名；无障碍新增 Toast（排除普通通知）与系统剪贴板提示窗触发；接入系统分享菜单（`Theme.NoDisplay` 无小窗，`ACTION_SEND` `image/*` + `text/plain`）；复制与分享统一走 `ImageDecoder`（自动纠 EXIF 方向，支持最大 512 MiB 原图）+ 智能 WebP 无损/近无损（q=92）压缩。
- **桌面 CLI & 协议**：`docs/protocol.md` 扩展支持 `image/webp` 与 `image/jpeg`；CLI 补齐终端字符二维码（`room invite` / `room create --invite`）、交互单行回车加入、按设备名/前缀踢人；桌面端发送大图支持 PNG → 无损 WebP → JPEG q=92/86 → 等比缩放；macOS 写入剪贴板直写 `NSPasteboardTypePNG`。

## 3. 验证状态

- **已通过**：`make verify` 全绿（Rust 35 tests + clippy、macOS Swift 41 tests、Android 单测）；`scripts/e2e_managed_rooms.py` 通过；vivo 真机已验收小黑盒复制触发、相册 100 MB 大图无小窗分享与竖屏扫码；Mac 已验收独立 App、WebP/PNG 接收与对称压缩。
- **待办**：M3 Windows 托盘与安装包、M4 文件同步尚未开始；脱离 USB 长待机保活与整机重启待长测。

## 4. 不要碰 / 已踩坑红线

- 电脑端主流程是「创建房间 + 展示二维码给手机扫」，不放电脑端扫码识图入口。
- `apps/macos` 只走 `127.0.0.1` 控制面或内置 CLI（邀请走 stdin），严禁直接读取 `~/.config/cliprelay/env` 密钥文件。
- 公开仓库严禁写入个人域名、IP、凭据或本机路径（部署细节放 gitignore 的 `AGENTS.local.md`）。

## 5. 下一步建议

1. 如需开启新里程碑（Windows 托盘或文件同步），先核对 `docs/decisions.md` 与 `docs/protocol.md`。

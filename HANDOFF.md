# HANDOFF — 多工具接力状态单

> **维护规则**：每次切换工具（DSh / Codex / Antigravity）前**覆盖更新**本文件，总长度保持在 **50 行以内**。只写当前有效状态，不写历史流水账。

- **最后更新**：2026-12-12
- **更新工具**：Antigravity
- **基线提交**：`v0.2.5` 发布态 (`main`)

## 1. 当前目标与状态

- **阶段**：`v0.2.5` 已修复 Android 首次启动静默拦截、无障碍免悬浮窗后台抢读、长待机半开连接待发补发、日志复制抑制，并升级 CameraX + `zxing-cpp` 自动变焦高灵敏扫码，完成 vivo X100 Ultra 真机实测与双渠道发布。

## 2. 最近改动（v0.2.5）

- **后台同步与长待机恢复**：`OverlayReader.kt` 在无障碍已连接时优先用 `TYPE_ACCESSIBILITY_OVERLAY` 抢焦点读取（无需单独开 `SYSTEM_ALERT_WINDOW`）；`RelayService.kt` + `RelayClient.kt` 新增离线待发最新值缓存（含半开连接 8s 内断线回收补发）、`NetworkCallback` 及长熄屏唤醒主动重连；`ClipboardWatcher.kt` 自动守护恢复 `logcat` 订阅。
- **启动引导与日志复制**：未开无障碍且无通知权限时点击「启动服务」主动申请通知权限或提供无通知启动选项；日志页「复制全部」取消回声抑制并立即触发同步。
- **高灵敏扫码（`QrScannerActivity.kt`）**：升级为 `CameraX`（1080p 全画面）+ `zxing-cpp` C++ 解码（支持暗色反色码、远距离局部定位自动拉近、1x/2x/3x 与双指/双击变焦、点按对焦、手电筒、相册识图）。

## 3. 验证状态

- **已通过**：`make verify` 全绿；vivo X100 Ultra (`V2366HA`) 真机验证覆盖安装、无 `SYSTEM_ALERT_WINDOW` 下无障碍后台复制同步、日志复制同步与新扫码器启动识别。
- **待办**：M3 Windows 托盘与安装包、M4 文件同步尚未开始。

## 4. 不要碰 / 已踩坑红线

- 电脑端主流程是「创建房间 + 展示二维码给手机扫」，不放电脑端扫码识图入口。
- `apps/macos` 只走 `127.0.0.1` 控制面或内置 CLI（邀请走 stdin），严禁直接读取 `~/.config/cliprelay/env` 密钥文件。
- 公开仓库允许写入公开下载站 `https://apps.lioez.top`，仍严禁写入私人中转域名、IP、凭据或本机路径（部署细节放 gitignore 的 `AGENTS.local.md`）。

## 5. 下一步建议

1. 如需开启新里程碑（Windows 托盘或文件同步），先核对 `docs/decisions.md` 与 `docs/protocol.md`。

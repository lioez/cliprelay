# HANDOFF — 多工具接力状态单

> **维护规则**：每次切换工具（DSh / Codex / Antigravity）前**覆盖更新**本文件，总长度保持在 **50 行以内**。只写当前有效状态，不写历史流水账。

- **最后更新**：2026-12-12
- **更新工具**：Antigravity
- **基线提交**：`0.2.2` 发布态 (`main`)

## 1. 当前目标与状态

- **阶段**：`v0.2.2`（房间管理 + 相机权限提示 + 全端持久化故障日志与房间内互查）已完成提交、本机 macOS 升级、线上中转升级、跨设备故障日志验证与 GitHub Release 发布。

## 2. 最近改动

- **房间管理（v2）**：`crates/server/src/managed.rs`、`crates/cli/src/managed.rs`、`android/.../ManagedRooms.kt`、`scripts/e2e_managed_rooms.py`、`MainActivity.kt`、`MenuController.swift`、`docs/protocol.md`、`docs/decisions.md`、`docs/deploy.md`。
- **持久化故障日志与跨端互查（0.2.2）**：`crates/diagnostics/`、`crates/server/src/diagnostics.rs`、`crates/cli/src/diagnostics.rs`、`android/.../FaultJournal.kt`、`apps/macos/.../AppLog.swift`、`MenuController.swift`、`MainActivity.kt`。

## 3. 验证状态

- **已通过**：
  - `make verify` 全绿（Rust fmt/clippy + 29 tests、macOS Swift 34 tests、Android `:app:testDebugUnitTest`）。
  - `scripts/e2e_managed_rooms.py`、`scripts/e2e_ws.py --oversize` 通过。
  - **本机 Mac + 线上中转 + vivo 真机（均 0.2.2）**：vivo 本地故障日志 `am force-stop` 重开后保留；两端均已自动上报故障日志到线上中转，`cliprelay diagnostics --remote` 已拉取到 `android` 与 `desktop` 双方记录。
- **未验证 / 待办**：
  - 第二台 Android 设备扫码入房、脱离 USB 长待机保活与整机重启待实测。
  - M3 Windows 托盘与安装包、M4 文件同步尚未开始。

## 4. 不要碰 / 已踩坑红线

- 故障日志只记固定故障码/版本/HTTP 状态，绝不落盘剪贴板明文、凭据或原始异常文本。
- 磁贴长按走声明式 `QS_TILE_PREFERENCES`，透明取焦点页读完即关（≤400ms）；剪贴板密文只留内存不落盘。
- 公开仓库严禁写入个人域名、IP、凭据或本机路径（部署细节放 gitignore 的 `AGENTS.local.md`）。

## 5. 下一步建议

1. 在第二台 Android 设备上验证扫码加入新版房间与跨端故障日志查看。
2. 如需开启新功能（M3 Windows 托盘或 M4 文件同步），先核对 `docs/decisions.md` 与 `docs/protocol.md`。

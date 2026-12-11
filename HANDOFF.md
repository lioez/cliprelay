# HANDOFF — 多工具接力状态单

> **维护规则**：每次切换工具（DSh / Codex / Antigravity）前**覆盖更新**本文件，总长度保持在 **50 行以内**。只写当前有效状态，不写历史流水账。

- **最后更新**：2026-12-12
- **更新工具**：Antigravity（接力 Codex 完成 0.2.2 验收）
- **基线提交**：`f3475d2` (`main`)

## 1. 当前目标与状态

- **阶段**：`0.2.2`（房间管理 + 相机权限提示 + 全端持久化故障日志与房间内互查）代码完成，单测、集成测试与 vivo 真机故障日志持久化验收均通过；**尚未 commit，尚未升级线上公网中转与本机 Mac 已安装的 CLI/菜单栏，尚未发布 Release**。

## 2. 当前未提交改动（请勿误回滚）

- **房间管理（v2）**：`crates/server/src/managed.rs`、`crates/cli/src/managed.rs`、`android/.../ManagedRooms.kt`、`scripts/e2e_managed_rooms.py`、`MainActivity.kt`、`MenuController.swift`、`docs/protocol.md`、`docs/decisions.md`、`docs/deploy.md`。
- **持久化故障日志与跨端互查（0.2.2）**：`crates/diagnostics/`、`crates/server/src/diagnostics.rs`、`crates/cli/src/diagnostics.rs`、`android/.../FaultJournal.kt`、`apps/macos/.../AppLog.swift`、`MenuController.swift`、`MainActivity.kt`（版本已升至 `0.2.2` / Android `versionCode=10`）。

## 3. 验证状态

- **已通过**：
  - `make verify` 全绿（Rust fmt/clippy + 29 tests、macOS Swift 34 tests、Android `:app:testDebugUnitTest`）。
  - `python3 scripts/e2e_managed_rooms.py` 通过（含 `/v2/diagnostics` 跨设备上报、房间隔离、敏感字段脱敏、重启持久化、踢出撤销访问）。
  - `python3 scripts/e2e_ws.py --oversize` 与 `cliprelay diagnostics` 本机 CLI 落盘读取通过。
  - **vivo 真机（0.2.2）**：触发 `camera_permission_denied` → 在「设置 → 故障日志 → 本机」可见 → `am force-stop` 强杀进程重开后仍保留；「当前房间」在旧中转下优雅提示升级；服务已恢复「已连接」。
- **未验证 / 待办**：
  - 线上公网中转尚未升级至 0.2.2（需配置 `CLIPRELAY_ROOM_STATE` 与 `CLIPRELAY_DIAGNOSTICS_DIR`），因此尚未在公网中转实测手机 ↔ Mac 跨端上传并拉取房间故障日志。
  - 本机 Mac 已安装的 `~/.local/bin/cliprelay`（仍为 0.1.0）与菜单栏 `.app` 尚未重装到 0.2.2。
  - 第二台 Android 设备扫码入房、脱离 USB 长待机保活与整机重启待实测。

## 4. 不要碰 / 已踩坑红线

- 严禁回滚当前 0.2.0~0.2.2 未提交改动；日志只记固定故障码/版本/HTTP 状态，绝不落盘剪贴板明文、凭据或原始异常文本。
- 磁贴长按走声明式 `QS_TILE_PREFERENCES`，透明取焦点页读完即关（≤400ms）；剪贴板密文只留内存不落盘。

## 5. 下一步建议

1. 先将当前 0.2.2 改动做一次 git commit 检查点。
2. 按需决定下一步：① 升级本机 Mac CLI/菜单栏 + 升级公网中转并实测跨端房间故障日志互查，或 ② 打 `v0.2.2` 发布包。

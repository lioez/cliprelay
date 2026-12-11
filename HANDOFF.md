# HANDOFF — 多工具接力状态单

> **维护规则**：每次切换工具（DSh / Codex / Antigravity）前**覆盖更新**本文件，总长度保持在 **50 行以内**。只写当前有效状态，不写历史流水账。

- **最后更新**：2026-12-11
- **更新工具**：Antigravity
- **基线提交**：`af97d78` (`main`)

## 1. 当前目标与状态

- **阶段**：工作区已有 `0.1.4` 版本准备 + Android UI 调整（**未提交**）；已补充多工具接力协议与 `make verify` 门禁。

## 2. 当前未提交改动（请勿误回滚）

- 版本号 `0.1.3` → `0.1.4`：`Cargo.toml`、`Cargo.lock`、`android/app/build.gradle.kts`（`versionCode` 4 → 5）、`apps/macos/scripts/build-app.sh`。
- Android 界面优化：`android/app/src/main/java/com/loez/cliprelay/MainActivity.kt`（Material3 配色/圆角、中文文案、「后台权限」补悬浮窗权限行、简化权限行按钮）。

## 3. 验证状态

- **已通过**：`make verify` 全绿（Rust fmt/clippy + 28 tests、macOS Swift 34 tests、Android `:app:testDebugUnitTest`）。
- **未验证**：`0.1.4` Android UI 真机检查、M1 独立双端互测、M2 vivo 强杀恢复边界。

## 4. 不要碰 / 已踩坑红线

- 严禁擅自回滚上述 5 个已存在的未提交业务改动。
- 磁贴长按走声明式 `QS_TILE_PREFERENCES`，悬浮窗读完剪贴板即关（见 `e31070e`），勿"优化"回退。
- 不可违反约束与设计取舍以 `docs/decisions.md` 为准；协议变动先改 `docs/protocol.md`。

## 5. 下一步建议

1. 确认 `0.1.4` 的未提交改动是否完成，跑 `make verify`（及真机确认 Android UI）。
2. 验证无误后提交 `0.1.4` 改动（或先打 `wip:` checkpoint commit），保持工作区干净后再切下一工具。

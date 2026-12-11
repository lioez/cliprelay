# HANDOFF — 多工具接力状态单

> **维护规则**：每次切换工具（DSh / Codex / Antigravity）前**覆盖更新**本文件，总长度保持在 **50 行以内**。只写当前有效状态，不写历史流水账。

- **最后更新**：2026-12-12
- **更新工具**：Antigravity
- **基线提交**：`v0.2.4` 发布态 (`main`)

## 1. 当前目标与状态

- **阶段**：`v0.2.4` 已实现 Android 与 macOS 双源更新检查与双源版本下载（公开下载站 `apps.lioez.top` + GitHub Releases），并完成全端验证、代码提交、下载站上架与 GitHub Release 发布。

## 2. 最近改动（v0.2.4）

- **Android 双源更新与下载**：`AppUpdates.kt` 改为并行查询 `https://apps.lioez.top/api/updates` 与 GitHub `releases/latest`；`build.gradle.kts` 注入 `BuildConfig.UPDATE_CHANNEL`（`deviceTest`/`debug` 走 `debug`，正式签名 `release` 走 `stable`）；`MainActivity.kt` 的「关于」页展示双源检查汇总、可用更新双渠道按钮，以及常驻「从下载站下载」和「在 GitHub 查看」入口。
- **macOS 双源更新与下载**：`ClipRelayCore` 新增 `UpdateChecker.swift` 并行检查 `apps.lioez.top`（`platform=macos`, `channel=stable`, `build=CFBundleVersion`）与 GitHub Releases；`MainWindow.swift`「设置」页新增「关于与更新」区块，支持检查更新、下载站下载与 GitHub 查看；`build-app.sh` 写入整数 `BUILD_NUMBER` 到 `CFBundleVersion`（与 Android `versionCode=12` 同步）。
- **版本与文档**：Workspace、Android（`versionCode=12`）、macOS（`VERSION=0.2.4`, `BUILD_NUMBER=12`）同步升至 `0.2.4`，补充 `README.md` 与 `docs/decisions.md`。

## 3. 验证状态

- **已通过**：`make verify` 全绿（Rust 35 tests + clippy、macOS Swift 46 tests + release 编译、Android 单测含 6 项 `AppUpdatesTest`）。
- **待办**：M3 Windows 托盘与安装包、M4 文件同步尚未开始；脱离 USB 长待机保活与整机重启待长测。

## 4. 不要碰 / 已踩坑红线

- 电脑端主流程是「创建房间 + 展示二维码给手机扫」，不放电脑端扫码识图入口。
- `apps/macos` 只走 `127.0.0.1` 控制面或内置 CLI（邀请走 stdin），严禁直接读取 `~/.config/cliprelay/env` 密钥文件。
- 公开仓库允许写入公开下载站 `https://apps.lioez.top`，仍严禁写入私人中转域名、IP、凭据或本机路径（部署细节放 gitignore 的 `AGENTS.local.md`）。

## 5. 下一步建议

1. 如需同步更新 GitHub Releases，按 `v0.2.4` 打 tag 并上传产物。
2. 如需开启新里程碑（Windows 托盘或文件同步），先核对 `docs/decisions.md` 与 `docs/protocol.md`。

# HANDOFF — 剪贴桥

- **当前目标（2026-12-31）**：图片剪贴板同步 Bug 修复已完成编码、冷启动复核与真机双向实际粘贴验收，**待用户本人用 PixPin 复核并决定是否提交 / 独立发布 `v0.3.1`**。确认前不进入临时房间等新功能开发。
- **工作区现状（`main` 基于 `ed61a20`，未提交，严禁重置/清理）**：
  - 本次改动：macOS/CLI (`crates/cli/{Cargo.toml,src/main.rs}`)、Android (`ClipboardIO.kt`, `ClipboardWatcher.kt`, `OverlayReader.kt`, `RelayA11yService.kt`, `RelayService.kt`, `SensitiveClipPolicy.kt`, `ShizukuClipService.java`, `ShizukuSync.kt`, `SyncNowActivity.kt`, `android/usb/ClipRelayUsb.java`, `android/version.properties`=`0.3.1-beta.1 (31)`) 与回归单测（含新增 `ClipboardImageSyncTest.kt`）。
  - 既有未跟踪规划与资源（保留不动）：`docs/temporary-room.md`、`docs/planning/`、`docs/wiki/`、`docs/ui-gallery/`。
- **本次修复要点（详见 `docs/COLLAB.md` `S-20261231-1503` / `P-008`）**：
  1. macOS `poll()`：不再因 `public.file-url` 一刀切丢弃 PixPin/微信/QQ 等带位图的图片，同时拦截 Finder `com.apple.icns + public.tiff` 图标与纯文件引用（严守 §18）；修复 Safari `flat-rtfd` 与浏览器图文共存误发文字、重复复制回退发链接；保护 Excel/RTF 表格保持传文字；新增 `changeCount` + 5 轮 settle 防 `clearContents()` 空窗丢复制与闲置重复解码，优先直读 `public.png` 并补 JPEG/WebP 兜底。
  2. Android：恢复 `ShizukuClipService`/`ClipRelayUsb` 非 `image/*` 本地 URI 兜底并源头过滤自身 `cliprelay-incoming*` 与 `http(s)://`/非图片显式 MIME；移除 `enhancedImage` 3 秒盲丢图；远端写入同步更新 `ClipboardWatcher.lastSeenHash` 修复「图 A→图 B→再图 A」被吞；`writeImage` 改唯一文件名原子落盘（保留 5 份清理）并本地将 `image/webp` 转 PNG；修复无障碍容器点击识别与慢写盘重试、`OverlayReader` 排队与早退清理、`ShizukuSync.tryBind` 10s 超时 `bindGen` 防竞态重试，以及磁贴 `AlreadySynced` 提示。
- **已验证**：`make verify` 全端通过（Rust fmt/clippy `-D warnings`/39 项测试 + macOS Swift 41+5 项 + Android JVM 单测）；`android/usb/build.sh` 与 `apps/macos/scripts/build-app.sh`（`codesign --verify`）通过。已按授权部署到本机 Mac（`~/.local/bin/cliprelay` + `/Applications/剪贴桥.app`）与 V2505A 真机（`0.3.1-beta.1 (31)`，`MY_PACKAGE_REPLACED` + `Shizuku-Next` `clip_enhancer` 零弹窗自动重绑），并在 Android Chrome 与 macOS `NSTextView` 完成双向真实粘贴与零回声验证（含 PixPin、Safari、Finder 拦截、Excel、`text/uri-list`、1.2s 内传图、图 A→B→A、Via Shizuku、切后台收图、`IS_SENSITIVE` 0/1）。
- **未验证与红线**：未测 Android ↔ Android、真机锁屏输入 PIN 解锁、USB 增强实机传图（dex 已同步编译）、微信/QQ/原子笔记粘贴、Mac 真实产出 `image/webp` 到 Android 端到端。严守 2 MiB/8 MiB 上限、端到端加密、`IS_SENSITIVE` 过滤与 AGPL-3.0-or-later；未获明确指令不改正式发布版本号/签名配置、不 commit/push/部署。
- **其他既定基线**：`v0.3.0 (30)` 已双渠道发布；`software-hub` 尚有 4 个本地提交待按需推送；后续新功能顺序见 `docs/planning/roadmap.md`。

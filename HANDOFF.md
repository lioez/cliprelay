# HANDOFF — 剪贴桥

- **2026-12-31 `v0.3.1 (32)` 双渠道正式发布并回读校验通过**（GitHub Release `v0.3.1` + `https://apps.lioez.top/?app=cliprelay`；Android APK `95b6943d...1af0` 11,667,470 B / macOS Zip `fc364c73...9437` 4,798,050 B 与 `SHA256SUMS.txt` 字节级一致，`main` 基于 `0d2bbe4`）。本机 Mac 已更新并重启至 `v0.3.1 (32)`；V2505A 手机可经应用内「更新公告」直接升级到 `v0.3.1 (32)`。
- **本次 `v0.3.1` 修复摘要（详见 `docs/COLLAB.md` `S-20261231-1503` / `P-008` / `T-007`）**：
  1. macOS `crates/cli/src/main.rs`：修复 PixPin/微信/QQ/Safari/浏览器复制图片因 `public.file-url`、`com.apple.flat-rtfd` 或附带文本导致漏同步或误发文字；拦截 Finder `com.apple.icns + public.tiff` 图标与纯文件引用（严守 §18）；保护 Excel/RTF 表格走文字；新增 `changeCount` + 5 轮 settle 防 `clearContents()` 空窗丢复制与闲置重复解码，优先直读 `public.png` 并补 JPEG/WebP 兜底。
  2. Android：恢复 `ShizukuClipService`/`ClipRelayUsb` 非 `image/*` 本地 URI 兜底并源头过滤自身 `cliprelay-incoming*` 与 `http(s)://`/非图片显式 MIME；移除 `enhancedImage` 3 秒盲丢图；远端写入同步更新 `ClipChangeFilter.lastSeenHash` 修复「图 A→图 B→再图 A」被吞；`writeImage` 改唯一文件名原子落盘（保留 5 份清理）并本地将 `image/webp` 转 PNG；修复无障碍容器点击识别与慢写盘重试、`OverlayReader` 排队与早退清理、`ShizukuSync.tryBind` 10s 超时 `bindGen` 防竞态重试，以及磁贴 `AlreadySynced` 提示。
- **工作区现状（严禁重置/清理）**：保留未跟踪规划与资源 `docs/temporary-room.md`、`docs/planning/`、`docs/wiki/`、`docs/ui-gallery/`。`software-hub` 本地发布提交（含 `592616d`）待按需推送。
- **下一步**：按 `docs/planning/roadmap.md` 评估局域网文件提速或 `v0.4.0` 临时房间 + 浏览器互传；未验证边界（Android ↔ Android、真机 PIN 锁屏解锁、USB 增强实机传图、Mac 真 WebP 线上触发）可按需补测。

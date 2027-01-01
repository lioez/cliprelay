# HANDOFF — 剪贴桥

- **v0.5.0 M2-A.1 主体完成，下一步 M2-B 前置，正式网页尚未联网。**
  - **正式发布基线**：`v0.4.0 (41)`（`main` → `1128d12`，tag `v0.4.0` 已推送）。
  - **检查点范围**
    - 协议与服务端：`docs/protocol.md`（明确 `confirm_delivery_failed` 重试语义）、`crates/server/src/temp.rs`（A1：确认投递绑定精确接收 `conn_id`，`send_text` 成功后才标记，替换连接即清除旧回执）、`crates/server/src/temp_tests.rs`（新增 `a1_confirm_delivery_bound_to_conn_id_and_ignores_stale_write`）。
    - 前端与协议校验：`web/temp/src/protocol/v3.ts`（A5：密文 8 MiB / 明文 2 MiB / 规范编码 / 运行时 `validateClipPayload` / 图片尺寸像素预算）、`web/temp/src/main.ts`（A2/A6 独立 Toast 节点不重建 `#app`、A3 `resetSessionState()`、A4 `shouldShieldView()` + `inert`、A7 20 条 / 16 MiB 上限淘汰与 `清空记录`）。
    - 跨语言测试：`web/temp/tsconfig.tests.json`、`web/temp/tests/v3-validation.test.ts`、`web/temp/tests/interop.ts` + `crates/server/examples/temp_interop_host.rs`（A8 新增 `30m -> 90m` 与 `quick -> class` 房主改批覆盖，共 8 组）。
  - **已验证**：`make verify-rust && git diff --check`（**71 通过 / 0 失败 / 1 忽略**，`server` 23 项含 21 项 temp 测试）、`a1_confirm_delivery` **5× 复跑全过**、`npm run typecheck`（含 `src` + `tests`）、`npm run test:v3`、`npm run build`（`73 ms`）、`npm run interop` **2 轮共 16/16 全过**；浏览器实测 A2（选区保持）、A3（草稿清零）、A6（Toast 不失焦）、A7（20/20 淘汰 `msg-1`）、零控制台错误与零外部请求。
  - **范围**　仅本地检查点，不含 UI 图集和独立文件传输草稿。不改版本号、签名、生产中转或远端。
  - **独立复核**　Rust 71 通过 1 忽略，互操作 3×8 通过。Chromium 选区和 ⌘C/⌘V、草稿清理与模拟 pageshow 遮挡通过，真实缓存恢复未测。
  - **下一步**　执行 [B0-1 至 B0-8](docs/planning/engineering.md)。确认截止与图片实际校验通过后接入 /t，双浏览器隔离联调后停止。不部署、不发布。

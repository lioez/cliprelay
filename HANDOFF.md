# HANDOFF — 剪贴桥

- **2027-01-01 发布前最后一轮 R1–R5 修复完成，`0.4.0-beta.8 (40)` 与 Mac 端已更新并通过回归（未提交、未发布）**：
  - **基线**：`v0.3.1 (32)`（`0d2bbe4`）；`main` 领先 `origin/main` 2 个提交（`4d6f1ea`、`30867d1`）；生产中转运行 `cliprelay-server 0.3.1`。
  - **R1–R5 全部核实并修复**：
    - **R1**：Android `FileExchange.kt` 与 Rust `transfer.rs` 最终 ACK 等待改为按文件大小缩放且有上限 `clamp(30s + size/8MiB, 30s, 180s)`，超时先查权威 `status["done"]`，不自动重发。
    - **R2**：新增 `SaveLocationFailure` 区分存储位置失败与网络错误，`TransferPage.kt` 提供「另存为」（复用缓存、不改默认目录）与「换目录」。
    - **R3**：`TransferHistoryEntry` 增加持久化 `treeUri`；`folderIsStillReferenced` 按 `treeUri`（旧条目回退 `DocumentsContract.getTreeDocumentId`）引用计数，最后依赖消失才释放树授权。
    - **R4**：单值 `pendingDoneOffer` 升级为 `SharedPreferences` 持久化的 `pending_done` 多任务队列（去重、上限 20、TTL 24 h、指数退避最多 8 次），重连/页面恢复/「补报(N)」独立收敛。
    - **R5**：`cleanupDirectOutput` 返回真实 `Boolean`，校验失败先清理再如实提示「已删除」或「未能自动清理」。
  - **验证结果**：`make verify` + `git diff --check` 全绿（**169 项通过、1 项忽略**：Rust 49 / macOS 41 / Android 79）；Mac `/Applications/剪贴桥.app`（`78986`）与 `~/.local/bin/cliprelay`（`78977`）已更新；Android **`0.4.0-beta.8 (40)`** 已安装，`RelayA11yService` 保持绑定。
  - **第四轮 `100 MiB` Mac→`100u` `lan2` 3 轮回归**：纯数据中位数 **`34.321 MiB/s`**（最高 `35.533`）、端到端 **`31.803 MiB/s`**、`tap→first_byte` **`0.210 s`**、3/3 `SHA-256 OK`，无性能回退。
- **工作区现状**：保留未跟踪 `docs/planning/`、`docs/temporary-room.md`、`docs/ui-gallery/`、`docs/wiki/`。
- **下一步**：结论为 **B（基本具备发布条件，剩少量未测物理场景由用户确认）**。待用户确认后提交检查点并正式发布 **`v0.4.0 (41)`**，再进入 **`v0.5.0`** 临时房间开发。
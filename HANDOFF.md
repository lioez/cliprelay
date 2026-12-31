# HANDOFF — 剪贴桥

- **2026-12-31 已完成第一阶段（文件打开/保存/记录）与定向事件通知 `transfer_event`（未提交、未部署生产服务端）**：
  - **基线**：`v0.3.1 (32)`（`0d2bbe4`）；`main` 领先 `origin/main` 1 个提交（`4d6f1ea`）。
  - **已验收**：Mac `/Applications/剪贴桥.app`（PID `58780`）已包含第一阶段保存位置/打开方式/本机记录；Android `0.4.0-beta.4 (36)` 已安装到 vivo X100 Ultra (`100u`)，截图验收新版 UI、6 类打开方式菜单与系统选择器正常，`RelayA11yService` 保持绑定。`100 MiB` Mac→`100u` 第二轮实测（`lan2` 加密，4/4 SHA-256 一致）：准备 `0.424 s`、邀请至弹窗 **`2.032 s`**（预热 `5.075 s`）、点击接收到首字节 **`0.698 s`**、纯数据 **`3.121 s`（`32.038 MiB/s`）**、校验 `0.018 s`、端到端 **`27.196 MiB/s`**。
  - **新增 `transfer_event` 全端代码（协议先行：`docs/protocol.md`、`docs/decisions.md §26`）**：
    - 服务端（`crates/protocol/src/lib.rs` / `crates/server/src/{main,transfers}.rs`）：独立有界 `mpsc` 队列、不触碰剪贴板 `seq/latest`、按成员定向投递（A→B 不通知 C）；单测 `directed_transfer_event_isolates_third_party_and_preserves_clipboard` 通过。
    - Mac（`crates/cli/src/{control,main,managed/transfer}.rs` / `AgentControlClient.swift` / `AppStore.swift`）：控制面 `GET /transfers/events` 长轮询打通「WS → 菜单栏弹窗 & 独立发送 CLI」，旧端自动回退轮询。
    - Android（`TransferEvents.kt` / `Wire.kt` / `RelayClient.kt` / `RelayService.kt` / `FileExchange.kt` / `TransferPage.kt`）：收到定向事件立刻唤醒后台通知、`TransferPage` 与 `FileExchange.send()`，旧服务端自动回退轮询。
  - **全端门禁**：`make verify-rust`（38+1+6+2，1 ignored）、`make verify-macos`（41/41）、`make verify-android`（4 s 全绿）。
- **工作区现状（严禁重置/清理）**：保留未跟踪 `docs/planning/`、`docs/temporary-room.md`、`docs/ui-gallery/`、`docs/wiki/` 及全部未提交代码改动。
- **下一步**：① 用户确认是否交叉编译部署新版 `cliprelay-server` 并打包安装双端（`0.4.0-beta.5`）复测百毫秒级唤醒延迟；② 确认后做 git commit 检查点并评估发布 `v0.4.0`。
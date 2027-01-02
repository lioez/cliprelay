# 开发顺序与版本建议

## 已完成 · v0.3.1（32）

提交 0d2bbe4 修复了 Mac PixPin 与部分浏览器复制图片的识别、Android 图片来源与连续复制等问题，已正式发布。[交接记录](../COLLAB.md)记载全端验证和手机与 Mac 双向实际粘贴通过。Android 双机、真机 USB 图片等未覆盖场景仍按需补测。后续文件改动要回归文字和图片同步。

## 已发布 · v0.4.0（41）

- [x] `4d6f1ea` 加密 lan2 持久流、进度及[测速记录](transfer-benchmark.md)。
- [x] `30867d1` 双端[打开方式与记录](file-opening.md)、FinderSync、取消修复及定向事件。
- [x] `5eb7345` 文件可靠性修复已合入。保留[历史测试清单](lan-transfer.md)，未测场景不追记为已验证。
- [x] `1128d12` 双渠道发布及校验见[交接记录](../../HANDOFF.md)。生产中转版本独立，以部署记录为准。

## 当前 · v0.5.0 临时同步（M2-C 完成，待独立复核）

[范围总览](../temporary-room.md) · [实施与验收](engineering.md) · [机房交互](quick-connect.md)

| 阶段 | 交付内容 | 通过条件 |
| --- | --- | --- |
| M1 ✅ 服务端主体与基础测试 | [protocol.md](../protocol.md) v3 + [decisions.md §27](../decisions.md) + `crates/server/src/temp.rs` + 独立隔离测试 | `make verify-rust` 58 通过 / 1 忽略，`git diff --check` 通过 |
| M1.1 ✅ 主体完成 | C/D/E/F/G/H 与 I 队列限额已验证，正式 AAD 已实现 | Rust 69 通过、1 忽略。7 项专项各复跑 5 次通过 |
| M2-A ✅ 主体完成 | 网页样例、P1 正常路径、P2 服务端、独立 TS ↔ Rust 双向图文 | 六轮 36 组通过 |
| M2-A.1 ✅ 主体完成 | 连接绑定、选区、草稿、遮挡、提示焦点、历史预算和八组互操作 | Rust 71 通过、1 忽略，独立互操作 24/24 |
| M2-B ✅ 主体完成 | B0-1 至 B0-8 修复、正式 `/t` 内嵌至 `cliprelay-server`、双浏览器 E2E 联调 | Rust 72 通过 / 1 忽略、`interop` 10/10、独立双浏览器图文通过 |
| **M2-C ✅ 已复核** | C1–C8 修复；独立 Chrome↔Edge 跨浏览器文字与结束联调通过 | Rust 72/1 忽略、`interop` 10/10、`test:browser` 全过；发现 P0-1/P0-2 已于本轮前置修复 |
| **M3 ✅ 主体完成待复核** | P0-1 实时闲置计时 + P0-2 预设/时长统一 + P1-2/3/4；Android 独立 v3 协议（`TempProtocol.kt`、`TempSessionClient.kt`）、原生扫码与图文页面（`TempSyncPage.kt`）、来源隔离（`TempClipGuard.kt`） | `make verify` 全端门禁与 `test:browser` 全过；真实手机摄像头扫码与真机 USB 增强隔离开关留待真机联调 |
| M4 ⬜待办 | 真实 Safari/Firefox/手机浏览器、HTTPS/WSS 证书、反代与构建说明、Wiki、全端验收 | `make verify` 和实际设备回归，复测 v0.4.0 图文及文件传输，列出限制后评估发布 |

后续按需求单独评审 Mac 原生入口、多设备自动同步、可信网页长期授权、新平台及[跨网直连](p2p.md)与[公共协调](cloudflare.md)。文件性能对照和历史详情另排。版本、构建号和协议独立管理，遵循[发布指南](../release-playbook.md)。

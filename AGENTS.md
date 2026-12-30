# AGENTS.md — ClipRelay 项目工作约定

> 本项目由多个 AI 工具接力开发（DSh / Codex / Antigravity 等，每次只在一个工具中操作）。
> 开工前按顺序读：**本文件 → `HANDOFF.md` → `docs/decisions.md`**。

## 多工具接力协议（快接手、防破坏）

### 1. 接手前（必做）
1. 读 `HANDOFF.md`，明确当前目标、最近改动、已测/未测范围与红线。
2. 跑 `git status -sb` 与 `git log -n 5 --oneline`，掌握工作区现状。
3. **脏工作区红线**：若存在未提交改动，**严禁**擅自执行 `git checkout` / `git reset` / `git clean` 或覆盖无关文件；必须先确认改动归属，只修改本次任务所需文件。

### 2. 开发中
- 不推翻 `docs/decisions.md` 既定方案，不顺手重构无关模块、不擅自改版本号或签名配置。
- 修改易回退的平台踩坑逻辑（如悬浮窗焦点时机、磁贴声明、大小上限）前，先核对 `docs/decisions.md` 与最近 commit，优先补单测锁定。

### 3. 收工交接前（必做）
1. 按改动范围跑门禁：`make verify-rust` / `make verify-macos` / `make verify-android`（跨端改动跑 `make verify`）。
2. **覆盖更新** `HANDOFF.md`（控制在 50 行以内，只留当前有效信息，不写流水账）。
3. 提醒用户做一次 git commit 检查点（未完成可用 `wip: ...`），尽量以干净工作区交给下一棒。

## 项目一句话

跨设备剪贴板同步：自建 Rust WebSocket 中转 + 端到端加密（Argon2id → XChaCha20-Poly1305），
服务端只扇出、不落盘、不解密。AGPL-3.0-or-later。

## 目录职责

| 路径 | 内容 |
| --- | --- |
| `crates/protocol` | 帧格式、密钥派生、加解密。改动必须同步 docs/protocol.md |
| `crates/server` | relay：房间 = token 的 sha256 前缀，内存只留每房间最新一条 |
| `crates/cli` | 桌面 agent（launchd）+ 控制面 CLI（status/pause/resume/history/config） |
| `apps/macos` | Swift Package 菜单栏 App，只调 CLI，不碰密钥文件 |
| `android/` | Android 客户端，READ_LOGS + 悬浮窗抢焦点，**无 root** |
| `deploy/` | docker compose + Caddyfile（自动 ACME） |
| `docs/` | protocol.md / decisions.md / deploy.md / release-playbook.md（发布流程与更新公告提示词） |

## 不可违反的约束

来自 `docs/decisions.md`，改之前先读那份文件的理由：

1. **不引入 Tailscale 或任何私有组网**——别人 clone 就要能跑。
2. **剪贴板服务端零落盘**：密文快照只留在内存。新版房间可以持久化成员和邀请元数据及凭据哈希。
3. **加密只在两端**，服务端只见密文；口令错误只 warn，不退出连接。
4. **大小上限**：明文 2 MiB / 密文 8 MiB，超限客户端直接丢弃并打日志，绝不发出去。
5. **不做**：账号系统、历史检索、文件同步（v1）、iOS 客户端。
6. **安卓必须无 root**，走 READ_LOGS + 悬浮窗这条已验证路径。
7. 许可证 AGPL-3.0-or-later，不加任何限制分发的新条款。

## 里程碑状态（2026-12-11）

| 里程碑 | 状态 |
| --- | --- |
| M1 服务端 + 桌面 CLI | 代码就绪，**独立双端互测未完成** |
| M2 Android App | 主功能真机验证通过（vivo V2366HA / Android 17），**强杀恢复边界待验证** |
| M3 Windows 托盘 / macOS 菜单栏 | macOS 已实现；**Windows 未开始** |
| M4 文件同步 / 历史 / 设备面板 | 未开始 |

## 构建与验证

```bash
make verify         # 全端门禁：Rust + macOS Swift + Android 单测
make verify-rust    # fmt-check + clippy(-D warnings) + cargo test
make verify-macos   # swift test --package-path apps/macos
make verify-android # android ./gradlew :app:testDebugUnitTest

make check          # cargo check --workspace
make test           # cargo test --workspace
make clippy         # clippy --all-targets -- -D warnings（提交前必须过）
make fmt

cargo build --release -p cliprelay-cli
make server         # 本机起 relay

# 服务端交叉编译（本机没有 Linux Rust 工具链）
cargo zigbuild --release --target x86_64-unknown-linux-musl -p cliprelay-server
```

## 工作方式约定

- 动手前先读 `docs/decisions.md` 和 `docs/protocol.md`，别重新发明已经定过的方案。
- 每次改动后跑 `make clippy`，有 warning 就算没做完。
- 协议相关改动：先改 protocol.md，再改代码。
- 设计取舍有变化：追加到 decisions.md 末尾（带日期），不要覆盖已有结论。
- 只改必要文件；不要顺手重构不相关模块。
- 涉及服务器操作时，命令必须写死参数，用户输入永远不进 shell。

## 证据标准：什么时候可以说「平台做不到」

> 起因：2026-12-11 的磁贴长按。当时读了 GKD 的 `BaseTileService`（里面没有长按代码）
> 加上真机实测（长按弹「应用信息」），就下了结论「SystemUI 不给第三方 tile 长按回调，
> 应用无法自定义」，还把这个错误结论写进了 App 文案和 README。
> 实际上 Android 从 API 24 起就有声明式钩子 `TileService.ACTION_QS_TILE_PREFERENCES`
> （`android.service.quicksettings.action.QS_TILE_PREFERENCES`）：Activity 声明该
> intent-filter，SystemUI 长按就优先启动它，没声明才回退到应用信息。加个 intent-filter 就好。

**规则：不得用「某个第三方 App 没这么做」推出「平台不支持」。**

说「做不到」之前，必须按顺序走完这三步，并在回复里写出走完了：

1. **查官方文档**：developer.android.com 对应 API 页（或 AOSP 源码），搜功能名 + 关键词。
   特别留意声明式机制，它们不会出现在运行时 API 里：
   - `AndroidManifest` 的 intent-filter / action 常量（如 `QS_TILE_PREFERENCES`、
     `ACTION_APPLICATION_DETAILS_SETTINGS`）
   - `<meta-data>` 配置、`<property>`（如 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`）
   - 系统约定常量：`grep -rn "ACTION_" $ANDROID_HOME/sources/android-<api>/android/**`
2. **查 API level 差异**：这条能力从哪个版本开始有、在目标版本上是否有新的限制。
3. **真机反证**：写一个最小改动（只加声明、不加逻辑）装上试。**只加声明的改动成本极低，
   应该先试再论证**，不要先写一大段"为什么不行"。

只有三步都失败，才允许写"平台限制"，并附上：查了哪个文档页、试了什么声明、真机结果。

回复里请直接用这一行证明你走完了（缺一条就不算）：

> 能力排查：① 文档 <URL 或 AOSP 文件> ② API level <n> 起支持 / <限制> ③ 最小声明已验证 <结果>

### 反模式（见到就停下重想）

| 反模式 | 为什么错 |
| --- | --- |
| 读了一个开源 App 的源码，它没做 → 所以做不到 | 那是它的取舍，不是平台能力边界 |
| 真机点了一下，行为是 X → 所以只能 X | 可能缺少声明/配置，默认行为不代表上限 |
| 「没有回调 API」→「无法自定义」 | 很多能力是声明式的，不需要回调 |
| 把未经验证的结论写进 UI 文案 / README | 错误会被产品固化，后续更难发现 |

### 代价记录

这次因为没走这三步：多花了两轮对话让用户接受「应用信息页」，把错误结论写进产品文案，
最后由另一个 agent 用一个 intent-filter 十行内解决。**先试最小声明，再论证。**

## 部署

通用部署步骤见 [docs/deploy.md](docs/deploy.md)。本机部署细节放在 Git 忽略的 `AGENTS.local.md`。

## Android 未发布版本安装
给用户手机安装未发布的构建统一用 `android/install-beta.py`，先用 `--plan` 确认。每次新安装必须递增 beta 序号及 versionCode。正式版规则见 docs/decisions.md §23。安装前核对正在使用的增强和插件，覆盖后恢复并验证。

## 端侧真机验收与 macOS 窗口红线

执行 Android/macOS 打包、真机验收或窗口/菜单栏排障时，先加载 `.agents/skills/cliprelay-device-qa/SKILL.md`：
- macOS 纯 AppKit 入口须保留 `NSApp.mainMenu` 与标准原生标题栏（禁 `fullSizeContentView + 透明标题栏 + NavigationSplitView` 组合以免拖不动）；排查日志用 `/usr/bin/log`。
- Android 真机验收优先用 `screencap` 定位，避免 `uiautomator dump` 短暂解绑无障碍服务引发坐标错位。

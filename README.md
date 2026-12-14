# ClipRelay

跨设备剪贴板同步，自部署、端到端加密、不依赖任何厂商云。

手机（Android，无 root）、macOS、Windows、Linux、安卓平板之间复制即同步，
不在同一局域网也能用。服务端只有一个 WebSocket 中转，全部内容在客户端加密，
中转服务器只看到不可解密的密文。

~~~
┌──────────┐   sealed blob    ┌────────────────────┐   sealed blob   ┌──────────┐
│ vivo 手机 │ ───────────────► │  relay (你的 VPS)  │ ──────────────► │ macOS    │
│ (无 root) │ ◄─────────────── │  仅做扇出，不落盘  │ ◄────────────── │ Windows  │
└──────────┘                  └────────────────────┘                 └──────────┘
        加密/解密只发生在两端：Argon2id + XChaCha20-Poly1305
~~~

## 下载与安装

在 [软件下载站](https://apps.lioez.top/?app=cliprelay) 或 [GitHub Releases](https://github.com/lioez/cliprelay/releases) 下载当前版本。Android（「设置 → 关于 → 检查更新」）和 macOS（「设置 → 关于与更新 → 检查更新」）均支持同时检查下载站与 GitHub 的最新版本，并可任选任一渠道查看或下载。

| 平台 | 文件 | 使用方法 |
| --- | --- | --- |
| Android | `ClipRelay-android-release.apk` | 在手机上打开 APK，按系统提示允许安装。从 0.2.7 起使用正式签名。请先卸载旧测试版（会清除本机配置），再安装并重新配对。 |
| macOS | `ClipRelay-macOS.zip` | 解压后把 `剪贴桥.app` 拖到「应用程序」直接打开（已内置 Rust 后台内核，支持原生主窗口、菜单栏与轻量模式）。 |
| macOS Apple Silicon | `cliprelay-macos-arm64` | 安装到 `~/.local/bin/cliprelay`，然后配置并启动 agent。 |
| Linux x86-64 | `cliprelay-server-linux-x86_64-musl` | 静态中转服务，可配合 systemd 和 Caddy 使用。 |
| 校验 | `SHA256SUMS.txt` | 下载后用 `shasum -a 256 -c SHA256SUMS.txt` 校验已下载文件。 |

macOS 菜单栏包为 Apple Silicon 构建、ad-hoc 签名。按本机策略在「隐私与安全性」中完成首次打开。Windows、Intel Mac 和 Linux 桌面 CLI 可按下文从源码构建。

## 现在能做什么

* **文字**双向实时同步，含换行、emoji、中日韩字符逐字节一致。
* **图片**同步（剪贴板里的截图，统一转 PNG 传输）。
* 手机后台被杀掉后重连，自动补上房间里最后一条内容。
* 一个 token 一个房间：家里人共用一套 token，各自设备同一房间；换 token
  即等于"踢掉所有人重新组队"。
* 断线指数退避重连；哈希去重，A→B 不会反弹回 A（无 ping-pong）。
* `GET /status` 给面板用的只读聚合（在线设备数/房间数/最近 fan-out/uptime），
  不含房间号和设备名，所以不需要鉴权。

## 里程碑状态

| 里程碑 | 内容 | 状态 |
| --- | --- | --- |
| M1 | 服务端 + macOS/Linux CLI agent，双端互测 | 代码就绪，待完成独立双端互测 |
| M2 | Android App（READ_LOGS + 悬浮窗抢焦点，无 root） | 主功能已实现并完成真机验证；强杀恢复边界仍有待验证 |
| M3 | Windows 托盘 + 安装包，macOS 菜单栏 App | macOS 菜单栏 App 已实现；Windows 部分未开始 |
| M4 | 文件传输和设备管理 | 新版房间支持按需传输原文件，默认关闭 |

## 快速开始

### 服务端（VPS + 域名）

~~~
git clone https://github.com/lioez/cliprelay.git
cd cliprelay/deploy
cp .env.example .env && $EDITOR .env     # 填域名和邮箱
docker compose up -d --build
curl https://clip.example.com/healthz    # ok
~~~

Caddy 自动申请并续期证书，中转服务本身只在 compose 内网暴露。完整步骤见
[docs/deploy.md](docs/deploy.md)。

### 生成两个密钥

~~~
openssl rand -base64 32 | tr -d '=+/' | cut -c1-40   # room token
openssl rand -base64 24                              # passphrase
~~~

token 是"入场券"，passphrase 是"密码本"，两者都不能少；所有设备必须一致。

### 桌面端

~~~
cargo build --release -p cliprelay-cli

./target/release/cliprelay \
  --server wss://clip.example.com/ws \
  --device macbook

# 本机自测：另开一个终端，用同一个 token，另一个 --device 名字
~~~

开机自启见 [deploy/macos/com.cliprelay.agent.plist](deploy/macos/com.cliprelay.agent.plist)。

### 手机端

Android 客户端已实现，权限与真机验证记录见
[android/README.md](android/README.md)（READ_LOGS + 悬浮窗，adb 或 Shizuku
一次性授权，不需要 root）。

### 配对与日常使用

1. 自建中转，确认 `https://你的域名/healthz` 返回 `ok`。
2. 在 Mac 或 Linux 创建权限为 `0600` 的 `~/.config/cliprelay/env`，填写 `CLIPRELAY_SERVER=wss://你的域名/ws`、`CLIPRELAY_TOKEN`、`CLIPRELAY_PASSPHRASE` 和 `CLIPRELAY_DEVICE`。启动 CLI 后运行 `cliprelay status` 检查连接。
3. 在 Android 的「设置 → 旧版连接设置」填入相同地址、token 和口令。设备名分别设置，保存后在首页启动同步。按 [Android 授权说明](android/README.md#授权一次性需要电脑) 完成权限配置。
4. 用普通文本验证双向同步。磁贴单击立即同步，长按打开应用。状态栏亮起表示同步服务已连接且未暂停。停用、连接中、重连或暂停时为暗色。

OriginOS 上，磁贴在后台读不到剪贴板时会短暂取得窗口焦点。控制中心收起后可能看到上下黑条、中间发灰或模糊，输入法也可能收起。应用读完会立即归还焦点，系统窗口过渡仍可能短暂可见。可通过应用首页「立即同步」避开控制中心的这一过渡。[Android 磁贴说明](android/README.md#快捷设置磁贴)

部署细节、TLS、systemd、升级和状态检查见 [部署手册](docs/deploy.md)。提交问题和参与开发见 [协作指南](CONTRIBUTING.md)。

## 扫码加入与管理房间

新版中转启用房间管理后，支持以电脑或手机任一端作为管理员创建房间，生成 10 分钟内有效的一次性邀请二维码给手机扫码加入：

- **macOS 客户端（推荐图形界面）**：独立一体化 `剪贴桥.app` 已内置 Rust 后台内核，打开主界面即可在「房间与设备」创建房间并直接显示高清二维码给手机扫码加入、管理/移除成员、查看同步记录与故障日志；不需要界面时点击**「进入轻量模式」**（或开启关闭窗口后定时自动进入），界面进程完全退出释放内存，仅保留几 MB 的后台内核持续同步。
- **Android**：在「设置 → 房间与设备」可创建房间、生成二维码或直接「扫码加入」，页面显示设备、角色与在线状态，支持管理员移除成员和成员主动退出。
- **命令行（Linux / Windows / 无界面环境）**：
  - `cliprelay room create "房间名" [--server https://你的域名] [--invite]`（省略 `--server` 时复用已配置的中转地址；加 `--invite` 建完直接输出终端二维码）
  - `cliprelay room invite`（默认在终端渲染可扫字符二维码与链接；加 `--plain` 只输出纯链接）
  - `cliprelay room join`（交互提示粘贴邀请链接按回车加入，也支持标准输入管道）
  - `cliprelay room info` / `cliprelay room kick <设备名或成员ID>` / `cliprelay room leave`

在首页点击当前房间，可以查看成员、角色与在线状态。管理员可选择「退出房间」保留其他成员，也可二次确认「解散房间」让所有设备退出。命令行为 `cliprelay room dissolve --confirm <当前房间ID>`。解散和自动清理需更新中转。最后一台设备退出即删除房间。仅剩一台注册设备、无有效邀请且连续离线 30 天的房间会被清理。多人房间不因离线而清理。

Android 首次启动同步可选择允许通知或跳过。点击「后台权限」检查电池限制、自启动和无障碍服务。最近任务默认显示剪贴桥。无障碍频繁断开时，可选择电脑 USB 或 Shizuku 授权，再开启自动守护。需要主动停用无障碍时请先关闭守护。

普通断线使用原身份自动重连。同一设备已在房间时会继续使用原身份。
主动退出或被移除后，需要管理员发出新邀请。管理员主动退出后，
最早加入的剩余成员自动接任。旧版共享令牌房间可继续同步，
需要成员控制时，请创建新版房间并逐台邀请。新版房间独立配对。
[中转配置](docs/deploy.md#managed-rooms) · [协议细节](docs/protocol.md#managed-rooms-v2-membership)

## 高级功能（默认关闭）

### USB 文字增强

适用于 Android 10 以上主用户，需有通知权限和运行中的同步服务。手机端不需要 Root 或 Shizuku。Mac 需安装 [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools)，支持 Homebrew 和默认 Android SDK 目录。只在信任的电脑上允许 USB 调试。

1. 手机进入「设置 → 高级功能」，打开「USB 文字增强」，确认允许本次监听。
2. 用数据线只连接一台手机，允许这台 Mac 调试。在两分钟内点击 Mac 端「设置 → 高级功能 → 激活手机增强」。
3. 手机显示「增强已启用」后，可以结束电脑连接。运行状态以手机通知和设置页为准。点击通知中的「关闭增强」或关闭开关即可停止。

在亮屏解锁时，新复制的文字通过手机端已有的加密通道同步到整个房间。增强服务跳过系统标记敏感的内容，但应用未标记的密码等也可能同步，复制私密内容前请暂停同步。激活不会补发当前剪贴板。图片仍可能需要悬浮窗，手动磁贴保留原行为。
手机重启、应用进程重建、停止服务或辅助进程退出后恢复普通模式，需要时重新激活。此功能依赖系统版本与厂商实现，遇到不兼容可关闭。它与无障碍自动守护相互独立。

### 文件传输与报告共享

日常复制粘贴无需开启文件传输。在手机和 Mac 的「设置 → 高级功能」分别开启「文件传输与报告共享」，使用同一新版房间和支持传输的中转。

- 发送时选择文件和接收设备，保持传输页面打开。Android 系统分享中「剪贴桥」沿用原有文字和图片同步，「剪贴桥 · 发送原文件」保留分享来源提供的字节。
- 接收方先确认。可选局域网直连或加密中转，直连失败需手动切换。直连仍使用中转协商，文件数据走设备间连接。拒绝或未接受时不上传文件块。
- 手机在文件传输页设置默认文件夹，或每次选择保存位置。大文件需要临时缓存和保存空间。Mac 选择新的文件名，完成后可点「复制文件」在访达中粘贴。
- 传输中断后，在原请求仍有效且发送端仍在等待时选择原位置重试。接收端复用完整数据块，最后校验 SHA-256。请求空闲约十分钟后失效。
- 「共享诊断报告」需手动确认，同房间成员可下载，上传者可删除。报告在中转内存中最多保留七天，重启会提前清空。原有故障码上报独立于此开关。

## 故障日志

Android 的「设置 → 故障日志」可切换本机和当前房间，也可以导出 JSONL。
Mac 菜单栏有对应入口，CLI 可运行 `cliprelay diagnostics` 查看本机，
或运行 `cliprelay diagnostics --remote` 查看当前房间。

连接安全中转（`wss://`）后，客户端约每 30 秒检查一次待上报的故障码。普通成员和管理员都可查看本房间最近 100 条记录，包括中转处理本房间消息时的错误。
更换中转或房间凭据后，客户端不会把之前的记录补传到新房间。升级前没有归属标记的本机记录仍可在「本机」查看。
排查时先对照出错时间和来源。遇到 `relay_connect_failed` 先检查网络和中转地址，`decrypt_failed` 请核对两端口令，`clipboard_write_failed` 请检查接收端剪贴板写入权限。
故障日志同时显示中文说明、建议和原始故障码。托管房间用成员列表中的设备名标注来源，建议为每台设备取不同的名字。
旧记录、已离开的成员和旧式房间可能只显示平台。设备名称由中转在查询时匹配，导出日志可能包含设备名，对外分享前请检查。
自动上报包含时间、平台、版本、故障码和状态码，剪贴板内容、口令和邀请不会上报。
服务端的本机读取接口和部署设置见 [故障日志](docs/deploy.md#fault-logs)。

## 本机控制面（agent + CLI + 菜单栏）

后台 agent 在 127.0.0.1 上开一个随机端口的控制接口，把
{pid,port,token} 写进 `~/.local/state/cliprelay/agent.json`（0600）用于发现；
密钥永远不进 plist，也不进 argv。

~~~bash
cliprelay status [--json]      # 已连接 / 重连中 / 已暂停 / 未运行
cliprelay pause | resume       # 两档：同步中 / 全停（收发都停，连接不断）
cliprelay history [--limit N]  # 最近 50 条，只在内存，重启即清
cliprelay config show
cliprelay config set --device X --images off --max-bytes 2097152
cliprelay restart              # launchctl kickstart（macOS）
~~~

macOS 菜单栏 App 见 [apps/macos](apps/macos)：Swift Package，`bash scripts/build-app.sh`
打 ad-hoc 签名的 .app，只用上面的 CLI 取数，自己不连服务器、不读 token 文件。

## 为什么不直接装个大而全的同步软件

* **不碰系统级账号**：手机不登录任何云，电脑不装驱动，靠一条 WebSocket。
* **中转服务器是你的**：数据不经过任何第三方，服务端代码 AGPL，能自证。
* **协议是公开文档**：[docs/protocol.md](docs/protocol.md) 写到能照着写客户端，
  包括帧格式、密钥派生参数、重连与去重语义。
* **无 root 的安卓路线是已知可走的**：READ_LOGS 监听剪贴板事件 + 悬浮窗抢一次
  焦点读取，这是同类项目在真机上验证过的路径。

## 安全模型

| 攻击者 | 能拿到什么 |
| --- | --- |
| 网络中间人 | 只有 TLS 密文 |
| 你的 VPS / 服务商 | 只有 base64 密文和房间号（sha256 前缀） |
| 拿到 token 的人 | 能加入房间并烧 CPU，但解不开历史密文 |
| 拿到 passphrase 的人 | 还需要 token 才能进房间 |
| 拿到服务器磁盘的人 | 什么都没有，服务端不落盘 |

代价：**忘记 passphrase = 数据不可恢复**，这是端到端加密的必然结果，不是 bug。

## 仓库结构

~~~
cliprelay/
├── crates/protocol/   帧格式、ClipPayload、Argon2id + XChaCha20-Poly1305
├── crates/server/     中转服务（axum WebSocket，内存态房间）
├── crates/cli/        桌面 agent（arboard 剪贴板，跨 macOS/Windows/Linux）
├── deploy/            compose + Caddyfile + Dockerfile + launchd 模板
├── docs/protocol.md   协议规范 v1（可照着写新客户端）
├── docs/deploy.md     部署与运维
├── android/           Android 客户端（M2）
└── .github/workflows  fmt / clippy / test / 三平台构建 / 镜像构建
~~~

## 开发

~~~
cargo check --workspace        # 或 make check
cargo test --workspace         # 协议加密往返、错误口令、房间号
cargo run -p cliprelay-server  # 本地起服务，默认 127.0.0.1:8080
~~~

环境变量见 [docs/deploy.md](docs/deploy.md#3-environment-variables)。

## macOS 菜单栏 App

~~~文件路径
apps/macos/     Swift Package：可执行 target ClipRelayMenuBar + 纯逻辑库 ClipRelayCore
~~~

完整打包另需 JDK 21、Android SDK Platform 36 和 Build Tools 36.0.0，供 `android/usb/build.sh` 生成独立增强组件。可用 JAVA_HOME 和 ANDROID_HOME 指定位置。

菜单栏 App（LSUIElement，无 Dock 图标）通过 `cliprelay` CLI 取数据，激活手机增强时调用本机 ADB，
不直连服务器、不读密钥文件。

~~~
cd apps/macos
bash scripts/build-app.sh        # swift build -c release + 组装 .app + ad-hoc 签名
open build/剪贴桥.app              # 显示名「剪贴桥」，可执行文件仍是 ClipRelayMenuBar
swift test                       # 解析/格式化/CLI 调用的单测（假 cliprelay 脚本）
~~~

菜单自上而下：状态行（已连接 · 设备 / 重连中 / 已暂停 / 未运行）→ 最近 3 条同步 →
暂停/恢复 → 复制 CLI 返回的连接地址→ 配置（设备名 / 图片同步 / 大小上限 1/2 MiB /
开机自启 SMAppService）→ 打开日志 / 重启后台服务 / 退出。

状态每 2 秒用 `cliprelay status --json` 刷新（Process，超时 3s，失败视为未运行）；history
只在打开菜单时拉一次（`--limit 3`）。任何 CLI 失败都不弹模态框，只置灰 + 写 os_log。
调试：`ClipRelayMenuBar --probe-status | --probe-history | --dump-menu | --show-menu`。


## 协议版本

当前 **v1**。新增可选字段不升版本；改动密钥派生或字节布局才升 v。

## License

AGPL-3.0-or-later。想拿去做收费 SaaS，请把改动同样开源。

## 版本

当前版本为 **0.2.14**。发布时同步更新 Cargo workspace 版本、Android
`versionName` 和递增的 `versionCode`，以及 macOS 应用打包版本与构建号。
Android 测试包由 `./gradlew :app:assembleDeviceTest` 构建。

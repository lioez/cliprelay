# 项目协作交接文档
最后更新：2026-12-31 01:50 Asia/Shanghai｜Antigravity（Gemini Helium）｜main｜461cbee
## 1. 快速接手
**`v0.3.0 (30)` 已正式双渠道发布并校验通过**（GitHub Release `v0.3.0` 与下载站 `https://apps.lioez.top/?app=cliprelay` 字节级一致，见 `e338209`）。已完成中英分离文档（默认中文 `README.md` + 英文 `README.en.md`）、AI Agent 专用部署指南 `docs/AI_DEPLOY.md`（含 VPS Docker、国内服务器本机下载 + `scp`、无域名/无服务器局域网 `ws://` 与免费隧道/容器方案）及 GitHub 仓库说明/Homepage/Topics 更新。

**接下来优先做**：① 用户继续优化项目（如挑选 README 展示图/GIF、按需测试 `android:priority` 对 `PROCESS_TEXT` 第三方项排序、控制中心磁贴卡片与 `Shizuku-Next` 可信 Wi-Fi 开机自启）；② 按需推送 `software-hub` 仓库本地 4 个提交（`f04da09` / `0e28e17` / `b16da34` / `af17d8a`）；③ 准备就绪后再发社交平台（V2EX / 酷安 / 阮一峰周刊 / Reddit）。先看 AGENTS.md、HANDOFF.md、docs/decisions.md §24 及第 4–8 节。

背景调研与隔离证据见 [调研记录](android-clipboard-research.md)。优先保留现有输入法，不引入闭源 `SecurityPasteView.aar`。
## 2. 项目概况
跨设备剪贴板。此次仅 Android，入口 MainActivity，android/app 为客户端，docs 为文档，依赖 JDK 21 和 Android SDK 36。不改协议与中转。
## 3. 常用命令
make verify-android，55 项通过。android/plugins/activate.sh 已实测。
## 4. 项目规范与约定
按 AGENTS.md。Kotlin Compose，无 root，隐私数据本地处理，未经许可不发布。
## 5. 关键决策
D-001 2026-12-19 签名声明式扩展，限制权限，新增底层能力须升级宿主，生效。
D-002 2026-12-27 同步设置新增默认开启的「跳过系统敏感内容」统一开关（普通同步与 Shizuku/USB 增强共用且即时生效）；补齐 `MY_PACKAGE_REPLACED` 更新恢复、`ACTION_PROCESS_TEXT` 选字直发与可见磁贴发送卡片（纯开源，不引入闭源 `SecurityPasteView.aar`）；扩展 §16、§21 支持 Shizuku `UserService` 常驻监听与解耦 `ClipRelayUsb` 同签更新自动重连，生效。
## 6. 踩坑与已知限制
P-001 共享 UID 无法区分包，采样可能漏连接，仍存在。
P-002 首版设置套接字超时后握手即退出，移除该设置改为 15 秒协程超时后实机连续采样，已解决，底层原因未确认。
P-003 USB 文字增强依赖 Shell 进程和宿主的本次连接。更新、重启可使连接结束，即使普通同步已重连、权限仍在，也不能据此显示增强就绪。V2505A 授予普通剪贴板权限后，独立探针退到后台仍返回不可见。
P-004 敏感内容保护待统一。隔离环境中，USB 路径跳过标记样本，普通轮询和默认输入法实验各出现 1 次加密发送。只使用合成样本，未测用户内容。任何扩大采集能力的变更前优先处理。
P-005 2026-12-27 V2505A（OriginOS 7 / Android 17）预装 Shizuku v13.5.4.r1049 经 `start.sh` 启动即崩溃：`AbstractMethodError: abstract method "void android.app.IProcessObserver.onProcessStarted(...)"`；已按用户授权替换为官方 `rushiranpise/Shizuku-Next v14.0.47-next`（`libshizuku.so` 直接启动，兼容 OriginOS 7）。
P-006 2026-12-27 macOS 27.2.1 下纯 AppKit `LSUIElement` 入口若缺少 `NSApp.mainMenu`，切前台/全屏时菜单栏会残留上一层应用菜单且快捷键失效；`titlebarAppearsTransparent + NSToolbar + isMovableByWindowBackground + SwiftUI NavigationSplitView` 组合会吞掉 `mouseDown` 导致窗口拖不动（`/usr/bin/log` 报 `Warning: Window move completed without beginning`）。已通过补齐 `installMainMenu()`、恢复标准原生标题栏与固定宽 `HStack` 侧栏解决；异步设备 `Picker` 已加回退 `Binding` 消除 `invalid selection ""` Fault。
P-007 2026-12-31 Android `ACTION_PROCESS_TEXT` 菜单顺序受系统源码 `android/widget/Editor.java`（API 23+，本地 `android-36.1` 已核实）限制：内置操作 `CUT=4/COPY=5/PASTE=6/SHARE=7/SELECT_ALL=8`，所有第三方 `PROCESS_TEXT` 从 `100 + i` 起排且强制 `MenuItem.SHOW_AS_ACTION_NEVER`，无公开 API 可提前到系统按钮或第一页；`android:priority` 在第三方项之间的排序效果尚未真机反证。
## 7. 状态与待办
T-001 ✅已完成并验证 插件及实机启停。长待机未验证。
T-002 ✅已完成并验证 Android 界面图鉴：当前工作区源码离线构建 debug 包，在 Android 16 API 36 模拟器实拍 35 张，见 docs/ui-gallery。仅文档与截图，未改业务代码、未提交。已加入房间的管理员视图、更新公告弹窗、真机无障碍绿分与深色主题未采集。
T-003 ✅已完成并验证 Android V2 UI 与多套主题重构：默认跟随系统深浅色 + Android 12+ Material You 动态取色 + 9 套内置配色（晴空蓝/石板蓝/石墨灰/柔雾靛/温润岩/雾松绿/暮霭盐/烟梅紫/经典青）+ 外观与主题设置页；线性设备桥接首页、2×2 快捷入口、折叠指南、记录本地搜索筛选复制、设置语义健康状态、后台权限必要/可选分层、房间解散收纳至右上角 ⋮、插件紧凑列表+独立详情页、运行日志 13sp 等宽分级配色与搜索筛选/自动滚动。59 项单测全过，wuma_api36 模拟器浅/暗色实拍验证通过。真机（vivo）与已加入房间管理员视图未测。
T-004 ✅已完成并验证 阶段调研与记录。已复核 AOSP、vivo 文档、真机最小权限及布尔探针、模拟器升级和重启对照。仅文档入工作区，非产品功能交付。
T-005 ✅已完成并验证 统一敏感内容过滤开关、更新自恢复、`ACTION_PROCESS_TEXT`、可见磁贴发送卡片、Shizuku `UserService`（含 >256 KiB 管道流）与解耦 `ClipRelayUsb` 守护实现；65/65 单测、R8 Release、`ClipRelayUsb.dex` 编译、`wuma_api36` 模拟器回归及 **V2505A（OriginOS 7 / Android 17）全线真机验收**均已通过（`0.3.0-beta.6 (29)` + `Shizuku-Next v14.0.47-next`：`UserService` 绑定、普通 3/3、敏感 0/1、400 KB 大文本 1/1、同签更新零弹窗自动重绑；`ClipRelayUsb` 同签更新同 PID 重连、实时关开关 2/2、关闭零僵尸、`PROCESS_TEXT` 1/1）。未测项：真实控制中心磁贴卡片（未改用户 `sysui_qs_tiles`）与可信 Wi-Fi 开机自启。
T-006 🟡已实现未验证 macOS 客户端 V2 UI 重构与窗口/菜单栏修复（Stitch `3325009482158163125`，方案 B 极简分组菜单 + 暖纸/暗苔 `RelayTheme` + 主窗口 5 页卡片化与搜索筛选复制）：41+5 单测全过（收尾复跑通过）、`AppDelegate` 补齐 `installMainMenu()` 并显式设置 `isVisible = true` 与 `autosaveName = "ClipRelayStatusItem"`，恢复标准原生标题栏与固定宽 `HStack` 侧栏，`TransfersTab` 补充 `Picker` 回退 `Binding`，本机 `autoLightweightMinutes` 设为 `0` 保持菜单栏常驻；已替换 `/Applications/剪贴桥.app`（内嵌新版 `ClipRelayUsb.dex`，`codesign --verify` 通过）并连接现有 Rust 内核。待用户目视确认窗口拖动/顶栏菜单/图标常驻及按需开启「登录时自动启动」。
## 8. 会话记录
### S-20261219-0209｜插件框架和网络诊断
2026-12-19 02:09 Asia/Shanghai Codex GPT-6 main 382853c 完成。接手工作区干净。旧采集已停。Android 新增 Plugins、PluginPage、NetworkSession、NetworkProbe、NetSample、签名目录、测试和脚本，修改高级设置、服务与清单。make verify-android 与 assembleRelease 成功。覆盖安装后已验证安装、停止、重激活、数据增长、USB 文字增强 READY。未测本地文件选择器、真实 CSV 导出、物理拔线和长待机。下一步收集反馈。D-001 P-001。
同会话追加进展 02:22：版本、通知与日志需求。新增 android/version.properties、install-beta.py、PluginLog.kt 和测试，更新 AppUpdates、插件 UI、AGENTS.md 与决策 §23。55 项通过；正式签名 beta.1（24）实机安装成功，--plan 为 beta.2（25）。实测通知栏隐藏后仍采样、日志界面可见记录、USB 增强恢复 READY。日志导出和长期续航未实测。下次安装遵守 §23。
### S-20261225-1920｜安卓界面图鉴（只读盘点与截图交付）
2026-12-25 19:43 Asia/Shanghai Claude Code（Sonnet 5）main 382853c 完成。基于工作区现有未提交改动，未改业务代码。读取 MainActivity、PluginPage、TransferPage、QrScannerActivity、BackgroundGuide 等界面源码；用 Android Studio 自带 JDK 21 执行 ./gradlew :app:assembleDebug --offline 成功，产出 app-debug.apk（23 MB）。在无窗口 wuma_api36 模拟器（Android 16，1080×2400，420 dpi）安装 debug 包，用 uiautomator + adb input 逐页导航，exec-out screencap 实拍。为呈现已连接与日志状态，临时启动本机 target/debug/cliprelay-server（127.0.0.1:18099），通过 run-as 写入演示配置并用 debug 的 ClipboardProbeActivity 写入三条演示文本；无真实凭据。产出 docs/ui-gallery：index.html（自包含可交互画廊）、README.md（35 张清单与未覆盖状态）、screens/（35 张 1080×2400 PNG，应用内 31 张、系统界面 4 张）、boards/（封面与 7 张章节总览）。Playwright Chromium 验收：35 张全部加载、无控制台错误、灯箱点击/←→/Esc 正常、390px 视口无横向溢出。未采集：已加入房间后的管理员视图、更新公告弹窗与检查更新结果、选择后台运行方式与 Shizuku 弹窗、真机绿分、深色主题与相机取景。收尾已停止自启的模拟器与本地中转进程。下一步：用户查看图鉴；如需要，在真机或具备在线数据的环境补拍房间管理视图。
### S-20261227-0044｜Android V2 界面重构与多套主题引擎
2026-12-27 15:00 Asia/Shanghai Antigravity（Gemini Helium） main 382853c 完成。Stitch 完成 V1/V2 浅暗色及 9 套配色稿（项目 7130726173086439587，共 49 节点）。代码新增 Theme.kt、V2Components.kt、ThemeTest.kt、ic_plugins.xml，修改 Config.kt、MainActivity.kt、PluginPage.kt、res/values(-night)/relay_colors.xml。完成两轮真机反馈修复：① 将「插件」移入底部导航（控制 | 记录 | 插件 | 设置）并从高级功能移除重复入口；② Material You 动态取色下 `secondary` 固定语义绿（保留按钮随壁纸）；③ 针对 vivo V2505A（1440×3168 @ 640 dpi = 360 dp 宽）+ 宽手写体导致「接收」FilterChip 竖向折行问题，全站排查并为记录/日志/故障/插件/高级功能筛选条加 `horizontalScroll` 与 `maxLines = 1, softWrap = false`，同时为导航标签、状态胶囊、分段控件与色卡补齐防折行。经 `android/install-beta.py` 构建正式签名 `0.3.0-beta.4 (27)`（59/59 单测 + lintVital + R8）覆盖安装并真机截屏验证记录/插件/设置页排版正常、无崩溃，`version.properties` 已更新为 `beta=4 / code=27`。

### S-20261227-1531｜Android 后台剪贴板可行性调研（暂停）
2026-12-27 15:34 Asia/Shanghai Codex（GPT-6） main 382853c 部分完成。按用户指示暂停并记录成果。新增 [研究报告](android-clipboard-research.md)，同步 docs/COLLAB.md、HANDOFF.md。未改业务代码、版本、既定决策或用户已有实现，未提交。工作区已有 V2 与插件改动。

已查 Android Developers、AOSP、vivo 开放平台和 OriginOS 资料。工作区隔离副本离线构建，`:app:testDebugUnitTest` 59/59。V2505A 两个独立探针已卸载，无正文读写，未重启手机或切换输入法。API 28、36、37 模拟器对照范围见报告。API 37 临时接收器可在更新后触发普通重连，静默复制仍 0/3。P-003、P-004。模拟器和本地计数服务均已停止。

T-004、T-005。保留现用输入法优先。Shizuku 停在实验客户端授权提示，未验证更新重绑及无线开机恢复，未在真机测试。恢复任务时先看报告第 6 节，未经新指示不继续实验、改代码或操作手机。

### S-20261227-1538｜Android 后台剪贴板免重授权深度调研与改造落地
2026-12-27 16:36 Asia/Shanghai Antigravity（Gemini Helium） main 382853c 完成（代码与模拟器验证完成，待真机验收）。完成 AOSP Android 17 `ClipboardService`/`AdbDebuggingManager`/`LogcatManagerService` 源码核查、vivo `doc/959,964,1010,1015` 原文核对、V2505A 只读权限持有者扫描及两轮冷启动独立复核（报告复核 + 代码复核）。按用户确认实施 [decisions.md §24](decisions.md)：
- 新增：`SensitiveClipPolicy.kt`、`PackageReplacedReceiver.kt`、`ProcessTextToRelayActivity.kt`、`IShizukuClipSink.aidl`、`IShizukuClipMonitor.aidl`、`ShizukuClipService.java`（含 >256 KiB `ParcelFileDescriptor` 管道）、`ShizukuSync.kt`、`SensitiveClipPolicyTest.kt`。
- 修改：`Config.kt`（默认开启 `skipSensitive` 与 `paused` 持久化、`isSameBoot`）、`ClipboardIO.kt`（`FocusedClip.SkippedSensitive` 防误抢焦）、`ClipboardWatcher.kt`（统一增强态与 `TileSyncResult`）、`OverlayReader.kt`、`SyncNowActivity.kt`（可见底部发送卡片 + `WindowInsets` + 跟随主题）、`BootReceiver.kt`、`RelayService.kt`（`MY_PACKAGE_REPLACED` / 临时 FGS 唤醒回退 / `onDestroy` 释放 USB）、`ClipRelayApp.kt`（尽早注册 Shizuku Binder 监听）、`UsbSync.kt` & `android/usb/ClipRelayUsb.java`（`0/1/2/3` 控制字节、异步 worker、真实断连关 socket、退避 10 分钟超时与拒绝退出）、`SyncHealth.kt`、`MainActivity.kt`（常用设置新增统一敏感开关；高级功能新增互斥 Shizuku/USB 增强开关）、`AndroidManifest.xml`、`proguard-rules.pro`、`SyncHealthTest.kt`、`docs/decisions.md`、`docs/android-clipboard-research.md`。
- 验证：`android/usb/build.sh` 编译通过（11K）；`./gradlew :app:testDebugUnitTest :app:assembleRelease :app:assembleDebug` 成功（65/65 单测通过，0 失败/跳过，R8 `seeds.txt` 已确认保留 `ShizukuClipService` 与 `onLargeText`）；`wuma_api36` 模拟器端到端验证通过：`PROCESS_TEXT` `1/1`、解耦 USB 跨更新同 PID `5/5`、切开关放行敏感 `2/2`、关闭即退出无僵尸；Shizuku `5/5` 过滤、UI 实时切开关 `2/2`、跨更新免弹窗自动重绑 `5/5`、400 KB 大文本管道 `1/1`；截图确认通知栏与页面排版正常。模拟器与本地 WS 计数器已关闭。
- 17:17–17:24 追加完成：① 按用户授权从 GitHub Releases 下载官方 `rushiranpise/Shizuku-Next v14.0.47-next`（SHA-256 `4430a6ec...7196` 校验一致），卸载原版 Shizuku v13.5.4 并安装启用；V2505A 真机实测 `libshizuku.so` 一次启动成功（`pid 28306`），ClipRelay 零代码改动弹出授权框并绑定 `com.loez.cliprelay:clip_enhancer`（通知 `id=104`），同签名重装 `beta.6` 后零弹窗自动重绑（`28726`→`29391`）；临时 `ClipSynth`（`IClipboard` 反射，测完已删）写入普通 `3/3`、敏感 `0/1`、**400 KB 大文本 `1/1`（390.6 KB）** 全部直达 Mac。② 按用户选定的 Stitch **方案 B（极简分组菜单）** 落地 macOS 客户端 V2 UI：新增 `apps/macos/Sources/ClipRelayMenuBar/RelayTheme.swift`，重构 `MenuController.swift`（彩色状态点、勾选式暂停/恢复、最近 3 条可点击复制记录、图标与红色退出项）、`MainWindow.swift`（`900×620` 暖纸/暗苔侧栏 + 桥接主状态卡 + 记录搜索/筛选/复制 + 3 步横向引导 + 卡片化房间/设置/故障日志）与 `TransfersTab.swift`，仅将 `HistoryFormatter.truncate`/`bytesLabel` 改为 `public`。
- 17:24–2026-12-31 01:50 收尾追加：① 替换 `/Applications/剪贴桥.app`（仅重启菜单栏 UI，不碰 Rust 内核 `cliprelay` PID `96913`），`AppDelegate` 补齐 `installMainMenu()`（`剪贴桥 / 编辑 / 窗口`）、`isVisible = true` 与 `autosaveName = "ClipRelayStatusItem"`，本机 `autoLightweightMinutes` 设为 `0` 常驻菜单栏。② 经 `/usr/bin/log` 定位并修复 macOS 27.2.1 窗口拖不动与放大菜单栏残留（改用标准 `[.titled, .closable, .miniaturizable, .resizable]` + `titlebarAppearsTransparent = false` + `HStack` 侧栏 + `TransfersTab` `Picker` 回退 `Binding`）。③ 沉淀 `.agents/skills/cliprelay-device-qa/SKILL.md`、`AGENTS.md` 短指针及全局 `stitch-fixed-canvas` skill。④ 对齐版本 `0.3.0 (30)`（`Cargo.toml`、`android/version.properties`、`build-app.sh`、`README.md`），通过 `make verify`，提交推送 `main` 与 `v0.3.0`（`e338209`，排除 18 MB `docs/ui-gallery/`）；适配 `software-hub/scripts/cliprelay.mjs`（读取 `version.properties` + 传 `JAVA_HOME`/`ANDROID_HOME`）及 `publish.mjs` 打印错误 cause，双渠道发布 `v0.3.0` 并回读校验通过：Android APK `f6dd0d7d...14c7`（11,651,086 B）、macOS Zip `94fea9f2...8f96`（4,803,137 B）两端及 `SHA256SUMS.txt` 完全一致。⑤ 更新 GitHub 仓库说明/Homepage/Topics；新建 `docs/AI_DEPLOY.md`（含 VPS Docker、国内服务器本机下载 + `scp`、无域名/无服务器局域网 `ws://` 及免费隧道/容器方案）与中英分离 README（默认中文 `README.md` + `README.en.md`），推送至 `main`（`cc1b8a2` → `461cbee`，按用户要求仅保留替代部署细节在 `AI_DEPLOY.md`）。⑥ 查明 `ACTION_PROCESS_TEXT` 顺序受 `Editor.java`（`100 + i` + `SHOW_AS_ACTION_NEVER`）限制（P-007）。待办：用户继续优化项目后再推广、`software-hub` 本地 4 提交按需推送、macOS 手感目视确认及磁贴/`Shizuku-Next` 开机自启实测。D-002 P-003 P-004 P-005 P-006 P-007。

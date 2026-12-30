# Android 后台剪贴板同步调研与验证记录

2026-12-27 · **已完成补充实证并获准按 [decisions.md §24](decisions.md) 落地** · 基于 main `382853c` 及当时未提交的 Android V2 工作区，`0.3.0-beta.4 (27)`，minSdk 26，targetSdk 36。所有前期实验变体均在仓库外构建。

## 先看结论

用户优先保留现有输入法，希望首次同意后升级和重启都能自行恢复。要分别验收三个结果：**同步服务已联网、手机有资格读取新复制、每次新复制确实发出**。第一项成功时，后两项仍可能失败。

- **能改进的部分**是普通同步的恢复。项目已有开机接收器。Android 17 模拟器中，为临时副本添加应用更新广播接收器后，更新能唤起进程并重连。随后其他应用静默复制 3 次，仍为 0 次发送。
- **仍缺的部分**是原键盘不变时，普通应用持续读取其他应用复制内容的资格。现有证据没有支持普通用户一次授权、跨更新和重启、无交互覆盖全部复制的公开方案。这个结论限定于已查公开接口和测试条件，不能排除厂商私有合作能力。
- **目前优先方案**是保留键盘，自动恢复普通连接和接收，手机发送优先用系统分享或点一次磁贴，在可见界面完成明确粘贴。保留 USB 为自选增强并说明有效期。若必须全自动，另行评估与用户正在用的默认输入法合作。Shizuku 尚处于实验阶段。
- **先处理隐私风险。** 用合成敏感标记样本模拟复制，当前 USB 增强未发送，普通轮询和默认输入法实验均出现发送。不要为了提高覆盖率直接打开全量轮询。

## 1. 为什么需要再次激活

| 环节 | 已核对的项目实现 | 后果 |
|---|---|---|
| Mac 启动 | [USBActivation.swift](../apps/macos/Sources/ClipRelayCore/USBActivation.swift) 第 5–42 行通过 USB ADB 临时送入 DEX，启动独立 Shell 进程 | 这次操作没有给剪贴桥包授予永久后台读取权限。即使电脑的调试信任仍在，也需要存活的辅助进程 |
| 手机同意 | [UsbSync.kt](../android/app/src/main/java/com/loez/cliprelay/UsbSync.kt) 第 22–84、109–177 行，用户开启后有 120 秒握手窗口，校验对端 UID，持有本次连接 | 窗口限制的是初次握手，已建立的连接并不会每两分钟到期。恢复时历史标记只用于提示 |
| 数据通道 | [ClipRelayUsb.java](../android/usb/ClipRelayUsb.java) 第 21–151 行，用 Shell 身份监听，Binder 双向核验后传递本地套接字描述符，遇到 EOF 退出 | 手机重启会结束进程。覆盖更新可终止宿主，使描述符关闭，辅助进程随之退出。普通服务重建无法复用旧连接 |
| 回退 | [ClipboardWatcher.kt](../android/app/src/main/java/com/loez/cliprelay/ClipboardWatcher.kt) 第 62–86 行停止监听时也停止增强。[决策 §21、§22](decisions.md) 要求增强会话结束后不静默重启，插件不能接触剪贴板 | 服务重建、配置切换也应检查增强状态。不能把上次用过当作长期同意，不能借网络插件补齐 |

覆盖更新和设备重启中的失效均在模拟器复现。V2505A 只做了更新后的状态观察，没有重演用户手机上的升级过程。**不能从这次现象推断 USB 调试信任、无障碍或所有系统权限被清空。**

普通模式另有两类限制。[RelayA11yService.kt](../android/app/src/main/java/com/loez/cliprelay/RelayA11yService.kt) 第 21–141、264–307 行识别复制按钮、提示和窗口事件，遇到无提示的程序写入可能完全没有信号。[OverlayReader.kt](../android/app/src/main/java/com/loez/cliprelay/OverlayReader.kt) 第 43–80、120–145 行尝试临时获取窗口焦点，存在打断输入的风险。[ClipboardWatcher.kt](../android/app/src/main/java/com/loez/cliprelay/ClipboardWatcher.kt) 中可选轮询只看当时的值，[Config.kt](../android/app/src/main/java/com/loez/cliprelay/Config.kt) 中默认关闭。无障碍、前台服务、悬浮窗和通知监听均不能单独证明后台读权限成立。

## 2. 平台和厂商依据

### Android

1. [Android 10 隐私变更](https://developer.android.com/about/versions/10/privacy/changes#clipboard-data) 与 [ClipboardManager](https://developer.android.com/reference/android/content/ClipboardManager) 说明，从 API 29 起，普通第三方应用读取时需拥有焦点或为默认输入法。没有资格时可能返回空或 false。调低 targetSdk 不能据此获得豁免。
2. Android 17 AOSP 的 [ClipboardService 读取判断](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/clipboard/ClipboardService.java#1363) 检查后台权限、默认输入法包名、焦点、特定系统身份和 AppOps。[监听通知分发](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/clipboard/ClipboardService.java#1092) 也检查读资格。注册成功不保证收到回调。普通写入没有同样的焦点门槛，仍受系统策略、AppOps、进程和连接状态影响。锁定状态另有检查。
3. [系统清单](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/core/res/AndroidManifest.xml#9057) 将 `READ_CLIPBOARD_IN_BACKGROUND` 定义为 `signature|role`。[Shell 清单](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/packages/Shell/AndroidManifest.xml#361) 与[系统角色配置](https://android.googlesource.com/platform/packages/modules/Permission/+/refs/heads/android17-release/PermissionController/res/xml/roles.xml#1120) 解释了身份差异。系统文本智能角色有系统应用限制，不能当成普通权限申请。API 33 的无障碍 [FLAG_INPUT_METHOD_EDITOR](https://developer.android.com/reference/android/accessibilityservice/AccessibilityServiceInfo#FLAG_INPUT_METHOD_EDITOR) 也不会把应用设为默认输入法。
4. [Android 17 兼容性定义 §9.8.7](https://source.android.com/docs/compatibility/17/android-17-cdd#9_8_7_clipboard_access) 约束设备实现。[系统日志访问](https://source.android.com/docs/core/tests/debug/understanding-logging)及 [LogcatManagerService](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/logcat/LogcatManagerService.java#424) 表明日志访问另有控制。日志信号、`READ_CLIPBOARD: allow`、`WRITE_SECURE_SETTINGS` 和前台服务通知都不替代系统的焦点或身份检查。

### vivo 与 OriginOS

- vivo 开放平台[《读取剪贴板权限使用及申请标准》](https://dev.vivo.com.cn/documentCenter/doc/959)第 2、3 节要求说明目的及前台场景，第 4 节允许对其他场景提交评估，第 5 节明确把退到后台持续监测、读取列为无效场景。不能把第 4 节作为可上架保证。另见[权限审核说明](https://dev.vivo.com.cn/documentCenter/doc/1015)第 3.2.6、3.2.10、3.2.12 节。商店审核规则和设备运行时检查需分别满足。
- [粘贴控件适配指南](https://dev.vivo.com.cn/documentCenter/doc/964)列出 OriginOS 6（基于 Android 16）及以上支持。控件嵌入可见页面，用户点击后取得当前内容，适合明确粘贴，不提供持续订阅。本项目尚未接入。另查了 [vivo Android 17 适配资料](https://dev.vivo.com.cn/documentCenter/doc/1010)，未找到普通应用长期后台读取的公开授权入口。
- [vivo 官方后台运行说明](https://kefu.vivo.com.cn/robot/imgmsgData/799ea11757694d8686c8003e5864c190/index_1.html)与[后台联网说明](https://kefu.vivo.com.cn/robot/imgmsgData/4ec81ca5ab19401687347b14173c9608/index_1.html?t=1)可用于排查自启动、后台耗电限制和网络。不同版本入口可能变化，未核定 OriginOS 7 的完整菜单路径。这些开关只改善运行条件。
- 若走 Google Play，还需按[无障碍 API 政策](https://support.google.com/googleplay/android-developer/answer/10964491?hl=zh-Hans)复核 [isAccessibilityTool 声明](../android/app/src/main/res/xml/relay_a11y_config.xml)、用途说明和用户同意。通用同步工具不应自行视为残障辅助工具。隐藏夺焦、后台日志和 Shell 方案都不应作为已通过商店审核的承诺。

## 3. V2505A 真机结果

设备为 OriginOS 7，Android 17 / API 37，安全补丁 2026-11-01，主用户。未重启、未更换输入法、未覆盖安装剪贴桥、未修改系统设置。经同意先后安装两个独立、无联网权限的探针，均已卸载并确认包路径消失。未读取剪贴板正文，未写入剪贴板。

| 检查 | 观察 | 能得出的结论 |
|---|---|---|
| 剪贴桥版本 27 的现场状态 | ADB 可用，普通同步、无障碍、通知监听服务存在，未发现 `cliprelay-usb`。通知、开机、写安全设置权限仍在，读写剪贴板及悬浮窗 AppOps 显示允许 | 普通服务与 USB 增强分离。单次快照无法说明是谁启动了服务 |
| 仅声明权限，无代码 | `com.vivo.permission.clipboard.CLIPBOARD_READ` 获授。相同前缀的 `SUP_CLIPBOARD`、`SUPER_CLIPBOARD` 未获授。系统 `android.permission.READ_CLIPBOARD_IN_BACKGROUND` 未获授，针对探针的授予尝试返回 `managed by role` | 普通声明和普通 ADB 授予没有拿到后台特权 |
| 仅请求 vivo 普通读取权限，调用 `hasPrimaryClip()` | 权限已获授。有焦点时 true，退回桌面后约 250 ms、850 ms 两次无焦点均为 false | 该权限没有让本次探针在后台持续看见剪贴板。布尔探针无法验证正文，也不能单凭 false 认定剪贴板被清空 |

> 能力排查：① 文档 [AOSP ClipboardService.java](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/clipboard/ClipboardService.java#1363) 与 [vivo 权限标准](https://dev.vivo.com.cn/documentCenter/doc/959) ② API level 29 起普通应用受焦点或默认输入法限制 ③ 最小声明已验证 V2505A 仅获 vivo 普通权限，后台布尔探针两次均为 false。

## 4. 现有项目的隔离对照

工作区副本离线构建 Debug，`:app:testDebugUnitTest` 59 项通过，0 失败、0 跳过。各版本号只用于隔离模拟器的同签覆盖，未修改项目版本或正式签名。使用独立写入器、合成文字和本机回环 WebSocket 计数器，仅统计具备密文字段的 `push` 帧。**表中分数为发出帧数 / 测试写入或触发数**，并非 Mac 已粘贴，也不是长期成功率。静默写入不点击复制、不发应用提示，连续样本常用间隔 450 ms。

| 环境与输入条件 | 观测结果 |
|---|---|
| Android 9 / API 28 | 原 Debug 在 48 MiB Java 堆上内存不足。只在副本启用较大堆，保持加密参数，普通模式静默写入 5/5。不能据此声称原包在低内存设备通过 |
| Android 16 / API 36，前台服务与 AppOps 允许 | 未开无障碍时静默 0/3。开启无障碍后，复制按钮 1/1、应用复制提示 1/1、静默 0/1 |
| API 36，原 USB 辅助程序，模拟器传输 | 激活后静默 5/5，敏感标记 0/1。同签 27→28，系统终止旧进程，无障碍重新带起应用，约 2.9 秒重连，增强消失，静默 0/3，复制按钮 1/1 |
| API 36，再次激活后重启 | 重启前 2/2。重启后普通服务恢复，历史激活标记和写安全设置权限仍在，辅助进程消失，静默两轮 0/3、0/5，复制提示 1/1 |
| API 36，开启约 3 秒轮询 | 快速静默写入仅 1/5。单独的敏感标记样本也发出 1/1，需优先排查 |
| Android 17 / API 37，保留键盘，未开无障碍、通知监听或磁贴 | 普通模式静默 0/5，有系统拒读记录。原逻辑同签 27→28 后旧进程因更新退出，约 33 秒观察期内没有新进程。不能外推为永远不恢复 |
| API 37，临时更新接收器 | 手动打开一次恢复对照条件，28→29 后系统通过广播启动进程，收到 `MY_PACKAGE_REPLACED`，约 1.37 秒重连，静默仍为 0/3。现有 Application 创建时也会检查恢复，不能单独归功于接收器内的启动调用 |
| API 37，USB 与开机 | USB 就绪后静默 5/5，模拟器重启后 0/5。移除磁贴且未启用无障碍和通知监听，再次重启可见系统由 `BootReceiver` 拉起普通服务并重连 |
| API 37，临时输入法组件 | 仅启用但不选为默认时 0/4。设为默认后 5/5，同签 30→31 更新后 5/5，重启后 5/5，切回原键盘后 0/3。默认状态下敏感标记发出 1/1。只验证系统身份，实验组件没有可用键盘功能 |
| API 36 / 37，用户触发入口 | 两个版本的磁贴触发和显式文本分享各测一次，各有一帧。验证入口可用，不证明无交互捕获或所有厂商界面兼容 |

模拟器使用调试镜像，USB 实验沿用项目辅助程序与激活流程，仅替换连接模拟器所需的传输选择。模拟器重启、虚拟无线网络、调试签名均不能代替零售机验证。V2505A 未测试完整数据链路、强行停止、真实覆盖更新、重启或长时间待机。

## 5. 方案取舍

| 方案 | 首次操作及版本 | 更新 / 重启后的行为 | 当前判断 |
|---|---|---|---|
| 普通连接恢复 + 分享、磁贴、可见粘贴 | 项目 API 26+，开启同步与所需通知，按需添加磁贴。OriginOS 控件按支持版本接入 | 连接可尝试自动恢复。手机外发仍需用户选择分享或触发粘贴，无需电脑 | 保留键盘，最适合优先交付。明确区分接收、手动发送和自动发送 |
| 现有无障碍、悬浮窗、可选轮询 | API 29+ 需用户分别开放特殊访问 | 开关保留也可能漏掉静默复制，可能干扰输入、耗电或触发审核问题 | 仅作已知限制的兼容路径，不能承诺全量 |
| USB 文字增强 | 项目 API 29+，手机确认，Mac ADB 激活 | 重启或宿主更新结束当前会话，需重激活 | 保留为自选模式，文字有效，图片另走普通路径 |
| 声明权限、AppOps、写安全设置、读日志 | 授予条件各异 | 授权可仍在，焦点和系统身份判断继续有效 | V2505A 和模拟器均有反例，不作为完整方案 |
| 真实默认输入法或与现用键盘合作 | 用户选定可信输入法。API 29+ 有默认输入法例外 | API 37 实验中同签更新和重启均保留。换回其他输入法后资格消失 | 只有默认输入法包享有例外。合作需要键盘端明确同意和安全交付，不能把资格转授给独立应用 |
| Shizuku 非 Root 模式 | Android 11+ 可无线配对，管理器 13.6.0 的有条件自启面向 Android 13+ | 客户端授权、管理器服务运行、应用重绑是三个条件。重启恢复受网络与调试策略影响 | 高级实验，尚未验证整链路，不作为普通用户默认方案 |

**Shizuku 的暂停点。** [当前 GuardGrant.kt](../android/app/src/main/java/com/loez/cliprelay/GuardGrant.kt) 仅借用 Shizuku 授予写安全设置权限，没有持续剪贴板服务。[官方入门](https://shizuku.rikka.app/zh-hans/guide/setup/)需结合 [v13.6.0 发布说明](https://github.com/RikkaApps/Shizuku/releases/tag/v13.6.0)和[启动接收器源码](https://github.com/RikkaApps/Shizuku/blob/v13.6.0/manager/src/main/java/moe/shizuku/manager/receiver/BootCompleteReceiver.kt#L31-L86)阅读。自动尝试涉及主用户、上次 ADB 启动、管理器自身写安全设置权限、既有配对和可信无线网络。源码等待约 3 秒发现服务，还会改动全局调试开关和 ADB 授权过期设置。不能只看配对成功就承诺重启恢复。

隔离 API 36 模拟器完成管理器无线配对并启动，看见实验客户端请求授权的对话框。API 37 模拟器已通过 ADB 启动管理器服务。**停在授权及后续验证之前**，没有证明客户端监听、更新重绑、无线开机恢复或无网络回退。未在真机安装或配置 Shizuku。本次模拟器及本地计数服务均已关闭。

## 6. 恢复研究后的优先事项（尚未实施）

1. **先统一敏感内容保护。** 对照 [ClipboardIO.kt](../android/app/src/main/java/com/loez/cliprelay/ClipboardIO.kt) 第 65–117 行与 USB 过滤逻辑，覆盖文字、图片、轮询和增强路径。在读取前和取得实际数据后检查敏感标记，锁屏、暂停、撤销同意时停止，激活后不补发旧内容。加合成用例验证敏感样本零发送。参见 [Android 安全剪贴板指南](https://developer.android.com/privacy-and-security/risks/secure-clipboard-handling)。
2. **将普通恢复与增强资格分开。** 在 [Manifest](../android/app/src/main/AndroidManifest.xml) 增加非导出 [MY_PACKAGE_REPLACED](https://developer.android.com/reference/android/content/Intent#ACTION_MY_PACKAGE_REPLACED) 接收器。与 [BootReceiver](../android/app/src/main/java/com/loez/cliprelay/BootReceiver.kt)、[ClipRelayApp](../android/app/src/main/java/com/loez/cliprelay/ClipRelayApp.kt)、[RelayService](../android/app/src/main/java/com/loez/cliprelay/RelayService.kt) 复用幂等恢复逻辑。区分同次开机更新与跨重启，持久化暂停状态，尊重开机开关、主动停用和撤权。等用户首次解锁后再访问凭据。分别展示连接、接收、发送方式和增强是否就绪。遵守[前台服务启动限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)、[服务类型](https://developer.android.com/develop/background-work/services/fgs/service-types#special-use)和[受限电池模式](https://developer.android.com/about/versions/13/behavior-changes-13)。广播豁免不能保证厂商必定拉起，也不能覆盖强行停止。
3. **保留键盘，减少手动步骤。** 优先复用 [ShareToRelayActivity](../android/app/src/main/java/com/loez/cliprelay/ShareToRelayActivity.kt) 接收[系统分享](https://developer.android.com/training/sharing/receive)。将 [磁贴](../android/app/src/main/java/com/loez/cliprelay/ClipRelayTileService.kt) 的 [临时焦点页面](../android/app/src/main/java/com/loez/cliprelay/SyncNowActivity.kt) 改为用户能看见的发送界面，评估 vivo 粘贴控件。自动接收与手机主动发送分开测试。
4. **如继续高级实验，先在隔离环境补证。** 分别检查 [Shizuku Binder 生命周期](https://github.com/RikkaApps/Shizuku-API)、同签更新、可信 Wi-Fi 开机、离线开机后联网和主动撤权。逐项记录服务存活、客户端授权、是否重新绑定、合成事件计数及是否需要操作。若考虑[默认输入法](https://developer.android.com/develop/ui/views/touch-and-input/creating-input-method)，只评估真实键盘或正式合作。用户优先保留现用键盘。任何新的真机安装、重启、切换输入法或改动调试设置均需另行授权。

## 7. 2026-12-27 补充核查与隔离模拟器实测

1. **AOSP 与 vivo 官方原文补齐**：核对 Android 17 `ClipboardService.clipboardAccessAllowed`（L1363–1451）全部 6 条读取放行分支、`LogcatManagerService` 60 秒一次性确认过期、`AdbDebuggingManager` 可信 Wi-Fi BSSID 限制及 Shizuku v13.6.0 `BootCompleteReceiver` 修改 `adb_allowed_connection_time=0L` 的全局安全代价；抓取 vivo `doc/959`、`doc/964`、`doc/1010`、`doc/1015` 原文，确认 `SecurityPasteView.aar` 为厂商闭源二进制，因 `AGPL-3.0-or-later` 兼容约束不并入主构建。
2. **V2505A 真机只读扫描**：`pm list permissions -f` 与 `dumpsys package` 确认 `READ_CLIPBOARD_IN_BACKGROUND`、`SUPER_CLIPBOARD`、`SUP_CLIPBOARD` 均为 `signature` 级，机上仅 vivo 系统预装包（如 `com.vivo.pcsuite`、`com.vivo.easyshare`、`com.vivo.safecenter` 等）及 `com.android.shell` 持有，零第三方应用持有。
3. **`wuma_api36`（API 36.1）隔离实测**：
   - **解耦 `uid=2000` Shell 守护跨同签更新**：去掉 EOF 主动退出并配合 `MY_PACKAGE_REPLACED` 重连握手后，v1→v2 同签覆盖安装 `uid=2000` 进程存活，约 1.0s 免交互重连，静默复制 `5/5`、敏感标记样本 `0/1`。
   - **Shizuku v13.6.0 `UserService` 生命周期（推进 T-005）**：ADB 启动 `shizuku_server` 后首次点击一次允许，v1 静默 `5/5`、敏感 `0/1`；v1→v2 同签更新无弹窗约 353ms 自动重绑新版 `UserService`，静默 `5/5`、敏感 `0/1`；模拟器重启后 `/data/user_de/0/com.android.shell/shizuku.json` 保留授权，未启动 Shizuku 前静默 `0/3`，重新拉起 `shizuku_server` 后免重授权约 580ms 自动重绑，静默 `5/5`、敏感 `0/1`（单次复制存在系统双回调，须保留内容哈希去重）。可信 Wi-Fi 开机自启与 OriginOS 7 真机稳定性待真机验收补齐。
   - **`ACTION_PROCESS_TEXT` 显式调用**：更新后与重启后均 `1/1` 零权限投递。

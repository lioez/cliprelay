# 剪贴桥 (ClipRelay for Android)

Android 客户端：后台读系统剪贴板 → XChaCha20-Poly1305 加密 → 走 wss 发给
ClipRelay 中转；收到其他设备的密文 → 解密 → 写回剪贴板。与桌面端
（Rust CLI + macOS 菜单栏）共用同一套 v1 协议与密钥派生。

- 包名：`com.loez.cliprelay`
- minSdk 26 / compileSdk 36 / targetSdk 36
- Kotlin + Jetpack Compose (Material 3) + OkHttp WebSocket + Bouncy Castle 1.78

## 保活：划掉最近任务后仍然存活（2026-12-10 实测）

机制：**通知使用权（NotificationListenerService）**。系统会 bind 这个服务
（dumpsys 里 uidState=PER / PROC_STATE_PERSISTENT），vivo 的划卡清理杀不到持
有该绑定的进程——这与 GKD 靠无障碍服务被系统 bind 是同一个道理。

实测（vivo V2366HA / Android 17，划掉卡片，每 2 秒采样 30 秒）：

| 时间 | pid | 最近任务 | 中转 online_devices |
| --- | --- | --- | --- |
| 划掉前 | 14591 | 1 | 2 |
| t=2s | 14591 | 0 | 2 |
| t=30s | 14591 | 0 | 2 |

划掉后仍在后台收到内容：日志 `23:44:25 收到来自 desktop 的加密内容 → 已写入剪贴板（接收）`。

### 仍然做不到的

**进程被强杀/强制停止后不会自动回来**。实测 `kill -9` 后 36 秒内进程未恢复，
dumpsys 显示恢复广播 `dispatchTime=--`（排队但 vivo 不派发）。同类方案
（AlarmManager 看门狗、onTaskRemoved 广播）都会被同一策略挡住。要覆盖这种情况只能：
vivo 设置里允许「自启动 / 后台活动」；无障碍服务（GKD 同款保活路径）已实现并完成实测。

### 需要用户在手机上开启

- 设置 → 通知与状态栏 → 通知使用权 → 勾选「剪贴桥」（本机用 adb 代开：
  `adb shell cmd notification allow_listener com.loez.cliprelay/.NotificationWatchService`）
- vivo 设置 → 应用管理 → 剪贴桥 → 自启动 / 后台活动（覆盖强杀场景）

### 无障碍服务（GKD 同款，2026-12-11 实测）

GKD 的 release APK（li.songe.gkd 1.12.1，从手机 pull 下来拆的）里，保活相关的全部物料只有：

```xml
<service android:name="com.google.android.accessibility.selecttospeak.SelectToSpeakService"
    android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"
    android:exported="false">
  <intent-filter><action android:name="android.accessibilityservice.AccessibilityService"/></intent-filter>
  <meta-data android:name="android.accessibilityservice" android:resource="@xml/..."/>
</service>
```

a11y 配置（资源名被 R8 混淆成 res/Fr.xml）：
`accessibilityEventTypes=0x820`、`notificationTimeout=100`、`accessibilityFlags=0x53`、
`canRetrieveWindowContent=true`、`canPerformGestures=true`、`canTakeScreenshot=true`。

用户手机上 GKD 的系统页显示：**自启动关、关联启动关、悬浮窗关、锁屏显示关**，仍然划卡不死。
机制就是：系统 `bindService(BIND_FOREGROUND_SERVICE_WHILE_AWAKE)` 持有 a11y 服务，
进程被抬到 `PROC_STATE_PERSISTENT`，vivo 的清理杀不到；再加 1×1 的
`TYPE_ACCESSIBILITY_OVERLAY`（不需要 SYSTEM_ALERT_WINDOW）。

我们照抄了这条路径（能力声明取最小：`canRetrieveWindowContent=false`、不读屏幕），实测：

| 检查 | 结果 |
| --- | --- |
| a11y 绑定 | `ServiceRecord{... .RelayA11yService} ... uidState=PER code:PROC_STATE_PERSISTENT isBindService:true` |
| 悬浮窗 | `cliprelay-keepalive-a11y type=2032`（ACCESSIBILITY_OVERLAY），1×1、alpha 0.01 |
| 划掉任务 | tasks 1→0 后 pid 不变、前台服务仍在、中转 online_devices=2，连续 30 秒 |
| 划掉后收内容 | 日志 `00:02:30 无障碍服务已连接（系统 bind）` → `00:02:41 已写入剪贴板（接收）：a11y 模式后台接收 00:05` |


### 无通知模式（2026-12-11）

GKD 默认不开前台服务（enableStatusService=false），我们照抄：新增「常驻通知（前台服务）」开关，
默认值 = 无障碍已启用则关、否则开。关闭后 RelayService 完全不调用 startForeground。

实测（a11y 绑定 + 无通知模式，划掉任务后每 2 秒采样 20 秒）：

| 时间 | pid | 最近任务 | 通知条数 | online_devices |
| --- | --- | --- | --- | --- |
| 划掉前 | 27439 | 1 | 0 | 2 |
| t=3s | 27439 | 0 | 0 | 2 |
| t=11s | 27439 | — | — | 2 |
| t=16s | 27439 | — | — | 2 |

划掉后仍收到内容：`00:17:26 收到来自 desktop 的加密内容 → 已写入剪贴板（接收）`。

判断"有没有通知"要用 `dumpsys notification | grep -c "NotificationRecord.*pkg=com.loez.cliprelay"`，
直接 grep pkg= 会把 AppSettings/channel 元数据也算进去。

### vivo：无障碍开关自己弹回

根因是 vivo 对侧载应用的「受限制的设置」被拒（`appops get ACCESS_RESTRICTED_SETTINGS` 显示 rejectTime）。
两条解法：

- 用户手动：设置 → 应用 → 剪贴桥 → 右上角 ⋮ → **允许受限制的设置**，再回去开无障碍；
- adb：`adb shell appops set com.loez.cliprelay ACCESS_RESTRICTED_SETTINGS allow`。


### 后台检测剪贴板：三条通路实测与兜底（2026-12-11）

真机诊断（App 在后台、a11y 已绑定）结论：**三条通路都读不到剪贴板**。

~~~
[诊断][a11y] #7 读取=null      ← 无障碍上下文也不行
[诊断][poll] 读取=null         ← 普通轮询也不行
（把 App 拉回前台后立刻变成 len=17）
~~~

logcat 通道受 Android 16/17「一次性授权」限制，OnPrimaryClipChangedListener 后台不回调。
因此最终方案是**连续轮询 + 悬浮窗抢焦点**：

- 屏幕点亮、App 不在前台、未暂停时，每 2 秒用 1×1 可聚焦浮层读一次（<300ms，读完移除）；
- listener 一旦回调，立刻补读一次（300ms 冷却），与轮询互补；
- 设置页可关闭（关闭后只剩事件驱动，vivo 后台基本检测不到）；
- 屏幕熄灭 / 暂停 / App 在前台：不轮询。

实测（App 后台，设置搜索框连续复制，间隔约 2 秒）：

~~~
00:34:04  push {"k":"text","t":"fastcopy-C"}
00:34:06  push {"k":"text","t":"fastcopy-D"}
~~~

Mac 侧 cliprelay history 同时出现 C 与 D（各 10B，来自 android-phone），剪贴板为最新一条。

### 每次装新包要重新开无障碍

adb install -r 覆盖安装后，vivo 会把本应用的无障碍条目移除（系统页上的开关会自己弹回）。
重装后到「设置 → 无障碍 → 剪贴桥」重新打开一次；同时确认「允许受限制的设置」是开着的。

### 无障碍开关"打开又自己关掉"的两层原因（2026-12-11 定案）

第一层：点开关后系统会弹红色确认框「…请求监控和控制设备」，必须点**允许**；按返回等于取消。

第二层（更隐蔽）：点允许后功能确实生效，但**从无障碍页面退出时 vivo 会把它抹掉**。实测：

~~~
开启后立刻：  Enabled services = {{com.loez.cliprelay/...RelayA11yService}
按两次返回：  Enabled services = {{li.songe.gkd/...}}        ← 我们被移除
~~~

GKD 之所以不丢：它有 android.permission.WRITE_SECURE_SETTINGS（granted=true），
被抹掉后自己写回。我们照做：

1. 清单声明 WRITE_SECURE_SETTINGS，用户执行一次
   ~~~bash
   adb shell pm grant com.loez.cliprelay android.permission.WRITE_SECURE_SETTINGS
   ~~~
2. 新增 AccessibilityHealer：检查组件是否在 Settings.Secure 里，不在就
   「移除条目 → 200ms → 写回条目 + accessibility_enabled=1」，并校验结果。
3. 触发点：App 启动、a11y onUnbind/onDestroy、RelayService 每 30 秒、开机、设置页「立即修复无障碍」。

实测（模拟抹掉后）：

~~~
[无障碍守护] 检查（a11y_onunbind）：未启用，开始两步写入
[无障碍守护] 步骤 1/2：已移除本应用条目，等待 200ms
[无障碍守护] 步骤 2/2：已写回条目并设置 accessibility_enabled=1
[无障碍守护] 已恢复（来源=a11y_onunbind）
~~~

注意：守护会在你主动关闭无障碍后把它重新打开。请先在「后台权限」中关闭自动守护。守护默认关闭，支持电脑 USB 或 Shizuku 授权。关闭开关不会撤销已授予的系统权限。

### 后台检测的边界（真机实测 2026-12-11）

自动检测靠无障碍里"点击了复制按钮"这个信号，但**不是所有 App 都给无障碍文本节点**。

**vivo 相册**（com.vivo.gallery）是典型案例：详情页与「提取文字」面板里，
uiautomator dump 只拿得到容器和图片，没有任何文本节点：

~~~
android.widget.FrameLayout   com.vivo.gallery
android.view.View            com.vivo.gallery
android.widget.ImageView     com.vivo.gallery
android.widget.RelativeLayout com.vivo.gallery
~~~

同时「更多 → 复制图片」在该机型是 `enabled=false`（置灰），点了根本不会写剪贴板；
用户实际用的是「提取文字 → 选中 → 复制」，而那个复制按钮无障碍看不到。

结论与对策：

| 场景 | 是否能自动检测 | 怎么办 |
| --- | --- | --- |
| 笔记、系统设置搜索框等标准控件 | 能（点击文本=复制） | 自动同步 |
| vivo 相册 / 自绘 UI（Canvas 绘制） | 不能 | 点磁贴「剪贴桥」兜底，1 秒内发出 |
| 键盘快捷键 Ctrl+C | 不能（无点击事件） | 同上，或开「后台剪贴板轮询」 |

磁贴兜底实测：距上次同步 43 秒时点磁贴，`last_fanout_ago_s` 43 → 3，
日志 `[磁贴] 强制同步：已发送（N 字节）`；内容未变化也会照发一次。

### 无障碍"反复掉线又回来"的真凶（2026-12-11）

现象：无障碍每隔 2-8 秒 onUnbind 一次又立刻绑回，用户看到服务在闪。

根因是**我们自己的调试诊断**：排查后台读取时留下的诊断代码在无障碍服务里
**每 2 秒从 a11y 上下文读一次剪贴板**（日志 `[诊断][a11y] #N 读取=text …`）。
vivo 的隐私保护监测到"无障碍服务高频读剪贴板"，就把它摘掉；healer 又写回，
于是形成拉锯。

修复：

1. 删除全部周期性诊断与 1.5s 读剪贴板轮询（源码里 `[诊断]` / `diagLog` /
   `startClipboardDiagnostic` 已无引用）；
2. `onUnbind` 返回 **true**，让系统自己重绑，不依赖写设置；
3. onUnbind/onDestroy 延迟 2 秒复查：系统已绑回就什么都不做
   （日志 `[守护] 2s 内已自行恢复，不介入`）；
4. healer 退避 5s → 15s → 60s，写入前后 300ms 静默，10 分钟超 3 次自动停手并提示；
5. 悬浮窗类型（2032↔2038）切换延迟 3 秒，减少窗口抖动。

真机对比（vivo V2505A）：

| 窗口 | onUnbind | 守护写入 |
| --- | --- | --- |
| 修复前（含诊断）02:30–02:35 | 7 | 2 |
| 修复后 02:38–02:43 | 0 | 0 |
| 修复后独立复测 3 分钟 | 0 | 0 |

## 真机验证记录（vivo V2366HA · Android 17 / API 37）

2026-12-10 首次在真机跑通，双向均验证：

| 方向 | 证据 |
| --- | --- |
| 手机 → Mac | 手机日志 `已发送文本 … （帧 293 字节）`，Mac 端 `cliprelay history` 出现 `in text 63B … (android-phone)`，Mac 剪贴板内容逐字节一致（含 `→`、`✅`、中文引号） |
| Mac → 手机 | 手机日志 `收到来自 desktop 的加密内容` → `已写入剪贴板（接收）`，App 状态行显示 `最近同步 23:13:49 接收 · …` |
| 连接 | 中转 `/status` 的 `online_devices` 从 1 变 2 |
| 前台服务 | `dumpsys activity services` → `isForeground=true foregroundId=100 types=0x40000000`（specialUse） |
| 常驻通知 | `NotificationRecord … id=100 channel=0 flags=ONGOING_EVENT|NO_CLEAR|FOREGROUND_SERVICE actions=2` |


### 真机实测得出的两条重要结论

1. **logcat 通道在 Android 17 上确实拿不到剪贴板事件**：手机日志原文
   `logcat 3 秒内没有剪贴板日志（空闲时正常）；已挂载 OnPrimaryClipChangedListener 作为事件兜底`。
   实际承担事件源的是 `OnPrimaryClipChangedListener`，内容读取由 1×1 悬浮窗抢焦点完成。
2. **vivo 侧必须手动开「USB 安装」**：否则 `adb install` 一律返回
   `INSTALL_FAILED_ABORTED: User rejected permissions`（锁屏状态下更会被直接判为拒绝）。

## 构建

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

APK：`app/build/outputs/apk/debug/app-debug.apk`。

单元测试包含桌面端 `crates/protocol/examples/vectors.rs` 打印的固定向量：
salt、Argon2id key、固定 nonce 的密文、以及用同一 key 解回明文。

## 授权（一次性，需要电脑）

```bash
adb shell pm grant com.loez.cliprelay android.permission.READ_LOGS
adb shell appops set com.loez.cliprelay SYSTEM_ALERT_WINDOW allow
adb shell am force-stop com.loez.cliprelay
```

Android 13+ 还需要在应用内允许通知（前台服务通知）。

## 日志通道授权向导

Android 16/17 对 READ_LOGS 增加了一次性用户确认：`pm grant` 之后首次真正读日志，
系统会弹「Allow 剪贴桥 to access all device logs?」，只有 Allow one-time access。
应用内「日志通道授权」区块显示 READ_LOGS 状态，点「触发系统授权」会：

1. 启动与 ClipboardWatcher 相同的 logcat 订阅，触发系统弹窗；
2. 记录触发时间（毫秒）到界面日志与 `adb logcat -s ClipRelay`；
3. 60 秒内每 2 秒用 `logcat -d -t 1` 试探，成功即把状态改为「已授权」；
4. 授权成功后从 logcat 历史里查找 `LogAccessDialogActivity`，记录弹窗实际出现时间；
5. 通知前台服务重启 logcat 订阅（如果服务正在运行）。

一次性授权的含义：本次进程可读日志；进程重启或应用更新后可能再次询问。

## 保活与最近任务

主界面默认保留最近任务卡片，可在「后台权限」中手动隐藏。隐藏仅影响卡片显示。

- `NotificationWatchService`（通知使用权）：系统绑定本进程后，vivo 划掉最近任务
  卡片时进程不会被杀；`onListenerConnected()` 会幂等地确保前台服务在跑。
- `RelayService.onTaskRemoved()`：排 2 秒后的 `RestartReceiver` 闹钟。
  `RestartReceiver` 用 `startForegroundService` 重启，失败则 30 秒后再试。
- `WatchdogReceiver`：15 分钟一次的看门狗，服务不活就重启并重新排钟；开机广播也排一次。
- `ClipRelayTileService`：QS 磁贴，点击确保服务运行并挂载常驻悬浮窗。
- `MainActivity` 启动时对 `appTasks` 调 `setExcludeFromRecents(true)`，减少任务卡片被划掉的机会。
- 设置页「通知使用权（保活）」显示授权状态，并跳转
  `Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`。通知使用权只用于绑定进程，不读取通知内容。
- 无障碍开关如果点开后又自己关掉：设置 → 应用 → 剪贴桥 → 右上角 ⋮ →
  允许受限制的设置，再回来开启。App 保活页提供同样的折叠说明和“打开应用详情页”按钮。
  adb 调试时可用 `adb shell appops set com.loez.cliprelay ACCESS_RESTRICTED_SETTINGS allow`。

## 常驻通知开关

保活页新增「常驻通知（前台服务）」开关：

- 默认值：检测到无障碍服务已启用时默认关闭，否则默认开启。
- 关闭时：`RelayService` 完全不调用 `startForeground`，由 `Context.startService`
  启动为普通服务；通知栏没有任何剪贴桥通知。同步、WebSocket、剪贴板逻辑不变，
  进程靠无障碍绑定保活。服务重启路径全部 try/catch，后台启动被系统拒绝时只记日志。
- 开启时：保持 `startForeground(specialUse)` + 常驻通知（暂停/恢复/停止）。
- 切换时只执行一次 `startForeground` 或 `stopForeground(REMOVE)`，避免通知闪烁。

真机实测（vivo V2366HA / Android 17，a11y 已绑定）：

```text
无通知模式：pid=12789  fg=0  notif=0  online=2
划卡后 0..20s：pid=12789  tasks=0  svc=1  notif=0  online=2
切回通知：pid=12789  isForeground=true  notif=1  online=2
```

## 与 GKD 的机制对照

GKD 在 vivo 上划卡不死，靠的不是复活代码，而是两条系统绑定：

1. 无障碍服务被 system_server 绑定，进程状态为 `PROC_STATE_PERSISTENT`
   （`dumpsys activity services` 里 `uidState=PER`、`isBindService:true`）。
2. 悬浮窗使用 `TYPE_ACCESSIBILITY_OVERLAY`（窗口 type=2032），不需要
   `SYSTEM_ALERT_WINDOW`。

剪贴桥现在采用同一条主路径：

- `RelayA11yService`：最小能力配置（只声明 `typeWindowStateChanged`，
  `canRetrieveWindowContent=false`），`onServiceConnected` 里确保服务运行并挂 a11y 浮窗。
- `KeepAliveOverlay`：a11y 在线时用 `TYPE_ACCESSIBILITY_OVERLAY`，否则回退
  `TYPE_APPLICATION_OVERLAY`；始终 1x1、alpha 0.01、不可触摸/不可聚焦。
- 额外兜底：`NotificationWatchService`（通知使用权绑定）、2 秒恢复闹钟
  + 30 秒重试、15 分钟看门狗、QS 磁贴、`excludeFromRecents`、specialUse 前台服务。

2026-12-10 真机（vivo V2366HA / Android 17）实测：a11y 开启时划掉任务卡片，
任务数 1→0，进程 pid 不变、前台服务保持、`online_devices=2` 持续 30 秒；
划掉后从中转收到的文本仍能写入手机剪贴板。关闭 a11y 但保留通知监听时，
划卡后进程同样存活（兜底生效）。同时关闭 a11y 与通知监听后，vivo 的最近任务
卡片处于“已锁定”状态，多次自动化划卡都无法把任务数减到 0，因此未能完成
“关闭 a11y 后必死”的反证，详见已知限制。

## 后台剪贴板检测（2026-12-11 诊断与修复）

真机诊断结论（vivo V2366HA / Android 17）：

- `OnPrimaryClipChangedListener` 在后台没有可用的读取结果；`[诊断][listener]` 未出现。
- 轮询在后台读到 null：`[诊断][poll] 读取=null`；回到前台立刻读到文本。
- **无障碍服务上下文同样读不到后台剪贴板**：
  `[诊断][a11y] #7 读取=null`、`#8 读取=null`，回到前台后 `#9 读取=text len=17`。
- logcat 通道受 Android 16/17 一次性授权限制，未点 Allow 时没有可用的剪贴板事件。

因此改为“复制动作一次性抢读”：

- 无障碍服务声明 `typeWindowStateChanged|typeViewClicked|typeViewTextChanged|typeViewScrolled|typeWindowContentChanged`，
  `canRetrieveWindowContent=true`（不开启手势/截屏）。
- 收到 `TYPE_VIEW_CLICKED` 时读取 source 节点的文本/描述/viewId；包含
  复制/剪切/拷贝/Copy/Cut 即判定为复制动作；日志
  `[触发] 检测到复制动作（文本=…）→ 抢读`。
- 命中后延迟 250ms 调 `ClipboardWatcher.onCopyAction`：先直接读一次，读不到才用
  `OverlayReader` 抢一次焦点（<300ms），同一秒去重、最多每 2 秒一次。
- 周期轮询默认**关闭**；设置页仍保留开关，并提示“打开后每 3 秒抢焦点，可能影响输入法”。
- `PollingGate` 在点击/文本变化/滚动后推迟 3 秒；周期轮询还会在焦点可编辑或 IME 可见时跳过。
- 屏幕熄灭、暂停、App 在前台时不做任何轮询。
- 「日志通道授权」卡片已移到日志区之前，并明确说明必须点 Allow one-time access。

### READ_CLIPBOARD 直读（2026-12-11 追加）

- 新增「剪贴板直读（READ_CLIPBOARD）」状态检测与 adb 命令
  `adb shell appops set com.loez.cliprelay READ_CLIPBOARD allow`。
- 后台轮询先直接 `ClipboardManager.getPrimaryClip()`；appop 已允许时只做直读，
  不再调用 `OverlayReader`；只有 appop 未允许时才使用悬浮窗兜底（并保留
  焦点可编辑/IME 跳过、交互后 3 秒冷却、3 秒周期）。
- 真机实测（vivo V2366HA / Android 17）：
  `READ_CLIPBOARD: allow`、`appop=true`、`foreground=false` 时，直读仍返回 null；
  在后台复制后中转 `last_fanout_ago_s` 从 61 变 67（没有推送），把 App 拉回前台后才
  推送成功。**结论：该机型/版本上 READ_CLIPBOARD appop 不能绕过后台焦点限制。**
- 因此直读只作为一次“顺手尝试”，实际依赖复制动作事件触发；不再做周期抢焦点。
  2026-12-11 01:20 实测：笔记中选中“测试”并点工具栏「复制」，
  日志出现 `[触发] 检测到复制动作（文本=复制）→ 抢读`，
  中转 `last_fanout_ago_s` 从 614 复位到 3，welcome.blob 解出
  `{"k":"text","t":"测试"}`。
- 键盘稳定性：焦点在输入框 20 秒，`mInputShown` 每 2 秒采样均为 true（周期轮询关闭）。
- 早期 debug 构建曾带 60 秒剪贴板诊断轮询；该诊断已删除（见“无障碍自我修复”），
  当前 debug 构建不再执行该周期读取。

真机验证：

- App 在后台时用设置搜索框复制 `background-copy-003`，中转
  `last_fanout_ago_s` 从 120 秒复位到 3 秒；welcome.blob 明文为
  `{"k":"text","t":"background-copy-003"}`。
- 早期连续轮询版本的历史记录：约 1.2 秒内连续复制 `fastcopy-C` / `fastcopy-D`，
  当时观察到客户端先后收到两条 push（00:34:04 / 00:34:06）。此结果不代表当前默认触发路径。

## 无障碍自我修复（GKD 同款）

- onUnbind 不再立即写设置：延迟 2 秒复查，系统已自行绑回就记
  `2s 内已自行恢复，不介入`；只有条目确实不在列表才修复。
- `onUnbind` 返回 true，请求系统在下次需要时自动重绑。
- 自动修复退避 5s → 15s → 60s；自身写入前后各 300ms 静默，忽略自己造成的解绑。
- 10 分钟内超过 3 次自动修复则暂停 10 分钟，UI 显示原因；手动「立即修复无障碍」不受限制。
- 悬浮窗类型切换延迟 3 秒且仅在确认未重绑时执行，避免 2032/2038 反复增删。
- 无障碍服务内的 60 秒周期剪贴板诊断已删除；默认路径不再周期读剪贴板。

vivo 会在退出无障碍详情页时把侧载应用的 a11y 条目抹掉。应用声明了
`android.permission.WRITE_SECURE_SETTINGS`（manifest + tools:ignore），
用户执行一次：

```bash
adb shell pm grant com.loez.cliprelay android.permission.WRITE_SECURE_SETTINGS
```

`AccessibilityHealer` 会：

- 读取 `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` 与 `ACCESSIBILITY_ENABLED`；
- 若本包 `RelayA11yService` 不在列表：先移除本应用条目写入，延迟 200ms，
  再追加本应用条目写回，并设置 `accessibility_enabled=1`；
- 写入后校验并记录结果；权限缺失只记录“需要授权”，不崩溃；
- 触发点：App onCreate、RelayA11yService onUnbind/onDestroy、RelayService
  每 30 秒检查、BootReceiver、设置页「立即修复无障碍」按钮；
- 设置页显示「无障碍守护：可用 / 需要授权」，未授权时给出可复制的 adb 命令。

真机实测（vivo V2366HA / Android 17，WRITE_SECURE_SETTINGS granted=true）：

```text
开关/基线:  com.loez.cliprelay/...RelayA11yService:li.songe.gkd/...
模拟抹掉:    (t0) 只剩 li.songe.gkd/...
守护恢复:    (t1, <1s) 重新包含 com.loez.cliprelay/...RelayA11yService
日志:        [无障碍守护] 检查（a11y_onunbind）：未启用，开始两步写入
             [无障碍守护] 步骤 1/2：已移除本应用条目，等待 200ms
             [无障碍守护] 步骤 2/2：已写回条目并设置 accessibility_enabled=1
             [无障碍守护] 已恢复（来源=a11y_onunbind）
```

## GKD 式界面与磁贴（2026-12-11）

- 首页：状态卡（连接/设备/目标/最近同步 + 立即同步）、权限体检（无障碍/通知使用权/
  电池优化/悬浮窗）、最近 3 条同步、设置分组列表。
- 二级页：连接设置、同步设置、保活设置、日志、关于。
- 连接设置支持「从剪贴板导入配置」；同步设置支持图片开关、1/2 MiB 单条上限、
  后台轮询开关（默认关）。
- 已移除暂停同步入口与通知里的暂停/恢复动作，通知只保留「停止」。
- 磁贴：标签「剪贴桥」，ACTIVE/INACTIVE 跟随服务；点击通过
  `startActivityAndCollapse(PendingIntent)` 收起 QS 面板并启动透明
  `SyncNowActivity`，由前台 Activity 直读剪贴板后 finish；即使内容未变化也会发送，
  日志以 `[磁贴] 强制同步` 标记。
- 磁贴**长按直接进 App 主界面**：MainActivity 声明了 intent-filter
  `android.service.quicksettings.action.QS_TILE_PREFERENCES`
  （即 `TileService.ACTION_QS_TILE_PREFERENCES`，API 24 起）；SystemUI 长按磁贴时
  优先启动声明该 action 的 Activity，没有声明才回退到「应用信息」页。
- 强制同步与首页「立即同步」共用 `ClipboardWatcher.forceSync(source)`。
- 截图：`screenshots/home.png`、`connection.png`、`sync.png`、`keepalive.png`、
  `logs.png`、`about.png`；真机首页 `screenshots/home-real.png`。

## 后台检测的边界（真机实测）

2026-12-11，vivo V2366HA / V2505A：

- 相册详情页与「提取文字」面板是自绘 UI，对无障碍主要暴露容器/ImageView 节点，
  没有可点击的文本节点；「更多」弹出层虽然有文本，但复制项本身是禁用的：

  ```
  '更多' [234,664][852,724] enabled=true
  '复制图片编辑点' [87,1473][993,1613] enabled=false
  '粘贴图片编辑点' [87,1613][993,1742] enabled=false
  ```

- 点禁用项时系统不会写入图片剪贴板；即使触发抢读，读到的也是上一次的文本
  （实测 `读取=text len=2 preview=测试`），所以这类 UI 不做额外检测。
- 结论：相册/自绘 UI 用**磁贴兜底**——下拉控制中心点一下「剪贴桥」，
  透明 Activity 收起面板后强制同步当前剪贴板；首页「立即同步」等价。
- 文本类可检测的 App（系统笔记、设置搜索框等）点「复制」仍会自动同步：
  `[触发] 检测到复制动作（文本=复制）` → `读取=text` → `已发送`。
- 无障碍服务内的周期剪贴板诊断已删除；默认路径不再周期读取剪贴板，
  「后台剪贴板轮询」默认关闭，只有用户手动打开才会 3 秒轮询。

## 配置

把桌面端 `~/.config/cliprelay/env` 整段粘贴进配置框，或手填：

```
CLIPRELAY_SERVER=wss://clip.example.com/ws
CLIPRELAY_TOKEN=<room token，至少 16 字符>
CLIPRELAY_PASSPHRASE=<共享口令>
CLIPRELAY_DEVICE=android-phone
```

## 结构

- `Crypto.kt`：Argon2id + HChaCha20/ChaCha20-Poly1305，Blob 与明文 JSON 编解码
- `Wire.kt`：v1 帧构造与解析
- `RelayClient.kt`：WebSocket、鉴权头、指数退避重连、按 id 去重
- `ClipboardIO.kt`：剪贴板读写、PNG 转换、2 MiB 限制、回声抑制
- `ClipboardWatcher.kt`：logcat 主通道 + OnPrimaryClipChangedListener + 轮询
- `LogAccessWizard.kt`：READ_LOGS 一次性授权向导、状态探测、弹窗时间记录
- `OverlayReader.kt`：临时 1x1 可聚焦悬浮窗，抢焦点读剪贴板（<300 ms）
- `KeepAliveOverlay.kt`：常驻 1x1 透明悬浮窗（alpha 0.01，不抢焦点）
- `RelayService.kt`：specialUse 前台服务、通知、暂停/恢复、停止、自检
- `RelayA11yService.kt` + `res/xml/relay_a11y_config.xml`：最小能力无障碍服务（GKD 同款保活）
- `NotificationWatchService.kt`：通知使用权绑定 + 幂等拉起服务
- `KeepAlive.kt`、`RestartReceiver.kt`、`WatchdogReceiver.kt`：2 秒恢复闹钟与 15 分钟看门狗
- `ClipRelayTileService.kt`：快捷设置磁贴
- `BootReceiver.kt`：仅在 lastEnabled=true 时开机恢复，1 秒节流
- `MainActivity.kt`：Compose 单页 UI

## 已知限制

1. Android 16（API 36）给 READ_LOGS 增加了“访问所有设备日志”的一次性授权
   弹窗：`pm grant` 之后首次读日志仍需用户点“Allow one-time access”，
   进程重启后可能再次出现。应用内已提供授权向导，但无人值守场景下 logcat
   通道仍不可靠。
2. API 36 模拟器上实测：真实的 `setPrimaryClip` 不产生 ClipboardService
   日志；只有“Denying clipboard access”拒绝日志。因此 logcat 只能作为补充，
   真正的后台触发依赖 `OnPrimaryClipChangedListener`；读不到内容时再走
   悬浮窗抢焦点。
3. 后台读取剪贴板仍受系统焦点策略限制；悬浮窗抢焦点会在极短时间内抢走
   输入焦点（<300 ms），部分输入法会短暂收起。
4. 开机自启在 Android 15+ 受后台启动前台服务限制，部分 OEM 会拦截。
5. 真机（vivo V2366HA / Android 17）首次安装会被系统安装器拒绝
   （`INSTALL_FAILED_ABORTED: User rejected permissions`）。实测
   `adb push app-debug.apk /data/local/tmp/` 后执行
   `adb shell pm install -r -g /data/local/tmp/cliprelay.apk` 可以绕过安装器 UI。
6. 2026-12-10 真机划卡实测：无障碍服务开启时，划掉卡片（recents 任务数 1→0）
   进程、前台服务与在线数保持 30 秒，且划卡后仍能收到中转的剪贴板；
   关闭无障碍但保留通知监听时划卡同样存活。详见“与 GKD 的机制对照”。
7. 反证未完成：同时关闭无障碍与通知监听后，vivo 的最近任务卡片处于“已锁定”
   状态，多次自动化划卡 `tasks` 仍为 1，无法制造“必死”对照组；因此“关闭 a11y
   后一定会被杀”这一点本次没有拿到数据，不能宣称已证明。
8. 重连时 `welcome.blob` 的帧 id 由服务端重新生成，客户端按 id 去重会漏掉，
   同一内容可能被再次写入剪贴板（不影响正确性，只多一次写入）。
9. 绑定能防划卡杀，但不能“复活”被 SIGKILL 的进程：实测 vivo 只把
   `RESTART` 广播入队（`dispatchTime=--`）而不启动进程，通知监听也不会立即重绑，
   30 秒内没有恢复；看门狗同样依赖进程启动。因此保活前提是系统保持绑定，
   而不是进程死后一定能拉回。
10. 无通知模式没有前台服务；如果无障碍与通知监听都没有绑定，系统可以在任意
    时刻停掉服务，闹钟/广播也可能因为后台启动限制拉不起进程。此时应重新打开
    「常驻通知（前台服务）」。
11. `dumpsys notification --noredact | grep -c "pkg=com.loez.cliprelay"` 会把
    AppSettings 等元数据也算进去，判断通知是否存在应使用
    `grep -c "NotificationRecord.*pkg=com.loez.cliprelay"`。

## 调试

debug 构建带一个仅测试用的 Activity（release 不包含）：

```bash
adb shell am start -n com.loez.cliprelay/.ClipboardProbeActivity --es text "hello 世界"
```

它只把文本写进剪贴板后退出，用来触发客户端推送。

## 安全修复后的验收（2026-12-11）

设备为 vivo V2366HA 和 Mac。手机安装的 APK 与本地 deviceTest 构建产物 SHA-256 一致。
双方迁移到新房间后，用两段独立测试文本核对 Mac → 手机和手机 → Mac 的系统剪贴板；
测试文本未出现在 ClipRelay 标签的 logcat 中。73×41 PNG 往返后 Mac 读到相同尺寸，
观察窗口内有一条发出和一条成功接收的图片记录。

从首页停止服务后，展开快捷设置和长按磁贴都保持停止；点击启动后服务恢复。
通过系统强行停止应用，手机离线期间在 Mac 复制测试文本，主动重新打开应用后，
在手机输入框粘贴得到了该文本。USB 连接下熄屏观察 60 秒，进程 PID 相同，
同步服务和无障碍服务记录均存在。长时间断电待机与整机重启需另行验收。

## 快捷设置磁贴

单击优先直接读取剪贴板。系统拒绝后台读取时，应用短暂取得焦点后再试，
此时输入法可能收起。在 vivo OriginOS 上，控制中心收起后可能短暂出现上下黑条
和中间发灰或模糊。应用取得焦点后立即读取，读完即关闭临时窗口，最长约 400 ms；
系统过渡效果仍可能出现。可从剪贴桥首页点「立即同步」。长按磁贴打开剪贴桥。

磁贴亮起表示服务已连接且未暂停。已停止、连接中、重连中和已暂停时为暗色。
这是同步服务状态，与本页显示的「磁贴是否已添加」分别更新。

部分系统（包括这台 vivo 的 OriginOS）不会向应用提供可读取的磁贴列表。
剪贴桥也会通过系统的磁贴添加、移除、开始监听和添加请求回调记录状态。
首次升级后可以展开控制中心再返回设置页刷新。没有系统记录时会显示「待确认」。

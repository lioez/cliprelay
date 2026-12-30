---
name: cliprelay-device-qa
description: >-
  ClipRelay Android 与 macOS 客户端的构建、真机验收、打包部署与窗口/菜单栏排障手册。
  在执行 ClipRelay 真机安装验收、Shizuku/USB 增强回归、macOS 打包替换 `/Applications/剪贴桥.app`
  或排查窗口无法拖动、菜单栏异常、SwiftUI/AppKit 日志时使用。
---

# ClipRelay 真机验收与打包排障手册

## Android / vivo OriginOS 7 (Android 17)

1. **JDK 环境变量**：本机无 `/opt/homebrew/opt/openjdk@21` 时，显式传入：
   `JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"`
   运行 `android/install-beta.py` 前先 `--plan` 确认递增后的 beta/versionCode。
2. **避免 `uiautomator dump` 扰动无障碍服务**：在真机（尤其 OriginOS）上，`adb shell uiautomator dump` 会短暂重置 `UiAutomation` 并触发 `RelayA11yService` `onUnbind`（约 1 秒后自恢复），导致健康状态卡片瞬时高度抖动、紧随其后的点击坐标错位。验收 UI 状态与点击定位优先用 `adb -d exec-out screencap -p` + 视觉/像素坐标。
3. **无安装污染的合成剪贴板写入**：不要为了测试安装未知来源 APK 触发 vivo 超级守护。如需写入普通/`IS_SENSITIVE`/大文本合成样本，用临时 `app_process` dex **直接反射调用 `IClipboard.setPrimaryClip`**（传 `"com.android.shell"` 作为包名）；不要直接用 `ClipboardManager`，否则在 `shell` UID 下会因 `AttributionSource` 报 `Package android does not belong to 2000`。测完立即删除 `/data/local/tmp/` 下临时 dex。
4. **Shizuku 版本与兼容性**：官方 `RikkaApps/Shizuku` 停更于 `2025-05` `v13.6.0`；旧版 `v13.5.4` 在 Android 17 启动即报 `AbstractMethodError: IProcessObserver.onProcessStarted`。推荐替代为 `rushiranpise/Shizuku-Next`（保留 `moe.shizuku.privileged.api` 包名与原 API，异签需先卸载旧版）。启动时若存在 `<apk>/lib/arm64/libshizuku.so` 直接执行，勿依赖 `start.sh`。
5. **覆盖安装前后必查**：先核对既有增强（Shizuku/USB）、插件（网络诊断）与开关状态，验证同签名更新后进程/服务与增强自动恢复（`ClipRelayUsb` 保持原 PID；`Shizuku-Next` `clip_enhancer` 自动重绑新 PID），验收完毕恢复现场并卸载临时测试包。

## macOS 客户端（`apps/macos`，macOS 13–27）

1. **打包替换与常驻内核**：
   - 运行 `apps/macos/scripts/build-app.sh` 时显式传 Android Studio JBR 的 `JAVA_HOME` 与 `ANDROID_HOME="$HOME/Library/Android/sdk"`（会一并编入最新 `ClipRelayUsb.dex`）。
   - 替换 `/Applications/剪贴桥.app` 时仅 `pkill -x ClipRelayMenuBar`，**不要杀正在运行的后台 Rust `cliprelay` 进程**。
2. **窗口与菜单栏不变量（macOS 27.2.1 实测踩坑）**：
   - **必须设置 `NSApp.mainMenu`**（`剪贴桥 / 编辑 / 窗口`）：`LSUIElement` 纯 AppKit 入口若无 `mainMenu`，切到前台/全屏时菜单栏会残留上一层应用菜单，且 `⌘C/⌘V/⌘A/⌘W/⌘M/⌘Q` 失效。
   - **保持标准原生标题栏**：`titlebarAppearsTransparent + NSToolbar + isMovableByWindowBackground + SwiftUI NavigationSplitView` 在 macOS 27.2.1 下会吞掉 `mouseDown` 导致窗口拖不动（日志：`Warning: Window move completed without beginning`）。固定使用 `[.titled, .closable, .miniaturizable, .resizable]` + `titlebarAppearsTransparent = false` + `titleVisibility = .visible` + `isMovable = true`，侧栏用固定宽 `HStack` + 1px 分隔线。
   - **菜单栏图标常驻**：显式设置 `item.isVisible = true` 与 `item.autosaveName = "ClipRelayStatusItem"`；排查图标自动消失时先检查 `defaults read com.loez.cliprelay.menubar autoLightweightMinutes`（设为 `0` 关闭自动进入轻量模式）。
3. **SwiftUI `Picker` 校验**：设备列表等异步加载的 `Picker` 必须使用回退 `Binding`（确保当前值始终在有效 tag 中），防止 `Picker: the selection "" is invalid` Fault。
4. **日志取证命令**：zsh 内建 `log` 会报 `too many arguments`，排查时必须使用 **`/usr/bin/log show --last 5m --predicate 'process == "ClipRelayMenuBar"' --style compact`**；核对前台激活态用 `lsappinfo front`。

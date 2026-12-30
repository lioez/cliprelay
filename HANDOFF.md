# HANDOFF — 剪贴桥

- 2026-12-31 **`v0.3.0 (30)` 双渠道已正式发布并回读校验通过**（GitHub Release `v0.3.0` + `apps.lioez.top/?app=cliprelay`；Android APK `f6dd0d7d...14c7` / macOS Zip `94fea9f2...8f96` 与 `SHA256SUMS.txt` 完全一致）。`main` 最新 `461cbee`（已含中英分离 `README.md` / `README.en.md`、`docs/AI_DEPLOY.md` 与 GitHub Topics/Homepage 更新）；工作区仅留未跟踪 `docs/ui-gallery/`（18 MB 截图）。`software-hub` 有 4 个本地发布提交未 push。
- 2026-12-27 Android 全线真机验收通过（V2505A / OriginOS 7 / Android 17，`0.3.0-beta.6 (29)` + `Shizuku-Next v14.0.47-next`）：Shizuku-Next 零代码改动绑定 `clip_enhancer`（普通 3/3、敏感 0/1、400 KB 管道 1/1、同签更新零弹窗自动重绑 `28726`→`29391`）；`ClipRelayUsb` 同签更新同 PID（`20278`）重连、实时关开关 `2/2`、关闭零僵尸、`PROCESS_TEXT` `1/1` 与 3 项 UI 优化均已实证。手机当前保持 Shizuku 文字增强开启、`跳过系统敏感内容` 开启。
- 2026-12-31 macOS 客户端 V2（Stitch `3325009482158163125`，方案 B 极简分组菜单）已替换安装到 `/Applications/剪贴桥.app`（内嵌新版 `ClipRelayUsb.dex`）：补齐 `NSApp.mainMenu`（`剪贴桥/编辑/窗口`），修复 macOS 27.2.1 窗口拖不动与菜单栏残留（标准标题栏 + `HStack` 侧栏 + `TransfersTab` `Picker` 回退 `Binding`），`autoLightweightMinutes=0` + `isVisible=true` 常驻图标。`make verify` 全栈通过。待用户确认桌面交互手感、补测磁贴/`Shizuku-Next` 开机自启，及后续推广前优化（如 README 配图）。
- 2026-12-27 已沉淀 `.agents/skills/cliprelay-device-qa/SKILL.md`、`AGENTS.md` 端侧红线短指针及全局 `stitch-fixed-canvas` skill。
- 2026-12-27 按 docs/decisions.md §24 完成 Android 免重授权改造：65/65 单测、R8 Release、`ClipRelayUsb.dex` 与 `wuma_api36` 模拟器端到端回归通过。V2 及插件仍有既存未提交改动，验收收尾前勿覆盖或重置。
- 后台剪贴板研究已按用户要求暂停，只更新文档。见 [调研与验证记录](docs/android-clipboard-research.md) 和 [协作记录](docs/COLLAB.md)。用户优先保留现用输入法。普通服务重连不等于 USB 增强恢复，后者依赖当前 Shell 会话。V2505A 仅做状态与权限探针，升级和重启对照限模拟器。敏感标记过滤需优先统一。Shizuku 客户端授权后重绑与开机恢复未验证，勿当成已完成功能。
- 2026-12-19 本地 Android 插件预览 0.3.0-beta.1（24），未发布。参见 docs/COLLAB.md 和 android/plugins/README.md。make verify-android 55 项通过。正式签名覆盖安装，vivo 实机验证启停、重激活与 USB 增强共存。更新会中断两个辅助进程。未测七天续航、重启和跨机型。以后手机预览用 android/install-beta.py，当前下一版 beta.2（25）。已验证运行日志、隐藏通知后继续采集。禁止提交签名私钥和采集数据。
- 2026-12-14。v0.2.15（23）双渠道发布基线。修复 Android 接收图片 FileProvider 路径缺失与重复声明导致的写剪贴板失败，新增自身图片 URI 回声拦截；优化复制图片后台异步解码与 USB 非 image/* URI 兜底；修复「一键检测」与页面并排按钮在窄屏/大字体/手写体下的折行问题。中转兼容 v0.2.13。
- USB 文字增强默认关闭。手机开启并确认后两分钟内从 Mac 设置激活。仅主用户，需通知和运行中的同步服务。独立 Shell 组件通过 Binder 双向校验 UID，使用本机套接字传输。断开恢复普通模式。见 README、docs/protocol.md、docs/decisions.md §21。
- vivo Android 17 实测直连抽象套接字被拒，改用 Binder 传递描述符。标准 getPrimaryClip 调用 Settings.Global 失败，改用 vivo 的 IClipboard 签名。系统升级需复测，勿记录真实验证码或剪贴板内容。
- Mac 打包前先编译 release CLI。apps/macos/scripts/build-app.sh 需要 JDK 21、Android SDK 36 和 Build Tools 36.0.0。保持正式 APK 签名和双渠道校验。不要把私人部署资料及本地历史分支推到公开仓库。
- Mac 激活、常驻通知和两轮后台程序写入已通过，每轮 5 条，每条间隔 375ms。敏感标记样本未传。关闭、辅助进程退出回退、未授权拒绝激活已验证。未物理拔线、锁屏、重启或长待机，未测实际短信、图片增强和其他机型。
- 自动故障码与手动诊断包独立。查询时按成员关联设备名，中文表位于 crates/diagnostics/assets。文件传输和手动分享默认关闭。
- make verify、Docker 镜像构建和房间集成测试通过。独立文件传输测试首次失败，随后四次中转和直连通过，尚未定位首次失败原因。

# HANDOFF — 剪贴桥

- 2026-12-14。v0.2.11（19）双渠道发布基线。Android 端修复重启后常驻通知卡在「正在启动…」，新增息屏 2 分钟连接休眠与 R8 瘦身（APK 18.8MB → 11MB），重构设置页并加入一键检测/预估同步率（封顶 99%），支持应用内直接下载校验并安装更新。中转兼容 v0.2.9+，无需重启服务器。
- USB 文字增强默认关闭。手机开启并确认后两分钟内从 Mac 设置激活。仅主用户，需通知和运行中的同步服务。独立 Shell 组件通过 Binder 双向校验 UID，使用本机套接字传输。断开恢复普通模式。见 README、docs/protocol.md、docs/decisions.md §21。
- vivo Android 17 实测直连抽象套接字被拒，改用 Binder 传递描述符。标准 getPrimaryClip 调用 Settings.Global 失败，改用 vivo 的 IClipboard 签名。系统升级需复测，勿记录真实验证码或剪贴板内容。
- Mac 打包前先编译 release CLI。apps/macos/scripts/build-app.sh 需要 JDK 21、Android SDK 36 和 Build Tools 36.0.0。保持正式 APK 签名和双渠道校验。不要把私人部署资料及本地历史分支推到公开仓库。
- Mac 激活、常驻通知和两轮后台程序写入已通过，每轮 5 条，每条间隔 375ms。敏感标记样本未传。关闭、辅助进程退出回退、未授权拒绝激活已验证。未物理拔线、锁屏、重启或长待机，未测实际短信、图片增强和其他机型。
- 自动故障码与手动诊断包独立。查询时按成员关联设备名，中文表位于 crates/diagnostics/assets。文件传输和手动分享默认关闭。
- make verify、Docker 镜像构建和房间集成测试通过。独立文件传输测试首次失败，随后四次中转和直连通过，尚未定位首次失败原因。

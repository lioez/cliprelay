<div align="center">

<img src="docs/images/icon.png" width="96" height="96" alt="ClipRelay 图标" />

# ClipRelay · 剪贴桥

**自部署、端到端加密、服务端零落盘的跨设备剪贴板同步工具**  
*macOS · 免 root Android（不换系统输入法）· Rust WebSocket 中转*

[![Release](https://img.shields.io/github/v/release/lioez/cliprelay)](https://github.com/lioez/cliprelay/releases)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-blue.svg)](LICENSE)
![Rust](https://img.shields.io/badge/Relay%20%26%20CLI-Rust-orange)
![Android](https://img.shields.io/badge/Android-No%20Root-green)
![macOS](https://img.shields.io/badge/macOS-Apple%20Silicon-lightgrey)

**简体中文** · [English](README.en.md) · [软件下载站](https://apps.lioez.top/?app=cliprelay) · [GitHub Releases](https://github.com/lioez/cliprelay/releases) · [AI 部署指南](docs/AI_DEPLOY.md)

</div>

```
┌──────────────────────┐   sealed blob    ┌────────────────────────┐   sealed blob    ┌──────────────────┐
│ Android (免 root)     │ ───────────────► │  cliprelay-server      │ ───────────────► │ macOS / CLI      │
│ 不换输入法 · Shizuku  │ ◄─────────────── │  Rust WS · 零落盘       │ ◄─────────────── │ Rust + SwiftUI   │
└──────────────────────┘                  └────────────────────────┘                  └──────────────────┘
                 加解密只发生在两端：Argon2id → XChaCha20-Poly1305
```

---

## 为什么做这个项目？

从 Android 10 开始，系统禁止普通应用在后台直接读取剪贴板。大多数同步工具只能逼用户选一条难受的路：

- **Root 手机**：门槛高、影响保修与银行/支付类 App；
- **替换默认输入法**：为了同步剪贴板，被迫放弃顺手的微信输入法 / 搜狗 / Gboard；
- **依赖厂商云或局域网**：要么绑定同一生态/把数据上传给第三方云，要么一出家门就断开。

**剪贴桥选了另一条路**：**免 root、不换输入法**——常规走 **无障碍服务（`READ_LOGS` + 瞬时悬浮窗抢焦点）**，按需可选 **Shizuku（`UserService`）或解耦 USB 文字增强**，再配上零权限的 **选中文字直发（`ACTION_PROCESS_TEXT`）** 与控制中心磁贴。

## 核心优点

1. **不用更换系统输入法**：继续用你顺手的键盘，零打字习惯迁移成本。
2. **无需 Root / 解锁 Bootloader**：不破坏系统完整性，不影响保修与日常金融 App。
3. **增强通道更新免重授权**：配合 `Shizuku-Next`（兼容 Android 17 / OriginOS 7）或解耦后的 `ClipRelayUsb`，同签名更新剪贴桥后自动重连/重绑，不必每次插线。
4. **默认保护隐私（密码/验证码防误传）**：内置「跳过系统敏感内容」统一开关（**默认开启**），普通与增强通道共用，读取系统 `IS_SENSITIVE` 标记并即时生效。
5. **真正的端到端加密与零落盘**：Argon2id + XChaCha20-Poly1305，中转服务端只做房间扇出、剪贴板密文只留内存最新一条，无账号系统、不依赖任何厂商云。
6. **轻量省资源、跨网可用**：Rust 中转二进制仅 ~3 MB，1C1G 小机器、局域网电脑、免费容器平台都能跑；文字与图片（自动转 PNG / 大图压缩）跨公网双向同步。
7. **原生客户端体验**：macOS 一体化菜单栏应用（内置 Rust 内核，暖纸/暗苔主题，历史搜索筛选）；Android Material You 动态取色 + 9 套内置配色 + 签名声明式插件框架（如网络诊断）。
8. **开源透明（AGPL-3.0）**：纯开源实现，不引入闭源厂商粘贴控件二进制。

---

## 界面预览

**macOS 客户端**

<p align="center">
  <img src="docs/images/screen-macos.png" width="760" alt="ClipRelay macOS 主窗口" />
</p>

**Android 客户端**

| 首页 · 已连接 | 设置 · 敏感内容保护 | 外观与主题 · 9 套配色 |
| :---: | :---: | :---: |
| <img src="docs/images/screen-home.png" width="240" alt="首页" /> | <img src="docs/images/screen-settings.png" width="240" alt="设置" /> | <img src="docs/images/screen-theme.png" width="240" alt="外观与主题" /> |

---

## 让 AI 帮你下载和部署（推荐）

如果你的电脑上有 **Codex / Claude Code / Antigravity / Cursor** 等 AI Agent，直接复制下面这段话发给它即可：

> 请阅读 `https://raw.githubusercontent.com/lioez/cliprelay/main/docs/AI_DEPLOY.md`，帮我下载并部署「剪贴桥（ClipRelay）」。先向我确认部署场景（VPS / 国内服务器 / 无服务器局域网或免费隧道）和要安装的设备，全程遵循文档中的安全规范（不要打印或提交密钥），完成后帮我验证 `/healthz` 并引导配对。

---

## 下载与安装（当前 v0.3.0）

前往 [软件下载站](https://apps.lioez.top/?app=cliprelay) 或 [GitHub Releases](https://github.com/lioez/cliprelay/releases) 下载（Android 和 macOS 均支持软件内检查更新）。

| 平台 | 文件 | 说明 |
| --- | --- | --- |
| **Android 8.0+** | `ClipRelay-android-release.apk` | 正式签名，免 root；支持软件内快速更新 |
| **macOS 13+ (Apple Silicon)** | `ClipRelay-macOS.zip` | 解压后拖入「应用程序」即用（ad-hoc 签名，首次按隐私提示放行） |
| **macOS CLI** | `cliprelay-macos-arm64` | 命令行后台 agent |
| **Linux x86-64 服务端** | `cliprelay-server-linux-x86_64-musl` | 静态链接零依赖二进制（约 3 MB） |
| **校验文件** | `SHA256SUMS.txt` | `shasum -a 256 -c SHA256SUMS.txt` |

> **Android 提示**：`0.2.6` 及更早测试版需先卸载再安装正式签名包（会清除本机配置）。Android 17+ 使用 Shizuku 增强时建议搭配维护活跃的 `Shizuku-Next`（旧版原版 Shizuku v13.5.4 存在系统接口兼容问题）。

---

## 快速自部署

### 有 Linux VPS + 域名（Docker Compose，自动 HTTPS）

```bash
git clone https://github.com/lioez/cliprelay.git
cd cliprelay/deploy
cp .env.example .env && $EDITOR .env   # 填写 CLIPRELAY_DOMAIN 与 ACME_EMAIL
docker compose up -d --build
curl https://你的域名/healthz           # ok
```

---

## 里程碑与文档

| 里程碑 | 状态 |
| --- | --- |
| M1 Rust 中转 + CLI | ✅ 已就绪 |
| M2 Android App（免 root / Shizuku / 主题 / 插件框架） | ✅ 主功能真机验证通过（V2505A / OriginOS 7 / Android 17） |
| M3 macOS 菜单栏一体化 App / Windows | ✅ macOS 已实现；⬜ Windows 未开始 |
| M4 按需原文件传输（默认关闭） | ✅ 已支持 |

更多文档：[部署说明](docs/deploy.md) · [AI 部署指南](docs/AI_DEPLOY.md) · [协议规范](docs/protocol.md) · [设计决策](docs/decisions.md) · [Android 说明](android/README.md) · [发布指南](docs/release-playbook.md)

## 本地校验

```bash
make verify   # Rust (fmt/clippy/test) + macOS Swift test + Android unit test
```

## 许可证

[AGPL-3.0-or-later](LICENSE)

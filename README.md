<div align="center">

<img src="docs/images/icon.png" width="96" height="96" alt="ClipRelay 图标" />

# ClipRelay · 剪贴桥

**手机上复制，Mac 上粘贴。反过来也可以。**

Android 与 macOS 之间同步文字和图片，免 Root，不用换输入法。

[![Release](https://img.shields.io/github/v/release/lioez/cliprelay)](https://github.com/lioez/cliprelay/releases)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-blue.svg)](LICENSE)
![Rust](https://img.shields.io/badge/Relay%20%26%20CLI-Rust-orange)
![Android](https://img.shields.io/badge/Android-No%20Root-green)
![macOS](https://img.shields.io/badge/macOS-Apple%20Silicon-lightgrey)

**简体中文** · [English](README.en.md) · [软件下载站](https://apps.lioez.top/?app=cliprelay) · [GitHub Releases](https://github.com/lioez/cliprelay/releases) · [AI 部署指南](docs/AI_DEPLOY.md)

</div>

![左侧 Mac、右侧 Android 模拟器，双向复制网页文字](docs/images/sync.gif)

左侧是 Mac，右侧是 Android 模拟器。两端在网页上互相复制文字，最后可以看到各自的同步记录。动图以 1.5 倍速播放。

普通模式也能在后台自动同步。演示中开启了可选的 **USB 文字增强**，直接监听系统剪贴板变化，减少应用静默复制文字时的漏同步。用 Mac 激活后即可拔线，手机重启后需重新激活。

使用前需要自建中转或加入已有房间。只在同一 Wi-Fi 下用，可以在电脑上运行中转，见[部署指南的方式 C](docs/AI_DEPLOY.md)。

## 使用前了解一下

- **设备**：Android 8.0 及以上、搭载 Apple Silicon 的 Mac（macOS 13 及以上）。
- **发送方式**：可以选中文字手动发送。后台自动同步需要额外授权，USB 和 Shizuku 增强按需开启。
- **隐私**：剪贴板内容在两端加解密，中转只在内存中保留每个房间最新一条密文。房间成员、邀请等元数据和诊断记录可写入磁盘。
- **敏感内容**：默认跳过系统标记为敏感的内容。未标记的密码或验证码仍可能同步。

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
| **macOS 13+ (Apple Silicon)** | `ClipRelay-macOS.zip` | 解压后拖入「应用程序」（ad-hoc 签名，首次按隐私提示放行） |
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

# 发布与更新公告指南（Release Playbook）

每次用户要求「升级 / 发布新版本」时，执行者（人类或 AI Agent）必须按本指南完成版本对齐、更新公告生成、双渠道发布与回读校验。

---

## 一、更新公告生成提示词（每次发布必用）

在执行发布命令前，先查看上个版本 tag 到当前 `HEAD` 的全部改动：

```bash
git log "$(git describe --tags --abbrev=0)"..HEAD --oneline
```

按以下提示词生成本次版本的 **更新公告（Release Announcement）**：

> **【更新公告生成提示词】**
> 请根据自上一版本 tag 以来的 `git log` 与代码改动，为「剪贴桥」生成面向普通用户的中文更新公告，要求：
> 1. **输出 2–5 条要点**，每条不超过 40 字，用大白话说明「新增了什么功能 / 修复了什么问题 / 优化了什么体验」，不要堆砌类名、函数名或内部架构术语。
> 2. **按用户感知重要性排序**：新功能 → 影响日常使用的修复 → 性能/省电/体积优化。
> 3. **严禁包含敏感信息**：不得出现私有中转域名、IP、Token、密钥、本机文件路径或内部调试账号。
> 4. **双渠道一致**：生成的同一组要点必须同时作为：
>    - 下载站（`apps.lioez.top`）发布命令的更新说明参数（写入 `catalog.json` 的 `notes` 数组，客户端打开后会自动弹出「更新公告」推送给用户）；
>    - GitHub Release 的发布说明正文（每条以 `- ` 开头，供 GitHub 渠道客户端解析展示）。

---

## 二、标准发布流程

### 1. 同步升级版本号与构建号
以下位置必须严格保持一致（例如版本 `X.Y.Z`，构建号 `N`）：
- `Cargo.toml`：`workspace.package.version = "X.Y.Z"`（运行 `make verify` 会自动更新 `Cargo.lock`）
- `android/app/build.gradle.kts`：`versionCode = N`、`versionName = "X.Y.Z"`
- `apps/macos/scripts/build-app.sh`：`VERSION="X.Y.Z"`、`BUILD_NUMBER="N"`
- `README.md`：更新「当前版本」说明
- `HANDOFF.md`：覆盖更新顶部基线（保持全文 ≤ 50 行）

### 2. 全栈门禁与安全审计
```bash
make verify
```
确认 Rust（fmt / clippy / test）、macOS Swift 测试与 Android 单元测试全部通过，且 `git diff` 不含任何私有域名、本机路径或凭据。

### 3. 提交代码并推送版本标签
```bash
git add -A
git commit -m "Release X.Y.Z: <一句话英文/中文摘要>"
git tag -a vX.Y.Z -m "Release vX.Y.Z"
git push origin main vX.Y.Z
```

### 4. 发布到下载站（触发客户端更新公告推送）
在独立的下载站发布仓库（`software-hub`）中执行统一发布命令，将第一步生成的更新公告逐条传入：
```bash
npm run release:cliprelay -- "<公告要点 1>" "<公告要点 2>" "<公告要点 3>"
```
该命令会自动完成：
- Android 正式签名 APK 构建、签名指纹与包名/版本校验、上传 R2；
- macOS 一体化 `剪贴桥.app.zip` 构建、上传 R2；
- 更新下载站目录 `catalog.json` 并部署 Worker，客户端启动后即可通过 `https://apps.lioez.top/api/updates` 收到本次更新公告。

发布完成后推送下载站仓库的目录与操作记录。

### 5. 发布 GitHub Release（复用同一份客户端安装包）
1. 交叉编译 Linux 服务端二进制（通过 `RUSTFLAGS=--remap-path-prefix` 去除本机路径）：
   ```bash
   cargo zigbuild --release --target x86_64-unknown-linux-musl -p cliprelay-server
   ```
2. 汇总与下载站 **完全同一份** Android APK、macOS Zip，以及 `cliprelay-macos-arm64`、`cliprelay-server-linux-x86_64-musl`，生成 `SHA256SUMS.txt`。
3. 使用第一步生成的同一组更新公告发布 GitHub Release `vX.Y.Z`，附上全部 5 个资产。

### 6. 双渠道公开下载回读校验（必做）
分别从下载站（`https://apps.lioez.top/downloads/cliprelay/...`）和 GitHub Releases 公开链接下载本次发布的 Android APK 与 macOS Zip，计算并比对 SHA-256：
- 两渠道的 Android APK 大小与 SHA-256 必须完全一致；
- 两渠道的 macOS Zip 大小与 SHA-256 必须完全一致；
- 与 GitHub Release 附带的 `SHA256SUMS.txt` 完全吻合。

---

## 三、用户端更新公告推送机制说明
- **Android 端**：冷启动时静默检查下载站与 GitHub。检测到新版本且未被用户忽略时，自动弹出「更新公告」弹窗，展示本次 `notes` 更新要点，并提供三种方式：
  1. **软件内快速更新**（优先下载站 APK 直链，边下边算进度与 SHA-256，校验通过直接拉起系统安装器）；
  2. **去下载站下载**（浏览器打开 `apps.lioez.top/?app=cliprelay`）；
  3. **GitHub 下载**（浏览器打开对应 Release 页面）。
- **macOS 端**：启动后静默检查下载站与 GitHub，有新版本时在「同步概览」顶部展示「更新公告」卡片，支持从下载站或 GitHub 下载。

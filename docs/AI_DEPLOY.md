# ClipRelay AI Agent 部署指南（`docs/AI_DEPLOY.md`）

> 本文档专为 **AI Agent**（Codex / Claude Code / Antigravity / Cursor 等）编写。  
> 当用户要求「帮我下载并部署剪贴桥 / ClipRelay」时，请严格按以下步骤执行。

---

## 0. 安全硬约束（必须遵守）

1. **绝不泄漏或打印密钥**：生成的 `token`、`passphrase`、`.env` 内容、私钥或 SSH 密码不得写入日志、Git 提交、截图或公开文本；向用户展示时仅提示保存位置（如 `~/.config/cliprelay/env`，权限 `0600`）。
2. **先确认、再改环境**：修改远端服务器现有端口（80/443）、反向代理（Caddy/Nginx）、防火墙或 `systemd` 服务前，先向用户确认；若已有端口占用，改用反代接入现有网关，不要强行覆盖。
3. **仅使用官方发布源**：
   - GitHub Releases：`https://github.com/lioez/cliprelay/releases/latest`
   - 软件下载站：`https://apps.lioez.top/?app=cliprelay`
   - 必须校验 `SHA256SUMS.txt` 后再安装或部署二进制。
4. **不要启用高风险默认项**：不要关闭「跳过系统敏感内容」，不要擅自打开文件传输或修改用户手机系统全局设置。

---

## 1. 先向用户确认最少信息

一次问清以下问题（用户已提供的不要重复问）：

1. **部署场景**：
   - 已有 Linux VPS + 域名（推荐，跨网长期稳定）
   - 国内 VPS 连不上 GitHub / Docker Hub（走本机下载二进制 + `scp` 上传）
   - **没有域名 / 没有服务器**（走本机局域网、免费隧道或免费容器平台）
2. **域名与邮箱**：仅在部署公网 HTTPS 中转时需要。
3. **目标客户端**：需要在哪些设备上使用（macOS Apple Silicon / Android / Linux CLI）？

---

## 2. 服务端部署（按场景四选一）

### 方式 A：Linux VPS + Docker Compose（有域名、服务器可访问 GitHub）

前置条件：服务器已安装 `docker` 与 `docker compose`，域名 A/AAAA 记录已指向服务器公网 IP，且 80/443 空闲。

```bash
git clone https://github.com/lioez/cliprelay.git
cd cliprelay/deploy
cp .env.example .env
```

向 `.env` 写入（先向用户确认值）：
- `CLIPRELAY_DOMAIN=<用户域名>`
- `ACME_EMAIL=<用户邮箱>`

启动并验证：

```bash
docker compose up -d --build
curl -fsS "https://<用户域名>/healthz"   # 期望输出: ok
```

> 首次 `--build` 会现场编译 Rust 服务端，小规格 VPS 约需 1–3 分钟。容器内中转监听 `8080`，仅通过 Caddy 对外暴露 `80/443`。剪贴板密文只留内存，零落盘。

### 方式 B：国内服务器免翻墙部署（本机下载二进制 + `scp`，零依赖、最推荐）

适用：国内 VPS 连不上 GitHub / Docker Hub、1C1G 小内存不想编译 Rust，或服务器已有 Caddy/Nginx。

1. 在**用户本机**从 `https://github.com/lioez/cliprelay/releases/latest` 下载：
   - `cliprelay-server-linux-x86_64-musl`（约 3 MB，静态链接，无动态库依赖）
   - `SHA256SUMS.txt`
2. 本机校验哈希：`shasum -a 256 -c SHA256SUMS.txt --ignore-missing`（Linux 用 `sha256sum`）。
3. 通过 `scp` 上传到服务器 `/usr/local/bin/cliprelay-server` 并赋予可执行权限（`chmod 0755`）。
4. 用 `systemd` 托管（监听 `127.0.0.1:8080`），并让现有 Caddy / Nginx 把 `wss://<用户域名>/ws` 与 `https://<用户域名>/healthz` 转发到 `http://127.0.0.1:8080`（务必透传 WebSocket `Upgrade` / `Connection` 头）。详见 [deploy.md](deploy.md)。
5. 验证：`curl -fsS "https://<用户域名>/healthz"` 返回 `ok`。

> 服务器全程不需要访问 GitHub、Docker Hub 或 crates.io。如果用户坚持要在国内服务器跑 Docker，请先配置镜像加速与 Cargo 国内源，或在本机构建镜像后 `docker save | ssh ... docker load` 导入。

### 方式 C：无域名 / 无服务器 — 本机电脑局域网运行（零成本）

适用：只想在家里 / 公司同一 Wi-Fi 下同步，不想买域名或 VPS。

1. 在用户电脑上运行 `cliprelay-server`（监听 `0.0.0.0:8080`；macOS/Linux 在可信局域网内可从源码运行 `CLIPRELAY_BIND=0.0.0.0 cargo run --release -p cliprelay-server`）。
2. 放行本机防火墙对 `8080` 端口的局域网入站连接。
3. 客户端使用 **「旧版连接设置」** 手动填入：
   - 服务器地址：`ws://<电脑局域网IP>:8080/ws`
   - 相同的 `token` 与 `passphrase`

> 限制：① 离开当前 Wi-Fi（切流量/出门）或电脑休眠会断开；② 新版「托管房间 / 邀请码建房」接口仅接受 `https://` / `wss://`，纯局域网 `ws://` 须走手动填写。

### 方式 D：无域名 / 无服务器 — 免费隧道或免费容器平台（跨外网）

- **免费临时隧道（Cloudflare Tunnel）**：本机跑 `cliprelay-server`（`127.0.0.1:8080`），再用 `cloudflared tunnel --url http://127.0.0.1:8080` 生成临时 `https://xxx.trycloudflare.com`（支持 `wss://`）。无需买域名或开端口；缺点是重启隧道后地址会变，且电脑关机会断开。
- **免费云容器平台（Fly.io / Render / Railway 等）**：部署 `deploy/Dockerfile`（约 3 MB 二进制，内存占用极低），平台自带二级域名与 HTTPS。注意部分免费层闲置后会休眠，手机重连时可能有几秒唤醒延迟。
- **共用可信中转**：因端到端加密且服务端零落盘，中转看不到任何明文；如连接他人提供的体验中转，请确认仅作测试且不要依赖长期可用性。

---

## 3. 下载与安装客户端

从官方发布页或下载站获取最新版本：

| 平台 | 文件 | 安装要点 |
| --- | --- | --- |
| **macOS 13+ (Apple Silicon)** | `ClipRelay-macOS.zip` | 校验 SHA-256 → 解压将 `剪贴桥.app` 放入 `/Applications/`。因 ad-hoc 签名，首次打开按「系统设置 → 隐私与安全性」放行 |
| **Android 8.0+** | `ClipRelay-android-release.apk` | 校验 SHA-256 → 安装 APK（若曾装过 `0.2.6` 及更早测试版需先卸载） |
| **macOS CLI（可选）** | `cliprelay-macos-arm64` | 校验 SHA-256 → 放到 `~/.local/bin/cliprelay` 并 `chmod +x` |

---

## 4. 配对与首次验证

1. **生成房间凭据**（在本机生成，**不要**把明文贴进仓库或日志）：
   ```bash
   openssl rand -base64 32 | tr -d '=+/' | cut -c1-40   # CLIPRELAY_TOKEN
   openssl rand -base64 24                              # CLIPRELAY_PASSPHRASE
   ```
   公网 `wss://` 部署也可直接用 macOS / Android 客户端的「新建房间」生成邀请码或二维码配对。
2. **Android 权限与增强（无 root、不换输入法）**：
   - 常规通道：按应用内引导开启无障碍服务与悬浮窗权限即可使用，继续使用原本顺手的系统输入法。
   - 增强通道（可选）：如需后台静默读取且更新应用免重授权，Android 17+ 推荐配合 **`Shizuku-Next`**（旧版原版 Shizuku v13.5.4 在 Android 17 不兼容）；或开启 USB 文字增强。
   - 默认保持「**跳过系统敏感内容（密码 / 部分验证码）**」为**开启**状态。
3. **验证双向同步**：
   - 在 Mac 复制一段普通测试文本（如 `cliprelay-check-1`），确认手机收到；
   - 再在手机复制一段普通测试文本，确认 Mac 收到。
   - 提醒用户不要用真实密码/验证码做测试。

---

## 5. 常见故障速查

| 现象 | 排查方向 |
| --- | --- |
| `/healthz` 无法访问 | 检查域名 DNS、云防火墙 80/443、以及 `docker compose logs caddy` |
| WebSocket 连不上 | 反向代理需透传 `Upgrade` / `Connection` 头；公网用 `wss://.../ws`，局域网用 `ws://.../ws` |
| 连接正常但解密失败 | 两端 `CLIPRELAY_PASSPHRASE` 不一致（服务端只转发密文，无法代替校验） |
| macOS 首次打不开 | 右键打开或在「隐私与安全性」点击「仍要打开」 |
| Android 后台不自动同步 | 确认无障碍服务/保活权限未被系统回收，或启用 `Shizuku-Next` 增强通道 |

---

## 6. 完成汇报模板

部署完成后，向用户简要汇报：
1. 选用的部署方式、服务端地址与 `/healthz` 验证结果；
2. 已安装/下载的客户端版本与 SHA-256 校验状态；
3. 凭据存放位置（**只写路径，不打印明文**）；
4. 尚未完成的手动步骤（如手机首次授权、macOS 首次放行）。

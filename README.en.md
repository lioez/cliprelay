<div align="center">

<img src="docs/images/icon.png" width="96" height="96" alt="ClipRelay icon" />

# ClipRelay

**Copy on Android, paste on your Mac, and vice versa.**

Self-hosted · End-to-end encrypted · No root or keyboard change required

[![Release](https://img.shields.io/github/v/release/lioez/cliprelay)](https://github.com/lioez/cliprelay/releases)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-blue.svg)](LICENSE)
![Rust](https://img.shields.io/badge/Relay%20%26%20CLI-Rust-orange)
![Android](https://img.shields.io/badge/Android-No%20Root-green)
![macOS](https://img.shields.io/badge/macOS-Apple%20Silicon-lightgrey)

[简体中文](README.md) · **English** · [GitHub Releases](https://github.com/lioez/cliprelay/releases) · [Download Hub](https://apps.lioez.top/?app=cliprelay) · [AI Deploy Guide (ZH)](docs/AI_DEPLOY.md)

</div>

![Android and Mac exchanging text](docs/images/sync.gif)

Mac (left) and Android emulator (right) exchanging text in Chrome, followed by both sync histories. Shown at 1.5× speed.

Standard mode already supports background sync. The optional **USB text enhancement** shown here listens directly for system clipboard changes, so ClipRelay is less likely to miss text copied silently by apps. You can unplug the cable after activation from your Mac. Reactivate after restarting your phone.

 A self-hosted relay is required.

## Why ClipRelay?

Since Android 10, background clipboard reads are restricted for regular apps. Most clipboard sync tools force you to **root your phone**, **replace your default keyboard**, or **rely on vendor clouds / LAN-only discovery**.

ClipRelay takes a different path: **rootless, and you keep your own keyboard**. It uses Accessibility (`READ_LOGS` + brief focus overlay) by default, with optional **Shizuku (`UserService`)** or decoupled **USB enhancement**, plus zero-permission text selection sharing (`ACTION_PROCESS_TEXT`) and a Quick Settings tile.

### Key Highlights
- **Keep your system keyboard**: No need to switch away from Gboard, SwiftKey, or whatever you already type with.
- **No root or unlocked bootloader**: Compatibility varies by device and app.
- **Rebind without re-authorizing**: Works with `Shizuku-Next` (tested on Android 17 / OriginOS 7) and decoupled `ClipRelayUsb` so same-signed app updates reconnect automatically.
- **Sensitive content skipped by default**: A unified **Skip sensitive content** (`IS_SENSITIVE`) toggle skips marked clips. Unmarked passwords and codes may still sync.
- **End-to-end encryption**: `Argon2id` → `XChaCha20-Poly1305`. The relay only fans out ciphertext and keeps at most the latest sealed blob in memory—no accounts, no vendor cloud. Room metadata and diagnostic records may be stored on disk.
- **Tiny footprint**: The static Linux server binary (`cliprelay-server-linux-x86_64-musl`) is ~3 MB and runs easily on a cheap VPS, a home computer on LAN, or a free container host.
- **Native apps**: Bundled macOS menu bar app (SwiftUI/AppKit + embedded Rust kernel) and Material You Android app with adaptive themes and a signed declarative plugin framework.
- **Open source (AGPL-3.0-or-later)**: No proprietary vendor paste blobs bundled.

## Screenshots

**macOS**

<p align="center">
  <img src="docs/images/screen-macos.png" width="760" alt="ClipRelay macOS Window" />
</p>

**Android**

| Home · Connected | Settings · Sensitive Filter | Themes · 9 Palettes |
| :---: | :---: | :---: |
| <img src="docs/images/screen-home.png" width="240" alt="Home" /> | <img src="docs/images/screen-settings.png" width="240" alt="Settings" /> | <img src="docs/images/screen-theme.png" width="240" alt="Themes" /> |

## Let Your AI Agent Deploy It

Paste this prompt into **Codex / Claude Code / Antigravity / Cursor**:

> Read `https://raw.githubusercontent.com/lioez/cliprelay/main/docs/AI_DEPLOY.md` and help me download and deploy ClipRelay. Ask me first whether I have a VPS, a domestic server without direct GitHub access, or no server/domain, plus which devices I want to install on. Follow all security rules in the doc (never print or commit secrets), verify `/healthz`, and guide me through pairing.

## Downloads (v0.3.1)

Get prebuilt artifacts from [GitHub Releases](https://github.com/lioez/cliprelay/releases) or [apps.lioez.top](https://apps.lioez.top/?app=cliprelay):

| Platform | File | Notes |
| --- | --- | --- |
| Android 8.0+ | `ClipRelay-android-release.apk` | Signed release APK, rootless, in-app update check |
| macOS 13+ (Apple Silicon) | `ClipRelay-macOS.zip` | Drag `剪贴桥.app` into `/Applications` (ad-hoc signed) |
| macOS CLI | `cliprelay-macos-arm64` | Standalone background agent |
| Linux x86-64 Server | `cliprelay-server-linux-x86_64-musl` | Static binary (~3 MB) |
| Checksums | `SHA256SUMS.txt` | Verify with `shasum -a 256 -c SHA256SUMS.txt` |

## Quick Self-Host (Docker + Auto HTTPS)

```bash
git clone https://github.com/lioez/cliprelay.git
cd cliprelay/deploy
cp .env.example .env && $EDITOR .env   # set CLIPRELAY_DOMAIN & ACME_EMAIL
docker compose up -d --build
curl https://your-domain/healthz       # ok
```

## Status & Verification

- **Ready**: Rust relay & CLI, Android V2 (rootless / Shizuku / themes / plugins), macOS V2 menu bar app, optional file transfer (off by default)
- **Not started**: Windows tray client
- Run all checks locally: `make verify`

Detailed Chinese documentation: [docs/deploy.md](docs/deploy.md) · [docs/AI_DEPLOY.md](docs/AI_DEPLOY.md) · [docs/protocol.md](docs/protocol.md) · [docs/decisions.md](docs/decisions.md)

## License

[AGPL-3.0-or-later](LICENSE)

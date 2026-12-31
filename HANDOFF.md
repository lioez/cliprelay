# HANDOFF — 剪贴桥

- **2026-12-31 `lan2` 文件传输优化已完成 `1/10/100 MiB` + `1 GiB` 真机复测、冷启动加固与异常回归（未提交、未发布、未部署生产中转）**：
  - 正式发布基线仍为 `v0.3.1 (32)`（`0d2bbe4`），生产中转 `clip.loez.store` 为 `v0.2.13`；X100 Ultra (`V2366HA`) 已装加固预览版 **`0.4.0-beta.2 (34)`**（签名 `c3d2115f`，APK `11,667,482 B` 仅 `+12 B`）；Mac 独立包已编出 `apps/macos/build/剪贴桥.app`（未覆盖 `/Applications/剪贴桥.app`）。
  - 同 AP Wi-Fi 6 实测中位数（全部 SHA-256 一致，详表见 `docs/planning/transfer-benchmark.md`）：
    - `100 MiB` Mac → Android：`2.990 → 26.251 MiB/s`（**`8.78×`**，RX `193.52 → 108.68 MB`，CPU `27.65 → 1.83 s`）。
    - **`1 GiB` Mac → Android**：**`32.615 MiB/s`**（`31.582–33.440`，`31.4 s` 完成，纯数据段 `33.72 MiB/s`，达 LocalSend HTTP `100 MiB` 的 **`85.4%–87.6%`**；手机 PSS `88.5–92.7 MB`、Mac RSS `73.2–77.3 MB` 有界）。
    - `100 MiB` Android → Mac：`2.783 → 27.735 MiB/s`（**`9.97×`**，warmup `31.023` = LocalSend HTTP 的 `81.3%`，TX `1.002×`，建连 `200 → 1`，CPU `23.20 → 1.84 s`）。
  - 已通过冷启动复核（0 P0 / 5 P1 修复）、全端门禁 `make verify`（Rust 44 / macOS 41 / Android 70）及真机拒收/中途取消清理/`SIGTERM` 取消/伪造 `CRL2` 抗 DoS；手机测试临时文件已清理。
- **工作区现状（严禁重置/清理）**：保留未跟踪 `docs/planning/`、`docs/temporary-room.md`、`docs/wiki/`、`docs/ui-gallery/` 及本次 `lan2` 改动。`android/version.properties` 为 `base=0.4.0 / beta=2 / code=34`。
- **下一步**：待用户决定是否替换 `/Applications/剪贴桥.app` 亲自体验、做 git commit 检查点及正式发布 `v0.4.0`（暂不进入临时房间开发）。

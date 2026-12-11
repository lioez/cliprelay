# Deploying ClipRelay

Two supported shapes: **docker compose + Caddy** (recommended) and **bare
binary + systemd** (small VPS, no Docker).

## 0. What you need

* A VPS with a public IPv4 (1 vCPU / 512 MB is enough; the relay is idle at
  ~15 MB RSS).
* A DNS **A record** pointing at it, e.g. **clip.example.com**.
* Ports 80 and 443 open. The relay port (8080) stays internal.

## 1. Docker compose (recommended)

~~~
git clone https://github.com/OWNER/cliprelay.git
cd cliprelay/deploy
cp .env.example .env
$EDITOR .env          # CLIPRELAY_DOMAIN=clip.example.com, ACME_EMAIL=you@...
docker compose up -d --build
docker compose logs -f caddy     # wait for "certificate obtained"
~~~

Verify:

~~~
curl https://clip.example.com/healthz        # -> ok
curl -i https://clip.example.com/ws          # -> 401 missing bearer token
~~~

Caddy gets and renews the certificate on its own. The compose file publishes
only 80/443; the relay container is reachable only on the compose network.

### Updating

~~~
cd cliprelay && git pull
cd deploy && docker compose up -d --build
~~~

Rooms live in memory, so an update drops every connection for ~2 s. Clients
reconnect automatically and re-sync from **welcome**.

## 2. Bare binary + systemd (no Docker)

Build or download a release binary, then:

~~~
sudo install -m 0755 cliprelay-server /usr/local/bin/
sudo useradd -r -s /usr/sbin/nologin cliprelay
~~~

**/etc/systemd/system/cliprelay.service**

~~~
[Unit]
Description=ClipRelay encrypted clipboard relay
After=network-online.target
Wants=network-online.target

[Service]
User=cliprelay
StateDirectory=cliprelay
StateDirectoryMode=0700
Environment=CLIPRELAY_ROOM_STATE=/var/lib/cliprelay/rooms.json
Environment=CLIPRELAY_DIAGNOSTICS_DIR=/var/lib/cliprelay/diagnostics
Environment=CLIPRELAY_PORT=8080
Environment=CLIPRELAY_BIND=127.0.0.1
Environment=CLIPRELAY_MAX_BLOB_BYTES=8388608
Environment=RUST_LOG=cliprelay_server=info
ExecStart=/usr/local/bin/cliprelay-server
Restart=always
RestartSec=2
NoNewPrivileges=yes
PrivateTmp=yes
ProtectSystem=strict

[Install]
WantedBy=multi-user.target
~~~

~~~
sudo systemctl daemon-reload
sudo systemctl enable --now cliprelay
~~~

Put nginx or Caddy in front for TLS; the relay intentionally speaks plain HTTP
and expects a reverse proxy to terminate TLS.

## 3. Environment variables

| Variable | Default | Meaning |
| --- | --- | --- |
| CLIPRELAY_BIND | 0.0.0.0 | listen address; use 127.0.0.1 behind a proxy |
| CLIPRELAY_PORT | 8080 | listen port |
| CLIPRELAY_MAX_BLOB_BYTES | 8388608 | reject larger sealed blobs |
| RUST_LOG | cliprelay_server=info | log filter; **debug** logs room ids, never content |

### Managed rooms

Compose enables managed rooms and stores their membership metadata in the
`relay_rooms` volume. For a standalone relay, set `CLIPRELAY_ROOM_STATE` to
a JSON file inside a private directory writable by the relay account. Start
only one relay process per state file. Preserve the volume or back up the
state file when upgrading. Losing that file requires users to pair again.
The state file contains member names, administrator order, invite expiry
and credential hashes. Clipboard contents and encryption keys are excluded.
Leave the variable unset for a relay that only serves legacy rooms.

### Fault logs

The relay rotates local fault records and room reports in
`CLIPRELAY_DIAGNOSTICS_DIR` (defaults to the relay user's XDG state directory).
Each stream keeps the current and previous file, capped at 256 KiB each.
Compose persists the directory in `relay_rooms`.

The operator endpoint listens on the relay host's loopback separately from
the public relay listener. Run `curl http://127.0.0.1:8081/diagnostics` on
the relay host. Set `CLIPRELAY_DIAGNOSTICS_PORT` to change the port, or to
`0` to disable the local listener. In Compose, this endpoint is inside the
relay container's network namespace. The operator can also read the JSONL
files under `/var/lib/cliprelay/diagnostics` via `docker compose exec cliprelay`.

Clients automatically submit fault records over HTTPS to their configured
relay after reconnecting. `GET /v2/diagnostics` on the public relay requires
the current room's bearer credential. It returns up to 100 recent entries
for that room. A removed member loses access. Server-wide errors stay on
the operator interface. Records contain fault codes and limited metadata.
Clipboard values, addresses, credentials, and raw exception messages are
excluded from shared reports.

## 4. Generating secrets

~~~
# room token (shared by every device in the family)
openssl rand -base64 32 | tr -d '=+/' | cut -c1-40

# passphrase (also shared; type it, never commit it)
openssl rand -base64 24
~~~

Rules that matter:

* token and passphrase are **different** values;
* the passphrase must be identical on every device or decryption fails
  silently-ish (you get an error frame, nothing is applied);
* losing the passphrase is unrecoverable: the relay has no plaintext to reset.

## 5. Linux / macOS agent

~~~
cliprelay --server wss://clip.example.com/ws \
          --token "$CLIPRELAY_TOKEN" \
          --passphrase "$CLIPRELAY_PASSPHRASE" \
          --device macbook
~~~

Run it under launchd on macOS using **deploy/macos/com.cliprelay.agent.plist**
(copy to ~/Library/LaunchAgents, edit the two placeholder values, then
**launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.cliprelay.agent.plist**).

Logs: **/tmp/cliprelay.out.log** and **/tmp/cliprelay.err.log**.

## 6. Windows agent

Same binary, PowerShell equivalent:

~~~
$env:CLIPRELAY_TOKEN       = "...."
$env:CLIPRELAY_PASSPHRASE  = "...."
cliprelay.exe --server wss://clip.example.com/ws --device desktop
~~~

For autostart use Task Scheduler: trigger **At log on**, action the exe, and
set **Run whether user is logged on or not** only if the clipboard is not
needed outside an interactive session (it is, so keep it at logon).

## 7. Android

See **android/README.md**. Short version: build the APK, install it, then grant
the one permission that Android will not give a background app on its own:

~~~
adb shell pm grant com.cliprelay android.permission.READ_LOGS
adb shell appops set com.cliprelay SYSTEM_ALERT_WINDOW allow
adb shell am force-stop com.cliprelay
~~~

## 7.5 Cross-building a static Linux binary (no toolchain on the VPS)

A 1 vCPU / 2 GB VPS should not compile Rust, and a fresh box usually has no
Docker either. Build locally for `x86_64-unknown-linux-musl` and ship one file:

~~~bash
cargo install cargo-zigbuild --locked     # uses zig as the linux linker
rustup target add x86_64-unknown-linux-musl
zig version                               # any recent zig
cargo zigbuild --release --target x86_64-unknown-linux-musl -p cliprelay-server
file target/x86_64-unknown-linux-musl/release/cliprelay-server   # statically linked
~~~

Then on the server: **stop the unit before overwriting the binary** (a running
executable cannot be replaced: scp fails with "Failure"), copy, chmod 0755, start.
No glibc version in sight, so the same file runs on Debian, Alpine or a distroless
image.

## 8. Operations checklist

* **healthz** is the liveness probe; point your monitor at it.
* Watch **peer connected / peer disconnected** lines to confirm phones are not
  being killed by the OS battery manager.
* Rotating a token = new room: all devices must be reconfigured, old blobs are
  unreachable, which is exactly what you want after a leak.
* No backup story by design: the relay keeps one value per room in RAM. If you
  need history, that is a v2 feature, not a config flag.

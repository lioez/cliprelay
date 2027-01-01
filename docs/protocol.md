# ClipRelay wire protocol v1

Status: stable enough to build clients against. Anything not described here is
an implementation detail and may change.

## 1. Model

~~~
device A ──┐                        ┌── device B (macOS)
           ├── wss://relay/ws ──────┤
device C ──┘   (sealed blobs only)  └── device D (Android)
~~~

* One **room token** == one room. Every device that presents the same token
  joins the same room and sees the same clipboard stream.
* The relay is a **dumb fan-out**. It stores exactly one value per room (the
  latest sealed blob) so a device that was offline catches up on reconnect.
* **All clipboard content is encrypted on the client.** The relay sees only
  base64 blobs. A stolen relay disk or a curious operator learns nothing about
  clipboard contents.

## 2. Transport

* WebSocket over TLS: **GET /ws?device=NAME**
* Auth header: **Authorization: Bearer <room-token>** (required; credentials in query parameters are rejected).
* Token minimum length 16 characters, recommended 32+ random bytes, base64url.
* The server answers with **401** when the header is absent and **400** when the
  token is too short.
* Server-to-client keepalive: WebSocket **ping** every 25 s. Clients should
  answer with **pong** (the browser/WS library usually does this automatically)
  and are considered gone after two missed rounds.
* Non-WS endpoints: **GET /healthz** returns the literal text **ok**;
  **GET /** returns a short human-readable banner; **GET /status** returns the
  aggregate JSON below.

### 2.1 GET /status (unauthenticated, aggregate only)

~~~
{"service":"cliprelay-server","version":"0.1.0","protocol":1,
 "uptime_s":49,"rooms":1,"online_devices":1,"max_blob_bytes":8388608,
 "last_fanout_ms":0,"last_fanout_ago_s":null,"last_activity_ago_s":41}
~~~

Deliberately unauthenticated, so it must never leak room ids, tokens or device
names: counts and timestamps only. **last_fanout_ms** is 0 until the first
fan-out after process start; the two ***_ago_s** fields are null in that case.
Dashboards poll it; nothing in the sync path depends on it.

## 3. Authentication and rooms

The relay never persists tokens. On connect it computes

~~~
room_id = hex(sha256(token))[0..24]
~~~

and routes the socket to that room. Two consequences:

1. Restarting the relay loses the latest value but not the room membership —
   membership is implicit in the token.
2. Rotating the token is a "new room": all devices must be updated together.
   That is the intended emergency stop (leaked token = new token, done).

Every peer in a room receives every push except its own (the server filters by
connection id, so a device never sees an echo of what it just sent).

## 4. Frames

All frames are UTF-8 JSON, one object per WebSocket text message.

~~~
{
  "v": 1,
  "type": "push" | "welcome" | "pong" | "error",
  "id": "6f1a...",          // 128-bit hex, sender-generated
  "ts": 1765100000123,       // unix ms, sender clock
  "device": "macbook",       // optional, sender display name
  "seq": 42,                 // optional, server-assigned per room
  "blob": { "n": "...", "c": "..." },
  "error": "payload too large"
}
~~~

Unknown fields must be ignored. Unknown **type** values must be ignored (that is
how v1 clients survive a v2 server).

### 4.1 welcome (server -> client, once, on connect)

~~~
{"v":1,"type":"welcome","id":"...","ts":...,"seq":12,"blob":{"n":"...","c":"..."}}
~~~

**seq** is the last sequence number the room has handed out; **blob** is the most
recent sealed payload. It is absent only when the room never received a push,
or the room cache expired or was evicted. A client that just started
(or just woke up) applies this blob immediately: that is the "phone was killed
in the background, reconnect, clipboard catches up" path.

### 4.2 push (client -> server, then server -> every other client)

Client sends **type=push** with a **blob** and no **seq**. The server

1. rejects it if **v != 1** or the blob exceeds the size limit,
2. increments the room counter, stamps **seq** and **device**,
3. stores it as the room's latest value,
4. forwards the stamped frame to all other peers.

The frame a peer receives is the sender's frame plus **seq**. Peers must treat
**id** as an idempotency key: applying the same id twice is a no-op.

### 4.3 pong

Clients may answer a server ping with a **pong** frame; the server replies to a
client **pong** with its own **pong**. Purely diagnostic.

### 4.4 error

~~~
{"v":1,"type":"error","error":"payload too large: 9437184 > 8388608 bytes"}
~~~

The connection stays open; the offending frame is dropped.

## 5. Sealed payload

Inside **blob**, before encryption:

~~~
{ "k": "text",  "t": "hello 世界" }
{ "k": "image", "mime": "image/png", "w": 2560, "h": 1440, "b64": "iVBOR..." }
~~~

Text is JSON-escaped UTF-8, so newlines, emoji and CJK round-trip exactly.
Images are **PNG** (`image/png`), **WebP** (`image/webp`), or **JPEG** (`image/jpeg`)
on the wire (lossless for screenshots, high-quality lossy for large photos) so
every receiver can decode them cross-platform without native platform codecs.

## 6. Cryptography

~~~
key    = Argon2id(passphrase, salt = hex(sha256(token)), m=64MiB, t=3, p=1, len=32)
nonce  = 24 random bytes per message
ct     = XChaCha20-Poly1305(key, nonce, plaintext)
blob.n = base64(nonce)
blob.c = base64(ct || 16-byte tag)
~~~

* The salt is derived from the token so a device only needs two secrets:
  token + passphrase. Both are required.
* XChaCha20 gives a 24-byte nonce, so random nonces are safe without counters.
* A failed decrypt means wrong passphrase or a corrupted blob: report it and
  keep the connection, do not retry the same blob.
* The relay cannot verify the ciphertext, which is the point. An attacker with
  full control of the relay can drop or replay frames, but cannot read or forge
  them: v1 does not authenticate outer frame metadata or prevent relay replay. The id only suppresses accidental duplicate delivery.

### 6.1 Why both a token and a passphrase

* **Token** = authorization. Whoever has it can join the room and burn CPU on
  the relay. Rotate it to evict a device.
* **Passphrase** = confidentiality. It never leaves the device and never
  appears in the WebSocket URL, so a relay that logs query strings still learns
  nothing.

## 7. Limits

| Knob | Default | Where |
| --- | --- | --- |
| max sealed blob on the wire | 8 MiB | CLIPRELAY_MAX_BLOB_BYTES |
| max plaintext per message | 2 MiB | client **--max-bytes** |
| text length | counts against the same limit | client |
| reconnect backoff | 0.5 s .. 30 s, doubling | client |
| poll interval | 300 ms | client **--interval-ms** |

Plaintext size is the serialized UTF-8 payload JSON before encryption. Sealed size is the combined base64 nonce and ciphertext length. Under resource pressure the relay may evict inactive rooms or coalesce pending updates to the latest value.

Oversized payloads are dropped **client side** before sealing when possible, so
the phone never has to serialize what it cannot send.

## 8. Reconnect and duplicate suppression

Clients remember a SHA-256 of the last value they either sent or applied. The
poller skips anything hashing to that value, which prevents the classic
ping-pong loop (A applies B's text, poller sees new text, pushes it back).

On reconnect the client receives **welcome**; if the blob's id equals the last
applied id, it is skipped.

## 9. Versioning

* **v** is the protocol major version. v1 servers refuse other values with an
  error frame.
* Additive changes (new optional fields, new frame types) stay in v1; clients
  ignore what they do not know.
* Anything that changes key derivation or byte layout bumps **v**.

## 10. Conformance checklist for a new client

1. Connect with a bearer token, send **device** in the query string.
2. Derive the key once at startup (Argon2id is deliberately slow).
3. Apply **welcome.blob** if present.
4. On local clipboard change: seal, wrap in **push**, send.
5. On **push**: decrypt, apply to clipboard, remember hash and id.
6. Ignore own echo (the server filters it, but do not rely on it).
7. Reconnect with exponential backoff; re-derive nothing.
8. Never send plaintext, never log plaintext, never put the passphrase in argv.

On desktop reconnect, a pending local change takes priority over the welcome snapshot. Pausing invalidates previously queued changes.

## Managed rooms (v2 membership)

Managed rooms use `POST /v2/rooms` with JSON and `GET /v2/ws` for the
existing v1 clipboard frame layout. The legacy `/ws` is a separate namespace.
Clients generate 128-bit lowercase hex room/member IDs and 256-bit lowercase
hex secrets. A member authenticates with `Authorization: Bearer m2.ROOM.MEMBER.SECRET`.
The managed Room ID is the token input to the existing KDF, with a fresh
client-generated passphrase that the server never receives.

The JSON request field `op` selects an operation:
- `create`: `room`, `member`, `secret`, `name` (room name), `device`.
- `join`: `room`, `member`, `secret`, `code` (invite), `device`.
- `info`, `leave`: member authentication only.
- `invite`: administrator authentication only.
- `dissolve`: administrator only. Returns an empty JSON object, disconnects all
  peers, discards the snapshot and revokes all memberships and invitations.
  Older servers reject this operation. Never fall back to leave.
- `kick`: administrator authentication and `member` (target ID).

Create, join and info return `{room,name,self,members:[{id,device,admin,online}]}`.
Invite returns `{code,expires_at}` (Unix ms). Leave and kick return an empty
JSON object. Failed authentication returns 401, role violations return 403,
invalid or consumed invitations return 409. Repeating a successful create
or join with the same credentials returns the existing membership. A fresh
invitation never authorizes a different credential for an existing member ID.

Invitation QR/text format is `cliprelay://join#BASE64URL`, without padding.
The fragment decodes to UTF-8 JSON `{v:2,server,room,code,key}`.
The server address is an HTTPS origin. Only the code and member registration
are sent to the server. Invites are single-use and expire after ten minutes.
A device reconnects with its stored member credential. A kicked or departed
device needs a fresh invite and fresh credential, even on the same device.

A persistent server stores only membership metadata and hashes of secrets.
The room administrator is the first member. On administrator departure,
the remaining member with the oldest join order succeeds them. The last
departure removes the room. A fresh server without a management state path
continues serving v1 only. Clipboard snapshots and connection presence are
in-memory. A kicked client is disconnected and can no longer send or receive
through the relay. Previously authorized devices may retain plaintext and key
material already received.

A managed room with a single registered device expires after 30 days offline.
Reconnection or a new invitation resets the grace period. Old metadata starts
with a full grace period. The server persists the offline start time only for
singletons. Rooms with multiple members are retained even when all are offline.

## Room diagnostics

`POST /v2/diagnostics` accepts `{events:[{time_ms,component,level,version,fault,http_status?}]}`
in batches of up to 32 events and returns HTTP 204. `GET /v2/diagnostics` returns
`{events:[...]}` in reverse storage order, scoped to the current room, capped
at 100 entries. Both use the normal room Authorization header. A legacy room
must still have a connected peer. A managed room requires a current member
credential. Client events are validated and mapped to fixed levels,
components and fault codes before storage. Automatic retries are limited to
events recorded under the same relay and credential. Local routing tags are
never transmitted. Each newly created managed room has a separate persistent
diagnostic namespace, even when an old room ID is reused. GET events may include a device string resolved from the current authenticated
membership roster. Ignore client-supplied device names and identifiers on POST.
Do not expose internal attribution tags to room clients. Legacy records and
former memberships omit device. Older relays can return 404.

## Explicit transfers (2026-12-12)

POST /v2/transfers with a v2 member bearer token. No clipboard sequence or snapshot
changes. A sender posts offer(id, to, meta), where id is fresh 128-bit hex and
to is a member ID. list returns the caller's incoming offers and room reports.
An offer contains only sealed metadata. Only the recipient may accept or reject.
Until accept the relay refuses content. status returns the next requested block.
put(index,data) and get(index) form a bounded one-block relay. Advancing get
acknowledges the previous block. done or cancel ends the session. Offers expire
after 10 minutes of inactivity. Reports use report(id,meta), readable by the
room for up to seven days, removable by the publisher. All transfer state is
volatile and bounded. Recheck membership on every request.

Seal JSON as v1 text with a distinct KDF salt input "transfer-v1/" + room ID.
Bind metadata and 512 KiB chunks to id, sender, recipient and index (-1 for
metadata). Verify final byte count and SHA-256 before publishing a local file.
For direct delivery, encrypted metadata may include a private IPv4 endpoint
and random per-transfer capability. The receiver connects after explicit choice;
TCP requests are capability + space + decimal index + LF, responses are single
lines of sealed block JSON. Never send a membership credential over LAN.
No automatic switch from direct to relayed data after a failed connection.

pending returns a list of incoming file IDs only. A recipient resuming a
partial download can send the next complete block number as start in accept.
Active LAN sessions refresh their lease via status. The encrypted metadata
object contains id, from, to (empty for a report), index, name, size, time,
device and either report text or sha (lowercase hex). Optional host, port and
cap advertise the sender's LAN socket. Block data is standard padded Base64.
The server caps offers and reports at eight each per room, 48 total. Restart
discards offers and reports. Rejection is cancel by the recipient.

## Optional local USB text helper

No relay changes. On the primary Android profile an explicitly armed app accepts
one local socket pair through a Binder callback from UID 2000. The helper checks the app UID before
registering a listener. Big-endian int 0x43524231 starts the session, app byte
1 authorizes it. For each change the helper sends int 0 and waits for the
app's byte (1 read, 0 skip). Helper int -2 confirms registration. Positive lengths carry UTF-8 text up to 2 MiB,
-1 requests ordinary image handling. EOF ends the session. No startup replay.

## Direct LAN binary stream (`lan2`, 2026-12-31)

Backwards-compatible upgrade to the explicit-transfer LAN socket (no relay
schema changes required). The encrypted offer metadata object adds optional
`"lan2": 1`. Old receivers ignore it and continue using the v1 ASCII line
protocol. New receivers connect to the same `host:port` listener and demux by
the first 4 bytes:

- If the first 4 bytes are `CRL2` (`0x43 0x52 0x4C 0x32`), the socket runs the
  persistent `lan2` binary encrypted stream.
- Otherwise, the sender handles the legacy v1 `<cap> <index>\n` single-block
  request.

Client -> sender handshake (44 bytes, `TCP_NODELAY` enabled):

```
magic (4B) = "CRL2"
cap (16B raw, hex-decoded meta.cap)
start_block (u64 BE)
block_size (u32 BE; default 524288, sender accepts 65536..=2097152)
client_nonce (12B random)
```

Per-connection session key (32 bytes, derived from the existing
`transfer-v1/<room>` Argon2id key):

```
session_key = SHA-256(
    "cliprelay-lan2-v1" || transfer_key_32 || id_16 || from_16 || to_16 ||
    cap_16 || client_nonce_12
)
```

Sender -> client frames (sequential from `start_block` to EOF):

```
tag (1B): 0x01 = DATA, 0x02 = EOF, 0x03 = ERR
seq (u64 BE, starts at 0 and increments by 1 per frame)
ct_len (u32 BE, plaintext length + 16-byte tag)
ciphertext || tag (ct_len bytes)
```

Each frame is encrypted with RFC 8439 `ChaCha20-Poly1305`:
- 12-byte nonce: `[0, 0, 0, 0] || seq_u64_be`.
- 65-byte AAD: `id_16 || from_16 || to_16 || block_index_u64_be || tag || seq_u64_be`
  (where `block_index = start_block + seq` for DATA, or `total_blocks` for EOF/ERR).

Once the receiver verifies `EOF`, total byte count and SHA-256, it writes a
1-byte ACK (`0xAC`) so the sender can exit immediately without waiting for a
relay poll. While a `lan` transfer is active, the sender replaces per-block
`status` requests with a low-frequency background lease heartbeat (30 s). Direct
failure must never fall back silently to public relay.

## Directed transfer event hints (`transfer_event`, 2026-12-31)

Additive v1 frame on the existing authenticated `/v2/ws` managed-room socket.
Legacy `/ws` rooms and clipboard snapshots are unaffected.

Server -> client frame:

```json
{
  "v": 1,
  "type": "transfer_event",
  "id": "<32-hex transfer id>",
  "ts": 1798730000000,
  "event": "offer" | "accepted" | "rejected" | "cancelled" | "done" | "expired"
}
```

Design constraints:
- **Zero sensitive payload**: no filename, byte size, IP, key, or file content.
  Clients treat the frame purely as an invalidation hint and still fetch
  authoritative state via authenticated `POST /v2/transfers` (`pending` /
  `list` / `status`).
- **Isolated from clipboard state**: `transfer_event` never mutates `room.latest`,
  never increments `room.seq`, and never travels through the clipboard
  `watch::channel` (each WebSocket peer carries a separate bounded `mpsc` queue
  for hints, dropping non-blockingly when full so clipboard fan-out is never
  delayed).
- **Directed per-member delivery**:
  - `offer`: sent only to recipient `e.to` (or to other room members for
    `report`). Unrelated devices in the same room receive nothing.
  - `accepted`: sent only to sender `e.from`.
  - `rejected` / `cancelled`: sent to both `e.from` and `e.to`.
  - `done`: sent to sender `e.from`.
- **Backwards compatibility & fallback**: older clients ignore unknown frame
  types and continue polling. Newer clients still run low-frequency catch-up
  checks on reconnect, screen wake, and slow timers. Disabling file transfer on
  a client stops processing these hints.

---

# ClipRelay temporary session protocol v3 (M1, 2027-01-01)

Status: **M1 implemented (server + protocol helpers + local isolation tests)**.
Browser UI (`/t`, M2) and Android UI (M3) are not yet implemented.

The v3 temporary session protocol is completely isolated from v1 (`/ws`),
v2 (`/v2/ws`, `/v2/rooms`), file transfers (`/v2/transfers`), and diagnostics
(`/v2/diagnostics`). Temporary state lives strictly in server memory: it is
never persisted to `rooms.json`, never touches `room.latest` or `room.seq`,
never emits `transfer_event`, and never survives a server restart.

## 11. Server configuration (`CLIPRELAY_TEMP_MODE`)

| Value | Behavior |
| --- | --- |
| `off` (default / invalid) | All `/v3/temp/*` endpoints return `503 Service Unavailable`. Invalid values fail closed to `off`. |
| `managed_only` | Anonymous browsers may register a wait-for-scan pairing request (`POST /v3/temp/pair`). Creating a host short-code slot or approving a pairing requires a valid v2 member credential (`Authorization: Bearer m2.*`). v1-only servers reject approval/creation. |
| `allowlist` | Same as `managed_only`, plus the v2 room ID, member ID, or `room:member` must appear in `CLIPRELAY_TEMP_ALLOWLIST` (comma-separated). An empty allowlist rejects all approvals/creations. |
| `open` | Allows anonymous session creation/approval, subject to strict rate limits and resource caps. Even in `open` mode, explicit pairing confirmation and both-end `key_confirm` frames are mandatory before any content frame is relayed. |

Optional resource limits (hard-clamped, memory-only):
- `CLIPRELAY_TEMP_MAX_SESSIONS` (default `16`)
- `CLIPRELAY_TEMP_MAX_CONNS` (default `32`)
- `CLIPRELAY_TEMP_MAX_PENDING_PAIRS` (default `64`)
- `CLIPRELAY_TEMP_MAX_BUFFER_BYTES` (default `16777216`, 16 MiB global queued frame budget)
- `CLIPRELAY_TEMP_MAX_DURATION_MS` (default `7200000`, 2 hours; clamped to 8 hours max)
- `CLIPRELAY_TEMP_ALLOWED_ORIGINS` (optional comma-separated origins; when unset, browser WebSocket upgrades carrying an `Origin` header must match the request `Host`).

## 12. Roles, credentials, and scope

| Role | Token prefix | Scope |
| --- | --- | --- |
| Waiting guest | `tp.` (64-hex random) | Only its own `pair_id`: read own pair status, cancel own pair, attach waiting WS. Cannot read other pairs or any session content. |
| Pending host (short-code slot) | `tp.` (64-hex random) | Only its own `pair_id`: read own slot/pending joins, approve a specific `join_id`, cancel slot. |
| Session host | `th.` (64-hex random) | Bound to one `session_id`: `status`, `lock`, `unlock`, `extend`, `end`, send/recv over `/v3/temp/ws`. |
| Session guest | `tg.` (64-hex random) | Bound to one `session_id`: `status`, `lock` (self-lock allowed), `end`, send/recv over `/v3/temp/ws`. **Cannot** call `unlock` or `extend`. |

Credentials MUST be sent in `Authorization: Bearer <token>` (HTTP) or the first
JSON frame (WebSocket). Credentials in URL query parameters are rejected (`401`).
The server stores only SHA-256 digests of active `pair_token`, `host_token`,
and `guest_token` credentials. **Exception (M1-H, bounded in-memory handoff):**
between `POST /v3/temp/approve` and the guest's first authenticated `/v3/temp/ws`
connection, the server holds a short-lived `ApprovedHandoff` in memory containing
the issued `guest_token` (max 60 s, never persisted to disk, never logged). It
is erased immediately upon guest WS auth, session termination (`ended` /
`expired` / `confirm_timeout`), handoff expiry, or server restart. The server
never receives or holds client-side X25519 private keys, HKDF-derived content
keys, or plaintext.

## 13. Pairing & E2E key confirmation

### 13.1 Cryptography & encoding contract (client-side only)

The relay never receives private keys, shared secrets, content keys, or
plaintext.

**Canonical field encodings (strict):**

| Field | Format | Length / rule |
| --- | --- | --- |
| `pair_id`, `join_id`, `session_id`, `msg.id` | Lowercase hex | Exactly 32 chars (16 random bytes) |
| `guest_pk`, `host_pk` | **Unpadded Base64URL** (RFC 4648 §5) | Exactly 43 chars (decodes to 32 bytes) |
| `host_confirm`, `guest_confirm`, `key_confirm.tag` | **Unpadded Base64URL** (RFC 4648 §5) | Exactly 43 chars (decodes to 32 bytes) |
| `blob.n` | Standard padded Base64 | 32 chars (decodes to 24-byte XChaCha20 nonce) |
| `blob.c` | Standard padded Base64 | Ciphertext + 16-byte Poly1305 tag |
| `expires_at`, `confirm_deadline`, `ts` | Unix epoch milliseconds | Integer `i64` (UTC) |
| `server_origin` | Normalized origin | Scheme lowercase (`https://`), host lowercase, no trailing slash, no path/query |
| Text payload | UTF-8 JSON inside `blob` | `{"k":"text","t":"..."}` (preserves leading zeros, spaces, tabs, newlines, emoji) |
| Image payload | UTF-8 JSON inside `blob` | `{"k":"image","mime":"image/png"\|"image/webp"\|"image/jpeg","w":u32,"h":u32,"b64":"<std base64>"}` |

- Ephemeral key exchange: **X25519** (`guest_pk` / `host_pk`, 32 bytes unpadded base64url).
- Transcript hash:
  `th = SHA-256("cliprelay-temp-v3-transcript" || lp(server_origin) || lp(pair_id) || lp(host_pk_raw_32) || lp(guest_pk_raw_32) || lp(preset) || expires_at_u64_be)`
  where `lp(s) = u32_be(len(s)) || s`.
- Key schedule (HKDF-SHA256 with `ikm = X25519(sk, pk)`, `salt = th`):
  - `k_h2g = HKDF-Expand(prk, "cliprelay-temp-v3-h2g", 32)` (host -> guest content key)
  - `k_g2h = HKDF-Expand(prk, "cliprelay-temp-v3-g2h", 32)` (guest -> host content key)
  - `k_confirm = HKDF-Expand(prk, "cliprelay-temp-v3-confirm", 32)` (key confirmation key)
  - `sas = u32_be(HKDF-Expand(prk, "cliprelay-temp-v3-sas", 4)) % 10000` (4-digit verification code displayed on both ends)
- Confirmation tags (unpadded base64url, 43 chars):
  - `host_confirm = HMAC-SHA256(k_confirm, "host" || th)`
  - `guest_confirm = HMAC-SHA256(k_confirm, "guest" || th)`
- Content encryption (**v3 formal message format**, distinct from v1/v2 `Crypto::seal`):
  - Cipher: **XChaCha20-Poly1305** with directional key (`k_h2g` for host → guest, `k_g2h` for guest → host) and random 24-byte nonce per message.
  - Message ID: 32-char lowercase hex generated **before** encryption and placed in `msg.id`.
  - AAD (UTF-8 bytes): `session_id || ":" || role || ":" || msg_id`
    (e.g. `0123...abcd:host:89ab...ef01`). Any mismatch in `session_id`, sender
    `role`, or `msg_id` MUST fail AEAD decryption.
  - Wire frame: `{"v":3,"type":"msg","id":"<msg_id>","blob":{"n":"<std b64 24B>","c":"<std b64 ct+tag>"}}`.
- **No content before confirmation**: until both peers send `key_confirm`,
  receive & verify the peer's HMAC tag, AND see `state: "connected"`, clients
  MUST NOT send or display content frames. Server also rejects `msg` frames
  before both confirmation tags are delivered.

### 13.2 QR wait-for-scan flow (preferred) & timing table

| Stage | Known by Guest (browser `/t`) | Known by Host (Android / authorized client) | Active deadline |
| --- | --- | --- | --- |
| 1. `POST /v3/temp/pair` (`mode: "wait"`) | `server_origin`, `pair_id`, `pair_token`, `guest_pk`, `preset`, `pair_expires_at` | — | `pair_expires_at` (2 min) |
| 2. Scan QR (public fields only) | Same as above | `server_origin`, `pair_id`, `guest_pk` | `pair_expires_at` (2 min) |
| 3. `POST /v3/temp/approve` | Waiting on WS or polling `GET /v3/temp/status` | Generates `host_pk`, selects final `preset` + `session_expires_at`, computes `th`, `SAS`, `host_confirm`, receives `session_id` + `host_token` | `confirm_deadline` (60 s, ≤ `session_expires_at`) |
| 4. `POST /v3/temp/claim` (or WS hint + claim) | Receives `session_id`, `guest_token`, `host_pk`, `host_confirm`, final `preset`, `session_expires_at`; verifies `host_confirm` locally | Same as step 3 | `confirm_deadline` (60 s, ≤ `session_expires_at`) |
| 5. WS auth + `key_confirm` | Sends `guest_confirm`; waits for `host_confirm` frame + `state: "connected"` | Sends `host_confirm`; waits for `guest_confirm` frame + `state: "connected"` | `session_expires_at` (hard deadline) |

Three deadlines are strictly separated:
1. **Pair request TTL (`pair_expires_at`)**: 2 min (`wait`) / 5 min (`host_code`).
2. **Confirmation window (`confirm_deadline`)**: 60 s from approval, capped at `session_expires_at`. Heartbeats and reconnects do NOT extend it.
3. **Session hard deadline (`session_expires_at`)**: chosen by host at approval (within server max), never extended by heartbeats or guest requests.

1. Guest calls `POST /v3/temp/pair` `{ "mode": "wait", "guest_pk": "...", "device_hint": "...", "preset": "custom" }`.
   Server returns `{ "pair_id", "pair_token", "expires_at", "ttl_ms": 120000 }`.
2. Guest renders QR containing ONLY public fields:
   `{ "v": 3, "server": "<https origin>", "pair_id": "...", "guest_pk": "..." }`.
   Never includes `pair_token` or any persistent room credential.
3. Host scans QR, shows server origin, device hint, preset, expiration, and
   SAS. Host calls `POST /v3/temp/approve` (with v2 bearer when required by
   `CLIPRELAY_TEMP_MODE`) `{ "pair_id", "host_pk", "host_confirm", "preset", "duration_ms"?, "expires_at"?, "device_hint"? }`.
4. Server atomically consumes the `pair_id` (preventing duplicate/concurrent
   approvals and replay), creates the session in `pending_confirm`, stores a
   short-lived `ApprovedHandoff` (60 s TTL, tied to `pair_token_digest` and
   `session_id`), optionally pushes a best-effort `pair_approved` hint on the
   waiting WS, and returns `{ "session_id", "host_token", "state": "pending_confirm", "preset", "expires_at", "confirm_deadline", "idle_shield_ms", "idle_lock_ms", "idle_end_ms" }`.
5. Guest polls read-only `GET/POST /v3/temp/status` (sees `"state": "approved"`,
   `"claim_available": true`) and claims the handoff via **`POST /v3/temp/claim`**
   with `Authorization: Bearer <pair_token>`. `POST /v3/temp/claim` is
   idempotent for the original `pair_token` holder until the guest authenticates
   on `/v3/temp/ws` (which immediately erases the handoff), the session ends,
   or the 60 s claim window expires.
6. Both connect to `GET /v3/temp/ws`, authenticate with their first frame, and
   exchange `key_confirm` (server caches the public confirmation tag until
   `connected` so either side connecting first reliably receives the peer's
   tag). Once both confirm, state becomes `connected`. Clients MUST verify the
   peer's HMAC tag before accepting or sending content.

### 13.3 Six-digit short-code flow (backup)

1. Authorized host calls `POST /v3/temp/pair` `{ "mode": "host_code", "host_pk": "...", "device_hint": "...", "preset": "class", "duration_ms"?, "expires_at"? }`.
   Server returns `{ "pair_id", "pair_token", "short_code": "123456", "expires_at" (pair_expires_at), "pair_expires_at", "ttl_ms": 300000 }`.
2. Guest enters the 6-digit code and calls `POST /v3/temp/join` `{ "short_code": "123456", "guest_pk": "...", "device_hint": "..." }`.
   The short code ONLY locates the pending slot (max 3 pending joins per slot).
   Server returns `{ "pair_id", "join_id", "pair_token", "host_pk", "preset", "duration_ms", "requested_expires_at", "expires_at" (pair_expires_at), "pair_expires_at" }`.
   Note: `pair_expires_at` is the **pairing slot deadline** (5 min); the final
   **session deadline** (`session_expires_at`) is returned by `approve` / `claim`.
3. Host reviews pending joins via `GET/POST /v3/temp/status` (sees `join_id`,
   `guest_pk`, `device_hint`), selects the final `preset` and `expires_at`
   (`session_expires_at`), computes `th`, `SAS`, and `host_confirm`, and calls
   `POST /v3/temp/approve` with `{ "pair_id", "join_id", "pair_token", "host_pk", "host_confirm", "preset", "expires_at" }`.
4. Guest claims `POST /v3/temp/claim` (same as QR flow), computes `th` and `SAS`
   from the **exact** final `preset` and `expires_at` returned by `claim`,
   verifies `host_confirm` in constant time, and displays the SAS **only after
   all final parameters are received** — before connecting `/v3/temp/ws` and
   sending `guest_confirm`. If the host changed `preset` or duration before
   approving, any earlier preview is discarded and recomputed against the final
   values.
5. Refreshing a code cancels the old `pair_id` (`replace_pair_id` optional in
   `POST /v3/temp/pair`), immediately invalidating the old QR and short code.

### 13.4 Error codes & M2 client actions

| Code | HTTP / WS | Retryable? | Recommended client UX |
| --- | --- | --- | --- |
| `temp_disabled` | 503 | No | 当前中转未开启临时服务 |
| `v2_required` / `allowlist_empty` / `not_allowlisted` | 403 | No | 当前账号或房间无临时建房权限 |
| `pair_expired` | 410 | No (new pair) | 二维码或连接码已过期，请刷新重扫 |
| `code_not_found` / `invalid_short_code` | 404 / 400 | Yes (check input) | 六位连接码错误或已失效 |
| `pair_cancelled` | WS / 409 | No (new pair) | 房主拒绝或取消了连接 |
| `join_limit_reached` | 409 | Later | 该连接码待确认人数已满 |
| `session_capacity_reached` / `pair_capacity_reached` / `conn_limit_reached` | 503 | Yes (backoff) | 当前服务器容量已满，请稍后再试 |
| `confirm_timeout` | WS / 410 | No (new pair) | 配对确认已超时，请重新配对 |
| `confirm_delivery_failed` | WS | Yes (retry before 60 s timeout) | 对端确认队列拥塞，请稍候重试或重新配对 |
| `frozen` | WS | Auto-reconnect (≤30 s) | 正在等待网络恢复（暂不补发） |
| `locked` | WS | Wait for host unlock | 当前会话已锁定 |
| `ended` / `deadline` / `idle_end` | WS / 410 | No (new pair) | 当前会话已结束并清空 |
| `origin_rejected` | 403 | No | 来源地址不匹配，请从本服务器 `/t` 打开 |

## 14. HTTP endpoints (all state changes are POST-only)

| Method & path | Auth | Purpose |
| --- | --- | --- |
| `POST /v3/temp/pair` | none (`wait`) or mode policy (`host_code`) | Create one-time QR pair or host short-code slot |
| `POST /v3/temp/join` | none (rate-limited) | Attach a guest join request to a short-code slot |
| `POST /v3/temp/approve` | mode policy (+ `pair_token` for `host_code`) | Atomically approve pair/join, create session in `pending_confirm` + short-lived handoff |
| `POST /v3/temp/claim` | `pair_token` | Idempotently retrieve `pair_approved` handoff (erased on guest WS auth / session end / 60 s TTL) |
| `POST /v3/temp/cancel` | `pair_token` | Cancel pending pair/join (idempotent) |
| `POST /v3/temp/lock` | `host_token` or `guest_token` | Lock active session; blocks content frames |
| `POST /v3/temp/unlock` | `host_token` only | Unlock locked session |
| `POST /v3/temp/extend` | `host_token` only | Extend `expires_at` before expiry (clamped to server max) |
| `POST /v3/temp/end` | `host_token` or `guest_token` | Destroy session and revoke all tokens (idempotent) |
| `POST /v3/temp/status` / `GET /v3/temp/status` | `Authorization: Bearer <tp.\|th.\|tg.>` | **Strictly read-only** status (never returns `guest_token`, never consumes handoff) |
| `GET /v3/temp/ws` | First JSON frame (`5 s` timeout) | Dedicated WebSocket for temp pairing and E2E content |

`GET` on any state-mutating route returns `405 Method Not Allowed`.

## 15. Session lifecycle, presets, and state machine

States:
`waiting` → `pending_confirm` → `connected` ↔ `locked` / `frozen` → `ended` | `expired`.

| Preset | Default duration | `idle_shield_ms` | `idle_lock_ms` | `idle_end_ms` |
| --- | --- | --- | --- | --- |
| `quick` | 10 min (`600_000`) | 1 min (`60_000`) | 3 min (`180_000`) | 5 min (`300_000`) |
| `class` | 90 min (`5_400_000`) | 3 min (`180_000`) | 10 min (`600_000`) | `null` (locks only; hard-ends at `expires_at`) |
| `custom` (default) | 30 min (`1_800_000`) | 3 min (`180_000`) | `null` (manual only) | 10 min (`600_000`) |

Lifecycle invariants:
- **Absolute deadline**: `expires_at` is checked on every HTTP call, WS frame,
  and delivery — never only by a background timer.
- **Heartbeat ≠ activity**: WS `ping`/`pong` and `status` calls never refresh
  `last_activity_at`. Only explicit `msg` or `activity` frames from a
  `connected` peer do.
- **Locking vs shielding vs destroying**:
  - Shielding is local-only UI privacy (M2 browser tab blur / idle).
  - Locking is server-enforced: `msg` frames are rejected; only host `unlock`,
    host `extend`, `end`, `status`, and keepalive are allowed. Reconnect does
    not unlock.
  - Ending/expiring is terminal and irreversible: all tokens and queues are
    cleared, best-effort `ended`/`expired` is emitted, and sockets are closed.
- **Short disconnect freeze (both peers required to resume)**: when either peer
  disconnects from `connected` or `locked`, the session enters `frozen` for at
  most `30_000 ms` (never past `expires_at`). Content delivery pauses; no
  offline buffering or replay. **Both** original peers must be connected with
  their valid tokens to resume the previous state (a single peer reconnecting
  repeatedly neither resumes the session nor resets `frozen_until`). Exceeding
  the grace destroys the session.
- **Pending confirmation timeout**: `pending_confirm` expires independently
  after `60_000 ms` (capped at `session.expires_at`), clearing any unclaimed
  handoff, revoking tokens, and freeing the session slot. Heartbeats do not
  extend it.
- **Delivery-time re-check**: before writing any queued content frame (`msg` or
  `ack`) from a peer's outbound channel to the socket, the server re-verifies
  that the session is `connected`, not expired, and that the socket's `conn_id`
  is still current. Stale frames are discarded silently (never replayed after
  unlock). Already-transmitted bytes cannot be recalled by the server, so M2
  clients must still apply local tab-blur shielding and deadline screen-wipe.
- **Terminal dominance**: concurrent `approve`, `extend`, `unlock`, `msg`, or
  reconnect operations cannot transition out of `ended` or `expired`.

## 16. WebSocket frames (`/v3/temp/ws`)

All frames are UTF-8 JSON with `"v": 3` (max wire frame size matches
`max_blob_bytes + 64 KiB`, default `8 MiB + 64 KiB`).

Client -> Server:
- `{"v":3,"type":"auth","role":"host"|"guest","session_id":"...","token":"th....|tg...."}` (must arrive within 5 s)
- `{"v":3,"type":"auth","role":"pair","pair_id":"...","token":"tp...."}` (waiting socket for `pair_approved` / `pair_expired` / `pair_cancelled`)
- `{"v":3,"type":"key_confirm","tag":"<base64url hmac>"}`
- `{"v":3,"type":"msg","id":"<32-hex>","blob":{"n":"...","c":"..."}}` (online-only relay, max `8 MiB` sealed blob)
- `{"v":3,"type":"ack","id":"<32-hex>"}` (delivery receipt forwarded to sender)
- `{"v":3,"type":"activity"}` (explicit user interaction hint; ignored when locked/frozen)
- `{"v":3,"type":"ping"}` (does NOT refresh `last_activity_at`)

Server -> Client:
- `{"v":3,"type":"authed","state":"...","session_id":"...","expires_at":...,"preset":"...","idle_shield_ms":...,"idle_lock_ms":...,"idle_end_ms":...,"remaining_ms":...}`
- `{"v":3,"type":"pair_approved","pair_id":"...","session_id":"...","guest_token":"...","host_pk":"...","host_confirm":"...","expires_at":...,"preset":"..."}`
- `{"v":3,"type":"key_confirm","from":"host"|"guest","tag":"..."}`
- `{"v":3,"type":"msg","id":"...","from":"host"|"guest","ts":...,"blob":{"n":"...","c":"..."}}`
- `{"v":3,"type":"ack","id":"...","from":"host"|"guest"}`
- `{"v":3,"type":"state","state":"connected"|"locked"|"frozen"|"ended"|"expired","reason":"...","expires_at":...,"remaining_ms":...}`
- `{"v":3,"type":"pong"}`
- `{"v":3,"type":"error","code":"...","error":"..."}`

## 17. Rate limiting & backpressure

- Per-`pair_id` / `short_code`: 5 failed join lookups invalidate the short code
  without penalizing other users behind the same school/lab NAT IP.
- Per-IP: sliding 60 s window with generous request budget (120 req/min general,
  15 failed short-code lookups/min before a brief 30 s cooldown).
- Global limits: `max_sessions`, `max_conns`, `max_pending_pairs`, and
  `max_buffer_bytes` (tracked atomically across queued outbound frames).
- Slow consumers: each WS peer uses a bounded `mpsc` queue (16 frames). If a
  peer falls behind and the queue overflows, the slow peer is dropped cleanly
  without stalling other sessions or persistent `/ws` / `/v2/ws` rooms.
- Logging: tokens, `pair_token`, `host_token`, `guest_token`, `short_code`,
  `host_confirm`, `tag`, and ciphertext `blob` payloads MUST NEVER be logged.

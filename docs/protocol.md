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

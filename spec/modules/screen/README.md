# Screen provider v1

Streams live hardware-encoded display video (`MediaCodec` H.264/H.265) and
accepts low-latency binary touch, key, text, scroll, power, rotation, and
clipboard control messages under the `screen` scope. Backed on Android by the
unmodified official `scrcpy-server-v3.3.3` JAR launched through SIMP's
`uid 2000` `PrivilegedBroker` (or authorized external Shizuku v13+ fallback) —
requiring zero root, zero persistent USB ADB tether, and zero repeated
`MediaProjection` confirmation dialogs.

No audio is captured on `screen` (`audio=false`); cellular call audio remains
exclusively under `voice`. The gateway acts purely as an ephemeral, bounded
in-memory binary WebSocket relay and stores no video frames.

## Consent, privileges, and privacy

Explicit local consent is mandatory. Live screen streaming is off by default on
the phone; the user must enable **Allow screen streaming** locally in SIMP and
activate SIMP's `uid 2000` privileged broker (via built-in Wireless-ADB pairing
on Android 11+ or external Shizuku v13+ fallback). Server-side `screen` grants
never silently enable local consent, Android permissions, Wireless-ADB pairing,
Accessibility Access, Notification Access, Shizuku access, or the default dialer
role.

## Android API minimums

| Capability | Minimum Android API |
| --- | --- |
| `screen.start`, `screen.stop`, `scrcpy-server-v3.3.3` video + input via external Shizuku `uid 2000` | API 24 (Android 7.0) |
| Built-in Wireless-ADB `PrivilegedBroker` (`uid 2000`) | API 30 (Android 11.0) |
| `codec: "h265"` (HEVC) | Device-dependent `MediaCodec` HEVC encoder support (fails cleanly with `screen.session` `state: "failed"` when unavailable) |

## Commands

All `screen.*` commands require BOTH the server `screen` grant AND local screen
streaming enabled on the phone with an active `uid 2000` privileged broker.
Minimum TTL is `1000` ms; default TTL is `120000` ms; maximum TTL is `300000`
ms. All parameters are strict (`additionalProperties: false`); unknown fields or
explicit `null` on optional fields MUST be rejected with `400 Bad Request`.

| type | params |
| --- | --- |
| `screen.start` | `{ sessionId, codec?, maxSize?, maxFps?, bitRate?, control?, wake? }` |
| `screen.stop` | `{ sessionId }` |

### `screen.start`

Starts a live screen session on the phone and connects the phone's device peer
to `GET /devices/{id}/screen/{sessionId}`.

- `sessionId`: required string matching `^[A-Za-z0-9_-]{8,64}$`
  (case-preserved).
- `codec`: optional `"h264" | "h265"`, default `"h264"`.
- `maxSize`: optional integer `240..4096`, default `1280`. Caps the longest
  encoded video dimension while preserving display aspect ratio (`scrcpy-server`
  aligns downward to a multiple of 8).
- `maxFps`: optional integer `1..120`, default `30`.
- `bitRate`: optional integer `100000..50000000`, default `4000000` (bits per
  second).
- `control`: optional boolean, default `true`. When `false`, starts a view-only
  session (`control=false` on `scrcpy-server`); the gateway rejects incoming
  consumer→device `0x02` control frames with `1008` as defense-in-depth, and the
  handset also ignores/drops incoming `0x02` control frames.
- `wake`: optional boolean, default `true`. Maps to `power_on=true|false` on
  `scrcpy-server`, waking a sleeping display on session start when `true`.

Up to **2 concurrent screen sessions** per device
(`MAX_SCREEN_SESSIONS_PER_DEVICE = 2`) are supported across both the phone and
the gateway. Starting a session with an already-active `sessionId` or starting a
3rd concurrent session fails `screen.start` cleanly without disturbing healthy
existing sessions.

`screen.start` completes once the initial 76-byte `scrcpy` stream header
(`64`-byte device name + `12`-byte codec/dimension metadata) confirms encoder
startup, returning `{ sessionId, codec, width, height, control }`. Live session
lifecycle transitions (`"active"`, `"ended"`, `"failed"`) are also reported via
`screen.session` events and the paired binary WebSocket.

### `screen.stop`

Stops an active screen session on the phone, terminates the `scrcpy-server`
child process, closes the device WebSocket for `sessionId`, and emits a
`screen.session` event with `state: "ended"` if the session was active.

- `sessionId`: required string matching `^[A-Za-z0-9_-]{8,64}$`
  (case-preserved).

Idempotent when `sessionId` has already ended (`{ sessionId, stopped: boolean }`).

## Events

`screen.session` events (`screen` scope) report live session lifecycle
transitions over WebSocket `{kind:"event"}` or HTTP `POST /devices/{id}/events`,
retain in the per-device 500-event ring buffer, and fan out to active webhook
subscriptions matching `"screen.session"` (see [`webhooks.md`](../../webhooks.md)):

```json
{
  "sessionId": "scr_01JXYZ89ABCDEF",
  "state": "active",
  "codec": "h264",
  "width": 576,
  "height": 1280,
  "control": true
}
```

Fields (`additionalProperties: false`):

- `sessionId`: required string matching `^[A-Za-z0-9_-]{8,64}$`.
- `state`: required `"active" | "ended" | "failed"`.
- `codec`: optional `"h264" | "h265"`.
- `width`: optional integer `1..8192` (negotiated encoded frame width).
- `height`: optional integer `1..8192` (negotiated encoded frame height).
- `control`: optional boolean.
- `reason`: optional string (`1..512` characters, no CR/LF/NUL) describing why
  the session ended or failed.

When the gateway receives a `screen.session` event with `state: "ended"` or
`state: "failed"` (over WebSocket or HTTP), it immediately tears down any still-
open `/devices/{id}/screen/{sessionId}` sockets for that `(deviceId, sessionId)`
with `1000` (`"Screen session ended"` for `"ended"`, `"Screen session failed"`
for `"failed"`).

## Paired Binary WebSocket (`GET /devices/{id}/screen/{sessionId}`)

Upgrades to a paired binary WebSocket connecting the phone (`device` role) and
one authorized viewer/recorder (`consumer` role). Use WSS outside local
development.

### Authentication & Authorization

- `sessionId` path segment MUST match `^[A-Za-z0-9_-]{8,64}$` (case-preserved;
  invalid `sessionId` returns `400 Bad Request`).
- **Device peer**: authenticates with owning `x-api-key`.
- **Consumer peer**: authenticates with `x-server-secret` or
  `Authorization: Bearer <secret>`. At most **one** consumer peer and **one**
  device peer may attach to a `(deviceId, sessionId)` pair (`409 Conflict` when
  a duplicate role attempts to attach).
- Requires `device.enabled === true` and `"screen"` in the device's current
  server `grants` (`403 Forbidden` otherwise).
- Either peer (`consumer` or `device`) may connect first during session startup
  (for example, a recorder connects its consumer WebSocket immediately before
  submitting `screen.start`, or a viewer connects right after `screen.start`).

### Binary Framing

Every WebSocket message on `/devices/{id}/screen/{sessionId}` MUST be a
**binary** frame of `2..2097152` bytes (`1`-byte tag followed by `>= 1` byte of
payload). Text frames, empty payloads (`< 2` bytes), and unknown tags MUST close
the offending socket with `1008` and tear down the paired session.

| Tag | Direction | Payload |
| --- | --- | --- |
| `0x01` | **Device → Consumer ONLY** | Unmodified `scrcpy-server-v3.3.3` video stream bytes. If the **Consumer** sends `0x01`, the gateway MUST reject and close with `1008`. |
| `0x02` | **Bidirectional** | **Consumer → Device**: `scrcpy` v3.3.3 binary control messages (`InjectKeyCode`, `InjectText`, `InjectTouch`, `InjectScroll`, `BackOrScreenOn`, `SetDisplayPower`, `RotateDevice`, `SetClipboard`, etc.). When `screen.start` or `screen.session` specifies `control: false` for `(deviceId, sessionId)`, consumer→device `0x02` frames are forbidden and the gateway MUST reject and close the offending consumer socket with `1008` (tearing down the paired session).<br>**Device → Consumer**: `scrcpy` v3.3.3 binary device messages (`TYPE_CLIPBOARD = 0x00`, `TYPE_ACK_CLIPBOARD = 0x01`, `TYPE_UHID_OUTPUT = 0x02`). |

### Exact `scrcpy-server-v3.3.3` Stream Configuration

To guarantee 1:1 wire compatibility between the Android handset (`:providers:screen` /
`:privileged`) and `@brokeboiflex/simp/screen` (`ScrcpyOptions3_3_3` from
`@yume-chan/scrcpy@2.3.0`), the phone MUST invoke `com.genymobile.scrcpy.Server`
version `3.3.3` with these exact stream framing flags:

- `tunnel_forward=false`
- `video=true`
- `audio=false`
- `control=true` (or `control=false` when `screen.start` has `control: false`)
- `send_device_meta=true` — writes the 64-byte NUL-padded UTF-8 device name at
  the start of the video stream
- `send_codec_meta=true` — writes the 12-byte video header: 4-byte big-endian
  codec ID (`0x68323634` for `"h264"`, `0x68323635` for `"h265"`), 4-byte
  big-endian `width`, 4-byte big-endian `height`
- `send_frame_meta=true` — prefixes every encoded packet with a 12-byte header:
  8-byte big-endian `ptsAndFlags` (bit 63 = codec configuration packet
  SPS/PPS/VPS, bit 62 = IDR keyframe, bits `0..61` = presentation timestamp in
  microseconds) + 4-byte big-endian `packetSize`, followed by `packetSize` bytes
  of Annex-B NAL units
- `send_dummy_byte=false` — no leading `0x00` dummy byte
- `cleanup=false` — preserves the cached verified JAR in `/data/local/tmp`
- `video_codec=h264|h265`, `max_size=<maxSize>`, `max_fps=<maxFps>`,
  `video_bit_rate=<bitRate>`, `power_on=<wake>`

Consumers initialize `ScrcpyOptions3_3_3` with matching flags
(`audio: false, tunnelForward: false, sendDeviceMeta: true, sendCodecMeta: true, sendFrameMeta: true, sendDummyByte: false`).

### Resource, Backpressure, and Teardown Bounds

- **Maximum binary WebSocket frame size**: `2_097_152` bytes (`2 MiB`, fitting
  1080p/4K IDR keyframes without truncation while bounding per-frame memory).
  Frames exceeding `2_097_152` bytes close with `1009` (`Message too big`).
  Control (`/devices/{id}/socket`) and raw audio (`/devices/{id}/audio/{callId}`)
  retain their tighter limits (`262_144` bytes and `320` bytes respectively).
- **Backpressure high-water mark**: `4_194_304` bytes (`4 MiB`). Because `0x01`
  and `0x02` carry length-delimited `scrcpy` byte streams where dropping an
  arbitrary chunk mid-stream would desynchronize subsequent 12-byte frame
  headers, if a slow peer's outbound socket buffer (or pre-attach rendezvous
  queue) would exceed `4_194_304` bytes, the gateway closes the session cleanly
  with `1008` rather than silently corrupting stream framing or allowing
  unbounded RAM growth.
- **Orphan rendezvous timeout**: `30_000` ms (`30` seconds). If one peer attaches
  and its matching peer does not attach within `30_000` ms, the gateway closes
  the waiting socket with `1008` and frees the session slot.
- **Maximum concurrent screen sessions per device**: `2`
  (`MAX_SCREEN_SESSIONS_PER_DEVICE = 2`) active/pending `sessionId` entries per
  `deviceId`. Starting a duplicate `sessionId` or a 3rd concurrent session fails
  `screen.start` cleanly on the phone (and excess WebSocket session upgrades on
  the gateway are rejected with `409 Conflict`) without killing healthy existing
  sessions.
- **Immediate teardown**: When either peer disconnects, when the device is
  disabled or its key is revoked, when the `"screen"` scope is revoked on
  `/devices/{id}/capabilities`, when `screen.session` reports `"ended"` or
  `"failed"`, or when the gateway stops, both peers of affected sessions are
  closed immediately and any queued bytes/timers are released.

## CLI and `simp-mcp`

- `simp screen start <deviceId>` (`screen_start`): queues `screen.start` (auto-
  generating a valid `sessionId` when `--session-id` is omitted, and optionally
  polling for command outcome with `--wait-ms`) and returns the `commandId`,
  `status`, and `sessionId`.
- `simp screen stop <deviceId> --session-id <id>` (`screen_stop`): queues
  `screen.stop` (with optional `--wait-ms`).
- `simp screen record <deviceId> --out <path>` (`screen_record`): validates
  `--out` with non-clobber / non-symlink safety (`stat(dirname)` + `lstat` +
  atomic `'wx'` creation), generates a `sessionId`, connects a consumer
  WebSocket to `/devices/{id}/screen/{sessionId}`, dispatches `screen.start`
  (`control: false`) and races video metadata startup against `screen.start`
  command failure/expiry so handset rejections fail fast, demuxes `0x01` frames
  through `@brokeboiflex/simp/screen` (`ScrcpyOptions3_3_3`) for `--duration-ms`
  (`500..60000`, default `5000`), writes pure Annex-B `.h264`/`.h265` packets
  (`configuration` SPS/PPS/VPS + `data` NAL units, with all 76-byte stream and
  12-byte frame headers stripped), fails and unlinks `--out` if the stream ends
  with zero video frames or zero written bytes, always dispatches `screen.stop`
  and closes the WebSocket in `finally`, and returns
  `{ sessionId, codec, width, height, frames, keyframes, bytesWritten, endedEarly, outPath }`.

## Health

Readiness is reported in `hello` and `heartbeat` frames under `health.screen`:

```json
{
  "enabled": true,
  "privilegedReady": true,
  "streaming": true,
  "activeSessionId": "scr_01JXYZ89ABCDEF",
  "activeSessions": 1,
  "apiLevel": 34,
  "status": "streaming"
}
```

- `enabled`: `true` when the user has enabled local screen streaming consent on
  the phone.
- `privilegedReady`: `true` when SIMP's `uid 2000` privileged broker (or
  authorized external Shizuku v13+ fallback) is connected.
- `streaming`: `true` while at least one active `scrcpy-server` session is
  running.
- `activeSessionId`: most recently started active `sessionId` string when
  `streaming` is `true`, else `null`.
- `activeSessions`: integer count (`0..2`) of currently active screen sessions
  on the phone (`0` when `streaming` is `false`).
- `apiLevel`: Android SDK integer (e.g. `34`).
- `status`: `"disabled" | "privilege_unavailable" | "ready" | "streaming"`.

`health.screen` is diagnostic only and never grants authority.

## Revocation

Revoking the `screen` grant immediately stops all active `scrcpy-server`
sessions on the phone, closes live `/devices/{id}/screen/{sessionId}` WebSockets
on both phone and gateway, discards unsent queued `screen.*` events on the phone
without disturbing other scopes' events, and rejects further `screen.*` commands
or WebSocket upgrades.

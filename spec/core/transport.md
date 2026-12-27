# SIMP control protocol v1

The SMS HTTP contract in `../openapi.yaml` remains available. The shared command
dispatcher adds durable REST delivery, WebSocket delivery, and FCM wake. All paths
are relative to the configured API base URL. The reference server also mounts
`/api/v1/sender/` for existing saved Android URLs.

## Commands

An envelope has `version: 1`, UUID `id`, `deviceId`, `type`, `scope` (`sms` for
`sms.*` and `mms.*`, `voice` for `voice.*`, `notifications` for
`notifications.*`, `signals` for `signals.*`, `ui` for `ui.*`, `screen` for
`screen.*`, `data` for `data.*`), object `params`,
`idempotencyKey` (1–128 characters), and integer Unix millisecond `createdAt`
and `expiresAt`. Commands expire after 120 seconds (`120000` ms) by default
(minimum `1000` ms / 1 second; maximum `300000` ms for `sms.unseal`, `voice`, `notifications`,
`signals`, `ui`, `screen`, and `data`; `86400000` ms / 24 hours for `sms.send` and `mms.send`). When a queued `sms.send` or `mms.send` command reaches `expiresAt` while still unexecuted (`pending`), the gateway transitions the corresponding `pending` `Sms` record to `failed` (`errorCode: "COMMAND_EXPIRED"`), rolls up its `SmsBatch`, and enqueues `message.failed`. Likewise, when the device completes `sms.send` or `mms.send` with `status: "failed"`, the gateway immediately transitions a still-`pending` `Sms` record to `failed` (`errorCode: "COMMAND_FAILED"`, using the command `error` when present), rolls up its `SmsBatch`, and enqueues `message.failed`; when completed with `status: "indeterminate"`, carrier `sms-status` updates remain accepted until `expiresAt`, after which any still-`pending` `Sms` record transitions to `failed` (`errorCode: "COMMAND_INDETERMINATE"`). If an interrupted send (such as a server crash, restart, or transient database failure after `Sms` persistence) leaves an outbound (`type = "SENT"`) `Sms` record in `status = "pending"` with no corresponding `sms.send` or `mms.send` command committed in device control state once outside any active dispatch grace window (verified under the `device:<uuid>` `StateStore.transact` lock and respecting any cross-process `SmsStore.acquireDispatchGuard` / `hasActiveDispatch` session guard so overlapping processes during rolling restarts or database stalls never falsely fail a live in-flight send), the gateway transitions that orphaned `pending` `Sms` record to `failed` (`errorCode: "DISPATCH_INTERRUPTED"`), rolls up its `SmsBatch`, and enqueues `message.failed`. When command queueing encounters an indeterminate storage error (for example, a lost `COMMIT` reply or dropped database connection), the gateway MUST verify device control state under lock before failing or retrying any `Sms` record: committed commands remain valid (and wake/deliver normally); before retrying command queueing for uncommitted rows, the gateway MUST re-establish its live dispatch guard and confirm each `Sms` row is still `pending` so no command is ever queued for a row already transitioned to `DISPATCH_INTERRUPTED`; if storage remains unreachable or command queueing ultimately fails due to a storage fault rather than a domain/input rejection, the request MUST fail (`5xx`, never `400`) after marking any definitively unqueued reachable `pending` rows `failed` (`DISPATCH_INTERRUPTED`) or leaving unreachable rows `pending` for later reconciliation. If the phone app is force-stopped or restarted after handing an SMS/MMS to Android telephony and the OS destroys its pending status callback before radio status is reported, the phone reports `failed` (`errorCode: "STATUS_CALLBACK_LOST"`). Reusing a key with
different type/params is a 409. Each device executes a command at most once. The
phone journals an execution claim before performing a side effect; if it crashes
in that interval, it reports `indeterminate` instead of repeating a call or SMS.
Delivery may repeat until a result is durably received.

Payload size limits apply to the full serialized JSON UTF-8 wire payloads:
command input `{type, params, idempotencyKey, ttlMs?}` `<= 32768` bytes
(32 KiB), command result `{commandId, status, result?, error?}` `<= 131072`
bytes (128 KiB), `health` object `<= 16384` bytes (16 KiB), and event
`{id, type, data}` `<= 8192` bytes (8 KiB). Phones should budget inner payloads
(such as `result` lists, `health.*` sections, and event `data`) with headroom
for wrapper fields.

Wire delivery is `{kind:"command",payload,signature}`. `payload` is base64url of
the UTF-8 envelope JSON; `signature` is lowercase hex HMAC-SHA256 over that ASCII
payload, using the device's lowercase SHA-256 API-key hash as the UTF-8 key.
Verify the signature, target, scope, version and expiry before dispatch. Never
send API-key hashes in HTTP responses. TLS is required outside local development.

`POST /devices/{id}/commands` accepts `{type,params,idempotencyKey,ttlMs?}`;
returns 202 `{data: commandRecord}`. Server credentials are required to submit
commands through this endpoint. Existing device-scoped SMS HTTP routes keep their credentials.
`GET /devices/{id}/commands` returns pending signed deliveries to that device.
`GET /devices/{id}/commands/{commandId}` returns a record to its device or admin.
`POST /devices/{id}/results` accepts `{commandId,status,result?,error?}`, where
status is `succeeded`, `failed`, or `indeterminate`. Only the device credential
may report results. A result acknowledges dispatch, not a completed phone call
or carrier delivery. SMS status remains on the existing status endpoint.

## Socket and events

`GET /devices/{id}/socket` upgrades to WebSocket using `x-api-key`. Server sends
pending signed commands after answering `hello` or `heartbeat` with `ready`, and
pushes newly queued commands over WebSocket only after `hello`/`ready` has
completed on that session. Phone sends
`{kind:"hello",capabilities:["sms","voice","notifications","signals","ui","screen","data"],health:{...}}`
(advertising the device's compiled/available subset of scopes),
`{kind:"heartbeat",capabilities:[...],health:{...}}` every 25 seconds,
`{kind:"result",...}` using the REST result fields, and
`{kind:"event",id,type,data}` for device events (`voice.*` requires the `voice`
grant, `notifications.*` requires `notifications`, `signals.*` requires
`signals`, and `screen.*` requires `screen`; `ui` and `data` are on-demand only and emit no stored device events). Event `id` MUST be a UUID (matched case-insensitively per
`../data-model.md`). The server replies to hello/heartbeat with
`{kind:"ready",grants,capabilities,health,lastSeenAt}` and results with
`{kind:"result.ack",commandId}`. The server acknowledges events as
`{kind:"event.ack",id}`. The phone persists unacknowledged events and replays
them on reconnect (or over HTTP) after receiving current grants. Revoking a
scope discards unsent queued events belonging to that scope only without
disturbing other scopes' events; revoking `voice` also stops owned calls, and
manual calls made with voice disabled are not reported. Event deduplication by
`id` spans both WebSocket `{kind:"event"}` frames and HTTP
`POST /devices/{id}/events` against retained events, returning the originally
stored event (preserving its original `sequence` and `createdAt`).

`POST /devices/{id}/events` (device-key only) rejects disabled devices with
`403`, accepts `{id, type, data}` with the same UUID `id`, scope grant checks
(`voice.* -> voice`, `notifications.* -> notifications`,
`signals.* -> signals`, `screen.* -> screen`), payload validation, and 8 KiB (`8192`-byte) wire limit
as WebSocket event frames, deduplicates by `id`, and returns
`200 {data: event}`.
`GET /devices/{id}/events?after=0&type=...` returns retained events with
`sequence > after` in ascending `sequence` order, each with `sequence`, `id`,
`type`, `data`, and `createdAt`. `sequence` is a single per-device monotonic
counter shared across all event types (not per-type). When the optional `type`
query parameter is supplied, it is an exact match against the six valid event
types (`voice.call`, `voice.health`, `notifications.posted`,
`notifications.removed`, `signals.status`, `screen.session`); any unknown or invalid `type`
(including empty or wildcard values) MUST return `400 Bad Request`. Filtering by
`type` preserves each event's original `sequence` (callers advance `after` to
the highest returned `sequence` and leave it unchanged when empty). Retain the
last 500 events per device across all event types and 100 completed commands.
When a device event is newly stored (over WebSocket `{kind:"event"}` or HTTP
`POST /devices/{id}/events`), it also fans out to active webhook subscriptions
matching its `type` for durable push delivery independent of the 500-event ring
buffer (committed atomically with device state in transactional adapters, or
backfilled idempotently on duplicate event replay if an earlier fan-out write
failed); webhook fan-out failures never fail or roll back the stored event (see
[`webhooks.md`](../webhooks.md)).
Clients needing history archive these records themselves.

`GET /devices/{id}/capabilities` returns grants, advertised capabilities, health,
and lastSeenAt. `PATCH` with `{scopes:[...]}` is admin-only. Advertisements never
grant authority. Legacy devices and admin registrations default to the SMS grant.
Grant changes or disabling a device invalidate its live control/media sessions.
A device is online
only while its socket exists and its last heartbeat is less than 75 seconds old.
Socket replacement invalidates the older connection. Disabled devices cannot
connect or execute commands. Reconnect uses exponential delay capped at 30 seconds.

FCM carries only `{simpWake:"1"}` for new commands. It contains no executable
payload or credentials. The phone reconnects/pulls the same queue. Legacy
`smsData` stays accepted by the SMS provider for existing SDK hosts.

## Ephemeral Paired Binary HTTP Stream Pipe

`GET /devices/{id}/streams/{streamId}` and `PUT /devices/{id}/streams/{streamId}`
(`streamId` matching `^[A-Za-z0-9_-]{16,64}$`, case-preserved) pair the owning
device (`x-api-key`) with one authorized consumer (`x-server-secret` or
`Authorization: Bearer <secret>`) for binary file and APK transfers under the
`data` grant (`data.files.pull`, `data.files.push`, `data.apps.install`). One
peer issues `PUT` (`Content-Type: application/octet-stream`) and the opposite
peer issues `GET`; same-method, same-role, or reused `streamId` attempts return
`409 Conflict`. The gateway forwards chunks pull-by-pull in memory with
backpressure (`<= 536870912` bytes / `512 MiB`, `30000` ms rendezvous timeout,
at most `4` concurrent streams per device, zero database or Firestore writes),
waits for clean `GET` EOF before returning `200 {data:{streamId,bytes}}` to
`PUT`, and errors the `GET` stream on any writer disconnect, byte-limit
violation, grant revocation, device disablement, or gateway shutdown. Full rules
in [`../modules/data/README.md`](../modules/data/README.md).

### Hosts without a socket

The socket is optional. A host that serves this protocol over HTTP alone answers
the upgrade request with an HTTP client error, such as `400` or `404`, instead of
`101 Switching Protocols`. A phone tells that answer apart from not reaching the
host: no HTTP answer at all (DNS, connection, TLS or timeout), a `5xx`, `408` or
`429` keep the reconnect loop above. Any other `4xx` makes the phone treat the
host as socketless:

- It pulls `GET /devices/{id}/capabilities` and then `GET /devices/{id}/commands`
  on every FCM wake, and every 5 minutes as a check for wakes FCM did not deliver.
- It sends results with `POST /devices/{id}/results` and publishes queued device
  events with `POST /devices/{id}/events`.
- It tries the socket again once an hour, and at once when its server URL or
  credential changes or the gateway is restarted, so a host that adds the socket
  later is picked up.

The phone shows itself online while its socket is open, or while its latest HTTP
pull (capabilities, then commands) succeeded no more than 10 minutes ago. Before
any pull has succeeded, or once the latest one fails, it shows itself connecting.
This is the phone's own view: the host's `online` above still requires a live
socket.

## Storage

`StateStore.transact(key, mutate)` atomically loads a JSON object (initially `{}`),
applies a synchronous pure callback, persists the object and returns the callback
result. Calls on the same key serialize across processes. A callback may be
retried by an adapter; it must not perform network or device side effects.
`StateStore.read(key, view)` loads the same object without locking or persisting
it and returns a synchronous pure view of it, so hosts can serve reads from a
read-only transaction. Reading grants and capabilities, pending commands, a
command record or events uses `read`: a pending command past its expiry or outside
the device's grants is reported and treated as expired without writing that back.
PostgreSQL uses a row lock in `simp_state`; Firestore uses a document transaction
in `simp_state`. Device keys are `device:<uuid>` with the lowercase device ID
(see data-model.md, `id`), plus append-only spillover pages
`sms_dispatched:<uuid>:<page>` retaining committed outbound `Sms` IDs across
high-volume traffic (72-hour retention window, beyond the phone's 25-hour status
retry horizon) without bloating `device:<uuid>`; enrollment keys are
`enrollment:<token-sha256>`. Idempotency keys use
`idempotency:<deviceId>:<key-sha256>` and preserve the original envelope, expiry,
and recorded terminal outcome (`succeeded`, `failed`, or `indeterminate`, with
`finishedAt`/`error`; or `expired` if `expiresAt` passed without completing)
even after the command history is compacted. A retry never extends its expiry.
Device state retains at most 500 events and 100 completed commands (capped
independently at 262144 UTF-8 bytes of completed commands while always keeping
the just-completed / newest completed command). Older history may be compacted
sooner to keep the state below Firestore's document-size limit; internal
idempotency/dispatch metadata MUST be bounded and trimmed first, and older
completed commands are pruned **before** any retained event is evicted so high
command throughput or large command results (such as `ui.screenshot` or
`ui.tree`) never collapse the 100-command ring or starve `events`.
A full pending queue returns 429 instead of discarding an unexecuted command.
No database imports belong in SDK core.

## Enrollment

`POST /enrollments` (admin) accepts `{scopes:[...]}` (any non-duplicate subset
of `sms`, `voice`, `notifications`, `signals`, `ui`, `screen`, `data`) and returns a
one-use opaque token, valid for 15 minutes. A host MAY supply the token: at least
32 random bytes, or a keyed hash under a secret only it holds of a value unique to
the enrollment, so it can return the same token to a retried request without storing it. `POST /devices` requires that token
in `x-enrollment-token` or the server secret. It returns `{data:{...device,apiKey}}`.
The phone saves the returned API key, discards the enrollment token, and never
stores a server secret. An enrollment is consumed atomically before registration;
a failed registration needs a new enrollment, and a lost registration response is
handled as in `../auth.md` (Hashing). Existing device keys remain valid.

### Setup link

An admin tool hands a phone its server and credential as one setup link, shown
as a QR code that the phone app scans:

```text
simp://setup?url=<API base URL>&token=<enrollment token>
simp://setup?url=<API base URL>&device=<device id>&key=<device API key>
```

Values are percent-encoded query parameters (RFC 3986; `+` is a literal plus,
so encode a space as `%20`). `url` is the API base URL as the
phone reaches it, the same base `devices` and `enrollments` resolve against; a
link without `url` keeps the phone's configured URL. A link carries either
`token`, which registers a new device, or `device` with `key`, which attaches
the phone to an existing device. The phone ignores unknown parameters and also
accepts a QR code holding only an enrollment token. A setup link is a
credential, like the token or key it carries: show it only to the person
setting up the phone.

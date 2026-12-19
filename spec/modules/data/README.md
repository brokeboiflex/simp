# Data & app management provider v1

Reads and mutates device contacts, clipboard text, filesystem entries, and
installed applications under the `data` scope, paired with an ephemeral bounded
in-memory binary HTTP stream pipe (`GET /devices/{id}/streams/{streamId}` and
`PUT /devices/{id}/streams/{streamId}`) for streaming arbitrary-size files and
APKs up to `512 MiB` end-to-end with zero database or Firestore blob persistence.

All 15 `data.*` capabilities are on-demand request-response commands: `data`
emits **zero** stored device events into the 500-event ring buffer and defines
**zero** webhook event types.

## Consent, privileges, and tiered access

Explicit local consent is mandatory. Data and app access is off by default on
the phone; the user must enable **Allow data & app access** locally in SIMP.
Server-side `data` grants never silently enable local consent, Android runtime
permissions (`READ_CONTACTS`, `WRITE_CONTACTS`, storage access), Wireless-ADB
pairing, Shizuku access, Accessibility Access, Notification Access, or the
default dialer role.

When `--features` omits `data` (`tools/make-apk.sh`), `READ_CONTACTS`,
`WRITE_CONTACTS`, `MANAGE_EXTERNAL_STORAGE`, and `QUERY_ALL_PACKAGES` are
excluded from the compiled APK manifest.

Capabilities operate across two local privilege tiers once local consent is
enabled:

| Sub-capability | Standard-permission tier (no `uid 2000`) | Privileged tier (`uid 2000` `PrivilegedBroker` / Shizuku v13+) |
| --- | --- | --- |
| `data.contacts.list` | Requires `READ_CONTACTS` | Same (`ContactsContract`) |
| `data.contacts.upsert`, `data.contacts.delete` | Requires `WRITE_CONTACTS` (and `READ_CONTACTS`) | Same (`ContactsContract`) |
| `data.clipboard.get`, `data.clipboard.set` | Works when SIMP is in foreground focus (`ClipboardManager`) | Works in background via `uid 2000` `IClipboard` (`com.android.shell`) |
| `data.files.*` | Local `FileSystem` (`MANAGE_EXTERNAL_STORAGE` / shared storage paths accessible to SIMP) | Remote `uid 2000` `FileSystem` (`com.android.shell` reach across `/sdcard`, `/storage/emulated/0`, `/data/local/tmp`, etc.) |
| `data.apps.list`, `data.apps.launch` | Standard `PackageManager` (`QUERY_ALL_PACKAGES`) | Same |
| `data.apps.install`, `data.apps.uninstall` | Fails cleanly (`privilege_unavailable`) | Streams directly into `PackageInstaller.Session` / invokes `IPackageInstaller.uninstall` under `uid 2000` |

## Self-protection security invariants

Implementations MUST enforce these invariants fail-closed so a holder of the
`data` scope can never exfiltrate SIMP's own credentials, tamper with SIMP's
internal state, wipe top-level device filesystems, or self-brick the gateway:

1. **SIMP private app data directory isolation**: Every `data.files.*` command
   (`list`, `stat`, `mkdir`, `delete`, `pull`, `push`) MUST reject any path
   targeting SIMP's own private app data directories — `/data/data/<simpPkg>`,
   `/data/user/<userId>/<simpPkg>`, `/data/user_de/<userId>/<simpPkg>` (as well
   as `Context.dataDir` and `createDeviceProtectedStorageContext().dataDir`),
   including `..` traversals and symlinks whose canonical/real path resolves
   inside those directories (for non-existent destination paths in `mkdir` and
   `push`, canonicalize the deepest existing ancestor directory and verify the
   resolved target remains outside SIMP's private directories). This prevents
   `data` scope from reading or modifying SIMP's `apiKey`, `SharedPreferences`,
   command execution journal, or Wireless-ADB RSA keypair.
2. **Protected root deletion guard**: `data.files.delete` MUST always reject `/`
   and, when `recursive: true`, MUST reject top-level system and storage roots
   after lexical and canonical path normalization: `/`, `/data`, `/system`,
   `/vendor`, `/proc`, `/sys`, `/dev`, `/storage`, `/sdcard`,
   `/storage/emulated`, and `/storage/emulated/0`. Both the SDK command
   validator (lexical normalization) and the handset (canonical path check)
   enforce this rule.
3. **Gateway self-brick prevention**: `data.apps.uninstall` MUST reject SIMP's
   own `packageName`. `data.apps.install` MUST inspect the staged APK package
   identity before committing the `PackageInstaller.Session` and reject any APK
   whose package name matches SIMP's own `packageName` (preventing remote
   clobbering, signature mismatch failure, or downgrade of the running gateway).

## Android API minimums

| Capability | Minimum Android API |
| --- | --- |
| `data.contacts.*`, `data.clipboard.*`, `data.files.*`, `data.apps.*` (with external Shizuku `uid 2000` for privileged operations) | API 24 (Android 7.0) |
| Built-in Wireless-ADB `PrivilegedBroker` (`uid 2000`) and `MANAGE_EXTERNAL_STORAGE` | API 30 (Android 11.0) |

## Ephemeral Paired Binary HTTP Stream Pipe (`GET|PUT /devices/{id}/streams/{streamId}`)

Transfers raw binary payloads for `data.files.pull`, `data.files.push`, and
`data.apps.install` directly between the phone and an authorized admin consumer
over standard HTTP/1.1 or HTTP/2 chunked/fixed-length streaming. Use HTTPS
outside local development.

### Addressing, authentication, and role symmetry

- `streamId` path segment MUST match `^[A-Za-z0-9_-]{16,64}$` (case-preserved;
  recommended 128-bit base64url random token; invalid `streamId` returns
  `400 Bad Request`).
- Requires `device.enabled === true` and `"data"` in the device's current server
  `grants` (`403 Forbidden` otherwise).
- Exactly two peers pair on `(deviceId, streamId)` with **strict role and method
  symmetry**:
  - One peer MUST authenticate as the **device** (`x-api-key` for `deviceId`)
    and the other peer MUST authenticate as the **consumer** (`x-server-secret`
    or `Authorization: Bearer <secret>`).
  - One peer MUST issue `PUT` (`Content-Type: application/octet-stream` when
    specified) and the opposite peer MUST issue `GET`.
  - **Direction 1 (`data.files.pull`)**: Phone issues `PUT` → Consumer issues
    `GET`.
  - **Direction 2 (`data.files.push`, `data.apps.install`)**: Consumer issues
    `PUT` → Phone issues `GET`.
- Either peer (`GET` or `PUT`) may arrive first during rendezvous.
- Same-method (`PUT`+`PUT` or `GET`+`GET`), same-role (`consumer`+`consumer` or
  `device`+`device`), or reuse of an already-paired or completed `streamId` MUST
  be rejected with `409 Conflict` without disturbing an active transfer.

### Streaming, backpressure, and resource bounds

- **Zero persistence**: The gateway writes zero stream bytes to PostgreSQL,
  Firestore, or disk, and never buffers full files/APKs in gateway RAM. Chunks
  forward pull-by-pull from the `PUT` request stream into the `GET` response
  `ReadableStream<Uint8Array>` under end-to-end backpressure.
- **Rendezvous timeout**: `30000` ms (`30` seconds). If the first peer (`GET` or
  `PUT`) attaches and its matching counterpart does not attach within `30000`
  ms, the gateway releases the slot and responds `408 Request Timeout`.
- **Per-device concurrency limit**: At most `4` concurrent waiting or active
  streams per `deviceId` (`MAX_STREAMS_PER_DEVICE = 4`). A 5th concurrent stream
  on the same device is rejected with `429 Too Many Requests`.
- **Maximum stream payload size**: `536870912` bytes (`512 MiB`,
  `MAX_STREAM_BYTES = 536870912`).
  - Upfront: a `PUT` request with `Content-Length > 536870912` MUST be rejected
    immediately with `413 Payload Too Large` before allocating a stream slot.
  - Live: the gateway tracks transferred bytes chunk-by-chunk; if a chunked
    stream exceeds `536870912` bytes (or exceeds a declared `Content-Length`),
    the gateway immediately aborts both sides (`PUT` fails with `413` / `400`
    and `GET`'s stream errors).

### Completion and truncation integrity

- **Sender (`PUT`) completion wait**: `PUT /devices/{id}/streams/{streamId}`
  MUST NOT return `200 OK` (`{ "data": { "streamId": "<id>", "bytes": <int> } }`)
  until the `GET` peer has consumed every chunk through clean EOF. If the `GET`
  reader disconnects or cancels early before EOF, `PUT` fails with an HTTP error
  status (`502 Bad Gateway`) so the sender never falsely records delivery.
- **Receiver (`GET`) truncation detection**: Once paired, `GET` responds
  `200 OK` with `Content-Type: application/octet-stream` (forwarding
  `Content-Length` when declared on `PUT`, or `Transfer-Encoding: chunked`
  depending on the host runtime's streaming transport). If the `PUT` writer
  disconnects/aborts mid-stream, sends fewer bytes than its declared
  `Content-Length`, exceeds the configured stream byte limit (`512 MiB`
  default), or the transfer is terminated by `"data"` grant revocation, device
  disablement, or `gateway.stop()`, the gateway MUST **error/abort** the `GET`
  response stream (never closing it cleanly as EOF) so the receiver detects
  truncation and discards partial output instead of saving a half-written file
  or APK.
- **HTTP/1.1 connection isolation (`Connection: close`)**: HTTP/1.1 clients
  calling `GET` or `PUT /devices/{id}/streams/{streamId}` SHOULD send
  `Connection: close` (and disable pooled keep-alive socket reuse where
  configurable, e.g. `keepalive: false` on Bun `fetch()`). Runtimes such as Bun
  `fetch()` automatically retry an aborted `GET` when a warm HTTP/1.1 keep-alive
  socket resets mid-response, which would otherwise hit the burned `streamId`
  (`409 Conflict`) unless isolated to a single-use connection. Host adapters
  SHOULD likewise set `Connection: close` on `/streams/` responses.

## Commands

All `data.*` commands require BOTH the server `data` grant AND local data & app
access enabled on the phone. Minimum TTL is `1000` ms; default TTL is `120000`
ms; maximum TTL is `300000` ms.

Validation invariants across all 15 commands:

- `additionalProperties: false` on every `params` object and nested object;
  unknown parameters are rejected with `400 Bad Request`.
- Explicit `null` on any optional field MUST be rejected with `400 Bad Request`.
- Every string parameter MUST reject NUL bytes (`\u0000`) and lone UTF-16
  surrogates (`U+D800..U+DFFF`). String length bounds count Unicode code points
  unless otherwise noted.

| type | params |
| --- | --- |
| `data.contacts.list` | `{ query?, phone?, limit?, offset? }` |
| `data.contacts.upsert` | `{ lookupKey?, displayName, phones?, emails?, organization?, note? }` |
| `data.contacts.delete` | `{ lookupKey }` |
| `data.clipboard.get` | `{}` |
| `data.clipboard.set` | `{ text }` |
| `data.files.list` | `{ path, limit?, offset? }` |
| `data.files.stat` | `{ path }` |
| `data.files.mkdir` | `{ path, parents? }` |
| `data.files.delete` | `{ path, recursive? }` |
| `data.files.pull` | `{ path, streamId }` |
| `data.files.push` | `{ path, streamId, mode?, parents? }` |
| `data.apps.list` | `{ includeSystem?, query?, limit?, offset? }` |
| `data.apps.launch` | `{ packageName }` |
| `data.apps.install` | `{ streamId, allowDowngrade?, grantRuntimePermissions? }` |
| `data.apps.uninstall` | `{ packageName, keepData? }` |

### Contacts

#### `data.contacts.list`

Queries contacts from `ContactsContract`, sorted deterministically by display
name and contact ID, bounded within a 100 KiB inner result budget.

- `query`: optional string, `1..200` code points (case-insensitive substring
  match across display name, email, organization, or note).
- `phone`: optional string, `1..64` code points (matches via Android
  `PhoneLookup` / normalized phone number).
- `limit`: optional integer `1..200`, default `50`.
- `offset`: optional integer `0..10000`, default `0`.

Returns:
`{ contacts: Array<{ lookupKey, contactId, displayName, phones: Array<{ number, type, label? }>, emails: Array<{ address, type, label? }>, organization?: { company?, title? }, note? }>, count, offset, limit, hasMore, truncated }`.

#### `data.contacts.upsert`

Creates a new contact (when `lookupKey` is omitted) or updates the existing
contact identified by `lookupKey` (failing cleanly if `lookupKey` does not match
an existing contact).

- `lookupKey`: optional non-blank single-line string, `1..256` code points (no
  CR/LF/NUL/lone surrogates).
- `displayName`: required non-blank string, `1..200` code points.
- `phones`: optional array of `0..20` phone objects (`additionalProperties: false`):
  - `number`: required non-blank single-line string, `1..64` code points.
  - `type`: optional `"mobile" | "home" | "work" | "main" | "other"`, default
    `"mobile"`.
  - `label`: optional string, `1..64` code points (custom label, used with
    `"other"`).
- `emails`: optional array of `0..20` email objects (`additionalProperties: false`):
  - `address`: required non-blank single-line string, `1..254` code points.
  - `type`: optional `"home" | "work" | "other"`, default `"other"`.
  - `label`: optional string, `1..64` code points.
- `organization`: optional object (`additionalProperties: false`):
  - `company`: optional string, `1..200` code points.
  - `title`: optional string, `1..200` code points.
- `note`: optional string, `0..2000` code points.

Returns `{ created: boolean, lookupKey: string, contactId: number, displayName: string }`.

#### `data.contacts.delete`

Deletes the contact matching `lookupKey`.

- `lookupKey`: required non-blank single-line string, `1..256` code points (no
  CR/LF/NUL/lone surrogates).

Returns `{ deleted: boolean, lookupKey: string }`.

### Clipboard

#### `data.clipboard.get`

Reads current primary clipboard text (via foreground `ClipboardManager` or
background `uid 2000` `PrivilegedBroker`), bounded safely within the 100 KiB
inner result budget.

- Parameters: `{}` (`additionalProperties: false`).

Returns `{ hasText: boolean, text: string | null, mimeTypes: string[], truncated?: boolean }`.

#### `data.clipboard.set`

Sets primary plain-text clipboard contents.

- `text`: required string, `0..32000` Unicode code points (must also fit inside
  the `32768`-byte serialized command envelope).

Returns `{ updated: true, length: number }`.

### Files

Every `path` parameter on `data.files.*` MUST be an absolute POSIX path (`1..4096`
code points, starting with `"/"`, containing no NUL bytes or lone surrogates)
and is subject to the self-protection rules above.

#### `data.files.list`

Lists directory entries sorted deterministically by name, bounded within the 100
KiB inner result budget.

- `path`: required absolute path string (`1..4096`, starts with `"/"`).
- `limit`: optional integer `1..500`, default `200`.
- `offset`: optional integer `0..50000`, default `0`.

Returns:
`{ path, entries: Array<{ name, path, type: "file" | "directory" | "symlink" | "other", size, modifiedAt, readable, writable }>, count, offset, limit, hasMore, truncated }`.

#### `data.files.stat`

Inspects metadata for a single filesystem path without following into SIMP's
private directories.

- `path`: required absolute path string (`1..4096`, starts with `"/"`).

Returns:
`{ path, exists: boolean, type?: "file" | "directory" | "symlink" | "other", size?: number, modifiedAt?: number, readable?: boolean, writable?: boolean, canonicalPath?: string }`.

#### `data.files.mkdir`

Creates a directory on the device.

- `path`: required absolute path string (`1..4096`, starts with `"/"`).
- `parents`: optional boolean, default `true`. When `true`, creates missing
  parent directories (`mkdir -p` semantics) and succeeds idempotently if the
  directory already exists; when `false`, fails if the parent does not exist or
  target already exists.

Returns `{ path, created: boolean }`.

#### `data.files.delete`

Deletes a file, symlink, or directory.

- `path`: required absolute path string (`1..4096`, starts with `"/"`).
- `recursive`: optional boolean, default `false`. When `false`, refuses
  non-empty directories. Always rejects `/`; when `recursive: true`, rejects `/`,
  `/data`, `/system`, `/vendor`, `/proc`, `/sys`, `/dev`, `/storage`, `/sdcard`,
  `/storage/emulated`, and `/storage/emulated/0`.

Returns `{ path, deleted: boolean }`.

#### `data.files.pull`

Streams a regular readable file (`<= 536870912` bytes) from the phone to the
gateway stream pipe via `PUT /devices/{id}/streams/{streamId}` while computing
its SHA-256 digest.

- `path`: required absolute path string (`1..4096`, starts with `"/"`).
- `streamId`: required string matching `^[A-Za-z0-9_-]{16,64}$`.

Completes only after `PUT /devices/{id}/streams/{streamId}` succeeds (`200 OK`),
returning `{ path, streamId, size: number, sha256: string }` (lowercase 64-char
hex SHA-256).

#### `data.files.push`

Pulls binary file contents on the phone from `GET /devices/{id}/streams/{streamId}`
and writes them to `path` while computing their SHA-256 digest.

- `path`: required absolute path string (`1..4096`, starts with `"/"`).
- `streamId`: required string matching `^[A-Za-z0-9_-]{16,64}$`.
- `mode`: optional `"overwrite" | "append" | "create_new"`, default
  `"overwrite"`. For `"overwrite"` and `"create_new"`, the phone writes to a
  sibling staging file and atomically renames into place only after clean stream
  EOF (unlinking the staging file on any stream truncation or abort).
- `parents`: optional boolean, default `true`. Creates missing parent
  directories before writing when `true`.

Returns `{ path, streamId, size: number, sha256: string, mode }`.

### Apps

Every `packageName` on `data.apps.launch` and `data.apps.uninstall` MUST match
`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$` with length `<= 255`.

#### `data.apps.list`

Lists installed Android packages sorted deterministically by package name,
bounded within the 100 KiB inner result budget.

- `includeSystem`: optional boolean, default `false` (when `false`, excludes
  preinstalled non-updated system packages without a launcher activity, or
  `FLAG_SYSTEM` packages unless `includeSystem: true`).
- `query`: optional string, `1..200` code points (case-insensitive substring
  match on package name or application label).
- `limit`: optional integer `1..500`, default `200`.
- `offset`: optional integer `0..10000`, default `0`.

Returns:
`{ apps: Array<{ packageName, label, versionName, versionCode, system, enabled, launchable, installedAt, updatedAt }>, count, offset, limit, hasMore, truncated }`.

#### `data.apps.launch`

Resolves the default launcher `Intent` for `packageName` and starts it with
`FLAG_ACTIVITY_NEW_TASK`.

- `packageName`: required string matching
  `^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$`, max `255` characters.

Returns `{ launched: true, packageName, activity? }`.

#### `data.apps.install`

Streams an `.apk` payload from `GET /devices/{id}/streams/{streamId}` directly
into an Android `PackageInstaller.Session` under `uid 2000` (`PrivilegedBroker`),
verifying that the APK does not target SIMP's own `packageName` and abandoning
the session without committing if the HTTP stream truncates or validation fails.

- `streamId`: required string matching `^[A-Za-z0-9_-]{16,64}$`.
- `allowDowngrade`: optional boolean, default `false`.
- `grantRuntimePermissions`: optional boolean, default `false`.

Returns `{ installed: true, packageName: string, versionName?: string | null, versionCode?: number, streamId: string, bytes: number }`.

#### `data.apps.uninstall`

Uninstalls `packageName` under `uid 2000` (`PrivilegedBroker`). Always rejects
SIMP's own `packageName`.

- `packageName`: required string matching
  `^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$`, max `255` characters.
- `keepData`: optional boolean, default `false` (`DELETE_KEEP_DATA` when `true`).

Returns `{ uninstalled: true, packageName: string, keepData: boolean }`.

## CLI and `simp-mcp`

All 15 commands are defined once in `cli/src/commands.ts` and automatically
exposed as MCP tools in `simp-mcp`:

- `simp contacts list|upsert|delete <deviceId>` (`contacts_list`,
  `contacts_upsert`, `contacts_delete`)
- `simp clipboard get|set <deviceId>` (`clipboard_get`, `clipboard_set`)
- `simp files list|stat|mkdir|delete <deviceId>` (`files_list`, `files_stat`,
  `files_mkdir`, `files_delete`)
- `simp files pull <deviceId> --path <remotePath> --out <localPath>`
  (`files_pull`): validates `--out` with non-clobber / non-symlink safety
  (`stat(dirname)` + `lstat` + atomic `'wx'` open), generates a 128-bit
  cryptographic `streamId` (or derives `streamId` deterministically from
  `--idempotency-key` when supplied so retries reuse identical command
  parameters), dispatches `data.files.pull`, streams
  `GET /devices/{id}/streams/{streamId}` chunks directly to disk while computing
  SHA-256, fast-aborts `GET` and unlinks `--out` if `data.files.pull` fails or
  the stream truncates, and **requires** both `result.size` (finite non-negative
  integer equal to received bytes) and `result.sha256` (64-character hex digest
  matching received SHA-256) on the phone's `succeeded` result — unlinking
  `--out` if either field is missing or mismatches.
- `simp files push <deviceId> --in <localPath> --path <remotePath>`
  (`files_push`): verifies `--in` is a regular file (`<= 512 MiB`), generates a
  128-bit `streamId` (or derives it deterministically from `--idempotency-key`),
  dispatches `data.files.push`, streams `--in` via
  `PUT /devices/{id}/streams/{streamId}` concurrently with command polling, and
  immediately aborts `PUT` if the phone rejects `data.files.push`.
- `simp apps list|launch|uninstall <deviceId>` (`apps_list`, `apps_launch`,
  `apps_uninstall`)
- `simp apps install <deviceId> --apk <localApkPath>` (`apps_install`): verifies
  `--apk` is a non-empty regular file (`<= 512 MiB`), generates a 128-bit
  `streamId` (or derives it deterministically from `--idempotency-key`),
  dispatches `data.apps.install`, streams the APK via
  `PUT /devices/{id}/streams/{streamId}` concurrently with command polling
  (default `--wait-ms 60000`), and immediately aborts `PUT` if the phone fails
  `data.apps.install`.

## Health

Readiness is reported in `hello` and `heartbeat` frames under `health.data`:

```json
{
  "enabled": true,
  "contactsGranted": true,
  "storageAccess": "privileged",
  "privilegedReady": true,
  "apiLevel": 34,
  "status": "ready"
}
```

- `enabled`: `true` when local data & app access consent is enabled on the phone.
- `contactsGranted`: `true` when Android Contacts runtime permissions
  (`READ_CONTACTS` and `WRITE_CONTACTS`) are granted.
- `storageAccess`: `"none" | "scoped" | "all_files" | "privileged"`.
- `privilegedReady`: `true` when SIMP's `uid 2000` privileged broker (or
  authorized external Shizuku v13+ fallback) is connected.
- `apiLevel`: Android SDK integer (e.g. `34`).
- `status`: `"disabled" | "limited" | "ready"`.

`health.data` is diagnostic only and never grants authority.

## Revocation

Revoking the `data` grant immediately aborts any waiting or active
`/devices/{id}/streams/{streamId}` HTTP transfers for that device on both
gateway and handset, cancels in-flight `data.*` operations on the phone (cleaning
up any staging files or uncommitted `PackageInstaller.Session`s), and prevents
further `data.*` commands or stream pipe requests. Because `data` emits no
stored device events, other scopes' queued events are unaffected.

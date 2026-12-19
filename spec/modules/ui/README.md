# UI automation provider v1

Inspects the on-screen UI hierarchy and dispatches accessibility actions, text
entry, multi-touch gestures, global navigation keys, waits, and headless
single-frame screenshots under the `ui` scope. Low privilege: uses Android's
standard `AccessibilityService` (`BIND_ACCESSIBILITY_SERVICE`) with no root, no
ADB, no Shizuku, and no `MediaProjection` consent dialogs.

## Consent, reboot survival, and privacy

Explicit local consent is mandatory. UI automation is off by default on the
phone; the user must enable it locally in SIMP and grant Android Accessibility
Access in system settings. Server-side `ui` grants never silently enable local
consent, Android Accessibility Access, Shizuku, or the default dialer role.

Because `AccessibilityService` is managed by Android system settings, it
persists across `adb reboot` without ADB or Shizuku re-authorization once the
user has granted Accessibility Access.

To protect local consent boundaries and credentials:

- Password fields (`isPassword == true`) are always redacted: `text` is omitted
  and `password: true` (`pwd: true` in `compact` format) is set. In addition,
  for any node where `isPassword == true`, its non-hint `text` MUST be treated
  as absent/unmatchable for **all** `text`, `textContains`, and
  `findTextContains` selector predicates (preventing character-by-character
  oracle probing). On API 26+, `hintText` (via `hint`) remains matchable on
  password nodes even when `isShowingHintText == false` (when masked input is
  present, e.g. `ui.type { hint: "Password", mode: "clear" }`), and
  `contentDescription`, `resourceId`, `className`, `packageName`, and boolean
  state flags remain matchable.
- Nodes belonging to SIMP's own package are excluded from `ui.tree` and
  `ui.find`, and cannot be targeted by `ui.tap`, `ui.type`, `ui.scroll`, or
  `ui.wait`. Coordinate-based `ui.tap`, `ui.gesture`, and `ui.screenshot` fail
  cleanly when SIMP's own package is the active foreground window. `ui.global`
  (e.g., `home` or `back`) remains allowed.
- UI automation is **on-demand only**: it emits **zero** stored device events
  into the 500-event ring buffer and defines **zero** webhook event types.

## Android API minimums

| Capability | Minimum Android API |
| --- | --- |
| `ui.tree`, `ui.find`, `ui.tap`, `ui.type` (without `submit`), `ui.scroll`, `ui.gesture`, `ui.wait`, `ui.service`, `ui.global` (`back`, `home`, `recents`, `notifications`, `quick_settings`, `power_dialog`, `toggle_split_screen`, `wake`) | API 24 (Android 7.0) |
| `hintText` / `isShowingHintText` disambiguation in `ui.tree` / `ui.find` | API 26 (Android 8.0) — gracefully omitted on API 24–25 |
| `ui.global` action `lock_screen` | API 28 (Android 9.0) |
| `ui.screenshot` (`AccessibilityService.takeScreenshot`), `ui.type` with `submit: true` (`ACTION_IME_ENTER`) | API 30 (Android 11.0) |
| `ui.global` action `dismiss_notification_shade` | API 31 (Android 12.0) |

Commands requiring a higher API level than the device supports fail cleanly with
an explicit error message and never crash.

## Execution & Concurrency

`GatewayRuntime` sends heartbeats every `25000` ms and both device and server
treat sockets older than `75000` ms without a heartbeat as stale. Accordingly:

- On Android, `ui.*` command execution MUST NOT block `GatewayRuntime`'s
  control/heartbeat thread (`work`). All `ui.*` commands dispatch
  asynchronously and execute **serially (FIFO)** on a dedicated UI provider
  executor (preventing concurrent gesture/snapshot races) and report results
  via an async completion callback hook.
- In-flight `ui.wait`, `ui.scroll`, `ui.gesture`, `ui.screenshot`, `ui.service`,
  and `ui.global` (`wake`)
  operations MUST cooperatively abort immediately on `grantsChanged(false)`
  (`ui` scope revocation), local UI automation disablement, Accessibility
  service disconnect (for commands requiring an active `AccessibilityService`),
  or `stop()`, completing with `status: "failed"` and a
  descriptive `error` (`indeterminate` is reserved for crash recovery per
  `spec/core/transport.md`).
- No `ui.*` command accepts `null` for any optional parameter; explicit `null`
  MUST be rejected with `400 Bad Request`.

## Commands

All `ui.*` commands require BOTH the server `ui` grant AND local UI automation
enabled on the phone. Hierarchy/input commands (`ui.tree`, `ui.find`, `ui.tap`,
`ui.type`, `ui.scroll`, `ui.gesture`, `ui.wait`, `ui.screenshot`, and
`ui.global` actions other than `"wake"`) additionally require Android
Accessibility Access granted with the service connected. `ui.global` with
`action: "wake"` and `ui.service` can execute even while
`SimpAccessibilityService` is unbound (provided local UI automation consent is
enabled on the phone). Minimum TTL is `1000` ms; default TTL is `120000` ms;
maximum TTL is `300000` ms. All parameters are strict (unknown fields are
rejected with `400`).

| type | params |
| --- | --- |
| `ui.tree` | `{ format?, singleWindow?, includeInvisible?, includeOccluded?, maxDepth?, maxNodes?, packageName? }` |
| `ui.find` | `{ ...selector, singleWindow?, includeInvisible?, includeOccluded?, limit? }` |
| `ui.tap` | `{ (snapshotId + nodeId) \| (x + y) \| (...selector, index?), longPress?, doubleTap?, durationMs?, fallbackToGesture? }` |
| `ui.type` | `{ ((snapshotId + nodeId) \| (...typeSelector, index?))?, text?, mode?, submit? }` |
| `ui.scroll` | `{ direction, snapshotId?, nodeId?, steps?, durationMs?, settleMs?, timeoutMs?, findTextContains?, findDescriptionContains?, findResourceId? }` |
| `ui.gesture` | `{ strokes }` |
| `ui.global` | `{ action }` |
| `ui.wait` | `{ state?, ...selector (when state != "idle"), timeoutMs?, pollIntervalMs?, quietPeriodMs? }` |
| `ui.screenshot` | `{ format?, maxDimension?, quality?, maxBytes? }` |
| `ui.service` | `{ enabled }` |

### Shared addressing and selector rules

Snapshot node references pair two fields (both required together if either is
present):

- `snapshotId`: non-blank string, 1–128 characters, containing no CR (`\r`), LF
  (`\n`), or NUL (`\0`), returned by `ui.tree` or `ui.find`.
- `nodeId`: integer `1..100000`, identifying a node inside that snapshot.
  Stale or unknown `snapshotId` / `nodeId` pairs fail cleanly without acting on
  the wrong element (callers re-run `ui.tree` or `ui.find`).

Flat selector fields (shared by `ui.find`, `ui.tap`, `ui.type`, and `ui.wait`):

- `text`: exact node text match, 1–512 Unicode code points, no NUL (`\0`).
  CR/LF allowed. Never matches raw password node text (`isPassword == true`).
- `textContains`: case-insensitive substring match on node text, 1–512 Unicode
  code points, no NUL (`\0`). CR/LF allowed. Never matches raw password node
  text (`isPassword == true`).
- `description`: exact `contentDescription` match, 1–512 Unicode code points,
  no NUL (`\0`). CR/LF allowed.
- `descriptionContains`: case-insensitive substring match on
  `contentDescription`, 1–512 Unicode code points, no NUL (`\0`). CR/LF allowed.
- `hint`: exact `hintText` match (API 26+), 1–512 Unicode code points, no NUL
  (`\0`). CR/LF allowed.
- `resourceId`: non-blank string, 1–256 characters, no CR, LF, or NUL. Matches
  full `viewIdResourceName` or the suffix after `:id/` when no `:` is supplied.
- `className`: non-blank string, 1–256 characters, no CR, LF, or NUL. Matches
  full class name or simple class name suffix.
- `packageName`: string matching `^[a-zA-Z0-9._-]{1,256}$`.
- `clickable`, `editable`, `scrollable`, `focused`, `checked`, `enabled`:
  optional booleans.

All supplied selector fields are ANDed together. Selector-based action commands
(`ui.tap`, `ui.type`) also accept optional `index` (integer `0..499`, default
`0`) to pick the Nth match in deterministic traversal order (top-of-z window
first, pre-order within each window).

Coordinates `x` and `y` are integers `0..32767`. The phone validates coordinates
against the current display bounds and fails cleanly when out of bounds.

### `ui.tree`

Captures an on-demand hierarchy snapshot across all interactive windows sorted
top-of-z first (falling back to `rootInActiveWindow` when `windows` is empty or
`singleWindow: true`). Window-granularity rectangle subtraction excludes nodes
occluded by higher-z windows (dialogs, bottom sheets, drawers, IME) unless
`includeOccluded: true`. Empty inputs showing hint text report `hint` without
duplicating the hint into `text` (API 26+). Bounds are clipped to the visible
display rectangle; cyclic trees are guarded and `WebView` descendants bypass
false `isVisibleToUser == false` reporting.

- `format`: optional `"compact" | "text" | "json"`, default `"compact"`.
- `singleWindow`: optional boolean, default `false`.
- `includeInvisible`: optional boolean, default `false`.
- `includeOccluded`: optional boolean, default `false`.
- `maxDepth`: optional integer `1..50`, default `30`.
- `maxNodes`: optional integer `1..500`, default `250`.
- `packageName`: optional string matching `^[a-zA-Z0-9._-]{1,256}$`.

Returns `{ snapshotId, collectedAt, screen: { width, height, rotation }, packageName, windowTitle?, keyboardVisible, format, truncated, nodeCount, ... }`
strictly within a 100 KiB (`102400`-byte) inner result budget (leaving headroom
inside the 128 KiB `MAX_RESULT_BYTES` envelope):

- When `format` is `"compact"` (default): includes `ui_schema` (`platform`,
  `abbreviations`, `defaults`) and `elements` (abbreviated node objects with
  positive integer `id`, numeric `b: [left, top, right, bottom]`, optional
  non-default `txt`, `desc`, `hint`, `rid`, `cls` (simple name), `pkg` (omitted
  when identical to parent/root window), `click`, `longClick`, `scroll`, `edit`,
  `check`, `checked`, `focus`, `selected`, `enabled` (only when `false`), `pwd`
  (only when `true`, with `txt` omitted), and `c` children array). Zero-size and
  empty structural wrapper containers are collapsed while preserving meaningful
  descendants.
- When `format` is `"text"`: includes `text` (token-efficient indented tree
  listing `[id]`, simple class, text/desc/hint/rid, state tags, and bounds).
- When `format` is `"json"`: includes `elements` (full verbose node objects
  with `id`, `windowType`, `packageName`, `className`, `text?`,
  `contentDescription?`, `hintText?`, `resourceId?`, `bounds: { left, top, right, bottom }`,
  boolean state fields, and `children`).

`truncated` is `true` when nodes were omitted due to `maxDepth`, `maxNodes`, or
the 100 KiB inner result budget.

### `ui.find`

Searches interactive windows without transferring the full tree, returning flat
matching node summaries and a fresh `snapshotId` valid for subsequent
`ui.tap`, `ui.type`, or `ui.scroll` calls.

- At least one flat selector field is required (`snapshotId`, `nodeId`, and
  `index` are rejected).
- `singleWindow`: optional boolean, default `false`.
- `includeInvisible`: optional boolean, default `false`.
- `includeOccluded`: optional boolean, default `false`.
- `limit`: optional integer `1..100`, default `25`.

Returns `{ snapshotId, collectedAt, count, totalScanned, truncated, matches }`.
Each match includes `{ id, windowType, packageName, className, text?, contentDescription?, hintText?, resourceId?, bounds: { left, top, right, bottom }, clickable, longClickable, editable, scrollable, focused, checkable, checked, selected, enabled, password }`.
`matches` is bounded within the 100 KiB inner result budget; `truncated` is
`true` when matching nodes were omitted due to `limit` or the byte budget.

### `ui.tap`

Targets **exactly one** addressing mode:

1. `{ snapshotId, nodeId }` (mutually exclusive with selector fields, `index`,
   `x`, and `y`).
2. `{ x, y }` (both required together; mutually exclusive with `snapshotId`,
   `nodeId`, selector fields, `index`, and `fallbackToGesture`).
3. At least one flat selector field, with optional `index` (`0..499`, default
   `0`; mutually exclusive with `snapshotId`, `nodeId`, `x`, and `y`).

Action modifiers:

- `longPress`: optional boolean, default `false`.
- `doubleTap`: optional boolean, default `false`. Cannot be `true` together
  with `longPress: true`.
- `durationMs`: optional integer. Rejected when `doubleTap: true`. When
  `longPress: true`, range is `400..10000` ms (default `600`). Otherwise range
  is `1..10000` ms (default `50`).
- `fallbackToGesture`: optional boolean, default `true`. Rejected with `{ x, y }`.

Execution rules:

- For node/selector targets on normal tap: attempts `ACTION_CLICK` on the
  matched node, walking up to 5 parent ancestors if the matched node is not
  clickable (handling Compose / RecyclerView rows). If unavailable or refused
  and `fallbackToGesture` is `true`, dispatches a tap gesture at the center of
  the node's visible screen bounds.
- For node/selector targets on `longPress: true`: attempts `ACTION_LONG_CLICK`
  (walking up to 5 ancestors for a long-clickable container), falling back to a
  long-press gesture when `fallbackToGesture` is `true`.
- For `doubleTap: true`: dispatches two short (50 ms) taps separated by ~120 ms
  at the target center or `(x, y)`.

Returns `{ tapped: true, method: "action_click" | "action_long_click" | "gesture_tap" | "gesture_long_press" | "gesture_double_tap", x?, y?, nodeId?, snapshotId? }`.

### `ui.type`

Enters, appends, or clears full Unicode text (including emoji, CJK, and
multi-line `\r`/`\n`) on an editable node via `ACTION_SET_TEXT` (no shell
escaping or Shizuku).

Addressing mode (mutually exclusive):

- Omitted (neither `{ snapshotId, nodeId }` nor any selector field): targets
  the currently input-focused editable node. `index` is rejected without a
  selector.
- `{ snapshotId, nodeId }`: targets that snapshot node.
- At least one flat selector field except `text` (`textContains`, `description`,
  `descriptionContains`, `hint`, `resourceId`, `className`, `packageName`, or
  any state boolean), plus optional `index` (`0..499`, default `0`). `text` is
  always the input text to set or append, never a selector field on `ui.type`.

Parameters:

- `mode`: optional `"replace" | "append" | "clear"`, default `"replace"`.
- `text`: string, no NUL (`\0`). Required for `"replace"` (0–4000 Unicode code
  points) and `"append"` (1–4000 Unicode code points); forbidden when `mode` is
  `"clear"`. Must also keep the serialized command within the 32 KiB wire
  limit.
- `submit`: optional boolean, default `false`. When `true`, attempts
  `ACTION_IME_ENTER` (API 30+) after updating text.

When `mode` is `"append"`, the phone reads existing text (skipping hint text on
API 26+) and appends `text`; appending to a password field (`isPassword == true`)
fails cleanly rather than exposing or concatenating masked characters. Returns
`{ updated: true, mode, submitted, length, nodeId?, snapshotId? }`.

### `ui.scroll`

Scrolls a container or screen, optionally looping until a visible target node
appears. Direction describes **content movement** unambiguously:

- `"down"`: reveal content further down (finger swipes upward).
- `"up"`: reveal content further up (finger swipes downward).
- `"right"`: reveal content further right (finger swipes leftward).
- `"left"`: reveal content further left (finger swipes rightward).

Parameters:

- `direction`: required `"up" | "down" | "left" | "right"`.
- `snapshotId`, `nodeId`: optional pair identifying the scrollable container
  (both required together if either is given).
- `findTextContains`: optional string, 1–512 Unicode code points, no NUL
  (`\0`). Never matches raw password node text (`isPassword == true`).
- `findDescriptionContains`: optional string, 1–512 Unicode code points, no
  NUL (`\0`).
- `findResourceId`: optional non-blank string, 1–256 characters, no CR, LF, or
  NUL.
- When multiple `find*` fields are supplied together, they are **ANDed** on the
  same candidate node (consistent with all other `ui.*` selectors).
- `steps`: optional integer `1..20` (default `1` when no `find*` field is
  given; default `10` when any `find*` field is given).
- `durationMs`: optional integer `100..2000`, default `300`.
- `settleMs`: optional integer `100..2000`, default `400`.
- `timeoutMs`: optional integer `1000..30000`, default `15000`. Bounds total
  wall-clock execution across all scroll steps and `settleMs` delays so a scroll
  command cannot approach the 75-second heartbeat window; if reached mid-loop,
  execution stops cleanly and returns `timedOut: true`.

For vertical scrolls (`"up"` / `"down"`) on a scrollable node, the phone tries
`ACTION_SCROLL_BACKWARD` / `ACTION_SCROLL_FORWARD` first; on horizontal scrolls,
when no scrollable node is found, or when the accessibility action returns
`false`, it dispatches a gesture swipe inset from screen/container edges (to
avoid triggering Android system edge-back gestures). Returns
`{ scrolled: boolean, direction, stepsPerformed, timedOut: boolean, found?, snapshotId?, match? }`.

### `ui.gesture`

Dispatches an arbitrary single- or multi-touch gesture via
`AccessibilityService.dispatchGesture` (covers taps, long-presses, swipes,
drags, curves, and two-finger pinch/zoom).

- `strokes`: required array of `1..10` stroke objects (runtime also enforces
  `GestureDescription.getMaxStrokeCount()`). Each stroke has:
  - `points`: required array of `1..64` `{ x, y }` objects (`x` and `y` are
    integers `0..32767`). One point performs a tap/hold; two or more points trace
    a polyline path.
  - `startTimeMs`: optional integer `0..10000`, default `0`.
  - `durationMs`: required integer `1..10000`.
- Maximum gesture end time `max(startTimeMs + durationMs)` MUST be `<= 15000`
  ms.

Fails cleanly when SIMP's own package is foregrounded, any point is outside
display bounds, or Android cancels the gesture. Returns
`{ dispatched: true, strokeCount, durationMs }`.

### `ui.global`

Invokes `AccessibilityService.performGlobalAction`, or wakes the display when
`action` is `"wake"`.

- `action`: required enum `"back" | "home" | "recents" | "notifications" | "quick_settings" | "power_dialog" | "lock_screen" | "dismiss_notification_shade" | "toggle_split_screen" | "wake"`.

`lock_screen` requires API 28+; `dismiss_notification_shade` requires API 31+.
For `AccessibilityService` actions, returns `{ performed: true, action }`.

When `action` is `"wake"`:

- Requires BOTH the server `ui` grant AND local UI automation consent enabled on
  the phone (`Allow UI automation` in `UiSettingsActivity`), and works even when
  `SimpAccessibilityService` is unbound.
- If the display is already interactive (`PowerManager.isInteractive`), succeeds
  immediately with `{ performed: true, action: "wake", awake: true }` without
  needing `uid 2000` or an active `SimpAccessibilityService`.
- If the display is asleep, wakes the screen via SIMP's `uid 2000`
  `PrivilegedBroker` (`IPowerManager.wakeUp` / `KEYCODE_WAKEUP`), polls
  `PowerManager.isInteractive` for up to `1500` ms, and returns
  `{ performed: true, action: "wake", awake: true }` (failing cleanly if the
  display is asleep and the privileged broker is unavailable or cannot wake the
  display).

### `ui.wait`

Polls until a selector appears, disappears, or accessibility events settle.

- `state`: optional `"present" | "gone" | "idle"`, default `"present"`.
- `timeoutMs`: optional integer `100..30000`, default `5000`.
- When `state` is `"idle"`: selector fields and `pollIntervalMs` are rejected;
  optional `quietPeriodMs` (integer `100..5000`, default `500`) must satisfy
  `quietPeriodMs <= timeoutMs`.
- When `state` is `"present"` or `"gone"`: at least one flat selector field is
  required; `quietPeriodMs` is rejected; optional `pollIntervalMs` (integer
  `100..2000`, default `250`).

Returns `{ satisfied: boolean, state, waitedMs, snapshotId?, match? }`. Timeout
returns `satisfied: false` cleanly rather than throwing an execution error.

### `ui.screenshot`

Captures a single frame via Android 11+ (API 30+)
`AccessibilityService.takeScreenshot(Display.DEFAULT_DISPLAY, ...)`, downscales
and compresses it on-device so the base64 payload fits comfortably inside SIMP's
128 KiB `MAX_RESULT_BYTES` command result (zero extra HTTP endpoints).

- `format`: optional `"webp" | "jpeg"`, default `"webp"`.
- `maxDimension`: optional integer `160..2048`, default `1024`. Caps the
  longest side while preserving aspect ratio (never upscales).
- `quality`: optional integer `10..95`, default `70`. Initial encoder quality;
  the phone may step quality (and if needed dimensions) downward automatically
  to fit within `maxBytes`.
- `maxBytes`: optional integer `4096..90000`, default `72000` (raw encoded
  image bytes; `90000` raw bytes encodes to `120000` base64 chars, keeping the
  full command result strictly under `131072` bytes). Retained completed
  commands are capped independently at 256 KiB (pruned oldest-first before any
  retained `events` entry is evicted; see `core/transport.md`).

Returns:
`{ format: "webp" | "jpeg", mimeType: "image/webp" | "image/jpeg", width, height, originalWidth, originalHeight, quality, byteLength, collectedAt, data }`
where `data` is standard padded base64 of the encoded image bytes.

Fails cleanly on Android < 11 (API < 30), when `FLAG_SECURE` prevents capture,
when SIMP's own package is foregrounded, or when the system rate-limits
`takeScreenshot`.

### `ui.service`

Dynamically toggles `SimpAccessibilityService` in
`Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` off (`enabled: false`, stealth
mode for anti-accessibility apps while driving via `uid 2000` or pausing active
accessibility binding) and back on (`enabled: true`).

- `enabled`: required boolean (`additionalProperties: false`, explicit `null` or
  non-boolean rejected with `400`).

Security and execution invariants:

- **Fails closed** unless BOTH the server `ui` grant is active AND local UI
  automation consent (`Allow UI automation` switch in `UiSettingsActivity`) was
  already explicitly enabled on the phone, AND SIMP holds either
  `android.permission.WRITE_SECURE_SETTINGS` or a connected `uid 2000`
  `PrivilegedBroker`.
- Works even when `SimpAccessibilityService` is currently unbound (`null`), so
  `ui.service { enabled: true }` cleanly recovers from `ui.service { enabled: false }`.
- Preserves all other colon-separated accessibility services in
  `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` (never clobbering third-party
  services). When `enabled` is `false`, cached snapshot node references are
  invalidated immediately, SIMP's `SimpAccessibilityService` entries are
  removed, and `Settings.Secure.ACCESSIBILITY_ENABLED` is set to `0` only if no
  other enabled accessibility services remain. When `enabled` is `true`, SIMP's
  component is added (deduplicated) and `ACCESSIBILITY_ENABLED` is set to `1`.
- Waits up to `5000` ms for `SimpAccessibilityService` bind/unbind state to
  match `enabled`, and returns `{ enabled: boolean, serviceConnected: boolean }`.

In `simp` CLI and `simp-mcp`:

- All 10 `ui` commands accept optional `--wait-ms` (integer `100..30000`, client-
  side only, never sent to the gateway or phone). When omitted (and `--out` is
  omitted on `ui screenshot`), commands return `{ commandId, status }`
  immediately like other queued commands. When `--wait-ms` is supplied, the
  client polls `GET /devices/{id}/commands/{commandId}` until terminal status
  or timeout and returns `{ commandId, type, status, result?, error?, finishedAt? }`
  (or `{ commandId, status: "pending" }` if still pending when `waitMs` elapses).
- `ui screenshot` additionally accepts optional `--out <path>` (local file
  destination, never sent to the gateway or phone, never overwriting an
  existing file). When `--out` is supplied, the client fails fast if the
  destination already exists, polls up to `--wait-ms` (default `15000`), writes
  the decoded image bytes with exclusive create (`wx`), and returns metadata
  plus `path` (without `data`).
- When `--wait-ms` is supplied on `ui screenshot` without `--out`, CLI stdout
  returns metadata plus inline base64 `data`; `simp-mcp` separates `data` into
  an MCP `ImageContent` block alongside the JSON metadata `TextContent` block
  (both for `ui_screenshot` with `waitMs` and for `command_result` on completed
  `ui.screenshot` commands).

## Health

Readiness is reported in `hello` and `heartbeat` frames under `health.ui`:

```json
{
  "enabled": true,
  "accessibilityGranted": true,
  "serviceConnected": true,
  "screenshotSupported": true,
  "privilegedReady": true,
  "writeSecureSettings": true,
  "apiLevel": 34,
  "status": "ready",
  "activePackage": "com.example.app"
}
```

- `privilegedReady`: `true` when SIMP's `uid 2000` privileged broker (or
  authorized external Shizuku fallback) is connected.
- `writeSecureSettings`: `true` when SIMP holds
  `android.permission.WRITE_SECURE_SETTINGS`.
- `status`: `"disabled" | "access_denied" | "disconnected" | "ready"`.
- `activePackage`: optional string (`<= 256` chars) or `null` when unavailable.
  Window titles and visible text are never placed in `health.ui`.

`health.ui` is diagnostic only and never grants authority.

## Revocation

Revoking the `ui` grant immediately prevents further `ui.*` commands from being
queued or delivered, and clears any cached snapshot node references on the
phone. Because `ui` emits no stored device events, other scopes' queued events
are unaffected.

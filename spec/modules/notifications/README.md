# Notifications provider v1

Mirrors Android status-bar notifications to a SIMP host under the
`notifications` scope. Low privilege: uses Android's standard
`NotificationListenerService` (`BIND_NOTIFICATION_LISTENER_SERVICE`) with no
root, no Shizuku, and no telephony, SMS, or call-log permissions.

Explicit local consent is mandatory. Notification mirroring is off by default on
the phone; the user must enable it locally and grant Android Notification Access
in system settings. Server grants never silently enable Notification Access.
Notifications posted by SIMP's own package are never mirrored or returned.

## Filter configuration

The notification filter is persisted in app-private storage, excluded from
backups. `allowPackages`, `denyPackages`, and SIMP's own package exclusion apply
consistently across all notification operations (`notifications.posted`,
`notifications.removed`, `notifications.list`, `notifications.dismiss`, and
`notifications.action`), so remote callers cannot inspect, dismiss, or invoke
actions on notifications from user-denied or non-allowed apps:

- `allowPackages`: optional array of unique package names (max 100 items, each
  matching `^[a-zA-Z0-9._-]{1,256}$`; duplicates are rejected with `400`;
  default `[]`). When non-empty, only notifications from listed packages are
  mirrored, listed, dismissible, or actionable.
- `denyPackages`: optional array of unique package names (max 100 items, each
  matching `^[a-zA-Z0-9._-]{1,256}$`; duplicates are rejected with `400`;
  default `[]`). Notifications from listed packages are never mirrored, listed,
  dismissible, or actionable. `denyPackages` takes precedence over
  `allowPackages`, and SIMP's own package is always excluded regardless of
  filter settings.
- `includeOngoing`: boolean, default `false`. Ongoing and foreground-service
  notifications are skipped unless `true`.
- `maxTextLength`: integer `64..2000`, default `500`. Truncates `title`, `text`,
  `subText`, `bigText`, and `summaryText` cleanly.

## Commands

All `notifications.*` commands (`notifications.list`, `notifications.dismiss`,
`notifications.action`, and `notifications.configure`) require BOTH the server
`notifications` grant AND local notification mirroring enabled on the phone
(failing cleanly when local mirroring is off). `notifications.list`,
`notifications.dismiss`, and `notifications.action` additionally require Android
Notification Access granted and the listener connected. Minimum TTL is `1000`
ms; default TTL is `120000` ms; maximum TTL is `300000` ms.

| type | params |
| --- | --- |
| `notifications.list` | `{ packageName?, includeOngoing?, limit? }` |
| `notifications.dismiss` | `{ key }` |
| `notifications.action` | `{ key, actionIndex, replyText? }` |
| `notifications.configure` | `{ allowPackages?, denyPackages?, includeOngoing?, maxTextLength? }` |

- `notifications.list`:
  - `packageName`: optional string matching `^[a-zA-Z0-9._-]{1,256}$`. When
    supplied, it further intersects with the persisted `allowPackages` /
    `denyPackages` filter (a denied or non-allowed package yields an empty list,
    never bypassing the filter).
  - `includeOngoing`: optional boolean, default `false`.
  - `limit`: optional integer `1..100`, default `50`.
  - Returns `{ notifications: NotificationItem[], truncated: boolean }`,
    applying the persisted allow/deny filter, excluding SIMP's own package, and
    respecting the 128 KiB (`131072`-byte) command result wire budget (with a
    100 KiB inner result budget for envelope headroom). Each `NotificationItem`
    has the same fields as `notifications.posted` (including optional
    `actions`), with text fields truncated to `maxTextLength` and optional
    fields (including `actions`) trimmed or dropped cleanly if needed to fit the
    budget. `truncated` is `true` when matching notifications were omitted due
    to `limit` or the result byte budget. Fails if local mirroring is disabled,
    Notification Access is not granted, or the listener is disconnected.
- `notifications.dismiss`:
  - `key`: required non-blank string, 1–512 characters, containing no CR (`\r`),
    LF (`\n`), or NUL (`\0`).
  - Cancels the active clearable notification identified by `key`. Fails if
    local mirroring is disabled, Notification Access is not granted, the
    listener is disconnected, the notification is not found (or belongs to
    SIMP's own package or is excluded by `allowPackages`/`denyPackages`), or the
    notification is not clearable.
  - Returns `{ dismissed: true, key }`.
- `notifications.action`:
  - `key`: required non-blank string, 1–512 characters, containing no CR (`\r`),
    LF (`\n`), or NUL (`\0`).
  - `actionIndex`: required integer `0..19`, identifying the 0-based slot index
    in Android's `Notification.actions` array (matching `actions[].index`).
  - `replyText`: optional non-blank string, 1–2000 characters
    (`replyText.trim().length > 0`), containing no NUL (`\0`). CR (`\r`) and LF
    (`\n`) are allowed for multi-line inline replies.
  - Requires the server `notifications` grant, local notification mirroring
    enabled, Android Notification Access granted, and the listener connected.
  - Enforces the persisted `allowPackages`/`denyPackages`/self-package filter
    consistently: fails cleanly if the notification is not found, belongs to
    SIMP's own package, or is excluded by `allowPackages`/`denyPackages`.
  - Fails cleanly if `actionIndex` does not refer to an action on the active
    notification with a non-null `PendingIntent` (`action.actionIntent`) and
    non-blank title, or if the `PendingIntent` is canceled.
  - If `replyText` is provided: the action MUST be `replyable` (carry at least
    one `RemoteInput` with `allowFreeFormInput`); the phone populates the
    `RemoteInput` result on a fill-in `Intent` and sends `action.actionIntent`.
    Fails clearly if the action is not replyable or the `PendingIntent` is
    canceled.
  - If `replyText` is omitted: the action MUST NOT require inline reply (fails
    cleanly if `replyable` is `true` and `replyText` is omitted, preventing
    empty broken replies); the phone sends `action.actionIntent` directly.
  - Returns `{ invoked: true, key, actionIndex, replied: boolean }` (`replied`
    is `true` when `replyText` was sent via `RemoteInput`, `false` otherwise).
  - Android 14+ Background Activity Launch (BAL): `RemoteInput` replies and
    broadcast/service `PendingIntent`s execute reliably in the background,
    whereas actions targeting a foreground `Activity` may be blocked by OS BAL
    policy while the gateway app is backgrounded unless the target app opts in.
- `notifications.configure`:
  - Requires local notification mirroring enabled on the phone (and the server
    `notifications` grant). At least one of `allowPackages`, `denyPackages`,
    `includeOngoing`, or `maxTextLength` is required; each supplied field is
    validated against the filter rules above.
  - Updates the persisted filter in app-private storage.
  - Returns `{ configured: true, filter: { allowPackages, denyPackages, includeOngoing, maxTextLength } }`.

## Events

Events require both the `notifications` grant and local enablement. Serialized
event payloads must be at most `8192` bytes (8 KiB).

- `notifications.posted`:
  `{ key, packageName, appName?, id, tag?, postTime, ongoing, clearable, category?, channelId?, groupKey?, title?, text?, subText?, bigText?, summaryText?, actions? }`.
  - `actions`: optional array of up to 5 invocable action descriptors (omitted
    or empty when the notification has no invocable actions), each shaped as
    `{ index: integer (0..19), title: string, replyable: boolean, replyLabel?: string }`:
    - `index`: 0-based index in Android's `Notification.actions` array. Only
      actions with a non-null `PendingIntent` and non-blank title (within
      indices `0..19`) are exposed; `index` preserves the original Android slot
      index so `notifications.action` invokes the exact action.
    - `title`: non-blank action title, truncated cleanly.
    - `replyable`: `true` when the action carries at least one `RemoteInput`
      with `allowFreeFormInput`, otherwise `false`.
    - `replyLabel`: optional label of the first free-form `RemoteInput` when
      non-blank, truncated cleanly.
  - Text fields are truncated cleanly to `maxTextLength`; if needed to keep the
    serialized event within `8192` bytes (8 KiB), text fields are shortened
    further and optional fields (including `actions`) are trimmed or dropped
    cleanly. Server validates required fields: `key` (non-blank string, 1–512
    characters, containing no CR (`\r`), LF (`\n`), or NUL (`\0`)),
    `packageName` (string, 1–256 chars), and `postTime` (integer `>= 0`,
    Unix ms).
- `notifications.removed`:
  `{ key, packageName, id, tag?, postTime?, removedAt, reason? }`.
  `reason`, when present, is one of `"click"`, `"cancel"`, `"cancel_all"`,
  `"app_cancel"`, `"timeout"`, `"listener_cancel"`, or `"other"`. Server
  validates required fields: `key` (non-blank string, 1–512 characters,
  containing no CR (`\r`), LF (`\n`), or NUL (`\0`)), `packageName` (string,
  1–256 chars), and `removedAt` (integer `>= 0`, Unix ms).

Newly stored `notifications.posted` and `notifications.removed` events also fan
out to active webhook subscriptions matching those event names (see
[`webhooks.md`](../../webhooks.md)).

## Health

Readiness is reported in `hello` and `heartbeat` frames under
`health.notifications`:

```json
{
  "enabled": true,
  "accessGranted": true,
  "listenerConnected": true,
  "activeCount": 3,
  "status": "ready",
  "filter": {
    "allowPackagesCount": 0,
    "denyPackagesCount": 1,
    "includeOngoing": false,
    "maxTextLength": 500
  }
}
```

`health.notifications` is diagnostic only and never grants authority.

## Revocation

Revoking the `notifications` grant stops emitting `notifications.*` events and
discards unsent queued `notifications.*` events on the phone without disturbing
queued events belonging to other scopes.

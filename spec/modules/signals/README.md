# Signals provider v1

Reports live device signals (battery, network, SIM/radio, device resources) and
supports cursor-based Android call-log and SMS-log sync under the `signals`
scope. Low privilege: uses standard Android APIs only, with no root and no
Shizuku.

Explicit local consent is mandatory. Signals and log sync are off by default on
the phone; the user must enable Signals & logs locally and grant runtime
permissions explicitly:

- `READ_PHONE_STATE` / `READ_PHONE_NUMBERS` for SIM and cellular signal details
- `READ_CALL_LOG` for `signals.call_log`
- `READ_SMS` for `signals.sms_log`

Server grants never silently grant Android permissions or enable local sharing.
Battery, network, and device status work without dangerous permissions; missing
`READ_CALL_LOG` or `READ_SMS` fails only the corresponding log command cleanly
while `signals.status` continues to succeed and reports the granted permissions.

## Commands

All commands require the `signals` scope and local enablement. Minimum TTL is
`1000` ms; default TTL is `120000` ms; maximum TTL is `300000` ms.

| type | params |
| --- | --- |
| `signals.status` | `{}` |
| `signals.call_log` | `{ since?, until?, afterId?, type?, number?, limit?, order? }` |
| `signals.sms_log` | `{ since?, until?, afterId?, box?, address?, limit?, order?, maxBodyLength? }` |

### `signals.status`

Requires local enablement; fails cleanly when Signals & logs is disabled on the
phone. Takes `{}` and returns a fresh full snapshot
`{ collectedAt, battery, network, sims, device, permissions }` (`collectedAt` is
an integer Unix ms timestamp `>= 0`):

- `battery`:
  `{ level (integer 0..100 | null), charging (boolean), chargeType ("ac" | "usb" | "wireless" | "none" | "unknown"), status ("charging" | "discharging" | "full" | "not_charging" | "unknown"), health ("good" | "overheat" | "dead" | "over_voltage" | "cold" | "unknown"), temperatureC (number | null), voltageMv (integer | null), powerSaveMode (boolean) }`
- `network`:
  `{ connected (boolean), transport ("wifi" | "cellular" | "ethernet" | "vpn" | "other" | "none"), validated (boolean), metered (boolean), wifiRssiDbm (integer | null) }`
- `sims`: array of
  `{ simNumber (1-based integer 1..8), subscriptionId (integer), carrierName (string | null), displayName (string | null), countryIso (string | null), mcc (string | null), mnc (string | null), number (string | null), isEmbedded (boolean), roaming (boolean), dataEnabled (boolean | null), simState ("ready" | "absent" | "pin_required" | "puk_required" | "network_locked" | "not_ready" | "unknown"), networkType (string), signalLevel (integer 0..4 | null), signalDbm (integer | null), defaultVoice (boolean), defaultSms (boolean), defaultData (boolean) }`
- `device`:
  `{ uptimeMs (integer), storageFreeBytes (integer), storageTotalBytes (integer), memoryAvailBytes (integer), memoryTotalBytes (integer), lowMemory (boolean) }`
- `permissions`:
  `{ phoneState (boolean), callLog (boolean), smsLog (boolean) }`

### `signals.call_log`

Requires local enablement and `READ_CALL_LOG`; fails cleanly if either is
absent.

- `since`, `until`: optional integer Unix ms `>= 0`. Inclusive bounds:
  `date >= since` (when `since` is set without `afterId`) and `date <= until`
  (when `until` is set). When both are given, `since <= until`.
- `afterId`: optional integer `>= 0`. Composite cursor: when both `since` and
  `afterId` are set, matches `(date > since) OR (date == since AND id > afterId)`;
  when only `afterId` is set, matches `id > afterId`.
- `type`: optional `"incoming" | "outgoing" | "missed" | "rejected" | "blocked" | "voicemail" | "all"`,
  default `"all"`.
- `number`: optional string, 1–64 characters, containing no CR, LF, or NUL.
- `limit`: optional integer `1..100`, default `50`.
- `order`: optional `"asc" | "desc"`, default `"desc"`. Results use a
  deterministic secondary tie-break on `id`: `(date ASC, id ASC)` when `order`
  is `"asc"` and `(date DESC, id DESC)` when `order` is `"desc"`, so rows
  sharing the same millisecond timestamp across a page boundary are never
  skipped by `(since, afterId)`.

Returns `{ entries: CallLogEntry[], hasMore: boolean, truncated: boolean, latestDate: number | null, latestId: number | null }`,
bounded under the 128 KiB (`131072`-byte) command result budget. `latestDate`
and `latestId` report the highest `(date, id)` among returned entries (or
`null` when `entries` is empty) so callers can advance `{ since, afterId }`.
`truncated` is `true` if entries were omitted to fit the result byte budget;
`hasMore` is `true` if additional matching rows remain beyond those returned.

Each `CallLogEntry` is:
`{ id, number, cachedName?, type, date, durationSec, simNumber?, subscriptionId?, isRead }`.
`simNumber` is a 1-based SIM slot `1..8` when resolvable from the call's phone
account/subscription.

### `signals.sms_log`

Requires local enablement and `READ_SMS`; fails cleanly if either is absent.

- `since`, `until`, `afterId`, `limit` (`1..100`, default `50`), and `order`
  (`"asc" | "desc"`, default `"desc"`) follow the exact same inclusive bounds
  (`date >= since` when `since` is set without `afterId`, `date <= until`,
  `since <= until`), composite cursor (`(date > since) OR (date == since AND id > afterId)`
  when both `since` and `afterId` are set; `id > afterId` when only `afterId` is
  set), and deterministic secondary tie-break ordering (`(date ASC, id ASC)` for
  `"asc"`, `(date DESC, id DESC)` for `"desc"`) as `signals.call_log`.
- `box`: optional `"inbox" | "sent" | "draft" | "outbox" | "failed" | "all"`,
  default `"all"`.
- `address`: optional string, 1–64 characters, containing no CR, LF, or NUL.
- `maxBodyLength`: optional integer `0..2000`, default `1000`.

Returns `{ entries: SmsLogEntry[], hasMore: boolean, truncated: boolean, latestDate: number | null, latestId: number | null }`,
bounded under the 128 KiB (`131072`-byte) command result budget, with the same
`hasMore`, `truncated`, `latestDate`, and `latestId` semantics as
`signals.call_log`.

Each `SmsLogEntry` is:
`{ id, threadId, address, body, box, date, dateSent?, read, seen, simNumber?, subscriptionId?, bodyTruncated }`.
`body` is truncated cleanly to `maxBodyLength` with `bodyTruncated: true` when
shortened.

## Events

Events require both the `signals` grant and local enablement. Serialized event
payloads must be at most `8192` bytes (8 KiB).

- `signals.status`: emitted on meaningful status transitions — initial ready,
  charging or power-save change, battery step `>= 5%` or low battery `<= 15%`,
  network transport change, or SIM/carrier/signal-level change — with
  throttling to avoid flooding.
  Server validates required fields:
  - `collectedAt`: integer `>= 0` (Unix ms)
  - `reason`: `"initial" | "battery" | "network" | "sim" | "periodic"`
  - `battery`: object
  - `network`: object
  - `sims`: array

Newly stored `signals.status` events also fan out to active webhook
subscriptions matching `signals.status` (see
[`webhooks.md`](../../webhooks.md)).

## Health

A compact live summary is included in every `hello` and `heartbeat` frame under
`health.signals`:

```json
{
  "enabled": true,
  "status": "ready",
  "permissions": { "phoneState": true, "callLog": false, "smsLog": false },
  "battery": { "level": 84, "charging": true, "chargeType": "usb", "powerSaveMode": false },
  "network": { "connected": true, "transport": "wifi", "validated": true, "metered": false, "wifiRssiDbm": -52 },
  "sims": [
    { "simNumber": 1, "carrierName": "Carrier", "simState": "ready", "networkType": "LTE", "signalLevel": 4, "roaming": false }
  ]
}
```

Each SIM entry in `health.signals` is summarized cleanly so the combined
`health` object stays within the 16 KiB (`16384`-byte) health budget.
`health.signals` is diagnostic only and never grants authority.

## Revocation

Revoking the `signals` grant stops emitting new `signals.*` events and discards
unsent queued `signals.*` events on the phone without disturbing queued events
belonging to other scopes.

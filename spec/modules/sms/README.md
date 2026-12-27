# Sender SMS provider

The existing contracts remain authoritative: `../../data-model.md`,
`../../fcm.md`, `../../webhooks.md` and the SMS paths in `../../openapi.yaml`.
REST send routes create the same batch/message records. SIMP hosts route each
phone payload through the durable `sms.send` command, with `smsId`, `smsBatchId`,
`message`, a single-element `recipients` array and optional 1-based `simNumber`.
The SDK injects a transport adapter; it does not duplicate SMS business logic.
Legacy hosts retain FCM delivery. Both transports call the same Android provider.
Receipt of a command is not carrier delivery; sent/delivered/failed callbacks
and inbound SMS continue through WorkManager and the existing HTTP endpoints.

## MMS

`send-sms` with `attachments` queues an `mms.send` command (scope `sms`) per
recipient instead of `sms.send`. Its params are the `sms.send` params plus
optional `subject` and `attachments`, an array of `{id, contentType, name, size}`
without bytes. A phone app without MMS support fails the command rather than
sending the text alone. Only hosts with the command transport send MMS; the
legacy `smsData` path rejects attachments with `400`.

The phone:

1. Downloads each attachment with `GET /devices/{id}/media/{mediaId}` and its
   device key. When the MMS would exceed its carrier's MMS size limit, it
   re-encodes still images (JPEG, PNG, WebP, BMP, HEIC) as smaller, upright
   JPEGs until it fits, as messaging apps do; the stored attachments keep the
   originals. GIF, audio, video and other parts are never changed. If the MMS
   still does not fit, the send fails with `MMS_TOO_LARGE`.
2. Builds an `m-send-req` (OMA MMS 1.2 encapsulation): `multipart/related` with
   a generated SMIL presentation, a UTF-8 `text/plain` part for a non-empty
   message, then the attachments in order. The recipient is `<number>/TYPE=PLMN`.
3. Sends it with Android's `SmsManager.sendMultimediaMessage` on the requested
   SIM. The send needs mobile data allowed for the carrier's MMS APN, even on Wi-Fi.
4. Reports `sent` through `sms-status` when Android reports success and the MMS
   center's `m-send-conf` status is `Ok` (or Android returns no `m-send-conf`).
   Otherwise it reports `failed` with `errorCode` `MMS_ERROR_<NAME>` (Android's
   `SmsManager.MMS_ERROR_*` name, or the number when unknown) or
   `mms-response-<status>` with the decimal `X-Mms-Response-Status`. Failures
   before submission use `INVALID_COMMAND`, `SIM_NOT_AVAILABLE`, `MMS_DISABLED`,
   `MEDIA_UNAVAILABLE`, `MMS_TOO_LARGE` or `SENDING_EXCEPTION`. MMS has no
   `delivered` report.

For inbound MMS the phone's default SMS app downloads the message; it must
retrieve MMS automatically. SIMP needs `RECEIVE_MMS` and `READ_SMS`; it reads each
new downloaded inbox MMS from Android's MMS store and posts it to `receive-sms`:
the `From` address as `sender`, text parts joined with newlines as `message`, the
subject, and every non-text, non-SMIL part as an attachment. Parts beyond 20
attachments or 5 MiB are left out and the message text says how many. MMS that
arrived before MMS forwarding started are not forwarded. An MMS the default app
has not downloaded after 10 minutes is skipped.

## Outgoing SMS rate-limit unsealing (`sms.unseal`)

Android's `SmsUsageMonitor` enforces a rolling system confirmation prompt when a
single app sends more than `30` SMS messages within `1800000` ms (`30` minutes)
unless overridden in `Settings.Global` (`sms_outgoing_check_max_count` and
`sms_outgoing_check_interval_ms`). Because `com.android.phone` caches those two
`Settings.Global` keys when the telephony process initializes at boot, persisted
changes in `Settings.Global` survive across reboots and take effect in
`SmsUsageMonitor` on the next device boot.

SIMP exposes this capability both **on-device** (`SmsSettingsActivity`, linked
from `MainActivity`'s `SMS rate limit` row) and **remotely** via the `sms.unseal`
command under the `sms` scope.

### Parameters

Minimum TTL is `1000` ms; default TTL is `120000` ms; maximum TTL is `300000` ms
(administrative cap, unlike `sms.send` / `mms.send` which allow `86400000` ms).
Unknown fields and explicit `null` values are rejected with `400 Bad Request`.

- `enabled`: optional `boolean`, default `true`.
  - When `true` (or omitted): sets `Settings.Global`
    `sms_outgoing_check_max_count` to `maxCount` (default `999999`) and
    `sms_outgoing_check_interval_ms` to `intervalMs` (default `1`).
  - When `false`: deletes both `Settings.Global` overrides so Android reverts to
    its built-in `30` messages / `1800000` ms defaults. `maxCount` and
    `intervalMs` MUST be omitted when `enabled` is `false` (otherwise rejected
    with `400 Bad Request`).
- `maxCount`: optional `integer` `1..2147483647`, default `999999`.
- `intervalMs`: optional `integer` `1..86400000`, default `1`.
- `reboot`: optional `boolean`, default `false`. When `true`, schedules a
  `uid 2000` device reboot shortly (~1.8 s) after returning `succeeded` so
  `GatewayRuntime` journals and delivers the command result before Android
  restarts `com.android.phone` to reload `SmsUsageMonitor`.

### Consent and privilege invariants

- **On-device control (`SmsSettingsActivity`)** allows the local user to unseal
  (`999999` / `1` ms), restore stock Android defaults, trigger an immediate
  reboot to apply pending changes, or open `PrivilegedSetupActivity` (one-time
  on-device Wireless-ADB setup, no PC or USB cable required).
- **Remote `sms.unseal` fails closed** unless BOTH:
  1. The server `sms` grant is active on the device, AND
  2. Local consent (**Allow remote SMS limit changes**) was explicitly enabled on
     the phone (off by default; server-side `sms` grants never silently enable
     local consent), AND
  3. SIMP holds `android.permission.WRITE_SECURE_SETTINGS` or a connected
     `uid 2000` `PrivilegedBroker`.
- **Remote `reboot: true` fails closed** unless explicit local reboot consent
  (**Allow remote reboot to apply SMS limit changes**, off by default) is ALSO
  enabled on the phone AND an active `uid 2000` `PrivilegedBroker` is connected
  (verified before mutating `Settings.Global`).
- Execution runs asynchronously off `GatewayRuntime`'s control/heartbeat thread.

### Result

Returns:

```json
{
  "unsealed": true,
  "maxCount": 999999,
  "intervalMs": 1,
  "rebootRequired": true,
  "rebootScheduled": false
}
```

- `maxCount`: current integer value of `sms_outgoing_check_max_count` in
  `Settings.Global`, or `null` when unset (stock Android default `30`).
- `intervalMs`: current integer value of `sms_outgoing_check_interval_ms` in
  `Settings.Global`, or `null` when unset (stock Android default `1800000`).
- `unsealed`: `true` when `maxCount != null && maxCount > 30`; `false` otherwise.
- `rebootRequired`: `true` when `Settings.Global` differs from the thresholds
  loaded by `com.android.phone` on the current `Settings.Global.BOOT_COUNT`
  (clears to `false` automatically once the device reboots with the persisted
  settings, or if restored back to the current boot's baseline before rebooting).
- `rebootScheduled`: `true` when `reboot: true` was requested and accepted for
  asynchronous execution after result delivery.

In `simp` CLI (`simp sms unseal <deviceId>`) and `simp-mcp` (`sms_unseal`),
optional `--wait-ms` (`100..30000`, client-side only) polls
`GET /devices/{id}/commands/{commandId}` until terminal status or timeout, just
like `ui.*` commands.

## Health

Readiness and outgoing SMS rate-limit telemetry are reported in `hello` and
`heartbeat` frames under `health.sms`:

```json
{
  "permission": true,
  "mmsReceivePermission": true,
  "rateLimitUnsealed": true,
  "outgoingCheckMaxCount": 999999,
  "outgoingCheckIntervalMs": 1,
  "rateLimitRebootRequired": false,
  "remoteUnsealAllowed": false,
  "remoteRebootAllowed": false,
  "privilegedReady": true,
  "writeSecureSettings": true
}
```

`health.sms` is diagnostic only and never grants authority.

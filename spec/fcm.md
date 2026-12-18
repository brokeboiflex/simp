> The reference SIMP hosts use `{ "simpWake": "1" }` data messages to wake the
> durable REST/WebSocket command queue defined in [core/transport.md](core/transport.md).
> The `smsData` contract below remains for existing bare SDK hosts. Android routes
> it through the same SMS provider. `smsData` carries no attachments: a host
> without the command transport rejects an MMS send with `400`.

# Server → phone: FCM payload contract

The backend dispatches a Firebase Cloud Messaging **data** message to
the device's `fcmToken`. The Android app (`FCMService`) parses the
payload, sends the SMS, and reports the result back via
`PATCH /devices/:id/sms-status`.

## Transport

- **Message type:** FCM data message (no `notification` block). The
  Android app does not display a system notification for the
  user-visible SMS payload — only the in-app status notifications.
- **Priority:** `android.priority = "high"`.
- **Target:** `message.token = device.fcmToken`.
- **Auth:** FCM HTTP v1 API with a service account (the SDK ships a
  minimal JWT-based client; you may use `firebase-admin` or any other
  client).

## Payload

The data block contains exactly one key, `smsData`, whose value is a
JSON **string** (FCM data values are always strings).

```jsonc
{
  "smsData": "{\"smsId\":\"…\",\"smsBatchId\":\"…\",\"message\":\"…\",\"recipients\":[\"…\"],\"simNumber\":2}"
}
```

Inside that string:

```jsonc
{
  "smsId":       "uuid",                // required
  "smsBatchId":  "uuid",                // required
  "message":     "string",              // required (or use OTP fetch below)
  "recipients":  ["+48…", "+48…"],       // required; one or more
  "simNumber":   2                      // optional; 1-based SIM slot index
}
```

| Field | Type | Required | Notes |
|---|---|---|---|
| `smsId` | UUID string | yes | The id of the `Sms` row the phone will report status against. |
| `smsBatchId` | UUID string | yes | The id of the parent `SmsBatch`. |
| `message` | string | conditional | Required unless the caller is using the OTP-fetch flow (see below). |
| `recipients` | string array | yes | E.164 or local format; backend normalizes before insert. |
| `simNumber` | int | no | 1-based slot index. If absent, the phone uses its preferred SIM (or the default). |

### Legacy aliases

The original textbee payload used `smsBody` and `receivers`. The
reference SDK includes both forms in the JSON it sends so that older
Android clients keep working:

```jsonc
{
  "smsId":      "…",
  "smsBatchId": "…",
  "message":    "…",        // current
  "smsBody":    "…",        // legacy alias for `message`
  "recipients": ["…"],      // current
  "receivers":  ["…"]       // legacy alias for `recipients`
}
```

New SDKs SHOULD emit both forms. The legacy fields may be dropped in a
future protocol version once the Android app's minimum supported
version no longer needs them.

## Lifecycle on the phone

1. Phone receives the FCM data message.
2. Phone parses `smsData` and validates `smsId`, `smsBatchId`,
   `recipients`.
3. If `message` is missing, phone calls
   `GET /sms-batch/:smsBatchId/message?otp=<otp>` to fetch the body
   (see below).
4. Phone dispatches the SMS to each recipient via
   `SmsManager.sendTextMessage`, on the requested SIM (or preferred
   SIM if `simNumber` is absent).
5. Phone reports the outcome via
   `PATCH /devices/:id/sms-status` with `status: "sent"` (or
   `"failed"` on dispatch error).
6. If the network reports a delivery receipt, the phone MAY follow up
   with `status: "delivered"`. This is best-effort; some networks do
   not provide delivery receipts.

## OTP-fetch flow (legacy / large messages)

FCM data messages have a 4 KB total payload limit. When the message
body would push the payload over the limit, the SDK MAY omit
`message` from the FCM payload and supply it via a separate, OTP-gated
HTTP fetch:

1. The FCM payload includes a `smsBatchId` and a one-time `otp` query
   parameter; `message` is empty.
2. The phone calls
   `GET /sms-batch/{smsBatchId}/message?otp={otp}` with its
   `x-api-key`.
3. The server returns the unredacted body.

Most setups do not need this route — it exists for parity with the
original textbee client. The reference JS SDK's example server does
not implement it.

## What this contract does NOT define

- The **content** of the SMS itself. Render that in your app, hand the
  SDK a finished string.
- The **phone number format**. The SDK normalizes whitespace but does
  not validate E.164; that is the caller's job.
- **Retry of FCM dispatch**. FCM failures are surfaced in the response;
  the SDK does not retry internally. Add your own retry policy on top
  if you need one.
- **The phone-side code path for sending the SMS.** That's an Android
  detail; see `../android/app/src/main/java/com/anytech/simp/services/FCMService.java`.

## Changing this contract

This contract is the most load-bearing piece of the protocol. If you
change the payload shape, the Android app, the SDK, and every
integration breaks in lockstep. The expected change procedure:

1. Open an issue describing the new field and the migration.
2. Add the new field; never rename or remove an existing one in the
   same protocol version.
3. Update the JS SDK's `sms.ts` to emit the new field.
4. Update the Android `FCMService` and `SMSPayload` model to read it.
5. Add a CHANGELOG entry on the next protocol-version bump.

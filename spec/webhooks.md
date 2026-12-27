# Webhook events

A subscriber registered via `POST /webhooks` receives an HTTP POST on
its `deliveryUrl` whenever a matching event fires. Delivery is
asynchronous and retried.

## Events

### SMS events

| Event | Fires when | Payload |
|---|---|---|
| `message.received` | The phone reports an inbound SMS. | `{ event, smsId }` |
| `message.sent` | The phone reports `status: "sent"`. | `{ event, smsId }` |
| `message.delivered` | The phone reports `status: "delivered"`. | `{ event, smsId }` |
| `message.failed` | The phone reports `status: "failed"`, or the backend's FCM dispatch fails. | `{ event, smsId }` |
| `message.status` | Any other status update not covered above. | `{ event, smsId }` |

### Device control events

Subscriptions may also match SIMP device control events emitted by providers
over WebSocket `{kind:"event"}` or HTTP `POST /devices/{id}/events` (see
[`core/transport.md`](./core/transport.md)). Webhook fan-out provides durable
push delivery independent of the per-device 500-event ring buffer.

| Event | Fires when | Payload |
|---|---|---|
| `notifications.posted` | A mirrored status-bar notification is posted (see [`modules/notifications/README.md`](./modules/notifications/README.md)). | `{ event, deviceId, eventId, sequence, data, createdAt }` |
| `notifications.removed` | A mirrored status-bar notification is removed (see [`modules/notifications/README.md`](./modules/notifications/README.md)). | `{ event, deviceId, eventId, sequence, data, createdAt }` |
| `signals.status` | A meaningful device signals transition occurs (see [`modules/signals/README.md`](./modules/signals/README.md)). | `{ event, deviceId, eventId, sequence, data, createdAt }` |
| `voice.call` | A voice call changes state (see [`modules/voice/README.md`](./modules/voice/README.md)). | `{ event, deviceId, eventId, sequence, data, createdAt }` |
| `voice.health` | Voice readiness changes (see [`modules/voice/README.md`](./modules/voice/README.md)). | `{ event, deviceId, eventId, sequence, data, createdAt }` |
| `screen.session` | A live screen session becomes `active`, `ended`, or `failed` (see [`modules/screen/README.md`](./modules/screen/README.md)). | `{ event, deviceId, eventId, sequence, data, createdAt }` |

Exact payload shape for device control event webhooks:

```json
{
  "event": "notifications.posted",
  "deviceId": "<device uuid>",
  "eventId": "<event uuid>",
  "sequence": 42,
  "data": { ... },
  "createdAt": 1700000000000
}
```

- `deviceId` is the lowercase UUID of the emitting device.
- `eventId`, `sequence`, `data`, and `createdAt` (integer Unix ms) match the
  stored device event record (`schemas/control.json#/$defs/Event`).
- Device control event webhooks use the exact same `POST <deliveryUrl>`,
  `X-Anytech-Signature` (HMAC-SHA256 over the raw body), `X-Anytech-Event`, and
  6-attempt exponential backoff (30 s → 6 h) as SMS events.
- `WebhookNotification.smsId` is `null` for device control events.
- Notifications are enqueued once per stored device event (committed atomically
  with device state in transactional adapters, or backfilled idempotently on
  duplicate event replay if an earlier fan-out attempt failed, without creating
  duplicate notifications for subscriptions that already received one). Subscribing
  to device-event webhooks prevents consumers from losing events to the
  per-device 500-event ring buffer on noisy devices, since enqueueing happens on
  ingest before ring eviction.
- Webhook fan-out failures never fail or roll back the committed device event.
- Hosts MUST run the webhook delivery loop on boot (`sender.startWebhookDelivery()`
  in the JS SDK) to deliver queued SMS and device-event webhooks.

`event` is always present in the payload and is the same string as the
`X-Anytech-Event` header.

## Request shape

```
POST <subscriber.deliveryUrl>
Content-Type: application/json
X-Anytech-Signature: <hex hmac-sha256 of the raw body, using sub.signingSecret>
X-Anytech-Event:    <event string, e.g. "message.received">

{"event":"message.received","smsId":"…"}
```

The signature is computed over the **raw, unparsed** request body. To
verify:

```
expected = hex(HMAC_SHA256(signing_secret, raw_body))
match    = constant_time_equals(expected, header["X-Anytech-Signature"])
```

Subscribers MUST verify the signature before acting on the payload.

## Delivery semantics

Hosts must run the webhook delivery loop on boot (`sender.startWebhookDelivery()`
in the JS SDK) so queued SMS and device-event webhooks are delivered.

The reference SDK's delivery loop:

- Polls every 5 seconds (configurable; the protocol does not mandate a
  cadence).
- Pulls up to 50 due notifications per tick.
- POSTs to the subscriber with a 10-second timeout.
- Treats 2xx as success; anything else (including network errors and
  timeouts) as a failure.

### Backoff

On failure, the next attempt is scheduled at:

| Attempt | Wait |
|---|---|
| 1 | (initial — fires on insert) |
| 2 | +30 s |
| 3 | +2 min |
| 4 | +10 min |
| 5 | +1 h |
| 6 | +6 h |
| 7 | aborted |

After 6 failed attempts, the notification is marked
`deliveryAttemptAbortedAt = now()` and never tried again. The
subscriber can be re-armed by creating a new subscription or by
re-posting the event from your side.

### Subscription state

If a subscription is set to `isActive = false` while notifications are
in the queue, those notifications are skipped (not delivered) and
their `nextDeliveryAttemptAt` is set to `null`. They stay in the
queue for audit purposes; they do not fire.

## Headers subscribers may receive

| Header | Value |
|---|---|
| `Content-Type` | `application/json` |
| `X-Anytech-Signature` | hex HMAC-SHA256 of the raw body |
| `X-Anytech-Event` | the event string |

The protocol does not add a delivery-id or attempt-count header. If you
need those, fetch the corresponding `WebhookNotification` from
`GET /webhooks/notifications?webhookSubscriptionId=…` keyed on
`smsId` and `event` for SMS events, or `payload.eventId` and `event` for
device control events.

## Subscribing

```http
POST /webhooks
Content-Type: application/json
x-server-secret: …

{
  "events":        ["message.received", "message.failed"],
  "deliveryUrl":   "https://example.com/anytech-hook",
  "signingSecret": "rotate-me",
  "isActive":      true
}
```

The server returns the `WebhookSubscription` without `signingSecret`, which
is write-only and never returned; keep your own copy. `events` may include any
combination of SMS events and device control events (matched exactly). To
rotate, `PATCH /webhooks/:id` with a new `signingSecret`; in-flight
notifications signed with the old secret are NOT re-signed.

## What the protocol does NOT define

- **Event filtering beyond the `events` array.** No regex, no
  per-device, no per-recipient filtering. If you need that, run
  multiple subscriptions and discard in your handler.
- **At-least-once vs exactly-once.** Delivery is **at-least-once**.
  Subscribers MUST be idempotent on `(event, smsId)` for SMS events and
  `(event, eventId)` for device control events. Unlike device control events,
  SMS lifecycle endpoints (`POST /devices/:id/receive-sms` and
  `PATCH /devices/:id/sms-status`) MUST NOT silently swallow webhook-queue
  write errors: transactional adapters commit `Sms` persistence/transitions,
  device counters or batch rollups, and `WebhookNotification` rows atomically
  in one transaction (deduplicating phone retries of `receive-sms`), and
  non-transactional stores fail the request so the phone retries.
- **The retry policy's exact numbers.** The 30 s → 6 h schedule with 6
  attempts is the reference SDK's behavior. Other SDKs MAY use
  different numbers as long as the spec's invariants hold
  (`deliveryAttemptAbortedAt` is set, `nextDeliveryAttemptAt` is null
  once aborted or delivered, the `WebhookNotification` row remains
  visible for audit).

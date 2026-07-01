# Webhook events

A subscriber registered via `POST /webhooks` receives an HTTP POST on
its `deliveryUrl` whenever a matching event fires. Delivery is
asynchronous and retried.

## Events

| Event | Fires when | Payload |
|---|---|---|
| `message.received` | The phone reports an inbound SMS. | `{ event, smsId }` |
| `message.sent` | The phone reports `status: "sent"`. | `{ event, smsId }` |
| `message.delivered` | The phone reports `status: "delivered"`. | `{ event, smsId }` |
| `message.failed` | The phone reports `status: "failed"`, or the backend's FCM dispatch fails. | `{ event, smsId }` |
| `message.status` | Any other status update not covered above. | `{ event, smsId }` |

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
`smsId` and `event`.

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

The server returns the full `WebhookSubscription` (including the
`signingSecret` you just sent; treat it as the canonical record). To
rotate, `PATCH /webhooks/:id` with a new `signingSecret`; in-flight
notifications signed with the old secret are NOT re-signed.

## What the protocol does NOT define

- **Event filtering beyond the `events` array.** No regex, no
  per-device, no per-recipient filtering. If you need that, run
  multiple subscriptions and discard in your handler.
- **At-least-once vs exactly-once.** Delivery is **at-least-once**.
  Subscribers MUST be idempotent on `(event, smsId)`.
- **The retry policy's exact numbers.** The 30 s → 6 h schedule with 6
  attempts is the reference SDK's behavior. Other SDKs MAY use
  different numbers as long as the spec's invariants hold
  (`deliveryAttemptAbortedAt` is set, `nextDeliveryAttemptAt` is null
  once aborted or delivered, the `WebhookNotification` row remains
  visible for audit).

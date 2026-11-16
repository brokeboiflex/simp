# Data model

The wire and storage shapes of the Anytech Sender protocol. The HTTP
schema in [`openapi.yaml`](./openapi.yaml) and the storage interfaces in
[`storage-contract.md`](./storage-contract.md) are both projections of
this document.

> **The machine-readable source of truth is [`./schemas/`](./schemas/).**
> Each type below has a JSON Schema (2020-12) file in `schemas/`; the
> OpenAPI spec `$ref`s those files. This document is the human-readable
> summary — invariants, lifecycle notes, and field-by-field semantics.
> When the two disagree, the JSON Schema wins.

For the HTTP wire format, see the `$ref`s in `openapi.yaml`. For storage
adapter implementations, map these types to your engine's idiomatic shape
(SQL tables, documents, key-value entries, …).

## Conventions

- **`id`** — UUID v4 string, generated in lowercase. IDs supplied by callers
  are any 8-4-4-4-12 hex string and are matched case-insensitively: servers
  lowercase them before lookup or state keys, so upper- and lowercase forms
  name the same record. A well-formed ID that names nothing is `404`.
- **Timestamps** — ISO-8601, UTC, with timezone. Serialized as
  `timestamptz` in SQL, `Date` in languages with a datetime type.
- **`?` / nullable** — fields marked nullable may be missing, `null`, or
  absent in the wire JSON. SDKs MUST treat them as such.
- **Status enums** — strings, lower-case for `Sms.status` and
  `SmsBatch.status`; upper-case for `Sms.type`.

## Device

A registered phone. Created by `POST /devices`. Carries the FCM token the
backend pushes to and the hashed API key the phone uses to authenticate.

```jsonc
{
  "id":                 "uuid",
  "enabled":            true,                 // false = paused; backend will not push
  "fcmToken":           "string | null",      // null = no FCM channel; sends will fail
  "apiKeyHash":         "string | null",      // SHA-256 hex of the device's API key
  "brand":              "string | null",
  "manufacturer":       "string | null",
  "model":              "string | null",
  "serial":             "string | null",
  "buildId":            "string | null",
  "os":                 "string | null",
  "osVersion":          "string | null",
  "appVersionName":     "string | null",
  "appVersionCode":     "number | null",
  "simCardCount":       "number | null",
  "sentSmsCount":       0,                     // monotonic, incremented by the SDK
  "receivedSmsCount":   0,                     // monotonic, incremented by the SDK
  "createdAt":          "iso8601",
  "updatedAt":          "iso8601"
}
```

Invariants:

- `id` is assigned by the backend and is stable for the life of the row.
- `apiKeyHash` is the SHA-256 hex digest of the plain key. The plain key
  is returned exactly once (at `POST /devices`) and never persisted.
- `enabled` defaults to `true` on registration unless the caller says
  otherwise.
- `apiKeyHash` becomes `null` when an admin disables the device
  ([auth.md](auth.md#revocation)). A device without a key cannot be enabled
  again.
- `fcmToken` may be `null` (e.g. before the phone receives its first FCM
  token). The phone MUST refresh the token via `PATCH /devices/:id`
  whenever Firebase rotates it.

## SmsBatch

A logical grouping of one or more `Sms` rows produced by a single
`send-sms` or `send-bulk-sms` call.

```jsonc
{
  "id":                "uuid",
  "deviceId":          "uuid",
  "message":           "string | null",       // template for bulk; null for single
  "recipientCount":    "number | null",
  "recipientPreview":  "string | null",       // human-readable summary
  "status":            "pending | completed | failed",
  "error":             "string | null",       // populated if status=failed
  "completedAt":       "iso8601 | null",
  "successCount":      0,
  "failureCount":      0,
  "createdAt":         "iso8601",
  "updatedAt":         "iso8601"
}
```

Invariants:

- `status` rolls up: a batch is `completed` (or `failed`) only when every
  sibling `Sms` is in the matching state. See
  `update-sms-status` semantics in `openapi.yaml`.
- `recipientPreview` is a display string the SDK builds, e.g.
  `"+48…, +48… and 12 others"`. It's advisory only.

## Sms

A single message, sent or received. A message whose `attachments` has at
least one item is an MMS; see [MMS](#mms).

```jsonc
{
  "id":            "uuid",
  "deviceId":      "uuid",
  "smsBatchId":    "uuid | null",            // null for RECEIVED messages
  "message":       "string | null",
  "subject":       "string | null",          // MMS subject
  "attachments":   "MmsAttachment[] | null", // null or [] for SMS
  "type":          "SENT | RECEIVED",
  "sender":        "string | null",          // populated for RECEIVED
  "recipient":     "string | null",          // populated for SENT
  "status":        "string",                 // see lifecycle below
  "receivedAt":    "iso8601 | null",         // RECEIVED: when phone got it
  "requestedAt":   "iso8601 | null",         // SENT: when server queued it
  "sentAt":        "iso8601 | null",         // SENT: when phone dispatched
  "deliveredAt":   "iso8601 | null",         // optional, when phone gets delivery receipt
  "failedAt":      "iso8601 | null",
  "errorCode":     "string | null",
  "errorMessage":  "string | null",
  "metadata":      "object | null",          // free-form, e.g. { simNumber: 2 }
  "createdAt":     "iso8601",
  "updatedAt":     "iso8601"
}
```

### Sms.type

- `SENT` — created by the backend from a `send-sms` or `send-bulk-sms` call.
- `RECEIVED` — created by the phone via `POST /devices/:id/receive-sms`.

### Sms.status lifecycle (SENT)

```
pending ──► sent ──► delivered
   │
   └──────► failed
```

| Status | Set by | When |
|---|---|---|
| `pending` | backend | On `send-sms`, before FCM dispatch. |
| `sent` | phone | `PATCH /devices/:id/sms-status` with `status: "sent"`. |
| `delivered` | phone | `PATCH /devices/:id/sms-status` with `status: "delivered"`. |
| `failed` | phone | `PATCH /devices/:id/sms-status` with `status: "failed"`. Also set by the backend if FCM dispatch itself fails. |

Status only moves forward along this lifecycle. `delivered` and `failed`
are terminal and the first one recorded wins. A report that would move a
message back (a late or repeated `sent` after `delivered`) or change one
terminal status into the other is acknowledged without changing the
status; a late `sent` still records a missing `sentAt`. Phones retry an
unacknowledged report, so duplicates and reordering are normal. A status or
received-SMS report keeps retrying at least as long as a command lives (24
hours, `core/transport.md`): the reference app backs off exponentially from 10
seconds, doubling up to WorkManager's 5-hour cap, and stops after the fewest
retries whose summed backoff exceeds 24 hours. That is 15 retries, the last
about 25.7 hours after the first failure. Retries also wait for a network
connection, so time offline only lengthens the window. A backend unreachable
for longer drops the report. `401` and `403` still end it at once
(`auth.md#revocation`).

An MMS follows the same lifecycle but never reaches `delivered`: the
phone reports `sent` once the carrier's MMS center accepts it.

### Sms.status lifecycle (RECEIVED)

Single value: `received`. Set by the backend on
`POST /devices/:id/receive-sms`. Never transitions.

## MMS

`send-sms` with `attachments` sends one MMS per recipient; every recipient's
`Sms` row lists the same stored attachments. Group MMS is not supported, and
`send-bulk-sms` sends SMS only. Inline attachments are limited to 20 items
and 5 MiB of decoded bytes per request; the phone also enforces its
carrier's limit. An inbound MMS arrives through `receive-sms` with its
non-text parts in `attachments` and its text parts joined in `message`.

### MmsAttachment

```jsonc
{
  "id":           "uuid",            // media ID
  "contentType":  "image/jpeg",      // lowercase, no parameters
  "name":         "string | null",
  "size":         12345              // bytes, at least 1
}
```

### Media

The stored bytes of one attachment, owned by one device. Media is written
once and never changes. `GET /devices/{deviceId}/media/{mediaId}` returns
the `MmsAttachment` fields plus `deviceId`, `createdAt` and base64 `data`.

## WebhookSubscription

A subscriber that wants to be notified about events.

```jsonc
{
  "id":                       "uuid",
  "isActive":                 true,
  "events":                   ["message.received", "message.sent", "…"],
  "deliveryUrl":              "https://…",
  "signingSecret":            "string",          // HMAC-SHA256 secret
  "successfulDeliveryCount":  0,
  "deliveryFailureCount":     0,
  "deliveryAttemptCount":     0,
  "lastDeliveryAttemptAt":    "iso8601 | null",
  "lastDeliverySuccessAt":    "iso8601 | null",
  "lastDeliveryFailureAt":    "iso8601 | null",
  "createdAt":                "iso8601",
  "updatedAt":                "iso8601"
}
```

Invariants:

- `events` is matched exactly (no wildcards).
- `signingSecret` is the shared secret used to sign every POST. It is
  write-only: accepted on create and update, never returned by any HTTP
  response, including the one that creates the subscription. Treat it like
  a password.

## WebhookNotification

A single delivery attempt in the queue. One `WebhookNotification` row is
inserted per `(event, active subscription)` pair.

```jsonc
{
  "id":                    "uuid",
  "webhookSubscriptionId": "uuid",
  "event":                 "message.received",
  "payload":               { /* event-specific, see webhooks.md */ },
  "smsId":                 "uuid | null",
  "deliveredAt":           "iso8601 | null",    // null until first successful POST
  "lastDeliveryAttemptAt": "iso8601 | null",
  "nextDeliveryAttemptAt": "iso8601 | null",    // null when aborted or delivered
  "deliveryAttemptCount":  0,
  "deliveryAttemptAbortedAt": "iso8601 | null", // set when retries are exhausted
  "createdAt":             "iso8601",
  "updatedAt":             "iso8601"
}
```

Lifecycle: see [`webhooks.md`](./webhooks.md).

## Paginated<T>

A page of results with a meta block. Used by every list endpoint.

```jsonc
{
  "meta": {
    "page":       1,
    "limit":      50,
    "total":      123,
    "totalPages": 3
  },
  "data": [ /* … T … */ ]
}
```

The metadata contract is uniform across endpoints. Page is 1-based.

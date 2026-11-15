# Storage contract

Every backend SDK MUST implement these three storage interfaces. The SDK
core is pure logic over these interfaces; storage is a separate concern.

This document is **language-neutral**. Each SDK expresses the same
contract in its own idioms (TypeScript interfaces, Python abstract base
classes, Go interfaces, Rust traits, …). The JS SDK's TypeScript
expression lives in `../sdk/js/src/abstractions.ts`; if it disagrees
with this document, this document wins.

The data shapes referenced below (e.g. `NewDevice`, `NewSms`) live as
JSON Schemas in [`./schemas/`](./schemas/) alongside the wire-format
schemas. When we move them to JSON Schema, the SDK `abstractions.ts`
will consume generated types the same way `domain.ts` does.

## Method semantics

These are the only methods the SDK core depends on. Adapters MAY expose
additional helpers, but MUST NOT remove or change the signatures here
without a protocol-version bump.

Conventions:

- All methods are asynchronous.
- `null` (or the language's null-equivalent) means "not found". Throwing
  is reserved for invariant violations.
- "Update" methods are partial: only fields present in the input are
  written.
- All identifiers are UUIDs as strings unless noted.
- Timestamps are produced by the storage layer (`createdAt`,
  `updatedAt`). The SDK does not pass them in.

## DeviceStore

Owns `Device` rows.

```text
create(input: NewDevice) -> Device
  Insert a device. The storage layer assigns `id`, `createdAt`, `updatedAt`.
  `sentSmsCount` and `receivedSmsCount` start at 0.
  Returns the fully-hydrated Device.

getById(id) -> Device | null
  Look up a device by id. null if not found.

getByApiKeyHash(hash) -> Device | null
  Look up by SHA-256 hex hash of the device's API key.
  The hash is supplied by the SDK; the storage layer just matches exactly.
  null if no match.

update(id, patch: DeviceUpdate) -> Device | null
  Partial update. Only fields present in `patch` are written. `patch` may set
  `apiKeyHash` to null (revocation, see auth.md); it never sets a new hash.
  `updatedAt` is bumped. Returns the updated Device, or null if id is unknown.

list() -> [Device]
  All devices, in storage-defined order (typically insertion order or id).

incrementSentCount(id, by: number) -> void
  Atomically add `by` to `device.sentSmsCount`. No-op if device is unknown.
  MUST be safe under concurrent calls (the SDK calls it from many requests).

incrementReceivedCount(id, by: number) -> void
  Same as above for `receivedSmsCount`.

totals() -> { totalSent, totalReceived, totalDevices }
  Aggregate across all devices, for the `GET /stats` endpoint.
  - totalSent = SUM(sent_sms_count)
  - totalReceived = SUM(received_sms_count)
  - totalDevices = COUNT(*)
```

### `NewDevice` (input)

```text
{
  enabled:         boolean
  fcmToken:        string
  apiKeyHash:      string              // hex SHA-256
  brand?:          string | null
  manufacturer?:   string | null
  model?:          string | null
  serial?:         string | null
  buildId?:        string | null
  os?:             string | null
  osVersion?:      string | null
  appVersionName?: string | null
  appVersionCode?: number | null
  simCardCount?:   number | null
}
```

### `DeviceUpdate` (input)

Same shape as `NewDevice`, but every field is optional. Only the
supplied fields are written.

## SmsStore

Owns `SmsBatch` and `Sms` rows. Batches and messages are written
separately but linked via `smsBatchId`.

```text
// ── batches ────────────────────────────────────────────────────────

createBatch(input: NewSmsBatch) -> SmsBatch
  Insert an SmsBatch. Storage assigns `id`, `createdAt`, `updatedAt`,
  `successCount = 0`, `failureCount = 0`.
  Returns the hydrated SmsBatch.

getBatchById(id) -> SmsBatch | null

updateBatch(id, patch: SmsBatchUpdate) -> SmsBatch | null
  Partial update. `updatedAt` is bumped.

// ── messages ──────────────────────────────────────────────────────

create(input: NewSms) -> Sms
  Insert an Sms. Storage assigns `id`, `createdAt`, `updatedAt`.

getById(id) -> Sms | null

update(id, patch: SmsUpdate) -> Sms | null
  Partial update. `updatedAt` is bumped.

listByDevice(deviceId, opts?) -> Paginated<Sms>
  Page of messages for the device, newest first.
  opts.type ∈ { "sent" | "received" | "all" } defaults to "all".
  opts.page is 1-based; opts.limit is bounded by the storage layer
  (the SDK caps at 200).

listForBatch(batchId) -> [Sms]
  All messages in a batch. Order is storage-defined.

// ── media ─────────────────────────────────────────────────────────

saveMedia(input: NewMedia) -> MmsAttachment
  Store one attachment's bytes. Storage assigns `id` and `createdAt`
  and sets `size` to the byte length. Bytes are immutable.

getMedia(id) -> Media | null
  The metadata, `deviceId`, `createdAt` and bytes. Callers check
  `deviceId` before returning it.
```

Media can reach 5 MiB. A document store with a smaller document limit
(Firestore allows 1 MiB) splits the bytes across several documents.

### `NewSmsBatch` (input)

```text
{
  deviceId:          string
  message:           string | null       // template for bulk; null for single
  recipientCount:    number | null
  recipientPreview:  string | null
  status?:           string              // defaults to "pending"
}
```

### `SmsBatchUpdate` (input)

```text
{
  status?:       "pending" | "completed" | "failed"
  error?:        string | null
  completedAt?:  iso8601 | null
  successCount?: number
  failureCount?: number
}
```

### `NewSms` (input)

```text
{
  deviceId:      string
  smsBatchId?:   string | null
  message:       string | null
  subject?:      string | null
  attachments?:  MmsAttachment[] | null  // as returned by saveMedia
  type:          "SENT" | "RECEIVED"
  recipient?:    string | null
  sender?:       string | null
  status?:       string                  // defaults to "pending" for SENT, "received" for RECEIVED
  metadata?:     object | null
  receivedAt?:   iso8601 | null
  requestedAt?:  iso8601 | null
}
```

### `NewMedia` (input)

```text
{
  deviceId:     string
  contentType:  string                  // lowercase
  name:         string | null
  data:         bytes                   // at least 1 byte
}
```

### `SmsUpdate` (input)

```text
{
  status?:       string                  // "sent" | "delivered" | "failed" | "pending"
  sentAt?:       iso8601 | null
  deliveredAt?:  iso8601 | null
  failedAt?:     iso8601 | null
  errorCode?:    string | null
  errorMessage?: string | null
}
```

## WebhookStore

Owns `WebhookSubscription` rows (admin state) and `WebhookNotification`
rows (the delivery queue).

```text
// ── subscriptions ──────────────────────────────────────────────────

createSubscription(input) -> WebhookSubscription
  Insert. Storage assigns `id`, `createdAt`, `updatedAt`, and zeros
  the delivery counters.

getSubscription(id) -> WebhookSubscription | null
listSubscriptions() -> [WebhookSubscription]
  All subscriptions, in storage-defined order.

updateSubscription(id, patch) -> WebhookSubscription | null
  Partial update. Toggles `isActive`, edits `events`, `deliveryUrl`,
  or rotates `signingSecret`.

listActiveSubscriptionsForEvent(event) -> [WebhookSubscription]
  All active subscriptions whose `events` array contains `event`.
  Used at fan-out time.

incrementSubscriptionDeliveryStats(id, ok: boolean) -> void
  Bump counters and `lastDeliveryAttemptAt` / `lastDeliverySuccessAt`
  / `lastDeliveryFailureAt` for the subscription.
  No-op if the subscription is unknown.

// ── notifications (delivery queue) ─────────────────────────────────

createNotification(input) -> WebhookNotification
  Insert. Storage assigns `id`, `createdAt`, `updatedAt`,
  `deliveryAttemptCount = 0`.

listNotifications(opts?) -> Paginated<WebhookNotification>
  Page of notifications, newest first.
  opts.event and opts.webhookSubscriptionId narrow the result.
  opts.page is 1-based; opts.limit is bounded by the storage layer
  (the SDK caps at 200).

listDueNotifications(limit) -> [WebhookNotification]
  Notifications whose `nextDeliveryAttemptAt <= now()` AND
  `deliveredAt is null` AND `deliveryAttemptAbortedAt is null`.
  The SDK calls this in a polling loop. The implementation SHOULD
  be efficient (the Bun adapter uses an index on
  `nextDeliveryAttemptAt`).

updateNotification(id, patch) -> void
  Partial update. Used by the delivery loop to record each attempt.
```

### `NewWebhookSubscription` (input)

```text
{
  events:         [string]                // non-empty
  deliveryUrl:    string                  // absolute URL
  signingSecret:  string                  // HMAC-SHA256 shared secret
  isActive?:      boolean                 // defaults to true
}
```

### `WebhookSubscriptionUpdate` (input)

```text
{
  isActive?:      boolean
  events?:        [string]
  deliveryUrl?:   string
  signingSecret?: string
}
```

### `NewWebhookNotification` (input)

```text
{
  webhookSubscriptionId:  string
  event:                  string
  payload:                object                // event-specific
  smsId?:                 string | null
  nextDeliveryAttemptAt?: iso8601 | null        // when to first attempt; null = ASAP
}
```

### `WebhookNotificationUpdate` (input)

```text
{
  deliveredAt?:               iso8601 | null
  lastDeliveryAttemptAt?:     iso8601 | null
  nextDeliveryAttemptAt?:     iso8601 | null
  deliveryAttemptCount?:      number
  deliveryAttemptAbortedAt?:  iso8601 | null
}
```

## Optional but recommended

These operations are not part of the contract but are very useful in
practice. Implementations MAY add them; the SDK will not call them.

- A way to list devices ordered by `createdAt` or `lastSeenAt` for admin
  UIs.
- A way to delete a device (and cascade its messages + batches).
- A way to fetch a single `WebhookSubscription` by `deliveryUrl` for
  idempotent re-registration.

## Building an adapter: checklist

1. Implement the three interfaces above, in your language's idioms.
2. Return `null` (or the language's null-equivalent) for "not found"
   from every `get*` method. Do not throw.
3. Make `increment*Count` and the delivery-loop's `updateNotification`
   safe under concurrent calls.
4. Add an index on `(device_id, type, created_at desc)` for the SMS
   table — the SDK's `listByDevice` query is unreadable without it.
5. Add an index on `next_delivery_attempt_at` for the webhook queue.
6. Map timestamps between your storage type and ISO-8601 at the
   boundary. The SDK expects ISO-8601 strings on the wire and
   `Date`-equivalents in the SDK's internal types.
7. Round-trip every field. The `Sms.metadata` and webhook `payload`
   fields are arbitrary JSON; do not attempt to validate or reshape.

## SIMP control state

The additional `StateStore` contract is defined in [core/transport.md](core/transport.md). Both bundled adapters implement it independently of the existing SMS stores.

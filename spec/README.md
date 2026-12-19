# SIMP protocol specification

Read [core/transport.md](core/transport.md), [core/auth.md](core/auth.md),
[Sender SMS](modules/sms/README.md), [voice](modules/voice/README.md),
[notifications](modules/notifications/README.md),
[signals](modules/signals/README.md),
[ui](modules/ui/README.md),
[screen](modules/screen/README.md) and
[data](modules/data/README.md) first for the Phase 0–5 control plane.
Existing SMS contracts below remain in force.

This directory is the **authoritative source of truth** for the Anytech Sender
protocol. Every backend SDK (`sdk/js/`, future `sdk/python/`, `sdk/go/`, …)
implements what is written here. The Android app in `../android/` is the
reference client and is also driven by this spec.

If something in `../sdk/js/src/` disagrees with this directory, **this
directory wins**. Update the SDK to match the spec, not the other way around.

## What the protocol is

Anytech Sender is a thin SMS gateway:

1. An Android phone registers with a backend, posting its FCM token and
   receiving a per-device API key.
2. A backend caller (CRMs, scripts, other apps) requests an SMS send. The
   backend persists the request and pushes an FCM **data** message to the
   phone.
3. The phone sends the SMS via its SIM and reports status back to the
   backend over HTTP.
4. Backend state changes (sent, delivered, failed, received) fan out to
   webhook subscribers.

The Android app, the SDK, and any other consumer agree on:

- the HTTP surface the phone calls
- the FCM payload the server pushes
- the shape of persisted data
- the shape of webhook events

## Files in this directory

| File | What it defines |
|---|---|
| [`openapi.yaml`](./openapi.yaml) | The HTTP API the phone and other callers use. OpenAPI 3.1. Validates with any OpenAPI tool. |
| [`data-model.md`](./data-model.md) | The domain types: `Device`, `Sms`, `SmsBatch`, `WebhookSubscription`, `WebhookNotification`. JSON Schemas for the wire format. |
| [`storage-contract.md`](./storage-contract.md) | The three storage interfaces every backend SDK must implement (`DeviceStore`, `SmsStore`, `WebhookStore`). Language-neutral. |
| [`auth.md`](./auth.md) | The two auth layers (`x-server-secret` and `x-api-key`), hashing, constant-time comparison. |
| [`fcm.md`](./fcm.md) | The FCM data message contract (server → phone). |
| [`webhooks.md`](./webhooks.md) | The webhook event format, delivery rules, and HMAC signature. |

## How to use this directory

| If you are… | Read in this order |
|---|---|
| Adding a new language SDK | `data-model.md` → `storage-contract.md` → `auth.md` → `webhooks.md` → `fcm.md` |
| Wiring HTTP routes in an existing SDK | `openapi.yaml` (the only authoritative HTTP source) |
| Reviewing a PR that touches the contract | Start with `openapi.yaml` + `data-model.md`; if those pass, the rest follows |
| Debugging an integration | `auth.md` and `fcm.md` are the two surfaces that misbehave most often |

## Versioning

This protocol is at **0.x**. Breaking changes are acceptable and will be
called out in commit messages; minor field additions are not. Once a 1.0 is
cut, the spec gains a `CHANGELOG.md` and follows semver.

## Design notes

Deliberate evaluations of "should we have done it differently?"
documented so future contributors don't re-litigate the choice.

- [`evaluations/protobuf.md`](./evaluations/protobuf.md) — why the
  storage contract is markdown pseudocode, not Protobuf. Includes the
  migration path for when the answer would change.

## What is intentionally not in the protocol

These concerns are real but are deliberately left to the consumer:

- **Template filling / i18n / customer resolution.** Render messages in your
  app, hand the SDK a finished string.
- **Organization RBAC.** SIMP enforces device capability grants; organization roles remain the host's responsibility.
- **Fleet scheduling.** SIMP queues commands durably; campaign scheduling remains the host's responsibility.
- **HTTP framework.** The protocol is HTTP-shaped; how you mount the
  routes is up to you. The JS SDK's `example/server.ts` is one wiring.
- **Storage engine.** The storage contract is an interface; the Drizzle +
  Postgres adapter is one implementation. Use whatever you prefer.

Adding any of these to the protocol is a deliberate, breaking decision and
should be discussed before being merged.

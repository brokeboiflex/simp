# @anytech/simp (Bun SDK)

The Bun / TypeScript implementation of the **SIMP** protocol.

> **Read [`../../spec/`](../../spec/) first.** That directory is the
> authoritative source of truth for the data model, the HTTP surface, the
> storage interfaces, the auth model, the FCM payload, and the webhook
> events. This README only covers what's specific to the Bun SDK.

## What's in this package

- `src/` — the SDK core: pure business logic over the storage
  interfaces. No Drizzle, no HTTP framework, no Firebase Admin SDK.
- `adapters/drizzle/` — a Drizzle + Postgres implementation of the
  storage interfaces. Opt-in via a subpath export.
- `example/server.ts` — one possible HTTP wiring using `Bun.serve`.
- `schema.sql` — the Postgres DDL the Drizzle adapter assumes.

## Architecture

```
                    ┌─────────────────────────────────────┐
                    │  src/   SDK core (no storage)       │
   ── HTTP layer ──►│   abstractions.ts  ← derived from   │
   (your code,      │                   /spec/storage-    │
    Hono, Express,  │                   contract.md       │
    Bun.serve…)     │   domain.ts        ← derived from   │
                    │                   /spec/data-        │
                    │                   model.md          │
                    │   sender.ts        ← createSender    │
                    │   devices.ts, sms.ts, …            │
                    │   fcm.ts, auth.ts, …               │
                    └────────┬───────────────────────────┘
                             │ { devices, sms, webhooks }
                             ▼
                    ┌─────────────────────────────────────┐
                    │  adapters/  Storage adapters        │
                    │   drizzle/  (Drizzle + Postgres)    │
                    │   kysely/   (future)                │
                    │   in-memory/  (future, for tests)   │
                    └─────────────────────────────────────┘
```

The SDK core does not import any storage library. The Drizzle adapter
is loaded only via the `'@anytech/simp/adapters/drizzle'` subpath,
so consumers who don't use it don't pay for it.

## Public API

The SDK is split across subpath exports. **Import only what you use** —
your bundler will tree-shake the rest.

| Subpath | What you get | Required peer deps |
|---|---|---|
| `@anytech/simp` | Core: `createSender`, types, auth, FCM, error helpers. Zero storage. | none |
| `@anytech/simp/abstractions` | The `Stores` interfaces. Useful if you're writing a custom adapter. | none |
| `@anytech/simp/domain` | Pure data types (`Device`, `Sms`, …). | none |
| `@anytech/simp/adapters/drizzle` | `createStores(db)` for Drizzle + Postgres. | `drizzle-orm`, `postgres` |

Core consumer (no storage):

```ts
import { createSender, type Sender } from '@anytech/simp'

// implement Stores yourself, or pull in an adapter
const sender = createSender({
  stores: myStores,
  serverSecret: process.env.SERVER_SECRET!,
  fcm: { projectId, clientEmail, privateKey },
})
```

With the Drizzle adapter:

```ts
import { createSender } from '@anytech/simp'
import { createStores } from '@anytech/simp/adapters/drizzle'
import { drizzle } from 'drizzle-orm/postgres-js'  // or node-postgres, neon, pglite
import postgres from 'postgres'

const client = postgres(process.env.DATABASE_URL!)
const db = drizzle(client)
const stores = createStores(db)   // any Drizzle Postgres client works

const sender = createSender({
  stores,
  serverSecret: process.env.SERVER_SECRET!,
  fcm: {
    projectId: process.env.FIREBASE_PROJECT_ID!,
    clientEmail: process.env.FIREBASE_CLIENT_EMAIL!,
    privateKey: process.env.FIREBASE_PRIVATE_KEY!.replace(/\\n/g, '\n'),
  },
})
```

The adapter is driver-agnostic: it accepts any Drizzle Postgres client
(`postgres-js`, `node-postgres`, `neon-http`, `pglite`). Pick whichever
you already use.

FCM authentication uses `google-auth-library`. The explicit email/private-key
pair above takes precedence; omit both to use Google's Application Default
Credentials (ADC), such as an existing trusted file selected by
`GOOGLE_APPLICATION_CREDENTIALS` or a workload identity. `projectId` remains
required and must match the Android Firebase project. Google handles credential
discovery and token refresh; a partial email/private-key pair fails immediately.

Wire HTTP routes however you like (Hono, Elysia, Express, Bun.serve,
…). See [`example/server.ts`](./example/server.ts) for a complete
`Bun.serve` reference. The routes and shapes come from
[`../../spec/openapi.yaml`](../../spec/openapi.yaml).

### Sender methods

- **Devices**: `registerDevice`, `updateDevice`, `getDevice`, `getDevices`
- **SMS**: `sendSMS`, `sendBulkSMS`, `receiveSMS`, `updateSMSStatus`, `getMessages`, `getReceivedSMS`, `getSMS`, `getSmsBatch`, `getMedia`
- **Stats**: `getStats`
- **Webhooks**: `createWebhook`, `listWebhooks`, `getWebhook`, `updateWebhook`, `listNotifications`, `startWebhookDelivery`

### Auth

Two layers, both generic — see [`../../spec/auth.md`](../../spec/auth.md)
for the full model:

- `x-server-secret` (or `Authorization: Bearer <secret>`) — service
  identity, any device.
- `x-api-key` — per-device key, returned once at registration, stored
  as SHA-256 hash, only valid for its own device.

Use `requireDeviceAccess(stores.devices, req, deviceId, serverSecret)`
on device-scoped routes and `requireServer(req, serverSecret)` on
admin routes.

## Writing another adapter

Want Kysely? In-memory for tests? Raw SQL on SQLite?

1. Add a folder: `adapters/<name>/`.
2. Implement the three `*Store` interfaces from
   [`../../spec/storage-contract.md`](../../spec/storage-contract.md).
3. Export a single `createStores` that returns `Stores`.
4. Add the subpath to `package.json` `exports`:
   `"./adapters/<name>": "./adapters/<name>/index.ts"`.
5. List any peer deps under `peerDependencies` with `optional: true`
   in `peerDependenciesMeta`.

Pseudo:

```ts
// adapters/kysely/index.ts
class KyselyDeviceStore implements DeviceStore { /* ... */ }
class KyselySmsStore implements SmsStore { /* ... */ }
class KyselyWebhookStore implements WebhookStore { /* ... */ }

export function createStores(qb: Kysely<Database>): Stores {
  return {
    devices: new KyselyDeviceStore(qb),
    sms: new KyselySmsStore(qb),
    webhooks: new KyselyWebhookStore(qb),
  }
}
```

Consumers opt in via subpath:

```ts
import { createStores } from '@anytech/simp/adapters/kysely'
```

Adding the adapter folder does not bloat anyone who doesn't import it.

## Adding another language SDK

Do not copy from this package. Read
[`../../spec/`](../../spec/) — particularly
[`data-model.md`](../../spec/data-model.md) and
[`storage-contract.md`](../../spec/storage-contract.md) — and express
the same contract in your language's idioms.

See [`../../spec/README.md`](../../spec/README.md) for the recommended
reading order.

## Quick start

```bash
cd sdk/bun
bun install
psql "$DATABASE_URL" -f schema.sql
export DATABASE_URL=...
export SERVER_SECRET=$(openssl rand -hex 32)
export FIREBASE_PROJECT_ID=...
export FIREBASE_CLIENT_EMAIL=...
export FIREBASE_PRIVATE_KEY='-----BEGIN PRIVATE KEY-----\n...\n-----END PRIVATE KEY-----\n'
bun example/server.ts
```

Then point the Android app at it: open the in-app **Settings** screen
(gear icon in the top-right) and enter the base URL, e.g.
`http://10.0.2.2:3000/api/v1/sender/` for the Android emulator or
`https://your.host.example/api/v1/sender/` for a real deployment. The
value is stored in SharedPreferences and the next request rebuilds the
HTTP client against it.

## What's deliberately not here

To stay generic, the SDK does NOT include:

- **Template filling / i18n / customer resolution.** Resolve your own
  recipients, render your own messages.
- **RBAC / permissions.** Bring your own auth on top.
- **Outbound queue.** Sends are synchronous. Add Bull / BullMQ /
  whatever if needed.
- **OTP magic-link redemption.** Niche, not part of the protocol.
- **HTTP routing.** The example server is one wiring; mount the SDK
  however you want.

Add these in your app layer.

## Phase 0–1 control plane

`ControlPlane`, `CommandInput`, `CommandRecord`, `Scope` and `StateStore` are
exported from `@anytech/simp`. `createStateStore(db)` is exported from the
Drizzle subpath and requires the `simp_state` table in `schema.sql`. It stores
signed command queues, idempotency records, enrollment and device health.

The runnable reference host now lives in `../../server/`; `example/server.ts`
forwards there inside this monorepo. `createSender` remains an embeddable SMS
API and defaults to legacy FCM delivery. The reference host injects its durable
SMS transport through `smsTransport`; voice uses `ControlPlane`. Only a
transport with `supportsMms: true` accepts MMS attachments; legacy FCM rejects
them with 400 before storing anything. Never import
the reference host from a published SDK consumer. See
[phone-gateway.md](../../docs/phone-gateway.md) for enrollment and voice setup.

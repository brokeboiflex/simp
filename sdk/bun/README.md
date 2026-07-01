# anytech-sender (Bun SDK)

The Bun / TypeScript implementation of the **Anytech Sender** protocol.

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
is loaded only via the `'anytech-sender/adapters/drizzle'` subpath,
so consumers who don't use it don't pay for it.

## Public API

The SDK is split across subpath exports. **Import only what you use** —
your bundler will tree-shake the rest.

| Subpath | What you get | Required peer deps |
|---|---|---|
| `anytech-sender` | Core: `createSender`, types, auth, FCM, error helpers. Zero storage. | none |
| `anytech-sender/abstractions` | The `Stores` interfaces. Useful if you're writing a custom adapter. | none |
| `anytech-sender/domain` | Pure data types (`Device`, `Sms`, …). | none |
| `anytech-sender/adapters/drizzle` | `createStores(db)` for Drizzle + Postgres. | `drizzle-orm`, `postgres` |

Core consumer (no storage):

```ts
import { createSender, type Sender } from 'anytech-sender'

// implement Stores yourself, or pull in an adapter
const sender = createSender({
  stores: myStores,
  serverSecret: process.env.SERVER_SECRET!,
  fcm: { projectId, clientEmail, privateKey },
})
```

With the Drizzle adapter:

```ts
import { createSender } from 'anytech-sender'
import { createStores } from 'anytech-sender/adapters/drizzle'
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

Wire HTTP routes however you like (Hono, Elysia, Express, Bun.serve,
…). See [`example/server.ts`](./example/server.ts) for a complete
`Bun.serve` reference. The routes and shapes come from
[`../../spec/openapi.yaml`](../../spec/openapi.yaml).

### Sender methods

- **Devices**: `registerDevice`, `updateDevice`, `getDevice`, `getDevices`
- **SMS**: `sendSMS`, `sendBulkSMS`, `receiveSMS`, `updateSMSStatus`, `getMessages`, `getReceivedSMS`, `getSMS`, `getSmsBatch`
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
import { createStores } from 'anytech-sender/adapters/kysely'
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

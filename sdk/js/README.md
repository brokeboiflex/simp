# @brokeboiflex/simp (JS SDK)

The JavaScript / TypeScript implementation of the **SIMP** protocol. It runs on
Node 20+ and Bun and embeds in any HTTP framework.

> **Read [`../../spec/`](../../spec/) first.** That directory is the
> authoritative source of truth for the data model, the HTTP surface, the
> storage interfaces, the auth model, the FCM payload, and the webhook
> events. This README only covers what's specific to the JS SDK.

## What's in this package

- `src/` — the SDK core: pure business logic over the storage
  interfaces. No Drizzle, no HTTP framework, no Firebase Admin SDK.
- `src/gateway/` — the complete phone gateway (enrollment, registration,
  control/audio/screen sockets, paired binary HTTP streams, SMS routes) over
  Fetch `Request`/`Response` and a minimal `SocketPeer`, so it depends on no
  server framework.
- `src/hosts/` — thin `Bun.serve` and Node (`http`, Express, Connect + `ws`)
  hosts for the gateway.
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
is loaded only via the `'@brokeboiflex/simp/adapters/drizzle'` subpath,
so consumers who don't use it don't pay for it.

## Public API

The SDK is split across subpath exports. **Import only what you use** —
your bundler will tree-shake the rest.

| Subpath | What you get | Required peer deps |
|---|---|---|
| `@brokeboiflex/simp` | Core: `createSender`, `createGateway`, `setupLink`, types, auth, FCM, error helpers. Zero storage. | none |
| `@brokeboiflex/simp/gateway` | Framework-neutral Fetch/WebSocket gateway (`createGateway`, `MAX_REQUEST_BODY_BYTES`, `MAX_WS_PAYLOAD_BYTES`, `MAX_STREAM_BYTES`). | none |
| `@brokeboiflex/simp/bun` | `serveBun(gateway, options)` for live TCP/TLS servers on Bun (real TCP backpressure), plus `bunHandlers(gateway)` for Fetch-only routers / in-process `.fetch`. | none |
| `@brokeboiflex/simp/node` | `nodeListener(gateway)` and `nodeUpgrade(gateway, wss)` for Node `http`/Express with `ws`. | `ws` (yours) |
| `@brokeboiflex/simp/abstractions` | The `Stores` interfaces. Useful if you're writing a custom adapter. | none |
| `@brokeboiflex/simp/domain` | Pure data types (`Device`, `Sms`, …). | none |
| `@brokeboiflex/simp/adapters/drizzle` | `createPostgresClient(url, options)`, `openPostgresAdapter(url, options)`, `createStores(db)`, and `createStateStore(db)` for Drizzle + Postgres. | `drizzle-orm` (`postgres` optional) |
| `@brokeboiflex/simp/screen` | `createScreenClient` and `scrcpy-server-v3.3.3` video/control codecs for `/devices/:id/screen/:sessionId`. | `@yume-chan/scrcpy` |

Core consumer (no storage):

```ts
import { createSender, type Sender } from '@brokeboiflex/simp'

// implement Stores yourself, or pull in an adapter
const sender = createSender({
  stores: myStores,
  serverSecret: process.env.SERVER_SECRET!,
  fcm: { projectId, clientEmail, privateKey },
})
```

With the Drizzle adapter:

```ts
import { createSender } from '@brokeboiflex/simp'
import { createPostgresClient, createStores } from '@brokeboiflex/simp/adapters/drizzle'
import { drizzle } from 'drizzle-orm/postgres-js'  // or node-postgres, neon, pglite

const client = createPostgresClient(process.env.DATABASE_URL!)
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
(`postgres-js`, `node-postgres`, `neon-http`, `pglite`). `createPostgresClient`
(and `await openPostgresAdapter(url, options)`) uses the SDK's vendored
crash-safe `postgres-js` driver; passing `drizzle(postgres(url))` from stock
`postgres` to `createStores(db)` or `createStateStore(db)` also automatically
upgrades the underlying pool in place.

FCM authentication uses `google-auth-library`. The explicit email/private-key
pair above takes precedence; omit both to use Google's Application Default
Credentials (ADC), such as an existing trusted file selected by
`GOOGLE_APPLICATION_CREDENTIALS` or a workload identity. `projectId` remains
required and must match the Android Firebase project. Google handles credential
discovery and token refresh; a partial email/private-key pair fails immediately.

### Hosting the gateway

`createGateway({ stores, state, serverSecret, fcm })` returns the whole phone
gateway. Its HTTP side is `handle(request: Request): Promise<Response>` (wired
as `fetch(request)` by `bunHandlers(gateway)`), so any Fetch-based framework
(Bun, Deno, Hono, Elysia, Next route handlers) calls it directly — including
the paired binary HTTP streams at `/devices/:id/streams/:streamId`. Its socket
side is `accept(request)`, which returns a session for `/devices/:id/socket`,
`/devices/:id/audio/:callId`, and `/devices/:id/screen/:sessionId` upgrades;
the host connects that session to its WebSocket library through `open(peer)`,
`message(data)` and `close()`. A host may `await session.authorize()` and
reject with the returned HTTP response before upgrading, or upgrade at once and
let `open()` authorize, closing the socket with 1008 on rejection. Routes and
shapes come from [`../../spec/openapi.yaml`](../../spec/openapi.yaml); mount
the gateway at the base URL the phone uses, such as `/api/v1/sender/`.

Bun (`serveBun` uses Bun's `node:http`/`node:https` + built-in `ws` so `/devices/:id/streams/:streamId` honors real TCP backpressure; keep `bunHandlers(gateway)` for Fetch-only routers or in-process `.fetch`, as `Bun.serve`'s Fetch `Response` sink buffers streams in RAM without TCP backpressure):

```ts
import { createGateway, MAX_STREAM_BYTES } from '@brokeboiflex/simp'
import { serveBun } from '@brokeboiflex/simp/bun'
import { createStateStore, createStores } from '@brokeboiflex/simp/adapters/drizzle'

const gateway = createGateway({ stores: createStores(db), state: createStateStore(db), serverSecret, fcm })
const server = await serveBun(gateway, { hostname: '127.0.0.1', port: 3000, maxBodyBytes: MAX_STREAM_BYTES })
```

Express (or any Node `http` server) with `ws`. Mount the listener before body
parsers so it reads the raw body, and set `server.requestTimeout = 0` so large
`/devices/:id/streams/:streamId` transfers over slow cellular links are not
cut off by Node's 5-minute default `requestTimeout` (buffered JSON routes still
enforce a 60-second body read timeout):

```ts
import { WebSocketServer } from 'ws'
import { MAX_SCREEN_WS_PAYLOAD_BYTES } from '@brokeboiflex/simp'
import { nodeListener, nodeUpgrade } from '@brokeboiflex/simp/node'

app.use('/api/v1/sender', nodeListener(gateway))
server.requestTimeout = 0
const upgrade = nodeUpgrade(gateway, new WebSocketServer({ noServer: true, maxPayload: MAX_SCREEN_WS_PAYLOAD_BYTES }))
server.on('upgrade', (req, socket, head) => { if (!upgrade(req, socket, head)) socket.destroy() })
```

`gateway.control.enrollment(scopes, metadata)` accepts host metadata, such as
the account a phone will belong to; `onRegistered(device, metadata)` receives it
when the phone registers with that token.

Pass `onEvent(event, sms)` to `createGateway` (or `createSender`) to observe
what the phone reports in-process: `message.received` after an inbound SMS is
stored, and `message.sent`/`message.delivered`/`message.failed` after a status
update. It runs before the phone gets its response, so a throw makes the phone
retry. Express apps whose JSON parser keeps a raw copy pass
`nodeListener(gateway, { rawBody: req => req.rawBody })`.

The Node upgrade authorizes the session before completing the HTTP `101`
handshake, answering with the gateway's HTTP `4xx`/`5xx` error response when
unauthorized or disabled. `setupLink({ url, token })`
builds the `simp://setup` QR payload for an enrollment token from
`gateway.control.enrollment(scopes)`. One gateway process per database: live
sockets and audio pairing are process-local.

## Building and publishing

`bun run build` emits ESM (`dist/`) and CommonJS (`dist/cjs/`) JavaScript with
declarations, so `import` and `require` consumers each resolve their own format
and peer types; Bun resolves the `bun` export condition to the TypeScript
sources. `npm publish` builds first through `prepublishOnly`.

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
import { createStores } from '@brokeboiflex/simp/adapters/kysely'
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
cd sdk/js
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
- **A server.** The gateway is a handler; your app owns the listener,
  TLS and its own routes.

Add these in your app layer.

## Phase 0–1 control plane

`ControlPlane`, `CommandInput`, `CommandRecord`, `Scope` and `StateStore` are
exported from `@brokeboiflex/simp`. `createStateStore(db)` is exported from the
Drizzle subpath and requires the `simp_state` table in `schema.sql`. It stores
signed command queues, idempotency records, enrollment and device health. A
`StateStore` has `transact` for changes and `read` for a lock-free, write-free
view; grants, pending commands, a command record and events are read with
`read`, so a host can serve them from a read-only transaction.

A host that embeds the core instead of the gateway composes the same parts:
`createCommandTransport(control)` is the gateway's SMS transport (one durable
`sms.send` command per message), `wakeMessage(fcmToken)` is the FCM wake, and
`control.register(input, scopes, apiKey?)` registers a phone under its consumed
enrollment. `control.enrollment(scopes, metadata, token?)` and the optional
`apiKey` accept host-supplied material (spec/auth.md, Hashing), for a host that
answers a retried request without storing the token or key.

The runnable reference host in `../../server/` is the gateway served with
`serveBun` on PostgreSQL; `example/server.ts` forwards there inside this
monorepo. `createSender` remains an embeddable SMS
API and defaults to legacy FCM delivery. The reference host injects its durable
SMS transport through `smsTransport`; voice uses `ControlPlane`. Only a
transport with `supportsMms: true` accepts MMS attachments; legacy FCM rejects
them with 400 before storing anything. Never import
the reference host from a published SDK consumer. See
[phone-gateway.md](../../docs/phone-gateway.md) for enrollment and voice setup.

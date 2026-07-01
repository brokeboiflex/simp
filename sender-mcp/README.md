# sender-mcp

The Anytech Sender backend, packaged as a [Model Context Protocol][mcp]
server. Storage and messaging both live in Firebase (Firestore + FCM), so
the only third-party service you need is one Firebase project.

```
┌──────────────┐    stdio (JSON-RPC)    ┌─────────────┐
│  AI agent /  │ ◄────────────────────► │  sender-mcp │
│  Claude, etc │                       │  (this pkg) │
└──────────────┘                       └──────┬──────┘
                                             │
                                  Firestore ─┼─ FCM (HTTP)
                                             ▼
                                       Firebase project
```

sender-mcp is one process. It:

1. Reads env config.
2. Initializes the Firebase Admin SDK (one service account → Firestore
   reads/writes + FCM token signing).
3. Builds a `Sender` from the protocol SDK, backed by a Firestore adapter
   that implements the same `*Store` interfaces the Drizzle/Postgres
   adapter uses.
4. Wires the `Sender`'s methods into MCP tools.
5. Connects to the host over stdio and waits for tool calls.

The contract lives in [`../spec/`](../spec/) — same data model, same auth
semantics, same webhook events. The protocol didn't change; only the
storage engine and the transport are different.

[mcp]: https://modelcontextprotocol.io

## What's in here

```
sender-mcp/
├── bin/
│   └── sender-mcp.ts            # executable entry point (stdio transport)
├── src/
│   ├── config.ts                # env loading + validation
│   ├── firebase.ts              # Firebase Admin init (FCM + Firestore)
│   ├── sender.ts                # wires the Firestore stores + FCM into a Sender
│   ├── server.ts                # MCP server + tool registration
│   ├── firestore/
│   │   ├── index.ts             # createStores(firestore)
│   │   ├── conversions.ts       # Firestore doc <-> domain type mappers
│   │   ├── device-store.ts      # implements DeviceStore
│   │   ├── sms-store.ts         # implements SmsStore
│   │   └── webhook-store.ts     # implements WebhookStore
│   └── tools/
│       ├── devices.ts           # register_device, list_devices, ...
│       ├── sms.ts               # send_sms, send_bulk_sms, ...
│       ├── webhooks.ts          # create_webhook, list_webhooks, ...
│       └── stats.ts             # get_stats
├── firestore.indexes.json       # composite indexes for the adapter
├── package.json
└── .env.example
```

## Quick start

### 1. Provision Firebase

1. Create (or pick) a Firebase project.
2. Enable **Firestore** (Native mode) and **Cloud Messaging** (FCM). The
   legacy "Cloud Messaging API (Legacy)" is not needed — sender-mcp uses
   the v1 HTTP API directly.
3. Firebase Console → **Project settings → Service accounts → Generate new
   private key**. Save the JSON somewhere on the MCP host's filesystem.

You do **not** need Realtime Database, Storage, Auth, or any other Firebase
product for sender-mcp.

### 2. Install

```bash
cd sender-mcp
bun install
```

The install pulls in `@anytech/sender` from the local `sdk/bun/` path
(this monorepo's sibling). If you've published the SDK to a registry, you
can replace the `file:` reference in `package.json` with a version range.

### 3. Configure

Copy `.env.example` to `.env` and fill in:

```bash
FIREBASE_SERVICE_ACCOUNT_PATH=/abs/path/to/service-account.json
SERVER_SECRET=$(openssl rand -hex 32)
```

Optional knobs:

- `FIRESTORE_DATABASE_ID` — use a non-default Firestore database.
- `DEFAULT_SIM_NUMBER` — default SIM slot when `send_sms` omits one.
- `WEBHOOK_DELIVERY_INTERVAL_MS` — webhook queue polling cadence
  (default 5000 ms).

### 4. Create the composite indexes

Firestore won't allow the compound queries the adapter needs until the
indexes exist. Deploy them once:

```bash
firebase deploy --only firestore:indexes --project <your-project-id>
```

(`firebase-tools` CLI required; `npm i -g firebase-tools` if missing.)

Alternatively, the first time each query runs, the Firebase console will
print a "Create index" link with the right shape pre-filled.

### 5. Run

```bash
bun start
```

You should see:

```
sender-mcp ready (project=your-project-id)
```

The process speaks JSON-RPC over stdio. Connect an MCP client (Claude
Desktop, an IDE, your own agent) to it.

## Claude Desktop wiring

Add to `~/Library/Application Support/Claude/claude_desktop_config.json`
(macOS) or the equivalent on your OS:

```json
{
  "mcpServers": {
    "sender": {
      "command": "bun",
      "args": ["/absolute/path/to/sender-mcp/bin/sender-mcp.ts"],
      "env": {
        "FIREBASE_SERVICE_ACCOUNT_PATH": "/abs/path/to/service-account.json",
        "SERVER_SECRET": "the-same-secret-from-your-env"
      }
    }
  }
}
```

Restart Claude. The Sender tools appear under the hammer icon.

## Tools exposed

| Tool | Maps to |
|---|---|
| `register_device` | `POST /devices` |
| `list_devices` | `GET /devices` |
| `get_device` | `GET /devices/:id` |
| `update_device` | `PATCH /devices/:id` |
| `send_sms` | `POST /devices/:id/send-sms` |
| `send_bulk_sms` | `POST /devices/:id/send-bulk-sms` |
| `receive_sms` | `POST /devices/:id/receive-sms` |
| `update_sms_status` | `PATCH /devices/:id/sms-status` |
| `list_messages` | `GET /devices/:id/messages` |
| `list_received_sms` | `GET /devices/:id/get-received-sms` |
| `get_message` | `GET /devices/:id/sms/:smsId` |
| `get_sms_batch` | `GET /devices/:id/sms-batch/:batchId` |
| `create_webhook` | `POST /webhooks` |
| `list_webhooks` | `GET /webhooks` |
| `get_webhook` | `GET /webhooks/:id` |
| `update_webhook` | `PATCH /webhooks/:id` |
| `list_notifications` | `GET /webhooks/notifications` |
| `get_stats` | `GET /stats` |

Tool input schemas mirror the OpenAPI request bodies in
[`../spec/openapi.yaml`](../spec/openapi.yaml); field-level docs in the
tool descriptions point to the spec where useful.

## Why Firestore

The promise of sender-mcp is "users only run one additional service":

- **Firestore** holds `devices`, `sms`, `sms_batches`,
  `webhook_subscriptions`, `webhook_notifications`. The schema matches
  `../sdk/bun/schema.sql` 1:1, just with camelCase fields and one document
  per row.
- **FCM** is the same push channel the Android app already uses. The
  Firebase service account's `client_email` and `private_key` are
  forwarded to the SDK's `FcmClient` to mint the OAuth2 access tokens.

No Postgres. No Redis. No outbound queue service. If you can stand up a
Firebase project, you can run sender-mcp.

## Auth model

The MCP server itself owns the `SERVER_SECRET` and the service account —
it *is* the backend. Every tool call runs with full admin privilege from
the protocol's perspective. If you want per-device scoping inside an MCP
host, gate which tool calls are allowed at the host layer; the SDK's
`x-api-key` semantics aren't translated here because MCP doesn't have an
analogous per-request credential surface.

For inbound traffic from the Android app, point it at the same Firebase
project and use any compatible backend SDK (`sdk/bun/` running against
the same Firestore is fine). The `x-api-key` and `x-server-secret` model
is preserved — sender-mcp just isn't an HTTP server.

## Storage internals

Collection layout:

```
devices/{deviceId}
sms_batches/{batchId}
sms/{smsId}
webhook_subscriptions/{subscriptionId}
webhook_notifications/{notificationId}
```

Field names match the spec (`fcmToken`, `smsBatchId`, etc.) so there's no
rename layer on read or write. Timestamps are stored as Firestore
`Timestamp` and exposed to the SDK as `Date`. The free-form `Sms.metadata`
and `WebhookNotification.payload` fields are stored as native Firestore
maps/objects — Firestore's schema-less nature fits those exactly.

The three stores (`device-store.ts`, `sms-store.ts`, `webhook-store.ts`)
are direct implementations of the `DeviceStore`, `SmsStore`, and
`WebhookStore` interfaces from `../sdk/bun/src/abstractions.ts`. If you
need a different storage engine, the only file that has to change is
`firestore/index.ts`.

## What sender-mcp is NOT

- **Not a phone implementation.** Like every backend SDK, it can't send
  real SMS or receive real FCM. Pair it with the Android app in
  [`../android/`](../android/).
- **Not a hosted service.** It's a process you run.
- **Not multi-tenant.** One Firebase project, one server secret, one MCP
  host. Add a reverse-proxy layer if you need tenancy.
- **Not a queue.** Webhook delivery uses an in-process polling loop; if
  you want horizontal scaling, switch the storage layer to one that
  supports cross-process queue semantics (or fork the delivery loop onto
  a Firestore-backed scheduler).

## Development

```bash
bun dev          # --watch on the entry point
bun typecheck    # tsc --noEmit
```

The SDK is referenced via `file:../sdk/bun`, so any change in
`sdk/bun/src/` is picked up on restart. Run `bun install` after pulling
SDK changes if `package.json` exports moved.

## License

Same as the parent repo.
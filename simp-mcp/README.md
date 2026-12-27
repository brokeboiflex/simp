# simp-mcp

The SIMP SMS, voice, notifications, signals, UI automation, live screen, and device data control plane, packaged as a
[Model Context Protocol][mcp] server. Storage and messaging both live in
Firebase (Firestore + FCM), so one Firebase project provides backend storage
and wake notifications. SIP voice also needs a PBX; raw audio uses the
embedded WebSocket server.

```
┌──────────────┐    stdio (JSON-RPC)    ┌─────────────┐
│  AI agent /  │ ◄────────────────────► │  simp-mcp │
│  Claude, etc │                       │  (this pkg) │
└──────────────┘                       └──────┬──────┘
                                             │
                                  Firestore ─┼─ FCM (HTTP)
                                             ▼
                                       Firebase project
```

simp-mcp is one process. It:

1. Reads env config.
2. Initializes the Firebase Admin SDK (one service account → Firestore
   reads/writes + FCM token signing).
3. Builds a `Sender` from the protocol SDK, backed by a Firestore adapter
   that implements the same `*Store` interfaces the Drizzle/Postgres
   adapter uses.
4. Starts the shared HTTP/WebSocket gateway on `HOST:PORT` for phones.
5. Exposes every [`simp` CLI](../cli/README.md) command as an MCP tool over
   stdio. Each tool calls the embedded gateway's HTTP handler in-process,
   exactly as the CLI calls a remote gateway.

The MCP layer is a wrapper over the CLI: tool names, input schemas, handlers
and JSON output all come from [`../cli/src/commands.ts`](../cli/src/commands.ts).
Add a capability there, not here. With `SIMP_MCP_GATEWAY_URL` set, simp-mcp
hosts nothing and wraps the CLI against that running gateway instead (see
[Wrapper mode](#wrapper-mode)).

The contract lives in [`../spec/`](../spec/) — same data model, same auth
semantics, same webhook events. The shared `server/` gateway supplies the same REST and WebSocket behavior
as the PostgreSQL host.

[mcp]: https://modelcontextprotocol.io

## What's in here

```
simp-mcp/
├── bin/
│   └── simp-mcp.ts            # executable entry point (stdio transport)
├── src/
│   ├── config.ts                # env loading + validation
│   ├── firebase.ts              # Firebase Admin init (FCM + Firestore)
│   ├── sender.ts                # wires the Firestore stores + FCM into a gateway
│   ├── server.ts                # one MCP tool per CLI command
│   ├── firestore/
│   │   ├── index.ts             # createStores(firestore)
│   │   ├── conversions.ts       # Firestore doc <-> domain type mappers
│   │   ├── device-store.ts      # implements DeviceStore
│   │   ├── sms-store.ts         # implements SmsStore
│   │   └── webhook-store.ts     # implements WebhookStore
├── firestore.indexes.json       # composite indexes for the adapter
├── package.json
└── .env.example
```

## Quick start

### 1. Provision Firebase

1. Create (or pick) a Firebase project.
2. Enable **Firestore** (Native mode) and **Cloud Messaging** (FCM). The
   legacy "Cloud Messaging API (Legacy)" is not needed — simp-mcp uses
   the v1 HTTP API directly.
3. Either Firebase Console → **Project settings → Service accounts → Generate
   new private key** and save the JSON on the MCP host, or use Google
   Application Default Credentials with `FIREBASE_PROJECT_ID` (no key file).
4. Deploy the composite indexes: `firebase deploy --only firestore:indexes
   --project <id>` (uses `firestore.indexes.json`). Queries fail until they
   are built.

You do **not** need Realtime Database, Storage, Auth, or any other Firebase
product for simp-mcp.

### 2. Install

```bash
bun install    # from the repository root
cd simp-mcp
```

Bun links `@brokeboiflex/simp`, `@anytech/simp-cli` and `@anytech/simp-server` as
workspace dependencies.
The standalone package is run from this monorepo; no manual SDK symlink is needed.

### 3. Configure

Copy `.env.example` to `.env` and fill in:

```bash
FIREBASE_SERVICE_ACCOUNT_PATH=/abs/path/to/service-account.json  # or FIREBASE_PROJECT_ID with ADC
SERVER_SECRET=$(openssl rand -hex 32)
```

The embedded phone API defaults to `HOST=127.0.0.1`, `PORT=3000`. Put it behind
an HTTPS/WSS reverse proxy for phones. Keep one gateway process per Firebase
database; socket and raw-audio ownership is process-local. Do not start both
reference hosts against the same devices.

Optional knobs:

- `FIRESTORE_DATABASE_ID` — use a non-default Firestore database.
- `DEFAULT_SIM_NUMBER` — default SIM slot when `send_sms` omits one (read the
  same way as the CLI).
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
simp-mcp ready (project=your-project-id)
```

The process speaks JSON-RPC over stdio. Connect an MCP client (Claude
Desktop, an IDE, your own agent) to it.

### Wrapper mode

To give an MCP client the tools for a gateway that already runs elsewhere (the
PostgreSQL `server/`, another simp-mcp, or your own host), set:

```bash
SIMP_MCP_GATEWAY_URL=https://gw.example/   # that gateway's API base URL
SERVER_SECRET=its-server-secret
```

No Firebase credentials, listener or webhook loop are started; the gateway
host does all of that. This deliberately is not `SIMP_URL`, the CLI's variable,
so a `SIMP_URL` exported in your shell never stops simp-mcp from hosting.

## Claude Desktop wiring

Add to `~/Library/Application Support/Claude/claude_desktop_config.json`
(macOS) or the equivalent on your OS:

```json
{
  "mcpServers": {
    "simp": {
      "command": "bun",
      "args": ["/absolute/path/to/simp-mcp/bin/simp-mcp.ts"],
      "env": {
        "FIREBASE_SERVICE_ACCOUNT_PATH": "/abs/path/to/service-account.json",
        "SERVER_SECRET": "the-same-secret-from-your-env"
      }
    }
  }
}
```

Restart Claude. The SIMP tools appear under the hammer icon.

## Tools exposed

Every tool is a `simp` command; `simp <command> --help` documents its fields.
The [CLI README](../cli/README.md#commands) has the full command ↔ tool ↔
route table.

| Tool | Maps to |
|---|---|
| `get_health` | `GET /health` |
| `create_enrollment` | One-use token with `sms`, `voice`, `notifications`, `signals`, `ui`, `screen`, `data` scopes |
| `device_capabilities` | Phone capabilities, grants, heartbeat, online state, and provider health |
| `set_device_scopes` | Grant/revoke `sms`, `voice`, `notifications`, `signals`, `ui`, `screen`, `data` (explicit Android local consent still required) |
| `voice_preflight`, `voice_configure`, `voice_dial`, `voice_answer`, `voice_hangup`, `voice_dtmf` | Queue that `voice.*` command (`POST /devices/:id/commands`) |
| `notifications_list`, `notifications_dismiss`, `notifications_action`, `notifications_configure` | Queue that `notifications.*` command (`POST /devices/:id/commands`) |
| `signals_status`, `signals_call_log`, `signals_sms_log` | Queue that `signals.*` command (`POST /devices/:id/commands`) |
| `ui_tree`, `ui_find`, `ui_tap`, `ui_type`, `ui_scroll`, `ui_gesture`, `ui_global`, `ui_wait`, `ui_screenshot`, `ui_service` | Queue that `ui.*` command (`POST /devices/:id/commands`, optional `waitMs` single-turn polling; completed `ui.screenshot` returns native MCP `ImageContent`) |
| `screen_start`, `screen_stop`, `screen_record` | Start/stop or record live H.264/H.265 display streams (`POST /devices/:id/commands` + `/devices/:id/screen/:sessionId`) |
| `contacts_list`, `contacts_upsert`, `contacts_delete` | Query or mutate device contacts (`POST /devices/:id/commands`, optional `waitMs`) |
| `clipboard_get`, `clipboard_set` | Read or set primary clipboard text (`POST /devices/:id/commands`, optional `waitMs`) |
| `files_list`, `files_stat`, `files_mkdir`, `files_delete`, `files_pull`, `files_push` | Inspect/mutate files or stream up to 512 MiB over `/devices/:id/streams/:streamId` with SHA-256 verification |
| `apps_list`, `apps_launch`, `apps_install`, `apps_uninstall` | List/launch apps or stream-install/uninstall APKs under `uid 2000` (`POST /devices/:id/commands` + `/devices/:id/streams/:streamId`) |
| `command_result` | Read durable execution result (`status`, `result`, `error`) |
| `device_events` | Read device events (`voice.*`, `notifications.*`, `signals.status`, `screen.session`) after a sequence, with optional `type` filter |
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
| `get_media` | `GET /devices/:id/media/:mediaId` (MMS attachment; `out` writes it to a file) |
| `create_webhook` | `POST /webhooks` (SMS `message.*` and device control `notifications.*`, `signals.status`, `voice.*`, `screen.session` events) |
| `list_webhooks` | `GET /webhooks` |
| `get_webhook` | `GET /webhooks/:id` |
| `update_webhook` | `PATCH /webhooks/:id` |
| `list_notifications` | `GET /webhooks/notifications` |
| `get_stats` | `GET /stats` |

Tool input schemas mirror the OpenAPI request bodies in
[`../spec/openapi.yaml`](../spec/openapi.yaml). The single `voice_command` tool
was split into one tool per command type, so each has typed parameters.

## Why Firestore

The promise of simp-mcp is "users only run one additional service":

- **Firestore** holds `devices`, `sms`, `sms_batches`,
  `webhook_subscriptions`, `webhook_notifications`. The schema matches
  `../sdk/js/schema.sql` 1:1, just with camelCase fields and one document
  per row.
- **FCM** is the same push channel the Android app already uses. The
  Firebase service account's `client_email` and `private_key` are
  forwarded to the SDK's `FcmClient` to mint the OAuth2 access tokens.

No Postgres. No Redis. No outbound queue service. If you can stand up a
Firebase project, you can run simp-mcp.

## Auth model

The MCP server itself owns the `SERVER_SECRET` and the service account —
it *is* the backend. Every tool call runs with full admin privilege from
the protocol's perspective. If you want per-device scoping inside an MCP
host, gate which tool calls are allowed at the host layer; the SDK's
`x-api-key` semantics aren't translated here because MCP doesn't have an
analogous per-request credential surface.

Point the Android app at this process's HTTPS reverse-proxy URL. Create an
enrollment with `create_enrollment`, passing that URL as `phoneUrl`; the phone
scans its `setupLink` as a QR code (or takes the link or token in its Settings)
and saves its returned device key. MCP tools return the link as text and draw no
QR code. This process serves the HTTP API, persistent command socket and raw
audio socket as well as MCP. The server secret stays on trusted hosts. See
[phone setup](../docs/phone-gateway.md).

## Storage internals

Collection layout:

```
devices/{deviceId}
sms_batches/{batchId}
sms/{smsId}
sms_media/{mediaId}                  # MMS attachment metadata
sms_media/{mediaId}/chunks/{n}       # its bytes, up to 512 KiB per document
webhook_subscriptions/{subscriptionId}
webhook_notifications/{notificationId}
simp_state/{transactionKey}
```

Field names match the spec (`fcmToken`, `smsBatchId`, etc.) so there's no
rename layer on read or write. Timestamps are stored as Firestore
`Timestamp` and exposed to the SDK as `Date`. The free-form `Sms.metadata`
and `WebhookNotification.payload` fields are stored as native Firestore
maps/objects — Firestore's schema-less nature fits those exactly.

The three stores (`device-store.ts`, `sms-store.ts`, `webhook-store.ts`)
are direct implementations of the `DeviceStore`, `SmsStore`, and
`WebhookStore` interfaces from `../sdk/js/src/abstractions.ts`. If you
need a different storage engine, the only file that has to change is
`firestore/index.ts`.

## What simp-mcp is NOT

- **Not a phone implementation.** Like every backend SDK, it can't send
  real SMS or receive real FCM. Pair it with the Android app in
  [`../android/`](../android/).
- **Not a hosted service.** It's a process you run.
- **Not multi-tenant.** One Firebase project, one server secret, one MCP
  host. Add a reverse-proxy layer if you need tenancy.
- **Single active gateway host.** Commands and events persist in Firestore;
  live control and media sockets belong to one process. Webhook delivery also
  runs in that process. Horizontal gateway coordination is a later phase.

## Development

```bash
bun dev          # --watch on the entry point
bun typecheck    # tsc --noEmit
bun test tests   # tool/CLI parity and config; Firestore tests need the emulator
```

The SDK is referenced via `workspace:*`, so any change in
`sdk/js/src/` is picked up on restart. Run `bun install` after pulling
SDK changes if `package.json` exports moved.

## License

Same as the parent repo.
# Agent operating guide

This repo contains five top-level folders:

- `android/` — the phone app (Java, Android). The only phone
  implementation; there is no reference and there won't be another.
- `web/` — a browser-based prototype of the Android app for fast
  UI/backend iteration. Not a phone implementation; can't send real
  SMS or receive real FCM. Code structure mirrors the Android app
  module-for-module so working bits can be ported across.
- `sdk/<language>/` — backend SDKs. Today: `sdk/bun/`. Adding
  `sdk/python/`, `sdk/go/`, … is expected.
- `sender-mcp/` — a standalone, Firebase-backed Sender backend packaged
  as a Model Context Protocol server. Uses Firestore for storage and
  FCM for messaging, so the only third-party service a user has to run
  is one Firebase project. Reuses `sdk/bun` as a local dependency;
  the Firestore adapter lives in `sender-mcp/src/firestore/`.
- `spec/` — the **authoritative source of truth** for the protocol
  (data model, HTTP, storage, auth, FCM, webhooks). OpenAPI 3.1 +
  markdown. Language-neutral.

If you change the protocol, you edit `spec/` first, then port the
change into every SDK. If you change an SDK, the contract in `spec/`
does not move.

## Quick commands

### Android (`android/`) (Windows)

- Dev debug: `.\gradlew.bat assembleDevDebug`
- Prod debug: `.\gradlew.bat assembleProdDebug`
- Unit tests: `.\gradlew.bat test`

### Web prototype (`web/`)

- Install: `cd web && bun install`
- Dev: `bun dev` (http://localhost:5173, proxies `/gateway/*` to
  `BACKEND_URL` or `http://localhost:3000`)
- Typecheck: `bunx tsc --noEmit`

### Bun SDK (`sdk/bun/`)

- Install: `cd sdk/bun && bun install`
- Run example server: `bun example/server.ts` (env: `DATABASE_URL`,
  `SERVER_SECRET`, `FIREBASE_PROJECT_ID`, `FIREBASE_CLIENT_EMAIL`,
  `FIREBASE_PRIVATE_KEY`)
- Typecheck: `bunx tsc --noEmit`
- Apply schema: `psql "$DATABASE_URL" -f schema.sql`

### sender-mcp (`sender-mcp/`) (Windows)

- Install: `cd sender-mcp && bun install`
- Run: `bun start` (env: `FIREBASE_SERVICE_ACCOUNT_PATH`,
  `SERVER_SECRET`)
- Typecheck: `bunx tsc --noEmit`
- Deploy Firestore composite indexes:
  `firebase deploy --only firestore:indexes --project <id>`
  (uses `sender-mcp/firestore.indexes.json`)

## Non-obvious repo facts (don't rediscover these)

- **The contract lives in `spec/`, not in `sdk/bun/src/`.** The
  TypeScript files `src/domain.ts` and `src/abstractions.ts` are
  derived from `spec/data-model.md` and `spec/storage-contract.md`.
  Do not edit one without the other.
- **API base path**: the example server mounts at the root; pick your
  own prefix when embedding. The Android app stores the full base URL
  in SharedPreferences (`SHARED_PREFS_API_BASE_URL_KEY`) and the user
  sets it from the in-app **Settings** screen — there is no build-time
  URL constant anymore. Default on first run is
  `http://10.0.2.2:3000/api/v1/sender/` (emulator → host loopback).
- **SDK core has no storage coupling.** `sdk/bun/src/` doesn't import
  Drizzle. The Drizzle adapter lives at `sdk/bun/adapters/drizzle/`
  and is loaded only via the `'anytech-sender/adapters/drizzle'`
  subpath. A consumer who imports only from `'anytech-sender'` never
  pulls in Drizzle — it's tree-shaken out. `drizzle-orm` and
  `postgres` are `peerDependencies` with `optional: true` so they
  only install when the adapter is actually used. To swap storage,
  add another `adapters/<name>/` folder and a subpath export.
  (`sender-mcp/` takes a different route — its Firestore adapter is
  a sibling implementation that lives inside `sender-mcp/` rather
  than under `sdk/bun/`, and it uses `firebase-admin` as a regular
  dependency.)
- **Auth**: `x-server-secret` (or `Authorization: Bearer <secret>`)
  for service-to-service; `x-api-key` per device for phone-app calls.
  SDK enforces both via `requireDeviceAccess()`. Full model in
  `spec/auth.md`. (The `sender-mcp/` host is itself the server, so it
  doesn't translate these — every MCP tool runs with admin scope; gate
  per-device access at the host layer if you need it.)
- **sender-mcp / sdk/bun coupling**: `sender-mcp` declares
  `anytech-sender` as a workspace dependency. After editing files
  under `sdk/bun/`, re-run `bun install` from the repo root if
  `sdk/bun/package.json`'s `exports` map changed.
- **Server → phone**: FCM **data** messages with key `smsData`
  containing a JSON string. The payload shape is in `spec/fcm.md`;
  the SDK ships the contract; the Android app parses it.
- **Device API key**: returned **once** at registration; stored as a
  SHA-256 hash. The Android app stores it in SharedPreferences.
- **Webhook delivery**: background loop with exponential backoff
  (30 s → 6 h, max 6 attempts). HMAC-SHA256 signed payloads in
  `X-Anytech-Signature`. Full event spec in `spec/webhooks.md`.
  Both `sdk/bun/example/server.ts` and `sender-mcp/bin/sender-mcp.ts`
  start this loop on boot.

## End-to-end flows (source of truth)

### Device registration

1. Android registers via `POST /devices` with device info + `fcmToken`.
2. SDK persists it; generates `api_key_hash`; returns the plain
   `apiKey` once.
3. Sending requires `device.enabled === true` AND a valid
   `device.fcmToken`.

Relevant files:

- Spec: `spec/data-model.md` (Device), `spec/openapi.yaml` (the
  route), `spec/auth.md` (key format)
- SDK: `sdk/bun/src/devices.ts`, `sdk/bun/src/auth.ts`
- Adapter: `sdk/bun/adapters/drizzle/stores.ts`
- Android: `android/app/src/main/java/com/vernu/sms/activities/MainActivity.java`,
  `android/app/src/main/java/com/vernu/sms/services/FCMService.java`

### Send SMS (server → phone)

1. Caller hits `POST /devices/:id/send-sms` with
   `{ recipients, message, simNumber? }`.
2. SDK creates an `sms_batches` row + one `sms` row per recipient.
3. SDK sends an FCM data message with the `smsData` JSON payload to
   the device's `fcm_token`.
4. Android (`FCMService`) parses `smsData`, sends via `SMSHelper` on
   the requested SIM, reports status back.
5. Phone calls `PATCH /devices/:id/sms-status` → SDK updates
   `sms.status` and rolls up `sms_batches.status`.

Relevant files:

- Spec: `spec/fcm.md`, `spec/data-model.md`, `spec/openapi.yaml`
- SDK: `sdk/bun/src/sms.ts`, `sdk/bun/src/fcm.ts`
- Adapter: `sdk/bun/adapters/drizzle/stores.ts`
- Android: `android/app/src/main/java/com/vernu/sms/services/FCMService.java`,
  `android/app/src/main/java/com/vernu/sms/helpers/SMSHelper.java`,
  `android/app/src/main/java/com/vernu/sms/receivers/SMSStatusReceiver.java`

### Receive SMS (phone → server)

1. `SMSBroadcastReceiver` catches inbound SMS and enqueues
   `SMSReceivedWorker`.
2. Worker calls `POST /devices/:id/receive-sms`.
3. SDK inserts an `sms` row with `type = 'RECEIVED'` and enqueues
   `message.received` webhook notifications.
4. The webhook delivery loop posts to subscriber URLs.

Relevant files:

- Spec: `spec/webhooks.md`, `spec/openapi.yaml`
- SDK: `sdk/bun/src/sms.ts`, `sdk/bun/src/webhooks.ts`
- Adapter: `sdk/bun/adapters/drizzle/stores.ts`
- Android: `android/app/src/main/java/com/vernu/sms/receivers/SMSBroadcastReceiver.java`,
  `android/app/src/main/java/com/vernu/sms/workers/SMSReceivedWorker.java`

## Code conventions

- Do not edit generated artifacts: `android/.gradle/`,
  `android/**/build/`, `sdk/bun/node_modules/`.
- Don't add storage coupling to `sdk/bun/src/`. The core exposes
  pure async functions over the store interfaces; adapters are
  siblings.
- When the protocol changes: update `spec/` first, then port to each
  SDK. The reverse is forbidden.
- Keep diffs tight: avoid drive-by refactors outside the requested
  change.

## Debugging shortcuts

- 404 from every API call: the Android app is talking to the wrong
  host. Open the in-app **Settings** screen and check the base URL.
- Send succeeds but phone does nothing: verify `Device.enabled`,
  `Device.fcmToken`, and Firebase env vars in `sdk/bun/.env`.
- Status never updates: check Android `SMSStatusReceiver` +
  WorkManager (`SMSStatusUpdateWorker`), and that `apiKey` is stored
  in SharedPreferences.
- Received SMS not arriving: ensure Receive SMS is enabled in-app
  and permissions are granted.
- Webhooks not firing: confirm `sender.startWebhookDelivery()` is
  called on boot (the example server does this).
- Implementing a new SDK language: read `spec/`, not the Bun SDK's
  TypeScript. Port `spec/data-model.md` and
  `spec/storage-contract.md` to your language's idioms.

## Adding a new language SDK

1. Read [`spec/README.md`](./spec/README.md) for the recommended
   reading order.
2. Create `sdk/<language>/` as a sibling of `sdk/bun/`.
3. Express `DeviceStore`, `SmsStore`, `WebhookStore` in your
   language's idioms.
4. Translate `sdk/bun/schema.sql` to your database dialect, or
   design your own.
5. Add a `README.md` and a line to the root repo layout block.

# Agent operating guide

SIMP implements roadmap Phases 0–6 plus a bundled Wireless-ADB `uid 2000`
privileged broker (`:privileged`). Phases 0–6 and the bundled single-APK
Wireless-ADB `uid 2000` broker passed full live acceptance on one single-SIM
Android 14 phone (`Xiaomi 23129RN51X`, SDK `0.4.0`, CLI/MCP `0.3.0`, Android
`1.3.0` / `versionCode 4`, including hands-free `adb reboot` and
`MY_PACKAGE_REPLACED` `SimpBrokerMain` auto-start without external Shizuku,
Phase 2 `notifications`/`signals` + FCM wake, Phase 3 `ui`, Phase 4 `screen`,
Phase 5 `data`, 66-tool `simp-mcp` stdio, and live `sdk/js`, `sdk/python`, and
`sdk/go` wire/handset interop; dual-active-SIM and other Android/OEM images
remain unverified, and Protobuf/gRPC remains deferred per
`spec/evaluations/protobuf.md`). See `docs/phone-gateway.md` for setup and
`docs/validation.md` for the tested boundary.

**Scope:** this repo builds branded, feature-selected phone apps
(`tools/make-apk.sh --brand <b> --features sms,voice,notifications,signals,ui,screen,data [--release]`),
the protocol in `spec/`, and SDKs. It is not a hosted service. `server/` and
`simp-mcp/` are reference hosts for testing and embedding; deploying or operating
a backend is the integrator's job and never a roadmap step here. Next work is
on-device capability, protocol and build tooling.

Key folders:

- `android/` — the phone app (Java/Kotlin, Android). The only phone
  implementation. Modules: `app`, `core`, `providers/sms`, `providers/voice`,
  `providers/notifications`, `providers/signals`, `providers/ui`,
  `providers/screen`, `providers/data`, and the `privileged` `uid 2000` broker
  (bundled Wireless-ADB pairing/auto-start with external Shizuku fallback).
- `sdk/<language>/` — backend & client SDKs derived from `spec/`:
  `sdk/js/` (`@brokeboiflex/simp`), `sdk/python/` (`simp-sdk`), and
  `sdk/go/` (`github.com/brokeboiflex/simp/sdk/go`).
- `simp-mcp/` — a standalone, Firebase-backed Sender backend packaged
  as a Model Context Protocol server. Uses Firestore for storage and
  FCM for messaging, so the only third-party service a user has to run
  is one Firebase project. Reuses `sdk/js` as a local dependency;
  the Firestore adapter lives in `simp-mcp/src/firestore/`. Its MCP
  tools are the `cli/` commands; `SIMP_MCP_GATEWAY_URL` makes it a pure
  wrapper of an existing gateway.
- `cli/` — `simp`, the admin CLI over the HTTP API in `spec/openapi.yaml`.
  `cli/src/commands.ts` is the one command table: the CLI parses argv into
  it and `simp-mcp` registers every entry as a tool. Add a capability
  there, never as a hand-written MCP tool.
- `server/` — reference REST/WebSocket/FCM control plane on PostgreSQL, for
  testing and embedding; not a hosted service. It only serves the SDK gateway
  (`sdk/js/src/gateway/`) through the SDK's `Bun.serve` host.
- `tools/` — APK branding/features wrapper and read-only ADB preflight.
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

### JS SDK (`sdk/js/`)

- Install: `cd sdk/js && bun install`
- Run example server: `bun example/server.ts` (env: `DATABASE_URL`,
  `SERVER_SECRET`, `FIREBASE_PROJECT_ID`, `FIREBASE_CLIENT_EMAIL`,
  `FIREBASE_PRIVATE_KEY`)
- Typecheck: `bunx tsc --noEmit`
- Apply schema: `psql "$DATABASE_URL" -f schema.sql`

### Python SDK (`sdk/python/`)

- Install & sync: `cd sdk/python && uv sync --all-extras`
- Typecheck: `cd sdk/python && uv run pyright`
- Test: `cd sdk/python && uv run pytest` (set `SIMP_TEST_DATABASE_URL` to also run live PostgreSQL adapter tests)

### Go SDK (`sdk/go/`)

- Vet: `cd sdk/go && go vet ./...`
- Test: `cd sdk/go && go test -race ./...` (set `SIMP_TEST_DATABASE_URL` to also run live PostgreSQL adapter tests)

### CLI (`cli/`)

- Run: `bun cli/bin/simp.ts --help` (env: `SIMP_URL`, `SERVER_SECRET`,
  optional `DEFAULT_SIM_NUMBER`)
- Test: `bun test cli/tests` (PGlite reference host, real HTTP)
- Typecheck: `cd cli && bunx tsc --noEmit`

### simp-mcp (`simp-mcp/`) (Windows)

- Install: `cd simp-mcp && bun install`
- Run: `bun start` (env: `SERVER_SECRET` plus `FIREBASE_SERVICE_ACCOUNT_PATH`,
  or `FIREBASE_PROJECT_ID` with Application Default Credentials)
- Typecheck: `bunx tsc --noEmit`
- Deploy Firestore composite indexes:
  `firebase deploy --only firestore:indexes --project <id>`
  (uses `simp-mcp/firestore.indexes.json`)

## Non-obvious repo facts (don't rediscover these)

- **The contract lives in `spec/`, not in `sdk/js/src/`.** The
  TypeScript files `src/domain.ts` and `src/abstractions.ts` are
  derived from `spec/data-model.md` and `spec/storage-contract.md`.
  Do not edit one without the other.
- **API base path**: the example server mounts at the root; pick your
  own prefix when embedding. The Android app stores the full base URL
  in SharedPreferences (`SHARED_PREFS_API_BASE_URL_KEY`) and the user
  sets it from the in-app **Settings** screen. Branding supplies the initial
  default; an existing saved URL takes precedence. Default on first run is
  `http://10.0.2.2:3000/api/v1/sender/` (emulator → host loopback).
- **The gateway is framework-neutral.** `sdk/js/src/gateway/` speaks Fetch
  `Request`/`Response` and a minimal `SocketPeer`; `sdk/js/src/hosts/` holds the
  only framework code (`bun`, `node`). Never import Bun, Node HTTP, `ws` or a
  web framework into `src/` outside `hosts/`. Relative imports use `.js`
  extensions so `bun run build` emits Node-loadable ESM; publish from `sdk/js/`
  with `npm publish` (it builds first).
- **SDK core has no storage coupling.** `sdk/js/src/` doesn't import
  Drizzle. The Drizzle adapter lives at `sdk/js/adapters/drizzle/`
  and is loaded only via the `'@brokeboiflex/simp/adapters/drizzle'`
  subpath. A consumer who imports only from `'@brokeboiflex/simp'` never
  pulls in Drizzle — it's tree-shaken out. `drizzle-orm` and
  `postgres` are `peerDependencies` with `optional: true` so they
  only install when the adapter is actually used. To swap storage,
  add another `adapters/<name>/` folder and a subpath export.
  (`simp-mcp/` takes a different route — its Firestore adapter is
  a sibling implementation that lives inside `simp-mcp/` rather
  than under `sdk/js/`, and it uses `firebase-admin` as a regular
  dependency.)
- **Auth**: `x-server-secret` (or `Authorization: Bearer <secret>`)
  for service-to-service; `x-api-key` per device for phone-app calls.
  SDK enforces both via `requireDeviceAccess()`. Full model in
  `spec/auth.md`. (The `simp-mcp/` host is itself the server, so it
  doesn't translate these — every MCP tool runs with admin scope; gate
  per-device access at the host layer if you need it.)
- **simp-mcp / sdk/js coupling**: `simp-mcp` declares
  `@brokeboiflex/simp` and `@anytech/simp-cli` as workspace dependencies. After editing files
  under `sdk/js/`, re-run `bun install` from the repo root if
  `sdk/js/package.json`'s `exports` map changed.
- **Server → phone**: signed durable commands over WebSocket or REST; FCM
  `{simpWake:"1"}` wakes a disconnected phone. `smsData` remains supported for
  legacy SDK hosts. Contract: `spec/core/transport.md`, `spec/fcm.md`.
- **Device API key**: returned **once** at registration; stored as a
  SHA-256 hash. The Android app stores it in SharedPreferences. An admin
  disable revokes it (`spec/auth.md#revocation`); the phone pausing itself
  keeps it.
- **Webhook delivery**: background loop with exponential backoff
  (30 s → 6 h, max 6 attempts). HMAC-SHA256 signed payloads in
  `X-Anytech-Signature`. Full event spec in `spec/webhooks.md`.
  `sdk/js/example/server.ts`, `server/src/main.ts` and a hosting
  `simp-mcp/bin/simp-mcp.ts` start this loop on boot.

## End-to-end flows (source of truth)

### Device registration

1. Admin creates a one-use enrollment token; Android registers via
   `POST /devices` with device info + `fcmToken`, using `x-enrollment-token`.
2. SDK persists it; generates `api_key_hash`; returns the plain
   `apiKey` once.
3. Sending requires `device.enabled === true` AND a valid
   `device.fcmToken`.

Relevant files:

- Spec: `spec/data-model.md` (Device), `spec/openapi.yaml` (the
  route), `spec/auth.md` (key format)
- SDK: `sdk/js/src/devices.ts`, `sdk/js/src/auth.ts`
- Adapter: `sdk/js/adapters/drizzle/stores.ts`
- Android: `android/app/src/main/java/com/anytech/simp/activities/MainActivity.java`,
  `android/app/src/main/java/com/anytech/simp/services/FCMService.java`

### Send SMS (server → phone)

1. Caller hits `POST /devices/:id/send-sms` with
   `{ recipients, message, simNumber? }`.
2. SDK creates an `sms_batches` row + one `sms` row per recipient.
3. Reference gateway queues signed `sms.send` commands and sends FCM wake
   when the socket is absent. Bare `createSender` retains legacy FCM delivery.
4. Android `GatewayRuntime` journals dispatch before `SmsProvider` calls
   `SMSHelper` on the requested SIM and reports status back.
5. Phone calls `PATCH /devices/:id/sms-status` → SDK updates
   `sms.status` and rolls up `sms_batches.status`.

Relevant files:

- Spec: `spec/fcm.md`, `spec/data-model.md`, `spec/openapi.yaml`
- SDK: `sdk/js/src/sms.ts`, `sdk/js/src/fcm.ts`
- Adapter: `sdk/js/adapters/drizzle/stores.ts`
- Android: `android/app/src/main/java/com/anytech/simp/services/FCMService.java`,
  `android/providers/sms/src/main/java/com/anytech/simp/helpers/SMSHelper.java`,
  `android/providers/sms/src/main/java/com/anytech/simp/receivers/SMSStatusReceiver.java`

### Receive SMS (phone → server)

1. `SMSBroadcastReceiver` catches inbound SMS and enqueues
   `SMSReceivedWorker`.
2. Worker calls `POST /devices/:id/receive-sms`.
3. SDK inserts an `sms` row with `type = 'RECEIVED'` and enqueues
   `message.received` webhook notifications.
4. The webhook delivery loop posts to subscriber URLs.

Relevant files:

- Spec: `spec/webhooks.md`, `spec/openapi.yaml`
- SDK: `sdk/js/src/sms.ts`, `sdk/js/src/webhooks.ts`
- Adapter: `sdk/js/adapters/drizzle/stores.ts`
- Android: `android/providers/sms/src/main/java/com/anytech/simp/receivers/SMSBroadcastReceiver.java`,
  `android/providers/sms/src/main/java/com/anytech/simp/workers/SMSReceivedWorker.java`

## Code conventions

- Do not edit generated artifacts: `android/.gradle/`,
  `android/**/build/`, `sdk/js/node_modules/`.
- Don't add storage coupling to `sdk/js/src/`. The core exposes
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
  `Device.fcmToken`, and Firebase env vars in the selected host env file. Inspect capabilities
  and command results before assuming carrier delivery.
- Status never updates: check Android `SMSStatusReceiver` +
  WorkManager (`SMSStatusUpdateWorker`), and that `apiKey` is stored
  in SharedPreferences.
- Received SMS not arriving: ensure Receive SMS is enabled in-app
  and permissions are granted.
- Webhooks not firing: confirm `sender.startWebhookDelivery()` is
  called on boot (the example server does this).
- Implementing a new SDK language: read `spec/`, not the JS SDK's
  TypeScript. Port `spec/data-model.md` and
  `spec/storage-contract.md` to your language's idioms.

## Adding a new language SDK

1. Read [`spec/README.md`](./spec/README.md) for the recommended
   reading order.
2. Create `sdk/<language>/` as a sibling of `sdk/js/`.
3. Express `DeviceStore`, `SmsStore`, `WebhookStore` in your
   language's idioms.
4. Translate `sdk/js/schema.sql` to your database dialect, or
   design your own.
5. Add a `README.md` and a line to the root repo layout block.

## Voice and build verification

- Read `spec/modules/voice/README.md` before changing the call lifecycle.
- Voice permission is both a server scope and explicit local consent. Do not
  silently grant the default dialer role, Shizuku access, or place test calls.
- Run `tools/check-device.sh` for read-only preflight. Android 11+ and exposed
  RX/TX routes do not prove usable call audio on that vendor image.
- Use JDK 17, SDK 36 and build-tools 36.0.0 (on macOS hosts with newer default
  JDKs, set `JAVA_HOME=/opt/homebrew/opt/openjdk@17` for Gradle;
  `firebase-tools`' Firestore emulator requires JDK 21+). `tools/make-apk.sh`
  validates a brand and Firebase package IDs; `-PsimpFeatures` (any non-empty,
  duplicate-free subset of `sms,voice,notifications,signals,ui,screen,data`;
  default all seven) controls compiled Gradle providers and manifest permissions.
- Android checks: `./gradlew :app:assembleDevDebug :app:testDevDebugUnitTest
  :core:testDebugUnitTest :privileged:testDebugUnitTest
  :providers:sms:testDebugUnitTest :providers:voice:testDebugUnitTest
  :providers:notifications:testDebugUnitTest :providers:signals:testDebugUnitTest
  :providers:ui:testDebugUnitTest :providers:screen:testDebugUnitTest
  :providers:data:testDebugUnitTest`.
  Root checks: `bun run typecheck`, `bun test`.
- Real SMS/call/Phase 2 handset acceptance is separate from unit tests, manifest
  checks and APK compilation. Never label a phone supported solely from a static
  preflight.

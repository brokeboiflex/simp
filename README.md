# Anytech Sender

A generic Android SMS gateway. A phone registers with a backend, the
backend dispatches SMS commands over Firebase Cloud Messaging, the
phone sends via its SIM(s) and reports results back.

```
┌──────────┐    FCM data message    ┌──────────────┐
│  Backend │ ─────────────────────► │ Android app  │
│   SDK    │ ◄─────── REST ──────── │  (Sender)    │
└──────────┘                        └──────┬───────┘
                                          │ SIM(s)
                                          ▼
                                    Mobile network
```

## The protocol comes first

> **Everything in this repo implements
> [`./spec/`](./spec/README.md).** If you are writing a new client, a
> new language SDK, or reviewing a change to the contract, start there.

The `spec/` directory is the single source of truth:

- [`spec/openapi.yaml`](./spec/openapi.yaml) — the HTTP API
- [`spec/data-model.md`](./spec/data-model.md) — domain types
- [`spec/storage-contract.md`](./spec/storage-contract.md) — the
  storage interfaces a backend SDK must implement
- [`spec/auth.md`](./spec/auth.md) — `x-server-secret` and `x-api-key`
- [`spec/fcm.md`](./spec/fcm.md) — server → phone FCM payload
- [`spec/webhooks.md`](./spec/webhooks.md) — event fan-out

The Bun SDK's `src/domain.ts` and `src/abstractions.ts` are TypeScript
expressions of the spec; the spec is authoritative. If the two
disagree, fix the SDK to match the spec.

## Repo layout

```
anytech-sender/
├── android/                THE phone app (Java, branded "Sender")
├── web/                    Web prototype (Bun + TypeScript). Dev tool — not a phone implementation.
├── sdk/
│   └── bun/                THE Bun/TypeScript backend SDK
│       └── adapters/
│           └── drizzle/    The Drizzle + Postgres storage adapter
├── sender-mcp/             Standalone backend packaged as a Model Context Protocol server. Firebase (Firestore + FCM) only.
└── spec/                   The protocol specification (source of truth)
```

Two kinds of folder, deliberately:

- **`android/`** is the only phone implementation. There is no
  reference and there will not be another.
- **`sdk/<language>/`** holds backend SDKs. Today: `sdk/bun/`. Adding
  a Python, Go, or Rust backend means creating another folder and
  expressing the `spec/` contract in that language's idioms.
- **`web/`** is a fast-iteration preview that mirrors the Android app
  for UI/backend work. It is **not** a phone implementation — it
  can't send real SMS or receive real FCM. Use it to sketch flows,
  then port the working bits to `android/`.

## What's in each folder

### `android/` — the phone app

Java, single-module Gradle project. Two flavors exist only to keep
`google-services.json` and `applicationId` separate so dev and prod
builds can coexist on a single device:

| Flavor | App label | applicationId |
|---|---|---|
| `dev` | "Sender (Dev)" | `com.vernu.sms.dev` |
| `prod` | "Sender" | `com.vernu.sms` |

**The API base URL is NOT baked in at build time.** The user enters it
in-app from the **Settings** screen (gear icon, top-right of the main
view) and it's stored in SharedPreferences. The default the app uses
the very first time you open it is
`http://10.0.2.2:3000/api/v1/sender/`, which is the Android emulator's
loopback to the host machine — change it to point at whatever backend
you actually run.

Build (Windows):

```bash
cd android
.\gradlew.bat assembleDevDebug
.\gradlew.bat assembleProdDebug
.\gradlew.bat test
```

Firebase config (`google-services.json`) is gitignored. Drop yours into
`app/src/dev/`, `app/src/prod/`, or `app/`.

Critical files:

- FCM receive + send: `app/src/main/java/com/vernu/sms/services/FCMService.java`
- Retrofit interface: `app/src/main/java/com/vernu/sms/services/GatewayApiService.java`
- API base URL resolution: `app/src/main/java/com/vernu/sms/ApiManager.java`
- Settings UI: `app/src/main/java/com/vernu/sms/activities/SettingsActivity.java`
- Status callbacks: `app/src/main/java/com/vernu/sms/receivers/SMSStatusReceiver.java`
- Inbound SMS: `app/src/main/java/com/vernu/sms/receivers/SMSBroadcastReceiver.java`

The Android app does **not** talk to anything in this repo directly.
You point it (via the Settings screen) at whatever backend SDK you
run.

### `web/` — the browser prototype

A Bun + TypeScript SPA that mirrors the Android app's UI and talks to
the same backend endpoints. Used for fast UI/backend iteration. The
prototype is layout-focused: Android-only behavior (real FCM, real SMS
via SIM, foreground services, broadcast receivers) is intentionally
absent — the Android app is the only place that runs those code paths.
See [`web/README.md`](./web/README.md).

```bash
cd web
bun install
bun dev          # http://localhost:5173
```

### `sdk/bun/` — the Bun SDK

Library + Drizzle/Postgres adapter + example server. See
[`sdk/bun/README.md`](./sdk/bun/README.md).

```bash
cd sdk/bun
bun install
psql "$DATABASE_URL" -f schema.sql
bun example/server.ts
```

### `sender-mcp/` — the MCP server

A pre-wired, self-contained Sender backend exposed to AI agents via the
[Model Context Protocol](https://modelcontextprotocol.io). Storage and
messaging both live in Firebase, so the only third-party service you need
is one Firebase project. See [`sender-mcp/README.md`](./sender-mcp/README.md).

```bash
cd sender-mcp
bun install
cp .env.example .env   # then fill in FIREBASE_SERVICE_ACCOUNT_PATH and SERVER_SECRET
firebase deploy --only firestore:indexes --project <your-project>
bun start
```

### `spec/` — the protocol

The HTTP, data, storage, auth, FCM, and webhook contract. Language-
neutral, machine-readable (OpenAPI 3.1), and authoritative. See
[`spec/README.md`](./spec/README.md).

## Use it

1. Pick a backend SDK. Today: `sdk/bun/`. Tomorrow: `sdk/python/`,
   `sdk/go/`, … (any language whose community wants to maintain one).
   Or use the pre-wired [`sender-mcp/`](./sender-mcp/) if you want a
   Firebase-backed MCP server out of the box.
2. Read [`spec/`](./spec/README.md) so you know what your backend
   promises.
3. Apply the schema (e.g. `sdk/bun/schema.sql` for Postgres) to your
   database, or write a new adapter for your engine.
4. Configure env: `DATABASE_URL`, `SERVER_SECRET`, `FIREBASE_PROJECT_ID`,
   `FIREBASE_CLIENT_EMAIL`, `FIREBASE_PRIVATE_KEY`.
5. Run the example server (or wire the SDK into your own HTTP
   framework).
6. Build the Android app and install on a phone.
7. Open the app, tap the gear icon, enter your backend's base URL
   (e.g. `http://10.0.2.2:3000/api/v1/sender/` for the emulator or
   `https://your.host/api/v1/sender/` for production).
8. Register the device from the main screen (paste an API key or scan
   the QR your backend produced) — this calls `POST /devices`.
9. Send SMS: `POST /devices/:id/send-sms` with
   `{ recipients, message, simNumber? }` from your backend. The phone
   receives the FCM data message, sends via the chosen SIM, and reports
   status back.

## Adding another backend SDK

1. Read [`spec/`](./spec/README.md) — particularly
   [`data-model.md`](./spec/data-model.md) and
   [`storage-contract.md`](./spec/storage-contract.md). Do not read
   the Bun SDK's `src/domain.ts` or `src/abstractions.ts`; those are
   the Bun-specific expression, not the protocol.
2. Create `sdk/<language>/` as a sibling of `sdk/bun/`.
3. Express the three `*Store` interfaces in your language's idioms.
4. Translate `sdk/bun/schema.sql` to your database dialect, or use the
   Drizzle schema as a starting point.
5. Document in the SDK folder's `README.md` and add a line to this
   file's repo-layout block.

The Android app talks to whichever SDK you point it at. It doesn't
care which language the backend runs in.

## History

Forked from [textbee.dev](https://textbee.dev), rebranded as **Sender**.
The original textbee NestJS/MongoDB and an earlier Express/Drizzle
rewrite were removed; the protocol now lives in [`./spec/`](./spec/)
and the Bun SDK's `src/{domain,abstractions}.ts` is a derived
TypeScript expression of that spec.

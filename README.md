# SIMP

**SIMP** (**S**hizuku-**I**ntegrated **M**obile **P**roxy) turns Android phones you own into self-hosted, programmable gateways for **SMS & MMS, SIM-to-VoIP & raw-PCM voice calls, notifications, device signals, UI automation, live H.264/H.265 screen streaming, and file/app/data management** — with **no root required**.

Privileged capabilities (`voice`, `screen`, outgoing SMS rate-limit unsealing, background clipboard, silent APK install/uninstall, sleeping-screen wake) run through SIMP's **bundled single-APK Wireless-ADB `uid 2000` broker** (paired once on-device via a 6-digit code, with hands-free Wi-Fi auto-start across reboots and app updates, plus external [Shizuku](https://github.com/RikkaApps/Shizuku) v13+ fallback). Every module requires both an explicit server scope grant and local on-device user consent.

> **Scope:** This repository ships the **language-neutral protocol** ([`spec/`](spec/README.md)), **branded feature-selectable Android APK builder** (`tools/make-apk.sh`), **backend & client SDKs** in TypeScript/JS, Python, and Go, **admin CLI** (`cli/`), and **PostgreSQL / Firebase-MCP reference hosts** (`server/`, `simp-mcp/`). It is not a hosted SaaS — you run your own gateway and own your credentials and devices.

---

## Documentation Directory

Everything is versioned inside this repository — no external wiki required:

| Area | Document | What it covers |
| --- | --- | --- |
| **Setup & Operations** | **[Phone Gateway Setup & Operations](docs/phone-gateway.md)** | **Start here for real hardware:** per-module requirements, Postgres/Firestore startup, APK branding & signing, 4-step Wireless-ADB pairing, hands-free reboot survival, SIP & raw voice, troubleshooting |
| | [Validation & Hardware Evidence](docs/validation.md) | Live handset acceptance results (`Xiaomi 23129RN51X`, Android 14), automated test boundaries, and unverified OEM/dual-SIM caveats |
| | [Architecture & Roadmap](docs/roadmap.md) | Design principles, privilege model, transport model, and completed Phase 0–6 breakdown |
| | [Security Policy](SECURITY.md) | Trust boundaries, credential separation, self-protection guards, and vulnerability reporting |
| **SDKs, CLI & Hosts** | [JavaScript / TypeScript SDK (`@brokeboiflex/simp`)](sdk/js/README.md) | Storage-neutral core, Fetch/WS gateway, `serveBun` & Node/Express hosts, Drizzle/Postgres adapter, `@brokeboiflex/simp/screen` codec |
| | [Python SDK (`simp-sdk`)](sdk/python/README.md) | Python 3.11+ core, ASGI 3.0 gateway (Uvicorn/FastAPI), async `psycopg` Postgres adapter, `simp.screen` codec, `AsyncSimpClient` & `SimpClient` |
| | [Go SDK (`github.com/brokeboiflex/simp/sdk/go`)](sdk/go/README.md) | Pure-stdlib core, `net/http` gateway, `pgx/v5` Postgres adapter, `sdk/go/screen` codec, typed Go `client` |
| | [Admin CLI (`simp`)](cli/README.md) | All 67 admin & capability commands over HTTP (`cli/src/commands.ts`) |
| | [MCP Server & Firestore Host (`simp-mcp`)](simp-mcp/README.md) | Standalone Firebase (Firestore + FCM) gateway exposing all 67 CLI commands as stdio MCP tools, or wrapping an existing gateway via `SIMP_MCP_GATEWAY_URL` |
| | [Flexisip SIP Proxy Guide](server/flexisip/README.md) | Digest-authenticated SIP/TLS + SRTP proxy setup for cellular call bridging |
| **Protocol Spec (`spec/`)** | [Spec Reading Guide](spec/README.md) · [OpenAPI 3.1 (`openapi.yaml`)](spec/openapi.yaml) | Authoritative HTTP routes, schemas, status rules, and language-SDK porting order |
| | [Control & Stream Transport](spec/core/transport.md) · [Auth](spec/auth.md) | Signed durable commands, WebSocket/HTTP fallback, binary `/streams/` pipe, enrollment tokens, `sk_` key hashing & revocation |
| | [Data Model](spec/data-model.md) · [Storage Contract](spec/storage-contract.md) | Domain entities (`Device`, `Sms`, `SmsBatch`, `Webhook*`) and transactional `Stores` / `StateStore` interfaces |
| | [Webhooks](spec/webhooks.md) · [FCM Wake](spec/fcm.md) · [Protobuf Evaluation](spec/evaluations/protobuf.md) | HMAC-SHA256 `X-Anytech-Signature` webhook delivery, `{simpWake:"1"}` FCM wake, and why gRPC/Protobuf is deferred |
| **Module Specs** | [`sms`](spec/modules/sms/README.md) · [`voice`](spec/modules/voice/README.md) · [`notifications`](spec/modules/notifications/README.md) · [`signals`](spec/modules/signals/README.md) · [`ui`](spec/modules/ui/README.md) · [`screen`](spec/modules/screen/README.md) · [`data`](spec/modules/data/README.md) | Exact command parameters, result payloads, device events, limits, and error codes for every capability scope |

---

## Capability Modules

Compile all seven modules into your APK or trim to any non-empty subset with `tools/make-apk.sh --features …` so unused code and Android manifest permissions are stripped at build time:

| Scope | Min Android | Device Requirement | Capabilities | Spec |
| --- | --- | --- | --- | --- |
| **`sms`** | Android 7+ (API 24) | SIM + runtime SMS permissions (`WRITE_SECURE_SETTINGS` / `uid 2000` optional for Unseal) | Outbound SMS & multi-attachment MMS (up to 20 items / 5 MiB), bulk SMS, SIM slot selection, carrier sent/delivered/failed tracking, inbound SMS & MMS forwarding, on-device & remote 30-SMS rate-limit unsealing (`sms.unseal`) | [`spec/modules/sms`](spec/modules/sms/README.md) |
| **`voice`** | Android 11+ (API 30) | Default Phone role + `uid 2000` broker + compatible OEM call-audio HAL | Outbound/inbound cellular calls bridged to **SIP/TLS + SRTP** (G.722 / G.711) or **raw 16 kHz PCM over WebSocket** (`/devices/{id}/audio/{callId}`), DTMF, hangup, preflight | [`spec/modules/voice`](spec/modules/voice/README.md) |
| **`notifications`** | Android 7+ (API 24) | Android Notification Access | Real-time `notifications.posted` / `notifications.removed` mirroring, package allow/deny filters, active list, dismiss, button actions & inline replies | [`spec/modules/notifications`](spec/modules/notifications/README.md) |
| **`signals`** | Android 7+ (API 24) | Runtime phone / call-log / SMS permissions (per query) | Battery, charging, Wi-Fi/cellular connectivity, SIM & radio snapshots + transition events (`signals.status`), cursor-paginated call log & SMS inbox/sent history | [`spec/modules/signals`](spec/modules/signals/README.md) |
| **`ui`** | Android 7+ (`ui.screenshot`: 11+) | Android Accessibility Service (`uid 2000` optional for `wake` & `ui.service` stealth toggle) | Reboot-safe window hierarchy (`compact`, `text`, `json`) with z-order occlusion & password redaction, selectors, taps, Unicode typing, scrolling, multi-stroke gestures, waits, WebP/JPEG screenshots | [`spec/modules/ui`](spec/modules/ui/README.md) |
| **`screen`** | Android 7+ (Wireless-ADB broker: 11+) | `uid 2000` broker (or Shizuku v13+) | Live H.264/H.265 display streaming & low-latency binary touch/key/text/clipboard control via bundled `scrcpy-server-v3.3.3` over `/devices/{id}/screen/{sessionId}`, pure Annex-B `.h264`/`.h265` recording | [`spec/modules/screen`](spec/modules/screen/README.md) |
| **`data`** | Android 7+ (`uid 2000` / all-files: 11+) | Contacts / storage permissions; `uid 2000` broker for background clipboard & silent APK ops | Contacts CRUD, foreground & background clipboard, filesystem `list`/`stat`/`mkdir`/`delete` + zero-RAM-buffering `pull`/`push` up to 512 MiB (`/devices/{id}/streams/{streamId}`), app `list`/`launch`/streaming `install`/`uninstall` | [`spec/modules/data`](spec/modules/data/README.md) |

---

## Architecture

```text
┌─────────────────────────────┐      REST / Webhooks / MCP stdio       ┌───────────────────────────────────────────┐
│ Your Backend / AI Agent /   │ ◄────────────────────────────────────► │ SIMP Gateway (pick one):                  │
│ simp CLI / Typed SDK Client │                                        │  • server/       (Bun + PostgreSQL)       │
│ (TypeScript, Python, Go)    │ ◄─────── Screen / Audio WS ──────────► │  • simp-mcp/     (Bun + Firestore + MCP)  │
└─────────────────────────────┘   & Zero-Buffer HTTP /streams/ Pipe    │  • sdk/js        (Bun or Node/Express)    │
                                                                       │  • sdk/python    (ASGI: Uvicorn/FastAPI)  │
                                                                       │  • sdk/go        (net/http + pgx)         │
                                                                       └─────────────────────┬─────────────────────┘
                                                                                             │
                                                        HMAC-Signed Commands (WS / HTTP)     │  FCM {simpWake:"1"}
                                                        Events, Audio/Screen WS, /streams/   │  (wakes sleeping phone)
                                                                                             ▼
                                                                       ┌───────────────────────────────────────────┐
                                                                       │ Android Phone (SIMP APK)                  │
                                                                       │  • GatewayRuntime (durable journal)       │
                                                                       │  • Providers: sms, voice, notifications,  │
                                                                       │    signals, ui, screen, data              │
                                                                       │  • :privileged (Wireless-ADB uid 2000     │
                                                                       │    broker + reboot/update auto-starter)   │
                                                                       └───────────────────────────────────────────┘
```

- **Auth separation ([`spec/auth.md`](spec/auth.md)):** Admin/backend callers authenticate with `x-server-secret` (or `Authorization: Bearer <secret>`). Phones never hold the server secret — they exchange a **one-use enrollment token** (`x-enrollment-token`) once for a per-device `sk_…` API key (`x-api-key`), stored server-side only as a SHA-256 hash and revoked atomically if an admin disables the device.
- **Durable transport ([`spec/core/transport.md`](spec/core/transport.md)):** Commands are HMAC-signed with the device's key hash, deduplicated by `idempotencyKey`, delivered over an always-on WebSocket (or durable HTTP pull fallback when woken by FCM `{simpWake:"1"}`), and journaled on the phone so commands never double-execute across reconnects or app restarts.

---

## 5-Minute Quickstart

### 1. Start a Gateway

Pick **PostgreSQL** (`server/`) or **Firebase-only + MCP** (`simp-mcp/`), or embed an SDK gateway (`sdk/js`, `sdk/python`, `sdk/go`) in your own service. Keep **one gateway process per database** (live WebSockets and stream/audio pairing are process-local).

**Option A — Reference PostgreSQL Server (`server/`):**

```bash
bun install
cp server/.env.example server/.env
# Fill in DATABASE_URL, SERVER_SECRET, and FIREBASE_PROJECT_ID (+ service-account or GOOGLE_APPLICATION_CREDENTIALS)
psql "$DATABASE_URL" -f sdk/js/schema.sql
bun --env-file=server/.env server/src/main.ts
```

**Option B — Standalone Firebase + MCP Server (`simp-mcp/`):**

```bash
bun install
cp simp-mcp/.env.example simp-mcp/.env
# Fill in SERVER_SECRET and FIREBASE_SERVICE_ACCOUNT_PATH (or FIREBASE_PROJECT_ID with ADC)
firebase deploy --only firestore:indexes --project <your-firebase-project-id>
bun --cwd simp-mcp start
```

> Expose your gateway to phones over **HTTPS/WSS** with WebSocket upgrade support and proxy idle timeouts **> 90 seconds** (see [Phone Gateway Setup § 1](docs/phone-gateway.md#1-start-a-backend)).

### 2. Build & Install the Android APK

Requires JDK 17 (`JAVA_HOME=/opt/homebrew/opt/openjdk@17` on macOS), Android SDK 36, build-tools 36.0.0, and your Firebase `google-services.json` under `android/branding/<brand>/`:

```bash
# Run read-only USB/ADB hardware preflight first (optional):
tools/check-device.sh

# Build with all 7 modules (or pass any subset, e.g. --features sms,ui,data, plus --release for signed prod APKs):
tools/make-apk.sh --brand simp --features sms,voice,notifications,signals,ui,screen,data
```

### 3. Enroll the Phone & Arm Reboot Auto-Start

Generate a one-use enrollment token and QR setup link (`simp://setup?url=…&token=…`):

```bash
export SIMP_URL="https://simp.example.com"
export SERVER_SECRET="your-server-secret"

bun cli/bin/simp.ts enroll --scopes sms,voice,notifications,signals,ui,screen,data
```

1. Open the SIMP app on the phone, scan the QR link (or paste the API URL + enrollment token in **Settings**), and enable the local consent toggles for the modules you want to use.
2. For `voice`, `screen`, silent APK/file ops, or sleeping-screen wake on Android 11+: open **Privileged Setup** in the app and complete the guided **4-step Wireless-ADB checklist** once (pair with the 6-digit Wireless Debugging notification code). The status card confirms `Ready · Auto-start after reboot armed` ([details](docs/phone-gateway.md)).

### 4. Control the Phone (CLI, MCP, TypeScript, Python, Go)

#### Admin CLI (`simp`) — [full 67-command table](cli/README.md#commands)

```bash
# List enrolled phones and live capability health
bun cli/bin/simp.ts devices list
bun cli/bin/simp.ts devices capabilities <deviceId>

# Send SMS or multi-attachment MMS (and optionally unseal Android's 30-SMS / 30-min cap)
bun cli/bin/simp.ts sms send <deviceId> --recipients +15550101234 --message "Hello from SIMP"
bun cli/bin/simp.ts sms send <deviceId> --recipients +15550101234 --subject "Report" --attach ./chart.png
bun cli/bin/simp.ts sms unseal <deviceId> --wait-ms 5000

# Inspect UI tree, tap a button, and capture a WebP screenshot
bun cli/bin/simp.ts ui tree <deviceId> --format compact --idempotency-key tree-1 --wait-ms 5000
bun cli/bin/simp.ts ui tap <deviceId> --text "Allow" --idempotency-key tap-1 --wait-ms 5000
bun cli/bin/simp.ts ui screenshot <deviceId> --out ./screen.webp --idempotency-key shot-1 --wait-ms 10000

# Record 5s of H.264 screen video, stream files, or install an APK
bun cli/bin/simp.ts screen record <deviceId> --duration-ms 5000 --out ./demo.h264 --idempotency-key rec-1
bun cli/bin/simp.ts files pull <deviceId> --path /sdcard/Download/invoice.pdf --out ./invoice.pdf --idempotency-key pull-1
bun cli/bin/simp.ts apps install <deviceId> --apk ./app-release.apk --idempotency-key inst-1 --wait-ms 60000
```

#### AI Agents via MCP (`simp-mcp`) — [full MCP setup](simp-mcp/README.md)

Point Claude Desktop, Cursor, or any MCP client at `simp-mcp` (either self-hosting Firestore + FCM, or wrapping an existing PostgreSQL/Python/Go gateway via `SIMP_MCP_GATEWAY_URL`):

```json
{
  "mcpServers": {
    "simp": {
      "command": "bun",
      "args": ["/abs/path/to/simp/simp-mcp/bin/simp-mcp.ts"],
      "env": {
        "SIMP_MCP_GATEWAY_URL": "http://127.0.0.1:3000",
        "SERVER_SECRET": "your-server-secret"
      }
    }
  }
}
```

#### TypeScript / JavaScript (`@brokeboiflex/simp`) — [JS SDK docs](sdk/js/README.md)

```ts
import { createGateway } from "@brokeboiflex/simp";
import { openPostgresAdapter } from "@brokeboiflex/simp/adapters/drizzle";
import { serveBun } from "@brokeboiflex/simp/bun"; // or nodeListener / nodeUpgrade from "@brokeboiflex/simp/node"

const { stores, state } = await openPostgresAdapter(process.env.DATABASE_URL!);
const gateway = createGateway({
  stores,
  state,
  serverSecret: process.env.SERVER_SECRET!,
  fcm: { projectId: process.env.FIREBASE_PROJECT_ID! }, // uses ADC, or pass clientEmail + privateKey
});
gateway.sender.startWebhookDelivery();
await serveBun(gateway, { hostname: "127.0.0.1", port: 3000 });
```

#### Python (`simp-sdk`) — [Python SDK docs](sdk/python/README.md)

```python
from simp import AsyncSimpClient

async with AsyncSimpClient("http://127.0.0.1:3000", server_secret="your-server-secret") as client:
    await client.send_sms(device_id, ["+15550101234"], "Hello from Python!")
    tree = await client.ui_tree(device_id, wait_ms=5000)
    await client.files_pull(device_id, "/sdcard/Download/invoice.pdf", "./invoice.pdf")
```

#### Go (`github.com/brokeboiflex/simp/sdk/go`) — [Go SDK docs](sdk/go/README.md)

```go
cli, err := client.New(client.Options{
	URL:    "http://127.0.0.1:3000",
	Secret: os.Getenv("SERVER_SECRET"),
})
enr, err := cli.Enroll(ctx, simp.AllScopes)
_, shotPath, err := cli.UIScreenshotToFile(ctx, deviceID, "./screen.webp", nil, "", 10*time.Second)
```

---

## Repository Layout

```text
android/
  app/                     App shell, enrollment QR/settings UI, FCM wake receiver, foreground service
  core/                    Transport, HMAC command verifier, durable journal, capability provider SPI
  privileged/              Bundled Wireless-ADB SPAKE2/TLS pairing, uid 2000 SimpBrokerMain daemon & reboot auto-starter
  providers/sms/           SMS & multi-part MMS send/receive/carrier-status tracking, outgoing rate-limit unsealing
  providers/voice/         Telecom default-dialer bridge, SIP/TLS + SRTP media, raw 16 kHz PCM WebSocket audio
  providers/notifications/ NotificationListenerService mirroring, package filters, dismissal & actions
  providers/signals/       Battery, network, SIM/radio snapshots & transitions, cursor-based call/SMS log sync
  providers/ui/            Reboot-safe AccessibilityService snapshots, occlusion geometry, actions, gestures, screenshots
  providers/screen/        Embedded scrcpy-server-v3.3.3 H.264/H.265 video & binary input bridge
  providers/data/          Contacts, foreground/uid-2000 clipboard, libsu:nio files, PackageInstaller & HTTP /streams/
  branding/                Per-brand APK package IDs, colors, icons, default API URLs & Firebase configs
sdk/
  js/                      @brokeboiflex/simp — TypeScript/JS core, Fetch/WS gateway, Bun & Node hosts, Drizzle adapter, screen client
  python/                  simp-sdk — Python 3.11+ core, ASGI 3.0 gateway, psycopg v3 Postgres adapter, screen codec & typed clients
  go/                      github.com/brokeboiflex/simp/sdk/go — Go stdlib core, net/http gateway, pgx/v5 adapter, screen codec & client
cli/                       simp — 67-command admin CLI over spec/openapi.yaml (single command table shared with simp-mcp)
simp-mcp/                  Firebase (Firestore + FCM) gateway & stdio Model Context Protocol server
server/                    Reference Bun + PostgreSQL gateway host (plus server/flexisip/ SIP proxy configuration)
spec/                      Authoritative language-neutral protocol specs, OpenAPI 3.1 contract, and JSON Schemas
docs/                      Operator setup guide, Phase 0–6 roadmap, and hardware validation records
tools/                     make-apk.sh branded/feature-trimmed APK builder and check-device.sh read-only ADB preflight
```

---

## Local development

Prerequisites: **Bun 1.1+**, **JDK 17** (Android Gradle; JDK 21+ only if running the local Firestore emulator JAR), **Android SDK Platform 36** + **Build-Tools 36.0.0**, **Python 3.11+ (`uv`)**, and **Go 1.23+**.

```bash
# TypeScript / Server / CLI / MCP
bun install
bun run typecheck
bun test sdk/js/tests server/tests cli/tests simp-mcp/tests

# Rebuild JS SDK ESM + CJS bundles, lint OpenAPI 3.1 spec, and regenerate schema types
cd sdk/js && bun run lint:spec && bun run gen:types && bun run build

# Python SDK (set SIMP_TEST_DATABASE_URL to also run live PostgreSQL adapter tests)
cd sdk/python && uv sync --all-extras && uv run pyright && uv run pytest

# Go SDK (set SIMP_TEST_DATABASE_URL to also run live PostgreSQL adapter tests)
cd sdk/go && go vet ./... && go test -race ./...

# Android (all 10 modules: debug build + JVM unit tests)
cd android && JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew \
  :app:assembleDevDebug :app:testDevDebugUnitTest :core:testDebugUnitTest \
  :privileged:testDebugUnitTest :providers:sms:testDebugUnitTest :providers:voice:testDebugUnitTest \
  :providers:notifications:testDebugUnitTest :providers:signals:testDebugUnitTest \
  :providers:ui:testDebugUnitTest :providers:screen:testDebugUnitTest :providers:data:testDebugUnitTest
```

Applying `sdk/js/schema.sql` (or `sdk/python/schema.sql` / `sdk/go/schema.sql`) is idempotent and safely upgrades older databases in place.

---

## Tested Hardware Boundary & Provenance

- **Hardware validation ([`docs/validation.md`](docs/validation.md)):** Phases 0–6 and the bundled single-APK Wireless-ADB `uid 2000` broker passed full live acceptance on a single-SIM Android 14 phone (`Xiaomi 23129RN51X`, SDK `0.4.0`, CLI/MCP `0.3.0`, Android `1.3.0` / `versionCode 4`), including bidirectional SMS/MMS, 80 s SIP/TLS + SRTP cellular calls with DTMF, raw 16 kHz call audio, FCM wake on socketless pull, hands-free `adb reboot` and `MY_PACKAGE_REPLACED` `uid 2000` auto-start without external Shizuku, `ui`/`screen`/`data` commands & binary streams, 66-tool `simp-mcp`, and live TypeScript/Python/Go interoperability. Dual-active-SIM hardware and other OEM vendor images (especially carrier call-audio HAL routing) should always be verified with `tools/check-device.sh` and a real call/SMS test before production rollout.
- **Third-party open-source provenance:**
  - Voice SIP/RTP includes MIT-licensed code from [`pulpoff/gsm2sip`](https://github.com/pulpoff/gsm2sip) ([provenance](android/providers/voice/src/main/java/com/anytech/simp/providers/voice/vendor/README.md)).
  - UI window-occlusion geometry is adapted from MIT-licensed [`8crsk/openclaw-android`](https://github.com/8crsk/openclaw-android) ([provenance](android/providers/ui/src/main/java/com/anytech/simp/providers/ui/vendor/README.md)).
  - Screen streaming bundles unmodified Apache-2.0 [`Genymobile/scrcpy-server` v3.3.3](https://github.com/Genymobile/scrcpy/releases/tag/v3.3.3) ([provenance](android/providers/screen/src/main/java/com/anytech/simp/providers/screen/vendor/README.md)).
  - Privileged & data modules integrate Apache-2.0 [`topjohnwu/libsu:nio` 6.0.0](https://github.com/topjohnwu/libsu), BoringSSL Apache-2.0 SPAKE2 Curve25519 math, Apache-2.0 clipboard wrappers adapted from [`Genymobile/scrcpy` v3.3.3](https://github.com/Genymobile/scrcpy), and MIT streaming `PackageInstaller` helpers adapted from [`RikkaApps/Shizuku-API`](https://github.com/RikkaApps/Shizuku-API) ([privileged provenance](android/privileged/src/main/java/com/anytech/simp/privileged/vendor/README.md), [data provenance](android/providers/data/src/main/java/com/anytech/simp/providers/data/vendor/README.md)).
  - Originated from [textbee.dev](https://textbee.dev) (formerly Anytech Sender; Sender is now the `sms` module inside SIMP).

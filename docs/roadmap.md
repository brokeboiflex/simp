# SIMP — roadmap & architecture

**SIMP** = **S**hizuku-**I**ntegrated **M**obile **P**roxy.

Status: **Phases 0–5, the bundled Wireless-ADB `uid 2000` privileged broker
(`:privileged`), and Phase 6 multi-language SDKs (`sdk/js/`, `sdk/python/`,
`sdk/go/`) implemented and live-accepted on one single-SIM Android 14 phone**
(SDK `0.4.0`, CLI/MCP `0.3.0`, Android `1.3.0` / `versionCode 4`; dual-active-SIM
hardware and other Android/OEM images remain unverified; Protobuf/gRPC remains
deferred per [`spec/evaluations/protobuf.md`](../spec/evaluations/protobuf.md)).
See [setup and requirements](phone-gateway.md) and
[validation evidence](validation.md).

Scope: this repo ships the phone apps (built per brand and feature set), the
protocol in `spec/` and SDKs. It does not operate a hosted service; `server/`
and `simp-mcp/` are reference hosts, and deploying a backend is the integrator's
job, not a phase of this roadmap.

## The pivot

Today this repo is an SMS gateway: a backend tells an Android phone to send or
receive SMS. We are turning it into a **bridge** — a platform for remotely
controlling Android phones you own and exposing their abilities as clean APIs.

SMS is no longer the product; it is the first *capability module*. Voice is the
second. UI automation, screen control, notifications and device data come later.

"Anytech Sender" becomes **SIMP**. The SMS piece keeps the "Sender" name as
a module. Phase 0 renames the SDK to `@brokeboiflex/simp` and the host to `simp-mcp`.

## Decisions locked in

| Decision | Choice | Why |
|---|---|---|
| Privilege model | **Shizuku first** | No root. The app borrows the adb shell user's permissions through Shizuku. Root stays an optional backend behind the same interface. |
| Voice/VoIP | **SIP trunk first, raw audio stream second** | SIP reuses the two working reference apps and any softphone/PBX. The raw stream is the track for AI voice agents. |
| Automation scope | **All four** on the map | UI automation, screen capture + input, notification mirroring, device data. Built in later phases. |
| Control plane | **One protocol, many transports** | REST + WebSocket + FCM wake now; gRPC later. See below. |

### What "Shizuku first" means

A privileged phone like a factory-reset device you keep on a charger. Install
the app + [Shizuku](https://github.com/RikkaApps/Shizuku), start Shizuku once
over wireless debugging, and the app can then run privileged operations as the
shell user (uid 2000) — call audio, input injection, screen capture, some
device data. The catch: **Shizuku must be restarted by hand after each
reboot.** Root removes that catch and is supported later as an alternate
backend, not required.

### What "one protocol, many transports" means

We define the command/event contract **once** in `spec/` — an envelope (command
id, type, params, target device, auth scope, idempotency key) and an event
shape. Each transport is a thin adapter over the same dispatcher on both the
server and the phone:

- **REST** — request/response for simple commands (send SMS, place a call).
  This is today's style; keep it for compatibility and simple integrations.
- **WebSocket** — the always-on channel for live control and streaming events
  (call audio control, screen frames, automation steps). Primary for anything
  real-time.
- **FCM** — not a transport. A wake signal: when a backgrounded phone's socket
  is down, FCM tells it to reconnect or pull pending commands. Works like today.
- **gRPC** — an optional typed binding generated from the same contract, added
  in a later phase for consumers who want generated clients.

The point: the protocol and the command handlers are written once; adding a
transport is an adapter, not a rewrite. That is how we get broad compatibility
without maintaining three independent stacks.

### Voice, explained plainly

A **SIP trunk** makes the phone look like a phone line plugged into a small
phone-system server you run (Asterisk / FreePBX). Incoming calls to the SIM ring
into that server; outgoing calls are placed by sending the server a request.
From there you can route calls to a softphone, a queue, or an AI agent. Two
open-source apps already do exactly this —
[android-voice-sip-agent](https://github.com/sparkcyf/android-voice-sip-agent)
(no root, Shizuku) and [gsm2sip](https://github.com/pulpoff/gsm2sip) (rooted,
MIT) — and `docs/research/voip-gateway-apps.md` has the details.

The **raw audio stream API** is the alternative: the phone streams call audio to
our backend over the WebSocket, and we hand it to an AI voice agent or a WebRTC
client ourselves. More control, more work. SIP lands first; the raw stream is a
second track in the voice phase.

## Target monorepo layout

```
simp/
  spec/                       # authoritative protocol — now modular
    core/                     # envelope, auth, device registry
      data-model.md
      transport.md            # REST, WebSocket, FCM wake, gRPC
      auth.md
    modules/
      sms/                    # today's sms + fcm + webhook specs, moved here
      voice/                  # NEW — SIP trunk + raw audio stream
      notifications/          # notification mirroring, filtering, dismissal and actions
      signals/                  # battery, network, SIM/radio status and call/SMS log sync
      ui/                       # UI automation (AccessibilityService hierarchy, actions, gestures, screenshots)
      screen/                   # live screen stream + input (scrcpy-server-v3.3.3 + @yume-chan/scrcpy)
      data/                     # contacts, clipboard, files, apps + /streams/{streamId} HTTP pipe
    openapi.yaml
    proto/                    # gRPC definitions (later)
  android/                    # the bridge app
    app/                      # core: transport, auth, device registry, UI
    providers/                # one module per capability (sms, voice, ...)
    privileged/               # Shizuku UserService broker (root backend later)
    branding/                 # brand config files consumed by the build script
  sdk/
    js/                       # JavaScript/TypeScript SDK (@brokeboiflex/simp)
    python/                   # Python SDK (simp-sdk)
    go/                       # Go SDK (github.com/brokeboiflex/simp/sdk/go)
  server/                     # NEW — reference control plane (WS + REST + FCM), not a hosted service
  simp-mcp/                   # today's sender-mcp, generalised to all modules; MCP tools wrap cli/
  cli/                        # simp admin CLI over the HTTP API (added after Phase 1)
  tools/                      # cross-stack scripts, incl. the APK build script
  docs/
```

Tooling stays polyglot: **bun workspaces** for the TS side (`sdk/*`, `server`,
`simp-mcp`), **Gradle** for Android, language-neutral `spec/`. A
top-level `Makefile` wraps the common cross-stack commands. No heavy new
monorepo tool unless we outgrow this.

## The Android build & branding script

One command produces a branded, feature-trimmed APK:

```
tools/make-apk.sh --brand acme --features sms,voice --release
```

- **Branding** comes from `android/branding/<brand>.json`: app name,
  `applicationId`, default server URL, theme colors, icon/splash, and the
  Firebase `google-services.json` to use. The script feeds these into Gradle as
  manifest placeholders, `BuildConfig` fields and a resource overlay.
- **Features** is the list of capability providers compiled in. Each provider
  ships a manifest fragment declaring only its own permissions, so an
  `--features sms` build never requests call-audio, accessibility or screen
  permissions. Fewer features → smaller APK, narrower permission surface.
- Built on Gradle product flavors + the manifest merger, wrapped by the script
  so callers never touch Gradle directly. The existing `dev`/`prod` flavors fold
  into this.

This app cannot ship on the Play Store (hidden APIs, Shizuku, broad
permissions). Distribution is self-hosted / GitHub releases. The feature
trimming keeps a minimal-permission build possible for narrow deployments.

## Phased roadmap

Estimates are rough and assume one developer who knows this stack.

### Phase 0 — Foundation (enabling refactor) · ~2–3 weeks
Restructure to the modular layout. Define the command/event envelope and the
device/auth model in `spec/core/`. Add the WebSocket channel and FCM wake
alongside today's REST. Build the branding/features APK script. Rename to the
umbrella brand. No new user-facing capability — this is the groundwork.

### Phase 1 — SIM domain · ~3–5 weeks
- **SMS**: port the existing send/receive/status flows into the module +
  transport structure. No behaviour change.
- **Voice**: SIP trunk (register to a PBX; inbound rings a DID, outbound via a
  request), a Shizuku call-audio broker, and the device preflight
  (`TELEPHONY_TX`/`RX` check). Raw audio stream API as the second track.

### Admin CLI (between Phases 1 and 2) · done 2026-10-29
`simp` drives any host through the HTTP API. Its command table is the single
definition of admin capabilities: simp-mcp registers each command as an MCP
tool, so later phases add a command once and get both. See
[`cli/README.md`](../cli/README.md).

### MMS and setup alerts (between Phases 1 and 2) · 2026-11-10
- **MMS**: `send-sms` with attachments sends one MMS per recipient; inbound MMS
  arrive through `receive-sms` with their attachments, read back from
  `GET /devices/{id}/media/{mediaId}`. Contract: [SMS module](../spec/modules/sms/README.md#mms).
- **Setup alerts**: the app's main screen and a notification name the step a
  feature waits on, starting with Shizuku after a reboot and mobile data for MMS.
- Not planned: ICE/TURN NAT traversal for SIP. A PBX reachable from the phone,
  with symmetric RTP and media anchored at the PBX, covers the supported setup.

### Phase 2 — Signals & notifications · live-accepted on one Android 14 phone (2026-12-16)
Split into two low-privilege, explicit-consent capability modules (no root or Shizuku),
shipped in SDK `0.3.0`, CLI/MCP `0.2.0`, and Android `1.2.0` (`versionCode 3`):
- **`notifications`** ([spec](../spec/modules/notifications/README.md)): notification
  mirroring (`NotificationListenerService`), allow/deny package filtering, active
  listing, dismissal, and `notifications.action` execution, plus device-event webhooks.
- **`signals`** ([spec](../spec/modules/signals/README.md)): battery, network,
  SIM/radio, and device status snapshots/transitions plus cursor-based call-log and
  SMS-log sync.
Live acceptance on one single-SIM Android 14 phone covered both modules, device-event
webhooks, live FCM wake on socketless HTTP pull, `adb reboot` survival, and live
`simp-mcp` stdio (dual-active-SIM hardware and other Android/OEM images remain
unverified; see [validation evidence](validation.md#phase-2-acceptance-2026-12-16)).

### Phase 3 — UI automation (`ui`) · implemented & live-accepted 2026-12-24
Reboot-safe `AccessibilityService` provider (`:providers:ui`, [spec](../spec/modules/ui/README.md),
no ADB or external Shizuku required for core tree/action/screenshot flows): uses a
lean hybrid `AccessibilityService` hierarchy and compact schema combining
[Maestro](https://github.com/mobile-dev-inc/Maestro)'s `ui_schema`,
`isShowingHintText`, and `WebView` visibility rules with
[openclaw-android](https://github.com/8crsk/openclaw-android)'s z-ordered window
occlusion subtraction and numeric bounds, plus `snapshotId + nodeId` addressing
and password-oracle redaction. Calls Android SDK primitives directly for node
actions and full UTF-8 text entry
(`AccessibilityNodeInfo.performAction` / `ACTION_SET_TEXT`), multi-touch
gestures (`AccessibilityService.dispatchGesture`), global navigation keys
(`performGlobalAction`), and headless single-frame screenshots on Android 11+
(`AccessibilityService.takeScreenshot`). When SIMP's bundled Wireless-ADB
`uid 2000` broker (`:privileged`) is active, Phase 3 also closes sleeping-screen
wake (`ui.global { action: "wake" }`) and dynamic `SimpAccessibilityService`
stealth toggling (`ui.service`) for anti-accessibility apps after explicit local
user consent. Avoids AGPL `mobilerun-portal` and two-APK `am instrument` runners
(`appium-uiautomator2-server`) that would break single-APK branding and reboot
survival.

### Bundled Wireless-ADB Privileged Broker (`:privileged`) · implemented & live-accepted 2026-12-24
Embeds an Apache-2.0 Wireless-ADB (`adb_wifi`) TLS pairing, client, and
Wi-Fi-aware boot auto-starter directly into `android/privileged/` (adapting
[`RikkaApps/Shizuku`](https://github.com/RikkaApps/Shizuku) /
[`thedjchi/Shizuku`](https://github.com/thedjchi/Shizuku) protocol, mDNS, and
`RemoteInput` pairing UX with a zero-NDK, zero-BouncyCastle pure-JVM port of
[BoringSSL's `spake25519.cc`](https://github.com/google/boringssl/blob/main/crypto/curve25519/spake25519.cc)
and Android 11+'s public `SSLSockets.exportKeyingMaterial`). Guides the phone
owner through one-time on-device 6-digit Wireless Debugging pairing (~30 s, no PC
or USB cable), spawns SIMP's own `uid 2000` `app_process` broker directly
(dodging Shizuku 13.6.0's MediaTek `UserService` crash and eliminating a second
APK), self-grants persistent `WRITE_SECURE_SETTINGS` +
`ACCESS_RESTRICTED_SETTINGS` + `adb_allowed_connection_time=0`, and automatically
re-spawns the `uid 2000` broker on `BOOT_COMPLETED` once Wi-Fi associates (then
turns `adb_wifi_enabled` back off). Shared across `voice`, `ui`, `screen`, and
`data`, with external Shizuku retained as an automatic fallback.

### Phase 4 — Screen capture + input (`screen`) · implemented & live-accepted 2026-12-24
Replaces custom `MediaProjection` capture (`:providers:screen`, [spec](../spec/modules/screen/README.md),
avoiding Android 14+'s interactive on-screen consent prompt on every new capture
session) by embedding the unmodified official
[`scrcpy-server-v3.3.3`](https://github.com/Genymobile/scrcpy/releases/tag/v3.3.3)
JAR (Apache-2.0) and launching it via `app_process` inside SIMP's unified
`PrivilegedBroker` (`uid 2000`, started by bundled Wireless-ADB or external
Shizuku). The broker bridges `scrcpy-server`'s abstract
`LocalSocket` video and control streams over `ParcelFileDescriptor` socket pairs
to the app, which multiplexes them onto a paired binary gateway WebSocket
(`/devices/{id}/screen/{sessionId}`, generalizing Phase 1's raw-audio relay).
TypeScript/browser consumers parse video frames and serialize binary control
messages directly via `@brokeboiflex/simp/screen` wrapping
[`@yume-chan/scrcpy@2.3.0`](https://www.npmjs.com/package/@yume-chan/scrcpy)
(MIT) and `@yume-chan/scrcpy-decoder-webcodecs` / `tinyh264`.

*2026-12-19 on-device spike (`Xiaomi 23129RN51X`, Android 14 / API 34):*
verified `uid 2000` APK asset read, `LocalServerSocket` + `app_process` launch
of unmodified `scrcpy-server-v3.3.3`, headless `DisplayManager` wake + capture
(`312x720` via `c2.mtk.avc.encoder`, zero `MediaProjection` prompt, zero SELinux
denials on capture/encode/input), `ParcelFileDescriptor.createSocketPair()`
bridging, `@yume-chan/scrcpy@2.3.0` H.264 stream parsing, and bidirectional
`ScrcpyControlMessageSerializer` touch-swipe injection unlocking the lockscreen.

### Phase 5 — Device data & app management (`data`) · implemented & live-accepted 2026-12-24
Splits `:providers:data` ([spec](../spec/modules/data/README.md)) into a reboot-safe
standard-permission tier and a `uid 2000` `PrivilegedBroker` tier, transferring
arbitrary-sized files and APKs up to `512 MiB` through an ephemeral paired HTTP
stream pipe (`/devices/{id}/streams/{streamId}`) with zero database/Firestore
blob storage:
- **Contacts** (no Shizuku / `GET_ACCOUNTS`): direct Java-8-compatible
  `ContactsContract` repository (`PhoneLookup.CONTENT_FILTER_URI` + single-pass
  chunked `Data.CONTENT_URI` batch loading + atomic `ContentResolver.applyBatch`).
- **Clipboard** (foreground `ClipboardManager`, or background `uid 2000`):
  `ShellClipboardBridge` adapted from
  [`FakeContext`](https://github.com/Genymobile/scrcpy/blob/v3.3.3/server/src/main/java/com/genymobile/scrcpy/FakeContext.java)
  and [`ClipboardManager`](https://github.com/Genymobile/scrcpy/blob/v3.3.3/server/src/main/java/com/genymobile/scrcpy/wrappers/ClipboardManager.java)
  in `scrcpy` `v3.3.3` (Apache-2.0) with multi-user `ownerUserId` attribution and
  Android 7–16 `IClipboard` fallback.
- **Files/media** (local storage, or shell-visible paths under `uid 2000`):
  [`topjohnwu/libsu:nio` `6.0.0`](https://github.com/topjohnwu/libsu/tree/master/nio)
  (`FileSystemManager.getService()` / `getRemote()`, Apache-2.0) plus
  owner-gated `IPrivilegedBroker.truncateFile` behind `DataSecurityGuard`
  enforcing lexical and canonical/symlink isolation of SIMP's private
  directories and protected-root deletion guards.
- **Apps**: `PackageManager` for list/launch (no Shizuku), plus
  `PrivilegedPackageInstaller` adapted from
  [`PackageInstallerUtils`](https://github.com/RikkaApps/Shizuku-API/blob/master/demo/src/main/java/rikka/shizuku/demo/util/PackageInstallerUtils.java)
  in `RikkaApps/Shizuku-API` (MIT) with authoritative ZIP Central-Directory
  binary `AndroidManifest.xml` self-package protection and reliable-pipe
  truncation guards for silent `uid 2000` streaming APK install/uninstall.

### Phase 6 — Multi-language SDKs (`sdk/python/`, `sdk/go/`) · implemented & live-accepted 2026-12-24
Full backend and typed client SDKs ported directly from `spec/` alongside
`sdk/js/` (`@brokeboiflex/simp`), keeping zero database coupling in each SDK's
core package:
- **`sdk/python/` (`simp-sdk`, Python 3.11+)**: pure-core domain/store protocols
  and in-memory stores, all 7 capability scopes and 42 command validators,
  HMAC-SHA256 command signing and webhook delivery loop, framework-neutral
  ASGI 3.0 HTTP/WebSocket/stream gateway (`/socket`, `/audio/{callId}`,
  `/screen/{sessionId}`, `/streams/{streamId}`), `psycopg` v3 PostgreSQL adapter
  (`simp.adapters.postgres`), pure-Python `scrcpy-server-v3.3.3` binary codec
  and `ScreenClient` (`simp.screen`), and typed `AsyncSimpClient` / `SimpClient`
  (`simp.client`).
- **`sdk/go/` (`github.com/brokeboiflex/simp/sdk/go`, Go 1.24+)**: pure-stdlib
  core package (`simp`), all 7 scopes and 42 command validators, HMAC-SHA256
  command signing and webhook delivery loop, `net/http` + WebSocket + unbuffered
  `io.Pipe` binary stream gateway (`sdk/go/gateway`), `pgx/v5` PostgreSQL
  adapter (`sdk/go/adapters/postgres`), `scrcpy-server-v3.3.3` binary codec and
  `ScreenClient` (`sdk/go/screen`), and typed `Client` (`sdk/go/client`).
- **Protobuf / gRPC**: intentionally deferred per
  [`spec/evaluations/protobuf.md`](../spec/evaluations/protobuf.md).
- **Unified bottom-navbar Phone, SMS & Contacts UI** · implemented 2026-12-30:
  reworked `MainActivity` around a persistent compact top status & attention
  bar and a feature-driven bottom navbar (`Calls` with call history + T9
  `Keypad` sheet + redesigned incoming/active `GatewayCallActivity`, non-default
  `Messages` with SMS/MMS thread viewing & local-only SMS replies, opt-in
  `Contacts` over Android's shared `ContactsContract`, and unified `Settings`
  hosting gateway toggles, capability rows, and connection settings). Every tab
  and permission stays strictly modular (`--features`) and non-default (no
  `ROLE_SMS`).

## Cross-cutting concerns

- **Security.** Remote control is a high-value target. Per-device auth exists
  today (API key). Add per-capability auth scopes, TLS everywhere, a device
  enrollment flow, and signed commands. One phone's key must not grant another
  phone's control.
- **Consent & law.** Call audio and remote control carry legal constraints
  (two-party-consent recording in some regions). These are your own phones used
  as a gateway, which is fine; surface recording/disclosure the way the
  reference apps do, and keep emergency numbers unroutable.
- **Reliability.** Phones reboot, Doze kicks in, Wi-Fi drops, Shizuku stops
  after reboot. The control plane must treat a phone as frequently-offline and
  reconcile on reconnect. Health/heartbeat is a Phase 0 primitive.

See `docs/research/voip-gateway-apps.md` for the voice-capability prior art.

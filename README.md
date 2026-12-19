# SIMP

SIMP (Shizuku-Integrated Mobile Proxy) turns an Android phone into an SMS,
SIM-to-VoIP, notifications, device-signals, and UI-automation gateway. Phase 0 provides
enrollment, signed commands, REST, WebSockets and FCM wake. Phase 1 provides
Sender SMS, a SIP/TLS + SRTP bridge, and raw call audio over WSS. Phase 2 adds
`notifications` mirroring, filtering, dismissal and `notifications.action`,
SIM/device `signals`, call/SMS log sync, and device-event webhooks. Phase 3 adds
reboot-safe `ui` automation (`AccessibilityService` hierarchy inspection,
selectors, taps, Unicode text entry, scrolling, multi-stroke gestures, global
actions, and Android 11+ screenshots). Phases 4 onward are not
implemented.

**Start with [phone setup and requirements](docs/phone-gateway.md).** SMS supports
Android 7+. Voice requires Android 11+, Shizuku, the default dialer role, and a
vendor image that permits two-way telephony audio. A passing preflight is not a
successful call test. On the connected single-SIM Android 14 phone, SMS/MMS in
both directions, incoming and outgoing SIM calls bridged to SIP (80 s, DTMF,
hangup), raw call audio, Phase 2 `notifications`/`signals` (including
`notifications.action`, device-event webhooks, live FCM wake on socketless HTTP
pull, and `adb reboot` survival), and recovery from reboot, Doze, network loss
and Shizuku stops have passed live tests; dual-active-SIM hardware and other
Android/OEM images remain unverified. See [validation status](docs/validation.md).

This repo builds the phone apps per brand and feature set, the protocol and the
SDKs; it is not a hosted service. `server/` and `simp-mcp/` are reference hosts
for testing and embedding, and running a backend is the integrator's job. The
tested SIP service is [Flexisip](server/flexisip/README.md), a single proxy with
digest authentication and encrypted-media relay.

## Layout

```text
android/app/                     app shell, registration, settings, FCM and foreground service
android/core/                    transport, auth, command journal and provider interface
android/providers/sms/           SMS send/receive/status
android/providers/voice/         SIP, call lifecycle and PCM/SRTP media
android/providers/notifications/ notification mirroring, filtering, dismissal and actions
android/providers/signals/       battery, network, SIM/radio status and call/SMS log sync
android/providers/ui/            reboot-safe AccessibilityService UI inspection, actions, gestures and screenshots
android/privileged/              Shizuku UserService audio broker
android/branding/                APK identity, colors, Firebase config and assets
server/                          reference REST/WebSocket/FCM control plane (PostgreSQL)
simp-mcp/                        same control plane with Firestore; its MCP tools wrap the CLI
cli/                             simp, the admin CLI over the HTTP API
sdk/js/                          @brokeboiflex/simp: protocol core, framework-neutral gateway, Bun/Node hosts, storage adapters
spec/                            authoritative, language-neutral protocol
tools/                           APK build and read-only device preflight
```

## Local development

Use Bun, JDK 17, Android SDK platform 36 and build-tools 36.0.0. Install dependencies
from the repository root:

```sh
bun install
bun run typecheck
bun test sdk/js/tests server/tests cli/tests simp-mcp/tests
```

For the PostgreSQL server, copy `server/.env.example` to `server/.env`, fill in
your database, server secret and Firebase project/credentials, and apply
`sdk/js/schema.sql` to that database. Re-apply it to upgrade an existing
installation: it only creates missing tables and columns (`simp_state`, and
`sms_media` plus `sms.subject`/`sms.attachments` for MMS).

Existing Google Application Default Credentials work through
`GOOGLE_APPLICATION_CREDENTIALS`; leave the Firebase email/private-key pair empty
when using ADC. Explicit service-account credentials remain supported. See the
[authentication setup](docs/phone-gateway.md#1-start-a-backend).

```sh
bun --env-file=server/.env server/src/main.ts
```

The server binds to `127.0.0.1:3000` by default. Use an HTTPS/WSS reverse proxy
for a phone outside local development. Set `HOST` explicitly for a LAN listener.
Run **one gateway process per database**; live sockets and audio pairing are
process-local. [simp-mcp](simp-mcp/README.md) is the alternative Firestore host.
Administer either host with the [`simp` CLI](cli/README.md)
(`bun cli/bin/simp.ts --help`); simp-mcp's MCP tools are the same commands.

Build a configured Android APK:

```sh
tools/make-apk.sh --brand simp --features sms,voice,notifications,signals,ui
# Any non-empty subset is supported, e.g. --features sms, --features ui, --features notifications, or --release
```

The wrapper requires your Firebase Android config. Direct Gradle debug builds
can compile without it for development, but cannot register or receive FCM.
Release builds require HTTPS branding and your release signing keystore. Dev
uses `com.anytech.simp.dev`; prod uses `com.anytech.simp`.
Do not replace an installed production app with a differently signed APK.

The app's Settings screen overrides the brand's default API URL. Root paths,
`/api/v1/sender/`, and `/gateway/` work on the reference server. Enrollment uses
a one-use token; the phone saves the device API key returned by registration.
Never put the server secret into the phone.

## Protocol and integrations

Read [spec/README.md](spec/README.md), [transport](spec/core/transport.md),
[SMS](spec/modules/sms/README.md), [voice](spec/modules/voice/README.md),
[notifications](spec/modules/notifications/README.md),
[signals](spec/modules/signals/README.md), and
[UI automation](spec/modules/ui/README.md).
The SDK core has no database imports. PostgreSQL and Firestore implement the
same transactional state contract. Existing SMS HTTP routes, status callbacks
and webhooks remain available; old `smsData` FCM hosts remain supported.

The SIP/RTP implementation includes MIT-licensed code from
[gsm2sip](https://github.com/pulpoff/gsm2sip); provenance and license are in the
[voice vendor directory](android/providers/voice/src/main/java/com/anytech/simp/providers/voice/vendor/README.md).
The UI provider's window-occlusion geometry is adapted from MIT-licensed
[openclaw-android](https://github.com/8crsk/openclaw-android); provenance and
license are in the [UI vendor directory](android/providers/ui/src/main/java/com/anytech/simp/providers/ui/vendor/README.md).
This project originated from [textbee.dev](https://textbee.dev) and was previously
named Anytech Sender. Sender is now the SMS capability inside SIMP.

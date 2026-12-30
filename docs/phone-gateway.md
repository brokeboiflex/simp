# Phone Gateway Setup & Operations Guide

> **Quick links:** [Main README](../README.md) · [Admin CLI (`simp`)](../cli/README.md) · [MCP & Firestore Host (`simp-mcp`)](../simp-mcp/README.md) · [JS SDK](../sdk/js/README.md) · [Python SDK](../sdk/python/README.md) · [Go SDK](../sdk/go/README.md) · [Protocol Spec](../spec/README.md) · [Validation Matrix](validation.md) · [Security Policy](../SECURITY.md)

The implementation covers roadmap Phases 0–6 (plus bundled on-device
Wireless-ADB `uid 2000` privileged setup): SMS/MMS, SIP and raw SIM voice,
`notifications` mirroring and actions, `signals` status and call/SMS log sync,
`ui` accessibility automation (with privileged screen wake and stealth toggle),
`screen` live `scrcpy-server-v3.3.3` video streaming and input control, `data`
contacts/clipboard/files/apps management over paired HTTP streams, device-event
webhooks, multi-language backend/client SDKs (`sdk/js`, `sdk/python`, `sdk/go`),
and hands-free `adb reboot` + app-upgrade survival. Phases 0–6 and the bundled
Wireless-ADB `uid 2000` broker passed full live acceptance on one single-SIM
Android 14 phone (`Xiaomi 23129RN51X`, SDK `0.4.0`, CLI/MCP `0.3.0`, Android
`1.3.0` / `versionCode 4`); dual-active-SIM hardware and other Android/OEM
images remain unverified. Compilation, preflight, and simulated protocol tests
are not carrier or hardware certification. The current evidence is in
[validation.md](validation.md).

## Device requirements

| Capability | Requirements | What can prevent it |
| --- | --- | --- |
| SMS send/receive/status | Android 7+ (API 24), working SIM with SMS service, Google Play services/FCM, runtime SMS and phone-state permissions | Carrier restrictions, unavailable SIM, revoked permissions, vendor battery management |
| MMS send/receive | As SMS, plus MMS service on the SIM, mobile data allowed for the carrier's MMS APN, `RECEIVE_MMS`, and a default SMS app that downloads MMS automatically | Mobile data off, carrier MMS size limit, default SMS app with auto-download disabled |
| Notifications | Android 7+ (API 24), local Notification mirroring toggle, Android Notification Access granted in system settings, server `notifications` grant | Local toggle off, Notification Access revoked, missing `notifications` grant, `allowPackages`/`denyPackages` filtering, Android 14+ BAL on Activity-launching actions |
| Signals & logs | Android 7+ (API 24), local Signals & logs toggle, server `signals` grant, plus `READ_PHONE_STATE`/`READ_PHONE_NUMBERS` (SIM/radio), `READ_CALL_LOG` (call log), `READ_SMS` (SMS log) as needed | Local toggle off, missing `signals` grant, denied log/phone permissions (missing log permissions fail only the corresponding log query) |
| UI automation | Android 7+ (API 24; Android 11+ / API 30 for `ui.screenshot`), local UI automation toggle, Android Accessibility Access granted in system settings (on Android 13+ sideloaded APKs, allow restricted settings in App info first), server `ui` grant | Local toggle off, Accessibility Access revoked, missing `ui` grant, `FLAG_SECURE` windows on screenshots, or SIMP's own UI in the foreground |
| Live screen streaming | Android 7+ (API 24; Android 11+ / API 30 for built-in Wireless-ADB privileged broker), local screen streaming toggle, active `uid 2000` privileged broker (or authorized external Shizuku v13+ fallback), server `screen` grant | Local toggle off, privileged broker unavailable, missing `screen` grant, `FLAG_SECURE` surfaces, or unsupported HEVC (`h265`) encoder |
| Data & app management | Android 7+ (API 24; Android 11+ / API 30 for `MANAGE_EXTERNAL_STORAGE` and built-in Wireless-ADB broker), local Data & app access toggle, server `data` grant, plus `READ_CONTACTS`/`WRITE_CONTACTS` (contacts), storage access or `uid 2000` broker (files), and `uid 2000` broker (background clipboard and silent APK install/uninstall) | Local toggle off, missing `data` grant, denied Contacts/storage permissions, missing `uid 2000` broker for privileged operations, or self-protection guards (SIMP private dirs, protected roots, and SIMP's own package) |
| SIP or raw SIM audio | Android 11+ (API 30), all local voice consent steps below, usable telephony RX/TX or Android 13+ call-redirection implementation | Some vendor audio HALs expose routes but return silence or reject injection |
| Privileged broker (`uid 2000`) | SIMP's built-in Wireless-ADB privileged broker (Android 11+, one-time on-device 6-digit Wireless Debugging pairing + Wi-Fi reboot auto-start), or external Shizuku v13+ fallback running as shell/root with SIMP explicitly authorized | Wireless debugging disabled or untrusted Wi-Fi after reboot, broker/Shizuku killed, or incompatible vendor framework; see [Reboot & unattended operation](#reboot--unattended-operation) |
| Always-on operation | Gateway and background service enabled, network access to backend/PBX, vendor battery optimization exemption, continuous power | Force stop prevents broadcasts and wake delivery; PIN/BFU lock or Doze/OEM restrictions can block boot or sockets |
| SIM selection | An active, enabled subscription; explicit one-based physical SIM slot or an unambiguous Android default | eSIM/carrier restrictions or ambiguous dual-SIM defaults |

No model whitelist is used. SMS, notifications, signals, and UI automation do not need Shizuku, root, or the default phone
role. Voice uses SIMP's built-in `uid 2000` `PrivilegedBroker` (with optional external Shizuku `UserService` fallback), tries Android 13+
call-redirection audio, then direct telephony RX/TX routing. Later calls try the
route that last started first, saving the failed attempt's startup time. It fails with a
readiness/error message if the OS refuses. Ordinary microphone capture is not
used as a substitute for call audio. Unrooted Android 10 and older cannot run
voice (SMS, notifications, and signals require Android 7+).
Devices without functioning Google Play services cannot complete the current
FCM registration flow. Emulators are useful for UI/backend work, not SIM audio.

Use a dedicated gateway phone: the voice provider needs the default phone app
role and currently supplies only a basic local answer/hangup/dial UI. Because
Android only allows the default Phone app (`ROLE_DIALER`) to handle and place
calls (blocking other phone/dialer apps while SIMP holds the role), SIMP should
integrate with the phone's Contacts and provide a full in-app dialer so manual
calling remains usable directly from SIMP. It supports one cellular
call at a time. It does not implement conferencing, video, transfer or mid-call
SIP codec/key renegotiation. Restore your normal default Phone app in Android
Settings when retiring the gateway. Remote emergency dialing and service/USSD
strings are blocked; local emergency calling remains an Android Telecom action.
On some direct telephony routes, the gateway's earpiece still plays the cellular
call. SIMP mutes the physical microphone while bridging audio and restores its
previous state afterward; it does not record the call or silence local playback.

## 1. Start a backend

Choose [PostgreSQL server](../README.md#local-development) or
[Firestore/MCP host](../simp-mcp/README.md). Both run the same control plane.
Supply a private `SERVER_SECRET` and Firebase credentials to the host. The
PostgreSQL host accepts Google's
[Application Default Credentials (ADC)](https://cloud.google.com/docs/authentication/set-up-adc-local-dev-environment): set
`FIREBASE_PROJECT_ID`, leave `FIREBASE_CLIENT_EMAIL` and `FIREBASE_PRIVATE_KEY`
empty, and point `GOOGLE_APPLICATION_CREDENTIALS` at an existing trusted ADC or
service-account JSON. For local development,
`gcloud auth application-default login` creates ADC; a CLI login alone is not
automatically ADC. Set `GOOGLE_CLOUD_QUOTA_PROJECT` to the authorized project if
the existing user credentials have no quota project. Existing explicit
email/private-key configurations remain supported. The Firestore/MCP host takes
a service-account file or, without one, ADC with `FIREBASE_PROJECT_ID`. The Android Firebase project must match
the host's FCM project. Firestore also requires the supplied composite indexes.
Never put a service-account JSON
or server secret into an APK or browser app.

The server and PBX are independent: SMS only needs the backend, SIP voice needs
both, and raw voice needs the backend plus a consuming audio application.
Expose the backend through HTTPS/WSS with WebSocket upgrades and idle timeouts
longer than 90 seconds. The server can terminate TLS itself with
`TLS_CERT_PATH` and `TLS_KEY_PATH`; `simp-mcp` expects an HTTPS reverse proxy.
Run one gateway process per database. No production deployment is part of this
implementation.

## 2. Build and enroll the phone

Create a brand JSON under `android/branding/` based on `simp.json`. Fields are
`appName`, `applicationId`, `defaultServerUrl`, `primaryColor`, `googleServices`,
and optional artwork, with paths relative to `android/`. `primaryColor` fills the
logo tile in the app header; the rest of the UI follows the shadcn preset
`b6Fl7pF4K` (stone palette, DM Sans, Tabler icons).

| Field | Use |
| --- | --- |
| `icon` | Square PNG, at least 512x512. The build makes launcher icons for every density and an adaptive icon for Android 8+, with the art inside the 72dp safe area |
| `iconBackground` | `#RRGGBB` behind the adaptive icon. Defaults to the icon's top-left pixel when opaque, otherwise white, so full-bleed art extends to the edge |
| `splash` | PNG logo for the launch screen, at least 256 pixels on its shorter side. Defaults to `icon` |
| `splashBackground` | `#RRGGBB` launch-screen color. Defaults to `iconBackground` |

The launch screen is the logo centered on that color: the window background before
Android 12, and the system splash screen from Android 12 (the launcher icon, or
`splash` when set). Some vendor builds draw the first launch after an install with
their own colors. Without `icon` or `splash` the app keeps its built-in icon.
`branding/simp-icon.swift` redraws the default icon. Keep brand JSON free of secrets; a Firebase path may point outside the repository.
Firebase files at `app/google-services.json` and flavor-specific locations are
gitignored. `googleServices` must point to a Firebase Android configuration with
a client for the chosen package; debug appends `.dev` to the brand application ID.
Use JDK 17, Android SDK 36, build-tools 36.0.0 and Bun. On macOS hosts with
multiple JDKs installed (for example, Homebrew OpenJDK 27 alongside OpenJDK 17),
set `JAVA_HOME=/opt/homebrew/opt/openjdk@17` for Gradle; `firebase-tools`'
Firestore emulator separately requires JDK 21+.

```sh
tools/make-apk.sh --brand simp --features sms,voice,notifications,signals,ui,screen,data
adb install android/app/build/outputs/apk/dev/debug/app-dev-debug.apk
```

For release, use an HTTPS default URL, set `SIMP_KEYSTORE`,
`SIMP_KEYSTORE_PASSWORD`, `SIMP_KEY_ALIAS`, `SIMP_KEY_PASSWORD` in your private
shell environment, then add `--release`. The wrapper fails on missing Firebase
config, package mismatch or signing configuration. Direct Gradle debug builds
without Firebase are only for compilation/startup checks and cannot register.

Create an enrollment on the backend (these shell variables are placeholders
loaded privately from your configuration):

```sh
curl "$SIMP_URL/enrollments" \
  -H "x-server-secret: $SERVER_SECRET" -H 'Content-Type: application/json' \
  -d '{"scopes":["sms","voice"]}'
```

The [`simp` CLI](../cli/README.md) reads the same `SIMP_URL` and
`SERVER_SECRET`: `simp enroll --scopes sms --scopes voice`. It also prints a
`setupLink` ([format](../spec/core/transport.md#setup-link)) and, on a terminal,
draws it on stderr as a QR code. Each request below has a CLI form; MCP clients
call the same commands as simp-mcp tools.

On first launch SIMP shows a three-step checklist. Tap **Scan QR code** and scan
the code: the link sets the backend base URL and registers the phone. SIMP then
asks for SMS access and to keep running in the background; the last step can be
skipped. Like the token, the link is a credential. The link carries the URL
`simp` uses; when the phone reaches the backend at another address, add
`--phone-url <API base URL>`. For USB local development,
`adb reverse tcp:3000 tcp:3000` lets a debug build use `http://127.0.0.1:3000/`.
The built-in `10.0.2.2` address is only for an emulator. Without a camera, tap
**Enter code** and paste the link or the enrollment token; the server field is
needed only for a bare token. Register within 15 minutes; each token is one-use.
The phone saves the returned per-device API key. `simp devices register` prints a
link that attaches a phone to an existing device instead. **Settings → Scan new
setup code** moves a phone to another server or device. Existing registered
phones retain their device keys and default SMS grant.

## 3. Send and receive SMS

```sh
curl "$SIMP_URL/devices/$DEVICE_ID/send-sms" \
  -H "x-server-secret: $SERVER_SECRET" -H 'Content-Type: application/json' \
  -d '{"recipients":["+48123456789"],"message":"Gateway test","simNumber":1}'
# or: simp sms send "$DEVICE_ID" --recipients +48123456789 --message "Gateway test" --sim-number 1
```

**Replace the example number with a recipient who agreed to this test before
running it.** The API creates SMS records and queues signed commands. The phone
journals commands before submitting them to Android; repeated delivery does not
repeat a command. Carrier sent/delivered/failed callbacks update the SMS rows
and existing webhooks. A queue acceptance or `submitted` result is not proof of
delivery. Enable Receive SMS to forward inbound messages through WorkManager.
`simNumber` is a one-based slot; omitting it uses the saved preferred subscription
or Android's default. An unavailable requested SIM fails rather than switching.

A process death after claiming a command can produce `indeterminate`: inspect
SMS history/carrier status before making a new request. Do not automatically
reissue an indeterminate SMS or call under a new idempotency key.

### MMS

Add `attachments` to `send-sms` to send one MMS per recipient
([contract](../spec/modules/sms/README.md#mms)):

```sh
curl "$SIMP_URL/devices/$DEVICE_ID/send-sms" \
  -H "x-server-secret: $SERVER_SECRET" -H 'Content-Type: application/json' \
  -d "{\"recipients\":[\"+48123456789\"],\"message\":\"Photo\",\"attachments\":[{\"contentType\":\"image/jpeg\",\"name\":\"photo.jpg\",\"data\":\"$(base64 < photo.jpg | tr -d '\n')\"}]}"
# or: simp sms send "$DEVICE_ID" --recipients +48123456789 --message "Photo" --attach photo.jpg
```

The phone downloads the attachments from the server, checks the carrier's MMS
size limit and sends through Android's MMS service. MMS needs mobile data for
the SIM even on Wi-Fi; when Android reports data off, SIMP shows "MMS needs
mobile data" on its main screen and as a notification. A sent MMS reports `sent`
or `failed`, never `delivered`.

Inbound MMS are downloaded by the phone's default SMS app (Google Messages or the
vendor app; keep its auto-download setting on). SIMP then forwards each new one
through `receive-sms`; read attachments with `GET /devices/{id}/media/{mediaId}`
(`simp sms media "$DEVICE_ID" "$MEDIA_ID" --out photo.jpg`).
MMS already on the phone when forwarding starts are not sent.

### Outgoing SMS rate-limit unsealing (`sms.unseal`)

Stock Android (`SmsUsageMonitor`) shows a system confirmation dialog whenever a
single app sends more than `30` SMS messages within `30` minutes (`1800000` ms).
Once SIMP's built-in Wireless-ADB privilege has been paired once on the phone
(granting `WRITE_SECURE_SETTINGS` and/or running the `uid 2000` broker — no PC
or USB cable needed), you can lift or restore those `Settings.Global` thresholds
(`sms_outgoing_check_max_count` and `sms_outgoing_check_interval_ms`, modeled on
[`unseal`](https://github.com/brokeboiflex/unseal)):

- **On-device:** open **SMS rate limit** from SIMP's main screen and tap **Unseal
  30-SMS limit** (`999,999` SMS per `1` ms) or **Restore Android defaults**.
  `Settings.Global` persists across reboots; restart the phone once (or tap
  **Reboot phone to apply** when the `uid 2000` broker is active) so
  `com.android.phone` reloads `SmsUsageMonitor`.
- **Remotely (`sms.unseal`):** turn on **Allow remote SMS limit changes** (and
  optionally **Allow remote reboot**) in **SMS rate limit** on the phone, then
  run:

```sh
simp sms unseal "$DEVICE_ID" --wait-ms 5000
# Restore stock Android 30-SMS / 30-minute defaults:
simp sms unseal "$DEVICE_ID" --no-enabled --wait-ms 5000
```

Live status and active thresholds are reported under `health.sms` in
`simp devices capabilities "$DEVICE_ID"` ([contract](../spec/modules/sms/README.md#outgoing-sms-rate-limit-unsealing-smsunseal)).

## 4. Enable SIP voice

1. Enable SIMP's built-in **Privileged access** (`uid 2000` Wireless-ADB broker)
   from SIMP's main screen — no separate Shizuku app, PC, or USB cable required:
   - Complete the 4-step **Auto-start** checklist in **Privileged access**
     (`PrivilegedSetupActivity`): turn on Developer options + Wireless debugging,
     pair via the 6-digit notification prompt (or manual port + code fallback),
     and let SIMP start `SimpBrokerMain` (`uid 2000`) and self-grant
     `WRITE_SECURE_SETTINGS`, `ACCESS_RESTRICTED_SETTINGS`, and
     `adb_allowed_connection_time=0`.
   - Once all 4 steps are green (`Ready · Auto-start after reboot armed`), SIMP
     auto-starts its `uid 2000` broker on Wi-Fi after reboots and updates. Once
     bound, SIMP restores `adb_wifi_enabled = 0` while keeping `adb_enabled = 1`
     and `adb_allowed_connection_time = 0` so Android `init` keeps `adbd`'s
     cgroup alive without leaving Wireless debugging open on Wi-Fi.
   - **Optional fallback**: external [Shizuku](https://shizuku.rikka.app/guide/setup/)
     v13+ remains supported automatically if you prefer it over the built-in
     broker (note the MediaTek Shizuku 13.6.0 issue below; official 13.5.4 works
     on the tested Android 14 phone).
2. On SIMP's main screen, tap **Set up** next to Voice calls and turn on
   **Use voice calls**. Follow the three steps: allow phone access, set SIMP as
   the default phone app, and verify privileged access (built-in Wireless-ADB
   broker or Shizuku). Done steps show a check.
3. Grant `voice` on the server with `PATCH /devices/{id}/capabilities` and body
   `{"scopes":["sms","voice"]}` using server credentials, unless enrollment
   already included it (`simp devices scopes "$DEVICE_ID" --scopes sms --scopes voice`).
   Check `GET /devices/{id}/capabilities` (`simp devices capabilities`) for current health.
4. Send the PBX settings from the server with `voice.configure`
   (`simp voice configure "$DEVICE_ID" --host pbx.example --username … --password …
   --inbound-number 1000`; TLS port defaults to 5061). The phone has no SIP form.
   Wait for “SIP registered” in its voice screen.
5. Complete the two-way acceptance checks below. A static audio preflight leaves
   `audioVerified:false` intentionally; actual audio is not proven by route names.

Privileged broker authorization alone does not prove that voice audio routing
works on a vendor image. If you use the external Shizuku fallback rather than
SIMP's built-in Wireless-ADB broker, note that Shizuku 13.6.0 has an
[upstream MediaTek startup issue](https://github.com/RikkaApps/Shizuku/issues/1198):
`ShizukuServiceStarter` logs a `LoadedApk.makeApplicationInner` null-pointer
exception before the app's broker runs. This was reproduced on the connected
Android 14 phone; SIMP's built-in Wireless-ADB `uid 2000` broker avoids this
issue completely, and official Shizuku 13.5.4 also starts SIMP's broker on that
phone (neither replaces two-way call verification or guarantees other vendor
images). A Shizuku version replacement may require reinstalling Shizuku,
restarting its server and granting SIMP access again. SIMP reports a startup
error after 35 seconds and retries; do not interpret a running privileged
binder as a passed audio preflight.

The SIP service must use a hostname-matching certificate trusted by Android, SIP over
TLS, and SDES SRTP (`AES_CM_128_HMAC_SHA1_80`). Do not disable certificate
validation. Codecs are G.722, G.711 A-law and mu-law, with 20 ms packets. Keep
media anchored at the SIP service; enable symmetric RTP, contact
rewriting and rport when phones are behind NAT. The phone needs IPv4 connectivity
and UDP reachability to the PBX's advertised RTP address. ICE/TURN and arbitrary
NAT traversal are not implemented; use a reachable PBX or VPN. Audio stops on
30 seconds without received media. SIP setup has a 60-second bound. When the
phone's network returns, SIMP reconnects and re-registers SIP at once; repeated
registration failures back off up to 5 minutes.

For wideband speech, enable and prefer G.722 in the operator softphone and use
a 16 kHz or higher audio source. Forcing G.711 or feeding an 8 kHz prompt limits
clarity even when no packets are lost. G.722 carries 16 kHz audio despite its
historical `G722/8000` RTP clock label ([RFC 3551, section 4.5.2](https://www.rfc-editor.org/rfc/rfc3551.html#section-4.5.2)).
Verify the complete cellular call by listening; SIP codec negotiation alone
does not establish the carrier leg's audio bandwidth.

For outgoing cellular calls, SIMP prepares the phone's audio after the SIM call
becomes active and before connecting SIP. Capture is drained during setup and
is not saved for later playback. Incoming cellular calls still wait for the
SIP party to answer before answering the SIM; verify their startup separately.

> **Voicemail / Answering Machine Detection (AMD):** Carrier voicemail boxes
> (e.g., *"po sygnale nagraj wiadomość"*) and operator announcements answer
> outgoing calls identically to a human, so Android Telecom and SIMP emit
> `voice.call` with `state: "active"`. SIMP does not include built-in AMD —
> outbound voice agents (raw PCM or SIP) must handle voicemail detection in the
> consuming media/AI pipeline (for example, waiting briefly for callee speech
> before pitching and calling `voice.hangup` when voicemail is detected).

[Flexisip setup](../server/flexisip/README.md) provides the selected lightweight
proxy, authentication and encrypted-media relay, with deployment and test commands.
Incoming SIM calls ring the configured PBX destination; the SIM is answered only
after the PBX answers. For outgoing calls, send the phone a PBX INVITE containing
`X-GSM-Forward: +international-number`, or make the international number its SIP
request destination. SIP TLS/SRTP is mandatory in both directions.

The REST alternative queues the cellular call and then rings `sipTarget`:

```sh
curl "$SIMP_URL/devices/$DEVICE_ID/commands" \
  -H "x-server-secret: $SERVER_SECRET" -H 'Content-Type: application/json' \
  -d '{"type":"voice.dial","params":{"number":"+48123456789","mode":"sip","sipTarget":"1000","simNumber":1},"idempotencyKey":"my-call-001"}'
# or: simp voice dial "$DEVICE_ID" --number +48123456789 --mode sip --sip-target 1000 --sim-number 1 --idempotency-key my-call-001
```

This places a real SIM call. Use a fresh key for each intended call and reuse it
only when retrying that same request. Read `GET /commands/{commandId}` under the
device path for the dispatch result and `GET /events?after=0` for call state.
`voice.hangup` and `voice.dtmf` require the current `callId`; stale IDs are refused.

## Raw audio integration

Use `mode:"raw"` with `voice.dial`, or `voice.answer` with an incoming `callId`.
SIP configuration is unnecessary. Local voice consent, an active `uid 2000`
privileged broker (built-in Wireless-ADB broker or optional Shizuku fallback),
and an active control WebSocket are still required. Once a `voice.call` event
reports `active` in raw mode, a trusted backend consumer opens:

```text
wss://your-host/devices/DEVICE_ID/audio/CALL_ID
x-server-secret: your-server-secret
```

The phone attaches with its own device key. Each binary message is exactly 320
bytes: PCM16 little-endian, mono, 8000 Hz, 20 ms. Send one frame every 20 ms and
consume frames as they arrive. One consumer is allowed per call. Queues are
bounded and old audio is dropped; it is never stored as a recording. A missing
consumer/audio timeout ends the call. Browser clients need a trusted backend
bridge because browser WebSocket APIs cannot supply these credential headers.
The API does not encode Opus, implement WebRTC, or supply an AI agent itself.

## Notifications, signals & webhooks

Both Phase 2 providers are off by default and require explicit local consent on
the phone plus the matching server scope grant; server grants never silently
enable local toggles or Android permissions.

1. **Notifications** ([spec](../spec/modules/notifications/README.md)): on
   SIMP's main screen, tap **Set up** next to **Notification mirroring**, enable
   the local switch, and grant Android **Notification Access** in system
   settings. Grant `notifications` on the server
   (`simp devices scopes "$DEVICE_ID" --scopes sms --scopes notifications`).
2. **Signals & logs** ([spec](../spec/modules/signals/README.md)): tap **Set up**
   next to **Signals & logs**, enable the local switch, and grant only the
   runtime permissions you need (`READ_PHONE_STATE`/`READ_PHONE_NUMBERS` for
   SIM/radio telemetry, `READ_CALL_LOG` for `signals.call_log`, `READ_SMS` for
   `signals.sms_log`). Battery, network, and device status work without
   dangerous permissions; missing log permissions fail only the corresponding
   log command. Grant `signals` on the server
   (`simp devices scopes "$DEVICE_ID" --scopes sms --scopes signals`).
3. Confirm readiness in `GET /devices/{id}/capabilities`
   (`simp devices capabilities`) and subscribe to push webhooks if needed:

```sh
simp signals status "$DEVICE_ID" --idempotency-key sig-001
simp notifications list "$DEVICE_ID" --idempotency-key notif-001
simp notifications configure "$DEVICE_ID" --deny-packages com.example.noisy --idempotency-key cfg-001
simp webhooks create \
  --delivery-url https://example.com/simp-hook \
  --signing-secret "$HOOK_SECRET" \
  --events notifications.posted --events notifications.removed --events signals.status
```

### Quirks & operational notes

- **Shared 500-event ring buffer**: `GET /devices/{id}/events` retains at most
  the latest 500 events per device across all six event types (`voice.call`,
  `voice.health`, `notifications.posted`, `notifications.removed`,
  `signals.status`, `screen.session`), and adapters may compact older history sooner to stay
  within `device_state` headroom (such as Firestore's 1 MiB document limit). On
  noisy phones, subscribe via `POST /webhooks` — webhook fan-out enqueues on
  ingest before ring eviction — and restrict mirrored apps with
  `notifications.configure` (`allowPackages` / `denyPackages`).
- **Webhook delivery loop**: Hosts must call `sender.startWebhookDelivery()` on
  boot to deliver both SMS (`message.*`) and device-event webhooks
  ([webhooks spec](../spec/webhooks.md)). The reference hosts
  (`server/src/main.ts`, `sdk/js/example/server.ts`, and `simp-mcp` in host
  mode) start this loop automatically.
- **Android 14+ Background Activity Launch (BAL) on `notifications.action`**:
  Inline replies (`RemoteInput`) and broadcast/service actions (such as "Mark as
  read" or "Archive") execute reliably while SIMP is backgrounded. Button
  actions whose `PendingIntent` launches a foreground `Activity` can be blocked
  by Android 14+ BAL restrictions unless the target app opts in.

## Reboot & unattended operation

### In-app reboot hardening

- **`BootCompletedReceiver`** (`android:exported="false"`) handles
  `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED` (app upgrades), and
  `QUICKBOOT_POWERON`, restarting `StickyNotificationService` (or falling back
  to `GatewayRuntime.connect()` if background foreground-service start is
  blocked) whenever the gateway is enabled.
- **`SimpNotificationListenerService.onListenerConnected()`** provides an early
  boot bootstrap when Notification Access is enabled, starting
  `GatewayRuntime` and `StickyNotificationService` as soon as Android binds the
  listener after unlock (ahead of `BOOT_COMPLETED`).
- **`GatewayRuntime` `ConnectivityManager.NetworkCallback`** resets backoff and
  reconnects or pulls immediately when Wi-Fi or LTE comes up after boot.
- **`DeviceBootSyncWorker`** runs via WorkManager (`NetworkType.CONNECTED`,
  exponential backoff) to sync the refreshed FCM token and app version after
  boot or app update once the network is available.
- **`GatewayWatchdogWorker`** runs every 15 minutes as a WorkManager safety net
  to revive an offline gateway after process kills; on Android 14+ it catches
  `ForegroundServiceStartNotAllowedException` (`IllegalStateException` /
  `SecurityException`) safely and falls back to `GatewayRuntime.connect()`.
- **BFU-safe guards**: Boot receivers, workers, and the notification listener
  check `SimpUtils.isUserUnlocked()` before touching credential-encrypted (`CE`)
  `SharedPreferences` and do not set `directBootAware`, preventing CE-storage
  crashes during Before First Unlock (BFU).

### Required one-time OEM / Android 14 / HyperOS settings

- **Screen Lock**: set to **None** or **Swipe** for unattended boots.
  PIN/pattern/password-locked phones boot into BFU and withhold
  `BOOT_COMPLETED`, CE `SharedPreferences`, `NotificationListenerService`, and
  WorkManager until manually unlocked.
- **OEM Background Autostart**: turn **Autostart** / **Background autostart**
  **ON** for SIMP (required on HyperOS/MIUI and similar vendor ROMs).
- **Battery & unused-app rules**: set Battery Saver to **No restrictions** and
  disable **Pause app activity if unused**.
- **Lock in Recents**: lock SIMP in the Recents switcher so memory cleaners do
  not force-stop it. A force-stopped app receives zero broadcasts
  (`BOOT_COMPLETED`, SMS) and zero FCM wakes until manually opened.

### Privileged `uid 2000` broker across reboots (`voice`, `ui`, `screen`, `data`)

SMS, notifications, signals, and standard Accessibility `ui` / Contacts `data`
recover automatically across reboots without `uid 2000`. On Android 11+ (API
30+), SIMP's built-in **Privileged access** screen (`PrivilegedSetupActivity`)
provides a self-verifying **4-step Auto-start checklist** (status-dot readiness
card + `X of 4 steps complete`):

1. **Enable Wireless debugging** (plus `"USB debugging (Security settings)"` on
   MIUI/HyperOS devices with `com.miui.securitycenter`).
2. **Pair Wireless debugging** once on-device via SIMP's inline notification
   `RemoteInput` (or manual port & 6-digit code).
3. **Start built-in privileged broker** (`SimpBrokerMain`, avoiding Shizuku
   13.6.0's MediaTek `UserService` crash and requiring no second APK).
4. **Verify auto-start after reboot** (`WRITE_SECURE_SETTINGS` self-grant +
   `Auto-start after reboot` switch). Once all 4 checks show green `✓`
   (`Ready · Auto-start after reboot armed`), SIMP automatically toggles
   `adb_wifi_enabled` `0 -> 1 -> 0` on `BOOT_COMPLETED` and
   `MY_PACKAGE_REPLACED` when trusted Wi-Fi reconnects (with None/Swipe screen
   lock for unattended boots, or right after first unlock on PIN/password
   devices).

Fallback alternatives when on-device Wireless debugging is unavailable (e.g.
Android 7–10 or Wi-Fi-less cellular-only deployments):

1. **Rooted dedicated gateway phone** (Magisk / KernelSU) with external Shizuku
   starting automatically offline on boot.
2. **USB-tethered host watcher** running `adb wait-for-device` after USB
   reconnect to start external Shizuku (`start.sh` on 13.5.4, `libshizuku.so`
   on 13.6+).

## Acceptance on each phone/vendor image

| Check | Passing evidence |
| --- | --- |
| Enrollment/reconnect | Device appears online; restart the backend and see the same phone reconnect without re-enrollment |
| SMS | One agreed test SMS arrives, its status updates, an inbound reply reaches the backend, and requested SIM is correct |
| MMS | One agreed test MMS with an image arrives intact and reports `sent`; an inbound MMS reaches the backend with its image and text |
| Outgoing voice | PBX-to-SIM call has intelligible audio in both directions for at least 60 seconds; DTMF and hangup work |
| Incoming voice | SIM-to-PBX call rings, answers only when the PBX answers, and has two-way audio |
| Notifications | `notifications.list` mirrors active third-party notifications (excluding SIMP itself); `notifications.posted`/`removed` arrive via `/events` and webhooks; `dismiss`, `configure`, and non-BAL `action` behave as specified |
| Signals & logs | `signals.status` returns real battery/network/SIM/device telemetry, live transitions emit `signals.status` events/webhooks, and `call_log`/`sms_log` paginate cleanly with `(since, afterId)` |
| Webhooks & socketless wake | HMAC-signed webhook deliveries verify against `X-Anytech-Signature` with zero duplicate redeliveries; against an HTTP-only host, FCM `{simpWake:"1"}` wakes the idle phone and completes queued commands |
| Reboot & recovery | `adb reboot` (with Screen Lock None/Swipe and OEM autostart) and `adb install -r` auto-reconnect `online: true` without opening SIMP; repeat calls do not stick mute/audio; network cut, privileged-broker/Shizuku stop, and gateway disable clean up owned calls; restarting the privileged broker (or Shizuku fallback) restores Voice automatically |

Also verify raw duplex audio if using that mode, screen-off behavior, and
dual-SIM routing if applicable. Record model, Android/build version, carrier,
transport and audio method with each result. Do not use emergency numbers for
testing. See [validation.md](validation.md) for the actual SMS, voice, Phase 2,
reboot, and hardware checks and remaining acceptance work.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| Registration/FCM fails | Matching Firebase project/package, real google-services.json, reachable server URL, unused enrollment token |
| SMS queued but silent | Gateway enabled, compiled SMS provider, scope, Android permission, foreground service, command result and SIM availability |
| SMS reports generic failure | Confirm SIM activation, outgoing SMS service and credit; inspect any reported radio error. A submitted command is not delivery, and the generic code alone does not identify the carrier cause |
| Voice waiting for setup | Local enabled switch, default phone role, phone permissions, built-in Privileged access broker (or optional Shizuku fallback) running/authorized, server voice grant |
| SIP registration fails | PBX hostname/certificate trust, TLS port, credentials, network and PBX contact/auth configuration |
| Silent or one-way call | Actual vendor call routing, negotiated codec, SRTP, PBX RTP/NAT/firewall settings; route presence alone is insufficient |
| Notifications missing or listener disconnected | Local Notification mirroring switch, Android Notification Access in system settings, server `notifications` grant, `allowPackages`/`denyPackages` filter, and SIMP's own-package exclusion |
| `notifications.action` ignored in background | Android 14+ BAL can block `PendingIntent`s that launch a foreground `Activity`; prefer `RemoteInput` replies or broadcast/service actions |
| Signals log queries fail or events missing | Local Signals & logs switch, server `signals` grant, and `READ_CALL_LOG`/`READ_SMS`/`READ_PHONE_STATE` permissions; if `/events` misses items on a noisy phone, subscribe via `/webhooks` (500-event ring buffer) and add `denyPackages` |
| Webhooks never fire | Host calls `sender.startWebhookDelivery()` on boot, subscription `isActive: true`, exact event names match; inspect `GET /webhooks/notifications` (`simp webhooks notifications`) |
| Offline after reboot | Screen Lock set to None/Swipe (not PIN/BFU), OEM Background Autostart ON, Battery Saver "No restrictions", and app not force-stopped; for privileged features (`voice`, `screen`, `ui` wake/stealth, `data` background clipboard/files/apps), verify all 4 steps in SIMP's built-in **Privileged access** Wireless-ADB checklist are green (so `SimpBrokerMain` auto-starts on trusted Wi-Fi after reboot), or restart external Shizuku if using the Shizuku fallback |

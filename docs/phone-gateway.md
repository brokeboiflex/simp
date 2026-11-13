# Use Android phones for SMS and VoIP

The implementation covers roadmap Phases 0 and 1. **Outgoing SMS delivery is
confirmed on the connected phone, and the recipient accepted prompt and echo
quality on the latest short outgoing SIM/PBX call as "clear enough."** Incoming
flows and long-duration stability remain unverified. Compilation, preflight and
simulated protocol tests are not carrier or hardware certification.
The current evidence is in [validation.md](validation.md).

## Device requirements

| Capability | Requirements | What can prevent it |
| --- | --- | --- |
| SMS send/receive/status | Android 7+ (API 24), working SIM with SMS service, Google Play services/FCM, runtime SMS and phone-state permissions | Carrier restrictions, unavailable SIM, revoked permissions, vendor battery management |
| MMS send/receive | As SMS, plus MMS service on the SIM, mobile data allowed for the carrier's MMS APN, `RECEIVE_MMS`, and a default SMS app that downloads MMS automatically | Mobile data off, carrier MMS size limit, default SMS app with auto-download disabled |
| SIP or raw SIM audio | Android 11+ (API 30), all local voice consent steps below, usable telephony RX/TX or Android 13+ call-redirection implementation | Some vendor audio HALs expose routes but return silence or reject injection |
| Shizuku privilege | Shizuku v13+ with working UserService startup, running as shell or root, SIMP explicitly authorized | Debugging disabled, Shizuku killed, incompatible vendor framework, or phone reboot; start Shizuku again after reboot |
| Always-on operation | Gateway and background service enabled, network access to backend/PBX, vendor battery optimization exemption, continuous power | Force stop prevents wake delivery; Doze/OEM restrictions can interrupt sockets |
| SIM selection | An active, enabled subscription; explicit one-based physical SIM slot or an unambiguous Android default | eSIM/carrier restrictions or ambiguous dual-SIM defaults |

No model whitelist is used. SMS does not need Shizuku, root, or the default phone
role. Voice uses a shell-attributed Shizuku UserService, tries Android 13+
call-redirection audio, then direct telephony RX/TX routing. Later calls try the
route that last started first, saving the failed attempt's startup time. It fails with a
readiness/error message if the OS refuses. Ordinary microphone capture is not
used as a substitute for call audio. Unrooted Android 10 and older are SMS-only.
Devices without functioning Google Play services cannot complete the current
FCM registration flow. Emulators are useful for UI/backend work, not SIM audio.

Use a dedicated gateway phone: the voice provider needs the default phone app
role and supplies a basic local answer/hangup/dial UI. It supports one cellular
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
Use JDK 17, Android SDK 36, build-tools 36.0.0 and Bun.

```sh
tools/make-apk.sh --brand simp --features sms,voice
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

## 4. Enable SIP voice

1. Install and start [Shizuku](https://shizuku.rikka.app/guide/setup/) using wireless
   debugging or the ADB command shown by the installed Shizuku app. Version 13.6
   uses its native `libshizuku.so` starter; older versions use `start.sh`, so copy
   the command from your installed version. Restart it after each reboot: when
   voice has waited a minute for Shizuku, SIMP shows the step on its main screen
   and as a notification whose button opens Shizuku. On Android 13+, Shizuku 13.6
   can start itself on trusted Wi-Fi, but see the MediaTek issue below.
2. On SIMP's main screen, tap **Set up** next to Voice calls and turn on
   **Use voice calls**. Follow the three steps: allow phone access, set SIMP as
   the default phone app, and start and allow Shizuku. Done steps show a check.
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

Shizuku authorization alone does not prove that its audio service can start.
Shizuku 13.6.0 has an [upstream MediaTek startup issue](https://github.com/RikkaApps/Shizuku/issues/1198):
`ShizukuServiceStarter` logs a `LoadedApk.makeApplicationInner` null-pointer
exception before the app's broker runs. This was reproduced on the connected
Android 14 phone. Official 13.5.4 successfully starts SIMP's broker and passes
audio preflight on that phone; this is not two-way call verification or a guarantee
for other vendor images. A version
replacement may require reinstalling Shizuku, restarting its server and granting
SIMP access again. SIMP reports a startup error after 35 seconds and retries;
do not interpret a running Shizuku binder as a passed audio preflight.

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
SIP configuration is unnecessary. Local voice consent, Shizuku and an active
control WebSocket are still required. Once a `voice.call` event reports `active`
in raw mode, a trusted backend consumer opens:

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

## Acceptance on each phone/vendor image

| Check | Passing evidence |
| --- | --- |
| Enrollment/reconnect | Device appears online; restart the backend and see the same phone reconnect without re-enrollment |
| SMS | One agreed test SMS arrives, its status updates, an inbound reply reaches the backend, and requested SIM is correct |
| MMS | One agreed test MMS with an image arrives intact and reports `sent`; an inbound MMS reaches the backend with its image and text |
| Outgoing voice | PBX-to-SIM call has intelligible audio in both directions for at least 60 seconds; DTMF and hangup work |
| Incoming voice | SIM-to-PBX call rings, answers only when the PBX answers, and has two-way audio |
| Recovery | Repeat calls without stuck mute/audio; network interruption, Shizuku stop and gateway disable terminate owned calls and release resources |

Also verify raw duplex audio if using that mode, screen-off behavior, a reboot
followed by Shizuku restart, and dual-SIM routing if applicable. Record model,
Android/build version, carrier, transport and audio method with each result.
Do not use emergency numbers for testing. See [validation.md](validation.md)
for the actual SMS attempts, hardware checks and remaining acceptance work.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| Registration/FCM fails | Matching Firebase project/package, real google-services.json, reachable server URL, unused enrollment token |
| SMS queued but silent | Gateway enabled, compiled SMS provider, scope, Android permission, foreground service, command result and SIM availability |
| SMS reports generic failure | Confirm SIM activation, outgoing SMS service and credit; inspect any reported radio error. A submitted command is not delivery, and the generic code alone does not identify the carrier cause |
| Voice waiting for setup | Local enabled switch, default phone role, phone permissions, Shizuku running/authorized, server voice grant |
| SIP registration fails | PBX hostname/certificate trust, TLS port, credentials, network and PBX contact/auth configuration |
| Silent or one-way call | Actual vendor call routing, negotiated codec, SRTP, PBX RTP/NAT/firewall settings; route presence alone is insufficient |

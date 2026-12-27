# Phase 0–6 validation

Updated 2026-12-25. Phases 3 (`ui`), 4 (`screen`), and 5 (`data`), the bundled
Wireless-ADB `uid 2000` privileged broker (`:privileged`), and Phase 6
multi-language SDKs (`sdk/js` `0.4.0`, `sdk/python` `0.4.0`, `sdk/go`, CLI/MCP
`0.3.0`, Android `1.3.0` / `versionCode 4`) passed live acceptance on the same
single-SIM Android 14 phone (`Xiaomi 23129RN51X`), covering automated 4-step
on-device Wireless-ADB pairing, hands-free `adb reboot` and `MY_PACKAGE_REPLACED`
`SimpBrokerMain` (`uid 2000`) auto-start without external Shizuku, fail-closed
local consent across all Phase 3–5 capabilities, full `ui`/`screen`/`data`
command and stream-pipe execution, 66-tool `simp-mcp` stdio, and live
TypeScript/Python/Go SDK wire and handset interoperability. See
[Phases 3–6 & Wireless-ADB broker acceptance](#phases-36--bundled-wireless-adb-broker-acceptance-2026-12-24).

Phase 2 (2026-12-16, `notifications` and `signals`, SDK `0.3.0`, CLI/MCP
`0.2.0`, Android `1.2.0` / `versionCode 3`) passed live acceptance on the same
single-SIM Android 14 phone, covering local consent fail-closed, live health,
`signals` snapshots/transitions and call/SMS log sync, notification mirroring,
actions and filtering, device-event webhooks, socketless HTTP fallback with real
FCM wake, `adb reboot` survival, and live `simp-mcp` stdio. See
[Phase 2 acceptance](#phase-2-acceptance-2026-12-16).

Phase 0–1 (2026-10-29): a Flexisip 2.6.2 test instance runs on MergeDirect; the
reference control/SMS backend ran locally for these tests. An authorized SMS was
delivered on the replacement SIM and confirmed by its recipient. After fixing
outgoing audio startup and a G.722 buffer-ownership bug, the recipient accepted
the latest prompt and echo as "clear enough." That outgoing call lasted about
18 seconds; the recipient did not confirm whether they hung up. This establishes
acceptable audio on that short test, not long-duration stability or incoming
call acceptance. The other unverified flows are listed below.

Evening update, 2026-10-28: a person's inbound SMS reached the backend, and an
80-second incoming SIM call bridged to the PBX while the phone was in forced
Doze; the caller confirmed clear audio from about 2 seconds, every DTMF tone,
and the REST hangup. Reboot, Doze, backend-restart and Firestore (emulator)
checks passed, and release signing works with the owner's new keystore. A
mid-call Wi-Fi cut released the call cleanly and exposed a SIP re-registration
defect, now fixed and re-registering about 4 s after the network returns. Raw
audio first played nothing to the caller at 8 kHz; after moving it to the 16 kHz
path the caller heard it, and a mid-call Shizuku kill ended the call cleanly. The
replacement SIM has no credit, so outgoing calls now fail at the carrier. See
[Phase 1 acceptance, evening](#phase-1-acceptance-evening-2026-10-28).

## Implementation present

| Phase | Delivered |
| --- | --- |
| 0 | Modular Android core/providers/broker, SIMP naming, enrollment/scopes, signed durable commands, REST + WebSocket + FCM wake, transactional PostgreSQL/Firestore state, health/reconnect, branding/feature APK tooling |
| 1 SMS | Send/receive/status provider, original SIM selection and SMS callbacks, OTP body-fetch compatibility and notifications, shared command dispatcher |
| 1 voice | Local setup/consent, Shizuku audio broker and preflight, Telecom dialer/call lifecycle, SIP TLS + SRTP using MIT gsm2sip components, G.722/G.711, DTMF, raw PCM WSS, call cleanup |
| 2 | Notifications & signals: local consent, `NotificationListenerService` mirroring/filtering/listing/dismissal/actions, battery/network/SIM/radio status snapshots and transitions, cursor-based call/SMS log sync, device-event webhooks, CLI/MCP commands |
| `:privileged` | Bundled single-APK Wireless-ADB (`adb_wifi`) pure-JVM SPAKE2/TLS pairing, 4-step readiness checklist (`PrivilegedSetupActivity`), `SimpBrokerMain` `uid 2000` daemon, `WRITE_SECURE_SETTINGS` self-grant, and Wi-Fi-aware `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` auto-start (with external Shizuku v13+ fallback) |
| 3 | UI automation (`ui`): reboot-safe `SimpAccessibilityService` hierarchy snapshots (`compact`/`text`/`json`), z-ordered occlusion subtraction, selectors, taps, Unicode text entry, scrolling, multi-stroke gestures, wait conditions, Android 11+ headless WebP/JPEG screenshots, plus privileged sleeping-screen wake and `ui.service` stealth toggle |
| 4 | Live screen capture & input (`screen`): unmodified `scrcpy-server-v3.3.3` `uid 2000` bridge multiplexed over `/devices/{id}/screen/{sessionId}`, Annex-B `.h264`/`.h265` CLI recording, `screen.session` events/webhooks, and `@brokeboiflex/simp/screen` / `simp.screen` / `sdk/go/screen` codecs & clients |
| 5 | Device data & app management (`data`): `ContactsContract` CRUD, foreground + background `uid 2000` clipboard, `libsu:nio` + `truncateFile` filesystem access with lexical/canonical self-isolation and protected-root guards, `uid 2000` streaming APK install/uninstall with ZIP Central-Directory self-package protection, and zero-persistence `/devices/{id}/streams/{streamId}` HTTP pairing |
| 6 | Multi-language SDKs: full backend + typed client SDKs in TypeScript (`sdk/js`), Python (`sdk/python`), and Go (`sdk/go`) with PostgreSQL adapters, `scrcpy` screen codecs, and 3-language cross-SDK wire interop tests (Protobuf/gRPC deferred per `spec/evaluations/protobuf.md`) |

## Verified locally

- All four TypeScript workspaces pass `bun run typecheck`.
- Fifteen backend tests cover enrollment/auth isolation, scopes, expiry, idempotency,
  reconnect/results/events, raw PCM routing and revocation. A PGlite PostgreSQL
  test runs the actual schema and adapters through SMS queue/status/receive,
  plus concurrent state updates, rollback and durable idempotency. This is not a
  live external PostgreSQL server or carrier test.
- Twenty-four CLI tests in `cli/tests` run the `simp` commands over
  real HTTP against the reference gateway on PGlite: enrollment, device
  listing, scope revocation, SMS send/get/batch with the queued SIM slot,
  `DEFAULT_SIM_NUMBER`, spec-defined notification filters, voice commands
  whose output omits SIP credentials, idempotent dial retries, gateway errors
  (exit 1), usage errors before any request (exit 2, including an unreadable
  `--input` file), help, and the binary against an unreachable host. The notification-filter test failed until the
  reference route forwarded `webhookSubscriptionId` and `event`. An independent
  test pass then found, and new tests now cover: success reported for non-SIMP
  2xx responses, redirects that resent the server secret to another origin as
  a GET, an invalid-header secret echoed in errors, misspelled `--input` keys
  silently dropped, and config errors exiting 1 instead of 2. The redirect and
  envelope tests fail without their fixes. The same pass found gateway and SDK
  defects, now fixed with spec rules and tests: webhook responses returned the
  signing secret (now write-only); an uppercase device ID reached separate
  grants, events and idempotency state; a missing device or webhook returned
  `200 null`; SIM slot 9 and comma-joined recipients were accepted and left
  `pending` rows; bulk sends silently ignored bad entries and SIM slots;
  messages the gateway could not queue stayed `pending` without
  `message.failed`; and a `receivedAt` of the Unix epoch, or an ISO string
  over HTTP, was stored wrongly. The secret, case and epoch tests fail without
  their fixes.
- Four MCP tests (41 assertions) in `simp-mcp/tests` check that the tools are
  exactly the CLI commands (keeping every earlier tool name except
  `voice_command`, now one tool per voice type), that a tool returns the CLI's
  output byte for byte, and that rejections, misspelled arguments and non-SIMP
  responses come back as tool errors. Two
  config tests cover `SIMP_MCP_GATEWAY_URL` wrapper mode. A stdio run of
  `bin/simp-mcp.ts` in wrapper mode listed 30 tools and answered
  `create_enrollment` and `get_health`. (Both the CLI and `simp-mcp` stdio were
  later exercised live against the phone; see [MMS](#mms-2026-11-11) and
  [Phase 2 acceptance](#phase-2-acceptance-2026-12-16).)
- Three Firestore adapter tests (17 assertions) in `simp-mcp/tests` repeat the
  state-store, one-use enrollment, concurrent-retry and SMS REST contracts
  against the Firestore emulator. They skip unless `FIRESTORE_EMULATOR_HOST` is
  set. The emulator does not enforce composite indexes or production rules.
- Twenty-four Android JVM tests cover signed commands, wrong key/target/tampering,
  an independent libSRTP ciphertext vector, replay/tamper rejection, sequence
  rollover, RTP extensions/truncation, G.711 mu-law samples, all 256 A-law decoder
  values against FFmpeg, and playout timing through scheduling jitter, stalls
  and variable packet duration. Four tests cover 8/16 kHz PCM conversion,
  continuity across packets, and 20-ms frame sizes for G.722/G.711 at both
  hardware rates. Two tests reproduce retained G.722 packets being overwritten
  and shorter packets containing stale trailing samples, using independent
  FFmpeg PCM fixtures; both failed before the decoder fix and pass afterward.
  Six tests cover RFC digest authentication, proxy challenges,
  repeated Via/Record-Route headers, loose/strict routing, transaction ACKs,
  registration identity and preserved cellular caller ID. The combined APK
  was rebuilt and installed on the connected dev app after these changes.
- Combined, SMS-only and voice-only debug APKs compile. Packaged manifest checks
  confirm SMS-only has no CALL_PHONE or Shizuku permission and voice-only has no
  SEND_SMS, RECEIVE_SMS or READ_SMS permission.
- OpenAPI validates. Existing operation-ID warnings and the validator's 2xx
  expectation for the legitimate HTTP 101 WebSocket routes (two at Phase 1–2:
  `/socket` and `/audio/{callId}`; three from Phase 4 onward with
  `/screen/{sessionId}`) remain warnings.

## Connected hardware

| Observation | Result |
| --- | --- |
| USB debugging | Authorized |
| Device model | `23129RN51X` |
| Android | 14, API 34 |
| Android application ABI | `armeabi-v7a` (32-bit) |
| Static audio policy | TELEPHONY_RX and TELEPHONY_TX both exposed |
| Shizuku | User authorized SIMP in v13.6.0, but its UserService crashed in the vendor's `LoadedApk.makeApplicationInner` before SIMP code ran. Official, signature-verified v13.5.4 is installed, running as shell UID 2000, and authorized again by the user; SIMP's audio broker starts successfully |
| Separate development app | `com.vernu.sms.dev` installed; MainActivity launch returned success, process remained alive, no AndroidRuntime startup exception |
| Screen/UI verification | User unlocked the phone; Android reported SIMP MainActivity resumed. No screenshot-based visual acceptance claimed |
| SMS readiness | SEND_SMS, READ_SMS, RECEIVE_SMS and READ_PHONE_STATE remain granted; the backend reports SMS permission ready. On 2026-10-28 the replacement T-Mobile SIM is loaded in slot 2 and registered on LTE with voice and SMS service; slot 1 is absent |
| Original carrier SMS attempt | On 2026-10-26 at 13:15:55 CET, the original Orange SIM returned `RESULT_ERROR_GENERIC_FAILURE` (1). The user confirmed it needed activation or credit |
| Replacement SIM delivery | On 2026-10-28, one authorized `SIMP gateway test` SMS used T-Mobile in slot 2. Backend timestamps: requested 11:58:44 UTC, sent 11:58:45 UTC, delivered 11:58:46 UTC. The recipient confirmed receipt. SMS ID `0cf0ba77-b7b0-4790-b216-9b85e41b1355` |
| Local voice consent | Voice enabled, CALL_PHONE/READ_PHONE_STATE/ANSWER_PHONE_CALLS/READ_PHONE_NUMBERS granted, and `com.vernu.sms.dev` is the default dialer |
| Live audio preflight | Signed `voice.preflight` succeeded with UID 2000, Android 34, `telephonyRx:true`, `telephonyTx:true`, `callRedirection:true`, and `supported:true`. `audioVerified:false` remains: preflight does not certify real-call quality, and the vendor's redirection track failed despite its advertised support |
| Real SIP/cellular audio | Nine authorized outgoing test calls used SIM 2 and Flexisip. Two startup failures were fixed; calls three through eight stayed connected for the test client's 35-second duration. Early hardware preparation removed the previous startup gap, but call eight still degraded with prompt and echo played separately. A G.722 buffer-ownership defect was subsequently reproduced and fixed. The recipient accepted call nine's prompt and echo as "clear enough." That call lasted about 18 seconds; the early hangup's origin remains unconfirmed |
| Idle Shizuku recovery | With both SIM call states idle, stopping Shizuku removed the audio broker and cleared audio readiness. Restarting official v13.5.4 created a new broker and restored passed preflight automatically, without restarting SIMP or granting consent again |
| Firebase in development APK | Real `textbee-acd58` configuration downloaded with the existing Google Cloud CLI login, compiled and installed |
| Local backend connection | Phone enrolled against a dedicated local PostgreSQL 16 database and gateway through USB port forwarding; control WebSocket online |
| Signed commands on hardware | `voice.preflight`, `voice.configure`, `sms.send` and `voice.dial` completed on hardware. The replacement SIM produced separate sent/delivered SMS callbacks; voice events progressed through dialing, active and ended |
| FCM on hardware | Existing Google user ADC authenticated; FCM accepted a high-priority `simpWake` data message and Android logged the resulting foreground-service start at 12:29:30 CET |

The existing `com.vernu.sms` installation was not replaced. No permissions,
default phone role, or Shizuku authorization were granted silently. Enrollment
used the real REST API and the debug app's private settings through ADB, not the
interactive registration UI. Static route presence does not certify
capture/injection or actual hardware compatibility.

The Shizuku v13.6.0 crash matches [upstream issue 1198](https://github.com/RikkaApps/Shizuku/issues/1198).
Android blocked an in-place downgrade, including a data-retaining reinstall;
the Shizuku installation added for this setup was replaced with official
v13.5.4. SIMP's enrollment, settings, phone permissions and dialer role remain.
After renewed user consent, v13.5.4 started the broker successfully and its
live audio preflight passed. This confirms broker access and route availability,
not successful two-way call audio.
The development APK now bounds broker startup at 35 seconds, clears pending
state when Shizuku dies, and retries after a failed startup. Generic SMS failures
retain Android's optional radio error code in the existing error message. The
combined APK and Android core/voice JVM checks pass after these changes; the
updated APK is installed. Idle Shizuku stop/restart recovery passed on hardware.
The failed-start timeout path and richer radio error reporting have not yet
been exercised by another hardware failure. Normal SIP BYE cleanup has since
returned both cellular call states to idle and Android audio to MODE_NORMAL;
broker death during an active call remains unverified.

### Live voice findings on 2026-10-28

- The first call failed because `createPackageContext("com.android.shell")`
  inherited the system context's `android` operation package. Android AppOps
  rejected capture under UID 2000. The broker now creates an independent shell
  app context and verifies both operation-package and attribution identity.
- The second call exposed the vendor's call-redirection track returning
  `ERROR_DEAD_OBJECT` (-6) on its first write, despite reporting PLAYING. Startup
  now checks recording/playback state and writes one silence frame before
  accepting a route. This phone uses the existing direct TELEPHONY_RX/TX path.
- The third call negotiated PCMA/SRTP and stayed connected for 35 seconds, but
  the recipient reported heavy distortion in the generated prompt. The
  recipient subsequently clarified that the live echo was already clear on
  that call. Packet counters alone did not establish prompt quality.
- Playback previously waited up to 20 ms for each packet, inserted silence on
  timeout, and then immediately wrote late audio into a buffered IPC socket.
  It now starts with 60 ms of buffering and uses monotonic PCM-duration
  deadlines, preserving cadence through small jitter and avoiding catch-up
  bursts after a stall. The queue remains bounded.
- The fourth call (13:36:33–13:37:08 CET, call ID
  `6dc67e50-bd0a-4be3-b357-f78cd7a66202`) stayed connected for 35 seconds. The
  phone accepted 1,669 playback packets, dropped none, inserted four silence
  frames and reported zero AudioTrack underruns. Android confirmed routing to
  TELEPHONY_TX. PJSUA reported no incoming RTP loss and 2.254 ms average jitter.
  No RTCP receiver report was available for its outgoing stream, so those
  figures do not prove zero loss across the entire call. The recipient heard
  a cleaner prompt after the change, but described both versions of the prompt
  as compressed or poor-network quality.
- The first four calls deliberately restricted the independent test client to
  G.711/8 kHz, and its generated speech file was also downsampled to 8 kHz.
  The speech source had no clipped samples. SIMP already offers G.722 first;
  no phone-app codec change was needed. The existing G.722 decoder matched
  FFmpeg sample-for-sample on the generated speech, and the encoder matched
  every complete sample pair (FFmpeg padded the final unpaired source sample).
- The fifth call (14:00:59–14:01:34 CET, call ID
  `b25c6d9d-031b-4fd0-a717-191c699eb335`) negotiated G.722/SRTP. Android
  confirmed 16 kHz TELEPHONY_RX capture and TELEPHONY_TX playback. The phone
  received 1,680 playback packets, dropped two at its bounded queue, inserted
  13 silence frames and reported zero AudioTrack underruns. PJSUA reported
  zero incoming RTP loss and 3.688 ms average jitter. The recipient reported
  that both prompt and echo sounded better, but the prompt still had problems
  at the beginning. Its saved WAV starts speaking after about 7 ms, while
  PJSUA began media at 14:00:59.509 and SIMP reported active media at
  14:01:01.045. This startup gap is a plausible cause of the opening problem;
  it motivated the early hardware preparation exercised in the seventh call.
- The sixth call (14:35:22–14:35:57 CET, call ID
  `856dac86-f080-4875-bb3c-5f0dc197e87b`) used the identical 16 kHz WAV, SHA-256
  `9fa31042e27cc4fd72ffc44d49aab4525bcdcd536e7c95fdb0d192e1aad198ca`.
  Autoplay was disabled. SIP connected at 14:35:22.945, SIMP reported media
  active at 14:35:24.445, and the operator manually connected the file to the
  call at 14:35:43.504. The recipient's observed roughly 20-second pause was
  therefore test-operator delay, not a 20-second gateway startup. Live echo
  remained enabled throughout. The phone received 1,674 playback packets,
  dropped none, inserted eight silence frames and reported zero AudioTrack
  underruns. PJSUA reported no incoming RTP loss. The recipient confirmed a
  clear opening on the delayed prompt. This test isolates ongoing audio
  quality; it cannot establish that speech immediately on answer is preserved.
- The app now prepares and continuously drains the outgoing cellular call's
  audio devices before originating or answering SIP, then attaches the codec
  to those running devices. The 60-ms playout buffer starts at attachment;
  preparation does not accumulate captured speech for later playback. Hardware
  rate conversion preserves G.711 negotiation without reopening audio after
  SIP answers. Incoming cellular calls retain the existing answer order and
  have not received the same live startup verification.
- The seventh call (15:14:40–15:15:15 CET, call ID
  `65ce6b63-007a-4a6e-bc05-e987d7765389`) played the unchanged wideband WAV
  automatically on SIP media activation. On the phone's clock, hardware was
  ready at 15:14:40.185 and SIP media attached at 15:14:40.609. On the host's
  clock, PJSUA confirmed SIP at 15:14:40.869 and the backend received the active
  event at 15:14:40.928, approximately 59 ms later instead of the previous
  1.5 seconds. This is event timing, not a measured end-to-end audio latency.
  The phone received 1,745 playback packets, dropped five at the bounded queue,
  inserted 12 silence frames and reported zero AudioTrack underruns. PJSUA
  reported zero incoming RTP loss and 3.053 ms average jitter; its outgoing
  stream still had no RTCP receiver report. The recipient confirmed clear echo
  but described some prompt frequencies as sounding altered. The same saved
  WAV sounded clear when played locally, so a corrupt or audibly poor source
  file has not been established as the cause. Both SIM call states returned
  to idle and Android audio returned to MODE_NORMAL after the timed BYE.
- A loopback-only probe inspected the test client's actual G.722 output for
  the saved prompt, without involving a phone, microphone or remote account.
  All 800 packets had consecutive sequence numbers and 160-byte payloads.
  FFmpeg decoding preserved the prompt's timing and waveform: gain-adjusted
  correlation 0.99962, signal-to-error ratio 31.19 dB, no clipped samples.
  Decoded level was about 6 dB below the source; PJSIP documents its G.722
  [PCM level adjustment](https://docs.pjsip.org/en/2.17/api/generated/pjmedia/group/group__PJMED__G722.html).
  This does not measure the cellular path or certify perceived quality.
  An initial two-PJSUA local probe also exercised the receiver's jitter buffer;
  it was not used as a direct measurement of the sender's encoded output.
  The live test setup had mixed the WAV and returned audio at the same time,
  so the eighth test separated prompt playback from echo to check that
  possible feedback path. No real-call audio was recorded during these probes.
- The eighth call (15:35:52–15:36:27 CET, call ID
  `2b6e4753-c1f2-48fb-aba3-ee9d06683cc2`) played the unchanged prompt alone,
  disconnected it and enabled echo at 15:36:07.943. The recipient heard a clear
  opening followed by deterioration, including worse echo. Removing simultaneous
  playback therefore did not resolve the problem. The phone received 1,749
  packets, dropped none, inserted two silence frames and reported zero track
  underruns. PJSUA reported no incoming RTP loss and 2.874 ms average jitter.
  Both SIM states and Android audio mode returned to idle after BYE.
- The G.722 decoder returned the same mutable byte array for successive
  packets, while the asynchronous playback queue retained those arrays.
  Decoding could therefore overwrite queued or currently written audio without
  generating packet-loss or underrun counters. The array also retained its
  previous length when packet duration decreased. The vendored decoder now
  returns a caller-owned array of the exact sample count. Two tests first
  reproduced both failures, then passed against independent FFmpeg reference
  PCM after the fix. The updated combined APK and all 24 Android tests pass;
  the APK is installed. The recipient subsequently accepted prompt and echo
  quality on the ninth call as "clear enough."
- The ninth call (15:44:31–15:44:50 CET, call ID
  `d170f97d-3a84-4a6f-8927-b38a6545e530`) repeated the same prompt-then-echo
  sequence after the buffer fix, without changing the WAV, codec or server.
  Echo began at 15:44:46.971. The call ended with SIP 200 / Normal call clearing
  after approximately 18 seconds, before the client's 35-second limit. Asked
  whether prompt and echo stayed clear and whether they ended the call, the
  recipient replied "clear enough." This accepts the audio quality of that
  short test; it does not confirm who initiated hangup or sustained stability.
  The phone received 911 packets, dropped two, inserted eight silence frames
  and reported zero AudioTrack underruns. PJSUA reported no incoming RTP loss
  and 2.814 ms average jitter. Both SIM states returned to idle, Android audio
  returned to MODE_NORMAL, and the test endpoint unregistered and stopped.
  After APK replacement, Shizuku's first broker start failed to receive its
  server binder; SIMP's existing retry recovered automatically and a fresh
  preflight passed before this call, without restarting or reauthorizing apps.
- The independent endpoint was PJSUA 2.17, with verified SIP TLS, mandatory
  SDES SRTP and 20-ms packets. It used PCMA/8000 for the first four calls and
  G.722 with a 16 kHz version of the original speech source for calls five
  through nine. All prompts were rendered to local PCM WAV files before calls; no
  live text-to-speech generation or speech download was involved. It played
  the saved speech file and returned live received audio for an echo check
  (sequentially from call eight), with a 35-second automatic call limit.
  No call recording was enabled. The test client was unregistered
  and stopped afterward. The local gateway earpiece remains audible on this
  vendor's direct route; the broker mutes the physical microphone during media
  bridging and restores its previous mute state on cleanup.

The live local server uses Google's existing `authorized_user` ADC file; no
service-account key was created. The SDK delegates ADC discovery, refresh and
quota-project headers to `google-auth-library`, while retaining explicit
service-account email/private-key configuration. Typechecks, the 15 backend
tests and the configured combined APK build passed after this authentication
change. Android configuration and local credentials are ignored by Git.

The local gateway is `http://127.0.0.1:3000/` with `adb reverse tcp:3000 tcp:3000`.
The dedicated database container is `simp-local-postgres`, bound only to host
loopback on port 55436; its data is in the identically named Docker volume.
Private settings are in `server/.env`. The local server and USB forwarding must
remain running for this test setup. Hosting a backend is the integrator's job
and outside this repo's scope.

On 2026-10-28 the local database and gateway had stopped, and USB forwarding was
absent. They were restarted using the existing database, enrollment and private
configuration. The phone reconnected without re-enrollment. A signed
`voice.configure` changed the preferred voice SIM to slot 2, retained the
existing Flexisip account and succeeded. SIP digest registration over TLS 1.3
and a fresh signed `voice.preflight` both passed; `audioVerified` remains false.
SMS tests on the replacement SIM must explicitly use `simNumber: 2`.

MergeDirect's CRM is a separate application on the legacy SMS API, outside
this repo. It and its database were not changed.

### Phase 1 acceptance, evening 2026-10-28

Same phone, Android 14, T-Mobile SIM in slot 2, local gateway over USB, Flexisip
on MergeDirect. The caller and recipient was the same consenting test number as
the earlier calls. No call audio was recorded.

| Check | Result |
| --- | --- |
| Reboot | `adb reboot`: boot completed at 49 s; SIMP started itself and reconnected without re-enrollment at about 80 s, reporting "Install and start Shizuku". Starting official Shizuku 13.5.4 over ADB restored the broker, SIP registration and passed preflight 25 s later |
| Doze | Simulated unplug, screen off, forced deep idle for 3 minutes without a battery-optimization exemption: the control socket stayed online and a signed `voice.preflight` completed in 2.1 s. The control link is USB loopback here, so the SIP calls below are the Internet-path evidence |
| Backend restart | The gateway was restarted twice; the phone reconnected without re-enrollment and reported SIP ready 14 s later |
| Inbound SMS | Four T-Mobile welcome messages were stored as RECEIVED at 11:58:53 UTC. A person's "Inbound test" from the test number was received by Android at 18:00:49 UTC and stored 4 s later |
| SIP-originated outgoing | With the phone in forced Doze, the operator account dialled the international number through Flexisip's 302 redirection. The phone received the INVITE and started the SIM call within 1 s. The network ended it after 7 s with `CODE_USER_TERMINATED_BY_REMOTE` / Q.850 31 before the recipient's phone rang; the SIP leg ended 480 and the phone returned to idle. The SIM's welcome messages show an unloaded prepaid account at 0.99 zł per minute, so outgoing calls need a top-up before they can be retested |
| Incoming call 1 | Rang PBX `1000` and was answered. The SIM was answered 0.1 s after the PBX. The caller hung up after 17.5 s (`CODE_USER_TERMINATED_BY_REMOTE`) and reported about 5 s of silence before the prompt. Gateway timing: PBX 200 OK 53.88, SIM active 53.99, call-redirection route failed with `-6` at 54.83, direct telephony started 55.82, media attached 55.83 |
| Route preference | The broker now tries the audio route that last started first, then the other ([voice spec](../spec/modules/voice/README.md)). On this phone that skips the vendor's failing redirection attempt, about 0.85 s, on every call after the broker's first. The updated combined APK built and was installed; Android core/voice tests pass |
| Incoming call 2 | First call after the APK update, phone in forced Doze. PBX answer to media attach 2.07 s, including the redirection attempt the broker then stopped repeating. 80.2-second G.722/SRTP call: SIP RFC 2833 digits 1-2-3 and REST `voice.dtmf` 4-5-6 all reached Android Telecom as DTMF on the SIM call, and REST `voice.hangup` ended it at 80 s. The caller confirmed speech from about 2 s, all six tones, and the automatic end. PJSUA: zero incoming loss, 3.1 ms average jitter. Phone: 3,863 playback packets, 10 dropped, 49 silence frames, 5 underruns. Both SIM states idle, MODE_NORMAL and microphone unmuted afterwards |
| Incoming call 3 | 23:30 CET. PBX answer to media attach 2.07 s (the broker had restarted, so it retried redirection once more); the caller heard audio almost immediately. Wi-Fi was disabled 45 s into the call: within 0.3 s the phone sent BYE, ended the SIM call and stopped the audio route; both SIM states idle, MODE_NORMAL, microphone unmuted. The BYE could not reach the PBX over the dead connection, so the PBX leg lingered until the test client's own limit; operator softphones need a media timeout |
| SIP after network loss | Defect found on call 3: SIP never re-registered after Wi-Fi returned. While the network was down the TLS rebuild left no transport, and the receive thread exited for good, so every later REGISTER reply went unread. The receive loop now waits for the rebuilt stream. After a 10-minute outage that alone re-registered in 298 s, held by backoff accumulated while offline. The voice engine now starts a fresh SIP client and clears the REGISTER cooldown when the default network returns, unless a call is active or SIP is still registered. A 60-second Wi-Fi outage then re-registered about 4 s after Wi-Fi returned |
| Incoming call 4, raw | 00:15 CET. Backend `voice.answer` in raw mode took over the ringing PBX leg (PBX saw 487); the backend consumer attached at once. Uplink worked: it received 2,954 frames with speech levels. Downlink failed: the phone received all 2,954 returned frames (20 dropped) and its broker played 59 s at 8 kHz into the direct TELEPHONY_TX route, but the caller heard neither the 3-second tone nor the echo. Every audible incoming call used that route at 16 kHz. Raw mode now opens phone audio like SIP, 16 kHz first with 8 kHz fallback, and converts the unchanged 8 kHz wire frames; not yet retested on a call. The test's Shizuku kill matched no process (`pkill` uses the kernel name), so Shizuku-stop during a call was not exercised; the caller hung up after 61 s |
| Incoming call 5, raw | 00:25 CET, after the raw-audio change. Phone audio started at 16 kHz on the direct route with 8 kHz wire frames; the caller heard the 3-second tone. The consumer received speech-level uplink frames. Shizuku was killed by PID 45 s after the call became active and was confirmed gone; the call failed 0.2 s later, the audio socket closed, and both SIM states were idle with MODE_NORMAL and the microphone unmuted. Restarting Shizuku restored the broker, SIP registration and passed preflight 22 s later without reauthorization. Phone: 2,200 playback packets, 3 dropped, 5 silence frames |
| Outgoing from the PBX, 2026-10-29 | SIM topped up. With the phone in forced Doze, operator `1000` dialled the number through Flexisip's 302 redirection; the phone placed the SIM call and answered SIP once the recipient answered. 80.2-second G.722/SRTP call; REST `voice.dtmf` 4-5-6 was heard and REST `voice.hangup` ended it. PJSUA: 1.2% incoming loss, 7.7 ms average jitter. Defect: the SIP-side RFC 2833 digits never reached the SIM call. PJSUA offered telephone-event as payload 120, and the phone's answer always declared `9 8 0 101`, so the two sides disagreed on the DTMF payload number |
| SDP answer fix | Answers now list only offered formats under the offer's payload numbers (RFC 3264 §6.1). A JVM test reproduced `[9, 8, 0, 101]` against an offer of `9 120` before the fix and passes after; all 25 Android tests pass. Retest at 13:14: the phone answered `9 120`, all three SIP digits reached Android Telecom as DTMF, the recipient heard them about 14 s in, and REST hangup ended the 26.7-second call |
| Outgoing raw, 2026-10-29 | REST `voice.dial` in raw mode. The broker went straight to the direct route it had learned: audio started 0.87 s after the SIM call became active, against 1.53 s with the failing redirection attempt on the previous call. The recipient heard the tone and confirmed the echo. Revoking `voice` on the server 45 s in closed the media at once and ended the call; the phone sent no `ended` event, as [transport](../spec/core/transport.md) requires: revoking voice discards unsent voice events and the server refuses voice events without the grant. Restoring the grant brought SIP back 21 s later |
| Gateway switch off, 2026-10-29 | PBX-originated call, answered; the app's gateway switch was turned off through the real UI. The app disabled the device on the server, then stopped the gateway service; the phone sent BYE and the SIM call disconnected 0.1 s after the service stop began (13:38:46.7–46.9). Afterwards: both SIM states idle, MODE_NORMAL, microphone unmuted, broker stopped. Turning the switch back on restored control connection, SIP and passed preflight in 10.6 s |
| Wi-Fi ↔ mobile data | Wi-Fi off with mobile data enabled: LTE became the default network after 7 s and SIP re-registered over it 1 s later (new TLS 1.3 session). Wi-Fi back: the LTE TLS session aborted and SIP re-registered over Wi-Fi 5 s later. No call was active; media over LTE was not tested |
| Call over mobile data | Wi-Fi off, mobile data on: SIP moved to LTE in 1.7 s and a PBX-originated call ran over it in forced Doze. 25.5 s G.722/SRTP; recipient heard the echo throughout; PJSUA zero incoming loss, 5 ms average jitter; all three SIP DTMF digits reached the SIM call; REST hangup ended it. Wi-Fi returned automatically afterwards |
| Real Firestore, 2026-10-29 | With approval, the Firestore API was enabled in `textbee-acd58` and a Native-mode `(default)` database created in `europe-central2`. Deploying `firestore.indexes.json` exposed two defects: a single-field `webhook_notifications.createdAt` entry that Firestore rejects (which also breaks the documented `firebase deploy`), and no indexes for `listForBatch` or filtered `listNotifications`. Running every adapter query read-only against the empty database reproduced the gaps (6 of 14 queries passed). The corrected file defines 8 composite indexes; once built, 14 of 14 queries passed. `simp-mcp` now also accepts Application Default Credentials with `FIREBASE_PROJECT_ID`, as the PostgreSQL host does; three config tests cover file, ADC and missing credentials |
| Firestore host, live | `simp-mcp` on the real database through the existing Google login. The phone registered, came online and completed a signed command. With USB forwarding removed and the host restarted, a queued command made the host send an FCM wake; the phone logged its gateway service start 1.1 s later, and the command succeeded 5 s after forwarding returned. The phone's settings were restored byte-identical, and all 10 test documents were deleted, leaving the empty database and its indexes |
| Firestore host | `simp-mcp` against the Firestore emulator with a throwaway emulator-only key. Enrollment and registration succeeded; token reuse and a wrong device key returned 403. The phone's control socket came online in 4 s, a signed command succeeded, and its idempotent retry returned the same command. The phone's Postgres settings were then restored byte-identical and it reconnected. FCM wake, a real Firestore project and composite indexes were not exercised |
| Release signing | A new 4096-bit RSA keystore is stored privately outside the repository. A combined release APK built with a temporary HTTPS brand and verified as APK Signature Scheme v2 with that certificate (SHA-256 `ed5761…4d47`). Release lint failed on Play's target-API rule; that rule is disabled because SIMP is self-hosted only. The release package `com.vernu.sms` was not installed over the existing app. A shippable release still needs the deployed HTTPS backend URL in its brand |

The ninth outgoing call's cellular disconnect cause was no longer in the logs.
Incoming call 1 shows the same caller behaviour at the same point (about 17
seconds, during the start of the echo), which makes a hang-up by the person
likely but does not prove it for call nine.

### Shizuku setup alert, 2026-11-10

When voice is enabled and has waited 60 seconds on Shizuku, SIMP shows a card on
its main screen and a high-priority notification that names the missing step and
opens Shizuku (or its download page, or SIMP's voice setup). Tested on the same
Android 14 phone with the dev APK and official Shizuku 13.5.4:

| Check | Result |
| --- | --- |
| Shizuku killed while idle | Notification "Voice is off: start Shizuku" appeared 74 s later on the lock screen; the main screen showed the card and "Attention". Its button opened Shizuku |
| Reboot | Boot completed 23:32:29; the notification appeared at 23:34:01, without SIMP being opened |
| Shizuku restarted over ADB | The alert cleared 6 s later in both runs, once the audio broker restarted and passed preflight |

Missing Shizuku, 2026-11-11: Shizuku disabled and its server stopped. "Voice
needs Shizuku" appeared 70 s later; its button opened the Shizuku download page.
After re-enabling and starting Shizuku the alert cleared in 6 s. The outdated,
unauthorized and failed-broker alerts share this code but were not triggered on
hardware: they need an old Shizuku, a revoked authorization or a vendor startup
failure.

### MMS, 2026-11-11

Local reference gateway on PostgreSQL, the same Android 14 phone over USB, SIM 2
(T-Mobile.pl prepaid), Google Messages as the default SMS app, Wi-Fi and mobile
data on. One authorized MMS from the gateway SIM to its own number, sent with
`simp sms send --attach` (12,776-byte JPEG, text and subject):

| Check | Result |
| --- | --- |
| First attempt | Defect: the phone rejected the signed `mms.send` command as "Wrong command scope", because it required the type to start with its scope name. The phone now maps `sms.*` and `mms.*` to `sms` and `voice.*` to `voice`, as [transport](../spec/core/transport.md) now states; a JVM test covers the mapping |
| Send | After reinstalling, the phone ran the queued command (still within its 24 h expiry). Android's MMS service brought up the carrier's MMS APN alongside Wi-Fi, the MMS center accepted the PDU 1 s later, and the server recorded `sent` |
| Receive | The WAP push arrived; Google Messages downloaded the MMS 3.5 s after the send. SIMP forwarded it 14 s later, after its first 15-second scan: sender, text, subject and one `image/jpeg` attachment named `simp-mms-test.jpg` |
| Round trip | The attachment fetched with `simp sms media --out` has the same SHA-256 as the original file. One SENT and one RECEIVED row were stored, with no duplicate |

Second session, same setup. The carrier's MMS limit is 307,200 bytes:

| Check | Result |
| --- | --- |
| Too large, cannot shrink | 400 KiB of random bytes as `audio/mpeg`: `failed` with `MMS_TOO_LARGE` (410,184 against 307,200 bytes). Android's MMS service was never called |
| Mobile data off | `svc data disable` (data confirmed off; only the IMS network up). The MMS was still sent and received: this phone and carrier allow MMS with mobile data off, so `MMS_ERROR_DATA_DISABLED` and its alert cannot occur here. The mapping is covered by `MmsSentReceiverTest` |
| No network | Airplane mode: Android's MMS service failed to get a network three times over 15 minutes, then returned `MMS_ERROR_UNABLE_CONNECT_MMS`. The status report waited in WorkManager until the network returned and reached the server 6 s later as `failed` |
| Mixed MMS | Text with emoji and Polish letters, subject, a 3.8 MB JPEG, PNG, GIF, vCard and WAV in one MMS to the own number: `sent`. The photo arrived re-encoded at 1600x1200 and 284 KB; GIF, vCard and WAV were byte-identical |
| Defect: small image re-encoded | That MMS also turned the 567-byte PNG into a 1,280-byte JPEG. Images are now replaced only when the JPEG is smaller |
| Defect: stalled scans | The inbound copy waited behind the scans queued during airplane mode. Each push now schedules its own scans, a lock keeps scans from overlapping, and the app scans on start; it was forwarded 5 s after the new build started |
| Orientation and PNG | A 2400x1800 JPEG with EXIF orientation 6 and the PNG: the photo arrived as an upright 1200x1600 JPEG of 285 KB; the PNG arrived byte-identical as `image/png` |
| Carrier rejection | MMS to `+4812`: Android reported success, but the MMS center's `m-send-conf` carried status 0xE5. SIMP reported `failed` with `mms-response-229` |
| Inbound from another phone | The user's consenting test phone (another number) sent a photo with no text. Google Messages downloaded it; SIMP forwarded it 14 s after it arrived as `RECEIVED` with an empty message and one `image/jpeg` attachment, `IMG_4127.jpg`, 242,733 bytes. Its SHA-256 matches the part stored in Android's MMS store |

### Brand icons and launch screen, 2026-11-11

Built on this Mac (JDK 17) and installed on the same phone (HyperOS, Android 14):

| Brand | Result |
| --- | --- |
| `simp` with the new default icon | Five launcher densities, an adaptive icon and the launch screen were generated; the icon background came from the art's corner (#D9571F). The app drawer shows the SIMP card in the launcher's shape. A recorded cold start from the launcher shows the orange launch screen with the logo, then the app |
| Temporary brand: transparent icon, wide splash logo, `splashBackground` #102030 | The launcher put the icon on white; the launch screen was dark blue with the green logo; the app name changed. Removed afterwards |
| Temporary brand without artwork | Built with the original launcher icon and no generated resources |
| `make-apk.sh --brand simp --features sms` | The APK has the adaptive icon, SMS and MMS permissions, and no call permissions |
| Invalid artwork | The validator rejected a non-square icon, a JPEG named as an icon, an invalid color and a missing splash file |

The first launch right after an install showed HyperOS's own splash (system
background color, launcher icon) instead of the brand color; later cold starts
used the brand launch screen.

### Phase 2 acceptance, 2026-12-16

Same Android 14 phone (`23129RN51X`, HyperOS, API 34, T-Mobile.pl SIM in slot 2,
`com.vernu.sms.dev` `1.2.0-dev` / `versionCode 3`), local PGlite + Drizzle +
`sdk/js/schema.sql` reference gateway over USB reverse (`tcp:3456` WS,
`tcp:3457` socketless HTTP-only, and `tcp:3458` local HMAC webhook receiver),
and real Firebase project `textbee-acd58` ADC for FCM wake. Versions under test:
SDK `0.3.0`, CLI/MCP `0.2.0`, Android `1.2.0` (`versionCode 3`).

| Check | Result |
| --- | --- |
| Automated checks | `bun run typecheck`, `cd sdk/js && bun run lint:spec` (0 errors), `bun run gen:types` (0 diff), `cd sdk/js && bun run build` (ESM/CJS), `bun test` (`104 pass, 5 skipped` without emulator, 0 fail; `5 pass, 0 fail, 66 assertions` in `simp-mcp/tests/firestore-flow.test.ts` against the real Firestore emulator via `firebase-tools 15.40.0` on JDK 27, including a Phase 2 device-event webhook HMAC delivery, backoff-scheduling & stats-tracking test), 156 Android JVM unit tests (`:app` 8, `:core` 53, `:providers:sms` 10, `:providers:voice` 21, `:providers:notifications` 38, `:providers:signals` 26), `:providers:notifications:lintDebug` and `:providers:signals:lintDebug` (0 errors), and multi-feature `aapt2` manifest permission isolation across `sms`, `voice`, `notifications`, `signals`, `notifications,signals`, and all-4 APKs |
| Release build & signing (`1.2.0` / `versionCode 3`) | `tools/make-apk.sh --release` with a temporary 4096-bit RSA test keystore and temporary HTTPS brand passed `:app:lintVitalProdRelease`, `:app:assembleProdRelease` (6.8 MiB APK), `apksigner verify` (APK Signature Scheme v2), `versionCode='3'`, `versionName='1.2.0'`, `usesCleartextTraffic=false`, and non-debuggable manifest check; temporary keystore and brand were deleted afterward (production `SIMP_KEYSTORE` remains external) |
| Local consent fail-closed | Before enabling toggles on the phone, all 6 commands failed closed with local-consent errors, `health.notifications` and `health.signals` reported `disabled` with zero battery/SIM/notification count leaks, and `devices events` stayed empty |
| Presence & live `health` | After user-granted local switches, Notification Access, `READ_CALL_LOG`, and `READ_PHONE_NUMBERS` in the real UI, the phone reported `online: true`, `capabilities: ["sms","voice","notifications","signals"]`, `health.signals.status: "ready"`, and `health.notifications.status: "ready"` |
| Defect fixed — 25 s initial health lag | Initial `hello` ran before `ready` populated grants, leaving `health` showing `"waiting_for_grant"` / `"grant_required"` until the next 25 s heartbeat. `GatewayRuntime.applyGrants` now returns whether grants changed and sends one immediate `heartbeat`; verified live reaching `"ready"` in ~4 s on cold start |
| `signals.status` & live transitions | Live snapshot returned real battery (`100% full, usb, 25C, 4349 mV`), Wi-Fi (`rssi -65 dBm`), SIM 2 (`T-Mobile.pl LTE`, `signalLevel 3`, `-106 dBm`, `roaming: false`), uptime/storage/memory, and permissions. Emitted automatic `signals.status` events for `"initial"`, a live LTE signal transition (`reason: "sim"`, `-112 → -105 dBm`), and battery unplug/power-save transitions (`reason: "battery"`, `charging: false` / `powerSaveMode: true` and recovery) |
| `signals.call_log` & `signals.sms_log` | Queried real Android `CallLog.Calls` and HyperOS `Telephony.Sms` (with `sub_id` → `simNumber: 2`), `--type outgoing`, `--box inbox`, `--max-body-length 0` / `12` / `20`, and lossless composite `(since, afterId)` pagination (`p1: [1, 2]`, `p2: [3, 4]`, zero duplicates) |
| Notification mirroring, actions & filter | `notifications.list` returned active notifications (including real Android 14 `actions` metadata `[index:0, title:"Install", replyable:false]`) while excluding `com.vernu.sms.dev`. Posting a test notification emitted `notifications.posted`, appeared in `list`, was dismissed remotely via `notifications.dismiss`, and emitted `notifications.removed` (`reason: "listener_cancel"`). `notifications.action` rejected an action-less notification cleanly (`"Notification action not found"`). `notifications.configure` (`denyPackages: ["com.android.shell"]`) blocked `posted`, `list`, and `dismiss` until reset |
| Partial scope revocation | Revoking only `notifications` blocked `notifications.list` (`403`) while `signals.status` continued succeeding live; restoring grants brought `notifications` back immediately |
| Device-event webhooks | Subscribing via `simp webhooks create` for `notifications.posted`, `notifications.removed`, and `signals.status` delivered real HTTP POSTs verified against `X-Anytech-Signature` (HMAC-SHA256 over raw body), `X-Anytech-Event`, `smsId: null`, `deliveredAt != null`, `nextDeliveryAttemptAt == null`, and `successfulDeliveryCount == 3` with zero redeliveries. Caught and fixed Drizzle `listDueNotifications` (`deliveredAt IS NULL`), `deliverOne` (`nextDeliveryAttemptAt = null`), and Firestore delivery-counter bugs during testing |
| Socketless HTTP fallback & real FCM wake | Against an HTTP-only host (`404` on `/socket`), `signals.status`, `notifications.posted`, and `notifications.removed` arrived via `POST /devices/{id}/events`. Queuing `signals.status` while idle triggered a real Firebase `textbee-acd58` `{simpWake:"1"}` push (`StickyNotificationService` woke in `logcat`) and completed `signals.status` via HTTP pull + `POST /results` in 2.3 s |
| Defect fixed — cold-boot listener rebind race | Cold-booting against a queued `notifications.dismiss` initially failed with `"Notification listener is not connected"` (~300 ms before Android finished binding `SimpNotificationListenerService`). Added throttled `NotificationListenerService.requestRebind` and a bounded wait in `NotificationsEngine.requireConnectedListener()` that aborts promptly on disable/revocation/stop; re-tested live and succeeded on cold boot over socketless HTTP |
| `adb reboot` survival | `adb reboot` completed boot in 64 s; without opening SIMP manually, `BootCompletedReceiver` started `StickyNotificationService` and the phone auto-reconnected by 93 s with `signals.status: "ready"`, `notifications.status: "ready"`, `listenerConnected: true` (while `voice` rightly waited on Shizuku). Post-reboot `signals.status`, `call_log`, `sms_log`, `notifications.posted` webhook, `notifications.dismiss`, and `notifications.removed` webhook all succeeded with zero `logcat` errors |
| Live upgrade (`MY_PACKAGE_REPLACED`) | `am force-stop` + `adb install -r` without opening SIMP: `BootCompletedReceiver` (`exported="false"`) auto-started `StickyNotificationService` and reconnected `online: true` (`signals: ready`, `notifications: ready`) in 6 s |
| Hardened `adb reboot` | `sys.boot_completed=1` at 55 s; `SimpNotificationListenerService` early boot bootstrap started `StickyNotificationService` at +8 s ahead of `BOOT_COMPLETED`, `BootCompletedReceiver` (`exported="false"`) fired on `BOOT_COMPLETED`, `DeviceBootSyncWorker` returned `SUCCESS`, `GatewayWatchdogWorker` was scheduled in `JobScheduler` (`RUN_ANY_IN_BACKGROUND allowed`), and the phone auto-reconnected `ready` by 68 s (+13 s post-boot, down from 93 s / +29 s) with zero crashes and verified post-reboot HMAC webhooks (`signals.status`, `notifications.posted`) |
| Live `simp-mcp` stdio | `simp-mcp/bin/simp-mcp.ts` exposed all 38 tools (37 before `notifications_action`, 38 after) and executed `signals_status`, `command_result`, and filtered `device_events` live against the phone |
| Cleanup | Phone's original `PREF.xml` restored byte-identical (SHA-256 verified) and USB reverse tunnels removed |

### Phases 3–6 & bundled Wireless-ADB broker acceptance, 2026-12-24

Same Android 14 phone (`Xiaomi 23129RN51X` / Redmi A3 `blue_eea`, API 34,
T-Mobile.pl SIM in slot 2, `com.anytech.simp.dev` `1.3.0-dev` / `versionCode 4`),
local PostgreSQL 16 (`postgres:16-alpine`) + Drizzle reference gateway over USB
reverse (`tcp:3460`), and live TypeScript (`sdk/js` `0.4.0`), Python
(`sdk/python` `0.4.0`), Go (`sdk/go`), CLI (`0.3.0`), and `simp-mcp` (`0.3.0`)
clients. All UI navigation and pairing steps were executed via automated UI
driving with zero manual touch prompts.

| Check | Result |
| --- | --- |
| Multi-language SDKs & cross-SDK interop | `sdk/js` (`bun run gen:types`, `bun run lint:spec` with 0 errors and only operation-ID + 3 HTTP 101 WebSocket route warnings for `/socket`, `/audio/{callId}`, and `/screen/{sessionId}`, `bun run build`, `bun run typecheck`, `SIMP_REQUIRE_ALL_SDKS=1 bun test`: 194 pass, 5 skipped without Firestore emulator, 0 fail), `sdk/python` (`uv run pyright`: 0 errors, `uv run pytest`: 90 passed including live PostgreSQL 16 adapter tests / 84 offline, zero `psycopg` imports in core), `sdk/go` (`gofmt -l .`: 0 files, `go vet ./...`: 0 warnings, `go test -race -count=1 ./...`: 59 top-level tests passed across all 5 packages including live PostgreSQL 16 adapter tests / 53 offline, pure Go stdlib in root `simp`), plus `server/tests/cross-sdk-interop.test.ts` verifying the full 3×3 JS/Python/Go matrix: enrollment, HMAC-signed WS commands, canonical JSON (HTML/Unicode/nested keys) & webhook `X-Anytech-Signature` parity, binary `/streams/{streamId}` SHA-256 transfers (plus real external-socket `SO_RCVBUF=4096` stalled-reader TCP backpressure & `502` reader-reset tests on both Bun `serveBun` and Node hosts), bidirectional `0x01` H.264 video + `0x02` `scrcpy` `setClipboard`/`TYPE_ACK_CLIPBOARD` screen control, negative/401/403/409/idempotency/burned-stream/mid-stream-truncation interop, and verified clean Python & Go gateway shutdown with zero orphaned processes |
| Android unit tests, lint & debug UI testability | All 10 Android JVM unit-test suites (305 tests across `:app` 8, `:core` 62, `:privileged` 74, `:providers:sms` 12, `:providers:voice` 23, `:providers:notifications` 38, `:providers:signals` 27, `:providers:ui` 33, `:providers:screen` 14, `:providers:data` 14) and all 10 Gradle `lintDevDebug` / `lintDebug` tasks (`:app`, `:core`, `:privileged`, `:providers:sms`, `:providers:voice`, `:providers:notifications`, `:providers:signals`, `:providers:ui`, `:providers:screen`, `:providers:data`) passed with 0 errors. Added per-module `src/debug/AndroidManifest.xml` overlays gating all 9 internal settings/setup activities with `android:permission="android.permission.DUMP"` in debug builds while verifying `prodRelease` merged manifest retains `android:exported="false"` on all 9 and removes unused `CaptureActivity` |
| Release build & signing (`1.3.0` / `versionCode 4`) | `tools/make-apk.sh --brand <https-test> --features sms,voice,notifications,signals,ui,screen,data --release` with a temporary 4096-bit RSA test keystore passed `:app:lintVitalProdRelease`, `:app:assembleProdRelease`, `apksigner verify` (APK Signature Scheme v2/v3), `versionCode='4'`, `versionName='1.3.0'`, `usesCleartextTraffic=false`, and `exported=false` on all internal settings activities; temporary keystore and brand deleted afterward |
| Local consent fail-closed (Phases 3–5) | Before enabling local toggles, `ui.tree`, `ui.global (wake)`, `ui.service`, `screen.start`, `data.contacts.list`, `data.clipboard.get`, `data.files.list`, and `data.apps.list` all failed closed; `health.{ui,screen,data}.status` reported `"disabled"` and `devices events` remained at 0 |
| Automated 4-step Wireless-ADB pairing & UX | Redesigned `PrivilegedSetupActivity` with an authoritative top status-dot verdict card (`Ready · Auto-start after reboot armed` vs `Paused` / `Action needed` / `Session fallback only`), `X of 4 steps complete` progress header, and self-confirming `"Verified: …"` captions on all 4 steps. Fixed two hardware findings: (1) Redmi A-series Android Go / AOSP builds set `ro.miui.ui.version.name` without `com.miui.securitycenter` or a `"USB debugging (Security settings)"` toggle — `SettingsNavigator.requiresXiaomiSecuritySettings` and `PrivilegedBroker` now check `com.miui.securitycenter` (`<queries>`) with a one-tap `"I enabled it · Continue"` escape hatch; (2) `SettingsNavigator.openWirelessDebugging` now opens Android's Wireless debugging fragment directly on Xiaomi Android 11+ via `DevelopmentTiles$WirelessDebugging`. Automated UI script tapped `"Pair in Settings"`, opened `"Pair device with pairing code"`, read the live 6-digit code & port, submitted via SIMP's inline notification `RemoteInput`, spawned `SimpBrokerMain` (`uid 2000`), self-granted `WRITE_SECURE_SETTINGS`, and verified `4 of 4 steps complete · You're all set` on screen |
| Hands-free `adb reboot` & `MY_PACKAGE_REPLACED` auto-start | With `adb_wifi_enabled` pre-set to `0` and external `shizuku_server` stopped, `adb reboot` booted cleanly; without touching the phone, `PrivilegedAutoStarter` flipped `adb_wifi_enabled` `0 -> 1`, spawned `com.anytech.simp.dev:simp_broker` (`uid 2000`), restored `adb_wifi_enabled` to `0`, and reconnected all 7 capabilities `"ready"` (`online: true`, `privilegedReady: true`, `writeSecureSettings: true`). Subsequent `adb install -r` upgrades uncovered and fixed an Android 14 `NsdManager` stale cached SRV port issue (`AdbMdns` now bounces `discoverServices` when a cached local port is closed), auto-respawning the new APK fingerprint's `simp_broker` in ~3.3 s |
| Phase 3 (`ui`) live handset acceptance | Verified `ui.global --action wake` waking a sleeping display (`mWakefulness=Asleep -> Awake`), `ui.tree` (`compact`, `text`, `json`), `ui.find`, `ui.tap`, `ui.type` (`"SIMP Żółć 🚀"` Unicode/Polish/emoji verified via `ui.wait` in 598 ms), `ui.scroll` (`down`/`up`), `ui.gesture`, `ui.screenshot` (valid 10.5–12.5 KiB RIFF/WEBP), and `ui.service --no-enabled` -> `--enabled` stealth detach & re-attach in `Settings.Secure` |
| Phase 4 (`screen`) live handset acceptance | `simp screen record` captured valid Annex-B H.264 bitstreams (~34.7 KiB/3 s, NAL types `7` SPS, `8` PPS, `5` IDR, `1` slice). `@brokeboiflex/simp/screen` (`createScreenClient` with `control: true`) streamed live `312x720` H.264 packets, injected touch taps, completed `setClipboard` sequence `77` acknowledgement, emitted `screen.session` device events, and delivered HMAC-SHA256 verified `screen.session` webhooks |
| Phase 5 (`data`) live handset acceptance | Verified `contacts.upsert` (create + update) -> `contacts.list` -> `contacts.delete`; background `clipboard.set`/`get` Unicode round-trip while SIMP was backgrounded behind Android Settings; `files.mkdir`/`push`/`stat`/`list`/`pull` (196,643 bytes, exact SHA-256 match) plus hard rejections on `/data/data/com.anytech.simp.dev`, `/data/user/0/com.anytech.simp.dev/shared_prefs/PREF.xml`, and recursive `/sdcard` delete; and `apps.list`, self-uninstall & self-APK-install rejections, plus live streaming install, launch (`SIMP_TEST_HELPER_READY` verified via `ui.wait`), and uninstall of a signed helper APK (`com.anytech.simp.testhelper`). Caught and fixed an Android 14 SELinux `shell.te` `{ read }` denial on `apk_tmp_file` (`session.openRead("base.apk")`) in `PrivilegedPackageInstaller` by staging `uid 2000` installs through private `0700` `O_NOFOLLOW` `/data/local/tmp/simp-pkg-<ownerUid>` (`shell_data_file`) |
| Live `simp-mcp`, Python SDK & Go SDK on hardware | `simp-mcp` stdio exposed all 66 MCP tools and executed `device_capabilities` live; `sdk/python` (`AsyncSimpClient`) and `sdk/go` (`client.Client`) executed live `clipboard` and `/streams/{streamId}` `FilesPush`/`FilesPull` SHA-256 round-trips against the physical handset |

## Flexisip deployment and interoperability

- The selected SIP service is Flexisip 2.6.2, installed as the isolated
  `simp-flexisip-flexisip-1` container from `/opt/simp-flexisip` on MergeDirect.
  It runs only the proxy, file digest authentication and media relay. It uses
  the existing `smsgateway.mergedirect.customers.anytech.click` hostname on TLS
  port 5061 and UDP media ports 10000–10099. No other service was replaced.
- Public TLS 1.3 verification passed against the hostname-matching certificate,
  expiring 2026-12-13. The certificate copy service succeeded and its five-minute
  systemd timer is active. It reads Traefik's existing ACME store; Traefik
  configuration and certificate issuance were not changed.
- The connected Android 14 phone completed its real SIP digest registration
  over TLS 1.3. `voice.configure` succeeded and device health reports
  `sipRegistered: true`, `shizuku: true`, and a passed audio preflight.
  `audioVerified` remains false.
- The isolated synthetic-peer test passes: trusted TLS, SHA-256/qop digest,
  wrong-password rejection, foreign-domain discard, SIP framing after CRLF
  keepalive, E.164 302 redirection with the original To number, both routing
  directions, caller ID, ACK, BYE and CANCEL. An independent libsrtp encrypted
  packet vector was relayed unchanged in both directions. This test used no
  phone or cellular network; it does not establish public-network UDP media
  reachability or actual softphone behavior.
- Idle live-container usage was 13.89 MiB and a 0.15% CPU sample, with one phone
  registered. Limits are 256 MiB and 0.5 CPU. The same synthetic test under local
  amd64 emulation used about 25.5 MiB. These are snapshots, not capacity or
  Asterisk comparison benchmarks.
- Setup, softphone requirements, private account generation, renewal, rollback
  and reproducible tests are documented in [server/flexisip](../server/flexisip/README.md).

## Not yet verified

No Phase 0–6 acceptance item remains open on this phone. Remaining boundaries
outside this single-SIM handset:

- Dual-active-SIM hardware (only SIM 2 is inserted in this phone).
- Other Android versions and OEM images (API 24–33, plus full MIUI/HyperOS
  builds shipping `com.miui.securitycenter` — the `"USB debugging (Security
  settings)"` checklist and `"I enabled it · Continue"` escape hatch are
  verified by JVM unit tests, while live hardware acceptance ran on Redmi A3's
  stock Android 14 build).
- Live `notifications.action` button/`RemoteInput` execution against a real
  third-party messaging app notification (Android 14 action metadata extraction
  and rejection paths were verified live, and execution is covered by JVM unit
  tests; SIMP's own `WirelessAdbPairingService` notification `RemoteInput` was
  exercised live end-to-end on Android 14).
- Production-keystore release signing (`1.3.0` / `versionCode 4` release build
  and APK Signature Scheme v2/v3 verification passed with a temporary test
  keystore; signing with the production `SIMP_KEYSTORE` remains external).
- Optional Protobuf/gRPC transport (intentionally deferred per
  [`spec/evaluations/protobuf.md`](../spec/evaluations/protobuf.md)).

Use [phone-gateway.md](phone-gateway.md) to supply these prerequisites and run
the acceptance checks on each phone/vendor image. Do not label a device fully
supported based only on this report.

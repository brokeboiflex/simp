# Voice provider v1

One cellular call per phone, using the chosen SIM's phone account. SIP bridges
SIM calls to a PBX; raw audio is the second media mode of the same call engine.
No call recording is enabled. Voice requires explicit local enablement, Android
11+, the default dialer role, SIMP's `uid 2000` privileged broker active (or
external Shizuku v13+ running and authorized), and a vendor
audio policy with usable TELEPHONY_RX and TELEPHONY_TX routes. Android 13+ call
redirection is tried first; direct VOICE_DOWNLINK/TELEPHONY_TX routing supports
older and incompatible redirection implementations. While the audio broker runs,
later calls try the route that last started first, then the other. Failing both
fails closed.
Emergency numbers and non-phone dial strings are rejected on the handset using
the platform emergency-number resolver. The server also rejects common emergency
numbers and requires a normalized international number for remote calls.

Commands (all `voice` scope):

| type | params |
| --- | --- |
| `voice.preflight` | `{}` |
| `voice.configure` | `{host,port?,username,password,inboundNumber,simNumber?}`; TLS/SRTP only, default port 5061 |
| `voice.dial` | `{number,mode:"sip"|"raw",sipTarget? ,simNumber?}`; SIP target defaults to configured inboundNumber |
| `voice.answer` | `{callId,mode:"raw"}`; incoming call only |
| `voice.hangup` | `{callId}` |
| `voice.dtmf` | `{callId,digit}`; `0-9`, `*`, `#`, `A-D` |

`simNumber` is a 1-based SIM slot, 1–8, as for SMS.

SIP credentials remain in app-private storage, excluded from backups and event
payloads. SIP registration authenticates the PBX with system-trusted TLS and
requires SDES SRTP. Media offers cannot downgrade to plaintext. A PBX INVITE
uses `X-GSM-Forward` or the request's dialed number to select the cellular target.
Inbound cellular calls ring the configured PBX destination; answer the SIM only
after the PBX answers. Remote hangup, timeout, broker death, media failure or
gateway shutdown tears down both legs and restores audio resources.

For an outgoing cellular call, prepare the phone's call-audio devices once the
SIM becomes active, before originating or answering its SIP leg. Capture is
drained while SIP connects; it is neither recorded nor buffered for later
delivery. The hardware audio rate is independent of the negotiated codec, so
G.711 negotiation does not require reopening the device after SIP connects.
An incoming cellular call still waits for the PBX to answer before answering
the SIM; its audio devices can only be prepared once the SIM is active.

`voice.call` events carry `{callId,state,direction,number?,mode}`. States:
`ringing`, `dialing`, `active`, `ended`, `failed`. On outgoing cellular calls,
carrier voicemail boxes and automated operator announcements answer the call
with `state: "active"` just like a live human — GSM/VoLTE signaling does not
distinguish voicemail from human answer, and SIMP does not perform Answering
Machine Detection (AMD). Outbound voice-agent or dialer consumers that must
avoid talking over voicemail should run media-level AMD / voicemail detection
(e.g., waiting briefly for callee speech and inspecting ASR transcripts or audio
on the raw/SIP stream) and terminate the call with `voice.hangup`. Readiness is included in
hello/heartbeat `health.voice` (`enabled`, `status`, `shizuku`, additive
`privilegedReady` — `true` when SIMP's `uid 2000` privileged broker is
connected or external Shizuku v13+ is running and authorized — `dialer`,
`sipRegistered`, `audio`, and active `callId`/`callState` when in a call);
`voice.health` is also
an accepted event shape for providers that emit readiness changes. Newly stored
`voice.call` and `voice.health` events also fan out to active webhook
subscriptions matching those event names (see [`webhooks.md`](../../webhooks.md)).
Call IDs identify a specific call; stale answer/hangup/DTMF is rejected.

Raw audio: `/devices/{id}/audio/{callId}` upgrades with owning `x-api-key` for
the phone or admin credentials for one consumer. Both directions use binary
20-ms frames of signed PCM16 little-endian, mono, 8000 Hz (320 bytes). The
authenticated control connection must first report that call active in raw mode.
The server pairs only the matching device/call, drops backlog above 64 KiB,
rejects wrong frame sizes and closes streams when the call ends. An absent
consumer receives no buffered recording. Calls are bounded by an audio attach
timeout, and a disconnected media peer ends the raw call. Use WSS outside local
development. SIP uses RTP directly between the phone and PBX, not this stream.

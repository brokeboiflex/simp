# Research: VoIP calls through the gateway phone

Last checked: 2026-10-22. This is research only. Nothing here is implemented
and no option has been chosen.

**Question:** can Anytech Sender make and receive calls over the phone's SIM
and bridge the audio to VoIP (SIP or WebRTC)?

**Answer:** yes, if two conditions hold:

- Something on the phone must hold call-audio permissions that ordinary apps
  cannot get. That means root, a system-app install, or the adb shell user
  through Shizuku.
- The phone's vendor audio stack must route call audio to and from apps.

Each phone carries one call at a time.

## Apps and projects

| Project | Approach | Needs root | License | Maturity on 2026-10-22 |
|---|---|---|---|---|
| [android-voice-sip-agent](https://github.com/sparkcyf/android-voice-sip-agent) | Shizuku + Android call-audio APIs → SIP trunk | No | GPL-2.0 | v0.3.0, created 2026-10-10 |
| [gsm2sip](https://github.com/pulpoff/gsm2sip) | Magisk + Qualcomm mixer routing → SIP | Yes | MIT | v1.3.0, 149 stars, 62 forks |
| [Asterisk `chan_mobile`](https://github.com/asterisk/asterisk/blob/master/addons/chan_mobile.c) | Linux box acting as a Bluetooth hands-free kit | No (phone stays stock) | GPL-2.0 | In Asterisk master, support level `extended` |
| [Shizuku](https://github.com/RikkaApps/Shizuku) | Runs app code as the adb shell user | No | Apache-2.0 | About 32k stars |
| [BCR](https://github.com/chenxiaolong/BCR) | Call recorder installed as a privileged system app | Yes, or custom firmware | GPL-3.0 | About 3k stars, active |

### android-voice-sip-agent

Turns an **unrooted** Android 11+ phone into a single-line cellular ↔ SIP
gateway. The phone registers to a PBX (Asterisk, FreePBX or IssabelPBX) as a
SIP trunk.

- **Inbound:** a cellular call rings a DID on the PBX. The cellular leg is
  answered only when someone picks up on the SIP side. Caller ID is passed in
  `P-Asserted-Identity`.
- **Outbound:** the PBX sends a call to the trunk and the phone dials it.
- **How it gets the permissions:** call-audio interception, the Telecom
  companion override and appops all run through Shizuku as the shell user
  (uid 2000).
- **SIP stack:** pjsua2 with UDP, TCP or TLS and SRTP, using Opus with G.711
  fallback. A pure-Kotlin stack that supports UDP only is also included.
- **Reported working (README):**
  - Pixel 11 Pro on Android 17 (the main development device)
  - a Motorola on Android 16
  - Community reports: POCO F6, vivo V30 Lite, POCO F3, Samsung Galaxy A15 5G
    and Redmi Note 13 Pro. These needed the "Direct telephony" setting.
- **Verified (README):** inbound and outbound calls, two-way audio, DTMF, Wi-Fi
  reconnect, Doze standby and TLS + SRTP calls.
- **Caveats:**
  - Shizuku must be restarted by hand after every reboot.
  - The README says the code is mostly written by LLM agents and relies on
    undocumented Android behaviour.
  - It is distributed through GitHub Releases only, not Google Play.
  - It always refuses emergency numbers.

### gsm2sip

A rooted Android phone with a local SIM acts as a SIP ↔ GSM gateway.

- **Inbound:** the phone answers and bridges the call to the SIP server.
- **Outbound:** the SIP server sends an INVITE with an `X-GSM-Forward: +<number>`
  header, and the phone dials that number.
- **SMS:** it also forwards SMS as SIP MESSAGE. This overlaps with what
  Anytech Sender already does.
- **Audio:** digital in both directions. Audio to the caller goes through
  `incall_music` → `Telephony Tx`, and audio from the caller comes from
  `VOICE_DOWNLINK` (or `VOC_REC_*`). The default codec is G.722 wideband.
- **Requirements (README):** a Qualcomm phone with LineageOS and Magisk, a
  stable Wi-Fi connection, and the phone always on the charger.
- **Devices:**
  - Poco X3 NFC: fully working, the reference device.
  - Galaxy S4 Mini on LineageOS 16: fully working.
  - Pixel 4a: contributed by someone else, not verified by the author.
  - Galaxy S10e (Exynos): no audio path in either direction.
- **Key lesson:** support is a property of the **vendor image, not the chip**.
  `tools/check-device.sh` runs its audio-policy check without root, so a phone
  can be vetted before rooting it.

### Asterisk `chan_mobile`

An Asterisk channel driver that pairs with a phone over Bluetooth as a
hands-free device. Asterisk can then place and receive calls through the
phone's SIM and connect them to SIP or WebRTC clients.

- The phone needs no root and no changes to our app.
- It needs a small Linux box (for example, a Raspberry Pi with a Bluetooth
  adapter) next to each phone.
- It is not built by default (`defaultenabled no`) and needs the BlueZ
  development libraries.
- Bluetooth range and dropouts are the main operational risk.

### Shizuku

Lets normal apps call system APIs with adb (shell) or root privileges through a
helper process. It is the no-root way to borrow the shell user's call-audio
permissions. android-voice-sip-agent requires it.

### BCR (Basic Call Recorder)

A reference for the root path: it shows how to package an app as a privileged
system app.

- It installs through a Magisk or KernelSU module, or by flashing from recovery.
- It records `VOICE_CALL` using `CAPTURE_AUDIO_OUTPUT`.
- It supports Android 9 and newer.
- It only records. It does not inject audio into the call.

### Other references

- [Rungic: cellular call agent research](https://github.com/kevinzhow/Rungic/blob/main/docs/research/cellular-call-agent.md)
  (in Chinese, dated 2026-09-29). It tests the AOSP APIs on a real call on a
  Motorola G100 running Android 16, using root `app_process`.
  - `isPstnCallAudioInterceptable()` returned true.
  - Downlink extraction captured real call audio, confirmed by transcribing it.
  - Uplink injection wrote audio without errors, but they did not confirm that
    the far end heard it.
  - The repo has no license, so read it for ideas only.
- [Juiz](https://github.com/shoal-rat/Juiz) (Apache-2.0) is an AI assistant
  that answers calls. It installs as a privileged app.
  - On an emulator it got the call-audio permissions and opened the
    interception APIs.
  - It has not been verified on a real carrier call (`docs/STATUS.md`).
- [HandLive](https://github.com/HandLive/handlive) (Apache-2.0) has design
  documents only, for Apple Handoff–style features on Android.
  - Its call-audio design uses Bluetooth HFP to a Mac as the main path.
  - Its fallback is Opus over WebSocket through Shizuku.

## Android facts (verified in AOSP source)

1. **The call-audio APIs.** Android 13+ has hidden `@SystemApi` methods on
   `AudioManager`:
   - `isPstnCallAudioInterceptable()`
   - `getCallDownlinkExtractionAudioRecord()`
   - `getCallUplinkInjectionAudioTrack()`

   They need `CALL_AUDIO_INTERCEPTION` and accept PCM16 or float, 8–48 kHz,
   mono or stereo. The older path captures `VOICE_DOWNLINK`, `VOICE_UPLINK`
   or `VOICE_CALL` with `CAPTURE_AUDIO_OUTPUT`, and plays into the telephony
   TX device with `MODIFY_PHONE_STATE`.
2. **Who gets those permissions.** All three permissions are
   `signature|privileged|role`. Every role that grants them is `systemOnly`.
   The default-dialer role does not grant them.
3. **The shell user is the opening.** The Shell package (uid 2000, which is
   what `adb shell` and Shizuku run as) has held `CAPTURE_AUDIO_OUTPUT` and
   `MODIFY_PHONE_STATE` since Android 11, and `CALL_AUDIO_INTERCEPTION` since
   Android 13.
4. **Hardware check.** `isPstnCallAudioInterceptable()` is true only when the
   device exposes both `DEVICE_OUT_TELEPHONY_TX` and `DEVICE_IN_TELEPHONY_RX`.
   Preflight check without root:
   `adb shell "dumpsys media.audio_policy | grep -i telephony"`. Passing does
   not prove two-way audio works; only a real call does. gsm2sip shows that
   vendor images can surprise you in both directions.
5. **What ordinary apps can do.** Ordinary apps can dial, answer and read call
   state, but they cannot reach call audio. An accessibility service can record
   the mic during a call, which is how no-root call recorders work. That audio
   is one-way and speakerphone quality, so it is useless for a gateway.

## Licensing

This repo is MIT.

- **gsm2sip (MIT):** its code can be reused with attribution.
- **android-voice-sip-agent (GPL-2.0):** can run as a separate app next to
  ours. Copying its code into our Android app would put that app under the
  GPL.
- **BCR (GPL-3.0):** the same rule applies.
- **Rungic (no license):** read only.

## Options

The time estimates are rough guesses, not measurements.

1. **Run android-voice-sip-agent next to Anytech Sender (no root).** Our work
   is a PBX plus backend integration: originate calls and turn call events
   into webhooks. About 1–2 weeks after a successful test call.
2. **Use a rooted Qualcomm phone with gsm2sip.** The integration work is the
   same as option 1. Its MIT license means we can reuse the code.
3. **Build our own bridge into the Android app** using Shizuku or a privileged
   app. About 4–6 weeks.
4. **Use a Bluetooth box with `chan_mobile`.** About 1–2 days to a first call,
   then 1–2 weeks to integrate with the backend.
5. **Skip the phone for voice** and use an LTE modem or a GSM/VoLTE gateway
   on Asterisk.

Any option that exposes calls through the Anytech Sender API changes the
protocol, so `spec/` gets updated first (see `AGENTS.md`).

## Next step

1. Pick the gateway phone model.
2. Run the no-root preflight on it: the `dumpsys` check above, or gsm2sip's
   `tools/check-device.sh`.
3. Make one test call through a local Asterisk:
   - with android-voice-sip-agent (no root), or
   - with gsm2sip (rooted Qualcomm phone).

## Sources

- AOSP [`AudioManager.java`](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/media/java/android/media/AudioManager.java),
  [`AudioService.java`](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/audio/AudioService.java),
  [`AudioPolicyInterfaceImpl.cpp`](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/services/audiopolicy/service/AudioPolicyInterfaceImpl.cpp)
- AOSP permissions: [core `AndroidManifest.xml`](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/res/AndroidManifest.xml),
  [Shell `AndroidManifest.xml`](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/packages/Shell/AndroidManifest.xml),
  [`roles.xml`](https://android.googlesource.com/platform/packages/modules/Permission/+/refs/heads/main/PermissionController/res/xml/roles.xml)
- Android docs: [Sharing audio input](https://developer.android.com/media/platform/sharing-audio-input)
- Project READMEs and status docs linked above.

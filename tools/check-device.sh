#!/usr/bin/env bash
set -euo pipefail
adb_bin="${ADB:-adb}"
"$adb_bin" get-state >/dev/null
printf 'Model: '; "$adb_bin" shell getprop ro.product.model
printf 'Android: '; "$adb_bin" shell getprop ro.build.version.release
api="$("$adb_bin" shell getprop ro.build.version.sdk | tr -d '\r')"
echo "API: $api"
if ((api < 30)); then echo 'Voice requires Android 11 (API 30) or newer. SMS requires API 24.'; exit 1; fi
policy="$("$adb_bin" shell dumpsys media.audio_policy)"
if [[ "$policy" != *AUDIO_DEVICE_OUT_TELEPHONY_TX* || "$policy" != *AUDIO_DEVICE_IN_TELEPHONY_RX* ]]; then
  echo 'Preflight failed: vendor policy does not expose both TELEPHONY_TX and TELEPHONY_RX.'; exit 1
fi
echo 'Telephony TX/RX are present. This does not prove two-way audio.'
if [[ -z "$("$adb_bin" shell pm list packages moe.shizuku.privileged.api)" ]]; then
  echo 'Shizuku is not installed. Install it, start it, then authorize SIMP.'
else
  echo 'Shizuku is installed. Check that it is running and SIMP is authorized.'
fi
echo 'Next: complete the voice setup screen and perform the two-way call acceptance check in docs/phone-gateway.md.'

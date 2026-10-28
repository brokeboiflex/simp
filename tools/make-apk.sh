#!/usr/bin/env bash
set -euo pipefail
repo_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
brand=simp
features=sms,voice
variant=DevDebug
while (($#)); do
  case "$1" in
    --brand) brand="${2:?Missing brand}"; shift 2 ;;
    --features) features="${2:?Missing features}"; shift 2 ;;
    --release) variant=ProdRelease; shift ;;
    --help) echo 'Usage: tools/make-apk.sh [--brand simp] [--features sms,voice] [--release]'; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done
[[ "$brand" =~ ^[a-zA-Z0-9_-]+$ ]] || { echo 'Invalid brand name' >&2; exit 2; }
case "$features" in sms|voice|sms,voice|voice,sms) ;; *) echo 'Features must be sms, voice, or sms,voice' >&2; exit 2 ;; esac
command -v bun >/dev/null || { echo 'Bun is required to validate branding' >&2; exit 1; }
bun "$repo_dir/tools/validate-brand.ts" "$repo_dir/android" "$brand" "$variant"
if [[ "$variant" == ProdRelease ]]; then
  : "${SIMP_KEYSTORE:?Set SIMP_KEYSTORE to your release keystore}"
  : "${SIMP_KEYSTORE_PASSWORD:?Set SIMP_KEYSTORE_PASSWORD}"
  : "${SIMP_KEY_ALIAS:?Set SIMP_KEY_ALIAS}"
  : "${SIMP_KEY_PASSWORD:?Set SIMP_KEY_PASSWORD}"
fi
cd "$repo_dir/android"
./gradlew ":app:assemble$variant" "-PsimpBrand=$brand" "-PsimpFeatures=$features" --console=plain
echo "APK output: $repo_dir/android/app/build/outputs/apk/"

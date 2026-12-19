#!/usr/bin/env bash
set -euo pipefail
repo_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
brand=simp
features=sms,voice,notifications,signals,ui,screen,data
variant=DevDebug
while (($#)); do
  case "$1" in
    --brand) (($# >= 2)) || { echo 'Missing brand' >&2; exit 2; }; brand="$2"; shift 2 ;;
    --features) (($# >= 2)) || { echo 'Missing features' >&2; exit 2; }; features="$2"; shift 2 ;;
    --release) variant=ProdRelease; shift ;;
    --help) echo 'Usage: tools/make-apk.sh [--brand simp] [--features sms,voice,notifications,signals,ui,screen,data] [--release]'; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done
[[ "$brand" =~ ^[a-zA-Z0-9_-]+$ ]] || { echo 'Invalid brand name' >&2; exit 2; }
if [[ -z "$features" || "$features" == ,* || "$features" == *, || "$features" == *,,* || "$features" == *$'\n'* ]]; then
  echo 'Features must be a non-empty, duplicate-free comma-separated subset of sms, voice, notifications, signals, ui, screen, data' >&2
  exit 2
fi
seen_features=","
IFS=',' read -r -a feature_list <<< "$features"
for feature in "${feature_list[@]}"; do
  case "$feature" in
    sms|voice|notifications|signals|ui|screen|data) ;;
    *) echo "Unknown feature: $feature (allowed: sms, voice, notifications, signals, ui, screen, data)" >&2; exit 2 ;;
  esac
  if [[ "$seen_features" == *",$feature,"* ]]; then
    echo "Duplicate feature: $feature" >&2
    exit 2
  fi
  seen_features+="$feature,"
done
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

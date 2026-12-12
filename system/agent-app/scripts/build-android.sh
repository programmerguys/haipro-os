#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source ../../scripts/android-env.sh
export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"
export JAVA_HOME="$JDK"
# TAKU_LIVEOS_BASE=1 npm run build:android
# For a repeat packaging pass on the exact same Gradle output, append -- --repack-liveos-base.
release=android/app/build/outputs/apk/release/app-release.apk
base=${TAKU_LIVEOS_BASE:-0}
if [[ "$base" == 1 ]]; then
  [[ "${TAKU_AGENT_ARCHITECTURES:-arm64-v8a}" == arm64-v8a ]] || { echo "LiveOS tooling requires arm64-v8a" >&2; exit 2; }
  source_hash=$(python3 -B scripts/build-liveos-base.py fingerprint)
fi
if [[ "${1:-}" == --repack-liveos-base ]]; then
  [[ "$base" == 1 ]] || { echo "Repack requires TAKU_LIVEOS_BASE=1" >&2; exit 2; }
  gradle_hash=$(shasum -a 256 "$release")
  [[ -f out/liveos/gradle.sha256 && "$(cat out/liveos/gradle.sha256)" == "$source_hash $gradle_hash" ]] || {
    echo "Agent sources or Gradle APK changed. Run a full LiveOS build." >&2; exit 2;
  }
else
  node scripts/export-reply-contract.ts
  node scripts/build-voice-effects.cjs

  node scripts/patch-enriched-markdown.cjs
  CI=1 EXPO_NO_TELEMETRY=1 node node_modules/expo/bin/cli prebuild --platform android --no-install
  printf 'sdk.dir=%s\n' "$SDK" > android/local.properties
  (cd android && ./gradlew :app:assembleRelease -PreactNativeArchitectures="${TAKU_AGENT_ARCHITECTURES:-arm64-v8a}" --console=plain)
fi
mkdir -p out
SIGNING=../../out/development-signing
python3 ../../scripts/aosp-test-keys.py "$SIGNING"
aligned=out/agent-aligned.apk
apk=out/TakuAgent.apk
if [[ "$base" == 1 ]]; then
  # Keep both signature files, the repack receipt and all intermediates out of the normal release path.
  stage=$(mktemp -d "$PWD/out/.liveos-build.XXXXXXXX")
  trap 'python3 -c "import shutil, sys; shutil.rmtree(sys.argv[1])" "$stage"' EXIT
  mkdir "$stage/next"
  aligned="$stage/aligned.apk"
  apk="$stage/next/TakuAgent.apk"
  if [[ "${1:-}" != --repack-liveos-base ]]; then gradle_hash=$(shasum -a 256 "$release"); fi
  python3 -B scripts/build-liveos-base.py embed "$release" "$stage" "$source_hash" "$SIGNING/platform.x509.pem"
  [[ "$gradle_hash" == "$(shasum -a 256 "$release")" ]] || { echo "Gradle APK changed during packaging" >&2; exit 2; }
  printf '%s %s\n' "$source_hash" "$gradle_hash" > "$stage/next/gradle.sha256"
  release="$stage/factory.apk"
fi

"$TOOLS/zipalign" -P 16 -f 4 "$release" "$aligned"
"$TOOLS/apksigner" sign --key "$SIGNING/platform.pk8" --cert "$SIGNING/platform.x509.pem" --out "$apk" "$aligned"
"$TOOLS/apksigner" verify "$apk"
if [[ "$base" == 1 ]]; then
  "$TOOLS/zipalign" -P 16 -c 4 "$apk"
  python3 -B scripts/build-liveos-base.py verify "$apk" "$SIGNING/platform.x509.pem"
  python3 -B scripts/build-liveos-base.py publish "$stage/next" out/liveos
  apk=out/liveos/TakuAgent.apk
fi
shasum -a 256 "$apk"

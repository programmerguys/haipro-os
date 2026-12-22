#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/build-tools/36.0.0:$PATH"
out="$HOME/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/pixel-qa/host-build"
mkdir -p "$out"
export STAGE_BUILD_DIR="$out/build"
./build-native.sh
fontDir="$(cd ../../../.. && pwd)/agent-app/src/theme/fonts"
assets="$STAGE_BUILD_DIR/stage-assets/fonts"
mkdir -p "$assets"
cp "$fontDir/space_grotesk_regular.ttf" "$assets/TakuDisplay.ttf"
cp "$fontDir/noto_sans_sc_medium.ttf" "$assets/TakuChineseMedium.ttf"
cp "$fontDir/noto_sans_sc_regular.ttf" "$assets/TakuChinese.ttf"
cp "$fontDir/hanken_grotesk_regular.ttf" "$assets/TakuBody.ttf"
cp "$fontDir/hanken_grotesk_medium.ttf" "$assets/TakuBodyMedium.ttf"
gradle=("$HOME"/.gradle/wrapper/dists/gradle-9.4.1-bin/*/gradle-9.4.1/bin/gradle)
if [[ $# -gt 0 ]]; then
    "${gradle[0]}" --offline --no-daemon --project-cache-dir "$out/gradle-cache" "$@"
    exit
fi
"${gradle[0]}" --offline --no-daemon --project-cache-dir "$out/gradle-cache" assembleRelease
apk=("$STAGE_BUILD_DIR"/outputs/apk/release/*-release.apk)
apksigner verify "${apk[0]}"
zipalign -c -P 16 4 "${apk[0]}"
cp "${apk[0]}" "$out/stagehost.apk"
echo "$out/stagehost.apk"

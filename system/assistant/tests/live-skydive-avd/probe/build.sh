#!/usr/bin/env bash
# Local build only. No adb, no installation, no device interaction.
set -euo pipefail
umask 077
cd "$(dirname "$0")"
out="$HOME/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/build"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
android="$sdk/platforms/android-36/android.jar"
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$sdk/build-tools/36.0.0:$PATH"
mkdir -p "$out"
tmp=$(mktemp -d "$out/probe.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/classes" "$tmp/dex"
javac --release 11 -classpath "$android" -d "$tmp/classes" StageProbe.java
d8 --min-api 31 --lib "$android" --output "$tmp/dex" "$tmp/classes/org/haipro/liveos/stageprobe/StageProbe.class"
aapt2 link -I "$android" --manifest AndroidManifest.xml -o "$tmp/base.apk"
(cd "$tmp/dex"; zip -q -0 "$tmp/base.apk" classes.dex)
zipalign -f 4 "$tmp/base.apk" "$tmp/aligned.apk"
apksigner sign --ks "$HOME/.android/debug.keystore" --ks-key-alias androiddebugkey \
  --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false \
  --out "$tmp/stageprobe.apk" "$tmp/aligned.apk"
apksigner verify "$tmp/stageprobe.apk"
zipalign -c 4 "$tmp/stageprobe.apk"
mv "$tmp/stageprobe.apk" "$out/stageprobe.apk"
echo "$out/stageprobe.apk"

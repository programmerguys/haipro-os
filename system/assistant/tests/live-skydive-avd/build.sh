#!/usr/bin/env bash
# Offline, debug-only AVD companion. Never installs anything or launches adb.
set -euo pipefail
umask 077
cd "$(dirname "$0")"
out="${SKY_BUILD_OUT:-$HOME/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/build}"
repo="$HOME/taku/main/taku-os"
rev=228cd25b0bc4778f1394279408731cbf600fd6db
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
tools="$sdk/build-tools/36.0.0"
android="$sdk/platforms/android-36/android.jar"
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$tools:$PATH"
export GIT_NO_LAZY_FETCH=1 GIT_OPTIONAL_LOCKS=0
mkdir -p "$out"
work=$(mktemp -d "$out/run.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
export TMPDIR="$work"

artifact() {
    local group=$1 name=$2 version=$3 suffix=${4:-jar}
    local files=("$cache/$group/$name/$version"/*/"$name-$version.$suffix")
    if [[ ${#files[@]} -ne 1 || ! -s ${files[0]} ]]; then
        echo "Missing or ambiguous offline artifact: $group:$name:$version ($suffix)" >&2
        return 1
    fi
    printf '%s' "${files[0]}"
}
kotlin() { artifact org.jetbrains.kotlin "$1" "${2:-2.2.21}"; }
ktx() { artifact org.jetbrains.kotlinx "$1" "$2"; }
join_cp() { local IFS=:; echo "$*"; }

# Only the designated files, always from the immutable revision.
live=system/taku-live/src/main
base="$live/java/org/agentos/live"
files=("$base"/{auth,control,log}
    "$base"/skydive/{SkydiveAgent,SkydiveCommands,SkydiveSession,SkydiveInk,ScreenFrame,SkydivePrompts,SkydiveSignaling,SkydivePeer,ModelLink,ScreenWebRtcFactory,CaptureClock,SpeechGate,SoundTap,MicrophoneLevel,SkydiveTurns,EarlyConnection,Ears}.kt
    "$live/java/org/webrtc/ScreenEncoderFactory.kt"
    "$live/assets"/webrtc-{NOTICES.md,sdk-LICENSE.txt})
if [[ ${1:-} != --ricky-only ]]; then
    files+=("$base"/skydive/ScreenDetail.kt "$base"/skydive/overlay/{SkydiveInkOverlay,InkLabelBackground,OverlayPalette}.kt)
fi
git -C "$repo" archive "$rev" -- "${files[@]}" | tar -xf - -C "$work"
# The command executor and RN compiler are on this Mac. Keep the original
# computer.platform for that host, and identify the Android media client separately.
[[ $(uname -s) == Darwin ]] || { echo "The QA host must be macOS" >&2; exit 1; }
# The upstream checkout is immutable. Only the transient QA copy is affected.
if [[ ${1:-} != --ricky-only ]]; then
    python3 -B ink/overlay.py "$work/$base/skydive/overlay/SkydiveInkOverlay.kt"
    python3 -B - "$work/$base/skydive/SkydiveSignaling.kt" <<'PYTHON'
from pathlib import Path
import sys
p = Path(sys.argv[1])
s = p.read_text()
for old, new in [
    ('Skydive/1.0 (macOS) SkydiveEvents/1', 'LiveOS-QA/1.0 (Android) SkydiveEvents/1'),
    ('.header("OAI-Client-Version", "26.1213.1002518")', ''),
    # Describe the actual local tool in session.context, never in session.input.
    # Use the same instructions for signaling and the diagnostic fingerprint.
    ('private val early: EarlyConnection = sharedEarly,',
     'private val early: EarlyConnection = sharedEarly,\n    private val localTools: String? = null,'),
    (') = SkydivePrompts.context(display, replies, abilities)',
     ''') = SkydivePrompts.context(display, replies, abilities).let { base ->
        when {
            localTools == null -> base
            replies == Replies.OVERLAY -> base.replace(SkydivePrompts.LIVE_OVERLAY, localTools)
            else -> base.replace(SkydivePrompts.LIVE_ACTIONS, localTools)
        }
    }'''),
    ('put("context", SkydivePrompts.context(display, replies, abilities))',
     'put("context", instructions(display, abilities))'),
]:
    if s.count(old) != 1:
        raise SystemExit("Unexpected upstream signaling source")
    s = s.replace(old, new)
p.write_text(s)
PYTHON
fi
src="$work/$live/java"
sources=("$src"/org/agentos/live/{auth,control,log,skydive}/*.kt "$src"/org/webrtc/ScreenEncoderFactory.kt)
case "${1:-}" in
    --ricky-only) ;;
    ''|--ink|--ink-replay|--compile-only)
        sources+=("$src"/org/agentos/live/skydive/overlay/*.kt)
        while IFS= read -r -d '' file; do sources+=("$file"); done < <(find src/main/kotlin -type f -name '*.kt' -print0)
        ;;
    *) echo "Usage: $0 [--ricky-only|--compile-only|--ink|--ink-replay]" >&2; exit 2 ;;
esac

if [[ ${1:-} == --ink-replay ]]; then
    sources+=("ink/InkReplayActivity.kt")
fi
webrtc=$(artifact io.github.webrtc-sdk android 150.7871.10 aar)
core=$(artifact androidx.core core-ktx 1.17.0 aar)
unzip -p "$webrtc" classes.jar > "$work/webrtc.jar"
unzip -p "$core" classes.jar > "$work/core-ktx.jar"
compiler=("$(kotlin kotlin-compiler-embeddable)" "$(kotlin kotlin-stdlib)" "$(kotlin kotlin-script-runtime)"
    "$(kotlin kotlin-reflect 1.6.10)" "$(kotlin kotlin-daemon-embeddable)"
    "$(ktx kotlinx-coroutines-core-jvm 1.8.0)" "$(artifact org.jetbrains annotations 13.0)")
runtime=("$(kotlin kotlin-stdlib)" "$(ktx kotlinx-coroutines-core-jvm 1.10.2)"
    "$(ktx kotlinx-coroutines-android 1.10.2)" "$(ktx kotlinx-serialization-json-jvm 1.9.0)"
    "$(ktx kotlinx-serialization-core-jvm 1.9.0)" "$(artifact com.squareup.okhttp3 okhttp 4.12.0)"
    "$(artifact com.squareup.okio okio-jvm 3.6.0)" "$work/webrtc.jar")
# The only AndroidX usages are the inline SharedPreferences.edit and Bitmap.scale.
# No AndroidX app manifest, resources or components are merged.
echo "Compiling ${#sources[@]} Kotlin files, Taku Live ${rev:0:8}"
java -Xmx2g -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=192m -cp "$(join_cp "${compiler[@]}")" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -jvm-target 17 -Xbackend-threads=3 -classpath "$(join_cp "$android" "$work/core-ktx.jar" "${runtime[@]}")" \
    -d "$work/skyqa.jar" "${sources[@]}"
if [[ ${1:-} == --ricky-only ]]; then
    d8 --min-api 31 --lib "$android" --output "$work/ricky-dex.zip" "$work/skyqa.jar"
    mv "$work/ricky-dex.zip" "$out/ricky-dex.zip"
    mv "$work/skyqa.jar" "$out/ricky.jar"
    echo "$out/ricky.jar"
    exit 0
fi
if [[ ${1:-} == --compile-only ]]; then
    mv "$work/skyqa.jar" "$out/skyqa.jar"
    echo "$out/skyqa.jar"
    exit 0
fi
unzip -p "$work/skyqa.jar" org/haipro/liveos/skyqa/MainActivity.class > /dev/null
manifest="src/main/AndroidManifest.xml"
if [[ ${1:-} == --ink ]]; then
    sed 's|<application |<uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" /><application |' "$manifest" > "$work/AndroidManifest.xml"
    manifest="$work/AndroidManifest.xml"
fi
replay_assets=()
if [[ ${1:-} == --ink-replay ]]; then
    mkdir "$work/replay"
    python3 -B ink/fixtures.py "$HOME/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/float-qa/one-tool" "$work/replay"
    cp ink/ReplayManifest.xml "$work/AndroidManifest.xml"
    manifest="$work/AndroidManifest.xml"
    replay_assets=(-A "$work/replay")
fi
if [[ ${1:-} == --ink-replay ]]; then
    aapt2 link -I "$android" --manifest "$manifest" "${replay_assets[@]}" -o "$work/base.apk"
else
    aapt2 link -I "$android" --manifest "$manifest" -o "$work/base.apk"
fi
# Pre-dex only third-party libraries. Always compile the app and all original
# Taku sources in a single Kotlin module, including internal interfaces.
cache_id=$(shasum -a 256 "$android" "$tools/lib/d8.jar" "${runtime[@]}" | cut -d ' ' -f 1 | shasum -a 256 | cut -d ' ' -f 1)
deps="$out/runtime-31-$cache_id.zip"
if [[ ! -s $deps ]]; then
    d8 --min-api 31 --lib "$android" --intermediate --output "$work/runtime.zip" "${runtime[@]}"
    mv "$work/runtime.zip" "$deps"
fi
d8_cp=()
for lib in "${runtime[@]}"; do d8_cp+=(--classpath "$lib"); done
d8 --min-api 31 --lib "$android" "${d8_cp[@]}" --output "$work/dex.zip" "$work/skyqa.jar" "$deps"
python3 -B - "$work" "$webrtc" "$work/$live/assets" "${runtime[@]}" <<'PY'
from pathlib import Path
from zipfile import ZipFile
import sys

work, webrtc, assets = map(Path, sys.argv[1:4])
with ZipFile(work / "base.apk", "a") as apk:
    with ZipFile(work / "dex.zip") as dex:
        for name in dex.namelist():
            if name.endswith(".dex"):
                apk.writestr(name, dex.read(name))
    with ZipFile(webrtc) as sdk:
        for abi in ("arm64-v8a", "x86_64"):
            name = abi + "/libjingle_peerconnection_so.so"
            apk.writestr("lib/" + name, sdk.read("jni/" + name))
    for asset in assets.iterdir():
        apk.write(asset, "assets/" + asset.name)
    # Android's coroutine dispatchers use ServiceLoader. OkHttp needs the suffix list.
    for path in sys.argv[4:]:
        with ZipFile(path) as jar:
            for name in jar.namelist():
                if name.startswith(("META-INF/services/", "okhttp3/internal/publicsuffix/")) and not name.endswith(("/", ".class")):
                    apk.writestr(name, jar.read(name))
PY
zipalign -P 16 -f 4 "$work/base.apk" "$work/aligned.apk"
# Local Android default debug key, never the platform or release key.
apksigner sign --ks "$HOME/.android/debug.keystore" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false \
    --out "$work/skyqa.apk" "$work/aligned.apk"
apksigner verify "$work/skyqa.apk"
zipalign -c -P 16 4 "$work/skyqa.apk"
mv "$work/skyqa.apk" "$out/skyqa.apk"
echo "$out/skyqa.apk"

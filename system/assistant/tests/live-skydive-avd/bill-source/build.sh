#!/usr/bin/env bash
# Android SDK only. No Gradle downloads, installation, or device access.
set -euo pipefail
umask 077
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
android="$sdk/platforms/android-36/android.jar"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:$sdk/build-tools/36.0.0:$PATH"
mkdir -p build
tmp=$(mktemp -d "$PWD/build/ledger.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/classes" "$tmp/dex" "$tmp/gen"
aapt2 compile --dir res -o "$tmp/res.zip"
aapt2 link -I "$android" --manifest AndroidManifest.xml --java "$tmp/gen" -o "$tmp/base.apk" "$tmp/res.zip"
javac --release 11 -encoding UTF-8 -classpath "$android" -d "$tmp/classes" \
    "$tmp/gen/org/haipro/liveos/ledger/R.java" MainActivity.java Ledger.java
jar --create --file "$tmp/compiled.jar" -C "$tmp/classes" .
d8 --min-api 31 --lib "$android" --output "$tmp/dex" "$tmp/compiled.jar"
(cd "$tmp/dex"; zip -q -0 "$tmp/base.apk" classes.dex)
zipalign -f 4 "$tmp/base.apk" "$tmp/aligned.apk"
apksigner sign --ks "$HOME/.android/debug.keystore" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --v4-signing-enabled false \
    --out "$tmp/bill-source.apk" "$tmp/aligned.apk"
apksigner verify "$tmp/bill-source.apk"
zipalign -c 4 "$tmp/bill-source.apk"
permissions=$(aapt2 dump permissions "$tmp/bill-source.apk")
if grep -q 'uses-permission' <<<"$permissions"; then echo "Unexpected permissions" >&2; exit 1; fi
mv "$tmp/bill-source.apk" build/bill-source.apk
echo "$PWD/build/bill-source.apk"

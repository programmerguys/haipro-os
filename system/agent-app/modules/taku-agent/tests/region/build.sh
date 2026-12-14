#!/bin/bash
# Standalone test-only APK. No launcher, app data, device install or privileged signing.
set -euo pipefail
cd "$(dirname "$0")/../../../../../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
module=system/agent-app/modules/taku-agent
probe="$module/tests/region"
bridge="$module/android/src/main/java/org/agentos/agent/bridge"
dest="$PWD/out/region-probe"
mkdir -p "$dest"
run=$(mktemp -d "$dest/build.XXXXXX")
trap 'rm -rf "$run"' EXIT
mkdir -p "$run/dex"
compile_jvm "$run/classes" "$ANDROID_JAR" \
  "$bridge"/genui/{GenUiAst,GenUiAstCodec,GenUiAstStore,GenUiPatchEngine,GenUiNativeRenderer,PersistentNodeMap,AndroidGenUiViewAdapter}.kt \
  "$bridge"/hotbundle/{HotBundleVerifier,HotBundleDelta}.kt "$probe/RegionProbe.kt"
"$JDK/bin/jar" cf "$run/classes.jar" -C "$run/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$run/dex" "$run/classes.jar" "$KOTLIN_LIB/kotlin-stdlib.jar"
"$TOOLS/aapt2" link -o "$run/base.apk" -I "$ANDROID_JAR" --manifest "$probe/AndroidManifest.xml"
(cd "$run/dex" && zip -q ../base.apk classes.dex)
"$TOOLS/zipalign" -f 4 "$run/base.apk" "$run/aligned.apk"
if [ ! -f "$dest/test.jks" ]; then
  "$JDK/bin/keytool" -genkeypair -alias test -keyalg RSA -dname "CN=Local Test Only" -validity 365 \
    -keystore "$dest/test.jks" -storepass android -keypass android
fi
"$TOOLS/apksigner" sign --ks "$dest/test.jks" --ks-pass pass:android --out "$dest/RegionProbe.apk" "$run/aligned.apk"
"$TOOLS/apksigner" verify "$dest/RegionProbe.apk"

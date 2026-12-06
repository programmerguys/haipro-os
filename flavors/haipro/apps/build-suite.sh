#!/bin/bash
# Builds and signs the HaiPro Suite APKs (HaiPro Daily, Memory, InkBoard, Pulse, Tools) on a Mac or Linux host
# with the Android SDK command-line tools only: aapt2 → javac → d8 → zipalign → apksigner. No Gradle, no
# dependencies beyond android.jar, so each APK is a few dozen kilobytes.
#
#   bash flavors/haipro/apps/build-suite.sh              # all five
#   bash flavors/haipro/apps/build-suite.sh daily pulse  # some
#   bash flavors/haipro/apps/build-suite.sh --list       # app ids and packages
#
# Output: out/haipro-suite/<app>.apk (+ SHA256SUMS). Environment:
#   ANDROID_HOME / ANDROID_SDK_ROOT   SDK (default ~/Library/Android/sdk, then ~/Android/Sdk)
#   HAIPRO_SUITE_PLATFORM             compile platform (default 36; must match targetSdkVersion)
#   HAIPRO_SUITE_BUILD_TOOLS          build-tools version (default: newest installed)
#   HAIPRO_SUITE_KEYSTORE             PKCS#12 keystore to sign with; HAIPRO_SUITE_KEY_ALIAS (default haipro-suite),
#                                     HAIPRO_SUITE_STOREPASS_FILE (file holding the store password)
#   HAIPRO_SUITE_OUT                  output directory (default <repo>/out/haipro-suite)
# Without HAIPRO_SUITE_KEYSTORE a local development key is created once under
# ${XDG_CONFIG_HOME:-~/.config}/haipro-suite/ (0700, password file 0600) and reused, so `adb install -r` keeps
# upgrading the same apps. It never enters the repository.
set -euo pipefail

APPS_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$APPS_DIR/../../.." && pwd)"
APPS=(daily memory inkboard pulse tools)

if [ "${1:-}" = --list ]; then
  for app in "${APPS[@]}"; do
    pkg=$(sed -n 's/.*package="\([^"]*\)".*/\1/p' "$APPS_DIR/$app/AndroidManifest.xml" | head -n 1)
    printf '%-9s %s\n' "$app" "$pkg"
  done
  exit 0
fi
if [ "$#" -gt 0 ]; then
  for app in "$@"; do
    case " ${APPS[*]} " in *" $app "*) ;; *) echo "Unknown app: $app (one of: ${APPS[*]})" >&2; exit 2;; esac
  done
  APPS=("$@")
fi

fail() { echo "build-suite: $*" >&2; exit 1; }

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  for candidate in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do [ -d "$candidate" ] && SDK="$candidate" && break; done
fi
[ -n "$SDK" ] && [ -d "$SDK" ] || fail "Android SDK not found; set ANDROID_HOME"
PLATFORM="${HAIPRO_SUITE_PLATFORM:-36}"
ANDROID_JAR="$SDK/platforms/android-$PLATFORM/android.jar"
[ -f "$ANDROID_JAR" ] || fail "missing $ANDROID_JAR (sdkmanager \"platforms;android-$PLATFORM\")"
if [ -n "${HAIPRO_SUITE_BUILD_TOOLS:-}" ]; then
  BT="$SDK/build-tools/$HAIPRO_SUITE_BUILD_TOOLS"
else
  BT=""
  for dir in $(ls -1 "$SDK/build-tools" 2>/dev/null | sort -t. -k1,1n -k2,2n -k3,3n); do
    [ -x "$SDK/build-tools/$dir/aapt2" ] && [ -x "$SDK/build-tools/$dir/d8" ] && [ -x "$SDK/build-tools/$dir/apksigner" ] && BT="$SDK/build-tools/$dir"
  done
fi
[ -n "$BT" ] && [ -x "$BT/aapt2" ] && [ -x "$BT/d8" ] && [ -x "$BT/zipalign" ] && [ -x "$BT/apksigner" ] || fail "no usable build-tools (aapt2, d8, zipalign, apksigner) under $SDK/build-tools"

jdk_major() { { "$1/bin/javac" -version 2>&1 || true; } | sed -n 's/^javac \([0-9]*\).*/\1/p' | head -n 1; }
JDK=""
candidates=("${JAVA_HOME:-}")
if [ -x /usr/libexec/java_home ]; then candidates+=("$(/usr/libexec/java_home -v 17+ 2>/dev/null || true)"); fi
for formula in openjdk@17 openjdk@21 openjdk; do
  for prefix in /opt/homebrew/opt /usr/local/opt; do candidates+=("$prefix/$formula" "$prefix/$formula/libexec/openjdk.jdk/Contents/Home"); done
done
if command -v javac >/dev/null 2>&1; then
  candidates+=("$(python3 -c 'import os,shutil;print(os.path.dirname(os.path.dirname(os.path.realpath(shutil.which("javac")))))')")
fi
for candidate in "${candidates[@]}"; do
  [ -n "$candidate" ] && [ -x "$candidate/bin/javac" ] && [ -x "$candidate/bin/keytool" ] || continue
  major=$(jdk_major "$candidate")
  if [ "${major:-0}" -ge 17 ]; then JDK="$candidate"; break; fi
done
[ -n "$JDK" ] || fail "JDK 17+ not found; set JAVA_HOME"
export JAVA_HOME="$JDK" PATH="$JDK/bin:$PATH"
command -v zip >/dev/null || fail "zip not found"

# ---------------------------------------------------------------- signing key
KEYSTORE="${HAIPRO_SUITE_KEYSTORE:-}"
ALIAS="${HAIPRO_SUITE_KEY_ALIAS:-haipro-suite}"
PASS_FILE="${HAIPRO_SUITE_STOREPASS_FILE:-}"
if [ -z "$KEYSTORE" ]; then
  KEY_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/haipro-suite"
  KEYSTORE="$KEY_DIR/dev-signing.p12"
  PASS_FILE="$KEY_DIR/dev-signing.pass"
  if [ ! -f "$KEYSTORE" ]; then
    (umask 077; mkdir -p "$KEY_DIR")
    chmod 700 "$KEY_DIR"
    (umask 077; python3 -c 'import secrets;print(secrets.token_urlsafe(24))' > "$PASS_FILE")
    keytool -genkeypair -storetype PKCS12 -keystore "$KEYSTORE" -alias "$ALIAS" -keyalg EC -groupname secp256r1 \
      -sigalg SHA256withECDSA -validity 10000 -dname "CN=HaiPro Suite Development" \
      -storepass:file "$PASS_FILE" >/dev/null 2>&1 || fail "could not create the development signing key"
    chmod 600 "$KEYSTORE" "$PASS_FILE"
    echo "Created development signing key $KEYSTORE"
  fi
fi
[ -f "$KEYSTORE" ] || fail "keystore not found: $KEYSTORE"
[ -n "$PASS_FILE" ] && [ -f "$PASS_FILE" ] || fail "set HAIPRO_SUITE_STOREPASS_FILE for $KEYSTORE"

OUT="${HAIPRO_SUITE_OUT:-$REPO/out/haipro-suite}"
mkdir -p "$OUT"
SHARED="$APPS_DIR/shared"

build_one() {
  local app="$1" src="$APPS_DIR/$1" work="$OUT/build/$1"
  [ -f "$src/AndroidManifest.xml" ] || fail "missing $src/AndroidManifest.xml"
  python3 -c 'import shutil,sys; shutil.rmtree(sys.argv[1], ignore_errors=True)' "$work"
  mkdir -p "$work/gen" "$work/classes" "$work/dex"
  "$BT/aapt2" compile --dir "$SHARED/res" -o "$work/shared.zip"
  "$BT/aapt2" compile --dir "$src/res" -o "$work/app.zip"
  "$BT/aapt2" link -I "$ANDROID_JAR" --manifest "$src/AndroidManifest.xml" --java "$work/gen" \
    --auto-add-overlay -o "$work/unsigned.apk" "$work/shared.zip" -R "$work/app.zip"
  local target
  target=$("$BT/aapt2" dump badging "$work/unsigned.apk" | sed -n "s/^targetSdkVersion:'\([0-9]*\)'.*/\1/p")
  [ "$target" = "$PLATFORM" ] || fail "$app: targetSdkVersion $target does not match platform $PLATFORM"
  find "$SHARED/src" "$src/src" "$work/gen" -name '*.java' > "$work/sources.txt"
  javac --release 17 -encoding UTF-8 -nowarn -Xlint:-options -classpath "$ANDROID_JAR" -d "$work/classes" @"$work/sources.txt"
  find "$work/classes" -name '*.class' > "$work/classes.txt"
  "$BT/d8" --release --min-api "$PLATFORM" --lib "$ANDROID_JAR" --output "$work/dex" @"$work/classes.txt"
  (cd "$work/dex" && zip -q -X "$work/unsigned.apk" classes.dex)
  "$BT/zipalign" -P 16 -f 4 "$work/unsigned.apk" "$work/aligned.apk"
  "$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$ALIAS" --ks-pass "file:$PASS_FILE" \
    --out "$OUT/$app.apk" "$work/aligned.apk"
  rm -f "$OUT/$app.apk.idsig"
  "$BT/apksigner" verify --min-sdk-version "$PLATFORM" "$OUT/$app.apk" || fail "$app: apksigner verify failed"
}

for app in "${APPS[@]}"; do
  echo "== $app"
  build_one "$app"
done

echo
printf '%-9s %-20s %9s  %s\n' APP PACKAGE BYTES SHA256
(cd "$OUT" && for app in "${APPS[@]}"; do
  pkg=$("$BT/aapt2" dump packagename "$app.apk")
  bytes=$(wc -c < "$app.apk" | tr -d ' ')
  sha=$(shasum -a 256 "$app.apk" | cut -d' ' -f1)
  printf '%-9s %-20s %9s  %s\n' "$app" "$pkg" "$bytes" "$sha"
done)
(cd "$OUT" && shasum -a 256 *.apk > SHA256SUMS)
echo "apksigner verify: OK for ${APPS[*]} → $OUT"

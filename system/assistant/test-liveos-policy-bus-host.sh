#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# PR A3 host test: the Live Policy Bus (LivePolicyActions / LivePolicyBus / LivePolicyHosts / LivePolicyHistory)
# against the real policy kernel (system/live-kernel/java) and a fake app host running the kernel's PolicyHost over
# temporary directories. Spec §5.4 DoD (local) and §5.12 A3.
#
#   1. android.jar pass: the bus compiles against android.jar alone (org.json from the platform, where JSONException
#      is a checked exception) with -Xlint:all -Werror, check-android-api.py finds no member ART lacks, and d8
#      (--min-api 36, as build.sh) dexes the classes.
#   2. JVM pass: the same sources plus the tests, with the pinned org.json jar first on the classpath, then the
#      four suites.
# Needs JDK 17+, the Android SDK (android.jar of TAKU_ANDROID_API, default 36) and the pinned org.json jar.
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then JDK=/opt/homebrew/opt/openjdk@17; fi
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
ANDROID_JAR="$SDK/platforms/android-${TAKU_ANDROID_API:-36}/android.jar"
[ -f "$ANDROID_JAR" ] || { echo "No $ANDROID_JAR: set ANDROID_SDK_ROOT (or TAKU_ANDROID_API)." >&2; exit 1; }
task_out="$PWD/out/liveos-policy-bus-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
mkdir -p "$(dirname "$task_json")"
python3 - "$task_json" <<'PY'
import hashlib,pathlib,sys
sys.path.insert(0, str(pathlib.Path('scripts').resolve()))
from download_retry import download
path=pathlib.Path(sys.argv[1])
digest='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest()!=digest:
    data=download('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar')
    assert hashlib.sha256(data).hexdigest()==digest
    path.write_bytes(data)
PY
rm -rf "$task_out"
mkdir -p "$task_out/android" "$task_out/classes" "$task_out/tmp"
lab=system/assistant/broker/org/agentos/lab
bus_sources=("$lab"/LivePolicyActions.java "$lab"/LivePolicyBus.java "$lab"/LivePolicyHosts.java "$lab"/LivePolicyHistory.java "$lab"/LiveOsFamilies.java)
kernel_sources=()
while IFS= read -r f; do kernel_sources+=("$f"); done < <(find system/live-kernel/java -name '*.java' | LC_ALL=C sort)

echo '== android.jar pass (JSONException checked, -Xlint:all -Werror)'
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -encoding UTF-8 -cp "$ANDROID_JAR" -d "$task_out/android" \
  "${bus_sources[@]}" "${kernel_sources[@]}"
(cd "$task_out/android" && "$JDK/bin/jar" cf ../android.jar .)
python3 system/assistant/scripts/check-android-api.py "$ANDROID_JAR" "$task_out/android.jar"
d8="$SDK/build-tools/${TAKU_BUILD_TOOLS:-36.0.0}/d8"
if [ -x "$d8" ]; then
  mkdir -p "$task_out/dex"
  JAVA_HOME="$JDK" "$d8" --min-api 36 --lib "$ANDROID_JAR" --output "$task_out/dex" "$task_out/android.jar"
  echo "d8 --min-api 36: $(wc -c < "$task_out/dex/classes.dex" | tr -d ' ') bytes of dex"
else
  echo "d8 not found under $SDK/build-tools: dex step skipped"
fi

echo '== JVM pass'
"$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$task_json:$ANDROID_JAR" -d "$task_out/classes" \
  "${bus_sources[@]}" "${kernel_sources[@]}" system/assistant/tests/liveos-policy-bus/org/agentos/lab/*.java
cp=("$task_out/classes:$task_json:$ANDROID_JAR")
props=(-Dspec=spec/live-policy "-Dtmp=$task_out/tmp")
for suite in LivePolicyBusTest LivePolicyHostsTest LivePolicyHistoryTest LivePolicyActionsTest; do
  echo "== $suite"
  "$JDK/bin/java" "${props[@]}" -cp "${cp[@]}" "org.agentos.lab.$suite"
done
rm -rf "$task_out/tmp"
echo 'liveos policy bus host tests: all suites passed'

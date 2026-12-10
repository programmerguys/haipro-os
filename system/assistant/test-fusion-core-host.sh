#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Fusion FM-0 host test: the fusion/* family (FusionActions and its groups), FusionFeed (seq, coalescing, a failing
# section, long poll, delivery held until the directory exists) and BroadcastNotifier's task listener. Only the
# listed sources are compiled, so no Fusion group class is ever on the classpath: the test stands groups in itself.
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
task_out="$PWD/out/fusion-core-host"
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
mkdir -p "$task_out/android" "$task_out/classes"
lab=system/assistant/broker/org/agentos/lab
fusion_sources=("$lab"/FusionActions.java "$lab"/FusionFeed.java "$lab"/LiveOsFamilies.java "$lab"/LivePolicyHosts.java "$lab"/BroadcastNotifier.java)
kernel_sources=()
while IFS= read -r f; do kernel_sources+=("$f"); done < <(find system/live-kernel/java -name '*.java' | LC_ALL=C sort)

# android.jar alone: org.json's JSONException is checked there (a host test with the real org.json cannot see it).
echo '== android.jar pass (JSONException checked, -Xlint:all -Werror)'
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -encoding UTF-8 -cp "$ANDROID_JAR" -d "$task_out/android" \
  "${fusion_sources[@]}" "${kernel_sources[@]}"
(cd "$task_out/android" && "$JDK/bin/jar" cf ../android.jar .)
python3 system/assistant/scripts/check-android-api.py "$ANDROID_JAR" "$task_out/android.jar"

echo '== JVM pass'
"$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$task_json:$ANDROID_JAR" -d "$task_out/classes" \
  "${fusion_sources[@]}" "${kernel_sources[@]}" system/assistant/tests/fusion-core/org/agentos/lab/FusionCoreTest.java
for group in FusionTaskActions FusionSideKeyActions FusionFieldActions FusionSavedActions FusionPageActions FusionWheelActions FusionFleetActions; do
  [ ! -e "$task_out/classes/org/agentos/lab/$group.class" ] || { echo "a Fusion group class leaked into the test classpath: $group" >&2; exit 1; }
done
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.FusionCoreTest

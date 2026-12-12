#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Fusion FM-1 host test: FusionTasks (the contract §1.3 mapping table), FusionTaskSources (phone task directories,
# event proposals, Mac delegates), FusionLedger (budget across restarts, hidden, answered once) and the
# FusionTaskActions group (actions, feed sections, the idle poller). Only the listed sources are compiled: the live
# wiring (FusionTaskWiring) is not, so the test stands its sources in itself. The snapshot it produces is checked
# against spec/fusion/feed.schema.json. Needs JDK 17+, the Android SDK (android.jar of TAKU_ANDROID_API, default 36)
# and the pinned org.json jar; the Assistant side (FusionTaskNoticesText) also needs kotlinc (TAKU_KOTLINC, or the
# toolchain scripts/kotlin-env.sh finds).
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then JDK=/opt/homebrew/opt/openjdk@17; fi
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
ANDROID_JAR="$SDK/platforms/android-${TAKU_ANDROID_API:-36}/android.jar"
[ -f "$ANDROID_JAR" ] || { echo "No $ANDROID_JAR: set ANDROID_SDK_ROOT (or TAKU_ANDROID_API)." >&2; exit 1; }
task_out="$PWD/out/fusion-tasks-host"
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
sources=("$lab"/FusionActions.java "$lab"/FusionFeed.java "$lab"/LiveOsFamilies.java "$lab"/LivePolicyHosts.java "$lab"/BroadcastNotifier.java
  "$lab"/FusionTasks.java "$lab"/LiveGroupAlerts.java "$lab"/FusionLedger.java "$lab"/FusionTaskSources.java "$lab"/FusionTaskActions.java)
kernel_sources=()
while IFS= read -r f; do kernel_sources+=("$f"); done < <(find system/live-kernel/java -name '*.java' | LC_ALL=C sort)

# android.jar alone: org.json's JSONException is checked there (a host test with the real org.json cannot see it).
echo '== android.jar pass (JSONException checked, -Xlint:all -Werror)'
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -encoding UTF-8 -cp "$ANDROID_JAR" -d "$task_out/android" \
  "${sources[@]}" "${kernel_sources[@]}"
(cd "$task_out/android" && "$JDK/bin/jar" cf ../android.jar .)
python3 system/assistant/scripts/check-android-api.py "$ANDROID_JAR" "$task_out/android.jar"

echo '== JVM pass'
"$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$task_json:$ANDROID_JAR" -d "$task_out/classes" \
  "${sources[@]}" "${kernel_sources[@]}" system/assistant/tests/fusion-tasks/org/agentos/lab/FusionTasksTest.java
[ ! -e "$task_out/classes/org/agentos/lab/FusionTaskWiring.class" ] || { echo 'the live wiring leaked into the test classpath' >&2; exit 1; }
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.FusionTasksTest "$task_out/snapshot.json"

echo '== the produced snapshot against spec/fusion/feed.schema.json'
python3 -B - "$task_out/snapshot.json" <<'PY'
import pathlib, sys
sys.path.insert(0, str(pathlib.Path('flavors/haipro/fusion/cli').resolve()))
import feed
for name in (sys.argv[1], sys.argv[1] + '.group'):
    problems = feed.snapshot_problems(pathlib.Path(name).read_text(encoding='utf-8'))
    if problems:
        raise SystemExit('snapshot does not match the schema: ' + '; '.join(problems[:5]))
    print('  ok   snapshot matches haipro.fusion-feed/1')
PY

echo '== Assistant: one notification per task (FusionTaskNoticesText)'
source scripts/compile-jvm.sh
notices_out="$task_out/notices"
compile_jvm "$notices_out" "$task_json:$ANDROID_JAR" system/assistant/src/org/agentos/assistant/FusionTaskNoticesText.kt
"$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$notices_out:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$notices_out" \
  system/assistant/tests/fusion-tasks/org/agentos/assistant/FusionTaskNoticesTest.java
"$JDK/bin/java" -cp "$notices_out:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.FusionTaskNoticesTest

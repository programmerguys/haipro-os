#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Fusion FM-5 host test: the -1 page's group (fusion/rules/get|set|recent, fusion/apps/list) on the real ambient
# perception hub and event bus: presets write the same configuration a hand-written ambient/config call gives, a rule's
# switch changes nothing else, today's counts survive a broker restart and start again on a new local day, and the
# notch's two settings go through the ledger's named hooks or are refused. javac pulls in only what the two sources
# reference (-sourcepath), so no other Fusion group is ever on the classpath.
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
task_out="$PWD/out/fusion-rules-host"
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
mkdir -p "$task_out/android" "$task_out/android-deps" "$task_out/classes"
lab=system/assistant/broker/org/agentos/lab
page_sources=("$lab"/FusionPageActions.java "$lab"/FusionRulesView.java)
sourcepath=system/assistant/broker:system/assistant/src:system/live-kernel/java

# android.jar alone: org.json's JSONException is checked there (a host test with the real org.json cannot see it).
# What the page sources reference is compiled first, as the broker build compiles it; then the two page sources alone
# with -Xlint:all -Werror, so the gate is on this PR's files and not on every class they reach.
echo '== android.jar pass (JSONException checked, -Xlint:all -Werror on the page sources)'
"$JDK/bin/javac" --release 17 -encoding UTF-8 -nowarn -cp "$ANDROID_JAR" -sourcepath "$sourcepath" -implicit:class -proc:none -d "$task_out/android-deps" \
  "$lab"/HaiproControl.java "$lab"/AmbientEventHub.java "$lab"/AmbientEventStore.java "$lab"/HaiproStateFile.java "$lab"/FusionActions.java "$lab"/FusionFeed.java \
  system/live-kernel/java/com/haipro/live/policy/Builtins.java
for leaked in FusionPageActions FusionRulesView; do
  [ ! -e "$task_out/android-deps/org/agentos/lab/$leaked.class" ] || { echo "an existing class references $leaked by name (contract 3.0 rule 3)" >&2; exit 1; }
done
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -encoding UTF-8 -cp "$ANDROID_JAR:$task_out/android-deps" -proc:none -d "$task_out/android" "${page_sources[@]}"
(cd "$task_out/android" && "$JDK/bin/jar" cf ../android.jar .)
python3 system/assistant/scripts/check-android-api.py "$ANDROID_JAR" "$task_out/android.jar"

echo '== JVM pass'
"$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$task_json:$ANDROID_JAR" -sourcepath "$sourcepath" -implicit:class -proc:none \
  -d "$task_out/classes" "${page_sources[@]}" "$lab"/FusionActions.java "$lab"/FusionFeed.java \
  system/assistant/tests/fusion-rules/org/agentos/lab/FusionRulesTest.java
for group in FusionTaskActions FusionSideKeyActions FusionFieldActions FusionSavedActions FusionWheelActions FusionFleetActions; do
  [ ! -e "$task_out/classes/org/agentos/lab/$group.class" ] || { echo "another Fusion group leaked into the test classpath: $group" >&2; exit 1; }
done
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.FusionRulesTest

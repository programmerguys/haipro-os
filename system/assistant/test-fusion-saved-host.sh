#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Fusion FM-4 host test: FusionSavedStore (five kinds, the three limits, staged-path rules, dedupe, crash leftovers),
# FusionSavedUnion (Notebook merge, paging, Notebook down or slow), FusionEntryOneShot (concurrency, cancel, timeout)
# and FusionSavedActions through FusionActions with the feed's saved section. NotebookBridge, PhoneAppCatalog and
# AgyOneShot (and ProactiveEventBus.Persistence) are stand-ins with the real signatures (tests/fusion-saved/stubs); the signatures are checked against the
# real sources below, so a change there fails here instead of at runtime.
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
task_out="$PWD/out/fusion-saved-host"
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
lab=system/assistant/broker/org/agentos/lab
stubs=system/assistant/tests/fusion-saved/stubs/org/agentos/lab

echo '== stand-in signatures match the real classes'
grep -q 'static JSONObject provider(int user, String method, JSONObject args) throws Exception' "$lab/NotebookBridge.java"
grep -q 'static int currentUser() *throws Exception' "$lab/PhoneAppCatalog.java"
grep -q 'static boolean ready()' "$lab/AgyOneShot.java"
grep -q 'final class HaiproStateFile implements ProactiveEventBus.Persistence' "$lab/HaiproStateFile.java"
python3 - "$lab/ProactiveEventBus.java" <<'PY'
import re,sys
src=open(sys.argv[1],encoding='utf-8').read()
m=re.search(r'interface Persistence \{(.*?)\n    \}',src,re.S)
body=re.sub(r'/\*\*.*?\*/','',m.group(1),flags=re.S).split()
assert ' '.join(body)=='JSONObject load() throws Exception; void save(JSONObject state) throws Exception;', body
PY
grep -q 'static String complete(String model, String instructions, JSONArray content, long timeoutMillis) throws Exception' "$lab/AgyOneShot.java"

rm -rf "$task_out"
mkdir -p "$task_out/android" "$task_out/classes"
fusion_sources=("$lab"/FusionActions.java "$lab"/FusionFeed.java "$lab"/LiveOsFamilies.java "$lab"/LivePolicyHosts.java
  "$lab"/HaiproStateFile.java "$stubs"/ProactiveEventBus.java
  "$lab"/FusionSavedStore.java "$lab"/FusionSavedUnion.java "$lab"/FusionEntryOneShot.java "$lab"/FusionSavedActions.java
  "$stubs"/NotebookBridge.java "$stubs"/PhoneAppCatalog.java "$stubs"/AgyOneShot.java)
kernel_sources=()
while IFS= read -r f; do kernel_sources+=("$f"); done < <(find system/live-kernel/java -name '*.java' | LC_ALL=C sort)

# android.jar alone: org.json's JSONException is checked there (a host test with the real org.json cannot see it).
echo '== android.jar pass (JSONException checked, -Xlint:all -Werror)'
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -encoding UTF-8 -cp "$ANDROID_JAR" -d "$task_out/android" \
  "${fusion_sources[@]}" "${kernel_sources[@]}"
rm -f "$task_out/android/org/agentos/lab/"{NotebookBridge,PhoneAppCatalog,AgyOneShot,ProactiveEventBus}*.class
(cd "$task_out/android" && "$JDK/bin/jar" cf ../android.jar .)
python3 system/assistant/scripts/check-android-api.py "$ANDROID_JAR" "$task_out/android.jar"

echo '== JVM pass'
"$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$task_json:$ANDROID_JAR" -d "$task_out/classes" \
  "${fusion_sources[@]}" "${kernel_sources[@]}" system/assistant/tests/fusion-saved/org/agentos/lab/FusionSavedTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.FusionSavedTest

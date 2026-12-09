#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# PR B4 host test: the evolve ledger (evolve/*), the shell/* phone entry and the lane adapters, over fake lanes,
# fake families and a fake guard (spec §5.9 local DoD). Two compiles:
#   1. against android.jar alone (when an SDK is present): proves the broker classes build where org.json's
#      JSONException is a checked exception, the way build.sh compiles them;
#   2. against the JDK + the pinned org.json jar, then runs EvolveLedgerTest.
# Only LiveOsFamilies and the B4 classes are compiled (-implicit:none, no -sourcepath): nothing else of the broker.
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
if [ -z "$JDK" ] && command -v brew >/dev/null 2>&1; then
  for formula in openjdk@21 openjdk@17 openjdk; do
    candidate="$(brew --prefix "$formula" 2>/dev/null || true)/libexec/openjdk.jdk/Contents/Home"
    if [ -x "$candidate/bin/javac" ]; then JDK="$candidate"; break; fi
  done
fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
task_out="$PWD/out/liveos-evolve-host"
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
sources=("$lab/LiveOsFamilies.java" "$lab/EvolveObjects.java" "$lab/EvolveLane.java" "$lab/EvolveLedger.java"
  "$lab/EvolveMaterializer.java" "$lab/EvolveReconciler.java" "$lab/EvolveActions.java" "$lab/ShellLaneActions.java")
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
android_jar="$sdk/platforms/android-${TAKU_ANDROID_API:-36}/android.jar"
if [ -f "$android_jar" ]; then
  rm -rf "$task_out/android"; mkdir -p "$task_out/android"
  "$JDK/bin/javac" --release 17 -Xlint:-options -cp "$android_jar" -d "$task_out/android" -implicit:none "${sources[@]}"
  echo "android.jar compile: ok"
else
  echo "android.jar compile: skipped (no $android_jar)"
fi
rm -rf "$task_out/classes"; mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" -implicit:none "${sources[@]}" \
  system/assistant/tests/liveos-evolve/org/agentos/lab/EvolveLedgerTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.lab.EvolveLedgerTest

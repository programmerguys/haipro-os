#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Living OS Proactive triggers: LiveMorphActions (`haipro` op livemorph/*) on the real livedata/* family with recording signals.
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
if [ -z "$JDK" ] && [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then JDK=/opt/homebrew/opt/openjdk@17; fi
if [ -z "$JDK" ] && command -v javac >/dev/null 2>&1; then
  JDK=$(python3 -c 'import os,shutil;print(os.path.dirname(os.path.dirname(os.path.realpath(shutil.which("javac")))))')
fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
task_out="$PWD/out/liveos-livemorph-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
mkdir -p "$(dirname "$task_json")" "$task_out"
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
rm -rf "$task_out/classes"
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -cp "$task_json" -d "$task_out/classes" \
 $lab/LiveOsFamilies.java $lab/LiveDataActions.java $lab/LiveMorphActions.java \
 system/assistant/tests/liveos-livemorph/org/agentos/lab/LiveMorphActionsHostTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.lab.LiveMorphActionsHostTest

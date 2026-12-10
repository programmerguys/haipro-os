#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# PR A0 host test: the Live-OS seam in the `haipro` op (LiveOsFamilies + HaiproControl). javac pulls in only the
# broker classes HaiproControl references (-sourcepath), so a later family class added to the package is never
# compiled here: this test always sees "no family in the jar" unless it stands one in itself.
# Needs only a JDK 17+ and the pinned org.json jar.
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
if [ -z "$JDK" ] && command -v brew >/dev/null 2>&1; then
  candidate="$(brew --prefix openjdk@21 2>/dev/null || true)/libexec/openjdk.jdk/Contents/Home"
  [ ! -x "$candidate/bin/javac" ] || JDK="$candidate"
fi
if [ -z "$JDK" ] && command -v javac >/dev/null 2>&1; then
  JDK=$(python3 -c 'import os,shutil;print(os.path.dirname(os.path.dirname(os.path.realpath(shutil.which("javac")))))')
fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
task_out="$PWD/out/liveos-families-host"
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
rm -rf "$task_out/classes"
mkdir -p "$task_out/classes"
lab=system/assistant/broker/org/agentos/lab
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" -implicit:class \
 -sourcepath system/assistant/broker:system/assistant/src:system/live-kernel/java \
 $lab/LiveOsFamilies.java $lab/HaiproControl.java system/live-kernel/java/com/haipro/live/LiveKernel.java \
 system/assistant/tests/liveos-families/org/agentos/lab/LiveOsFamiliesTest.java
for family in LivePolicyActions ShellLaneActions StateActions HotPatchActions EvolveActions FusionActions; do
  [ ! -e "$task_out/classes/org/agentos/lab/$family.class" ] || { echo "a family class leaked into the test classpath: $family" >&2; exit 1; }
done
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.lab.LiveOsFamiliesTest

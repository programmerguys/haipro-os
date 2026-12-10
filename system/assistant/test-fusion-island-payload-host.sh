#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Fusion FM-1: the notch's island payload goldens (spec/fusion/fixtures/island/, built by FusionIslandPayloads and
# compared by FusionIslandPayloadTest) through SystemUI's real validator, system/island IslandPayload.java (identical
# at v1.4.3, v1.4.4 and HEAD), compiled with the island tests' own host shims. Needs JDK 17+ and the pinned org.json.
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then JDK=/opt/homebrew/opt/openjdk@17; fi
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
task_out="$PWD/out/fusion-island-payload-host"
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
mkdir -p "$task_out"
"$JDK/bin/javac" --release 17 -encoding UTF-8 -cp "$task_json" -d "$task_out" system/island/tests/host-shims/android/util/*.java \
  system/island/src/com/android/systemui/taku/island/IslandPayload.java \
  system/assistant/tests/fusion-island-payload/FusionIslandPayloadHostTest.java
"$JDK/bin/java" -cp "$task_out:$task_json" FusionIslandPayloadHostTest spec/fusion/fixtures/island

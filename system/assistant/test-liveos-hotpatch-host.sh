#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# PR B3 host test (Live-OS spec §5.8 local DoD): OnDeviceHotPatchService, MicroLinker, OverlaySet, HotPatchSigner,
# EvolveKit and HotInboxDelivery against the golden vectors in flavors/haipro/tests/fixtures/liveos-hotpatch, plus
# the JavaScript kit builder (build-evolve-kit.test.cjs) and the host CLI (test_liveos_hotpatch.py).
# Own compile list (spec §5.0 rule 4): only the B3 classes, the A0 seam and android.system stand-ins.
#
#   bash system/assistant/test-liveos-hotpatch-host.sh            # Java + node + python
#   HAIPRO_REAL_KIT=DIR HAIPRO_REAL_APP_JS=FILE bash …            # also link a real kit back to its app.js
#   LIVEOS_HOTPATCH_GOLDEN_CHECK=1 bash …                         # also regenerate the golden vectors and diff
# Needs a JDK 17+, node and python3; the golden check also needs an Ed25519-capable openssl.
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
task_out="$PWD/out/liveos-hotpatch-host"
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
stubs=system/assistant/tests/liveos-hotpatch
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -cp "$task_json" -d "$task_out/classes" \
 $lab/LiveOsFamilies.java $lab/HotPatchActions.java $lab/HotPatchRejected.java $lab/HotPatchSigner.java $lab/MicroLinker.java \
 $lab/OverlaySet.java $lab/EvolveKit.java $lab/HotInboxDelivery.java $lab/OnDeviceHotPatchService.java \
 $stubs/android/system/*.java $stubs/android/os/*.java \
 $stubs/org/agentos/lab/HotPatchHostTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json" org.agentos.lab.HotPatchHostTest
node --test system/agent-app/scripts/build-evolve-kit.test.cjs
python3 -B -m unittest flavors/haipro/tests/test_liveos_hotpatch.py
if [ "${LIVEOS_HOTPATCH_GOLDEN_CHECK:-}" = 1 ]; then
  python3 flavors/haipro/tests/fixtures/liveos-hotpatch/generate.py --check
fi

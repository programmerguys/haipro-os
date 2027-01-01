#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# On-device self-evolve host test (liveui/*): LiveUiWorkspace, LiveUiKit, LiveUiCompiler, LiveUiHistory (the personal
# branch: undo/checkout/tag/export) and LiveUiActions on top of
# the B3 hot patcher (OnDeviceHotPatchService + the simulated TakuAgent of HotPatchHostTest), with the real esbuild
# of the version the phone runs (host build, fetched from npm and checked against its published sha512); plus the
# JavaScript kit builder (build-liveui-kit.test.cjs) and the host CLI (test_liveos_liveui.py). The real src/ tree of
# this checkout is compiled for the phone every run (LiveUiHostTest.realSource).
#
#   bash system/assistant/test-liveos-liveui-host.sh
#   HAIPRO_ESBUILD_HOST=/path/to/esbuild bash …                      # use this esbuild 0.25.10 (no download)
#   HAIPRO_HERMESC=/path/to/hermesc bash …                           # default: system/agent-app/node_modules/hermes-compiler
#   HAIPRO_REAL_LIVEUI_KIT=DIR HAIPRO_REAL_EVOLVE_KIT=DIR bash …     # also compile + link a real base's live UI
# Needs a JDK 17+, node, python3 and system/agent-app/node_modules (typescript, hermes-compiler).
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
task_out="$PWD/out/liveos-liveui-host"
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
esbuild="${HAIPRO_ESBUILD_HOST:-}"
if [ -z "$esbuild" ]; then
  esbuild=$(python3 - "$task_out" <<'PY'
import base64,gzip,hashlib,io,os,pathlib,platform,sys,tarfile
sys.path.insert(0, str(pathlib.Path('scripts').resolve()))
from download_retry import download
# @esbuild/<platform>@0.25.10 (the version LiveUiCompiler pins for android-arm64), npm dist.integrity.
INTEGRITY = {
    'darwin-arm64': 'JC74bdXcQEpW9KkV326WpZZjLguSZ3DfS8wrrvPMHgQOIEIG/sPXEN/V8IssoJhbefLRcRqw6RQH2NnpdprtMA==',
    'darwin-x64': 'tguWg1olF6DGqzws97pKZ8G2L7Ig1vjDmGTwcTuYHbuU6TTjJe5FXbgs5C1BBzHbJ2bo1m3WkQDbWO2PvamRcg==',
    'linux-x64': 'QSX81KhFoZGwenVyPoberggdW1nrQZSvfVDAIUXr3WqLRZGZqWk/P4T8p2SP+de2Sr5HPcvjhcJzEiulKgnxtA==',
    'linux-arm64': '5luJWN6YKBsawd5f9i4+c+geYiVEw20FVW5x0v1kEMWNq8UctFjDiMATBxLvmmHA4bf7F6hTRaJgtghFr9iziQ==',
}
machine = {'x86_64': 'x64', 'amd64': 'x64', 'arm64': 'arm64', 'aarch64': 'arm64'}[platform.machine().lower()]
name = f"{sys.platform.replace('linux2', 'linux')}-{machine}"
out = pathlib.Path(sys.argv[1]) / f'esbuild-{name}-0.25.10'
if not out.exists():
    tgz = download(f'https://registry.npmjs.org/@esbuild/{name}/-/{name}-0.25.10.tgz')
    assert base64.b64encode(hashlib.sha512(tgz).digest()).decode() == INTEGRITY[name], 'esbuild tarball integrity'
    with tarfile.open(fileobj=io.BytesIO(tgz), mode='r:gz') as tar:
        data = tar.extractfile('package/bin/esbuild').read()
    out.write_bytes(data)
    out.chmod(0o755)
print(out)
PY
)
fi
# The app's hermesc (hermes-compiler, what the base build compiles with): the Hermes checks read its IR, because the
# app's Hermes has no ES6 block scoping and Node does (LiveUiHermes).
hermesc="${HAIPRO_HERMESC:-}"
if [ -z "$hermesc" ]; then
  case "$(uname -s)" in Darwin) hermes_dir=osx-bin ;; *) hermes_dir=linux64-bin ;; esac
  hermesc="system/agent-app/node_modules/hermes-compiler/hermesc/$hermes_dir/hermesc"
fi
[ -x "$hermesc" ] || { echo "No hermesc at $hermesc: run npm ci in system/agent-app or set HAIPRO_HERMESC." >&2; exit 1; }
rm -rf "$task_out/classes"
mkdir -p "$task_out/classes"
lab=system/assistant/broker/org/agentos/lab
stubs=system/assistant/tests/liveos-hotpatch
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -cp "$task_json" -d "$task_out/classes" \
 $lab/LiveOsFamilies.java $lab/HotPatchActions.java $lab/HotPatchRejected.java $lab/HotPatchSigner.java $lab/MicroLinker.java \
 $lab/OverlaySet.java $lab/EvolveKit.java $lab/HotInboxDelivery.java $lab/OnDeviceHotPatchService.java \
 $lab/LiveBaseArchive.java $lab/LiveUiWorkspace.java $lab/LiveUiKit.java $lab/LiveUiHermes.java $lab/LiveUiCompiler.java $lab/LiveUiHistory.java $lab/LiveUiSource.java $lab/LiveUiActions.java $lab/LiveUiPhoneTool.java $lab/LiveAuthorSession.java $lab/LiveAuthorTarget.java $lab/LiveAuthorLanguage.java $lab/LiveAuthorRepair.java $lab/LiveAuthorExamples.java $lab/LiveAuthorObservers.java $lab/LiveAuthorFocus.java $lab/LiveAuthorTypes.java \
 $stubs/android/system/*.java $stubs/android/os/*.java \
 $stubs/org/agentos/lab/HotPatchHostTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveBaseProvisionTest.java \
system/assistant/tests/liveos-liveui/org/agentos/lab/LiveAuthorTransactionTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveUiPhoneToolTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveAuthorSessionTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveAuthorTargetTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveAuthorTargetSessionTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveAuthorRepairTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveAuthorFocusTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveAuthorSubstitutionTest.java system/assistant/tests/liveos-liveui/org/agentos/lab/LiveAuthorTypesTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveUiSourceTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveUiHostTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveUiHermesHostTest.java \
 system/assistant/tests/liveos-liveui/org/agentos/lab/LiveUiHistoryHostTest.java
"$JDK/bin/java" -Dliveui.esbuild="$esbuild" -Dliveui.hermesc="$hermesc" -cp "$task_out/classes:$task_json" org.agentos.lab.LiveUiHostTest
node --test system/agent-app/scripts/build-liveui-kit.test.cjs
python3 -B -m unittest flavors/haipro/tests/test_liveos_liveui.py

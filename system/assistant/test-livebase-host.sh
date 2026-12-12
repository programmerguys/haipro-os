#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Run with an optional APK built with TAKU_LIVEOS_BASE=1 to verify the real signed asset contents.
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
if [[ ! -x "$JDK/bin/javac" ]]; then
  JDK="$(python3 -c 'import os,shutil; print(os.path.dirname(os.path.dirname(os.path.realpath(shutil.which("javac")))))')"
fi
json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
mkdir -p "$(dirname "$json")" out/livebase-host
python3 - "$json" <<'PY'
import hashlib, pathlib, sys
p = pathlib.Path(sys.argv[1])
expected = '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not p.exists():
    sys.path.insert(0, str(pathlib.Path('scripts').resolve()))
    from download_retry import download
    data = download('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar')
    if hashlib.sha256(data).hexdigest() != expected:
        raise SystemExit('Bad downloaded org.json jar')
    p.write_bytes(data)
if hashlib.sha256(p.read_bytes()).hexdigest() != expected:
    raise SystemExit('Bad org.json jar')
PY
work="$(mktemp -d "$PWD/out/livebase-host/run.XXXXXXXX")"
lab=system/assistant/broker/org/agentos/lab
test=system/assistant/tests/livebase/org/agentos/lab
"$JDK/bin/javac" --release 17 -encoding UTF-8 -Xlint:all -Werror -cp "$json" -d "$work" \
    "$lab"/{EvolveKit,HotPatchRejected,HotPatchSigner,MicroLinker,LiveUiCompiler,LiveUiHermes,LiveUiKit,LiveUiWorkspace,LiveUiHistory,LiveBaseArchive}.java \
    "$test"/{LiveBaseArchiveTest,LiveTreePublicationTest}.java
"$JDK/bin/java" -Djava.io.tmpdir="$work" -cp "$work:$json" org.agentos.lab.LiveBaseArchiveTest "$@"
"$JDK/bin/java" -Djava.io.tmpdir="$work" -cp "$work:$json" org.agentos.lab.LiveTreePublicationTest "$@"

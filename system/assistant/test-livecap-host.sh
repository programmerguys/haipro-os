#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
jdk="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
jar="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$jar" ]; then bash system/assistant/test-liveos-families-host.sh; fi
python3 - "$jar" <<'PY'
import hashlib,pathlib,sys
if hashlib.sha256(pathlib.Path(sys.argv[1]).read_bytes()).hexdigest()!='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed':
    sys.exit('Wrong org.json jar')
PY
mkdir -p out/livecap-host
classes="$(mktemp -d "$PWD/out/livecap-host/classes.XXXXXXXX")"
lab=system/assistant/broker/org/agentos/lab
tests=system/assistant/tests/livecap/org/agentos/lab
"$jdk/bin/javac" --release 17 -Xlint:all -Werror -cp "$jar" -d "$classes" \
  "$lab"/{LiveOsFamilies,EvolveObjects}.java "$lab"/LiveCap*.java "$lab"/LiveScreenshotActions.java "$tests"/*.java
for file in "$tests"/*Test.java; do
  testname="$(basename "$file" .java)"
  "$jdk/bin/java" -Djava.io.tmpdir="$PWD/out/livecap-host" -cp "$classes:$jar" "org.agentos.lab.$testname"
done

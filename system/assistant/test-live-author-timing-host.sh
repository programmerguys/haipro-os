#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
jar="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [[ ! -f "$jar" ]]; then
    echo "Run test-confirmation-host.sh or set TAKU_TEST_JSON_JAR to an installed org.json jar" >&2
    exit 1
fi
mkdir -p out/live-author-timing-host
classes="$(mktemp -d "$PWD/out/live-author-timing-host/run.XXXXXXXX")"
"$JDK/bin/javac" --release 17 -encoding UTF-8 -Xlint:all -Werror -cp "$jar" -d "$classes" \
    system/assistant/broker/org/agentos/lab/LiveAuthorTiming.java \
    system/assistant/tests/live-author-timing/org/agentos/lab/LiveAuthorTimingTest.java
"$JDK/bin/java" -cp "$classes:$jar" org.agentos.lab.LiveAuthorTimingTest

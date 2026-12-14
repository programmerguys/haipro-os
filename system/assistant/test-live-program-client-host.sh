#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Compile the production client against Android's real API. Only the host JVM loads the fixtures.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
json=${TAKU_TEST_JSON_JAR:-"$PWD/out/ime-replies-host/json-20240303.jar"}
if [ ! -f "$json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p out
dest=$(mktemp -d "$PWD/out/live-program-client.XXXXXX")
echo "$dest"
tests=system/assistant/tests/live-program-client
compile_jvm "$dest/client" "$ANDROID_JAR" system/assistant/src/org/agentos/assistant/LiveProgramClient.kt
compile_jvm "$dest/platform" "$json" "$tests"/android/{content,content/pm,net,os}/*.kt
classpath="$dest/client:$dest/platform:$json:$KOTLIN_LIB/kotlin-stdlib.jar"
JAVACMD="$JDK/bin/java" "$KOTLINC" -jvm-target 17 -no-stdlib -no-reflect -Xfriend-paths="$dest/client" \
    -classpath "$classpath" -d "$dest/tests" "$tests/LiveProgramClientTest.kt"
"$JDK/bin/java" -cp "$dest/tests:$classpath" org.agentos.assistant.LiveProgramClientTestKt | tee "$dest/result.txt"

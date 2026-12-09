#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_out="$PWD/out/workspace-execution-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
rm -rf "$task_out/classes"
mkdir -p "$task_out/classes"
compile_jvm "$task_out/classes" "$ANDROID_JAR:$task_json" \
 system/assistant/broker/org/agentos/lab/*.java system/assistant/broker/org/agentos/lab/*.kt $(find system/live-kernel/java -name '*.java' | LC_ALL=C sort) \
 system/ai/client/org/agentos/ai/NotebookSocialSource.java \
 tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java \
 system/assistant/tests/workspace-execution/org/agentos/lab/WorkspaceExecutionTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.WorkspaceExecutionTest | tee "$task_out/result.txt"

mkdir -p "$task_out/observed-action"
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_json:$ANDROID_JAR" -d "$task_out/observed-action" \
 system/display/src/org/agentos/lab/ModelCapture.java \
 system/assistant/tests/observed-action/org/agentos/lab/ObservedActionTest.java
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" \
 -cp "$task_out/observed-action:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" \
 org.agentos.lab.ObservedActionTest | tee -a "$task_out/result.txt"

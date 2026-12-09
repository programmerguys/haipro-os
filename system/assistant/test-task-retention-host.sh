#!/bin/bash
# runtime/tasks history: the retention policy (TaskRetention) and the scan's live-task view (TaskQueueIndex)
# against thousands of finished task directories mixed with live, protected and linked ones.
# Production sources compile first against android.jar ALONE (Android's org.json), then on the host.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$PWD/out"
task_out="$(mktemp -d "$PWD/out/task-retention-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
task_sources=(
 system/assistant/broker/org/agentos/lab/TaskRetention.java
 system/assistant/broker/org/agentos/lab/TaskQueueIndex.java
)
mkdir -p "$task_out/android-check" "$task_out/runtime"
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -cp "$ANDROID_JAR" -d "$task_out/android-check" "${task_sources[@]}"
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -cp "$task_json" -d "$task_out/runtime" "${task_sources[@]}" \
 system/assistant/tests/task-retention/org/agentos/lab/TaskRetentionTest.java
"$JDK/bin/java" -cp "$task_out/runtime:$task_json" org.agentos.lab.TaskRetentionTest

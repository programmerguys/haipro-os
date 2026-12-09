#!/bin/bash
# Broker -> app broadcasts (BroadcastNotifier): async `am broadcast`, bounded waits even when a descendant keeps
# the child's output open, posts that never block the lane or startup, and recovery sent only after the native socket.
# Production sources compile first against android.jar ALONE, then on the host.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
mkdir -p "$PWD/out"
task_out="$(mktemp -d "$PWD/out/broker-notify-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
mkdir -p "$task_out/android-check" "$task_out/runtime" "$task_out/scratch"
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -cp "$ANDROID_JAR" -d "$task_out/android-check" \
 system/assistant/broker/org/agentos/lab/BroadcastNotifier.java
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -d "$task_out/runtime" \
 system/assistant/broker/org/agentos/lab/BroadcastNotifier.java \
 system/assistant/tests/broker-notify/org/agentos/lab/BroadcastNotifierTest.java
"$JDK/bin/java" -cp "$task_out/runtime" org.agentos.lab.BroadcastNotifierTest \
 system/assistant/broker/org/agentos/lab/TaskBroker.java \
 system/assistant/broker/org/agentos/lab/WorkspaceControl.java \
 "$task_out/scratch"

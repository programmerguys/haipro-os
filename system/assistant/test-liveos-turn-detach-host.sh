#!/bin/bash
# Live-OS PR B2: agent children that outlive the broker (setsid + FIFO stdin + journal stdout), the
# journal cursor, and re-attach after a broker restart. Unit parts run in-process; the restart scenarios
# start a real stand-in broker JVM over a real detached fake ACP child and SIGKILL it mid-turn.
# Production sources compile first against android.jar ALONE (Android's org.json), then on the host.
# Needs perl (POSIX::setsid), python3 and mkfifo on the host.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_json="$PWD/out/ime-replies-host/json-20240303.jar"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$PWD/out"
task_out="$(mktemp -d "$PWD/out/liveos-turn-detach-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
mkdir -p "$task_out/android-check" "$task_out/runtime" "$task_out/scratch"
task_sources=(
 system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java
 system/assistant/broker/org/agentos/lab/AgyAcpRuntime.java
 system/assistant/broker/org/agentos/lab/LiveUiStreamParser.java
 system/assistant/broker/org/agentos/lab/AgyAcpSessions.java
 system/assistant/broker/org/agentos/lab/ModelConnectionFile.java
 system/assistant/broker/org/agentos/lab/TurnTimings.java
 system/assistant/broker/org/agentos/lab/TurnChildren.java
 system/assistant/broker/org/agentos/lab/TurnChild.java
 system/assistant/broker/org/agentos/lab/JournalTail.java
 system/assistant/broker/org/agentos/lab/ToolIntentLog.java
 system/assistant/broker/org/agentos/lab/TurnProcesses.java
 system/assistant/broker/org/agentos/lab/AgentSessionReducer.java
)
"$JDK/bin/javac" --release 17 -Xlint:all -Xlint:-serial -Werror -cp "$ANDROID_JAR" -d "$task_out/android-check" "${task_sources[@]}"
# Host run: android.jar only satisfies links the tests never execute (TurnProcesses' Os calls).
"$JDK/bin/javac" --release 17 -Xlint:all -Xlint:-serial -Xlint:-options -Werror -cp "$task_json:$ANDROID_JAR" -d "$task_out/runtime" \
 "${task_sources[@]}" \
 system/assistant/tests/liveos-turn-detach/org/agentos/lab/HostPlatform.java \
 system/assistant/tests/liveos-turn-detach/org/agentos/lab/TurnDetachBroker.java \
 system/assistant/tests/liveos-turn-detach/org/agentos/lab/TurnDetachTest.java
"$JDK/bin/java" -Dfake.child="$PWD/system/assistant/tests/liveos-turn-detach/fake_acp_child.py" \
 -cp "$task_out/runtime:$task_json:$ANDROID_JAR" org.agentos.lab.TurnDetachTest "$task_out/scratch"

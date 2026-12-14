#!/bin/bash
# Direct agy (`agy acp`) lane: the ACP runtime against an in-process fake agent (argv/env compliance
# lock, streaming, cancel, permissions, session resume), the conversation binding store, and
# connection.json (the one agy_acp record, saved atomically).
# System AI's one-shot answers (AgyOneShot) run on the same runtime class against the fake agent.
# Phase 2: per-session phone-tool MCP grants, the prompt composer, live-turn gating, idle retirement,
# the loopback MCP server with its stdio relay process (endpoint discovery, retry, graceful MCP errors,
# the start-up orphan reaper), and the ACP prompt built from the Codex input.
# Production sources compile first against android.jar ALONE (Android's org.json), then on the host.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/agy-acp-host"
task_json="$PWD/out/ime-replies-host/json-20240303.jar"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
rm -rf "$task_out" && mkdir -p "$task_out/android-check" "$task_out/runtime" "$task_out/connection"
task_sources=(
 system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java
 system/assistant/broker/org/agentos/lab/AgyAcpRuntime.java
 system/assistant/broker/org/agentos/lab/TurnTimings.java
 system/assistant/broker/org/agentos/lab/AgyAcpSessions.java
 system/assistant/broker/org/agentos/lab/ModelConnectionFile.java
 system/assistant/broker/org/agentos/lab/AgyMcpServer.java
 system/assistant/broker/org/agentos/lab/AgyMcpRelay.java
 system/assistant/broker/org/agentos/lab/AgyAcpPrompt.java
 system/assistant/broker/org/agentos/lab/ComposerInput.java
 system/assistant/broker/org/agentos/lab/PersonalContextInjector.java
 system/assistant/broker/org/agentos/lab/ApkPath.java
)
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$task_out/android-check" "${task_sources[@]}"
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -Xlint:-serial -cp "$task_json" -d "$task_out/runtime" \
 "${task_sources[@]}" \
 system/assistant/tests/agy-acp/org/agentos/lab/FakeAcpAgent.java \
 system/assistant/tests/agy-acp/org/agentos/lab/Pipe.java \
 system/assistant/tests/agy-acp/org/agentos/lab/AgyAcpRuntimeTest.java \
 system/assistant/tests/agy-acp/org/agentos/lab/AgyAcpSessionsTest.java \
 system/assistant/tests/agy-acp/org/agentos/lab/AgyAcpPhase2Test.java \
 system/assistant/tests/agy-acp/org/agentos/lab/AgyMcpServerTest.java \
 system/assistant/tests/agy-acp/org/agentos/lab/AgyMcpRelayTest.java \
 system/assistant/tests/agy-acp/org/agentos/lab/AgyAcpPromptTest.java \
 system/assistant/tests/agy-acp/org/agentos/lab/AgyAcpSteerTest.java \
 system/assistant/tests/agy-acp/org/agentos/lab/ApkPathTest.java
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/connection" \
 system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java \
 system/assistant/broker/org/agentos/lab/ModelConnectionFile.java \
 system/assistant/broker/org/agentos/lab/ModelConnection.java \
 system/assistant/broker/org/agentos/lab/CleanupWork.java \
 system/assistant/tests/agy-acp-connection/org/agentos/lab/ModelConnectionDoubles.java \
 system/assistant/tests/agy-acp-connection/org/agentos/lab/ModelConnectionTest.java \
 system/assistant/tests/host-stubs/android/system/Os.java
{
 "$JDK/bin/java" -cp "$task_out/runtime:$task_json" org.agentos.lab.AgyAcpRuntimeTest
 "$JDK/bin/java" -cp "$task_out/runtime:$task_json" org.agentos.lab.AgyAcpSessionsTest
 "$JDK/bin/java" -cp "$task_out/runtime:$task_json" org.agentos.lab.AgyAcpPhase2Test
 "$JDK/bin/java" -cp "$task_out/runtime:$task_json" org.agentos.lab.AgyMcpServerTest
 "$JDK/bin/java" -cp "$task_out/runtime:$task_json" org.agentos.lab.AgyMcpRelayTest
 "$JDK/bin/java" -cp "$task_out/runtime:$task_json" org.agentos.lab.AgyAcpPromptTest
 "$JDK/bin/java" -cp "$task_out/runtime:$task_json" org.agentos.lab.AgyAcpSteerTest
 "$JDK/bin/java" -cp "$task_out/runtime:$task_json" org.agentos.lab.ApkPathTest
 "$JDK/bin/java" -cp "$task_out/connection:$task_json" org.agentos.lab.ModelConnectionTest
} | tee "$task_out/result.txt"
# The broker glue's pure rules, compiled with every production broker source (android.jar linked only).
source scripts/compile-jvm.sh
mkdir -p "$task_out/broker"
compile_jvm "$task_out/broker" "$task_json:$ANDROID_JAR" \
 system/assistant/broker/org/agentos/lab/*.java system/assistant/broker/org/agentos/lab/*.kt $(find system/live-kernel/java -name '*.java' | LC_ALL=C sort) \
 system/ai/client/org/agentos/ai/NotebookSocialSource.java \
 tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java \
 system/assistant/tests/agy-acp/org/agentos/lab/AgyAcpChatCatalogTest.java \
 system/assistant/tests/agy-acp/org/agentos/lab/BrokerProgramClientTest.java \
 system/assistant/tests/agy-acp/org/agentos/lab/BrokerSkillHintTest.java \
 system/assistant/tests/agy-acp/org/agentos/lab/FakeAcpAgent.java \
 system/assistant/tests/agy-acp/org/agentos/lab/Pipe.java \
 system/assistant/tests/agy-acp/org/agentos/lab/AgyOneShotTest.java
"$JDK/bin/java" -cp "$task_out/broker:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.AgyAcpChatCatalogTest | tee -a "$task_out/result.txt"
"$JDK/bin/java" -cp "$task_out/broker:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.BrokerProgramClientTest | tee -a "$task_out/result.txt"
"$JDK/bin/java" -cp "$task_out/broker:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.BrokerSkillHintTest | tee -a "$task_out/result.txt"
# System AI's one-shot Gemini lane (memory, input method, decisions) on the same runtime class.
"$JDK/bin/java" -cp "$task_out/broker:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.AgyOneShotTest | tee -a "$task_out/result.txt"

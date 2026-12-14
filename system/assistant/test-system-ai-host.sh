#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
bash system/assistant/test-ai-error-host.sh
out="$PWD/out/system-ai-host"
rm -rf "$out/classes"
mkdir -p "$out/classes"
cp="$PWD/out/ime-replies-host/json-20240303.jar"
compile_jvm "$out/classes" "$cp" \
 system/assistant/broker/org/agentos/lab/AiPolicy.java \
 system/assistant/broker/org/agentos/lab/SystemAiSettings.java \
 system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java \
 system/assistant/broker/org/agentos/lab/MemoryDecisionJson.java \
 system/assistant/broker/org/agentos/lab/UiSseStream.kt \
 system/assistant/tests/org/agentos/lab/UiSseStreamTest.java \
 system/assistant/tests/org/agentos/lab/SystemAiSettingsTest.java
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.UiSseStreamTest | tee "$out/ui-sse-result.txt"
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.SystemAiSettingsTest

"$JDK/bin/javac" --release 17 -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$out/classes" \
 system/assistant/tests/org/agentos/lab/AgyAcpPolicyTest.java
"$JDK/bin/java" -cp "$out/classes:$cp:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.AgyAcpPolicyTest

perm_out="$PWD/out/app-perm-host"
rm -rf "$perm_out"
mkdir -p "$perm_out"
compile_jvm "$perm_out" "$cp:$ANDROID_JAR" \
 system/assistant/broker/org/agentos/lab/*.java \
 system/assistant/broker/org/agentos/lab/*.kt $(find system/live-kernel/java -name '*.java' | LC_ALL=C sort) \
 system/ai/client/org/agentos/ai/AiClient.java \
 system/ai/client/org/agentos/ai/NotebookSocialSource.java \
 tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java \
 system/assistant/src/org/agentos/assistant/AgentOpenAccessPolicy.java \
 system/assistant/src/org/agentos/assistant/AgentActionPolicy.java \
 system/assistant/tests/org/agentos/lab/AppPermissionPolicyTest.java \
 system/assistant/tests/org/agentos/lab/OpenAccessHaiproForwardTest.java \
 system/assistant/tests/org/agentos/lab/AgentInvokeScopeTest.java \
 system/assistant/tests/org/agentos/assistant/AgentActionPolicyTest.java \
 system/assistant/tests/org/agentos/lab/NotebookSourceReviewTest.java \
 system/assistant/tests/org/agentos/ai/AiClientErrorTest.java \
 system/assistant/tests/org/agentos/lab/OnboardGeneratorTest.java \
 system/assistant/tests/org/agentos/lab/SystemAiTest.java
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.SystemAiTest | tee "$out/result.txt"
"$JDK/bin/java" -Djava.awt.headless=true -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.OnboardGeneratorTest
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.AppPermissionPolicyTest
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.OpenAccessHaiproForwardTest
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.AgentInvokeScopeTest
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.AgentActionPolicyTest
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NotebookSourceReviewTest
"$JDK/bin/java" -cp "$perm_out:$cp:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.ai.AiClientErrorTest

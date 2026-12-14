#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_out="$PWD/out/agent-gateway-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
rm -rf "$task_out/classes"
mkdir -p "$task_out/classes"
compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
 system/assistant/src/org/agentos/assistant/AgentGatewayProtocol.kt \
 system/assistant/src/org/agentos/assistant/LiveProgramClient.kt \
 system/assistant/src/org/agentos/assistant/LiveAgyContext.kt \
 system/assistant/src/org/agentos/assistant/ThreadOrder.kt \
 system/assistant/tests/agent-gateway/org/agentos/assistant/LiveAgyContextTest.kt \
 system/assistant/tests/agent-gateway/org/agentos/assistant/ThreadDirectoryTest.kt \
 system/assistant/src/org/agentos/assistant/LegacyMenuFrame.kt \
 system/assistant/src/org/agentos/assistant/ComposerDelivery.kt \
 system/assistant/src/org/agentos/assistant/PanelNativeServices.kt \
 system/assistant/src/org/agentos/assistant/ComposerState.kt \
 system/assistant/src/org/agentos/assistant/InvocationGrant.kt \
 system/assistant/src/org/agentos/assistant/InvocationCapturePolicy.kt \
 system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java \
 system/assistant/src/org/agentos/assistant/ComposerPreferences.kt \
 system/assistant/src/org/agentos/assistant/ComposerPlugins.kt \
 system/assistant/src/org/agentos/assistant/ComposerQuote.kt \
 system/assistant/broker/org/agentos/lab/ComposerInput.java \
 system/assistant/broker/org/agentos/lab/ErrorCodes.java \
 system/assistant/src/org/agentos/assistant/AgentGatewaySubmissions.kt \
 system/assistant/src/org/agentos/assistant/PanelProtocol.kt \
 system/assistant/src/org/agentos/assistant/TaskDetails.kt \
 system/assistant/src/org/agentos/assistant/ComposerOptions.kt \
 system/assistant/src/org/agentos/assistant/NativeClient.kt \
 system/assistant/src/org/agentos/assistant/MainThread.kt \
 system/assistant/src/org/agentos/assistant/SceneRoutes.java \
 system/assistant/src/org/agentos/assistant/DiningPollGroupSearch.java \
 system/assistant/src/org/agentos/assistant/DiningPollOperationLock.java \
 system/assistant/src/org/agentos/assistant/AgentOpenAccessPolicy.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendState.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendJournal.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendSource.java \
 system/assistant/src/org/agentos/assistant/DiningPollSendEvidence.java \
 system/assistant/tests/agent-gateway/org/agentos/assistant/*.java \
 system/assistant/tests/org/agentos/assistant/SceneRoutesTest.java \
 system/assistant/tests/frontend-route/org/agentos/assistant/*.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.AgentGatewayProtocolTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerStateTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.InvocationGrantTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.InvocationCapturePolicyTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.AgentGatewaySubmissionTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.TaskDetailsTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerPanelContextTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerOptionsTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.SceneRoutesTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.DiningPollSendHostTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.MainThreadReportTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ThreadOrderTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ThreadDirectoryTest
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.LiveAgyContextTest

# Run the actual ComposerOptions coordinator with a controllable broker transport.
# Keep these stubs separate so the other gateway tests still compile NativeClient.
connection_classes="$task_out/connection-classes"
rm -rf "$connection_classes"
mkdir -p "$connection_classes"
"$JDK/bin/javac" --release 17 -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" \
 -d "$connection_classes" \
 system/assistant/tests/workspace-ui-host/android/content/Context.java \
 system/assistant/tests/composer-connection-host/android/os/*.java \
 system/assistant/tests/composer-connection-host/org/agentos/assistant/*.java
"$JDK/bin/java" -cp "$connection_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerConnectionTest

# Menu delivery needs a files directory in addition to the shared broker transport.
delivery_classes="$task_out/delivery-classes"
rm -rf "$delivery_classes"
mkdir -p "$delivery_classes"
"$JDK/bin/javac" --release 17 -cp "$connection_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" -d "$delivery_classes" \
 system/assistant/tests/matter-runtime/android/content/Context.java \
 system/assistant/tests/matter-runtime/android/app/KeyguardManager.java \
 system/assistant/tests/matter-runtime/android/os/UserManager.java \
 system/assistant/tests/composer-delivery/org/agentos/assistant/ComposerDeliveryTest.java
"$JDK/bin/java" -cp "$delivery_classes:$connection_classes:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.assistant.ComposerDeliveryTest

# The normal gateway build above uses the SDK. Substitute only Binder and package-manager
# doubles for the transport checks, never in production or in unrelated gateway host tests.
peer=system/assistant/tests/live-program-client
compile_jvm "$task_out/agy-platform" "$task_json" "$peer"/android/{content,content/pm,net,os}/*.kt
peer_cp="$task_out/agy-platform:$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar"
JAVACMD="$JDK/bin/java" "$KOTLINC" -jvm-target 17 -no-stdlib -no-reflect -Xfriend-paths="$task_out/classes" \
    -classpath "$peer_cp" -d "$task_out/agy-tests" "$peer/AgyContextTransportTest.kt"
"$JDK/bin/java" -cp "$task_out/agy-tests:$peer_cp" org.agentos.assistant.AgyContextTransportTestKt

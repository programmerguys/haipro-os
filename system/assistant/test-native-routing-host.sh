#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_out="$PWD/out/native-routing-host"
task_json="$PWD/out/ime-replies-host/json-20240303.jar"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$task_out/classes"
# Android framework types are linked only; socket/UI methods are not called in this host test.
compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
 system/assistant/broker/org/agentos/lab/PhoneSubAgents.java \
 system/assistant/broker/org/agentos/lab/SessionRemovalRuntime.java \
 system/assistant/broker/org/agentos/lab/ProactiveCron.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventBus.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventContext.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventJobs.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventSources.java \
 system/assistant/broker/org/agentos/lab/HaiproStateFile.java \
 system/assistant/broker/org/agentos/lab/WorkItemStore.java \
 system/assistant/broker/org/agentos/lab/HeartbeatEvaluator.java \
 system/assistant/broker/org/agentos/lab/RemoteNodeBridge.java system/assistant/broker/org/agentos/lab/RemoteDelegateManager.java system/assistant/broker/org/agentos/lab/SessionDirectory.java system/assistant/broker/org/agentos/lab/ScreenHubManager.java system/assistant/broker/org/agentos/lab/ErrorCodes.java \
 system/assistant/broker/org/agentos/lab/ConnectRelayTransport.java \
 system/assistant/broker/org/agentos/lab/HaiproControl.java system/assistant/broker/org/agentos/lab/LiveOsFamilies.java system/assistant/broker/org/agentos/lab/GlassesActions.java system/assistant/broker/org/agentos/lab/GlassesCallStore.java system/assistant/broker/org/agentos/lab/DeviceHubActions.java system/assistant/broker/org/agentos/lab/T3EngineManager.java system/assistant/broker/org/agentos/lab/T3EngineBackend.java system/assistant/broker/org/agentos/lab/DailyStore.java \
 system/assistant/broker/org/agentos/lab/PulseStore.java system/assistant/broker/org/agentos/lab/GoalStore.java system/assistant/broker/org/agentos/lab/InkboardStore.java system/assistant/broker/org/agentos/lab/ArtifactStore.java system/assistant/broker/org/agentos/lab/ProjectSupervisorStore.java system/assistant/broker/org/agentos/lab/SupervisorPulseScheduler.java system/assistant/broker/org/agentos/lab/BotEventTriggerRouter.java system/assistant/broker/org/agentos/lab/GitHubPoller.java system/assistant/broker/org/agentos/lab/RuleBundleRegistry.java system/assistant/broker/org/agentos/lab/InvokeBus.java system/assistant/broker/org/agentos/lab/RollbackIndexStore.java \
 system/assistant/broker/org/agentos/lab/AmbientEventStore.java system/assistant/broker/org/agentos/lab/AmbientEventHub.java \
 system/assistant/broker/org/agentos/lab/PersonalAssetStore.java \
 system/assistant/broker/org/agentos/lab/PersonalContextInjector.java \
 system/assistant/broker/org/agentos/lab/OtaUpdateManager.java \
 system/assistant/broker/org/agentos/lab/DeviceContextGate.java \
 system/assistant/broker/org/agentos/lab/OneTimeCodeFilter.java \
 system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventStore.java \
 system/assistant/broker/org/agentos/lab/ProactiveEvents.java \
 system/assistant/broker/org/agentos/lab/SessionRemovals.java \
 system/assistant/broker/org/agentos/lab/CleanupWork.java \
 system/assistant/broker/org/agentos/lab/NativeBridge.java \
 system/assistant/broker/org/agentos/lab/TurnStep.java \
 system/assistant/broker/org/agentos/lab/AgentSessionReducer.java \
 system/assistant/broker/org/agentos/lab/ImeReplyError.java \
 system/assistant/broker/org/agentos/lab/AgyGemini.java \
 system/assistant/broker/org/agentos/lab/AgyAcpRuntime.java \
 system/assistant/broker/org/agentos/lab/TurnTimings.java \
 system/assistant/broker/org/agentos/lab/AgyAcpSessions.java \
 system/assistant/tests/native-routing/org/agentos/lab/AgyAcpChatTestDouble.java \
 system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java \
 system/assistant/broker/org/agentos/lab/SystemAiSettings.java \
 system/assistant/broker/org/agentos/lab/AiPolicy.java \
 system/assistant/broker/org/agentos/lab/WorkspaceTextFiles.kt \
 system/assistant/broker/org/agentos/lab/SessionEvents.java \
 system/assistant/broker/org/agentos/lab/WorkspaceAdmissions.java \
 system/assistant/broker/org/agentos/lab/PhoneConfirmation.java \
 system/assistant/broker/org/agentos/lab/PhoneAskUser.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeTestDoubles.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeHostServer.java \
 system/assistant/tests/native-routing/org/agentos/lab/AgentViewsTestDouble.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeRoutingTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeSocketTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeFamilyRoutingTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeAgyRoutingTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeAgyPhoneTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NativeBridgeRoutingTest | tee "$task_out/result.txt"
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NativeBridgeFamilyRoutingTest | tee -a "$task_out/result.txt"
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NativeBridgeSocketTest | tee -a "$task_out/result.txt"
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NativeBridgeAgyRoutingTest | tee -a "$task_out/result.txt"
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.NativeBridgeAgyPhoneTest | tee -a "$task_out/result.txt"
mkdir -p "$task_out/task-ownership"
compile_jvm "$task_out/task-ownership" "$task_json:$ANDROID_JAR" \
 system/assistant/broker/org/agentos/lab/CodexAppServer.java \
 system/assistant/broker/org/agentos/lab/ComposerInput.java \
 system/assistant/broker/org/agentos/lab/PhoneSubAgents.java \
 system/assistant/broker/org/agentos/lab/SessionRemovalRuntime.java \
 system/assistant/broker/org/agentos/lab/ProactiveCron.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventBus.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventContext.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventJobs.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventSources.java \
 system/assistant/broker/org/agentos/lab/HaiproStateFile.java \
 system/assistant/broker/org/agentos/lab/WorkItemStore.java \
 system/assistant/broker/org/agentos/lab/HeartbeatEvaluator.java \
 system/assistant/broker/org/agentos/lab/RemoteNodeBridge.java system/assistant/broker/org/agentos/lab/RemoteDelegateManager.java system/assistant/broker/org/agentos/lab/SessionDirectory.java system/assistant/broker/org/agentos/lab/ScreenHubManager.java system/assistant/broker/org/agentos/lab/ErrorCodes.java \
 system/assistant/broker/org/agentos/lab/ConnectRelayTransport.java \
 system/assistant/broker/org/agentos/lab/HaiproControl.java system/assistant/broker/org/agentos/lab/LiveOsFamilies.java system/assistant/broker/org/agentos/lab/GlassesActions.java system/assistant/broker/org/agentos/lab/GlassesCallStore.java system/assistant/broker/org/agentos/lab/DeviceHubActions.java system/assistant/broker/org/agentos/lab/T3EngineManager.java system/assistant/broker/org/agentos/lab/T3EngineBackend.java system/assistant/broker/org/agentos/lab/DailyStore.java \
 system/assistant/broker/org/agentos/lab/PulseStore.java system/assistant/broker/org/agentos/lab/GoalStore.java system/assistant/broker/org/agentos/lab/InkboardStore.java system/assistant/broker/org/agentos/lab/ArtifactStore.java system/assistant/broker/org/agentos/lab/ProjectSupervisorStore.java system/assistant/broker/org/agentos/lab/SupervisorPulseScheduler.java system/assistant/broker/org/agentos/lab/BotEventTriggerRouter.java system/assistant/broker/org/agentos/lab/GitHubPoller.java system/assistant/broker/org/agentos/lab/RuleBundleRegistry.java system/assistant/broker/org/agentos/lab/InvokeBus.java system/assistant/broker/org/agentos/lab/RollbackIndexStore.java \
 system/assistant/broker/org/agentos/lab/AmbientEventStore.java system/assistant/broker/org/agentos/lab/AmbientEventHub.java \
 system/assistant/broker/org/agentos/lab/PersonalAssetStore.java \
 system/assistant/broker/org/agentos/lab/PersonalContextInjector.java \
 system/assistant/broker/org/agentos/lab/OtaUpdateManager.java \
 system/assistant/broker/org/agentos/lab/DeviceContextGate.java \
 system/assistant/broker/org/agentos/lab/OneTimeCodeFilter.java \
 system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java \
 system/assistant/broker/org/agentos/lab/ProactiveEventStore.java \
 system/assistant/broker/org/agentos/lab/ProactiveEvents.java \
 system/assistant/broker/org/agentos/lab/SessionRemovals.java \
 system/assistant/broker/org/agentos/lab/CleanupWork.java \
 system/assistant/broker/org/agentos/lab/NativeBridge.java \
 system/assistant/broker/org/agentos/lab/TurnStep.java \
 system/assistant/broker/org/agentos/lab/AgentSessionReducer.java \
 system/assistant/broker/org/agentos/lab/ImeReplyError.java \
 system/assistant/broker/org/agentos/lab/AgyGemini.java \
 system/assistant/broker/org/agentos/lab/AgyAcpRuntime.java \
 system/assistant/broker/org/agentos/lab/TurnTimings.java \
 system/assistant/broker/org/agentos/lab/AgyAcpSessions.java \
 system/assistant/tests/native-routing/org/agentos/lab/AgyAcpChatTestDouble.java \
 system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java \
 system/assistant/broker/org/agentos/lab/SystemAiSettings.java \
 system/assistant/broker/org/agentos/lab/AiPolicy.java \
 system/assistant/broker/org/agentos/lab/WorkspaceTextFiles.kt \
 system/assistant/broker/org/agentos/lab/SessionEvents.java \
 system/assistant/broker/org/agentos/lab/WorkspaceAdmissions.java \
 system/assistant/broker/org/agentos/lab/PhoneConfirmation.java \
 system/assistant/broker/org/agentos/lab/PhoneAskUser.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeTestDoubles.java \
 system/assistant/tests/native-routing/org/agentos/lab/AgentViewsTestDouble.java \
 system/assistant/tests/native-routing/org/agentos/lab/CodexTaskOwnershipTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/CodexAgyListTest.java
"$JDK/bin/java" -cp "$task_out/task-ownership:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.CodexTaskOwnershipTest | tee "$task_out/task-ownership-result.txt"
"$JDK/bin/java" -cp "$task_out/task-ownership:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" org.agentos.lab.CodexAgyListTest | tee -a "$task_out/task-ownership-result.txt"

# Compile the production broker to catch drift in the native screen lease and callback adapters.
compile_jvm "$task_out/dining" "$task_json:$ANDROID_JAR" \
 system/assistant/broker/org/agentos/lab/*.java \
 system/assistant/broker/org/agentos/lab/*.kt $(find system/live-kernel/java -name '*.java' | LC_ALL=C sort) \
 system/ai/client/org/agentos/ai/NotebookSocialSource.java \
 tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java \
 system/assistant/src/org/agentos/assistant/DiningPollBookingFlow.java \
 system/assistant/src/org/agentos/assistant/DiningRestaurantIdentity.java \
 system/assistant/tests/native-routing/org/agentos/assistant/DiningWatchFixture.java \
 system/assistant/tests/native-routing/org/agentos/lab/DiningBrokerTest.java
"$JDK/bin/java" -cp "$task_out/dining:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" \
 org.agentos.lab.DiningBrokerTest | tee "$task_out/dining-result.txt"

mkdir -p "$task_out/observed-action"
"$JDK/bin/javac" --release 17 -cp "$task_out/dining:$task_json:$ANDROID_JAR" -d "$task_out/observed-action" \
 system/display/src/org/agentos/lab/ModelCapture.java \
 system/assistant/tests/observed-action/org/agentos/lab/ObservedActionTest.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeHostServer.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeObservedActionTest.java
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" \
 -cp "$task_out/observed-action:$task_out/dining:$task_json:$ANDROID_JAR:$KOTLIN_LIB/kotlin-stdlib.jar" \
 org.agentos.lab.NativeBridgeObservedActionTest | tee -a "$task_out/result.txt"

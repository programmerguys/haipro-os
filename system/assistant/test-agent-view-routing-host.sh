#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$PWD/out"
task_out="$(mktemp -d "$PWD/out/agent-view-routing-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
# Only the native transport, unrelated phone endpoints, and host filesystem are adapters.
# NativeBridge, all three field filters, and PhoneSubAgents are production sources.
compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
 system/assistant/broker/org/agentos/lab/NativeBridge.java \
 system/assistant/broker/org/agentos/lab/TurnStep.java \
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
 system/assistant/broker/org/agentos/lab/WorkspaceAdmissions.java \
 system/assistant/broker/org/agentos/lab/PhoneConfirmation.java \
 system/assistant/broker/org/agentos/lab/PhoneAskUser.java \
 system/assistant/broker/org/agentos/lab/PhoneSubAgents.java \
 system/assistant/broker/org/agentos/lab/AgentViewProjection.java \
 system/assistant/broker/org/agentos/lab/AgentSessionReducer.java \
 system/assistant/broker/org/agentos/lab/SessionEvents.java \
 system/assistant/broker/org/agentos/lab/UiCardRequest.kt \
 system/assistant/broker/org/agentos/lab/MainReplyStream.kt \
 system/assistant/broker/org/agentos/lab/MainReplySession.kt \
 system/assistant/broker/org/agentos/lab/ThreadListOrder.java \
 system/assistant/broker/org/agentos/lab/AgentViews.kt \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeTestDoubles.java \
 system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeHostServer.java \
 system/assistant/tests/main-reply/org/agentos/lab/MainReplyHostAdapters.java \
 system/assistant/tests/main-reply/android/system/Os.java \
 system/assistant/tests/org/agentos/lab/ThreadListOrderTest.java \
 system/assistant/tests/org/agentos/lab/AgentViewProjectionTest.java \
 system/assistant/tests/agent-view-routing/org/agentos/lab/AgentViewRoutingHostTest.java \
 system/assistant/broker/org/agentos/lab/ComposerInput.java \
 system/assistant/tests/agy-acp/org/agentos/lab/FakeAcpAgent.java \
 system/assistant/tests/agy-acp/org/agentos/lab/Pipe.java \
 system/assistant/tests/agent-view-routing/org/agentos/lab/AgyAcpProjectionTest.java
task_classpath="$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR"
"$JDK/bin/java" -Dmain.reply.test.root="$task_out/state" -cp "$task_classpath" \
 org.agentos.lab.AgentViewRoutingHostTest "$@"
"$JDK/bin/java" -cp "$task_classpath" org.agentos.lab.AgentViewProjectionTest
"$JDK/bin/java" -Dmain.reply.test.root="$task_out/agy-state" -cp "$task_classpath" org.agentos.lab.AgyAcpProjectionTest

"$JDK/bin/java" -cp "$task_classpath" org.agentos.lab.ThreadListOrderTest

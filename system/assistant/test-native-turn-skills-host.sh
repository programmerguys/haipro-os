#!/bin/bash
# Exercise the real native turn/context/skill path against a local stdio RPC fixture.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
task_out="$PWD/out/native-turn-skills-host"
task_json="$PWD/out/ime-replies-host/json-20240303.jar"
if [ ! -f "$task_json" ]; then bash system/assistant/test-confirmation-host.sh; fi
mkdir -p "$task_out/classes"
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/CodexAppServer.java \
 system/assistant/broker/org/agentos/lab/ComposerInput.java \
 system/assistant/broker/org/agentos/lab/HarnessContext.java \
 system/assistant/broker/org/agentos/lab/PrepareCache.java \
 system/assistant/broker/org/agentos/lab/MemoryContext.java \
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
 system/assistant/broker/org/agentos/lab/HaiproControl.java system/assistant/broker/org/agentos/lab/LiveOsFamilies.java system/assistant/broker/org/agentos/lab/T3EngineManager.java system/assistant/broker/org/agentos/lab/T3EngineBackend.java system/assistant/broker/org/agentos/lab/DailyStore.java \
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
 system/assistant/broker/org/agentos/lab/HarnessStore.java \
 system/assistant/broker/org/agentos/lab/AgentSkills.java \
 system/assistant/broker/org/agentos/lab/SkillIndex.java \
 system/assistant/broker/org/agentos/lab/BuiltinSkillUpdate.java \
 system/assistant/tests/native-turn-skills/android/system/Os.java \
 system/assistant/tests/native-turn-skills/org/agentos/lab/*.java
# The fixture redirects the final AgentSkills.HOME for each rig. Keep those reads interpreted
# so the JVM cannot fold the path from an earlier rig into compiled code.
"$JDK/bin/java" -Xint -cp "$task_out/classes:$task_json" org.agentos.lab.NativeTurnSkillsTest | tee "$task_out/result.txt"

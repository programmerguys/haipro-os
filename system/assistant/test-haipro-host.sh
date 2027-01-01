#!/bin/bash
# Host tests for HaiPro Phase 2, 3 and 4: the durable work-item board, the heartbeat evaluator and its RPC surface,
# the remote-node bridge (URL trust, secret sources, HMAC signatures, replay guard, dispatch, ingest) on top of
# the real proactive event bus, the Taku Connect transport (P-256 device key, ES256 DPoP proofs, session
# bootstrap/refresh) with relayed dispatch and cursor-based remote/events/poll, the personal asset library (facts, cards, places, the owner profile and soul) with the layered personal context block, the daily-brief context, HaiPro Daily (daily/*: issues, feedback, sources) and
# the signed hot update
# (manifest trust, staged downloads, APK/Broker install, watchdog rollback, remote push), delegated Mac work
# (delegate/* over signed synchronous calls, delegate.result events, idempotent closing and the Single Chat wake) and the ambient perception hub
# (standard events, owner rules, dedupe, quiet hours, wake limits, single-chat delivery, Mac `ambient.event` intake) and
# the Unified Screen Hub (screen/* over the phone's background screen and opted-in Macs: listing, offline and slow machines,
# validation, coordinates, per-node allowlists, untrusted answers), first-round conversation titles (cleaning, manual lock, main chat skipped, dedupe, fallback), the owner's ink boards (inkboard/*: lint with paths, storage, search, archive, delete), v2.0 Projects (projects/*: the supervisors store, projectId on delegated runs, wake routing to the project's conversation, steer blocks, each project's heartbeat, the read-only overview and the Bots' event triggers: matching, cooldowns, quiet-hours buffering, merged wakes, no_reply, injection hygiene, isolation, and the phone-side GitHub PR/review/CI poller: ETag 304s, silent baseline, transitions, restart-safe dedupe, rate limits, backoff, the 0600 token file), the engine switch and the local T3 Engine adapter
# (engine/status|set, T3-owned conversations, T3EngineBackend lifecycle and streaming against scripted and real mock controllers), and time to first token
# (bounded cached context reads, parallel memory reads with write invalidation, per-conversation turn lanes, the timing line), and the
# M2.2 hot-reload base (RCU rule bundles, the versioned invoke bus, the broker-held rollback_index floor). Needs only a JDK 17+ and the pinned org.json jar.
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
if [ -z "$JDK" ] && command -v brew >/dev/null 2>&1; then
  candidate="$(brew --prefix openjdk@21 2>/dev/null || true)/libexec/openjdk.jdk/Contents/Home"
  [ ! -x "$candidate/bin/javac" ] || JDK="$candidate"
fi
if [ -z "$JDK" ] && command -v javac >/dev/null 2>&1; then
  JDK=$(python3 -c 'import os,shutil;print(os.path.dirname(os.path.dirname(os.path.realpath(shutil.which("javac")))))')
fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
task_out="$PWD/out/haipro-host"
task_json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
mkdir -p "$(dirname "$task_json")"
python3 - "$task_json" <<'PY'
import hashlib,pathlib,sys
sys.path.insert(0, str(pathlib.Path('scripts').resolve()))
from download_retry import download
path=pathlib.Path(sys.argv[1])
digest='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest()!=digest:
    data=download('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar')
    assert hashlib.sha256(data).hexdigest()==digest
    path.write_bytes(data)
PY
rm -rf "$task_out/classes"
mkdir -p "$task_out/classes"
lab=system/assistant/broker/org/agentos/lab
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
 $lab/ProactiveCron.java $lab/ProactiveEventBus.java $lab/ProactiveEventContext.java $lab/ProactiveEventJobs.java \
 $lab/ProactiveEventSources.java $lab/DeviceContextGate.java $lab/OneTimeCodeFilter.java $lab/SensitiveAppPolicy.java \
 $lab/ProactiveEventStore.java $lab/ProactiveEvents.java \
 $lab/HaiproStateFile.java $lab/WorkItemStore.java $lab/HeartbeatEvaluator.java $lab/RemoteNodeBridge.java $lab/RemoteDelegateManager.java $lab/SessionDirectory.java $lab/ScreenHubManager.java $lab/ErrorCodes.java $lab/ConnectRelayTransport.java $lab/HaiproControl.java $lab/LiveOsFamilies.java $lab/GlassesActions.java $lab/GlassesCallStore.java $lab/DeviceHubActions.java $lab/T3EngineManager.java $lab/T3EngineBackend.java $lab/PulseStore.java $lab/GoalStore.java \
 $lab/PersonalAssetStore.java $lab/DailyStore.java $lab/PersonalContextInjector.java $lab/OtaUpdateManager.java $lab/OtaSelfTest.java \
 $lab/AmbientEventStore.java $lab/AmbientEventHub.java $lab/SessionAutoTitle.java $lab/InkboardStore.java $lab/ArtifactStore.java $lab/ProjectSupervisorStore.java $lab/SupervisorPulseScheduler.java $lab/BotEventTriggerRouter.java $lab/GitHubPoller.java \
 $lab/PrepareCache.java $lab/MemoryContext.java $lab/ConversationLanes.java $lab/TurnTimings.java \
 $lab/RuleBundleRegistry.java $lab/InvokeBus.java $lab/RollbackIndexStore.java \
 system/assistant/src/org/agentos/assistant/CalendarEventWindow.java \
 system/assistant/tests/org/agentos/lab/HaiproWorkItemsTest.java \
 system/assistant/tests/org/agentos/lab/HaiproRemoteBridgeTest.java \
 system/assistant/tests/org/agentos/lab/HaiproConnectTest.java \
 system/assistant/tests/org/agentos/lab/HaiproAssetsTest.java \
 system/assistant/tests/org/agentos/lab/HaiproDailyTest.java \
 system/assistant/tests/org/agentos/lab/HaiproOtaTest.java \
 system/assistant/tests/org/agentos/lab/HaiproDelegateTest.java \
 system/assistant/tests/org/agentos/lab/HaiproSessionsTest.java \
 system/assistant/tests/org/agentos/lab/HaiproScreenHubTest.java \
 system/assistant/tests/org/agentos/lab/HaiproAmbientTest.java \
 system/assistant/tests/org/agentos/lab/HaiproPulseGoalsTest.java \
 system/assistant/tests/org/agentos/lab/HaiproAutoTitleTest.java \
 system/assistant/tests/org/agentos/lab/HaiproTurnLatencyTest.java \
 system/assistant/tests/org/agentos/lab/HaiproInkboardTest.java \
 system/assistant/tests/org/agentos/lab/HaiproArtifactsTest.java \
 system/assistant/tests/org/agentos/lab/HaiproEngineTest.java \
 system/assistant/tests/org/agentos/lab/HaiproProjectsTest.java \
 system/assistant/tests/org/agentos/lab/HaiproProjectPulseTest.java \
 system/assistant/tests/org/agentos/lab/HaiproBotTriggersTest.java \
 system/assistant/tests/org/agentos/lab/HaiproGitHubPollerTest.java \
 system/assistant/tests/org/agentos/lab/HaiproHotReloadTest.java \
 system/assistant/tests/org/agentos/lab/HaiproGlassesDeviceTest.java \
 system/assistant/tests/org/agentos/lab/HaiproGlassesCallsTest.java \
 system/assistant/tests/org/agentos/lab/ErrorCodesTest.java
for test in org.agentos.lab.HaiproWorkItemsTest org.agentos.lab.HaiproRemoteBridgeTest org.agentos.lab.HaiproConnectTest org.agentos.lab.HaiproAssetsTest org.agentos.lab.HaiproDailyTest org.agentos.lab.HaiproOtaTest org.agentos.lab.HaiproDelegateTest org.agentos.lab.HaiproSessionsTest org.agentos.lab.HaiproScreenHubTest org.agentos.lab.HaiproAmbientTest org.agentos.lab.HaiproPulseGoalsTest org.agentos.lab.HaiproAutoTitleTest org.agentos.lab.HaiproTurnLatencyTest org.agentos.lab.HaiproInkboardTest org.agentos.lab.HaiproArtifactsTest org.agentos.lab.HaiproEngineTest org.agentos.lab.HaiproProjectsTest org.agentos.lab.HaiproProjectPulseTest org.agentos.lab.HaiproBotTriggersTest org.agentos.lab.HaiproGitHubPollerTest org.agentos.lab.HaiproHotReloadTest org.agentos.lab.HaiproGlassesDeviceTest org.agentos.lab.HaiproGlassesCallsTest org.agentos.lab.ErrorCodesTest; do
  "$JDK/bin/java" -cp "$task_out/classes:$task_json" "$test"
done

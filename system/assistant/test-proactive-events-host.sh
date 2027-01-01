#!/bin/bash
# Host tests for the proactive event bus: engine semantics, file store, TaskBroker jobs, Harness context,
# the first-party event sources (P0 and Android device sources), sender selectors and proposal snooze.
# Needs only a JDK 17+ and network access for the pinned org.json jar (or TAKU_TEST_JSON_JAR); CI runs it
# in the assistant-proactive-events job.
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
task_out="$PWD/out/proactive-events-host"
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
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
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
 system/assistant/src/org/agentos/assistant/CalendarEventWindow.java \
 system/assistant/tests/org/agentos/lab/ProactiveEventBusTest.java \
 system/assistant/tests/org/agentos/lab/ProactiveEventsTest.java \
 system/assistant/tests/org/agentos/lab/ProactiveEventSourcesTest.java \
 system/assistant/tests/org/agentos/lab/ProactiveNativeSourcesTest.java \
 system/assistant/tests/org/agentos/assistant/CalendarEventWindowTest.java
for test in org.agentos.lab.ProactiveEventBusTest org.agentos.lab.ProactiveEventsTest \
 org.agentos.lab.ProactiveEventSourcesTest org.agentos.lab.ProactiveNativeSourcesTest org.agentos.assistant.CalendarEventWindowTest; do
  "$JDK/bin/java" -cp "$task_out/classes:$task_json" "$test"
done

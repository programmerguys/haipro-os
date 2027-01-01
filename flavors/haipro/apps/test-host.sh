#!/bin/bash
# Host tests for the HaiPro Suite's shared core (flavors/haipro/apps/shared/src/org/haipro/suite/core): the
# open-access envelope, text and signal readers (SuiteCoreTest), HaiPro Daily's sheet logic (PaperTest), a contract
# test that sends the apps' own requests (and HaiPro Pulse's pure Deck readers) through the real broker HaiproControl
# and the proactive event bus's user surface (HaiproSuiteContractTest), and HaiPro InkBoard's pure core
# (InkboardCoreTest) with its broker contract (HaiproInkboardContractTest).
# Needs a JDK 17+ and the pinned org.json jar (the same one system/assistant/test-haipro-host.sh uses).
set -euo pipefail
cd "$(dirname "$0")/../../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
if [ -z "$JDK" ] || [ ! -x "$JDK/bin/javac" ]; then
  for candidate in /opt/homebrew/opt/openjdk@17 /opt/homebrew/opt/openjdk@21 /usr/local/opt/openjdk@17; do
    [ -x "$candidate/bin/javac" ] && JDK="$candidate" && break
  done
fi
if { [ -z "$JDK" ] || [ ! -x "$JDK/bin/javac" ]; } && command -v javac >/dev/null 2>&1; then
  JDK=$(python3 -c 'import os,shutil;print(os.path.dirname(os.path.dirname(os.path.realpath(shutil.which("javac")))))')
fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
out="$PWD/out/haipro-suite-host"
json="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
mkdir -p "$(dirname "$json")"
python3 - "$json" <<'PY'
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
python3 -c 'import shutil,sys; shutil.rmtree(sys.argv[1], ignore_errors=True)' "$out/classes"
mkdir -p "$out/classes"
lab=system/assistant/broker/org/agentos/lab
core=flavors/haipro/apps/shared/src/org/haipro/suite/core
daily=flavors/haipro/apps/daily
tests=flavors/haipro/apps/shared/tests
inkcore=flavors/haipro/apps/inkboard/src/org/haipro/inkboard/core
inktests=flavors/haipro/apps/inkboard/tests
"$JDK/bin/javac" --release 17 -nowarn -cp "$json" -d "$out/classes" \
 $core/*.java $daily/src/org/haipro/daily/core/*.java $inkcore/*.java \
 $lab/ProactiveCron.java $lab/ProactiveEventBus.java $lab/ProactiveEventContext.java $lab/ProactiveEventJobs.java \
 $lab/ProactiveEventSources.java $lab/DeviceContextGate.java $lab/OneTimeCodeFilter.java $lab/SensitiveAppPolicy.java \
 $lab/ProactiveEventStore.java $lab/ProactiveEvents.java \
 $lab/HaiproStateFile.java $lab/WorkItemStore.java $lab/HeartbeatEvaluator.java $lab/RemoteNodeBridge.java $lab/RemoteDelegateManager.java $lab/SessionDirectory.java $lab/ScreenHubManager.java $lab/ErrorCodes.java $lab/ConnectRelayTransport.java $lab/HaiproControl.java $lab/LiveOsFamilies.java $lab/GlassesActions.java $lab/DeviceHubActions.java $lab/T3EngineManager.java $lab/ProjectSupervisorStore.java $lab/SupervisorPulseScheduler.java $lab/BotEventTriggerRouter.java $lab/GitHubPoller.java $lab/RuleBundleRegistry.java $lab/InvokeBus.java $lab/RollbackIndexStore.java $lab/T3EngineBackend.java $lab/PulseStore.java $lab/GoalStore.java \
 $lab/PersonalAssetStore.java $lab/DailyStore.java $lab/PersonalContextInjector.java $lab/OtaUpdateManager.java $lab/OtaSelfTest.java \
 $lab/AmbientEventStore.java $lab/AmbientEventHub.java $lab/InkboardStore.java $lab/ArtifactStore.java \
 system/assistant/src/org/agentos/assistant/CalendarEventWindow.java \
 flavors/haipro/apps/pulse/src/org/haipro/pulse/Deck.java \
 $tests/org/haipro/suite/core/SuiteCoreTest.java $tests/org/agentos/lab/HaiproSuiteContractTest.java \
 $daily/tests/org/haipro/daily/core/PaperTest.java \
 $inktests/org/haipro/inkboard/core/InkboardCoreTest.java $tests/org/agentos/lab/HaiproInkboardContractTest.java
for test in org.haipro.suite.core.SuiteCoreTest org.haipro.daily.core.PaperTest org.agentos.lab.HaiproSuiteContractTest org.haipro.inkboard.core.InkboardCoreTest org.agentos.lab.HaiproInkboardContractTest; do
  "$JDK/bin/java" -cp "$out/classes:$json" "$test"
done

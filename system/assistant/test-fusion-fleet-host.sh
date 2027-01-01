#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Fusion FM-6B host test: the fleet group (FusionFleetActions, FusionFleetView) on the real RemoteNodeBridge and
# RemoteDelegateManager against two fake Macs that speak the reference bridge protocol — the feed's fleet section,
# delegate.question on the phone's records, the delegate.answer hook, fusion/fleet/status and handoff.
# The Fusion classes are also compiled alone against android.jar (JSONException is checked there) with -Xlint:all -Werror.
# Needs JDK 17+, the Android SDK (android.jar of TAKU_ANDROID_API, default 36) and the pinned org.json jar.
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then JDK=/opt/homebrew/opt/openjdk@17; fi
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
ANDROID_JAR="$SDK/platforms/android-${TAKU_ANDROID_API:-36}/android.jar"
[ -f "$ANDROID_JAR" ] || { echo "No $ANDROID_JAR: set ANDROID_SDK_ROOT (or TAKU_ANDROID_API)." >&2; exit 1; }
task_out="$PWD/out/fusion-fleet-host"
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
rm -rf "$task_out"
mkdir -p "$task_out/deps" "$task_out/android" "$task_out/classes"
lab=system/assistant/broker/org/agentos/lab
fleet_sources=("$lab"/FusionFleetActions.java "$lab"/FusionFleetView.java)
# What the fleet group runs on: the delegate records, the node bridge and HaiPro around them (the haipro host test's
# list), the Fusion family and its feed.
deps=("$lab"/FusionActions.java "$lab"/FusionFeed.java "$lab"/LiveOsFamilies.java "$lab"/LivePolicyHosts.java "$lab"/BroadcastNotifier.java
 $lab/ProactiveCron.java $lab/ProactiveEventBus.java $lab/ProactiveEventContext.java $lab/ProactiveEventJobs.java
 $lab/ProactiveEventSources.java $lab/DeviceContextGate.java $lab/OneTimeCodeFilter.java $lab/SensitiveAppPolicy.java
 $lab/ProactiveEventStore.java $lab/ProactiveEvents.java
 $lab/HaiproStateFile.java $lab/WorkItemStore.java $lab/HeartbeatEvaluator.java $lab/RemoteNodeBridge.java $lab/RemoteDelegateManager.java
 $lab/SessionDirectory.java $lab/ScreenHubManager.java $lab/ErrorCodes.java $lab/ConnectRelayTransport.java $lab/HaiproControl.java $lab/GlassesActions.java $lab/GlassesCallStore.java $lab/DeviceHubActions.java
 $lab/T3EngineManager.java $lab/T3EngineBackend.java $lab/PulseStore.java $lab/GoalStore.java
 $lab/PersonalAssetStore.java $lab/DailyStore.java $lab/PersonalContextInjector.java $lab/OtaUpdateManager.java $lab/OtaSelfTest.java
 $lab/AmbientEventStore.java $lab/AmbientEventHub.java $lab/SessionAutoTitle.java $lab/InkboardStore.java $lab/ArtifactStore.java
 $lab/ProjectSupervisorStore.java $lab/SupervisorPulseScheduler.java $lab/BotEventTriggerRouter.java $lab/GitHubPoller.java
 $lab/PrepareCache.java $lab/MemoryContext.java $lab/ConversationLanes.java $lab/TurnTimings.java
 $lab/RuleBundleRegistry.java $lab/InvokeBus.java $lab/RollbackIndexStore.java
 system/assistant/src/org/agentos/assistant/CalendarEventWindow.java
 system/assistant/tests/fusion-fleet/org/agentos/lab/FusionFleetTestDoubles.java)
while IFS= read -r f; do deps+=("$f"); done < <(find system/live-kernel/java -name '*.java' | LC_ALL=C sort)

# android.jar alone: org.json's JSONException is checked there (a host test with the real org.json cannot see it).
echo '== android.jar pass (JSONException checked; the fleet classes with -Xlint:all -Werror)'
"$JDK/bin/javac" --release 17 -nowarn -encoding UTF-8 -cp "$ANDROID_JAR" -d "$task_out/deps" "${deps[@]}"
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -encoding UTF-8 -cp "$ANDROID_JAR:$task_out/deps" -d "$task_out/android" "${fleet_sources[@]}"
(cd "$task_out/android" && "$JDK/bin/jar" cf ../android.jar .)
python3 system/assistant/scripts/check-android-api.py "$ANDROID_JAR" "$task_out/android.jar"

echo '== JVM pass'
"$JDK/bin/javac" --release 17 -nowarn -encoding UTF-8 -cp "$task_json:$ANDROID_JAR" -d "$task_out/classes" \
  "${deps[@]}" "${fleet_sources[@]}" system/assistant/tests/fusion-fleet/org/agentos/lab/FusionFleetTest.java
"$JDK/bin/java" -cp "$task_out/classes:$task_json:$ANDROID_JAR" org.agentos.lab.FusionFleetTest

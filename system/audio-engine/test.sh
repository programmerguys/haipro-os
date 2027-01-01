#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/kotlin-env.sh
mkdir -p system/audio-engine/out/tests
# The Gemini Live protocol test needs org.json (Android provides it on device): the pinned jar the host tests share.
JSON_JAR="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
mkdir -p "$(dirname "$JSON_JAR")"
python3 - "$JSON_JAR" <<'JSONJAR'
import hashlib,pathlib,sys
sys.path.insert(0, str(pathlib.Path('scripts').resolve()))
from download_retry import download
path=pathlib.Path(sys.argv[1])
digest='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest()!=digest:
    data=download('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar')
    assert hashlib.sha256(data).hexdigest()==digest
    path.write_bytes(data)
JSONJAR
"$KOTLINC" -classpath "$JSON_JAR" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/GeminiLiveProtocol.kt system/audio-engine/tests/GeminiLiveProtocolTest.kt system/audio-engine/src/org/agentos/audio/ExternalLiveWire.kt system/audio-engine/tests/ExternalLiveWireTest.kt system/audio-engine/src/org/agentos/audio/FishTtsProtocol.kt system/audio-engine/tests/FishTtsProtocolTest.kt system/audio-engine/client/org/agentos/audio/SpeechChunks.kt system/audio-engine/src/org/agentos/audio/FileSpeechSegments.kt system/audio-engine/src/org/agentos/audio/ModelSlot.kt system/audio-engine/tests/ModelSlotTest.kt system/audio-engine/src/org/agentos/audio/RouteGate.kt system/audio-engine/src/org/agentos/audio/FeedGate.kt system/audio-engine/src/org/agentos/audio/Uninterruptible.kt system/audio-engine/src/org/agentos/audio/DictationPolicy.kt system/audio-engine/src/org/agentos/audio/PcmLevelMeter.kt system/audio-engine/src/org/agentos/audio/WhisperPcmRanges.kt system/audio-engine/src/org/agentos/audio/WhisperSignalGate.kt system/audio-engine/tests/RuntimeTest.kt system/audio-engine/tests/ConcurrencyTest.kt system/audio-engine/tests/DictationRuntimeTest.kt system/audio-engine/tests/DictationPolicyTest.kt system/audio-engine/tests/FalDictationRealtimeTest.kt -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/runtime.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.RuntimeTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.ConcurrencyTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.ModelSlotTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.DictationRuntimeTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.DictationPolicyTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.FalDictationRealtimeTestKt
"$JDK/bin/java" -cp "system/audio-engine/out/tests/runtime.jar:$JSON_JAR" org.agentos.audio.GeminiLiveProtocolTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.ExternalLiveWireTestKt
"$JDK/bin/java" -cp "system/audio-engine/out/tests/runtime.jar:$JSON_JAR" org.agentos.audio.FishTtsProtocolTestKt

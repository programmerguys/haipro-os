#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
jdk="$JDK"
jar="${TAKU_TEST_JSON_JAR:-$PWD/out/ime-replies-host/json-20240303.jar}"
if [[ ! -f "$jar" ]]; then bash system/assistant/test-confirmation-host.sh; fi
echo "3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed  $jar" | shasum -a 256 -c -
mkdir -p out/live-author-turn-host
classes="$(mktemp -d "$PWD/out/live-author-turn-host/run.XXXXXXXX")"
"$jdk/bin/javac" --release 17 -encoding UTF-8 -Xlint:all,-auxiliaryclass -Werror -cp "$jar:$ANDROID_JAR" -d "$classes" \
  system/assistant/broker/org/agentos/lab/{TaskBroker,TaskQueueIndex,TaskRetention,ConversationLanes}.java \
  system/assistant/tests/live-author-turn/org/agentos/lab/BrokerHost.java \
  system/assistant/broker/org/agentos/lab/LiveAuthorTurn.java \
  system/assistant/tests/live-author-turn/org/agentos/lab/LiveAuthorTurnTest.java
"$jdk/bin/java" -Djava.io.tmpdir="$classes" -cp "$classes:$jar:$ANDROID_JAR" org.agentos.lab.LiveAuthorTurnTest

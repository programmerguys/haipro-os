#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Test DEX only. Never include these entry points in the broker or a product image.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
production=${1:-system/assistant/out/broker-classes.jar}
test -f "$production"
mkdir -p out
dest=$(mktemp -d "$PWD/out/broker-probes.XXXXXX")
for entry in BrokerTurnProbe:probe-dex BrokerSessionProbe:session-dex; do
    name=${entry%:*}
    file=${entry#*:}
    mkdir "$dest/$name" "$dest/$name-dex"
    "$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR:$production" -d "$dest/$name" \
        "system/assistant/tests/live-broker/org/agentos/lab/$name.java"
    "$JDK/bin/jar" --create --file "$dest/$name.jar" -C "$dest/$name" .
    JAVA_HOME="$JDK" "$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath "$production" \
        --output "$dest/$name-dex" "$dest/$name.jar"
    "$JDK/bin/jar" --create --file "$dest/$file.jar" -C "$dest/$name-dex" classes.dex
done
echo "$dest"

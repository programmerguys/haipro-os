#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Build the optional emulator driver separately from the normal Broker.
set -euo pipefail
lab="$(cd "$(dirname "$0")" && pwd)"
cd "$lab/../../../../.."
source scripts/android-env.sh
umask 077
broker=system/assistant/out
test -s "$broker/broker-classes.jar" && test -s "$broker/task-broker.jar" || {
  echo "Build system/assistant/build.sh first" >&2
  exit 1
}
mkdir -p out
dest="$(mktemp -d "$PWD/out/agy-lab.XXXXXX")"
mkdir "$dest/classes" "$dest/dex"
"$JDK/bin/javac" -encoding UTF-8 -source 17 -target 17 -cp "$ANDROID_JAR:$broker/broker-classes.jar" \
  -d "$dest/classes" "$lab/AndroidAcp.java" "$lab/PhoneLoop.java"
"$JDK/bin/jar" --create --file "$dest/tests.jar" -C "$dest/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath "$broker/broker-classes.jar" \
  --output "$dest/dex" "$dest/tests.jar"
"$JDK/bin/jar" --create --no-compress --file "$dest/test.jar" -C "$dest/dex" classes.dex
cp "$broker"/{task-broker.jar,AgentOSAssistant.apk} "$dest/"
(cd "$dest" && shasum -a 256 AgentOSAssistant.apk task-broker.jar test.jar >artifacts.sha256)
echo "$dest"

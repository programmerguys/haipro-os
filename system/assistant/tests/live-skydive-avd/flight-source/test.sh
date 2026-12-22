#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"
mkdir -p build
javac --release 11 -encoding UTF-8 -d build/tests Journey.java JourneyTest.java
java -cp build/tests org.haipro.liveos.journey.JourneyTest

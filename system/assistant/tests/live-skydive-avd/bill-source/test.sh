#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
mkdir -p build/tests
"$JAVA_HOME/bin/javac" --release 11 -encoding UTF-8 -d build/tests Ledger.java LedgerTest.java
"$JAVA_HOME/bin/java" -cp build/tests org.haipro.liveos.ledger.LedgerTest

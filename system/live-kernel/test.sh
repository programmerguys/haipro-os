#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Live-OS kernel host tests (PR A1, spec §5.2 DoD ①–⑧; C1 adds ShellPortsEquivalenceTest, §5.10). Plain JDK 17, no Android, no network.
#   bash system/live-kernel/test.sh            full run (100,000 fuzz sequences per table)
#   FUZZ_SEQUENCES=1000 bash system/live-kernel/test.sh   quick run
set -euo pipefail
cd "$(dirname "$0")"
output=../../out/live-kernel-host-tests
rm -rf "$output"
mkdir -p "$output/classes"
if [ -z "${JAVA_HOME:-}" ] && [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then
  JAVA_HOME=/opt/homebrew/opt/openjdk@17
fi
task_javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
task_java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
"$task_javac" --release 17 -Xlint:all -Werror -encoding UTF-8 -d "$output/classes" \
  $(find java -name '*.java' | sort) tests/*.java
props=(-Dspec=../../spec/live-policy -Dkernel=java "-Dfuzz.sequences=${FUZZ_SEQUENCES:-100000}" "-Dbench.out=$output/bench.json")
for suite in MiniJsonTest PolicyParserTest ParamsDecisionTest ImeFocusEquivalenceTest ImeFocusFuzzTest ReplayTest \
    MigrationTest PolicyHostTest PolicyTraceTest BuiltinsTest ShellPortsEquivalenceTest PolicyBench; do
  echo "== $suite"
  "$task_java" "${props[@]}" -cp "$output/classes" "$suite"
done
echo "live-kernel host tests: all suites passed (bench: $output/bench.json)"

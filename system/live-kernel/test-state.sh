#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# PR B1 host test: the StateCells kernel (system/live-kernel/java/com/haipro/live/state) with a plain JDK 17+.
# HCS1 log, torn tails, compaction, the HotCutStateSnapshot interop golden, the value envelope, trial-time
# downgrades, the quarantine, migration goldens (spec/live-state/fixtures) and cells.json parity.
#   bash system/live-kernel/test-state.sh                  # run
#   bash system/live-kernel/test-state.sh --regen-golden   # rewrite spec/live-state/fixtures/hcs1/interop.kv
# The policy kernel's suite (PR A1) is system/live-kernel/test.sh; the two are independent.
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
if [ -z "$JDK" ] && command -v brew >/dev/null 2>&1; then
  for v in openjdk@21 openjdk@17 openjdk; do
    candidate="$(brew --prefix "$v" 2>/dev/null || true)/libexec/openjdk.jdk/Contents/Home"
    if [ -x "$candidate/bin/javac" ]; then JDK="$candidate"; break; fi
  done
fi
if [ -z "$JDK" ] && command -v javac >/dev/null 2>&1; then
  JDK=$(python3 -c 'import os,shutil;print(os.path.dirname(os.path.dirname(os.path.realpath(shutil.which("javac")))))')
fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
out="$PWD/out/live-kernel-state"
rm -rf "$out/classes"
mkdir -p "$out/classes"
# Paths have no spaces; word splitting of the file lists is intended.
# shellcheck disable=SC2046
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -d "$out/classes" \
  $(find system/live-kernel/java/com/haipro/live/state -name '*.java' | LC_ALL=C sort) \
  $(find system/live-kernel/tests/state -name '*.java' | LC_ALL=C sort)
# The kernel must stay free of android.* and org.json (it is compiled into the broker and TakuAgent).
if grep -rlE '^import (android|org\.json)' system/live-kernel/java/com/haipro/live/state; then
  echo 'the state kernel imports android.* or org.json' >&2; exit 1
fi
# The same sources run on ART (broker jar, TakuAgent): no java.* member Android lacks (covariant ByteBuffer
# overrides of --release 17 are the classic trap). Skipped, with a note, when no Android SDK is around.
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
props=system/agent-app/android/local.properties
if [ -z "$sdk" ] && [ -f "$props" ]; then sdk=$(sed -n 's/^sdk\.dir=//p' "$props"); fi
android_jar="$sdk/platforms/android-36/android.jar"
if [ -f "$android_jar" ]; then
  rm -rf "$out/art" && mkdir -p "$out/art"
  # shellcheck disable=SC2046
  "$JDK/bin/javac" --release 17 -cp "$android_jar" -d "$out/art" $(find system/live-kernel/java -name '*.java' | LC_ALL=C sort)
  "$JDK/bin/jar" --create --file "$out/live-kernel.jar" -C "$out/art" .
  python3 system/assistant/scripts/check-android-api.py "$android_jar" "$out/live-kernel.jar"
else
  echo "note: no Android SDK (ANDROID_HOME or $props): skipped the ART API check" >&2
fi
"$JDK/bin/java" -cp "$out/classes" com.haipro.live.state.StateKernelTests "$@"

#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Offline Java fixture. No Android SDK, signing key or device is used.
set -euo pipefail
umask 077
cd "$(dirname "$0")"
if [[ -n "${JAVA_HOME:-}" ]]; then
  export PATH="$JAVA_HOME/bin:$PATH"
elif [[ -x /opt/homebrew/opt/openjdk@17/bin/javac ]]; then
  export PATH="/opt/homebrew/opt/openjdk@17/bin:$PATH"
fi
tmp=$(mktemp -d)
trap 'find "$tmp" -depth -delete' EXIT
mkdir -p "$tmp/input/fixture" "$tmp/tools" "$tmp/host" "$tmp/empty"
cp tests/fixtures/Measure.java "$tmp/input/fixture/Measure.java"
javac --release 17 -proc:none -d "$tmp/tools" generator/Weave.java
javac --release 8 -proc:none -d "$tmp/host" runtime/org/agentos/live/{NumericProgram,MethodRuntime}.java
javac --release 17 -proc:none -cp "$tmp/host" -d "$tmp/host" tests/NumericProgramTest.java
java -cp "$tmp/host" NumericProgramTest

pin_source() {
  (cd "$tmp/input"; shasum -a 256 fixture/Measure.java) > "$tmp/pins.txt"
}
invoke_weaver() {
  java -cp "$tmp/tools" Weave "$tmp/input" "$tmp/pins.txt" "$tmp/empty" "$1"
}
expect_rejection() {
  local code=$1
  if invoke_weaver "$tmp/rejected" >"$tmp/error" 2>&1; then
    echo "Generator accepted invalid input ($code)" >&2
    exit 1
  fi
  if ! grep -Fq "$code" "$tmp/error"; then
    cat "$tmp/error" >&2
    exit 1
  fi
  test ! -e "$tmp/rejected"
  echo "PASS generator rejected $code without output"
}
pin_source
invoke_weaver "$tmp/generated"
cmp tests/fixtures/Measure.java "$tmp/input/fixture/Measure.java"
invoke_weaver "$tmp/repeated"
diff -ru "$tmp/generated" "$tmp/repeated"
echo 'PASS identical generation for frozen source'

printf '\n// local source edit\n' >> "$tmp/input/fixture/Measure.java"
expect_rejection source-mismatch
printf '\nclass Invalid { int broken() { return unknown; } }\n' >> "$tmp/input/fixture/Measure.java"
pin_source
expect_rejection javac-errors

javac --release 11 -proc:none -Xlint:all -Werror -cp "$tmp/host" -d "$tmp/host" "$tmp/generated/fixture/Measure.java"
javac --release 17 -proc:none -Xlint:all -Werror -cp "$tmp/host" -d "$tmp/host" tests/WeaveTest.java
java -cp "$tmp/host" WeaveTest "$tmp/generated"

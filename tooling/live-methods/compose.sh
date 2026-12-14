#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
umask 077
here="$(cd "$(dirname "$0")" && pwd)"
lib="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}/cmdline-tools/latest/lib/external"
dex="$lib/com/android/tools/smali/smali-dexlib2/3.0.9/smali-dexlib2-3.0.9.jar"
guava="$lib/com/google/guava/guava/33.4.0-jre/guava-33.4.0-jre.jar"
support="$lib/com/google/guava/failureaccess/1.0.2/failureaccess-1.0.2.jar"
for jar in "$dex" "$guava" "$support";do
  test -f "$jar" || { echo "Missing SDK dependency: $jar" >&2; exit 2; }
done
exec java -Xmx768m -cp "$dex:$guava:$support" "$here/MethodDelta.java" "$@"

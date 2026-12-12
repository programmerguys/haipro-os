#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Host-only build. It never connects to a device. Supply compiled classes from the same build as task-broker.jar.
# Run on a dedicated, freshly staged /data/local/tmp/<name> with both JARs read-only in this one class loader:
#   export CLASSPATH="$stage/liveos-art-bench.jar:$stage/task-broker.jar"
#   app_process /system/bin org.agentos.lab.LiveOsArtBench run "$stage" 30
#   app_process /system/bin org.agentos.lab.LiveOsArtBench verify "$stage"
# The two invocations write/read only their synthetic art-bench-state child. This does not measure G4 Photon.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
jdk="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
api="${TAKU_ANDROID_API:-36}"
android_jar="$sdk/platforms/android-$api/android.jar"
d8="$sdk/build-tools/${TAKU_BUILD_TOOLS:-36.0.0}/d8"
classes="${BROKER_CLASSES_JAR:-$PWD/system/assistant/out/broker-classes.jar}"
for input in "$jdk/bin/javac" "$jdk/bin/jar" "$android_jar" "$d8" "$classes"; do
  [ -f "$input" ] || { echo "Missing build input: $input" >&2; exit 1; }
done
mkdir -p out/liveos-art-bench
out="$(mktemp -d "$PWD/out/liveos-art-bench/build.XXXXXXXX")"
mkdir "$out/classes"
"$jdk/bin/javac" --release 17 -encoding UTF-8 -Xlint:all -Werror -proc:none -implicit:none \
  -cp "$android_jar:$classes" -d "$out/classes" flavors/haipro/liveos/bench/LiveOsArtBench.java
"$jdk/bin/jar" cf "$out/harness-classes.jar" -C "$out/classes" .
JAVA_HOME="$jdk" "$d8" --min-api "$api" --lib "$android_jar" --classpath "$classes" \
  --output "$out/liveos-art-bench.jar" "$out/harness-classes.jar"
"$jdk/bin/jar" tf "$out/liveos-art-bench.jar" | grep -qx 'classes.dex'
printf '%s\n' "$out"

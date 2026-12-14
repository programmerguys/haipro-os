#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Purely offline regression. Compile the same two ordinary methods four different ways.
set -euo pipefail
umask 077
here="$(cd "$(dirname "$0")" && pwd)"
tmp=$(mktemp -d)
trap 'find "$tmp" -depth -delete' EXIT
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
bt="$sdk/build-tools/37.0.0"
compile_fixture(){
  local folder="$tmp/$1"
  mkdir -p "$folder"
  cat > "$folder/Samples.java" <<JAVA
package fixture;
public final class Samples {
  private int state;
  public void append(int n) { state += n; }
  public int read(int step) { return $2; }
  public int read() { return $3; }
  public static int constant() { return 1; }
}
JAVA
  javac --release 11 -g -d "$folder" "$folder/Samples.java"
  "$bt/d8" --min-api 35 --lib "$sdk/platforms/android-37.0/android.jar" --output "$folder" "$folder/fixture/Samples.class"
}
compile_fixture base 'state + step' state
compile_fixture change 'state - step' 'state * 2'
base="$tmp/base/classes.dex"
donor="$tmp/change/classes.dex"
function_hash(){ shasum -a256 "$1" | cut -d' ' -f1; }
change_body(){
  "$here/compose.sh" "$1" "$(function_hash "$1")" 'Lfixture/Samples;' "$2" "$3" "$4"
  "$bt/dexdump" -c "$4" >/dev/null
}
reject(){
  local reason=$1
  shift
  if "$here/compose.sh" "$@" "$tmp/rejected.dex" > "$tmp/error" 2>&1;then
    echo "Unexpected acceptance: $reason" >&2
    exit 1
  fi
  grep -Fq "$reason" "$tmp/error"
  test ! -e "$tmp/rejected.dex"
  echo "PASS $reason"
}
change_body "$base" 'read(I)I' "$donor" "$tmp/a.dex"
change_body "$tmp/a.dex" 'read()I' "$donor" "$tmp/ab.dex"
change_body "$tmp/ab.dex" 'read(I)I' "$base" "$tmp/only-b.dex"
change_body "$base" 'read()I' "$donor" "$tmp/b.dex"
cmp "$tmp/only-b.dex" "$tmp/b.dex"
echo 'PASS independent withdrawal of an overload'
hash=$(function_hash "$base")
reject STALE_BASE "$tmp/a.dex" "$hash" 'Lfixture/Samples;' 'read()I' "$donor"
reject CLASS_MISMATCH "$base" "$hash" 'Lfixture/Unknown;' 'read()I' "$donor"
reject PROTOTYPE_MISMATCH "$base" "$hash" 'Lfixture/Samples;' 'read(J)I' "$donor"
reject EXCLUDED_METHOD "$base" "$hash" 'Lfixture/Samples;' '<init>()V' "$donor"
reject NO_CHANGE "$base" "$hash" 'Lfixture/Samples;' 'read()I' "$base"

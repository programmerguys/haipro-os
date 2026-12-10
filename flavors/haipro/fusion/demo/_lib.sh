#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Shared helpers for the Fusion device scripts (flavors/haipro/fusion/demo/<PR>.sh). Source it:
#   . "$(dirname "$0")/_lib.sh"; FUSION_PR=FM-1; fusion_screen_timeout_set; trap fusion_restore EXIT
# Device etiquette (contract 3.0 #12): one QA lane on the phone at a time; raise screen_off_timeout for long
# scripts and put it back to 60000; clear the drafts and saved items a test left. Evidence goes to
# evidence/fusion/<PR>/ (FUSION_PR, default FM-0). No function here installs, reboots or restarts anything.

FUSION_REPO="${FUSION_REPO:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)}"
FUSION_PR="${FUSION_PR:-FM-0}"
FUSION_SCREEN_TIMEOUT_MS="${FUSION_SCREEN_TIMEOUT_MS:-600000}"
FUSION_SCREEN_TIMEOUT_DEFAULT_MS=60000
# Same idea as flavors/haipro/liveos/cli/_adb.py ROOT_SH_C: `su 0` only when the adb shell is not uid 0 already.
FUSION_ROOT_SH_C='$([ "$(id -u)" = 0 ] || echo su 0) sh -c'

fusion_die() { echo "fusion: $*" >&2; return 1; }

# The device serial: $ANDROID_SERIAL / $HAIPRO_SERIAL, else the only device adb lists.
fusion_serial() {
  if [ -n "${ANDROID_SERIAL:-}" ]; then echo "$ANDROID_SERIAL"; return 0; fi
  if [ -n "${HAIPRO_SERIAL:-}" ]; then echo "$HAIPRO_SERIAL"; return 0; fi
  local devices
  devices=$(adb devices | awk 'NR > 1 && $2 == "device" { print $1 }')
  [ -n "$devices" ] || { fusion_die "no device in adb devices; set ANDROID_SERIAL"; return 1; }
  [ "$(printf '%s\n' "$devices" | wc -l | tr -d ' ')" = 1 ] || { fusion_die "several devices; set ANDROID_SERIAL"; return 1; }
  echo "$devices"
}

fusion_adb() { adb -s "${FUSION_SERIAL:=$(fusion_serial)}" "$@"; }

# Runs one POSIX sh script as root on the device.
fusion_root() {
  local script="$*" quoted
  quoted=$(printf "'%s'" "$(printf '%s' "$script" | sed "s/'/'\\\\''/g")")
  fusion_adb shell "$FUSION_ROOT_SH_C $quoted"
}

fusion_evidence_dir() {
  local dir="$FUSION_REPO/evidence/fusion/$FUSION_PR"
  mkdir -p "$dir" && echo "$dir"
}

# fusion_shot NAME: a PNG screenshot into the evidence dir; prints its path.
fusion_shot() {
  local name="${1:?usage: fusion_shot NAME}" out
  out="$(fusion_evidence_dir)/$name.png"
  fusion_adb exec-out screencap -p > "$out" && echo "$out"
}

fusion_screen_timeout_set() {
  FUSION_SCREEN_TIMEOUT_BEFORE=$(fusion_adb shell settings get system screen_off_timeout | tr -d '\r')
  fusion_adb shell settings put system screen_off_timeout "${1:-$FUSION_SCREEN_TIMEOUT_MS}"
}

fusion_screen_timeout_restore() {
  fusion_adb shell settings put system screen_off_timeout "$FUSION_SCREEN_TIMEOUT_DEFAULT_MS"
}

# Puts the phone back the way the script found it. Later PRs add their own cleanup to FUSION_RESTORE_HOOKS
# (function names), e.g. clearing test drafts (FM-3) or saved items (FM-4).
FUSION_RESTORE_HOOKS=()
fusion_restore() {
  local hook
  for hook in ${FUSION_RESTORE_HOOKS[@]+"${FUSION_RESTORE_HOOKS[@]}"}; do "$hook" || echo "fusion: restore hook $hook failed" >&2; done
  fusion_screen_timeout_restore
}

#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Spec §3.7 "random kill equivalence" for TakuAgent (PR B1): kill or cut the app at a random moment, bring it back,
# and check that every state cell of spec/live-state/cells.json equals its last write before the kill.
#
#   flavors/haipro/liveos/demo/state-chaos.sh [--serial S] [--rounds 20] [--mode kill9|force-stop|hotcut|mixed]
#                                             [--hotcut-cmd 'CMD'] [--settle 4] [--max-wait 5] [--out DIR]
#
# Before running, set the scene on the phone by hand: open a conversation, type a draft, scroll to the middle,
# open a panel (the sidebar). The script never types or taps: `adb shell input text` collapses the keyboard into
# the candidate bar, and the owner may be using the phone (spec §5.0 rule 9). Clear the test draft afterwards.
#
# Each round: dump the cells (`haipro live state dump`, read straight from the store files with root) and take a
# screenshot; wait a random 0..max-wait s; kill -9 the app process, `am force-stop` it, or run --hotcut-cmd (a
# command that makes the device hot-cut, e.g. a `haipro ship --hot` of a rebuilt bundle with auto_cut on);
# relaunch the launcher activity unless it was a hot cut; wait --settle s; dump and screenshot again; diff.
# The new generation's own restore report (cell liveos/restore) gives the restore time of each round.
# Output: DIR/round-NN/{before,after}.json, {before,after}.png, diff.txt, and DIR/summary.json.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
serial="${HAIPRO_SERIAL:-${ANDROID_SERIAL:-}}"
rounds=20 mode=kill9 settle=4 max_wait=5 hotcut_cmd="" package=org.agentos.agent
out=".tmp-verify/state-chaos/$(date +%Y%m%d-%H%M%S)"
while [ $# -gt 0 ]; do
  case "$1" in
    --serial) serial="$2"; shift 2 ;;
    --rounds) rounds="$2"; shift 2 ;;
    --mode) mode="$2"; shift 2 ;;
    --hotcut-cmd) hotcut_cmd="$2"; shift 2 ;;
    --settle) settle="$2"; shift 2 ;;
    --max-wait) max_wait="$2"; shift 2 ;;
    --package) package="$2"; shift 2 ;;
    --out) out="$2"; shift 2 ;;
    -h|--help) sed -n '3,19p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done
case "$mode" in kill9|force-stop|mixed) ;; hotcut) [ -n "$hotcut_cmd" ] || { echo '--mode hotcut needs --hotcut-cmd' >&2; exit 2; } ;; *) echo "bad --mode $mode" >&2; exit 2 ;; esac
[[ "$rounds" =~ ^[0-9]+$ && "$settle" =~ ^[0-9]+$ && "$max_wait" =~ ^[0-9]+$ ]] || { echo 'rounds, settle and max-wait are integers' >&2; exit 2; }
if [ -z "$serial" ]; then
  serial=$(adb devices | awk 'NR>1 && $2=="device"{print $1}')
  [ "$(printf '%s\n' "$serial" | grep -c .)" = 1 ] || { echo 'pass --serial (no device, or several)' >&2; exit 2; }
fi
adb_() { adb -s "$serial" "$@"; }
state() { python3 -B flavors/haipro/ota/haipro_hot.py live state "$@"; }
activity=$(adb_ shell cmd package resolve-activity --brief "$package" | tail -1 | tr -d '\r')
[[ "$activity" == */* ]] || { echo "cannot resolve the launcher activity of $package" >&2; exit 1; }
mkdir -p "$out"
echo "state chaos: $rounds rounds, mode $mode, device $serial, activity $activity -> $out"

pass=0
: > "$out/rounds.tsv"
for i in $(seq 1 "$rounds"); do
  dir=$(printf '%s/round-%02d' "$out" "$i")
  mkdir -p "$dir"
  state dump --serial "$serial" --package "$package" --out "$dir/before.json"
  adb_ exec-out screencap -p > "$dir/before.png"
  wait_ms=$(( RANDOM % (max_wait * 1000 + 1) ))
  sleep "$(printf '%d.%03d' $((wait_ms / 1000)) $((wait_ms % 1000)))"
  how="$mode"
  if [ "$mode" = mixed ]; then how=$([ $((RANDOM % 2)) = 0 ] && echo kill9 || echo force-stop); fi
  case "$how" in
    kill9) adb_ shell "\$([ \"\$(id -u)\" = 0 ] || echo su 0) sh -c 'kill -9 \$(pidof $package)'" || true ;;
    force-stop) adb_ shell am force-stop "$package" ;;
    hotcut) sh -c "$hotcut_cmd" ;;
  esac
  [ "$how" = hotcut ] || adb_ shell am start -W -n "$activity" > /dev/null
  sleep "$settle"
  state dump --serial "$serial" --package "$package" --out "$dir/after.json"
  adb_ exec-out screencap -p > "$dir/after.png"
  if state diff "$dir/before.json" "$dir/after.json" > "$dir/diff.txt"; then verdict=PASS; pass=$((pass + 1)); else verdict=FAIL; fi
  restore_ms=$(python3 -c 'import json,sys;c=json.load(open(sys.argv[1]))["cells"].get("liveos/restore",{}).get("value") or {};print(c.get("totalMs",""))' "$dir/after.json")
  printf '%s\t%s\t%s\t%s\t%s\n' "$i" "$how" "$wait_ms" "$verdict" "$restore_ms" >> "$out/rounds.tsv"
  echo "round $i: $how after ${wait_ms} ms -> $verdict (restore ${restore_ms:-?} ms) $(tail -1 "$dir/diff.txt")"
done

python3 - "$out" "$pass" "$rounds" <<'PY'
import json, sys, statistics
out, passed, rounds = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
rows = [line.rstrip("\n").split("\t") for line in open(f"{out}/rounds.tsv")]
ms = sorted(float(r[4]) for r in rows if r[4])
q = lambda p: ms[min(len(ms) - 1, int(round(p * (len(ms) - 1))))] if ms else None
summary = {"rounds": rounds, "passed": passed, "restoreMs": {"n": len(ms), "p50": q(0.5), "p95": q(0.95), "max": ms[-1] if ms else None},
           "byMode": {m: sum(1 for r in rows if r[1] == m and r[3] == "PASS") for m in sorted({r[1] for r in rows})}}
json.dump(summary, open(f"{out}/summary.json", "w"), indent=2)
print(json.dumps(summary))
PY
echo "$pass/$rounds equivalent"
[ "$pass" = "$rounds" ]

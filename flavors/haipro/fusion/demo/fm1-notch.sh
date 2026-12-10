#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Fusion FM-1 device round (contract §3.2 "DoD（Pixel 9）"): the notch's three states on a real phone, with evidence in
# evidence/fusion/FM-1/. Steps run in order, or name some:
#
#   flavors/haipro/fusion/demo/fm1-notch.sh [v1 run needs done hint breaker kill notices]
#
#   v1       trusted overlay or 0.8 (fusion/state notch.fidelity), line colour and position (probe.py)
#   run      a 25 s probe draws the line, a 5 s one does not; nothing of ours on the island while running
#   needs    the card's words, an answer recorded once, a second needs as the solid line, the hourly budget
#   done     n=20 latency from the snapshot's `at` to Home's lit line; 10 s ± 0.3 s; no auto-expand in 15 s
#   hint     a hint from fusion/act lasts 1.8 s ± 0.15 s
#   breaker  an all-none admission table turns the notch off at once; revert brings it back
#   kill     kill -9 Home during a lit line: no second 10 s, no leftover window or notification
#   notices  three tasks, three notifications, none promoted
#
# Only probe tasks (`source: probe`) are made; they are cleared on exit, and the screen timeout is put back. Needs adb
# with one device (or ANDROID_SERIAL), the three FM-1 artifacts installed from one commit, and a root broker.
set -euo pipefail
FUSION_PR=FM-1
. "$(dirname "$0")/_lib.sh"
TASK="python3 -B $FUSION_REPO/flavors/haipro/fusion/cli/task.py"
PROBE="python3 -B $FUSION_REPO/flavors/haipro/fusion/tools/probe.py"
POLICYBUS="python3 -B $FUSION_REPO/flavors/haipro/liveos/cli/policybus.py"
OUT="$(fusion_evidence_dir)"
LOG="$OUT/timeline.jsonl"

fm1_clear() { $TASK clear >/dev/null 2>&1 || true; }
FUSION_RESTORE_HOOKS+=(fm1_clear)
trap fusion_restore EXIT
fusion_screen_timeout_set

note() { printf '{"t":%s,"step":"%s","note":%s}\n' "$(date +%s%3N 2>/dev/null || python3 -c 'import time;print(int(time.time()*1000))')" "$1" "$(python3 -c 'import json,sys;print(json.dumps(sys.argv[1]))' "$2")" >> "$LOG"; echo "[$1] $2"; }
notch_state() { $TASK notch; }
island_state() { fusion_root 'cmd statusbar island state' 2>/dev/null || true; }
inject() { $TASK --json inject "$1" | python3 -c 'import json,sys;print(json.load(sys.stdin)["task"]["id"])'; }
camera() { fusion_root 'dumpsys window displays' | grep -o 'cutoutPath=[^ ]*' | head -n 1 || true; }

step_v1() {
  local id; id=$(inject '{"state":"running","title":"V1 probe","ageMs":25000,"tracked":true}')
  sleep 1
  note v1 "fusion/state: $(notch_state | tr '\n' ' ' | cut -c1-400)"
  note v1 "cutout: $(camera)"
  local shot; shot=$(fusion_shot v1-line)
  $PROBE "$shot" > "$OUT/v1-probe.json" || true
  note v1 "probe: $(cut -c1-300 "$OUT/v1-probe.json")"
  note v1 "manual: pull the shade down from just above the line 20 times; record successes in docs/fusion/status/FM-1.md"
  $TASK clear "$id" >/dev/null
}

step_run() {
  local id; id=$(inject '{"state":"running","title":"运行态","ageMs":25000}')
  sleep 1; fusion_shot run-25s >/dev/null
  island_state > "$OUT/run-island-state.txt"
  if grep -q 'org.agentos.agent.*taku-fusion' "$OUT/run-island-state.txt"; then note run "FAIL: an island activity while running"; else note run "ok: no island activity while running"; fi
  $TASK clear "$id" >/dev/null
  id=$(inject '{"state":"running","title":"太新","ageMs":5000}')
  sleep 1; fusion_shot run-5s >/dev/null
  note run "5 s probe: $(notch_state | grep -o '"presentation":"[a-z]*"' | head -n 1)"
  $TASK clear "$id" >/dev/null
}

step_needs() {
  $TASK ledger --reset budget >/dev/null
  local a b c
  a=$(inject '{"state":"needs","title":"推送 PR #148","needs":{"text":"要把修复推送到 PR #148 吗？","options":["批准","拒绝"]}}')
  sleep 1.5; fusion_shot needs-card >/dev/null
  b=$(inject '{"state":"needs","title":"第二件","needs":{"text":"第二个问题？","options":["好","不"]}}')
  sleep 1; fusion_shot needs-second-solid >/dev/null
  local ask; ask=$($TASK --json get "$a" | python3 -c 'import json,sys;print(json.load(sys.stdin)["task"]["needs"]["askId"])')
  $TASK answer "$a" "$ask" o0 >/dev/null
  if $TASK answer "$a" "$ask" o1 >/dev/null 2>&1; then note needs "FAIL: answered twice"; else note needs "ok: second answer refused"; fi
  sleep 1.5; fusion_shot needs-second-card >/dev/null
  c=$(inject '{"state":"needs","title":"第三件","needs":{"text":"第三个？","options":["好"]}}')
  sleep 1; fusion_shot needs-third-over-budget >/dev/null
  note needs "ledger: $($TASK ledger | tr '\n' ' ' | cut -c1-300)"
  $TASK clear >/dev/null
}

step_done() {
  local i id samples="$OUT/done-latency.csv"
  echo "n,snapshot_at,lit_at" > "$samples"
  for i in $(seq 1 20); do
    id=$(inject "{\"id\":\"probe-done-$i\",\"state\":\"running\",\"title\":\"完成 $i\",\"ageMs\":30000}")
    sleep 0.5
    $TASK inject "{\"id\":\"probe-done-$i\",\"state\":\"done\",\"result\":\"第 $i 个结果，已经写好放在负一屏。\"}" >/dev/null
    # Home logs "lit <id> seq=… snapshotAt=… litAt=…" (FusionNotch, both device wall clocks): litAt − snapshotAt is
    # the broker-publish-to-lit latency; the line's first green frame is checked on the 60 fps recording.
    sleep 11
    $TASK clear "$id" >/dev/null
  done
  fusion_adb logcat -d -s FusionNotch:* > "$OUT/done-logcat.txt" || true
  python3 - "$OUT/done-logcat.txt" >> "$samples" <<'PY'
import re, sys
for n, m in enumerate(re.finditer(r"lit (probe-done-\d+) seq=\d+ snapshotAt=(\d+) litAt=(\d+)", open(sys.argv[1]).read()), 1):
    print(f"{n},{m.group(2)},{m.group(3)}")
PY
  python3 - "$samples" <<'PY'
import csv, statistics, sys
rows = list(csv.DictReader(open(sys.argv[1])))
d = sorted(int(r["lit_at"]) - int(r["snapshot_at"]) for r in rows)
if d:
    p95 = d[min(len(d) - 1, int(round(0.95 * (len(d) - 1))))]
    print(f"n={len(d)} p50={statistics.median(d)} ms p95={p95} ms")
PY
  note done "latency samples in $samples"
}

step_hint() {
  $TASK notch --act '{"action":"hint","text":"已存入收藏"}' >/dev/null
  sleep 0.3; fusion_shot hint >/dev/null
  note hint "hint shown; time it from a 60 fps screen recording"
}

step_breaker() {
  local table="$OUT/admission-off.json"
  python3 - "$FUSION_REPO/spec/live-policy/tables/fusion.notch.admission.json" "$table" <<'PY'
import json, sys
t = json.load(open(sys.argv[1]))
t["decision"]["rows"] = []
t["decision"]["default"] = "none"
t["meta"]["title"] = "刘海准入（熔断演练）"
json.dump(t, open(sys.argv[2], "w"), ensure_ascii=False)
PY
  local id; id=$(inject '{"state":"running","title":"熔断前","ageMs":25000,"tracked":true}')
  sleep 1
  $POLICYBUS put "$table" > "$OUT/breaker-put.json"
  sleep 0.5; fusion_shot breaker-off >/dev/null
  note breaker "after put: $(notch_state | grep -o '"presentation":"[a-z]*"' | head -n 1)"
  $POLICYBUS revert --id fusion.notch.admission > "$OUT/breaker-revert.json"
  sleep 0.5; fusion_shot breaker-back >/dev/null
  note breaker "after revert: $(notch_state | grep -o '"presentation":"[a-z]*"' | head -n 1)"
  $TASK clear "$id" >/dev/null
}

step_kill() {
  local i id
  for i in $(seq 1 10); do
    id=$(inject "{\"id\":\"probe-kill-$i\",\"state\":\"running\",\"title\":\"杀进程 $i\",\"ageMs\":30000}")
    sleep 0.5
    $TASK inject "{\"id\":\"probe-kill-$i\",\"state\":\"done\",\"result\":\"杀进程测试的结果，足够长不会变成提示。\"}" >/dev/null
    sleep 2
    fusion_root 'kill -9 $(pidof org.agentos.agent)' || true
    sleep 12
    note kill "round $i: $(notch_state | grep -o '"presentation":"[a-z]*"' | head -n 1); fusion notifications: $(fusion_root 'dumpsys notification --noredact' | grep -c 'taku-fusion:' || true)"
    $TASK clear "$id" >/dev/null
  done
}

step_notices() {
  note notices "start three real phone tasks from TAKU, then:"
  fusion_root 'dumpsys notification --noredact' | grep -E 'task:|FLAG_PROMOTED|taku_tasks' > "$OUT/notices.txt" || true
  note notices "notification lines: $(wc -l < "$OUT/notices.txt")"
}

steps=("$@")
[ ${#steps[@]} -gt 0 ] || steps=(v1 run needs done hint breaker kill notices)
for s in "${steps[@]}"; do "step_$s"; done

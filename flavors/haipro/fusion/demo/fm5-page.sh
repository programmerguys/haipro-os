#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# FM-5 device round (contract §3.6 「DoD（Pixel 9）」): the -1 page's four tabs and run strip.
#
#   flavors/haipro/fusion/demo/fm5-page.sh [check | plan | push [N] | tabs | strip | settings | saved | survive | cleanup]
#
#   check     the -1 surface switch, the rules group in the broker, the snapshot, the `fusion/page` cell
#   plan      what a hot push of this branch would send (dry run: JS only, the overlay track; no APK)
#   push [N]  N hot pushes (default 20) of the JS overlay; records each run's output and the app's pid before and
#             after (it must not change). A poisoned bundle is a separate, manual step: see docs/fusion/status/FM-5.md
#   tabs      you tap each tab; records d1–d4 screenshots, the cell after each tap, and the chat draft across 50 switches
#   strip     injects 0 / 1 / 2 / 5 / 8 probe tasks (FM-1's fusion/task/inject) and records a screenshot of each;
#             then one "needs you" row to approve in place, and one to open with 「查看」
#   settings  reads fusion/rules/get, changes the preset and one rule and puts both back; the budget and the
#             long-task switch when a group keeps them as user settings (none does yet: the rows then show what
#             the notch uses and say this version cannot change them)
#   saved     the list as the page reads it (needs FM-4's group); you search and open rows
#   survive   kill -9 the app 10 times; after each, the page must come back on the same tab with the strip as it was
#   cleanup   clears the tasks this script injected and puts the rules back as it found them
#
# Evidence goes to evidence/fusion/FM-5/. One QA lane on the phone at a time; the phone is put back on exit (screen
# timeout, injected tasks, the rules' preset and switches). It installs no APK and restarts no broker.
set -euo pipefail
. "$(dirname "$0")/_lib.sh"
FUSION_PR=FM-5
HAIPRO="python3 -B $FUSION_REPO/flavors/haipro/ota/haipro_hot.py"
PKG=org.agentos.agent
FLAG="/data/user/0/$PKG/files/minus_one_surface"
RULES_BEFORE=""

fm5_log() { echo "$(date +%H:%M:%S) $*" | tee -a "$(fusion_evidence_dir)/timeline.txt"; }

fm5_pid() { fusion_adb shell pidof "$PKG" | tr -d '\r'; }

fm5_foreground() { fusion_adb shell dumpsys activity activities | tr -d '\r' | sed -n 's/.*topResumedActivity=.* \([^ /]*\)\/.*/\1/p' | head -n 1; }

# The `fusion/page` cell as the page last wrote it: {"tab": …, "stripOpen": …}.
fm5_cell() {
  $HAIPRO live state dump 2>/dev/null | python3 -c 'import json,sys
try: dump=json.load(sys.stdin)
except Exception: print("unreadable"); sys.exit(0)
def find(node):
    if isinstance(node, dict):
        if node.get("key") == "fusion/page": return node
        for value in node.values():
            hit = find(value)
            if hit: return hit
    if isinstance(node, list):
        for value in node:
            hit = find(value)
            if hit: return hit
print(json.dumps((find(dump) or {}).get("value", "absent"), ensure_ascii=False))' || echo unreadable
}

fm5_rules() { $HAIPRO fusion rules get; }

fm5_field() { python3 -c 'import json,sys
d=json.load(sys.stdin)
for part in sys.argv[1].split("."): d=d[int(part)] if isinstance(d, list) else d[part]
print(json.dumps(d, ensure_ascii=False) if isinstance(d,(dict,list)) else d)' "$1"; }

fm5_remember_rules() { [ -n "$RULES_BEFORE" ] || RULES_BEFORE=$(fm5_rules 2>/dev/null || true); }

# FM-1's probe tasks (source "probe", in the broker's memory only): fm5_inject STATE N [OPTIONS]. The spec is the one
# `haipro fusion task inject` takes (references/notch.md): ids must be probe-…, `ageMs` sets the start, a needs task
# lists its options by label (the first is the primary). OPTIONS is a JSON list of labels; the default is two, which
# the strip answers in place; three or more make the row's button 「查看」.
fm5_inject() {
  local state="$1" count="$2" options="${3:-}" i spec
  for i in $(seq 1 "$count"); do
    spec=$(python3 -c 'import json,sys
state, i, options = sys.argv[1], int(sys.argv[2]), sys.argv[3]
task = {"id": f"probe-fm5-{state}-{i}", "state": state, "title": f"fm5-demo {i}", "ageMs": 30000 + i * 1000, "agent": "Taku"}
if state == "running": task["progress"] = {"done": i % 5, "total": 5}
if state == "needs": task["needs"] = {"text": "fm5-demo: approve?", "options": json.loads(options) if options else ["批准", "拒绝"]}
print(json.dumps(task, ensure_ascii=False))' "$state" "$i" "$options")
    $HAIPRO fusion task inject "$spec" >/dev/null
  done
}

# Removes this script's probes only (another lane's probes stay).
fm5_clear() {
  local id
  $HAIPRO fusion task --json list | python3 -c 'import json,sys
answer = json.load(sys.stdin)
for task in answer.get("tasks", []):
    if str(task.get("id", "")).startswith("probe-fm5-"): print(task["id"])' |
    while read -r id; do $HAIPRO fusion task clear "$id" >/dev/null; done
}

fm5_cleanup() {
  fm5_clear 2>/dev/null || true
  [ -n "$RULES_BEFORE" ] || return 0
  local preset
  preset=$(printf '%s' "$RULES_BEFORE" | fm5_field rest.preset 2>/dev/null || true)
  case "$preset" in silent|context|wake) $HAIPRO fusion rules set --rest "$preset" >/dev/null 2>&1 || true ;; esac
  printf '%s' "$RULES_BEFORE" | python3 -c 'import json,sys
for rule in json.load(sys.stdin).get("rules", []): print(rule["id"], "--on" if rule.get("enabled") else "--off")' 2>/dev/null |
    while read -r id flag; do $HAIPRO fusion rules set --rule "$id" "$flag" >/dev/null 2>&1 || true; done
}

cmd_check() {
  if fusion_root "[ -e $FLAG ]"; then fm5_log "-1 surface: on ($FLAG)"; else fm5_log "-1 surface: OFF (touch $FLAG as the app's user, then restart Home)"; fi
  if fm5_rules > "$(fusion_evidence_dir)/rules-get.json" 2>"$(fusion_evidence_dir)/rules-get.err"; then fm5_log "rules group answers"; else fm5_log "rules group: $(cat "$(fusion_evidence_dir)/rules-get.err")"; fi
  $HAIPRO fusion feed dump > "$(fusion_evidence_dir)/feed.json" 2>/dev/null && fm5_log "snapshot sections: $(python3 -c 'import json,sys; print(sorted(json.load(open(sys.argv[1]))))' "$(fusion_evidence_dir)/feed.json")"
  fm5_log "fusion/page cell: $(fm5_cell)"
  fm5_log "app pid: $(fm5_pid)"
}

cmd_plan() {
  $HAIPRO ship --hot --dry-run --base origin/main --json | tee "$(fusion_evidence_dir)/ship-plan.json"
  fm5_log "plan written (expect the JS overlay track only; an APK or broker step means the branch carries more than the page)"
}

cmd_push() {
  local rounds="${1:-20}" i before after
  before=$(fm5_pid); fm5_log "pid before: $before"
  for i in $(seq 1 "$rounds"); do
    fm5_log "push $i/$rounds"
    $HAIPRO ship --hot --base origin/main --adb --device "${FUSION_SERIAL:=$(fusion_serial)}" --json > "$(fusion_evidence_dir)/push-$i.json" 2>"$(fusion_evidence_dir)/push-$i.err" \
      || { fm5_log "push $i failed: $(tail -n 2 "$(fusion_evidence_dir)/push-$i.err")"; return 1; }
    after=$(fm5_pid)
    [ "$after" = "$before" ] || { fm5_log "pid changed: $before -> $after (a hot push must not restart the app)"; return 1; }
  done
  fm5_log "pid after $rounds pushes: $(fm5_pid) (unchanged). Commit and first-frame times: push-*.json; report p50 / p95, target first frame p95 < 1 s"
}

cmd_tabs() {
  local tab i
  fusion_adb shell input keyevent KEYCODE_HOME >/dev/null
  echo "Swipe right to the -1 page. Press Enter when it shows."; read -r _
  fm5_log "foreground: $(fm5_foreground) (must stay Home through this whole step)"
  for tab in chat apps saved settings; do
    echo "Tap the tab: $tab. Press Enter."; read -r _
    fusion_shot "tab-$tab" >/dev/null
    fm5_log "after $tab: cell $(fm5_cell), foreground $(fm5_foreground)"
  done
  echo "On Chat: type a few words in the composer and do NOT send. Press Enter."; read -r _
  fusion_shot draft-before >/dev/null
  echo "Now switch tabs 50 times by hand (any order), ending on Chat. Press Enter."; read -r _
  fusion_shot draft-after >/dev/null
  fm5_log "compare draft-before.png and draft-after.png: the draft and the reading position must be the same"
  echo "Focus the composer (keyboard up), tap another tab, then tap Chat again. Press Enter."; read -r _
  fusion_shot keyboard-return >/dev/null
  fm5_log "keyboard check shot (expected: keyboard down after leaving Chat, and it stays down until the composer is tapped)"
  for i in 1 2; do
    echo "System check $i/2: set the font size to its largest step (1), then the chat appearance to light (2); look at all four tabs. Press Enter."; read -r _
    fusion_shot "variant-$i" >/dev/null
  done
}

cmd_strip() {
  local n
  for n in 0 1 2 5 8; do
    fm5_clear 2>/dev/null || { fm5_log "fusion/task/list does not answer (FM-1's group): the strip step needs its probe tasks"; return 1; }
    [ "$n" = 0 ] || fm5_inject running "$n"
    sleep 1; fusion_shot "strip-$n" >/dev/null
    fm5_log "strip with $n task(s): shot strip-$n.png (0 must draw nothing and take no height)"
  done
  echo "Tap the strip to expand it (8 tasks: five rows and 「还有 3 件」), then tap 「还有 3 件」. Press Enter."; read -r _
  fusion_shot strip-expanded >/dev/null
  fm5_clear
  fm5_inject needs 1
  sleep 1; fusion_shot strip-needs >/dev/null
  echo "Tap the row's button (批准). Press Enter as soon as you tapped."; read -r _
  sleep 2; fusion_shot strip-answered >/dev/null
  fm5_log "2 s after the tap the row is no longer an ask (strip-answered.png); foreground $(fm5_foreground)"
  fm5_log "the task as the broker holds it now: $($HAIPRO fusion task --json get probe-fm5-needs-1 2>/dev/null | tr -d '\n' | cut -c1-300)"
  fm5_clear
  fm5_inject needs 1 '["现在推", "今晚再推", "不推"]'
  sleep 1; fusion_shot strip-view >/dev/null
  echo "This ask has three options: its button must read 「查看」. Tap it. Press Enter once the app shows."; read -r _
  fusion_shot strip-view-opened >/dev/null
  fm5_log "after 「查看」: foreground $(fm5_foreground) (expected: the app's conversation; a probe has no conversation of its own)"
  fusion_adb shell input keyevent KEYCODE_HOME >/dev/null
}

cmd_settings() {
  local preset first
  fm5_remember_rules
  [ -n "$RULES_BEFORE" ] || { fm5_log "fusion/rules/get does not answer: FM-5's broker group is not on this phone"; return 1; }
  preset=$(printf '%s' "$RULES_BEFORE" | fm5_field rest.preset)
  fm5_log "before: preset $preset, today $(printf '%s' "$RULES_BEFORE" | fm5_field today), budget $(printf '%s' "$RULES_BEFORE" | fm5_field budget)"
  echo "Open the Settings tab. Press Enter."; read -r _; fusion_shot settings-before >/dev/null
  echo "On the phone: tap 其余全部 and choose another preset. Press Enter."; read -r _
  fm5_log "after the tap: preset $(fm5_rules | fm5_field rest.preset) (ambient/config must carry the same pair)"
  $HAIPRO fusion rules set --rest "$preset" >/dev/null 2>&1 || true
  first=$(printf '%s' "$RULES_BEFORE" | python3 -c 'import json,sys; r=json.load(sys.stdin).get("rules", []); print(r[0]["id"] if r else "")')
  if [ -n "$first" ]; then
    echo "Tap the first rule's switch. Press Enter."; read -r _
    fm5_log "rule $first now: $(fm5_rules | python3 -c 'import json,sys; print(json.load(sys.stdin)["rules"][0]["enabled"])')"
  else
    fm5_log "no rules on this phone: the tab must show 「还没有规则」 and lead back to the chat"
  fi
  fm5_log "budget as the broker answers it: $(fm5_rules | fm5_field budget) (source notch = what the notch uses now; default = no notch on this phone)"
  if [ "$(printf '%s' "$RULES_BEFORE" | fm5_field budget.writable)" = true ]; then
    echo "Set 打断预算 to 1 on the phone, then press Enter; two needs-you tasks are injected next."; read -r _
    fm5_inject needs 2 || true
    sleep 2; fusion_shot settings-budget-1 >/dev/null
    fm5_log "budget 1: the second ask must be in the strip only (no second card on the notch)"
    echo "Turn 长任务上刘海 off; a running task is injected next. Press Enter."; read -r _
    fm5_inject running 1 || true
    sleep 2; fusion_shot settings-long-off >/dev/null
    fm5_log "long tasks off: no line on the notch, the task still in the strip"
  elif [ "$(printf '%s' "$RULES_BEFORE" | fm5_field budget.source 2>/dev/null)" = notch ]; then
    fm5_log "no group keeps the notch's settings as user settings yet: 打断预算 must show the limit above, dimmed, with 「这一版还不能在这里改」; 长任务上刘海 must be drawn on, dimmed"
    fm5_log "contract item 4 (set the budget to 1, switch long tasks off) stays open until that writer exists: docs/fusion/status/FM-5.md"
  else
    fm5_log "the notch (FM-1) is not on this phone: both rows must be dimmed and say so"
  fi
  fusion_shot settings-after >/dev/null
}

cmd_saved() {
  $HAIPRO fusion saved list --limit 30 > "$(fusion_evidence_dir)/saved-list.json" 2>"$(fusion_evidence_dir)/saved-list.err" \
    || { fm5_log "fusion/saved/list: $(cat "$(fusion_evidence_dir)/saved-list.err") (the tab must show its empty state, not an error)"; }
  echo "Open the Saved tab. Press Enter."; read -r _; fusion_shot saved-list >/dev/null
  echo "Type a word in the search box that one item contains. Press Enter."; read -r _; fusion_shot saved-search >/dev/null
  echo "Clear the search; open a text row, a link row and a Notebook row. Press Enter."; read -r _; fusion_shot saved-open >/dev/null
  fm5_log "compare saved-list.png with saved-list.json: same items, same order, newest first"
}

cmd_survive() {
  local i pid cell
  echo "Put the page on the Saved tab with the strip expanded. Press Enter."; read -r _
  cell=$(fm5_cell); fm5_log "cell before: $cell"
  for i in $(seq 1 10); do
    pid=$(fm5_pid)
    fusion_root "kill -9 $pid" || true
    sleep 4
    echo "kill $i/10 done. Swipe to the -1 page if needed; press Enter when it shows."; read -r _
    fusion_shot "survive-$i" >/dev/null
    fm5_log "after kill $i: cell $(fm5_cell) (expected $cell), pid $(fm5_pid)"
  done
}

FUSION_RESTORE_HOOKS+=(fm5_cleanup)
case "${1:-check}" in
  check) cmd_check ;;
  plan) cmd_plan ;;
  push) fusion_screen_timeout_set; trap fusion_restore EXIT; cmd_push "${2:-20}" ;;
  tabs|strip|settings|saved|survive) fusion_screen_timeout_set; trap fusion_restore EXIT; "cmd_$1" ;;
  cleanup) fm5_cleanup ;;
  *) echo "usage: $0 [check | plan | push [N] | tabs | strip | settings | saved | survive | cleanup]" >&2; exit 2 ;;
esac

#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# FM-4 device round (contract §3.5 「DoD（Pixel 9）」): the text-menu entry and the share-sheet entry.
#
#   flavors/haipro/fusion/demo/fm4-entry.sh [check | menu | share | toggle | cleanup]
#
#   check    the two components' state, their query-activities answers, the saved group in the broker
#   menu     opens a text page; you select text and tap Taku; records the bar, the three actions, the stack (R12)
#   share    sends link / 1 image / 12 images / PDF / a 30 MiB file to the share card; records each card
#   toggle   policybus put processText=false share=false, polls query-activities until both are gone (R10, V6),
#            resets the port to its built-in table, polls until both are back
#   cleanup  deletes the saved items this script made (note "fm4-demo") and the staged files it pushed
#
# Evidence goes to evidence/fusion/FM-4/ (screenshots, dumpsys snippets, timings). One QA lane on the phone at a
# time; the phone is put back on exit (screen timeout, test items). It installs nothing and restarts nothing.
set -euo pipefail
. "$(dirname "$0")/_lib.sh"
FUSION_PR=FM-4
HAIPRO="python3 -B $FUSION_REPO/flavors/haipro/ota/haipro_hot.py"
PKG=org.agentos.agent
TEXT_ACT="$PKG/org.agentos.agent.home.fusion.entry.FusionProcessTextActivity"
SHARE_ACT="$PKG/org.agentos.agent.home.fusion.entry.FusionShareActivity"
DEMO_NOTE=fm4-demo

fm4_log() { echo "$(date +%H:%M:%S.%3N 2>/dev/null || date +%H:%M:%S) $*" | tee -a "$(fusion_evidence_dir)/timeline.txt"; }

fm4_foreground() { fusion_adb shell dumpsys activity activities | tr -d '\r' | sed -n 's/.*topResumedActivity=.* \([^ /]*\)\/.*/\1/p' | head -n 1; }

fm4_query() {  # $1 = PROCESS_TEXT | SEND
  if [ "$1" = PROCESS_TEXT ]; then
    fusion_adb shell cmd package query-activities -a android.intent.action.PROCESS_TEXT -t text/plain | tr -d '\r' | grep -c "$PKG/.*FusionProcessTextActivity" || true
  else
    fusion_adb shell cmd package query-activities -a android.intent.action.SEND -t text/plain | tr -d '\r' | grep -c "$PKG/.*FusionShareActivity" || true
  fi
}

fm4_cleanup() {
  local ids
  ids=$($HAIPRO fusion saved list --query "$DEMO_NOTE" --limit 50 2>/dev/null | python3 -c 'import json,sys
try: d=json.load(sys.stdin)
except Exception: sys.exit(0)
print(" ".join(i["id"] for i in d.get("items",[]) if i.get("kind")!="notebook"))' || true)
  [ -z "$ids" ] || $HAIPRO fusion saved delete $ids >/dev/null
  fusion_root "rm -rf /data/user/0/$PKG/cache/fusion-share/cli-* /data/local/tmp/fm4-*" >/dev/null 2>&1 || true
}

cmd_check() {
  fm4_log "components:"; fusion_adb shell dumpsys package "$PKG" | tr -d '\r' | grep -E "Fusion(ProcessText|Share)Activity" | head -n 4 | tee -a "$(fusion_evidence_dir)/timeline.txt" || true
  fm4_log "query-activities PROCESS_TEXT=$(fm4_query PROCESS_TEXT) SEND=$(fm4_query SEND)"
  $HAIPRO fusion saved list --limit 1 | tee "$(fusion_evidence_dir)/saved-list.json" >/dev/null && fm4_log "saved group answers"
  $HAIPRO fusion saved entry state | tee "$(fusion_evidence_dir)/entry-state.json"
}

cmd_menu() {
  local before
  fusion_adb shell am start -a android.intent.action.VIEW -d "https://example.com" >/dev/null
  before=$(fm4_foreground); fm4_log "foreground before: $before"
  echo "Select a sentence on the page and tap Taku in the text menu (or its ⋮). Press Enter when the bar shows."; read -r _
  fusion_shot menu-bar >/dev/null; fm4_log "bar shot"
  $HAIPRO fusion saved entry state | tee "$(fusion_evidence_dir)/menu-entry-state.json"
  echo "Tap 收藏 on the bar, then press Enter."; read -r _
  fusion_shot menu-saved >/dev/null
  $HAIPRO fusion saved list --kind text --limit 1 | tee "$(fusion_evidence_dir)/menu-saved.json"
  fm4_log "foreground after save: $(fm4_foreground) (R12: must be $before)"
  echo "Select again, tap Taku, then 翻译. Press Enter when the card shows."; read -r _
  fusion_shot menu-translate >/dev/null
  echo "Close the card (tap outside). Select again, tap Taku, then 问 Taku. Press Enter when the input bar shows."; read -r _
  fusion_shot menu-ask >/dev/null
  fm4_log "task stack:"; fusion_adb shell dumpsys activity activities | tr -d '\r' | grep -E "Fusion|\* Task\{" | head -n 20 | tee -a "$(fusion_evidence_dir)/timeline.txt"
}

cmd_share() {
  local dir; dir=$(fusion_evidence_dir)
  fusion_adb shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "https://example.com/essays/quiet-software" \
    --es android.intent.extra.SUBJECT "Quiet software" -n "$SHARE_ACT" >/dev/null
  sleep 1; fusion_shot share-link >/dev/null; $HAIPRO fusion saved entry state > "$dir/share-link-state.json"
  echo "Tap 收藏 (or type a note first). Press Enter."; read -r _
  for n in 1 12; do
    echo "Share $n photo(s) from Photos to Taku, check the card (12: 「只取前 10 个」). Press Enter."; read -r _
    fusion_shot "share-images-$n" >/dev/null
  done
  echo "Share a PDF from Files and a file from WeChat to Taku. Press Enter after each card."; read -r _; fusion_shot share-pdf >/dev/null
  read -r _; fusion_shot share-wechat >/dev/null
  fusion_root "dd if=/dev/zero of=/sdcard/Download/fm4-30mib.bin bs=1048576 count=30 2>/dev/null" || true
  echo "Share Download/fm4-30mib.bin to Taku (expect 「1 个超过 25 MB，已跳过」). Press Enter."; read -r _
  fusion_shot share-30mib >/dev/null; fusion_root "rm -f /sdcard/Download/fm4-30mib.bin" || true
}

cmd_toggle() {
  local t0 i
  t0=$(date +%s)
  local off="$(fusion_evidence_dir)/fusion.entry.params-off.json"
  python3 - "$FUSION_REPO/spec/live-policy/tables/fusion.entry.params.json" "$off" <<'PY'
import json, sys
table = json.load(open(sys.argv[1], encoding="utf-8"))
table["params"].update(processText=False, share=False)
table.setdefault("meta", {})["note"] = "FM-4 demo: both entries off"
json.dump(table, open(sys.argv[2], "w", encoding="utf-8"), ensure_ascii=False, indent=2)
PY
  $HAIPRO live policybus put "$off" --note fm4-demo | tee -a "$(fusion_evidence_dir)/timeline.txt" || \
    { fusion_die "policy push failed"; return 1; }
  for i in $(seq 1 30); do
    if [ "$(fm4_query PROCESS_TEXT)" = 0 ] && [ "$(fm4_query SEND)" = 0 ]; then fm4_log "both gone after $(( $(date +%s) - t0 )) s"; break; fi
    sleep 1
  done
  echo "Open the share sheet and a text menu by hand: Taku must be absent (V6: share sheet caching). Press Enter."; read -r _
  fusion_shot toggle-off-share >/dev/null
  $HAIPRO live policybus reset --id fusion.entry.params | tee -a "$(fusion_evidence_dir)/timeline.txt" || fm4_log "reset by hand: haipro live policybus reset --id fusion.entry.params"
  t0=$(date +%s)
  for i in $(seq 1 30); do
    if [ "$(fm4_query PROCESS_TEXT)" = 1 ] && [ "$(fm4_query SEND)" = 1 ]; then fm4_log "both back after $(( $(date +%s) - t0 )) s"; break; fi
    sleep 1
  done
}

FUSION_RESTORE_HOOKS+=(fm4_cleanup)
case "${1:-check}" in
  check) cmd_check ;;
  menu|share|toggle) fusion_screen_timeout_set; trap fusion_restore EXIT; "cmd_$1" ;;
  cleanup) fm4_cleanup ;;
  *) echo "usage: $0 [check | menu | share | toggle | cleanup]" >&2; exit 2 ;;
esac

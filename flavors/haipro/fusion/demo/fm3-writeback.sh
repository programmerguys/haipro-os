#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# FM-3 device script (contract §3.4 "DoD（Pixel 9）"), for the QA ③ lane. Not run by the author.
#   flavors/haipro/fusion/demo/fm3-writeback.sh probe        # V3/V4: focus a field in the front app first
#   flavors/haipro/fusion/demo/fm3-writeback.sh round TEXT   # register a draft for the front app, insert it, time it
#   flavors/haipro/fusion/demo/fm3-writeback.sh clear        # discard every test draft (also runs on exit)
# Raw output goes to evidence/fusion/FM-3/. It never sends anything: insert only fills the focused field, exactly
# like the card's 「插入」; the message count in the target app must stay the same (DoD item 8).
set -euo pipefail
. "$(dirname "$0")/_lib.sh"
FUSION_PR=FM-3
FIELD=(python3 -B "$FUSION_REPO/flavors/haipro/fusion/cli/field.py")

fm3_clear() { "${FIELD[@]}" clear >/dev/null; }
FUSION_RESTORE_HOOKS+=(fm3_clear)

front_package() {
  fusion_root "dumpsys activity activities | sed -n 's/.*topResumedActivity=.* \\([A-Za-z0-9_.]*\\)\\/.*/\\1/p' | head -n 1" | tr -d '\r'
}

case "${1:-}" in
  probe)
    pkg=$(front_package)
    [ -n "$pkg" ] || fusion_die "no resumed activity"
    out="$(fusion_evidence_dir)/probe-$pkg-$(date +%s).json"
    draft=$("${FIELD[@]}" propose --pkg "$pkg" --text "probe" | python3 -c 'import json,sys; print(json.load(sys.stdin)["draft"]["draftId"])')
    "${FIELD[@]}" probe "$draft" | tee "$out"
    "${FIELD[@]}" discard "$draft" >/dev/null
    fusion_shot "probe-$pkg" >/dev/null
    ;;
  round)
    text="${2:?usage: fm3-writeback.sh round TEXT}"
    fusion_screen_timeout_set
    trap fusion_restore EXIT
    pkg=$(front_package)
    draft=$("${FIELD[@]}" propose --pkg "$pkg" --text "$text" | python3 -c 'import json,sys; print(json.load(sys.stdin)["draft"]["draftId"])')
    sleep 2
    fusion_shot "card-$draft" >/dev/null
    start=$(python3 -c 'import time; print(int(time.time()*1000))')
    "${FIELD[@]}" insert "$draft" --wait-ms 14000 | tee "$(fusion_evidence_dir)/insert-$draft.json"
    end=$(python3 -c 'import time; print(int(time.time()*1000))')
    echo "{\"draftId\":\"$draft\",\"pkg\":\"$pkg\",\"tapToReadbackMs\":$((end - start))}" >> "$(fusion_evidence_dir)/timings.jsonl"
    fusion_shot "after-$draft" >/dev/null
    ;;
  clear) fm3_clear ;;
  *) sed -n '3,8p' "$0"; exit 2 ;;
esac

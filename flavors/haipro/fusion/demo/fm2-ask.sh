#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# FM-2 device round (contract §3.3 "DoD (Pixel 9)"): side-key in-place ask. Operator-driven: the side key's release is
# only visible to the broker for a physical press (an injected KEYCODE_POWER never reaches the input device), so each
# step asks the operator to press, then records what the broker and Home saw. Evidence: evidence/fusion/FM-2/.
#
#   flavors/haipro/fusion/demo/fm2-ask.sh v2 [N]     # V2: power key device + edge latency, N presses (default 20)
#   flavors/haipro/fusion/demo/fm2-ask.sh v8         # V8: one side-key invocation, Home's facts and label
#   flavors/haipro/fusion/demo/fm2-ask.sh state      # broker sidekey state + Home fusion/state (ask)
#
# Nothing here installs, reboots or restarts anything; the screen timeout is put back to 60000 on exit.
set -euo pipefail
. "$(dirname "$0")/_lib.sh"
FUSION_PR=FM-2
trap fusion_restore EXIT

# One broker call through the broker's own client as root (flavors/haipro/fusion/cli/feed.py Device).
fm2_broker() {
  python3 -B - "$FUSION_REPO" "${FUSION_SERIAL:=$(fusion_serial)}" "$1" <<'PY'
import json, pathlib, sys
repo, serial, action = sys.argv[1], sys.argv[2], sys.argv[3]
sys.path.insert(0, str(pathlib.Path(repo) / "flavors" / "haipro"))
from fusion.cli import feed
print(json.dumps(feed.Device(serial).call({"op": "haipro", "action": action}), ensure_ascii=False))
PY
}

fm2_home_state() {
  fusion_root "content call --uri content://org.agentos.agent.home-assistant --method fusion/state --arg '{}'"
}

fm2_state() {
  local out
  out="$(fusion_evidence_dir)/state-$(date +%H%M%S).txt"
  { echo "## fusion/sidekey/state"; fm2_broker fusion/sidekey/state; echo; echo "## Home fusion/state"; fm2_home_state; } | tee "$out"
}

# V2: which node, and how long from the physical edge to the broker's edge (getevent's kernel stamp vs downAt/upAt).
fm2_v2() {
  local n="${1:-20}" dir log
  dir=$(fusion_evidence_dir)
  log="$dir/v2-getevent.txt"
  fm2_broker fusion/sidekey/state | tee "$dir/v2-state-before.json"
  echo "Press and release the side key briefly $n times (not long enough to open the assistant)."
  fusion_adb shell "getevent -lt" > "$log" &
  local ge=$!
  local seen=0 last=-1 cur
  : > "$dir/v2-edges.jsonl"
  while [ "$seen" -lt $((n * 2)) ]; do
    cur=$(fm2_broker fusion/sidekey/state)
    local edge
    edge=$(printf '%s' "$cur" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("edge",-1))')
    if [ "$edge" != "$last" ]; then echo "$cur" >> "$dir/v2-edges.jsonl"; last=$edge; seen=$((seen + 1)); fi
  done
  kill "$ge" 2>/dev/null || true
  echo "edges: $dir/v2-edges.jsonl; kernel events: $log (KEY_POWER lines). Compare per edge for the latency table."
}

fm2_v8() {
  echo "Open WeChat (or Feishu, or a browser page), then long-press the side key and keep the bar open."
  read -r -p "Press Enter once the bar is up… " _
  fusion_shot v8-bar >/dev/null
  fm2_state
  fusion_adb shell input keyevent KEYCODE_BACK
}

fusion_screen_timeout_set
case "${1:-state}" in
  v2) fm2_v2 "${2:-20}" ;;
  v8) fm2_v8 ;;
  state) fm2_state ;;
  *) echo "usage: $0 v2 [N] | v8 | state" >&2; exit 2 ;;
esac

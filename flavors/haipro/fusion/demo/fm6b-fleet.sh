#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Fusion FM-6B device script (contract §3.8 "DoD (Pixel 9 + Mac mini)"): the Mac Agent fleet widget and the Mac
# approval round trip. One step per subcommand, so QA ③ runs them in order and keeps the evidence:
#
#   fm6b-fleet.sh status            fusion/fleet/status (the widget's data, open asks, hand-off readiness)
#   fm6b-fleet.sh place             put the widget on home page 0 (4×2) through HomeLayoutProvider; prints its appWidgetId
#   fm6b-fleet.sh resize ID X Y     resize it (2 2 / 4 2 are the two sizes the contract checks)
#   fm6b-fleet.sh shot NAME         screenshot into evidence/fusion/FM-6B/ (compare e3 / e4 with audit_sheet.py)
#   fm6b-fleet.sh tap               what a widget tap sends; then checks the top activity is still Home (frame e4)
#   fm6b-fleet.sh asks [N] [SECS]   waits for N new asks (default 1) and prints, per ask, the delivery time
#                                   (phone askedAt − Mac sentAt; both clocks NTP-synced) as one CSV line each
#   fm6b-fleet.sh widget            Home's side: fusion/state → fleet (enabled, placed, drawn, model)
#   fm6b-fleet.sh restore ID        remove the widget it placed, put the screen timeout back
#
# The Mac side (switching one runner to "acpPermission": "ask", starting a run that asks, putting it back) is done on
# the Mac by the person running QA ③; this script never touches the Mac. Answering from the phone goes through
# fusion/task/answer (FM-1's group): until FM-1 is on the phone, step 3 of the device DoD stops at "the card appears".
set -euo pipefail
. "$(dirname "$0")/_lib.sh"
FUSION_PR=FM-6B
PROVIDER="org.agentos.agent/org.agentos.agent.home.fusion.fleet.FleetWidgetProvider"
LAYOUT_URI="content://org.agentos.agent.home-layout"
ASSISTANT_URI="content://org.agentos.agent.home-assistant"

# One haipro action as root (the broker's own client, like `haipro fusion feed`); prints the JSON result.
fleet_call() {
  python3 - "$FUSION_REPO" "${FUSION_SERIAL:=$(fusion_serial)}" "$1" <<'PY'
import importlib.util, json, pathlib, sys
repo, serial, request = pathlib.Path(sys.argv[1]), sys.argv[2], json.loads(sys.argv[3])
spec = importlib.util.spec_from_file_location("fusion_feed", repo / "flavors/haipro/fusion/cli/feed.py")
feed = importlib.util.module_from_spec(spec)
spec.loader.exec_module(feed)
print(json.dumps(feed.Device(serial).call(request), ensure_ascii=False))
PY
}

case "${1:-}" in
  status) fleet_call '{"action":"fusion/fleet/status"}' | python3 -m json.tool ;;
  place)
    fusion_adb shell content call --uri "$LAYOUT_URI" --method widgets/add \
      --arg "'{\"provider\":\"$PROVIDER\",\"page\":0,\"index\":0,\"spanX\":4,\"spanY\":2}'" ;;
  resize)
    fusion_adb shell content call --uri "$LAYOUT_URI" --method widgets/resize \
      --arg "'{\"appWidgetId\":${2:?appWidgetId},\"spanX\":${3:?spanX},\"spanY\":${4:?spanY}}'" ;;
  shot) fusion_shot "${2:?usage: shot NAME}" ;;
  tap)
    fusion_adb shell am start -n org.agentos.agent/org.agentos.agent.home.HomeActivity \
      -a org.agentos.agent.home.fusion.fleet.OPEN --ez org.agentos.agent.home.fusion.fleet.OPEN_STRIP true
    sleep 1
    top=$(fusion_adb shell dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity' | tr -d '\r')
    echo "$top"
    case "$top" in *org.agentos.agent/org.agentos.agent.home.HomeActivity*) echo "ok: Home stays on top" ;; *) echo "FAIL: not Home" >&2; exit 1 ;; esac ;;
  asks)
    want="${2:-1}" deadline=$(( $(date +%s) + ${3:-900} )) seen=""
    echo "askId,taskId,node,deliveryMs,text"
    while [ "$want" -gt 0 ] && [ "$(date +%s)" -lt "$deadline" ]; do
      json=$(fleet_call '{"action":"fusion/fleet/status"}')
      while IFS= read -r line; do
        id="${line%%,*}"
        case " $seen " in *" $id "*) continue ;; esac
        seen="$seen $id"; want=$((want - 1)); echo "$line"
      done < <(printf '%s' "$json" | python3 -c '
import json, sys
for a in json.load(sys.stdin)["asks"]:
    sent = a.get("sentAt", 0)
    print("{},{},{},{},{}".format(a["askId"], a["taskId"], a["nodeId"], a["askedAt"] - sent if sent else "", a["text"].replace(",", " ")))')
      sleep 1
    done ;;
  widget) fusion_adb shell content call --uri "$ASSISTANT_URI" --method fusion/state ;;
  restore)
    [ -z "${2:-}" ] || fusion_adb shell content call --uri "$LAYOUT_URI" --method widgets/remove --arg "'{\"appWidgetId\":$2}'"
    fusion_restore ;;
  *) sed -n '2,21p' "$0" >&2; exit 2 ;;
esac

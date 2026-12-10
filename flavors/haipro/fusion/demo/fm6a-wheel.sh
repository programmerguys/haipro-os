#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# FM-6A device round (contract §3.7 「DoD（Pixel 9）」): the hold wheel, driven the way a finger drives it, by
# replaying the navigation-handle hold through gesture/event (the Launcher's own protocol).
#
#   flavors/haipro/fusion/demo/fm6a-wheel.sh [check | shot | hit [N] | back [N] | arcs [N] | recommend [N] | release KEY]
#
#   check        the wheel's fusion/state, the layout a hold would get on the desktop / in an app / a browser / a mail
#                app, and where the five keys are on this screen
#   shot         one hold where the phone is now, a screenshot once the keys are in, then cancel (nothing is sent):
#                run it in a browser for frame e2 and on Taku's desktop for frame e1
#   hit [N]      N holds per key (default 10): slide from the handle to the key, read holdKey, cancel. 5 × N hits.
#   back [N]     N holds (default 10): slide to a key, back down to empty space, read holdKey / holdZone, cancel
#   arcs [N]     N holds per arc (default 20): slide to Cancel / Keep talking, read holdZone and holdKey, cancel
#   recommend [N] N recommendations (default 20) for the page facts in FM6A_APP / FM6A_TITLE / FM6A_TEXT: the delay
#                of each and whether it counted (the wheel's own rule: in time, a known item)
#   release KEY  ONE real release on KEY (ask shot rec save tr): it does what the key does. ask / shot / rec SEND A
#                MESSAGE to the main conversation, so say something disposable first or use save / tr.
#
# hit, back and arcs end every hold with cancel, so they send nothing: a hit is the key the session publishes
# (holdKey) while the finger is on it, which is exactly what a release would run. Evidence goes to
# evidence/fusion/FM-6A/. One QA lane on the phone at a time; it installs nothing and restarts nothing.
set -euo pipefail
. "$(dirname "$0")/_lib.sh"
FUSION_PR=FM-6A
PKG=org.agentos.agent
PROVIDER="content://$PKG.home-assistant"
OVERLAY="$PKG/$PKG.home.assistant.AssistantOverlayActivity"
KEYS=(ask shot rec save tr)

fm6a_log() { echo "$(date +%H:%M:%S) $*" | tee -a "$(fusion_evidence_dir)/timeline.txt"; }

# fm6a_call METHOD [JSON]: one provider call as the adb shell (a trusted caller); prints the result object.
fm6a_call() {
  local method="$1" arg="${2:-}" raw
  if [ -n "$arg" ]; then raw=$(fusion_adb shell "content call --uri $PROVIDER --method $method --arg '$arg'" | tr -d '\r')
  else raw=$(fusion_adb shell "content call --uri $PROVIDER --method $method" | tr -d '\r'); fi
  python3 -c 'import json,re,sys
raw=sys.argv[1]
m=re.search(r"result=(\{.*\})\}\]\s*$", raw, re.S)
if not m: sys.exit("fm6a: no result in: "+raw[:200])
out=json.loads(m.group(1))
if not out.get("ok"): sys.exit("fm6a: %s %s" % (out.get("code"), out.get("message")))
print(json.dumps(out.get("result")))' "$raw"
}

fm6a_get() { python3 -c 'import json,sys
v=json.loads(sys.argv[1])
for k in sys.argv[2].split("."):
    v=v.get(k) if isinstance(v,dict) else None
print("null" if v is None else v)' "$1" "$2"; }

# SystemClock.uptimeMillis() as the shell can read it: the kernel's monotonic clock (root), else time since boot,
# which is the same number on a phone that has not slept since it booted.
fm6a_uptime() {
  local ns
  ns=$(fusion_root "sed -n 's/^now at \\([0-9]*\\) nsecs\$/\\1/p' /proc/timer_list 2>/dev/null | head -n 1" 2>/dev/null | tr -d '\r' || true)
  if [ -n "$ns" ]; then echo $(( ns / 1000000 )); return 0; fi
  fusion_adb shell "awk '{printf \"%d\", \$1 * 1000}' /proc/uptime" | tr -d '\r'
}

fm6a_size() { fusion_adb shell wm size | tr -d '\r' | sed -n 's/.*: \([0-9]*\)x\([0-9]*\).*/\1 \2/p' | tail -n 1; }

# The gesture in progress.
FM6A_ID=""; FM6A_SEQ=0; FM6A_W=0; FM6A_H=0

fm6a_event() {  # ACTION [X Y]
  FM6A_SEQ=$((FM6A_SEQ + 1))
  local body="\"id\":\"$FM6A_ID\",\"action\":\"$1\",\"sequence\":$FM6A_SEQ,\"time\":$(fm6a_uptime)"
  [ $# -lt 3 ] || body="$body,\"x\":$2,\"y\":$3,\"width\":$FM6A_W,\"height\":$FM6A_H"
  fm6a_call gesture/event "{$body}" >/dev/null
}

# Starts a hold the way the navigation handle does: prepare, then the hold page, which activates it.
fm6a_begin() {
  read -r FM6A_W FM6A_H <<<"$(fm6a_size)"
  FM6A_ID="fm6a-$(date +%s)-$RANDOM"; FM6A_SEQ=0
  fm6a_call gesture/event "{\"id\":\"$FM6A_ID\",\"action\":\"prepare\",\"source\":\"system\",\"time\":$(fm6a_uptime)}" >/dev/null
  fusion_adb shell am start -n "$OVERLAY" --es mode voice --es gestureId "$FM6A_ID" >/dev/null
  # The finger rests on the handle; the keys start 120 ms after the arcs and are all in by ~550 ms.
  fm6a_event move $((FM6A_W / 2)) $((FM6A_H - 40))
  sleep 0.7
}

# Slides from where the finger is to X Y in a few steps (the Launcher sends a move at most every 50 ms).
fm6a_slide() {  # FROM_X FROM_Y TO_X TO_Y
  local i
  for i in 1 2 3 4 5 6; do
    fm6a_event move $(( $1 + ($3 - $1) * i / 6 )) $(( $2 + ($4 - $2) * i / 6 ))
    sleep 0.06
  done
}

fm6a_cancel() { [ -z "$FM6A_ID" ] || fm6a_event cancel || true; FM6A_ID=""; sleep 0.5; }

# fm6a_keys: "x y" per key, left to right, for this screen; from the wheel's own geometry.
fm6a_keys() {
  read -r FM6A_W FM6A_H <<<"$(fm6a_size)"
  python3 -c 'import json,sys
for k in json.loads(sys.argv[1])["keys"]: print(round(k["x"]), round(k["y"]))' \
    "$(fm6a_call fusion/act "{\"part\":\"wheel\",\"action\":\"keys\",\"width\":$FM6A_W,\"height\":$FM6A_H}")"
}

fm6a_state() { fm6a_call assistant/get '{"content":true}'; }

cmd_check() {
  local dir; dir=$(fusion_evidence_dir)
  fm6a_call fusion/state | tee "$dir/state.json"; echo
  for place in '"surface":"home"' '"surface":"app"' '"surface":"app","package":"com.android.chrome"' '"surface":"app","package":"com.google.android.gm"'; do
    fm6a_log "layout {$place} → $(fm6a_call fusion/act "{\"part\":\"wheel\",\"action\":\"layout\",$place}")"
  done
  fm6a_log "screen $(fm6a_size); keys: $(fm6a_keys | tr '\n' ';')"
}

cmd_shot() {
  fm6a_begin
  local hold; hold=$(fm6a_get "$(fm6a_call fusion/state)" wheel.hold.layout)
  fusion_shot "hold-$(date +%H%M%S)-${hold}" >/dev/null
  fm6a_log "hold screenshot: wheel layout $hold (null = only the two arcs)"
  fm6a_cancel
}

cmd_hit() {
  local n="${1:-10}" ok=0 total=0 index i xy x y got
  local positions=(); while IFS= read -r xy; do positions+=("$xy"); done < <(fm6a_keys)
  for index in 0 1 2 3 4; do
    read -r x y <<<"${positions[$index]}"
    for i in $(seq 1 "$n"); do
      fm6a_begin
      fm6a_slide $((FM6A_W / 2)) $((FM6A_H - 40)) "$x" "$y"
      got=$(fm6a_get "$(fm6a_state)" holdKey)
      total=$((total + 1)); [ "$got" != "${KEYS[$index]}" ] || ok=$((ok + 1))
      [ "$got" = "${KEYS[$index]}" ] || fm6a_log "MISS key ${KEYS[$index]} run $i: holdKey=$got"
      fm6a_cancel
    done
  done
  fm6a_log "hit: $ok / $total"
  [ "$ok" = "$total" ]
}

cmd_back() {
  local n="${1:-10}" ok=0 i x y state
  read -r x y <<<"$(fm6a_keys | sed -n 4p)"
  for i in $(seq 1 "$n"); do
    fm6a_begin
    fm6a_slide $((FM6A_W / 2)) $((FM6A_H - 40)) "$x" "$y"
    fm6a_slide "$x" "$y" $((FM6A_W / 2)) $((FM6A_H - 40))
    state=$(fm6a_state)
    if [ "$(fm6a_get "$state" holdKey)" = null ] && [ "$(fm6a_get "$state" holdZone)" = none ]; then ok=$((ok + 1))
    else fm6a_log "run $i: holdKey=$(fm6a_get "$state" holdKey) holdZone=$(fm6a_get "$state" holdZone)"; fi
    fm6a_cancel
  done
  fm6a_log "back to empty space: $ok / $n would be a plain send"
  [ "$ok" = "$n" ]
}

cmd_arcs() {
  local n="${1:-20}" i state arc x y ok
  read -r FM6A_W FM6A_H <<<"$(fm6a_size)"
  # Middles of the two arcs on the 412 dp board (VoiceArcs label anchors), scaled to this screen.
  for arc in cancel keeptalking; do
    ok=0
    if [ "$arc" = cancel ]; then x=$((FM6A_W * 83 / 412)); else x=$((FM6A_W * 329 / 412)); fi
    y=$((FM6A_H - FM6A_W * 193 / 412))
    for i in $(seq 1 "$n"); do
      fm6a_begin
      fm6a_slide $((FM6A_W / 2)) $((FM6A_H - 40)) "$x" "$y"
      state=$(fm6a_state)
      if [ "$(fm6a_get "$state" holdZone)" = "$arc" ] && [ "$(fm6a_get "$state" holdKey)" = null ]; then ok=$((ok + 1))
      else fm6a_log "$arc run $i: holdZone=$(fm6a_get "$state" holdZone) holdKey=$(fm6a_get "$state" holdKey)"; fi
      fm6a_cancel
    done
    fm6a_log "$arc: $ok / $n (the arc answers, no key does)"
  done
}

cmd_recommend() {
  local n="${1:-20}" i out dir; dir=$(fusion_evidence_dir)
  local app="${FM6A_APP:-Chrome}" title="${FM6A_TITLE:-Quiet software}" text="${FM6A_TEXT:-Most assistants compete for attention. The quiet one waits until you reach for it.}"
  : > "$dir/recommend.jsonl"
  for i in $(seq 1 "$n"); do
    out=$(fm6a_call fusion/act "$(python3 -c 'import json,sys
print(json.dumps({"part":"wheel","action":"recommend","app":sys.argv[1],"title":sys.argv[2],"text":sys.argv[3]}))' "$app" "$title" "$text")")
    echo "$out" >> "$dir/recommend.jsonl"
    sleep 1
  done
  python3 - "$dir/recommend.jsonl" <<'PY' | tee -a "$dir/timeline.txt"
import json, sys
rows = [json.loads(line) for line in open(sys.argv[1], encoding="utf-8") if line.strip()]
times = sorted(r["elapsedMs"] for r in rows)
def pct(p): return times[min(len(times) - 1, int(round(p * (len(times) - 1))))] if times else None
counted = sum(1 for r in rows if r["phase"] == "recommended")
late = sum(1 for r in rows if r["elapsedMs"] > r["waitMs"] and r["phase"] == "recommended")
print(f"recommend: n={len(rows)} p50={pct(.5)} ms p95={pct(.95)} ms; counted {counted}; counted although late {late} (must be 0)")
print("phases:", {p: sum(1 for r in rows if r["phase"] == p) for p in sorted({r["phase"] for r in rows})})
PY
}

cmd_release() {
  local key="${1:?usage: release KEY (ask shot rec save tr)}" index=-1 i x y
  for i in 0 1 2 3 4; do [ "${KEYS[$i]}" != "$key" ] || index=$i; done
  [ "$index" -ge 0 ] || { fusion_die "unknown key $key"; return 1; }
  read -r x y <<<"$(fm6a_keys | sed -n "$((index + 1))p")"
  fm6a_begin
  fm6a_slide $((FM6A_W / 2)) $((FM6A_H - 40)) "$x" "$y"
  fm6a_log "holdKey before release: $(fm6a_get "$(fm6a_state)" holdKey)"
  fm6a_event end; FM6A_ID=""
  sleep 1
  fusion_shot "release-$key" >/dev/null
  fm6a_log "lastRelease: $(fm6a_get "$(fm6a_call fusion/state)" wheel.lastRelease)"
}

FUSION_RESTORE_HOOKS+=(fm6a_cancel)
case "${1:-check}" in
  check) cmd_check ;;
  shot) fusion_screen_timeout_set; trap fusion_restore EXIT; cmd_shot ;;
  hit|back|arcs|recommend|release) fusion_screen_timeout_set; trap fusion_restore EXIT; "cmd_$1" "${@:2}" ;;
  *) echo "usage: $0 [check | shot | hit [N] | back [N] | arcs [N] | recommend [N] | release KEY]" >&2; exit 2 ;;
esac

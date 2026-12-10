#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Live-OS A2 device demo: the -1 page keyboard focus policy, swapped live (spec §1.8, §5.3).
#
#   baseline   no table file: N taps, keyboard up at +0.3 s and +2 s every time
#   act1       pin the pre-#143 table: the keyboard flashes on every tap (5/5); trace shows grant→revoke in ms
#   act2       push the fixed table (same pid, no restart): N taps all keep the keyboard; then --samples
#              deliveries to measure rename → applied (receipt appliedAtMs, device clock) and applyMicros
#   act3       push the pre-#143 table without pin: ≤ 2 flashes, then IME_FLAP reverts it; third tap works
#   malformed  push a broken table: receipt rejected + code, keyboard unchanged
#   restart    force-stop Home and reopen: committed table back; broken inbox → .last_good; both broken → built in
#   regress    #143 device checks: Home button closes the keyboard (automatic); lock / swipe away (prompted)
#   status     print the receipt;  trace  pull and decode the trace ring;  reset  remove the inbox table
#   all        baseline act1 act2 act3 malformed (restart and regress are separate: they disturb Home)
#
# Needs: adb with root (direct uid-0 adb, or `su 0`), TakuAgent with the embedded -1 page on (files/minus_one_surface), the -1 page
# on screen, and the screen position of its text field: --tap X,Y (or IME_DEMO_TAP=X,Y). The script never types
# text, so nothing can be sent as a turn. Raw data goes to --out (default .tmp-verify/ime-focus-demo/<stamp>/);
# copy the run you keep into the evidence folder named in docs/live-os/status/A2.md.
#
# Usage: flavors/haipro/liveos/demo/ime-focus-demo.sh [--serial S] [--tap X,Y] [--taps N] [--samples N]
#                                                     [--out DIR] COMMAND...
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
PKG=org.agentos.agent
ID=home.minusone.ime-focus
DIR=/data/user/0/$PKG/files/live_policy
NEW_TABLE="$REPO/spec/live-policy/tables/$ID.json"
OLD_TABLE="$REPO/spec/live-policy/fixtures/$ID.pre143.json"
STAGE=/data/local/tmp/ime-focus-demo

SERIAL="${HAIPRO_SERIAL:-${ANDROID_SERIAL:-}}"
TAP="${IME_DEMO_TAP:-}"
TAPS=20
SAMPLES=20
OUT=""
CMDS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --serial) SERIAL="$2"; shift 2 ;;
    --tap) TAP="$2"; shift 2 ;;
    --taps) TAPS="$2"; shift 2 ;;
    --samples) SAMPLES="$2"; shift 2 ;;
    --out) OUT="$2"; shift 2 ;;
    -h|--help) sed -n '3,24p' "$0"; exit 0 ;;
    *) CMDS+=("$1"); shift ;;
  esac
done
[ ${#CMDS[@]} -gt 0 ] || { sed -n '3,24p' "$0"; exit 2; }
OUT="${OUT:-$REPO/.tmp-verify/ime-focus-demo/$(date +%Y%m%d-%H%M%S)}"
mkdir -p "$OUT"
LOG="$OUT/demo.log"
ADB=(adb ${SERIAL:+-s "$SERIAL"})
JDK="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
JAVA="$JDK/bin/java"; [ -x "$JAVA" ] || JAVA=java
JAVAC="$JDK/bin/javac"; [ -x "$JAVAC" ] || JAVAC=javac

say() { printf '%s\n' "$*" | tee -a "$LOG" >&2; }
die() { say "FAIL: $*"; exit 1; }

# Runs stdin as a root sh script on the device (pushed as a file: no nested quoting).
root_sh() {
  local local_script="$OUT/.root.sh"
  cat > "$local_script"
  "${ADB[@]}" push "$local_script" "$STAGE.sh" >/dev/null
  "${ADB[@]}" shell "\$([ \"\$(id -u)\" = 0 ] || echo su 0) sh $STAGE.sh; rc=\$?; rm -f $STAGE.sh; exit \$rc"
}

need_tap() {
  [[ "$TAP" =~ ^[0-9]+,[0-9]+$ ]] || die "pass --tap X,Y (the -1 page text field on screen)"
}

pid() { "${ADB[@]}" shell pidof "$PKG" | tr -d '\r'; }
ime_shown() { "${ADB[@]}" shell dumpsys input_method | tr -d '\r' | grep -m1 -o 'mInputShown=[a-z]*' | cut -d= -f2; }
receipt() { root_sh <<EOF
cat $DIR/.status/$ID.json 2>/dev/null || echo '{}'
EOF
}

# Field of the receipt by dotted path ("lastOffer.result"); empty when absent.
receipt_get() {
  receipt | python3 -I -c '
import json, sys
d = json.load(sys.stdin)
for k in sys.argv[1].split("."):
    d = d.get(k) if isinstance(d, dict) else None
print("" if d is None else d)' "$1"
}

# Builds a table variant: SRC, seq, trial mode (auto|pin), note (makes the digest unique per run).
make_table() {
  python3 -I - "$1" "$2" "$3" "$4" <<'EOF'
import json, sys
src, seq, mode, note = sys.argv[1], int(sys.argv[2]), sys.argv[3], sys.argv[4]
t = json.load(open(src, encoding="utf-8"))
t.setdefault("meta", {})["note"] = note
t["bus"] = {"seq": seq, "origin": "demo:ime-focus-demo.sh", "trial": {"mode": mode}}
json.dump(t, sys.stdout, ensure_ascii=False)
EOF
}

# Renames LOCAL into the inbox the way the bus does (.tmp next to it, owner + label of the directory, mv).
# Prints the device wall clock in ms right before the rename.
put_table() {
  "${ADB[@]}" push "$1" "$STAGE.json" >/dev/null
  root_sh <<EOF | tr -d '\r' | sed -n 's/^RENAMED_MS=//p'
set -e
D=$DIR
[ -d "\$D" ] && [ ! -L "\$D" ] || { echo "NO_POLICY_DIR \$D" >&2; exit 3; }
T="\$D/.$ID.json.tmp"
cp $STAGE.json "\$T"
chown "\$(stat -c %u:%g "\$D")" "\$T"
chcon "\$(stat -c %C "\$D")" "\$T"
chmod 0600 "\$T"
ns=\$(date +%s%N)
mv -f "\$T" "\$D/$ID.json"
rm -f $STAGE.json
# Android's mksh does 32-bit arithmetic: epoch ns (or ms) overflow it, so drop the last six digits as text.
case "\$ns" in
  *[!0-9]*|'') echo "RENAMED_MS=\$(date +%s)000" ;;
  *) echo "RENAMED_MS=\${ns%??????}" ;;
esac
EOF
}

# Waits until the receipt's lastOffer names DIGEST (or 3 s); prints result, appliedAtMs, applyMicros, code.
await_offer() {
  local digest="$1" i
  for i in $(seq 1 30); do
    local line
    line="$(receipt | python3 -I -c '
import json, sys
d = json.load(sys.stdin); o = d.get("lastOffer") or {}; a = d.get("active") or {}
if o.get("digest") == sys.argv[1] or (o.get("result") == "rejected" and sys.argv[1] == "-"):
    print(o.get("result"), a.get("appliedAtMs"), a.get("applyMicros"), o.get("code") or "-", o.get("atMs"))' "$digest")"
    [ -n "$line" ] && { echo "$line"; return 0; }
    sleep 0.1
  done
  return 1
}

# The digest a host will compute for a table file (the kernel's own lint).
digest_of() {
  "$JAVA" -cp "$(kernel_classes)" com.haipro.live.policy.PolicyCli lint --spec "$REPO/spec/live-policy" "$1" \
    | python3 -I -c 'import json, sys; print(json.load(sys.stdin)["results"][0]["digest"])'
}

KERNEL_OUT=""
kernel_classes() {
  if [ -z "$KERNEL_OUT" ]; then
    KERNEL_OUT="$OUT/.kernel"
    mkdir -p "$KERNEL_OUT"
    local sources=()
    while IFS= read -r src; do sources+=("$src"); done < <(find "$REPO/system/live-kernel/java/com/haipro/live/policy" -name '*.java')
    nice -n 10 "$JAVAC" --release 17 -d "$KERNEL_OUT" "${sources[@]}" >/dev/null
  fi
  echo "$KERNEL_OUT"
}

# One tap on the field: keyboard state at +0.3 s and +2 s, then BACK to close it if it stayed up.
tap_once() {
  local x="${TAP%,*}" y="${TAP#*,}" a b
  "${ADB[@]}" shell input tap "$x" "$y"
  sleep 0.3; a="$(ime_shown)"
  sleep 1.7; b="$(ime_shown)"
  # Re-read before BACK: a BACK after the keyboard closed on its own leaves the -1 page for page 0.
  [ "$b" = true ] && [ "$(ime_shown)" = true ] && { "${ADB[@]}" shell input keyevent 4; sleep 0.8; }
  echo "$a $b"
}

taps() {
  local name="$1" n="$2" expect="$3" ok=0 i r
  need_tap
  for i in $(seq 1 "$n"); do
    r="$(tap_once)"
    printf '%s\t%s\t%s\n' "$i" "${r% *}" "${r#* }" >> "$OUT/$name.taps.tsv"
    if [ "$expect" = stays ] && [ "$r" = "true true" ]; then ok=$((ok + 1)); fi
    if [ "$expect" = flashes ] && [ "${r#* }" != true ]; then ok=$((ok + 1)); fi
    sleep 1
  done
  say "$name: $ok/$n taps $expect"
  echo "$ok"
}

cmd_reset() {
  root_sh <<EOF
rm -f $DIR/$ID.json
EOF
  sleep 0.3
  say "reset: inbox removed; active source = $(receipt_get active.source)"
}

cmd_status() { receipt | tee "$OUT/receipt-$(date +%H%M%S).json"; }

cmd_trace() {
  local f
  f="$OUT/trace-$(date +%H%M%S).ring"
  root_sh <<EOF > /dev/null
cp $DIR/.trace/$ID.ring $STAGE.ring && chmod 0644 $STAGE.ring
EOF
  "${ADB[@]}" pull "$STAGE.ring" "$f" >/dev/null
  "${ADB[@]}" shell rm -f "$STAGE.ring"
  python3 -I - "$f" "$REPO/spec/live-policy/ports/$ID.json" <<'EOF' | tee "$f.txt"
import json, struct, sys
port = json.load(open(sys.argv[2], encoding="utf-8"))
# PortSpec numbers events and ops in key-sorted order (independent of how the file orders them); states as listed.
EVENTS = sorted(port["events"])
OPS = sorted(port["ops"])
STATES = port["states"]
b = open(sys.argv[1], "rb").read()
assert b[:8] == b"HPTRACE1", "not a trace ring"
cap, = struct.unpack_from("<i", b, 16); written, = struct.unpack_from("<q", b, 24)
rows, last_grant = [], None
for n in range(max(0, written - cap), written):
    off = 64 + (n % cap) * 32
    if b[off + 29] != (n // cap) % 255: continue
    t, ops, flags, arg, rule = struct.unpack_from("<qqiih", b, off)
    ev, before, after = b[off + 26], b[off + 27], b[off + 28]
    seq, = struct.unpack_from("<H", b, off + 30)
    names = [OPS[i] for i in range(len(OPS)) if ops >> i & 1]
    gap = ""
    if "grantEmbeddedFocus" in names: last_grant = t
    if "revokeEmbeddedFocus" in names and last_grant is not None: gap = f"  grant→revoke {(t - last_grant) / 1e6:.1f} ms"
    evn = "SWITCH" if ev == 255 else EVENTS[ev] if ev < len(EVENTS) else ev
    st = lambda s: "-" if s == 255 else STATES[s] if s < len(STATES) else s
    print(f"{n:6d} {t / 1e6:14.3f} ms seq={seq:<5d} {evn}({arg}) {st(before)}→{st(after)} rule={rule} ops={','.join(names) or '-'}{gap}")
EOF
}

cmd_baseline() {
  cmd_reset
  local p0; p0="$(pid)"
  local ok; ok="$(taps baseline "$TAPS" stays)"
  [ "$(pid)" = "$p0" ] || say "baseline: pid changed ($p0 → $(pid))"
  [ "$ok" = "$TAPS" ] || say "baseline: expected $TAPS/$TAPS"
}

STAMP="$(date +%s)"
SEQ=$((STAMP * 100))
# Bumps SEQ in the calling shell; never call it as $(next_seq): a subshell's increment is lost and every push repeats
# the same seq (the bus then ignores it as not newer).
next_seq() { SEQ=$((SEQ + 1)); }

push() { # name src mode
  local f="$OUT/$1.json" seq; next_seq; seq="$SEQ"
  make_table "$2" "$seq" "$3" "ime-focus-demo $STAMP $1 $seq" > "$f"
  local digest; digest="$(digest_of "$f")"
  local renamed; renamed="$(put_table "$f")"
  local offer; offer="$(await_offer "$digest")" || die "$1: no receipt for $digest"
  local result applied micros code _at
  read -r result applied micros code _at <<< "$offer"
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$1" "$seq" "$result" "$code" "$renamed" "$applied" "$micros" >> "$OUT/deliveries.tsv"
  say "$1: seq $seq $result $code  rename→applied $((applied - renamed)) ms, applyMicros $micros"
}

cmd_act1() {
  local p0; p0="$(pid)"
  push act1-old-pin "$OLD_TABLE" pin
  local ok; ok="$(taps act1 5 flashes)"
  [ "$ok" = 5 ] || say "act1: expected 5/5 flashes"
  [ "$(pid)" = "$p0" ] || say "act1: pid changed"
  cmd_trace >/dev/null
}

cmd_act2() {
  local p0; p0="$(pid)"
  push act2-new "$NEW_TABLE" auto
  local ok; ok="$(taps act2 "$TAPS" stays)"
  [ "$ok" = "$TAPS" ] || say "act2: expected $TAPS/$TAPS"
  local i
  for i in $(seq 1 "$SAMPLES"); do push "act2-sample-$i" "$NEW_TABLE" auto; sleep 0.2; done
  if [ "$(pid)" = "$p0" ]; then say "act2: same pid $p0, no restart"; else say "act2: pid changed ($p0 → $(pid))"; fi
  python3 -I - "$OUT/deliveries.tsv" <<'EOF' | tee -a "$LOG"
import statistics, sys
lat, mic = [], []
for line in open(sys.argv[1]):
    name, seq, result, code, renamed, applied, micros = line.rstrip("\n").split("\t")
    if name.startswith("act2-sample-") and result == "applied":
        lat.append(int(applied) - int(renamed)); mic.append(int(micros))
def pct(v, p):
    v = sorted(v); return v[min(len(v) - 1, int(round(p / 100 * (len(v) - 1))))]
if lat:
    print(f"act2 rename→applied n={len(lat)} p50={pct(lat, 50)} ms p95={pct(lat, 95)} ms max={max(lat)} ms; "
          f"applyMicros p50={pct(mic, 50)} p95={pct(mic, 95)}")
EOF
  # Use the table once so its trial starts, then let it commit before act 3.
  taps act2-commit 1 stays >/dev/null
  sleep 3.5
  say "act2: active state $(receipt_get active.state)"
}

cmd_act3() {
  push act3-old-auto "$OLD_TABLE" auto
  local r i
  for i in 1 2 3; do
    r="$(tap_once)"
    printf '%s\t%s\n' "$i" "$r" >> "$OUT/act3.taps.tsv"
    say "act3 tap $i: keyboard at +0.3 s/+2 s = $r; lastOffer $(receipt_get lastOffer.result) $(receipt_get lastOffer.code)"
    sleep 1
  done
  if [ "$(receipt_get lastOffer.result)" = reverted ] && [ "$(receipt_get lastOffer.code)" = IME_FLAP ]; then
    say "act3: reverted IME_FLAP"
  else
    say "act3: expected reverted IME_FLAP"
  fi
  if [ "$r" = "true true" ]; then say "act3: third tap keeps the keyboard"; else say "act3: third tap did not keep the keyboard"; fi
  cmd_trace >/dev/null
}

cmd_malformed() {
  local f="$OUT/malformed.json"
  printf '{"schema":"haipro.policy/1","id":"%s","kind":"fsm","fsm":{"states":["IDLE"]' "$ID" > "$f"
  put_table "$f" >/dev/null
  local offer; offer="$(await_offer -)" || die "malformed: no receipt"
  say "malformed: $offer"
  local ok; ok="$(taps malformed 3 stays)"
  [ "$ok" = 3 ] || say "malformed: keyboard behaviour changed"
}

home() { "${ADB[@]}" shell input keyevent 3; sleep 2; }

cmd_restart() {
  local before; before="$(receipt_get active.digest)"
  "${ADB[@]}" shell am force-stop "$PKG"; home
  say "restart: active $(receipt_get active.source) $(receipt_get active.state), same digest: $([ "$(receipt_get active.digest)" = "$before" ] && echo yes || echo NO)"
  root_sh <<EOF
D=$DIR; T="\$D/.$ID.json.tmp"
printf '{ broken' > "\$T"; chown "\$(stat -c %u:%g "\$D")" "\$T"; chcon "\$(stat -c %C "\$D")" "\$T"; mv -f "\$T" "\$D/$ID.json"
EOF
  sleep 0.3
  "${ADB[@]}" shell am force-stop "$PKG"; home
  say "restart with a broken inbox: active $(receipt_get active.source) (expect last_good), lastOffer $(receipt_get lastOffer.code)"
  root_sh <<EOF
printf 'broken' > $DIR/.last_good/$ID.json
EOF
  "${ADB[@]}" shell am force-stop "$PKG"; home
  say "restart with both broken: active $(receipt_get active.source) (expect builtin)"
  cmd_reset
  say "restart: the -1 page has to be opened again before the next act"
}

cmd_regress() {
  need_tap
  local x="${TAP%,*}" y="${TAP#*,}"
  "${ADB[@]}" shell input tap "$x" "$y"; sleep 1
  [ "$(ime_shown)" = true ] || say "regress: keyboard did not open"
  "${ADB[@]}" shell input keyevent 3; sleep 0.5
  say "regress: after the Home button mInputShown=$(ime_shown) (expect false)"
  say "regress (by hand): open the -1 page, tap the field, lock the phone → keyboard closed after unlock;"
  say "                   tap the field, swipe back to page 0 → closed; come back and tap → opens again."
}

for c in "${CMDS[@]}"; do
  case "$c" in
    all) cmd_baseline; cmd_act1; cmd_act2; cmd_act3; cmd_malformed ;;
    baseline|act1|act2|act3|malformed|restart|regress|status|trace|reset) "cmd_$c" ;;
    *) die "unknown command $c" ;;
  esac
done
say "raw data: $OUT"

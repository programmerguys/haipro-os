#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# FM-C1 device round (contract 3.9 ③): BLOCKED on a builder (Q1) — there is no SystemUI APK with FM-C1 until one
# exists. Written ahead so the QA lane only has to run it:
#
#   FMC1_SYSTEMUI_APK=out/shell/systemui-fmc1.apk flavors/haipro/fusion/demo/fmc1-island.sh
#
# 1. Golden SystemUI: `capabilities.features` lists no fusion-*; Home creates its own TakuFusionNotch window.
# 2. Warm cut (Live-OS A4 lane) to the FM-C1 SystemUI: both features appear; Home stops creating the window
#    (no TakuFusionNotch in dumpsys window) and puts `fusion` into its island payload instead.
# 3. FM-1 device DoD items 2–5 again, drawn by SystemUI: a long task's line, `needsQuiet`, done = lit 10 s with no icon
#    disc and a camera tap that expands the reply, a failure flash. Screenshots and `island state` per step.
# 4. Policy switch: systemui.island.fusion.params nativeLine=false → features vanish → Home's window comes back.
# 5. Warm cut back to the golden copy: Home follows again with no payload carrying `fusion` (an old ROM would reject
#    it whole). Then the phone is put back as found.
# The task injection uses FM-1's `fusion/task/inject` (`haipro fusion task inject`); until FM-1 lands, step 3 skips.
set -euo pipefail
. "$(dirname "$0")/_lib.sh"
FUSION_PR=FM-C1
HAIPRO="$FUSION_REPO/scripts/haipro"
APK="${FMC1_SYSTEMUI_APK:?set FMC1_SYSTEMUI_APK to a SystemUI APK built with FM-C1 (blocked on the builder, Q1)}"
[ -f "$APK" ] || fusion_die "no APK at $APK"
EVIDENCE=$(fusion_evidence_dir)
POLICY_DIR=/data/user_de/0/com.android.systemui/files/live_policy
PORT=systemui.island.fusion.params

island() { fusion_adb shell cmd statusbar island "$@" | tr -d '\r'; }
features() { island capabilities | python3 -c 'import json,sys; print(",".join(json.load(sys.stdin).get("features", [])))'; }
home_window() { fusion_adb shell dumpsys window windows | grep -c 'TakuFusionNotch' || true; }
note() { printf '%s %s\n' "$(date +%H:%M:%S)" "$*" | tee -a "$EVIDENCE/timeline.txt"; }
snapshot() { island state > "$EVIDENCE/$1.state.json"; fusion_shot "$1" >/dev/null; note "$1: features=[$(features)] homeWindow=$(home_window)"; }
expect() { [ "$1" = "$2" ] || { note "FAIL $3: expected <$1> got <$2>"; FAILED=1; }; }

cleanup_policy() { fusion_root "rm -f $POLICY_DIR/$PORT.json" >/dev/null 2>&1 || true; }
back_to_golden() { "$HAIPRO" live shell rollback --unit systemui --to golden >/dev/null 2>&1 || true; }
FUSION_RESTORE_HOOKS+=(cleanup_policy back_to_golden)
trap fusion_restore EXIT
fusion_screen_timeout_set
FAILED=0

note "1. golden SystemUI"
"$HAIPRO" live shell golden --unit systemui --pull "$EVIDENCE/golden" >/dev/null
snapshot 01-golden
expect "" "$(features)" "golden advertises no fusion feature"

note "2. warm cut to FM-C1"
"$HAIPRO" live shell cut --unit systemui --apk "$APK" --json > "$EVIDENCE/02-cut.json"
sleep 3
snapshot 02-fmc1
expect "fusion-line/1,fusion-hint/1" "$(features)" "FM-C1 advertises both features"

if "$HAIPRO" fusion task inject --help >/dev/null 2>&1; then
  note "3. FM-1 items 2-5 drawn by SystemUI"
  "$HAIPRO" fusion task inject --kind long --state running >/dev/null; sleep 21; snapshot 03a-line
  expect 0 "$(home_window)" "Home creates no line window while SystemUI draws"
  "$HAIPRO" fusion task inject --kind needs --quiet >/dev/null; sleep 2; snapshot 03b-needs-quiet
  "$HAIPRO" fusion task inject --kind long --state done >/dev/null; sleep 1; snapshot 03c-lit
  sleep 4; snapshot 03d-lit-5s
  # The camera centre from the island's own geometry report; a tap there expands the reply.
  read -r X Y < <(island state | python3 -c 'import json,sys; g=json.load(sys.stdin)["presentation"]
f=g.get("fusion") or {}; print(f.get("cameraX", 540), f.get("cameraY", 60))')
  fusion_adb shell input tap "$X" "$Y"; sleep 1; snapshot 03e-camera-tap
  "$HAIPRO" fusion task inject --kind long --state failed --in-chat >/dev/null; sleep 0.4; snapshot 03f-failure-flash
  sleep 12; snapshot 03g-after-lit
else
  note "3. skipped: fusion/task/inject is FM-1's and is not on this device yet"
fi

note "4. nativeLine off through the policy port"
fusion_root "cat > $POLICY_DIR/.$PORT.json.tmp <<'EOF'
{\"schema\":\"haipro.policy/1\",\"id\":\"$PORT\",\"kind\":\"params\",\"port\":{\"id\":\"$PORT\",\"abi\":1},\"params\":{\"nativeLine\":false}}
EOF
mv $POLICY_DIR/.$PORT.json.tmp $POLICY_DIR/$PORT.json"
sleep 2; snapshot 04-native-off
expect "" "$(features)" "nativeLine=false withdraws the features"
cleanup_policy; sleep 2; snapshot 04b-native-on

note "5. warm cut back to golden"
back_to_golden; sleep 3; snapshot 05-golden-again
expect "" "$(features)" "golden again: no feature"

note "done (failed=$FAILED); evidence in $EVIDENCE"
exit "$FAILED"

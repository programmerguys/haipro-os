#!/bin/bash
set -euo pipefail
SKY="$(cd "$(dirname "$0")" && pwd)"
D=emulator-5588
SC="${SC:-$HOME/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop}"
F="$SC/float-qa/curve-loop"
for arg in "${@:2}"; do
  if [[ "$arg" = --incremental ]]; then F="$SC/float-qa/short-delta"; fi
done
P="${P:-$HOME/haipro-os/out/live-onboard-qa/cerebras-speech/.venv/bin/python}"
export PYTHONPATH="$SKY:$SKY/../live-voice-edit:$SKY/../live-onboard-avd:$SC:$SC/..:$SC/../..:${PYTHONPATH:-}"
cd "$SC"
[[ "${1:-}" =~ ^[a-zA-Z0-9_-]+$ ]] && [[ ! -e "$F/$1" ]] || { echo "Provide a fresh run name" >&2; exit 2; }
umask 077
test "$D" = emulator-5588
# Only the lesson runner reads the incoming provider credential, never adb.
exec 3<&0
exec </dev/null
if [[ "$F" == */short-delta ]]; then
  for file in "$SKY"/float-js/*.js "$SKY"/float-js/components.json "$SKY"/float-js/build.cjs; do
    if [[ ! -e "$F/prefix.js" || "$file" -nt "$F/prefix.js" ]]; then
      node "$SKY/float-js/build.cjs" "$F" 3<&-
      break
    fi
  done
fi
"$P" -B - <<'PY'
import float_runtime as f,aa_demo
f.target()
f.guard(not f.read('armed',raw=True),'busy')
aa_demo.check_artifact(f.HOST,aa_demo.Path('float-qa/note-fix/floatqa.apk'))
aa_demo.check_artifact('org.haipro.liveos.fiveqa',aa_demo.Path('float-qa/transfer-five/notes/build/chat-source.apk'))
PY
adb -s "$D" shell 'dumpsys window |grep mCurrentFocus|head -1' | grep -q 'org.agentos.agent'
adb -s "$D" shell 'cmd appops get org.haipro.liveos.floatqa SYSTEM_ALERT_WINDOW'|grep -q 'default'
adb -s "$D" shell 'dumpsys package org.haipro.liveos.skyqa|grep "User 0:"|head -1'|grep -q 'stopped=true'
test -z "$(adb -s "$D" shell 'pidof org.haipro.liveos.skyqa || true')"
test "$(adb -s "$D" shell settings get system show_touches)" = 0
function close_liveos_test() {
 adb -s "$D" shell 'am force-stop --user 0 org.haipro.liveos.skyqa; am force-stop --user 0 org.haipro.liveos.floatqa; am force-stop --user 0 org.haipro.liveos.fiveqa; cmd appops set org.haipro.liveos.floatqa SYSTEM_ALERT_WINDOW default; settings put system show_touches 0;pidof org.haipro.liveos.skyqa || echo SKY_OFF; dumpsys activity services org.haipro.liveos.skyqa|head -3; dumpsys package org.haipro.liveos.skyqa |grep "User 0:"|head -1|grep -o stopped=true;cmd appops get org.haipro.liveos.floatqa SYSTEM_ALERT_WINDOW;dumpsys window|grep mCurrentFocus|head -1'
 adb -s "$D" forward --list|grep -cE 'skyqa|livefloat_' || true
}
trap close_liveos_test EXIT
adb -s "$D" shell 'cmd appops set org.haipro.liveos.floatqa SYSTEM_ALERT_WINDOW allow'
"$P" -Bu "$SKY/codex_lesson.py" "$F/$1" --prefix "$F/prefix.js" "${@:2}" <&3 3<&-

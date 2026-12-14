#!/bin/zsh
# For the one preconfigured LiveOS test AVD only.
set -eu
umask 077
module="${0:A:h}"
root="${module:h:h:h:h}"
qa="$root/out/live-onboard-qa/first-boot"
cd "$qa"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ANDROID_SERIAL=emulator-5576
export ANDROID_AVD_HOME="$HOME/Library/Caches/LiveOS-Onboarding-AVD-20261214/avd"
export ANDROID_EMULATOR_HOME="${ANDROID_AVD_HOME:h}/home"
export PATH="/opt/homebrew/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:/usr/bin:/bin:/usr/sbin:/sbin"
onboard_device() { "$ANDROID_HOME/platform-tools/adb" -s emulator-5576 "$@"; }
onboard_matches() { onboard_device emu avd name 2>/dev/null | tr -d '\r' | grep -Fxq LiveOS_Onboard_Agy; }
if ! onboard_matches; then
  if ! /usr/sbin/lsof -nP -iTCP:5576 -iTCP:5577 -sTCP:LISTEN >/dev/null; then
    test -f "$ANDROID_AVD_HOME/LiveOS_Onboard_Agy.ini"
    nohup "$ANDROID_HOME/emulator/emulator" -avd LiveOS_Onboard_Agy -port 5576 -no-window -no-audio -no-boot-anim -no-snapshot -no-metrics -gpu swiftshader_indirect -cores 3 -memory 3584 -camera-back none -camera-front none -no-skin </dev/null > emulator.log 2>&1 &!
  fi
fi
for attempt in {1..180}; do
  if onboard_matches && [[ "$(onboard_device shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]; then break; fi
  sleep 1
done
onboard_matches || exit 1
test "$(onboard_device shell getprop ro.kernel.qemu |tr -d '\r')" = 1
test "$(onboard_device shell settings get secure taku_onboarding_test_mode|tr -d '\r')" = 1
test "$(onboard_device shell am get-current-user|tr -d '\r')" = 0
onboard_device shell pm path org.agentos.agent |grep -q '^package:'
if [[ "${1:-}" == '--new' ]]; then
  onboard_device shell content call --uri content://org.agentos.agent.home-onboarding --method onboarding/reset >/dev/null
  onboard_device shell content call --uri content://org.agentos.agent.home-onboarding --method onboarding/live-read |grep -q '"state":{}'
  onboard_device shell am force-stop org.agentos.agent
fi
onboard_device shell am start -W -n org.agentos.agent/.home.HomeActivity >/dev/null
nohup "$qa/start-worker" </dev/null >/dev/null 2>&1 &!
exec /opt/homebrew/bin/scrcpy --serial emulator-5576 --window-title 'LiveOS · 第一次相遇' --window-width=358 --window-height=774 --window-x=230 --window-y=65 --render-driver=software --no-audio --max-fps=30 --stay-awake

#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
source ../env.sh
export ANDROID_SERIAL=emulator-5576
test "$(adb -s emulator-5576 emu avd name|tr -d '\r'|head -1)" = LiveOS_Onboard_Agy
test "$(adb -s emulator-5576 shell settings get secure taku_onboarding_test_mode|tr -d '\r')" = 1
cd snapshot/system/agent-app
export CI=1 NODE_ENV=production EXPO_NO_TELEMETRY=1
exec node scripts/live-hotpush.mjs --serial emulator-5576 --work "$QA/first-boot/hot" --signing-key "$QA_HOT_KEY" --timeout-ms 52000

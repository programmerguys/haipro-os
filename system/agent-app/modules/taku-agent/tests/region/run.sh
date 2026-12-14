#!/bin/bash
# Run only on the explicitly named, disposable emulator. The test APK has no launcher or permissions.
set -euo pipefail
cd "$(dirname "$0")/../../../../../.."
source scripts/android-env.sh
serial=${1:?Pass the serial of an isolated Android 36+ emulator}
[[ "$serial" =~ ^emulator-[0-9]+$ ]] || { echo 'Emulator serial required' >&2; exit 2; }
target() { "$ADB" -s "$serial" "$@"; }
[[ "$(target shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(target shell am get-current-user | tr -d '\r')" == 0 ]]
[[ "$(target shell getenforce | tr -d '\r')" == Enforcing ]]
[[ "$(target shell getprop ro.build.version.sdk | tr -d '\r')" -ge 36 ]]
target install --no-incremental -t -r out/region-probe/RegionProbe.apk
target shell am start -S -W -n org.agentos.regiontest/.RegionProbe
pid=$(target shell pidof org.agentos.regiontest | tr -d '\r')
[[ "$pid" =~ ^[0-9]+$ ]]
for n in {1..40}; do
  log=$(target shell "logcat -d --pid=$pid -s RegionProbe:I AndroidRuntime:E" | tr -d '\r')
  if grep -q 'RegionProbe: {' <<<"$log"; then
    python3 -c '
import json,sys
lines=[s for s in sys.stdin if "RegionProbe: {" in s]
result=json.loads(lines[-1].split("RegionProbe: ",1)[1])
print(json.dumps(result,indent=2,ensure_ascii=False))
assert result["failures"]==0 and all(result[k]["ok"] for k in ("action","color","repeat","append","gap"))
' <<< "$log"
    exit 0
  fi
  if grep -q 'FATAL EXCEPTION' <<< "$log"; then break; fi
  sleep 0.25
done
echo "$log" >&2
exit 1

#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 ]]; then
    echo "Usage: $0 DEVICE_SERIAL [LOCAL_WETYPE_APK]" >&2
    exit 2
fi

adb_cmd=(adb -s "$1")
ime=com.tencent.wetype/.plugin.hld.WxHldService
if [[ $# -eq 2 ]]; then
    "${adb_cmd[@]}" install -r "$2"
fi

user=$("${adb_cmd[@]}" shell am get-current-user | tr -d '\r')
[[ "$user" =~ ^[0-9]+$ ]]
installed=$("${adb_cmd[@]}" shell ime list --user "$user" -a -s | tr -d '\r')
if ! grep -Fxq "$ime" <<< "$installed"; then
    echo "WeType IME is unavailable for Android user $user. Install the official app and retry." >&2
    exit 1
fi

"${adb_cmd[@]}" shell ime enable --user "$user" "$ime"
"${adb_cmd[@]}" shell ime set --user "$user" "$ime"
selected=$("${adb_cmd[@]}" shell settings --user "$user" get secure default_input_method | tr -d '\r')
enabled=$("${adb_cmd[@]}" shell settings --user "$user" get secure enabled_input_methods | tr -d '\r')
if [[ "$selected" != "$ime" ]] || ! tr ':;' '\n' <<< "$enabled" | grep -Fx "$ime" >/dev/null; then
    echo "Android did not apply the requested WeType configuration." >&2
    exit 1
fi
echo "WeType is enabled and selected for Android user $user."

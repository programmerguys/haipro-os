#!/bin/bash
# Offline APK acceptance for the single-purpose arm64 QA host. No adb operations.
set -euo pipefail
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/build-tools/36.0.0:$PATH"
apk="${1:-$HOME/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/float-qa/note-fix/floatqa.apk}"
apksigner verify "$apk"
zipalign -c -P 16 4 "$apk"
python3 -B - "$apk" <<'PY'
import subprocess
import sys
import zipfile
import re
from pathlib import Path

apk = Path(sys.argv[1])
package = "org.haipro.liveos.floatqa"
dump = subprocess.check_output(["aapt2", "dump", "badging", apk], text=True)
assert f"package: name='{package}' " in dump and f"launchable-activity: name='{package}.SettingsActivity'" in dump
manifest = subprocess.check_output(["aapt2", "dump", "xmltree", apk, "--file", "AndroidManifest.xml"], text=True)
assert package + ".settings" in manifest and package + ".bridge" in manifest and package + ".MainActivity" in manifest
assert "application-debuggable" in dump and "native-code: 'arm64-v8a'" in dump
permissions = set(re.findall(r"uses-permission[^:]*: name='([^']+)'", dump))
assert permissions == {"android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_SPECIAL_USE", "android.permission.SYSTEM_ALERT_WINDOW", package + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}, permissions
with zipfile.ZipFile(apk) as z:
    names = z.namelist()
    assert len(names) == len(set(names))
    assert not any(n.startswith("assets/") and n.endswith((".js", ".bundle", ".hbc")) for n in names)
    for lib in ["libhermesvm.so", "libreactnative.so", "libappmodules.so", "libc++_shared.so", "libfbjni.so"]:
        assert z.getinfo("lib/arm64-v8a/" + lib).file_size > 1000
    for font in ["TakuDisplay", "TakuChineseMedium", "TakuChinese", "TakuBody", "TakuBodyMedium"]:
        assert z.getinfo(f"assets/fonts/{font}.ttf").file_size > 40000
    code = b"".join(z.read(n) for n in names if n.endswith(".dex"))
    for name in ["FloatApp", "FloatService", "FloatBridgeProvider", "StagePackage", "MainActivity", "GenerationSettings", "SettingsActivity", "on_demand", "parallel", "StageStore", "TriggerButton", "OpeningDrawer",
                 "ButtonPlacement", "selected", "buttons.json", "selection.json", "first-open.json",
                 "loadBundle$ReactAndroid", "loadSplitBundleFromFile", "split-ready", "button.json", "open.json"]:
        assert name.encode() in code, name
print("LiveFloat package, permissions, ABI, native runtime, source exclusion, five fonts, classes: OK")
PY

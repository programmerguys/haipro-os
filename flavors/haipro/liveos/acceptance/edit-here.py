#!/usr/bin/env python3
"""Real task settings UI and Agent parity on a dedicated, empty owner AVD."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import time
import uuid
import os
import tempfile

from capabilities import check, device


def run(serial, call, output):

    def adb(*args):
        return subprocess.check_output(["adb", "-s", serial, *args], timeout=35)

    def page():
        raw = adb("shell", "am instrument -w org.agentos.liveeditprobe/.EditorProbe").decode()
        match = re.search(r"^INSTRUMENTATION_RESULT: controls=(.+)$", raw, re.M)
        check(match and "INSTRUMENTATION_CODE: -1" in raw, "no fresh UI snapshot")
        return json.loads(match[1])

    def wait_for(key, attribute="enabled", value=True):
        deadline = time.monotonic() + 35
        while time.monotonic() < deadline:
            nodes = page()
            node = nodes.get(key)
            if node is not None and node.get(attribute) == value:
                return node
            time.sleep(.5)
        raise RuntimeError(f"Expected {key} {attribute}={value}, saw {list(nodes)}")

    def tap(key):
        node = wait_for(key)
        check(node.get("clickable"), "not actionable")
        x, y, right, bottom = map(int, node["bounds"].split())
        adb("shell", f"input tap {(x + right) // 2} {(y + bottom) // 2}")
        time.sleep(.7)

    def capture(name):
        if output:
            output.mkdir(parents=True, exist_ok=True)
            (output / (name + ".png")).write_bytes(adb("exec-out", "screencap", "-p"))

    check(not call("list", type="task", limit=1)["items"], "use a blank test AVD")
    start = call("status")
    cap = "task.detail"
    prior = start["active"].get(cap)
    if prior:
        target = prior["definition"]["targets"]
        check(target["type"] == "task" and target["arity"] == 1, "unrelated task.detail definition")
    old = prior["definition"]["steps"][-1]["show"] if prior else "elapsed"
    desired = "progress" if old == "compact" else "compact"
    adb("shell", "am start -W -n org.agentos.agent/.MainActivity")
    time.sleep(2)
    initial = page()
    if "live-edit-detail" not in initial:
        if "all-tasks-live-edit" not in initial:
            tap("open-all-tasks")
        tap("all-tasks-live-edit")
    wait_for("live-edit-" + old, "selected")
    tap("live-edit-" + desired)
    tap("live-edit-preview")
    wait_for("live-edit-save")
    check(call("status") == start, "preview changed the root")
    capture("preview")
    tap("live-edit-save")
    wait_for("live-edit-undo")
    changed = call("state", capId=cap)
    check(changed["enabled"] and changed["definition"]["steps"][-1]["show"] == desired and
          changed["rootRev"] != start["rootRev"], "Agent did not observe the GUI change")
    wait_for("live-edit-preview", "enabled", False)
    capture("saved")
    undone = call("undo", capId=cap, requestId=str(uuid.uuid4()), expectedRootRev=changed["rootRev"])
    wait_for("live-edit-" + old, "selected")
    end = call("status")
    check(end["rootRev"] == undone["rootRev"] and end["active"] == start["active"], "unrelated change or wrong undo")
    capture("restored")
    print(json.dumps({"original": old, "saved": desired, "before": start["seq"], "after": end["seq"],
                      "previewReadOnly": True, "activeRestored": True, "automaticSelection": True}))


def exercise(serial, avd, output):
    call = device(serial, avd)
    # Own instrumentation process. No platform key, no permissions, no modification of the app APK.
    sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk"))
    tools = sdk / "build-tools" / os.environ.get("TAKU_BUILD_TOOLS", "36.0.0")
    android = sdk / "platforms/android-36/android.jar"
    package = "org.agentos.liveeditprobe"
    adb = ["adb", "-s", serial]

    def execute(*cmd):
        return subprocess.check_output(cmd, timeout=60, stderr=subprocess.STDOUT, text=True)

    check(not execute(*adb, "shell", "pm list packages " + package).strip(), "probe package already installed")
    with tempfile.TemporaryDirectory(prefix="editor-test-") as tmp:
        out = Path(tmp)
        classes = out / "classes"
        classes.mkdir()
        execute("javac", "--release", "17", "-classpath", android, "-d", classes,
                Path(__file__).with_name("EditorProbe.java"))
        execute("jar", "cf", out / "probe.jar", "-C", classes, ".")
        execute(tools / "d8", "--min-api", "36", "--lib", android, "--output", out, out / "probe.jar")
        manifest = out / "AndroidManifest.xml"
        manifest.write_text(f'<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{package}"><uses-sdk android:minSdkVersion="36" android:targetSdkVersion="36"/><application android:testOnly="true"/><instrumentation android:name="{package}.EditorProbe" android:targetPackage="{package}"/></manifest>')
        execute(tools / "aapt2", "link", "-I", android, "--manifest", manifest, "-o", out / "probe.apk")
        execute("jar", "uf", out / "probe.apk", "-C", out, "classes.dex")
        execute(tools / "zipalign", "4", out / "probe.apk", out / "aligned.apk")
        key = out / "test.p12"
        execute("keytool", "-genkeypair", "-keystore", key, "-storepass", "android", "-alias", "probe",
                "-dname", "CN=Disposable Test", "-validity", "2", "-keyalg", "RSA")
        execute(tools / "apksigner", "sign", "--ks", key, "--ks-pass", "pass:android", out / "aligned.apk")
        check("Success" in execute(*adb, "install", "-t", "--streaming", out / "aligned.apk"), "probe install failed")
        try:
            run(serial, call, output)
        finally:
            check("Success" in execute(*adb, "uninstall", package), "temporary probe cleanup failed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    parser.add_argument("--out", type=Path, help="Capture the editor on a clean AVD with no personal UI or data")
    args = parser.parse_args()
    exercise(args.serial, args.avd, args.out)

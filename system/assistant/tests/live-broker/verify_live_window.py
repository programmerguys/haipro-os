#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise an already-open production Bot sidebar on a fresh, disposable API 37 emulator.

No models or messages are used. The script leaves its five empty conversations and four
test projects on the clone, which must be discarded. Never clear existing data for this test.
"""
import argparse
from contextlib import contextmanager, nullcontext
import json
from pathlib import Path
import re
import secrets
import select
import subprocess
import xml.etree.ElementTree as ET

from verify_thread_order import ASSISTANT, ORDER, UUID, Directory, artifacts, provider, require, service

APP = service.APP
NAMES = ("Orbit Cedar", "Orbit Iris", "Orbit Nova", "Orbit River")
PIN = NAMES[0]
MAIN = APP + "/.MainActivity"


def rect(node):
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    if match:
        x, y, right, bottom = map(int, match.groups())
        if right > x and bottom > y:
            return x, y, right, bottom
    return None


def hierarchy(raw):
    start = raw.find("<hierarchy")
    end = raw.rfind("</hierarchy>")
    require(0 <= start < end, "no accessibility hierarchy")
    return ET.fromstring(raw[start:end + len("</hierarchy>")])


def visible(tree):
    for node in tree.iter("node"):
        box = rect(node)
        if box and node.get("package") == APP and node.get("visible-to-user") != "false":
            key = node.get("resource-id", "").split("/")[-1]
            yield key, node.get("content-desc", "").split(",")[0].strip(), node, box


def button(tree):
    for key, label, node, (x, y, r, b) in visible(tree):
        if (key == "open-history" or label in ("Open menu", "打开菜单")) and node.get("clickable") == "true":
            return (x + r) // 2, (y + b) // 2
    return None


def read_rows(tree, project_ids):
    # A row can have both an accessible Pressable and its child Text in the dump.
    rows = {}
    for key, label, node, box in visible(tree):
        name = project_ids.get(key) or (label if label in NAMES else node.get("text"))
        if name not in NAMES:
            continue
        if key in project_ids and label in NAMES:
            require(project_ids[key] == label, "Bot row identity mismatch")
        if name in rows:
            old = rows[name]
            require(max(old[1], box[1]) < min(old[3], box[3]), "duplicated Bot row")
            continue
        rows[name] = box
    return sorted(rows, key=lambda name: rows[name][1]), rows


class Window:
    def __init__(self, device, output, report, project_ids):
        self.device, self.report, self.ids = device, report, project_ids
        self.root = output.parent / (output.stem + "-frames")
        self.root.mkdir(mode=0o700)
        self.focus = None

    def focused(self):
        # Compare the window token, never record arbitrary window names.
        raw = self.device.shell("dumpsys window | grep mCurrentFocus")
        matches = re.findall(r"mCurrentFocus=Window\{([0-9a-f]+) u0 " + re.escape(APP) +
                             r"/(?:org\.agentos\.agent)?\.MainActivity\}", raw)
        require(len(matches) == 1, "expected TakuAgent MainActivity in foreground")
        if self.focus is not None:
            require(self.focus == matches[0], "window changed during publication")
        self.focus = matches[0]

    def dump(self):
        self.focused()
        # adb shell -T has no controlling terminal. Capture into a freshly allocated
        # private path, and discard the full hierarchy inside this same shell.
        raw = self.device.shell("""set -eu
umask 077
dir="$(mktemp -d /data/local/tmp/live-window.XXXXXXXX)"
trap 'rm -f "$dir/tree.xml"; rmdir "$dir"' EXIT
uiautomator dump "$dir/tree.xml" >/dev/null
cat "$dir/tree.xml"
""")
        self.focused()
        return hierarchy(raw)

    def open(self):
        self.device.guard()
        self.device.shell("am start -W --user 0 -n " + MAIN + " >/dev/null")
        x, y = service.wait_for(lambda: button(self.dump()), "menu button", timeout=24)
        self.focused()
        self.device.shell(f"input tap {x} {y}")
        self.report["menuTaps"] = 1

    @contextmanager
    def recording(self):
        """Capture video only after all test labels are on screen. The owning shell
        stops its own child on EOF, even if the test exits early. No microphone."""
        self.device.guard()
        self.focused()
        folder = "/data/local/tmp/live-window-" + secrets.token_hex(12)
        path = folder + "/sidebar.mp4"
        # Keep a single shell alive as the parent. Never stop recorders by name.
        script = f"""set -eu
[ "$(getprop ro.kernel.qemu)" = 1 ] && [ "$(getprop ro.hardware)" = ranchu ] &&
  [ "$(id -u)" = 0 ] && [ "$(am get-current-user)" = 0 ] && [ "$(getenforce)" = Enforcing ] || exit 81
umask 077
mkdir {folder}
screenrecord --time-limit 170 --bit-rate 6000000 --size 720x1616 {path} </dev/null >/dev/null 2>&1 &
child=$!
finish() {{ kill -INT "$child" 2>/dev/null || true; wait "$child" || true; }}
trap finish EXIT
sleep 1
kill -0 "$child"
echo READY
read -r finished || true
kill -0 "$child"
"""
        adb = ["adb", "-s", self.device.serial]
        recorder = subprocess.Popen(adb + ["shell", "-T", script], stdin=subprocess.PIPE,
                                    stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        ready = False
        try:
            require(select.select([recorder.stdout], [], [], 15)[0] and
                    recorder.stdout.readline().strip() == b"READY", "screen recording did not start")
            ready = True
            self.focused()
            yield
        finally:
            try:
                recorder.communicate(input=b"finish\n", timeout=20)
            except subprocess.TimeoutExpired:
                recorder.terminate()
                recorder.wait(timeout=5)
                raise service.Failure("screen recording did not finish") from None
            if ready:
                try:
                    self.device.guard()
                    digest = self.device.shell(f"test ! -L {folder} && test -f {path} && test ! -L {path} "
                                               f"&& sha256sum {path}").split()[0]
                    video = self.root / "sidebar.mp4"
                    with video.open("xb") as stream:
                        copy = subprocess.run(adb + ["exec-out", "cat", path], stdout=stream,
                                              stderr=subprocess.DEVNULL, timeout=45)
                    raw = video.read_bytes()
                    require(copy.returncode == 0 and raw[4:8] == b"ftyp" and b"moov" in raw and
                            service.sha(raw) == digest, "invalid or incomplete recording")
                    self.report["video"] = dict(file=video.name, sha256=digest, bytes=len(raw))
                    require(recorder.returncode == 0, "recording stopped before the last observation")
                finally:
                    self.device.shell(f"test ! -L {folder} && rm -f {path} && rmdir {folder}")

    def verify(self, stage, expected):
        # Between stages we only observe the already open window. In particular, do
        # not request threads/list, which would otherwise trigger a second refresh.
        sample = dict(stage=stage, expected=expected, observations=[])
        self.report["frames"].append(sample)

        def ready():
            order, boxes = read_rows(self.dump(), self.ids)
            sample["observations"].append(order)
            if order == expected:
                require(all(boxes[x][3] <= boxes[y][1] for x, y in zip(order, order[1:])),
                        "overlapping settled Bot rows")
                sample["bounds"] = boxes
                return True

        service.wait_for(ready, "open sidebar " + stage, timeout=22)
        self.focused()
        # No screenshot of a foreign app, an unverified hierarchy or a user device.
        frame = self.root / (stage + ".png")
        with frame.open("xb") as stream:
            result = subprocess.run(["adb", "-s", self.device.serial, "exec-out", "screencap", "-p"],
                                    stdout=stream, stderr=subprocess.DEVNULL, timeout=12)
        self.focused()
        raw = frame.read_bytes()
        require(result.returncode == 0 and raw.startswith(b"\x89PNG\r\n\x1a\n"), "screen capture failed")
        sample.update(image=frame.name, sha256=service.sha(raw))


def projects(directory):
    directory.check()
    require(directory.control("projects/list")["projects"] == [], "fresh empty project store required")
    directory.create()
    directory.require_uninitialized()
    primary = next(iter(directory.ids))
    require(directory.management("mainThread/set", threadId=primary)["threadId"] == primary,
            "failed to set disposable primary")
    directory.primary = primary
    directory.check()
    bindings = {}
    for name in NAMES:
        item = directory.control("projects/create", name=name)["project"]
        tid, pid = item["conversationId"], item["id"]
        require(UUID.fullmatch(tid) and tid not in directory.ids and item["name"] == name
                and re.fullmatch("proj_[a-f0-9]{16}", pid) and pid not in bindings,
                "non-unique project identity")
        bindings[pid] = (name, tid)
        directory.ids.add(tid)
        directory.report["testProjects"] = len(bindings)
    pinned = directory.control("projects/update", id=next(iter(bindings)), pinned=True)["project"]
    require(pinned.get("pinned") is True and pinned["name"] == PIN, "pin not confirmed")
    return bindings


def inspect_projects(directory, bindings):
    rows = directory.control("projects/list")["projects"]
    require(len(rows) == len(bindings) == 4 and set(r["id"] for r in rows) == set(bindings),
            "unexpected project set")
    for row in rows:
        require(bindings[row["id"]] == (row["name"], row["conversationId"]) and not row["archived"]
                and row["pinned"] is (row["name"] == PIN) and not row["pulse"]["enabled"]
                and not row["triggers"] and not row["githubRepos"], "unexpected project activity or identity")
    require(rows[0]["name"] == PIN, "pin moved")
    return [r["name"] for r in rows] if all(r["runningTaskCount"] == 0 for r in rows) else None


def programs(native, bindings, baseline):
    """Choose two observable permutations even if native tie-breaking affected the baseline."""
    by_thread = {tid: name for name, tid in bindings.values()}
    require(len(native) == 5 and len(set(native)) == 5 and set(by_thread) < set(native),
            "wrong number of linked conversations")
    require(len(baseline) == 4 and baseline[0] == PIN and set(baseline) == set(NAMES), "bad baseline")
    result = []
    nonce = secrets.token_hex(8)
    # Rank every index, including primary and pinned entries. The UI must preserve
    # those owners' decisions even when a program ranks their underlying rows last.
    for reverse in (True, False):
        for shift in range(len(native)):
            positions = list(range(len(native)))
            if reverse:
                positions.reverse()
            positions = positions[shift:] + positions[:shift]
            names = [PIN] + [by_thread[native[i]] for i in positions
                            if native[i] in by_thread and by_thread[native[i]] != PIN]
            if names == baseline or any(entry[2] == names for entry in result):
                continue
            expression = "items.map(x=>x.id)" + (".reverse()" if reverse else "")
            source = ("({items})=>{const ids=" + expression + ";const n=" + str(shift) +
                      "%Math.max(ids.length,1);return {order:ids.slice(n).concat(ids.slice(0,n))}} /*" + nonce + "*/")
            result.append((source, positions, names))
            if len(result) == 2:
                return result
    raise service.Failure("no distinguishable order")


class Program:
    def __init__(self, device, pid):
        self.device, self.pid = device, pid
        self.owned = set()

    def call(self, method, previous=None, source=None):
        fields = {"target": ORDER}
        if previous is not None:
            fields.update(base=previous["revision"], activation=previous["activation"])
        if source is not None:
            fields["source"] = source
            if method == "apply":
                self.owned.add(service.sha(source.encode()))
        row = provider(self.device, APP + ".systemcode", method, fields)
        require(row.get("process") == self.pid, "owner changed process")
        if method not in ("probe", "snapshot"):
            require(row["target"] == ORDER and UUID.fullmatch(row["activation"]), "invalid program identity")
        return row

    def cleanup(self):
        if self.owned:
            current = self.call("read")
            if current["active"]:
                require(service.sha(current["source"].encode()) in self.owned, "refusing foreign reset")
                require(not self.call("reset", current)["active"], "reset failed")


def run(args, report):
    device = service.Device(args.serial, args.avd_name, args.disposable, 0)
    require(device.shell("getprop ro.build.version.sdk").strip() == "37", "Android 17 AVD required")
    directory = Directory(device, report)
    agent = service.Trial(device, ORDER, report.setdefault("order", {}))
    require(len({agent.pid, directory.pid, int(directory.assistant)}) == 3, "independent processes required")
    report.update(agentPid=agent.pid, frames=[], stages=[])
    bindings = projects(directory)
    baseline = service.wait_for(lambda: inspect_projects(directory, bindings), "project bindings")
    window = Window(device, args.output, report, {"bot-" + pid: pair[0] for pid, pair in bindings.items()})
    window.open()
    window.verify("native", baseline)
    native, positions, proof = directory.observe()
    identity = list(range(len(native)))
    require(positions == identity and proof is None, "native order missing")
    program = Program(device, agent.pid)
    initial = program.call("read")
    require(not initial["active"] and initial["available"], "owner already active or unavailable")
    a, b = programs(native, bindings, baseline)

    def verify(stage, receipt, wanted, names):
        window.verify(stage, names)
        raw, result, used = directory.observe()
        require(raw == native and result == wanted, stage + " wrong service order")
        current = program.call("read")
        require(current["revision"] == receipt["revision"] and current["activation"] == receipt["activation"]
                and current["active"] == receipt["active"], "wrong program version")
        if current["active"]:
            require(current["verified"] and current["effective"]["order"] == wanted and
                    used == {k: current[k] for k in ("revision", "activation")}, "missing live consumption")
        else:
            require(used is None and result == identity, "native order not restored")
        require(inspect_projects(directory, bindings) == baseline, "project store was modified")
        report["stages"].append(dict(stage=stage, indices=result, active=current["active"],
                                     revision=current["revision"], activation=current["activation"]))
        print(stage, names, flush=True)

    try:
        probe = program.call("probe", initial, a[0])
        require(probe["trialOnly"] and probe["output"]["order"] == a[1], "bad program preview")
        with window.recording() if args.record else nullcontext():
            first = program.call("apply", initial, a[0])
            verify("A", first, a[1], a[2])
            second = program.call("apply", first, b[0])
            verify("B", second, b[1], b[2])
            back = program.call("undo", second)
            require(back["revision"] == first["revision"] and back["activation"] != first["activation"],
                    "undo did not restore the first program")
            verify("undo-A", back, a[1], a[2])
            reset = program.call("reset", back)
            verify("native-restored", reset, identity, baseline)
    finally:
        program.cleanup()
    agent.check_pid()
    directory.check()
    window.focused()
    require(report["artifacts"] == artifacts(device), "host replacement detected")
    report.update(mainPreserved=True, sameWindow=True, passed=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd-name", required=True)
    parser.add_argument("--disposable", action="store_true", required=True)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--record", action="store_true", help="save a silent video of the open test sidebar")
    args = parser.parse_args()
    report = dict(passed=False, scope="disposable open Bot sidebar via actual Broker directory and signed program")
    with args.output.open("x", encoding="utf-8") as output:
        try:
            run(args, report)
        except Exception as exc:
            report["failure"] = str(exc) if isinstance(exc, service.Failure) else type(exc).__name__
            raise SystemExit(report["failure"]) from None
        finally:
            json.dump(report, output, ensure_ascii=False, indent=2)
            output.write("\n")
    print("PASS", args.output)


if __name__ == "__main__":
    main()

# SPDX-License-Identifier: Apache-2.0
"""PR A4: flavors/haipro/liveos/shell/guard.sh run on the host against a simulated phone.

PATH shims stand in for toybox and the Android commands (pidof, kill, am, pm, cmd, dumpsys, stop, start, timeout,
setsid, stat, chown, chcon, sha256sum, date). A small "world" file plays the processes: each APK sha has a behaviour
(good, no-start, flap, die-late, blink, blink-stuck, probe-fail, probe-hang) that the unit's process follows after a restart, so the guard's
every branch (spec §5.5 DoD) is driven by real files and real timing, under /bin/sh and dash.
"""

from __future__ import annotations

import json
import os
import pathlib
import shutil
import signal
import subprocess
import sys
import tempfile
import textwrap
import time
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
SHELL_DIR = HAIPRO / "liveos" / "shell"
GUARD = SHELL_DIR / "guard.sh"
UNITS_JSON = SHELL_DIR / "units.json"

SHIM = r'''
import fcntl, hashlib, json, os, signal, subprocess, sys, time
WORLD = os.environ["SIM_WORLD"]
name = os.path.basename(sys.argv[0])
args = sys.argv[1:]

class World:
    def __enter__(self):
        self.fh = open(WORLD + ".lock", "a+")
        fcntl.flock(self.fh, fcntl.LOCK_EX)
        with open(WORLD) as f:
            self.w = json.load(f)
        return self.w
    def __exit__(self, *exc):
        tmp = WORLD + ".tmp"
        with open(tmp, "w") as f:
            json.dump(self.w, f)
        os.replace(tmp, WORLD)
        fcntl.flock(self.fh, fcntl.LOCK_UN)
        self.fh.close()

def sha(path):
    try:
        with open(path, "rb") as f:
            return hashlib.sha256(f.read()).hexdigest()
    except OSError:
        return ""

def behaviour(w, proc):
    return w["apks"].get(sha(w["targets"][proc]), "good")

def pid_now(w, proc, now=None):
    p = w["procs"].get(proc)
    if not p or p.get("dead"):
        return None
    now = time.time() if now is None else now
    b = p["behaviour"]
    if b == "no-start" or now < p["start"]:
        return None
    age = now - p["start"]
    if b == "flap":
        return p["pid"] + int(age / 0.25)
    if b == "die-late" and age > w["dieLate"]:
        return None
    return p["pid"]

BLANKS = {"blink": 2, "blink-stuck": 10 ** 9}  # empty pidof reads a live process gives once it has settled

def pidof_reads(w, proc):
    """pidof as the guard sees it: the "blink" behaviours drop a few reads although the process is alive."""
    pid = pid_now(w, proc)
    p = w["procs"].get(proc)
    if pid is not None and p["behaviour"] in BLANKS and time.time() - p["start"] >= 0.3 \
            and p.get("blanked", 0) < BLANKS[p["behaviour"]]:
        p["blanked"] = p.get("blanked", 0) + 1
        return None
    return pid

def restart(w, proc, delay=None):
    w["nextPid"] += 10
    w["procs"][proc] = {"pid": w["nextPid"], "start": time.time() + (w["restartDelay"] if delay is None else delay),
                        "behaviour": behaviour(w, proc)}

def record(w):
    w["calls"].append([name] + args)

def ams_retry(w, proc):
    """AMS restarts a crashed persistent / bound process on its own; the retry picks up whatever APK is there now."""
    p = w["procs"].get(proc)
    if p and not p.get("dead") and p["behaviour"] in ("no-start", "flap", "die-late", "blink-stuck") \
            and behaviour(w, proc) != p["behaviour"] and time.time() >= p["start"]:
        restart(w, proc)

if name == "pidof":
    with World() as w:
        ams_retry(w, args[0])
        pid = pidof_reads(w, args[0])
    if pid is None:
        sys.exit(1)
    print(pid)
elif name == "kill":
    target = int(args[-1])
    with World() as w:
        if args[0] == "-0":  # liveness only, never a restart
            sys.exit(0 if any(pid_now(w, proc) == target for proc in w["procs"]) else 1)
        record(w)
        for proc in w["procs"]:
            if pid_now(w, proc) == target:
                restart(w, proc)
                sys.exit(0)
    sys.exit(1)
elif name == "am":
    with World() as w:
        record(w)
        if args[:1] == ["force-stop"]:
            for proc, pkg in w["packages"].items():
                if pkg == args[1]:
                    restart(w, proc)  # SystemUI rebinds the recents service
elif name == "pm":
    with World() as w:
        record(w)
        if w.get("pmHang"):
            time.sleep(60)
        if args[:1] == ["path"]:
            for proc, pkg in w["packages"].items():
                if pkg == args[1]:
                    print("package:" + w["targets"][proc])
elif name in ("stop", "start"):
    with World() as w:
        record(w)
        for proc in list(w["procs"]):
            if name == "stop":
                w["procs"][proc]["dead"] = True
            else:
                restart(w, proc)
elif name == "cmd":
    with World() as w:
        record(w)
        if args[:3] == ["statusbar", "island", "state"]:
            proc = "com.android.systemui"
            b, alive = behaviour(w, proc), pid_now(w, proc) is not None
            b = w["procs"].get(proc, {}).get("behaviour", "good")
        elif args[:2] == ["overlay", "list"]:
            print(args[2]); print("[x] com.taku.lockscreen.overlay"); print("[ ] com.example.off")
            sys.exit(0)
        else:
            sys.exit(0)
    if b == "probe-hang":
        time.sleep(60)
    if b == "probe-fail" or not alive:
        print("Error: island not ready"); sys.exit(1)
    print('{"island":"idle","entries":0}')
elif name == "dumpsys":
    with World() as w:
        proc = "com.android.launcher3"
        alive = pid_now(w, proc) is not None
        b = w["procs"].get(proc, {}).get("behaviour", "good")
    if b == "probe-hang":
        time.sleep(60)
    print("ACTIVITY MANAGER SERVICES (dumpsys activity services)")
    if alive and b != "probe-fail":
        print("  SERVICE com.android.launcher3/com.android.quickstep.TouchInteractionService 1f2e3d pid=%d" % pid_now(w, proc))
    else:
        print("  (nothing)")
elif name == "timeout":
    while args and args[0].startswith("-"):
        args = args[2:] if args[0] == "-s" else args[1:]
    limit = float(args[0])
    p = subprocess.Popen(args[1:], start_new_session=True)
    try:
        sys.exit(p.wait(timeout=limit))
    except subprocess.TimeoutExpired:
        os.killpg(p.pid, signal.SIGKILL)
        p.wait()
        sys.exit(137)
elif name == "setsid":
    os.setsid()
    os.execvp(args[0], args)
elif name == "sha256sum":
    rc = 0
    for f in args:
        h = sha(f)
        if not h:
            rc = 1
            continue
        print(h + "  " + f)
    sys.exit(rc)
elif name == "stat":
    fmt, path = args[1], args[2]
    try:
        st = os.stat(path)
    except OSError:
        sys.exit(1)
    out = (fmt.replace("%u", str(st.st_uid)).replace("%g", str(st.st_gid)).replace("%a", "%o" % (st.st_mode & 0o7777))
              .replace("%C", "u:object_r:system_file:s0").replace("%s", str(st.st_size)))
    print(out)
elif name in ("chown", "chcon", "sync"):
    pass  # no root on the host; a global sync on macOS takes ~1 s
elif name == "date":
    if args == ["+%s%N"]:
        print(time.time_ns())
    else:
        os.execv("/bin/date", ["date"] + args)
'''

SHIM_NAMES = ("pidof", "kill", "am", "pm", "stop", "start", "cmd", "dumpsys", "timeout", "setsid", "sha256sum",
              "stat", "chown", "chcon", "date", "sync")

# ln and cp sit on every cut's path, so they are plain sh (a Python start per call would skew the timing tests).
SH_SHIMS = {
    # SIM_NO_LINK: a filesystem without hard links
    "ln": '#!/bin/sh\n[ -n "${SIM_NO_LINK:-}" ] && { echo "ln: Operation not permitted" >&2; exit 1; }\nexec /bin/ln "$@"\n',
    # every call is logged; SIM_SLOW_CP: a large APK copied across partitions onto the system overlay, plus its sync
    "cp": '#!/bin/sh\nfor _a; do _last=$_a; done\nprintf \'%s\\n\' "$*" >> "$SIM_WORLD.cp"\n'
          'case "$_last" in */system_ext/*) [ -n "${SIM_SLOW_CP:-}" ] && sleep "$SIM_SLOW_CP" ;; esac\nexec /bin/cp "$@"\n',
}

PKG = {"com.android.systemui": "com.android.systemui", "com.android.launcher3": "com.android.launcher3"}


def fake_apk(tag: str) -> bytes:
    return ("PK-fake-apk " + tag + "\n").encode() * 64


def sha_bytes(data: bytes) -> str:
    import hashlib
    return hashlib.sha256(data).hexdigest()


class DeviceSim:
    """A throwaway phone: a filesystem root, shims on PATH, a world file, and helpers to run the guard."""

    def __init__(self, shell: str = "sh", timing: dict | None = None, extra_env: dict | None = None):
        self._dir = tempfile.TemporaryDirectory(prefix="hsg-")
        self.base = pathlib.Path(os.path.realpath(self._dir.name))
        self.shell = shell
        self.root = self.base / "data" / "haipro" / "shell"
        self.bin = self.base / "bin"
        self.bin.mkdir()
        self.world_path = self.base / "world.json"
        shim = self.bin / "_shim.py"
        shim.write_text(f"#!{sys.executable} -I -S\n" + SHIM)
        shim.chmod(0o755)
        for n in SHIM_NAMES:
            (self.bin / n).symlink_to(shim)
        for n, text in SH_SHIMS.items():
            (self.bin / n).write_text(text)
            (self.bin / n).chmod(0o755)
        self.targets = {
            "com.android.systemui": self.base / "system_ext/priv-app/SystemUI/SystemUI.apk",
            "com.android.launcher3": self.base / "system_ext/priv-app/Launcher3QuickStep/Launcher3QuickStep.apk",
        }
        for proc, path in self.targets.items():
            path.parent.mkdir(parents=True)
            path.write_bytes(fake_apk("golden-" + proc))
            (path.parent / "oat" / "arm64").mkdir(parents=True)
            (path.parent / "oat" / "arm64" / (path.stem + ".odex")).write_bytes(b"odex-golden")
        self.write_world({
            "apks": {}, "targets": {k: str(v) for k, v in self.targets.items()}, "packages": PKG,
            "procs": {"com.android.systemui": {"pid": 1000, "start": 0, "behaviour": "good"},
                      "com.android.launcher3": {"pid": 2000, "start": 0, "behaviour": "good"}},
            "nextPid": 3000, "restartDelay": 0.15, "dieLate": 0.8, "calls": [],
        })
        self.extra_env = dict(extra_env or {})
        self.timing = {"HAIPRO_SHELL_TICK": "0.05", "HAIPRO_SHELL_START_MS": "1500", "HAIPRO_SHELL_PROBE_MS": "1000",
                       "HAIPRO_SHELL_COMMIT_MS": "1200", "HAIPRO_SHELL_SOFT_WAIT_MS": "1500", **(timing or {})}

    # world -----------------------------------------------------------------
    def world(self) -> dict:
        return json.loads(self.world_path.read_text())

    def write_world(self, w: dict) -> None:
        self.world_path.write_text(json.dumps(w))

    def set_behaviour(self, sha: str, behaviour: str) -> None:
        w = self.world()
        w["apks"][sha] = behaviour
        self.write_world(w)

    def calls(self, name: str) -> list:
        return [c for c in self.world()["calls"] if c[0] == name]

    def cp_calls(self) -> list:
        log = pathlib.Path(str(self.world_path) + ".cp")
        return log.read_text().splitlines() if log.exists() else []

    # env / run -------------------------------------------------------------
    def env(self) -> dict:
        env = {"PATH": f"{self.bin}:/usr/bin:/bin:/usr/sbin:/sbin", "HOME": str(self.base), "LC_ALL": "C",
               "SIM_WORLD": str(self.world_path), "HAIPRO_SHELL_ROOT": str(self.root), **self.timing, **self.extra_env}
        return env

    def argv(self, *args: str) -> list:
        return [self.shell, str(GUARD), *args]

    def run(self, *args: str, timeout: float = 60) -> tuple:
        proc = subprocess.run(self.argv(*args), env=self.env(), capture_output=True, text=True, timeout=timeout)
        out = None
        for line in reversed(proc.stdout.splitlines()):
            if line.startswith("{"):
                out = json.loads(line)
                break
        return proc.returncode, out, proc

    def spawn(self, *args: str, **kw) -> subprocess.Popen:
        return subprocess.Popen(self.argv(*args), env=self.env(), stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL, **kw)

    # device files ----------------------------------------------------------
    def udir(self, unit: str) -> pathlib.Path:
        return self.root / unit

    def target(self, unit: str) -> pathlib.Path:
        return self.targets["com.android.systemui" if unit == "systemui" else "com.android.launcher3"]

    def target_sha(self, unit: str) -> str:
        return sha_bytes(self.target(unit).read_bytes())

    def rung(self, unit: str, name: str) -> pathlib.Path:
        """A rollback rung beside the target: .haipro-prev / .haipro-golden."""
        return self.target(unit).parent / f".haipro-{name}"

    def log(self, unit: str) -> str:
        return (self.udir(unit) / "guard.log").read_text()

    def candidate(self, tag: str, behaviour: str = "good") -> tuple:
        data = fake_apk(tag)
        path = self.base / "data" / "local" / "tmp" / f"{tag}.apk"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        sha = sha_bytes(data)
        if behaviour != "good":
            self.set_behaviour(sha, behaviour)
        return path, sha

    def stage(self, unit: str, tag: str, behaviour: str = "good") -> str:
        path, sha = self.candidate(tag, behaviour)
        rc, out, proc = self.run("stage", unit, str(path), sha)
        assert rc == 0, (rc, out, proc.stderr)
        return sha

    def status(self, unit: str) -> dict:
        rc, out, _ = self.run("status", unit)
        assert rc == 0
        return out

    def wait_phase(self, unit: str, phases, timeout: float = 10) -> str:
        deadline = time.time() + timeout
        pending = self.udir(unit) / "pending.json"
        while time.time() < deadline:
            try:
                phase = json.loads(pending.read_text()).get("phase")
            except (OSError, ValueError):
                phase = None
            if phase in phases:
                return phase
            time.sleep(0.02)
        raise AssertionError(f"phase {phases} not reached")

    def wait_result(self, unit: str, cut_id: str, timeout: float = 30) -> dict:
        path = self.udir(unit) / "results" / f"{cut_id}.json"
        deadline = time.time() + timeout
        while time.time() < deadline:
            if path.is_file():
                try:
                    return json.loads(path.read_text())
                except ValueError:
                    pass
            time.sleep(0.05)
        raise AssertionError(f"no result {cut_id}; log:\n" + (self.udir(unit) / "guard.log").read_text()[-2000:])

    def close(self) -> None:
        self._dir.cleanup()


class GuardCase(unittest.TestCase):
    SHELL = "sh"

    def setUp(self):
        self.sim = DeviceSim(self.SHELL)
        self.addCleanup(self.sim.close)
        rc, out, proc = self.sim.run("golden", "systemui")
        self.assertEqual(rc, 0, proc.stdout + proc.stderr)
        self.golden_sha = out["golden"]["sha256"]

    def assert_cut(self, out, outcome, reason=None):
        self.assertIsNotNone(out)
        self.assertEqual(out["outcome"], outcome, out)
        if reason:
            self.assertEqual(out["reason"], reason, out)


class GoldenAndStageTest(GuardCase):
    def test_golden_records_path_owner_label_and_is_never_overwritten(self):
        g = json.loads((self.sim.udir("systemui") / "golden.json").read_text())
        self.assertEqual(g["path"], str(self.sim.target("systemui")))
        self.assertEqual(g["apk"], "SystemUI.apk")
        self.assertEqual(g["label"], "u:object_r:system_file:s0")
        self.assertEqual(g["sha256"], self.sim.target_sha("systemui"))
        self.sim.target("systemui").write_bytes(fake_apk("someone-else"))
        rc, out, _ = self.sim.run("golden", "systemui")
        self.assertEqual(rc, 0)
        self.assertFalse(out["created"])
        self.assertEqual(out["golden"]["sha256"], self.golden_sha)
        # the in-place write also changed the golden link (same inode); golden puts a whole copy back beside the target
        self.assertEqual(sha_bytes(self.sim.rung("systemui", "golden").read_bytes()), self.golden_sha)

    def test_corrupt_golden_is_an_error_not_a_recapture(self):
        (self.sim.udir("systemui") / "golden" / "SystemUI.apk").write_bytes(b"x")
        rc, out, _ = self.sim.run("golden", "systemui")
        self.assertEqual((rc, out["code"]), (1, "GOLDEN_CORRUPT"))

    def test_golden_refuses_when_pm_cannot_resolve(self):
        rc, out, _ = self.sim.run("golden", "launcher")
        self.assertEqual(rc, 0)
        w = self.sim.world()
        w["packages"] = {}
        self.sim.write_world(w)
        shutil.rmtree(self.sim.udir("launcher"))
        rc, out, _ = self.sim.run("golden", "launcher")
        self.assertEqual((rc, out["code"]), (20, "TARGET_UNRESOLVED"))

    def test_pm_that_hangs_is_cut_off(self):
        w = self.sim.world()
        w["pmHang"] = True
        self.sim.write_world(w)
        shutil.rmtree(self.sim.udir("launcher"), ignore_errors=True)
        t0 = time.time()
        rc, out, _ = self.sim.run("golden", "launcher", timeout=30)
        self.assertEqual(rc, 20)
        self.assertLess(time.time() - t0, 15)

    def test_stage_checks_sha_and_unknown_units(self):
        path, sha = self.sim.candidate("a")
        rc, out, _ = self.sim.run("stage", "systemui", str(path), "0" * 64)
        self.assertEqual((rc, out["code"]), (20, "STAGE_SHA_MISMATCH"))
        rc, out, _ = self.sim.run("stage", "nope", str(path), sha)
        self.assertEqual((rc, out["code"]), (20, "UNKNOWN_UNIT"))
        rc, out, _ = self.sim.run("stage", "systemui", "relative.apk", sha)
        self.assertEqual((rc, out["code"]), (20, "BAD_ARGS"))
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assertEqual((rc, out["code"]), (20, "NO_STAGE"))

    def test_cut_without_golden_changes_nothing(self):
        before = self.sim.target_sha("launcher")
        rc, out, _ = self.sim.run("cut", "launcher")
        self.assertEqual((rc, out["code"]), (20, "NO_GOLDEN"))
        self.assertEqual(self.sim.target_sha("launcher"), before)


class CutTest(GuardCase):
    def test_1_normal_commit(self):
        sha = self.sim.stage("systemui", "a")
        rc, out, proc = self.sim.run("cut", "systemui", "--id", "c1", "--pusher", "test")
        self.assertEqual(rc, 0, proc.stdout + (self.sim.udir("systemui") / "guard.log").read_text())
        self.assert_cut(out, "committed", "ok")
        u = self.sim.udir("systemui")
        self.assertEqual(self.sim.target_sha("systemui"), sha)
        self.assertFalse((u / "pending.json").exists())
        self.assertEqual((u / "active").read_text().strip(), sha)
        # prev is a hard link beside the target (no copy under $ROOT)
        self.assertEqual(sha_bytes(self.sim.rung("systemui", "prev").read_bytes()), self.golden_sha)
        self.assertFalse((u / "prev" / "SystemUI.apk").exists())
        self.assertEqual(out["pidBefore"], "1000")
        self.assertNotIn(out["pidAfter"], ("", "1000"))
        for key in ("swapMs", "restartMs", "probeMs", "totalMs"):
            self.assertIsInstance(out[key], int, key)
        # oat/ of the replaced APK is moved aside, then dropped on commit; AOT rebuild runs in the background
        target_dir = self.sim.target("systemui").parent
        self.assertFalse((target_dir / "oat").exists())
        self.assertFalse((target_dir / ".oat.prev").exists())
        self.assertFalse(list(target_dir.glob(".*.next")))
        time.sleep(0.3)
        self.assertTrue(any(c[1:3] == ["package", "compile"] for c in self.sim.calls("cmd")))
        self.assertEqual(self.sim.calls("kill")[0][-1], "1000")
        st = self.sim.status("systemui")
        self.assertEqual(st["unit"]["active"], sha)
        self.assertEqual(st["unit"]["lastResult"]["id"], "c1")
        self.assertIsNone(st["pending"])
        self.assertEqual(json.loads((u / "results" / "c1.json").read_text())["outcome"], "committed")
        json.loads((u / "state.json").read_text())

    def test_2_no_start_rolls_back_and_quarantines(self):
        sha = self.sim.stage("systemui", "bad", "no-start")
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assertEqual(rc, 10)
        self.assert_cut(out, "rolled_back_prev", "no-start")
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertIn(sha, (self.sim.udir("systemui") / "quarantine").read_text().split())
        self.assertTrue((self.sim.target("systemui").parent / "oat" / "arm64" / "SystemUI.odex").is_file())
        self.assertIsInstance(out["recoverMs"], int)
        path, _ = self.sim.candidate("bad")
        rc, out, _ = self.sim.run("stage", "systemui", str(path), sha)
        self.assertEqual((rc, out["code"]), (20, "QUARANTINED"))

    def test_3_flap_rolls_back_on_the_first_change(self):
        self.sim.stage("systemui", "flappy", "flap")
        t0 = time.time()
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assertEqual(rc, 10)
        self.assert_cut(out, "rolled_back_prev", "flap")
        # the new pid showed up and the first flap ended the trial long before the commit window
        self.assertLess(out["restartMs"], 1500)
        self.assertLess(time.time() - t0, 6)

    def test_3b_transient_empty_pidof_is_not_a_flap(self):
        # two empty pidof reads while the new process lives: the guard re-checks and commits
        sha = self.sim.stage("systemui", "blinky", "blink")
        rc, out, proc = self.sim.run("cut", "systemui")
        log = (self.sim.udir("systemui") / "guard.log").read_text()
        self.assertEqual(rc, 0, log)
        self.assert_cut(out, "committed", "ok")
        self.assertEqual(self.sim.target_sha("systemui"), sha)
        self.assertEqual(self.sim.world()["procs"]["com.android.systemui"]["blanked"], 2)
        self.assertIn("still alive (2/3)", log)
        self.assertNotIn("flap", log)

    def test_3c_empty_pidof_that_persists_rolls_back(self):
        # a live pid that pidof keeps missing: three consecutive empty reads end the trial as a flap, fast
        self.sim.stage("systemui", "stuck", "blink-stuck")
        t0 = time.time()
        rc, out, _ = self.sim.run("cut", "systemui")
        log = (self.sim.udir("systemui") / "guard.log").read_text()
        self.assertEqual(rc, 10, log)
        self.assert_cut(out, "rolled_back_prev", "flap")
        self.assertIn("(3 empty reads)", log)
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertLess(out["restartMs"], 1500)
        self.assertLess(time.time() - t0, 10)

    def test_4_probe_failure_and_hung_probe(self):
        self.sim.stage("systemui", "nojson", "probe-fail")
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assert_cut(out, "rolled_back_prev", "probe")
        self.sim.stage("systemui", "hang", "probe-hang")
        t0 = time.time()
        rc, out, _ = self.sim.run("cut", "systemui", timeout=40)
        self.assertEqual(rc, 10)
        self.assert_cut(out, "rolled_back_prev", "probe")
        self.assertLess(time.time() - t0, 10, "a hung probe must be cut off at the probe deadline")

    def test_5_death_inside_the_commit_window(self):
        self.sim.stage("systemui", "late", "die-late")
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assertEqual(rc, 10)
        self.assert_cut(out, "rolled_back_prev", "flap")
        self.assertIsInstance(out["probeMs"], int, "the probe passed before the process died")
        # a pid that is really gone is not debounced: kill -0 confirms the exit on the first empty read
        log = (self.sim.udir("systemui") / "guard.log").read_text()
        self.assertIn("-> none (exited)", log)
        self.assertNotIn("still alive", log)

    def test_6_missing_prev_goes_straight_to_golden(self):
        a = self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        self.sim.stage("systemui", "b", "no-start")
        # cut re-saves prev at step 2; lose it while the trial runs (disk trouble, a hand-cleaned directory)
        proc = self.sim.spawn("cut", "systemui", "--id", "m1")
        self.sim.wait_phase("systemui", ("swapped", "restarted"))
        os.remove(self.sim.rung("systemui", "prev"))
        self.assertFalse((self.sim.udir("systemui") / "prev" / "SystemUI.apk").exists())
        self.assertEqual(proc.wait(30), 11)
        out = self.sim.wait_result("systemui", "m1")
        self.assert_cut(out, "rolled_back_golden", "no-start")
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertNotEqual(self.sim.target_sha("systemui"), a)

    def test_6b_bad_prev_falls_through_to_golden(self):
        self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        b = self.sim.stage("systemui", "b")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        # cutting c will save b as prev; b turns bad after it was committed (a dependency changed under it)
        self.sim.set_behaviour(b, "no-start")
        self.sim.stage("systemui", "c", "flap")
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assertEqual(rc, 11)
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)

    def test_7_stop_and_start_when_rollback_still_fails(self):
        self.sim.set_behaviour(self.golden_sha, "probe-fail")
        self.sim.stage("systemui", "bad", "no-start")
        rc, out, _ = self.sim.run("cut", "systemui", timeout=60)
        self.assertEqual(rc, 12)
        self.assertEqual(out["exit"], 12)
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertEqual(len(self.sim.calls("stop")), 1)
        self.assertEqual(len(self.sim.calls("start")), 1)
        # prev == golden: the same bytes are not tried twice before stop && start
        installs = [l for l in (self.sim.udir("systemui") / "guard.log").read_text().splitlines() if "prev failed" in l]
        self.assertEqual(len(installs), 1)

    def test_7b_distinct_prev_and_golden_both_fail(self):
        a = self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        self.sim.set_behaviour(a, "probe-fail")
        self.sim.set_behaviour(self.golden_sha, "no-start")
        self.sim.stage("systemui", "b", "flap")
        rc, out, _ = self.sim.run("cut", "systemui", timeout=60)
        self.assertEqual(rc, 12)
        log = (self.sim.udir("systemui") / "guard.log").read_text()
        self.assertIn("prev failed", log)
        self.assertIn("golden failed", log)

    def test_res_drift_rebinds_overlays_and_manifest_soft_restarts(self):
        self.sim.stage("systemui", "res")
        rc, out, _ = self.sim.run("cut", "systemui", "--class", "res-drift")
        self.assertEqual(rc, 0)
        ov = [c[1:] for c in self.sim.calls("cmd") if c[1] == "overlay"]
        self.assertIn(["overlay", "disable", "com.taku.lockscreen.overlay"], ov)
        self.assertIn(["overlay", "enable", "com.taku.lockscreen.overlay"], ov)
        self.assertNotIn(["overlay", "disable", "com.example.off"], ov)
        self.sim.stage("systemui", "man")
        rc, out, _ = self.sim.run("cut", "systemui", "--class", "manifest")
        self.assertEqual(rc, 0)
        self.assertEqual(len(self.sim.calls("stop")), 1)
        self.assertEqual(len(self.sim.calls("kill")), 1, "manifest cut uses stop && start, not kill")

    def test_already_active_and_bad_class(self):
        a = self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assertEqual((rc, out["code"]), (20, "ALREADY_ACTIVE"))
        rc, out, _ = self.sim.run("cut", "systemui", "--class", "weird")
        self.assertEqual((rc, out["code"]), (20, "BAD_ARGS"))
        self.assertEqual(self.sim.target_sha("systemui"), a)

    def test_launcher_force_stop_unit(self):
        self.assertEqual(self.sim.run("golden", "launcher")[0], 0)
        sha = self.sim.stage("launcher", "l1")
        rc, out, _ = self.sim.run("cut", "launcher")
        self.assertEqual(rc, 0, out)
        self.assertEqual(self.sim.calls("am")[0][1:], ["force-stop", "com.android.launcher3"])
        self.assertEqual(self.sim.target_sha("launcher"), sha)
        self.sim.stage("launcher", "l2", "probe-fail")
        rc, out, _ = self.sim.run("cut", "launcher")
        self.assert_cut(out, "rolled_back_prev", "probe")
        self.assertEqual(self.sim.target_sha("launcher"), sha)

    def test_target_moved_is_refused(self):
        self.sim.stage("systemui", "a")
        w = self.sim.world()
        w["targets"]["com.android.systemui"] = str(self.sim.base / "elsewhere.apk")
        self.sim.write_world(w)
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assertEqual((rc, out["code"]), (20, "TARGET_MOVED"))
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertFalse((self.sim.udir("systemui") / "pending.json").exists())


class RollbackTest(GuardCase):
    def test_manual_rollback_prev_then_golden(self):
        a = self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        b = self.sim.stage("systemui", "b")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        rc, out, _ = self.sim.run("rollback", "systemui", "prev")
        self.assertEqual((rc, out["outcome"]), (10, "rolled_back_prev"))
        self.assertEqual(self.sim.target_sha("systemui"), a)
        rc, out, _ = self.sim.run("rollback", "systemui", "prev")
        self.assertEqual(out["outcome"], "noop")
        rc, out, _ = self.sim.run("rollback", "systemui", "golden")
        self.assertEqual((rc, out["outcome"]), (11, "rolled_back_golden"))
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        rc, out, _ = self.sim.run("rollback", "systemui", "golden")
        self.assertEqual((rc, out["outcome"]), (0, "noop"))
        self.assertNotIn(b, (self.sim.udir("systemui") / "quarantine").read_text() if
                         (self.sim.udir("systemui") / "quarantine").exists() else "")

    def test_rollback_prev_without_prev_uses_golden(self):
        rc, out, _ = self.sim.run("rollback", "systemui", "prev")
        self.assertEqual(out["outcome"], "noop")  # nothing was ever cut: golden is active
        self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        os.remove(self.sim.rung("systemui", "prev"))
        rc, out, _ = self.sim.run("rollback", "systemui", "prev")
        self.assertEqual((rc, out["outcome"]), (11, "rolled_back_golden"))


class FastRollbackTest(GuardCase):
    """Rollback rungs are hard links beside the target, so a rollback is ln + rename, never a copy across partitions
    (the Pixel 9 round: 43 MB copy + sync made a SystemUI recovery take 16.8-19.7 s)."""

    def test_rungs_are_links_beside_the_target_and_rollback_copies_nothing(self):
        tgt, golden, prev = self.sim.target("systemui"), self.sim.rung("systemui", "golden"), self.sim.rung("systemui", "prev")
        self.assertEqual(golden.stat().st_ino, tgt.stat().st_ino, "golden is linked at capture, not copied")
        self.assertFalse(golden.name.endswith(".apk"), "PackageManager would parse a *.apk beside the target as a split")
        a = self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        self.assertEqual(prev.stat().st_ino, golden.stat().st_ino)
        st = self.sim.status("systemui")["unit"]
        self.assertEqual(st["linked"], {"prev": True, "golden": True})
        self.sim.stage("systemui", "bad", "flap")
        cps_before = len(self.sim.cp_calls())
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assertEqual(rc, 10)
        self.assert_cut(out, "rolled_back_prev", "flap")
        self.assertEqual(self.sim.target_sha("systemui"), a)
        self.assertEqual(tgt.stat().st_ino, prev.stat().st_ino, "prev went back as a link")
        cps = self.sim.cp_calls()[cps_before:]
        self.assertEqual(len(cps), 1, cps)  # the candidate only (stage/ -> beside the target); the rollback copied nothing
        self.assertIn("install link .haipro-prev", self.sim.log("systemui"))
        rc, out, _ = self.sim.run("rollback", "systemui", "golden")
        self.assertEqual((rc, out["outcome"]), (11, "rolled_back_golden"))
        self.assertEqual(tgt.stat().st_ino, golden.stat().st_ino)
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertFalse(list(tgt.parent.glob(".*.next")) + list(tgt.parent.glob(".haipro-*.tmp")))

    def _slow_copy_recovery(self, extra_env):
        sim = DeviceSim(extra_env={"SIM_SLOW_CP": "2.5", **extra_env})
        self.addCleanup(sim.close)
        self.assertEqual(sim.run("golden", "systemui")[0], 0)
        sim.stage("systemui", "bad", "flap")
        rc, out, _ = sim.run("cut", "systemui")
        self.assertEqual(rc, 10, sim.log("systemui"))
        self.assert_cut(out, "rolled_back_prev", "flap")
        return out, sim

    def test_recovery_time_does_not_depend_on_the_copy(self):
        # every copy onto the system partition costs 2.5 s here; the link path recovers without paying it
        linked, sim = self._slow_copy_recovery({})
        self.assertIn("install link .haipro-prev", sim.log("systemui"))
        copied, sim = self._slow_copy_recovery({"SIM_NO_LINK": "1"})
        self.assertIn("install copy SystemUI.apk", sim.log("systemui"))
        self.assertGreaterEqual(copied["recoverMs"], 2500, copied)
        self.assertGreaterEqual(copied["recoverMs"] - linked["recoverMs"], 2000, (linked, copied))

    def test_without_hard_links_it_falls_back_to_copies(self):
        sim = DeviceSim(extra_env={"SIM_NO_LINK": "1"})
        self.addCleanup(sim.close)
        self.assertEqual(sim.run("golden", "systemui")[0], 0)
        golden = sim.rung("systemui", "golden")
        self.assertEqual(sha_bytes(golden.read_bytes()), self.golden_sha)  # one copy beside the target instead
        self.assertNotEqual(golden.stat().st_ino, sim.target("systemui").stat().st_ino)
        a = sim.stage("systemui", "a")
        self.assertEqual(sim.run("cut", "systemui")[0], 0)
        self.assertFalse(sim.rung("systemui", "prev").exists())
        self.assertEqual(sha_bytes((sim.udir("systemui") / "prev" / "SystemUI.apk").read_bytes()), self.golden_sha)
        self.assertEqual(sim.status("systemui")["unit"]["linked"], {"prev": False, "golden": True})
        b = sim.stage("systemui", "b")
        self.assertEqual(sim.run("cut", "systemui")[0], 0)
        sim.stage("systemui", "bad", "no-start")
        rc, out, _ = sim.run("cut", "systemui")
        self.assertEqual((rc, out["outcome"]), (10, "rolled_back_prev"))
        self.assertEqual(sim.target_sha("systemui"), b)
        self.assertNotEqual(sim.target_sha("systemui"), a)
        rc, out, _ = sim.run("rollback", "systemui", "golden")
        self.assertEqual((rc, out["outcome"]), (11, "rolled_back_golden"))
        self.assertEqual(sim.target_sha("systemui"), self.golden_sha)
        self.assertIn("install copy .haipro-golden", sim.log("systemui"))

    def test_a_damaged_link_falls_back_to_the_copy_under_root(self):
        self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        golden = self.sim.rung("systemui", "golden")
        golden.unlink()
        golden.write_bytes(b"not the golden APK")
        rc, out, _ = self.sim.run("rollback", "systemui", "golden")
        self.assertEqual((rc, out["outcome"]), (11, "rolled_back_golden"))
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertIn("install copy SystemUI.apk", self.sim.log("systemui"))

    def test_boot_recovery_uses_the_links(self):
        a = self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        sha = self.sim.stage("systemui", "x")
        proc = self.sim.spawn("cut", "systemui", "--id", "k9")
        self.sim.wait_phase("systemui", ("restarted",))
        proc.send_signal(signal.SIGKILL)
        proc.wait(5)
        self.assertEqual(self.sim.target_sha("systemui"), sha)
        self.assertEqual(self.sim.run("boot")[0], 0)
        self.assertEqual(self.sim.target_sha("systemui"), a)
        self.assertEqual(self.sim.target("systemui").stat().st_ino, self.sim.rung("systemui", "prev").stat().st_ino)


class CrashAndBootTest(GuardCase):
    def _kill9_mid_trial(self, phase):
        sha = self.sim.stage("systemui", "x")
        proc = self.sim.spawn("cut", "systemui", "--id", "k1")
        self.sim.wait_phase("systemui", (phase,))
        proc.send_signal(signal.SIGKILL)
        proc.wait(5)
        return sha

    def test_8_boot_with_pending_restores_before_zygote(self):
        sha = self._kill9_mid_trial("restarted")
        self.assertEqual(self.sim.target_sha("systemui"), sha)
        st = self.sim.status("systemui")
        self.assertTrue(st["orphan"])
        rc, out, _ = self.sim.run("boot")
        self.assertEqual(rc, 0)
        u = self.sim.udir("systemui")
        self.assertFalse((u / "pending.json").exists())
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertIn(sha, (u / "quarantine").read_text().split())
        last = json.loads((u / "last.json").read_text())
        self.assertEqual((last["op"], last["outcome"], last["id"]), ("boot", "rolled_back_prev", "k1"))
        self.assertTrue((self.sim.target("systemui").parent / "oat").is_dir())
        self.assertEqual(self.sim.calls("kill")[-1][-1], "1000", "boot restarts nothing")
        self.assertFalse((self.sim.root / ".lock").exists())

    def test_8b_pending_written_but_never_swapped(self):
        # kill -9 right after arming: the target still holds the APK in service
        self.sim.stage("systemui", "y")
        u = self.sim.udir("systemui")
        pending = {"unit": "systemui", "id": "k2", "target": str(self.sim.target("systemui")),
                   "stagedSha": "f" * 64, "prevSha": self.golden_sha, "class": "code-only", "armedAtMs": 1,
                   "deadlineMs": 1, "pusher": "", "guardPid": 999999, "phase": "armed"}
        (u / "pending.json").write_text(json.dumps(pending, separators=(",", ":")) + "\n")
        target_dir = self.sim.target("systemui").parent
        (target_dir / "oat").rename(target_dir / ".oat.prev")  # the crash came after step 2's oat move
        rc, _, _ = self.sim.run("boot")
        self.assertEqual(rc, 0)
        self.assertFalse((u / "pending.json").exists())
        self.assertTrue((target_dir / "oat").is_dir())
        self.assertFalse((u / "quarantine").exists() and "f" * 64 in (u / "quarantine").read_text())
        self.assertEqual(json.loads((u / "last.json").read_text())["outcome"], "aborted")

    def test_kill9_then_any_guard_call_recovers_live(self):
        sha = self._kill9_mid_trial("swapped")
        rc, out, _ = self.sim.run("recover")
        self.assertEqual(rc, 0)
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        last = json.loads((self.sim.udir("systemui") / "last.json").read_text())
        self.assertEqual((last["op"], last["outcome"]), ("recover", "rolled_back_prev"))
        self.assertIn(sha, (self.sim.udir("systemui") / "quarantine").read_text())
        # the stale lock of the killed guard was taken over
        self.assertFalse((self.sim.root / ".lock").exists())

    def test_kill9_then_next_cut_recovers_first(self):
        self._kill9_mid_trial("restarted")
        b = self.sim.stage("systemui", "next")  # stage itself recovers the orphan first
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assertEqual(rc, 0)
        self.assertEqual(self.sim.target_sha("systemui"), b)

    def test_9_three_unfinished_boots_go_golden(self):
        a = self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        for n in (1, 2):
            self.assertEqual(self.sim.run("boot")[0], 0)
            self.assertEqual(self.sim.target_sha("systemui"), a, n)
        self.assertEqual(self.sim.run("boot")[0], 0)
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertTrue((self.sim.root / "evolve-clean-requested").exists())
        st = self.sim.run("status")[1]
        self.assertEqual(st["bootAttempts"], 3)
        self.assertTrue(st["evolveCleanRequested"])
        self.assertEqual(st["units"]["systemui"]["state"]["active"], "golden")
        self.assertEqual(self.sim.run("boot-ok")[0], 0)
        self.assertEqual((self.sim.root / "boot-attempts").read_text().strip(), "0")

    def test_boot_ok_between_boots_resets_the_count(self):
        a = self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        for _ in range(5):
            self.sim.run("boot")
            self.sim.run("boot-ok")
        self.assertEqual(self.sim.target_sha("systemui"), a)

    def test_10_pusher_disappears_detached(self):
        sha = self.sim.stage("systemui", "bad", "no-start")
        # The pusher is a shell that starts the detached trial and is killed straight away.
        pusher = subprocess.Popen([self.sim.shell, "-c", f"{self.sim.shell} {GUARD} cut systemui --detach --id p1; "
                                   "sleep 30"], env=self.sim.env(), stdout=subprocess.PIPE, text=True,
                                  start_new_session=True)
        line = pusher.stdout.readline()
        self.assertEqual(json.loads(line)["detached"], True)
        os.killpg(pusher.pid, signal.SIGKILL)
        pusher.wait(5)
        res = self.sim.wait_result("systemui", "p1")
        self.assertEqual(res["outcome"], "rolled_back_prev")
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertIn(sha, (self.sim.udir("systemui") / "quarantine").read_text())

    def test_10b_hangup_of_a_foreground_cut_does_not_stop_it(self):
        sha = self.sim.stage("systemui", "good")
        proc = self.sim.spawn("cut", "systemui", "--id", "h1")
        self.sim.wait_phase("systemui", ("swapped", "restarted"))
        proc.send_signal(signal.SIGHUP)
        proc.send_signal(signal.SIGINT)
        res = self.sim.wait_result("systemui", "h1")
        self.assertEqual(res["outcome"], "committed")
        self.assertEqual(self.sim.target_sha("systemui"), sha)
        proc.wait(5)


class ConcurrencyTest(GuardCase):
    def test_two_cuts_at_once_one_is_refused(self):
        self.sim.stage("systemui", "a")
        first = self.sim.spawn("cut", "systemui", "--id", "one")
        self.sim.wait_phase("systemui", ("armed", "prev-saved", "swapped", "restarted"))
        rc, out, _ = self.sim.run("cut", "systemui", "--id", "two")
        self.assertEqual((rc, out["code"]), (20, "LOCKED"))
        rc, out, _ = self.sim.run("cut", "systemui", "--detach", "--id", "three")
        self.assertEqual(rc, 0)
        res3 = self.sim.wait_result("systemui", "three")
        self.assertEqual((res3["outcome"], res3["code"]), ("rejected", "LOCKED"))
        first.wait(30)
        self.assertEqual(first.returncode, 0)
        self.assertEqual(json.loads((self.sim.udir("systemui") / "results" / "one.json").read_text())["outcome"],
                         "committed")

    def test_parallel_detached_cuts_settle_to_one_commit(self):
        self.sim.stage("systemui", "a")
        procs = [self.sim.spawn("cut", "systemui", "--detach", "--id", f"p{i}") for i in range(4)]
        for p in procs:
            p.wait(10)
        results = [self.sim.wait_result("systemui", f"p{i}") for i in range(4)]
        deadline = time.time() + 5  # the committing guard writes its result, then drops the lock
        while (self.sim.root / ".lock").exists() and time.time() < deadline:
            time.sleep(0.05)
        outcomes = sorted(r["outcome"] for r in results)
        self.assertEqual(outcomes.count("committed"), 1, results)
        self.assertTrue(all(r.get("code") in ("LOCKED", "ALREADY_ACTIVE") for r in results
                            if r["outcome"] == "rejected"), results)
        self.assertFalse((self.sim.root / ".lock").exists())

    def test_stale_lock_with_a_dead_owner_is_taken_over(self):
        lock = self.sim.root / ".lock"
        lock.mkdir(parents=True)
        (lock / "pid").write_text("999999\n")
        rc, out, _ = self.sim.run("status", "systemui")
        self.assertEqual(rc, 0)  # status takes no lock
        self.sim.stage("systemui", "a")
        self.assertFalse(lock.exists())

    def test_live_lock_owner_is_respected(self):
        lock = self.sim.root / ".lock"
        lock.mkdir(parents=True)
        holder = subprocess.Popen(["sleep", "30"])
        self.addCleanup(holder.kill)
        (lock / "pid").write_text(f"{holder.pid}\n")
        path, sha = self.sim.candidate("a")
        rc, out, _ = self.sim.run("stage", "systemui", str(path), sha)
        # macOS has no /proc to tell a reused pid from a guard, so a live pid holds the lock
        self.assertEqual((rc, out["code"]), (20, "LOCKED"))


class StaticTest(unittest.TestCase):
    def test_unit_table_matches_units_json(self):
        units = json.loads(UNITS_JSON.read_text())["units"]
        text = GUARD.read_text()
        for name, u in units.items():
            block = text.split(f"    {name})\n", 1)[1].split(";;", 1)[0]
            self.assertIn(f"U_PKG={u['package']}", block)
            self.assertIn(f"U_PROC={u['process']}", block)
            self.assertIn(f'U_RESTART="{u["restart"]}"', block)
            self.assertIn(f'U_PROBE="{" ".join(u["probe"]["argv"])}"', block)
            expect = u["probe"]["expect"]
            self.assertTrue(f"U_EXPECT={expect}" in block or f'U_EXPECT="{expect}"' in block, name)
            self.assertIn(f"U_PROBE_MS={u['probeDeadlineMs']}", block)
            self.assertIn(f"U_COMMIT_MS={u['commitWindowMs']}", block)
        self.assertIn(f'UNITS="{" ".join(units)}"', text)

    def test_posix_toybox_only(self):
        text = GUARD.read_text()
        code = "\n".join(l for l in text.splitlines() if not l.lstrip().startswith("#"))
        for banned in ("awk ", "[[", "local ", "function ", "$((10#", "date +%s%3N", "readlink -f", "mktemp",
                       "python", "bash"):
            self.assertNotIn(banned, code, banned)
        # epoch milliseconds never enter arithmetic (32-bit mksh)
        self.assertNotIn("$(( $(date", code)

    def test_rc_runs_boot_and_boot_ok(self):
        rc = (SHELL_DIR / "haipro-shell-guard.rc").read_text()
        self.assertIn("on post-fs-data\n    exec u:r:su:s0 root root -- /system/bin/sh "
                      "/system_ext/bin/haipro-shell-guard boot\n", rc)
        self.assertIn("on property:sys.boot_completed=1\n    exec u:r:su:s0 root root -- /system/bin/sh "
                      "/system_ext/bin/haipro-shell-guard boot-ok\n", rc)

    @unittest.skipUnless(shutil.which("shellcheck"), "shellcheck not installed")
    def test_shellcheck_clean(self):
        proc = subprocess.run(["shellcheck", "-s", "sh", str(GUARD)], capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stdout)

    def test_parses_under_every_available_shell(self):
        for sh in ("sh", "dash", "bash", "mksh", "busybox"):
            exe = shutil.which(sh)
            if not exe:
                continue
            argv = [exe, "sh", "-n", str(GUARD)] if sh == "busybox" else [exe, "-n", str(GUARD)]
            self.assertEqual(subprocess.run(argv).returncode, 0, sh)


@unittest.skipUnless(shutil.which("dash"), "dash not installed")
class DashCutTest(GuardCase):
    """The core branches again under dash (closest to a minimal POSIX sh on the host)."""

    SHELL = "dash"

    def test_commit_rollback_and_boot(self):
        a = self.sim.stage("systemui", "a")
        self.assertEqual(self.sim.run("cut", "systemui")[0], 0)
        self.sim.stage("systemui", "bad", "no-start")
        rc, out, _ = self.sim.run("cut", "systemui")
        self.assertEqual((rc, out["outcome"]), (10, "rolled_back_prev"))
        self.assertEqual(self.sim.target_sha("systemui"), a)
        for _ in range(3):
            self.sim.run("boot")
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)

    def test_detached_pusher_gone(self):
        self.sim.stage("systemui", "bad", "flap")
        rc, out, _ = self.sim.run("cut", "systemui", "--detach", "--id", "d1")
        self.assertEqual(rc, 0)
        self.assertEqual(self.sim.wait_result("systemui", "d1")["outcome"], "rolled_back_prev")


if __name__ == "__main__":
    unittest.main()

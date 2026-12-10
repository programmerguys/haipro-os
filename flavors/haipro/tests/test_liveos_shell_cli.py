# SPDX-License-Identifier: Apache-2.0
"""PR A4: flavors/haipro/liveos/cli/shell.py (`haipro live shell …`) against a fake adb.

The fake adb is a real one in miniature: `adb shell "<root prefix> sh -c '…'"` runs the script locally under the simulated
phone of test_liveos_shell_guard (device paths mapped into a temp root), `push` / `pull` copy files, `reboot` runs the
boot guard. So `cut`, `rollback`, `status` and the three drills drive the real guard.sh end to end; the CLI-only
paths (units, build, diff, cert checks, ship_backend, --json shapes, exit codes) are checked directly.
"""

from __future__ import annotations

import contextlib
import io
import json
import os
import pathlib
import shlex
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import unittest
import zipfile
from unittest import mock

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
sys.path.insert(0, str(HAIPRO / "ota"))
sys.path.insert(0, str(HAIPRO))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import haipro_hot  # noqa: E402
from liveos.cli import _adb  # noqa: E402
from liveos.cli import shell as cli  # noqa: E402
from liveos.shell import apkdiff, build_tree  # noqa: E402
from test_liveos_shell_apkdiff import BASE, sign_block, write_apk  # noqa: E402
from test_liveos_shell_guard import DeviceSim, sha_bytes  # noqa: E402

SERIAL = "PIXEL9TEST"


class FakeAdb:
    """subprocess.run / Popen stand-in that serves adb against a DeviceSim."""

    def __init__(self, sim: DeviceSim):
        self.sim = sim
        self.map = [("/data/haipro/shell", str(sim.root)), ("/system_ext", str(sim.base / "system_ext")),
                    ("/data/local/tmp", str(sim.base / "data" / "local" / "tmp"))]
        (sim.base / "system_ext" / "bin").mkdir(parents=True, exist_ok=True)
        (sim.base / "system_ext" / "etc" / "init").mkdir(parents=True, exist_ok=True)
        (sim.base / "data" / "local" / "tmp").mkdir(parents=True, exist_ok=True)
        self.calls = []
        self.spawned = []
        self.fail_next_shell = 0
        self.rebooted = 0

    def dev(self, path: str) -> str:
        for remote, local in self.map:
            if path.startswith(remote):
                return local + path[len(remote):]
        return path

    def rewrite(self, script: str) -> str:
        for remote, local in self.map:
            script = script.replace(remote, local)
        return script

    def _done(self, rc=0, out="", err=""):
        return subprocess.CompletedProcess([], rc, out, err)

    def __call__(self, cmd, **kw):
        self.calls.append(cmd)
        if cmd[:2] == ["adb", "devices"]:
            return self._done(0, f"List of devices attached\n{SERIAL}\tdevice\n")
        assert cmd[:3] == ["adb", "-s", SERIAL], cmd
        verb, rest = cmd[3], cmd[4:]
        if verb == "shell":
            if self.fail_next_shell:
                self.fail_next_shell -= 1
                return self._done(255, "", "error: device offline")
            if len(rest) == 1 and rest[0].startswith(_adb.ROOT_SH_C):
                inner = shlex.split(rest[0][len(_adb.ROOT_SH_C):])[0]
                proc = subprocess.run(["sh", "-c", self.rewrite(inner)], env=self.sim.env(), capture_output=True,
                                      text=True, timeout=kw.get("timeout") or 120)
                return self._done(proc.returncode, proc.stdout, proc.stderr)
            if rest == ["date", "+%s"]:
                return self._done(0, "1765400000\n")
            if rest == ["getprop", "sys.boot_completed"]:
                return self._done(0, "1\n")
            raise AssertionError(f"unexpected adb shell {rest}")
        if verb == "push":
            shutil.copyfile(rest[0], self.dev(rest[1]))
            return self._done(0, "1 file pushed")
        if verb == "pull":
            shutil.copyfile(self.dev(rest[0]), rest[1])
            return self._done(0, "1 file pulled")
        if verb == "reboot":
            self.reboot()
            return self._done(0)
        if verb == "wait-for-device":
            return self._done(0)
        if verb == "logcat":
            return self._done(0, "--------- beginning of main\n")
        raise AssertionError(f"unexpected adb {cmd}")

    def reboot(self):
        """Every process dies, init runs the boot guard before zygote, then the system comes back."""
        self.rebooted += 1
        w = self.sim.world()
        for p in w["procs"].values():
            p["dead"] = True
        self.sim.write_world(w)
        boot = subprocess.run(["sh", self.dev(cli.GUARD_REMOTE), "boot"], env=self.sim.env(), capture_output=True,
                              text=True)
        assert boot.returncode == 0, boot.stdout + boot.stderr
        start = subprocess.run(["start"], env=self.sim.env())  # the start shim restarts every process
        assert start.returncode == 0
        subprocess.run(["sh", self.dev(cli.GUARD_REMOTE), "boot-ok"], env=self.sim.env(), check=True)

    def popen(self, cmd, **kw):
        """A foreground `adb shell`. Killing the adb client hangs up the remote shell: SIGHUP to its group."""
        assert cmd[3] == "shell"
        inner = shlex.split(cmd[4][len(_adb.ROOT_SH_C):])[0]
        proc = subprocess.Popen(["sh", "-c", self.rewrite(inner)], env=self.sim.env(), stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL, start_new_session=True)
        sim_procs = self.spawned

        class AdbClient:
            def kill(self_inner):
                os.killpg(proc.pid, signal.SIGHUP)
                sim_procs.append(proc)

        return AdbClient()


def real_apk(path: pathlib.Path, *, tag="golden", manifest=b"<manifest v1>", resources=BASE, cert=b"CERT-platform"):
    write_apk(path, manifest=manifest, resources=resources, dex=b"dex\n035\0" + tag.encode())
    if cert:
        sign_block(path, [cert])
    return path


class CliCase(unittest.TestCase):
    def setUp(self):
        self.sim = DeviceSim("sh")
        self.addCleanup(self.sim.close)
        # the phone's SystemUI is a real (tiny) APK so diff / certificates work
        self.golden_path = real_apk(self.sim.target("systemui"))
        self.golden_sha = sha_bytes(self.golden_path.read_bytes())
        real_apk(self.sim.target("launcher"), tag="launcher")
        self.adb = FakeAdb(self.sim)
        self.work = pathlib.Path(tempfile.mkdtemp(prefix="hsc-"))
        self.addCleanup(shutil.rmtree, self.work, True)
        env = mock.patch.dict(os.environ, {"HAIPRO_SHELL_CACHE": str(self.work / "cache"), "HAIPRO_SERIAL": SERIAL})
        env.start()
        self.addCleanup(env.stop)
        os.environ.pop(build_tree.BUILDER_ENV, None)

    def run_cli(self, *argv):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = cli.main(list(argv), runner=self.adb, spawner=self.adb.popen)
        text = out.getvalue().strip()
        obj = json.loads(text) if "--json" in argv and text.startswith("{") else None
        return code, obj, text, err.getvalue()

    def candidate(self, tag, behaviour="good", **kw):
        path = real_apk(self.work / f"{tag}.apk", tag=tag, **kw)
        if behaviour != "good":
            self.sim.set_behaviour(sha_bytes(path.read_bytes()), behaviour)
        return path


class UnitsAndShipTest(CliCase):
    def test_units_json_and_human(self):
        code, obj, _, _ = self.run_cli("units", "--json")
        self.assertEqual(code, 0)
        self.assertEqual(obj["schema"], "haipro.shell-units/1")
        self.assertEqual(obj["units"]["systemui"]["soongModule"], "SystemUI")
        self.assertEqual(obj["units"]["launcher"]["restart"], "force-stop")
        code, _, text, _ = self.run_cli("units")
        self.assertIn("systemui\tcom.android.systemui\tSystemUI\trestart=kill", text)

    def test_units_json_matches_the_hot_router_fallback(self):
        pairs = sorted((src, name) for name, u in cli.load_units().items() for src in u["sources"])
        self.assertEqual(pairs, sorted(haipro_hot.SHELL_UNIT_SOURCES))
        self.assertEqual(sorted(haipro_hot._shell_units(REPO_ROOT)), sorted(haipro_hot.SHELL_UNIT_SOURCES))

    def test_unknown_unit(self):
        code, obj, _, _ = self.run_cli("status", "--unit", "nope", "--json")
        self.assertEqual((code, obj["code"]), (20, "UNKNOWN_UNIT"))

    def test_ship_backend_contract(self):
        self.assertIsNone(cli.ship_backend(REPO_ROOT))
        self.assertIsNone(haipro_hot.detect_shell_backend(REPO_ROOT))
        plan = haipro_hot.plan_hot_ship(haipro_hot.parse_git_name_status(
            "M\tsystem/island/src/com/android/systemui/taku/island/IslandPolicy.kt\n"), repo_root=REPO_ROOT)
        self.assertTrue(plan["blocked"], "without a builder the lane keeps blocking with exit code 3")
        cfg = self.work / "builder.json"
        cfg.write_text(json.dumps({"schema": build_tree.SCHEMA, "transport": "docker", "image": "img:1",
                                   "volume": "src", "lunch": "lineage_tokay-bp4a-userdebug"}))
        with mock.patch.dict(os.environ, {build_tree.BUILDER_ENV: str(cfg)}):
            self.assertEqual(cli.ship_backend(REPO_ROOT), "tree")
            self.assertEqual(haipro_hot.detect_shell_backend(REPO_ROOT), "tree")
            plan = haipro_hot.plan_hot_ship(haipro_hot.parse_git_name_status(
                "M\timage/recents/manifest.json\n"), repo_root=REPO_ROOT)
            self.assertFalse(plan["blocked"])
            cmds = [" ".join(c["cmd"]) for c in plan["commands"] if c["track"] == haipro_hot.TRACK_SHELL_WARM]
            self.assertTrue(any("live shell build --unit launcher --backend tree" in c for c in cmds), cmds)

    def test_live_router_reaches_the_tool(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = haipro_hot.run_live(["shell", "units", "--json"], repo_root=REPO_ROOT)
        self.assertEqual(code, 0)
        self.assertIn("systemui", json.loads(out.getvalue())["units"])


class BuildTest(CliCase):
    def test_prebuilt_copies_and_records(self):
        apk = self.candidate("pre")
        code, obj, _, _ = self.run_cli("build", "--unit", "systemui", "--backend", "prebuilt", "--apk", str(apk),
                                       "--out", str(self.work / "out"), "--json")
        self.assertEqual(code, 0)
        self.assertEqual(obj["backend"], "prebuilt")
        self.assertEqual(obj["sha256"], sha_bytes(apk.read_bytes()))
        self.assertTrue((self.work / "out" / "systemui.apk").is_file())
        self.assertEqual(json.loads((self.work / "out" / "build.json").read_text())["sha256"], obj["sha256"])
        code, obj, _, _ = self.run_cli("build", "--unit", "systemui", "--backend", "prebuilt", "--json",
                                       "--out", str(self.work / "o2"))
        self.assertEqual((code, obj["code"]), (20, "BAD_ARGS"))

    def test_tree_without_builder_is_refused(self):
        code, obj, _, _ = self.run_cli("build", "--unit", "systemui", "--backend", "tree", "--json",
                                       "--out", str(self.work / "o"))
        self.assertEqual((code, obj["code"]), (20, "BUILDER_UNCONFIGURED"))

    def test_tree_docker_plan(self):
        cfg = self.work / "b.json"
        cfg.write_text(json.dumps({"schema": build_tree.SCHEMA, "transport": "docker", "image": "taku-builder:7",
                                   "volume": "taku-src", "lunch": "lineage_tokay-bp4a-userdebug", "jobs": 4,
                                   "memoryGiB": 24}))
        code, obj, _, _ = self.run_cli("build", "--unit", "systemui", "--backend", "tree", "--builder", str(cfg),
                                       "--dry-run", "--json", "--out", str(self.work / "o"))
        self.assertEqual(code, 0)
        (cmd,) = obj["commands"]
        self.assertEqual(cmd[:3], ["nice", "-n", "10"])
        self.assertIn("--network=none", cmd)
        self.assertIn("type=volume,source=taku-src,target=/src", cmd)
        self.assertIn(f"type=bind,source={REPO_ROOT.resolve()},target=/taku,readonly", cmd)
        script = cmd[-1]
        self.assertIn("python3 /taku/image/apply-island-patches.py --source-root /src --results-dir /results", script)
        self.assertIn("apply-lockscreen-patches.py", script)
        self.assertIn("lunch lineage_tokay-bp4a-userdebug", script)
        self.assertIn("nice -n 10 m -j4 SystemUI", script)
        self.assertIn("'*app/SystemUI/SystemUI.apk'", script)

    def test_tree_runs_steps_and_records(self):
        cfg = self.work / "b.json"
        cfg.write_text(json.dumps({"schema": build_tree.SCHEMA, "transport": "ssh", "host": "builder",
                                   "tree": "/srv/lineage", "workdir": "/srv/hs", "lunch": "lineage_tokay-bp4a-userdebug"}))
        out_dir = self.work / "built"
        seen = []

        def runner(cmd, **kw):
            seen.append(cmd)
            if cmd[0] == "scp" and cmd[-1].endswith("launcher.apk"):
                pathlib.Path(cmd[-1]).write_bytes(b"apk-bytes")
            if cmd[0] == "scp" and cmd[-1].endswith("installed-path.txt"):
                pathlib.Path(cmd[-1]).write_text("out/target/product/tokay/system_ext/priv-app/Launcher3QuickStep/"
                                                 "Launcher3QuickStep.apk\n")
            if cmd[:2] == ["git", "-C"]:
                return subprocess.CompletedProcess(cmd, 0, "abc123\n", "")
            return subprocess.CompletedProcess(cmd, 0, "", "")

        rec = build_tree.build(REPO_ROOT, "launcher", cli.load_units()["launcher"], out_dir, builder=str(cfg),
                               runner=runner)
        self.assertEqual(rec["sha256"], sha_bytes(b"apk-bytes"))
        self.assertEqual(rec["sourceCommit"], "abc123")
        self.assertTrue(rec["installedPath"].endswith("Launcher3QuickStep.apk"))
        kinds = [c[0] for c in seen]
        self.assertEqual(kinds, ["ssh", "rsync", "ssh", "scp", "scp", "git"])
        self.assertIn("./image/recents/", seen[1])
        self.assertIn("nice -n 10 m -j4 Launcher3QuickStep", seen[2][2])
        self.assertIn("apply-recents-patches.py", seen[2][2])
        self.assertIn("apply-launcher-patches.py", seen[2][2])

        def failing(cmd, **kw):
            return subprocess.CompletedProcess(cmd, 2, "", "")

        with self.assertRaises(build_tree.BuildError) as ctx:
            build_tree.build(REPO_ROOT, "launcher", cli.load_units()["launcher"], self.work / "f", builder=str(cfg),
                             runner=failing)
        self.assertEqual(ctx.exception.code, "BUILD_FAILED")

    def test_builder_validation(self):
        good = {"schema": build_tree.SCHEMA, "transport": "docker", "image": "i", "volume": "v",
                "lunch": "lineage_tokay-bp4a-userdebug"}
        build_tree.validate_builder(good)
        for bad in ({**good, "schema": "x"}, {**good, "transport": "ftp"}, {**good, "lunch": "rm -rf /"},
                    {**good, "jobs": 0}, {**good, "jobs": True}, {**good, "image": "a b"},
                    {"schema": build_tree.SCHEMA, "transport": "ssh", "host": "-oProxyCommand=x", "tree": "/t",
                     "workdir": "/w", "lunch": "a-b-userdebug"},
                    {"schema": build_tree.SCHEMA, "transport": "ssh", "host": "h", "tree": "rel", "workdir": "/w",
                     "lunch": "a-b-userdebug"},
                    {"schema": build_tree.SCHEMA, "transport": "ssh", "host": "h", "tree": "/t/../etc",
                     "workdir": "/w", "lunch": "a-b-userdebug"}):
            with self.assertRaises(build_tree.BuildError, msg=bad):
                build_tree.validate_builder(bad)
        self.assertFalse(build_tree.ship_ready({}))
        self.assertFalse(build_tree.ship_ready({build_tree.BUILDER_ENV: str(self.work / "missing.json")}))


class DiffTest(CliCase):
    def test_diff_against_a_local_golden(self):
        cand = self.candidate("c", manifest=b"<manifest v2>")
        code, obj, _, _ = self.run_cli("diff", "--unit", "systemui", "--apk", str(cand), "--golden",
                                       str(self.golden_path), "--json")
        self.assertEqual((code, obj["class"]), (0, "manifest"))

    def test_diff_pulls_the_device_golden(self):
        cand = self.candidate("c", resources={**BASE, "string/island_title": 0x7F010009})
        code, obj, _, _ = self.run_cli("diff", "--unit", "systemui", "--apk", str(cand), "--json")
        self.assertEqual((code, obj["class"]), (0, "res-drift"))
        cached = list((self.work / "cache").rglob("*.apk"))
        self.assertEqual([sha_bytes(p.read_bytes()) for p in cached], [self.golden_sha])

    def test_cert_checks(self):
        same = self.candidate("s")
        self.assertEqual(cli.check_certs(same, self.golden_path)["certs"],
                         apkdiff.signer_certs(str(self.golden_path))["certs"])
        other = self.candidate("o", cert=b"CERT-other")
        with self.assertRaises(cli.ShellError) as ctx:
            cli.check_certs(other, self.golden_path)
        self.assertEqual((ctx.exception.code, ctx.exception.exit_code), ("CERT_MISMATCH", 20))
        unsigned = self.candidate("u", cert=None)
        with mock.patch.object(cli, "_apksigner", return_value=None):
            with self.assertRaises(cli.ShellError) as ctx:
                cli.check_certs(unsigned, self.golden_path)
        self.assertEqual(ctx.exception.code, "CERT_CHECK_UNAVAILABLE")

        def fake_apksigner(cmd, **kw):
            return subprocess.CompletedProcess(cmd, 0, "Signer #1 certificate SHA-256 digest: "
                                               + apkdiff.signer_certs(str(self.golden_path))["certs"][0] + "\n", "")

        with mock.patch.object(cli, "_apksigner", return_value="/sdk/apksigner"):
            self.assertTrue(cli.check_certs(unsigned, self.golden_path, fake_apksigner)["certs"])


class CutTest(CliCase):
    def test_cut_commits_and_reports_every_field(self):
        cand = self.candidate("good")
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(cand), "--json")
        self.assertEqual(code, 0, obj)
        for key in ("unit", "sha256", "class", "pushedMs", "swapMs", "restartMs", "probeMs", "outcome", "pidBefore",
                    "pidAfter"):
            self.assertIn(key, obj)
        self.assertEqual((obj["outcome"], obj["class"], obj["pidBefore"]), ("committed", "code-only", "1000"))
        self.assertEqual(obj["sha256"], sha_bytes(cand.read_bytes()))
        self.assertEqual(self.sim.target_sha("systemui"), obj["sha256"])
        self.assertEqual(sorted(obj["guard"]["installed"]), sorted([cli.GUARD_REMOTE, cli.RC_REMOTE]))
        installed = pathlib.Path(self.adb.dev(cli.GUARD_REMOTE))
        self.assertEqual(installed.read_bytes(), cli.GUARD_LOCAL.read_bytes())
        self.assertFalse(list((self.sim.base / "data" / "local" / "tmp").glob("haipro-*")), "staging cleaned")
        # second cut: the guard is already current, nothing reinstalled
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(self.candidate("good2")), "--json")
        self.assertEqual(code, 0, obj)
        self.assertEqual(obj["guard"]["installed"], [])
        code, _, text, _ = self.run_cli("status", "--unit", "systemui")
        self.assertIn('"active"', text)

    def test_cut_rolls_back_poison_and_maps_exit_codes(self):
        cand = self.candidate("bad", "no-start")
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(cand), "--json")
        self.assertEqual((code, obj["outcome"], obj["reason"]), (10, "rolled_back_prev", "no-start"))
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(cand), "--json")
        self.assertEqual((code, obj["code"]), (20, "QUARANTINED"))

    def test_manifest_needs_allow_soft_restart(self):
        cand = self.candidate("man", manifest=b"<manifest v9>")
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(cand), "--json")
        self.assertEqual((code, obj["code"]), (20, "SOFT_RESTART_NOT_ALLOWED"))
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(cand), "--allow-soft-restart",
                                       "--json")
        self.assertEqual((code, obj["class"], obj["outcome"]), (0, "manifest", "committed"))
        self.assertEqual(len(self.sim.calls("stop")), 1)

    def test_res_drift_cut(self):
        cand = self.candidate("rd", resources={**BASE, "string/lock_hint": 0x7F010007})
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(cand), "--json")
        self.assertEqual((code, obj["class"]), (0, "res-drift"))
        self.assertTrue(any(c[1:3] == ["overlay", "enable"] for c in self.sim.calls("cmd")))

    def test_cert_mismatch_changes_nothing(self):
        cand = self.candidate("evil", cert=b"CERT-other")
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(cand), "--json")
        self.assertEqual((code, obj["code"]), (20, "CERT_MISMATCH"))
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        self.assertFalse((self.sim.udir("systemui") / "stage" / "SystemUI.apk").exists())

    def test_missing_apk_and_no_cert_check(self):
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(self.work / "nope.apk"), "--json")
        self.assertEqual((code, obj["code"]), (20, "APK_MISSING"))
        cand = self.candidate("unsigned", cert=None)
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(cand), "--no-cert-check", "--json")
        self.assertEqual((code, obj["outcome"], obj["certCheck"]["skipped"]), (0, "committed", True))
        self.assertTrue(obj["warnings"][0].startswith("UNSIGNED_ACTIVE"))
        code, obj, _, _ = self.run_cli("cut", "--unit", "systemui", "--apk", str(self.candidate("signed")), "--json")
        self.assertEqual((code, obj["warnings"]), (0, []))

    def test_adb_drops_while_polling(self):
        cand = self.candidate("good")
        dev = cli.Device(SERIAL, runner=self.adb, spawner=self.adb.popen)

        def drop(_cut_id):
            self.adb.fail_next_shell = 3  # the next three adb shells fail; the guard carries on

        res = cli.cut(dev, "systemui", cand, on_detached=drop)
        self.assertEqual(res["outcome"], "committed")

    def test_orphaned_trial_is_finished_by_the_poller(self):
        cand = self.candidate("x")
        dev = cli.Device(SERIAL, runner=self.adb, spawner=self.adb.popen)
        killed = {}

        def kill_guard(cut_id):
            # kill -9 the detached guard once the candidate is live
            self.sim.wait_phase("systemui", ("restarted",))
            pid = json.loads((self.sim.udir("systemui") / "pending.json").read_text())["guardPid"]
            os.kill(int(pid), 9)
            killed["pid"] = pid

        res = cli.cut(dev, "systemui", cand, on_detached=kill_guard)
        self.assertTrue(killed)
        self.assertEqual(res["outcome"], "rolled_back_prev")
        last = json.loads((self.sim.udir("systemui") / "last.json").read_text())
        self.assertEqual(last["op"], "recover")

    def test_poll_times_out_with_a_code(self):
        dev = cli.Device(SERIAL, runner=self.adb, spawner=self.adb.popen)
        self.adb.fail_next_shell = 10 ** 6
        clock = iter(range(0, 10 ** 6, 50))
        dev.clock = lambda: next(clock)
        dev.sleep = lambda s: None
        with self.assertRaises(cli.ShellError) as ctx:
            cli._poll(dev, "systemui", "nope", timeout=120)
        self.assertEqual(ctx.exception.code, "CUT_TIMEOUT")


class RollbackStatusTest(CliCase):
    def test_rollback_and_status(self):
        self.assertEqual(self.run_cli("cut", "--unit", "systemui", "--apk", str(self.candidate("a")), "--json")[0], 0)
        code, obj, _, _ = self.run_cli("status", "--json")
        self.assertEqual(code, 0)
        self.assertNotEqual(obj["units"]["systemui"]["state"]["active"], "golden")
        code, obj, _, _ = self.run_cli("rollback", "--unit", "systemui", "--to", "golden", "--json")
        self.assertEqual((code, obj["outcome"]), (11, "rolled_back_golden"))
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)
        code, obj, _, _ = self.run_cli("status", "--unit", "systemui", "--json")
        self.assertEqual(obj["unit"]["active"], "golden")

    def test_golden_pull(self):
        code, obj, _, _ = self.run_cli("golden", "--unit", "launcher", "--pull", str(self.work / "g"), "--json")
        self.assertEqual(code, 0)
        self.assertTrue(obj["golden"]["path"].endswith("Launcher3QuickStep.apk"))
        pulled = pathlib.Path(obj["pulled"])
        self.assertEqual(sha_bytes(pulled.read_bytes()), obj["golden"]["sha256"])

    def test_no_device(self):
        os.environ.pop("HAIPRO_SERIAL")

        def none(cmd, **kw):
            return subprocess.CompletedProcess(cmd, 0, "List of devices attached\n\n", "")

        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = cli.main(["status", "--json"], runner=none)
        self.assertEqual((code, json.loads(out.getvalue())["code"]), (1, "ADB_NO_DEVICE"))


class DrillTest(CliCase):
    def test_poison_builders(self):
        bad = cli.poison_no_start(self.golden_path, self.work / "p.apk")
        with zipfile.ZipFile(bad) as z:
            self.assertEqual(len(z.read("classes.dex")), len(b"dex\n035\0golden") if len(b"dex\n035\0golden") < 112
                             else 112)
        variant = cli.benign_variant(self.golden_path, self.work / "v.apk", "t1")
        self.assertNotEqual(sha_bytes(variant.read_bytes()), self.golden_sha)
        self.assertEqual(apkdiff.classify(str(self.golden_path), str(variant))["class"], "code-only")

    def _poison_as(self, behaviour):
        real = cli.poison_no_start

        def poisoned(golden, out):
            path = real(golden, out)
            self.sim.set_behaviour(sha_bytes(path.read_bytes()), behaviour)
            return path

        return mock.patch.object(cli, "poison_no_start", poisoned)

    def test_drill_no_start(self):
        with self._poison_as("no-start"):
            code, obj, _, _ = self.run_cli("drill", "--unit", "systemui", "--poison", "no-start", "--json")
        self.assertEqual(code, 0, obj)
        self.assertTrue(obj["passed"])
        self.assertTrue(obj["quarantineRefusesRepush"])
        self.assertEqual(obj["rescueLines"], [])
        self.assertTrue(obj["cut"]["outcome"].startswith("rolled_back"))

    def test_drill_pusher_dies(self):
        with self._poison_as("no-start"):
            code, obj, _, _ = self.run_cli("drill", "--unit", "systemui", "--poison", "pusher-dies", "--json")
        self.assertEqual(code, 0, obj)
        self.assertIn(obj["killedAtPhase"], ("swapped", "restarted", "done"))
        for proc in self.adb.spawned:  # the hung-up guard finished the rollback on its own
            self.assertEqual(proc.wait(30), 10)
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)

    def test_drill_reboot_mid_trial(self):
        code, obj, _, _ = self.run_cli("drill", "--unit", "systemui", "--poison", "reboot-mid-trial", "--json")
        self.assertEqual(code, 0, obj)
        self.assertEqual(self.adb.rebooted, 1)
        self.assertEqual(obj["result"]["op"], "boot")
        self.assertIsNone(obj["status"]["pending"])
        self.assertEqual(self.sim.target_sha("systemui"), self.golden_sha)

    def test_drill_reports_failure_when_the_guard_does_not_roll_back(self):
        # a "poison" that is actually healthy commits: the drill must say FAIL, not PASS
        code, obj, _, _ = self.run_cli("drill", "--unit", "systemui", "--poison", "no-start", "--json")
        self.assertEqual(code, 1)
        self.assertFalse(obj["passed"])


if __name__ == "__main__":
    unittest.main()

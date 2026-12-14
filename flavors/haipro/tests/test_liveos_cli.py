# SPDX-License-Identifier: Apache-2.0
"""PR A0: the Live-OS host seams — `haipro live TOOL`, the shell_warm_cut channel of `haipro ship --hot`,
the live-kernel routing and the shared adb helpers (flavors/haipro/liveos/cli/_adb.py)."""

from __future__ import annotations

import contextlib
import io
import os
import pathlib
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest import mock

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
sys.path.insert(0, str(HAIPRO / "ota"))
sys.path.insert(0, str(HAIPRO))
import haipro_hot  # noqa: E402
from liveos.cli import _adb  # noqa: E402


def _plan(paths, **kwargs):
    changes = haipro_hot.parse_git_name_status("".join(f"M\t{p}\n" for p in paths))
    return haipro_hot.plan_hot_ship(changes, **kwargs)


class FakeRoot:
    """A throwaway repo root with flavors/haipro/liveos/cli/<tool>.py files."""

    def __init__(self, tools):
        self._dir = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._dir.name)
        cli = self.root / "flavors" / "haipro" / "liveos" / "cli"
        cli.mkdir(parents=True)
        (cli.parent / "__init__.py").write_text("")
        (cli / "__init__.py").write_text("")
        for name, body in tools.items():
            (cli / f"{name}.py").write_text(textwrap.dedent(body))

    def close(self):
        for name in [n for n in sys.modules if n == "liveos" or n.startswith("liveos.")]:
            origin = getattr(sys.modules[name], "__file__", "") or ""
            if origin.startswith(str(self.root)) or origin.startswith("/private" + str(self.root)):
                del sys.modules[name]
        self._dir.cleanup()


def _run(argv, root):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = haipro_hot.main(argv, repo_root=root)
    return code, out.getvalue(), err.getvalue()


class LiveSubcommandTest(unittest.TestCase):
    def setUp(self):
        self.fake = FakeRoot({
            "demo": """
                RECEIVED = []
                def main(argv):
                    RECEIVED.append(list(argv))
                    return 7 if "--fail" in argv else 0
            """,
            "argparsed": """
                import argparse
                def main(argv):
                    parser = argparse.ArgumentParser(prog="haipro live argparsed")
                    parser.add_argument("--unit", required=True)
                    parser.parse_args(argv)
                    return None
            """,
            "nomain": "VALUE = 1\n",
            "_private": "def main(argv):\n    return 99\n",
        })
        self.addCleanup(self.fake.close)

    def test_dispatches_to_the_tool_main_with_the_remaining_argv(self):
        code, _, _ = _run(["live", "demo", "units", "--unit", "systemui", "--json"], self.fake.root)
        self.assertEqual(code, 0)
        demo = sys.modules["liveos.cli.demo"]
        self.assertEqual(demo.RECEIVED, [["units", "--unit", "systemui", "--json"]])
        self.assertEqual(_run(["live", "demo", "--fail"], self.fake.root)[0], 7)

    def test_argparse_exits_and_none_become_exit_codes(self):
        self.assertEqual(_run(["live", "argparsed", "--unit", "x"], self.fake.root)[0], 0)
        self.assertEqual(_run(["live", "argparsed"], self.fake.root)[0], 2)

    def test_help_lists_public_tools_only(self):
        code, out, _ = _run(["live", "--help"], self.fake.root)
        self.assertEqual(code, 0)
        self.assertIn("argparsed, demo, nomain", out)
        self.assertNotIn("_private", out)
        self.assertEqual(haipro_hot.live_tools(self.fake.root), ["argparsed", "demo", "nomain"])

    def test_missing_unknown_private_and_mainless_tools_are_usage_errors(self):
        self.assertEqual(_run(["live"], self.fake.root)[0], 2)
        for argv in (["live", "nope"], ["live", "_private"], ["live", "../demo"], ["live", "Demo"], ["live", "nomain"]):
            with self.subTest(argv=argv):
                code, _, err = _run(argv, self.fake.root)
                self.assertEqual(code, 2)
                self.assertIn("error:", err)

    def test_a_repo_without_live_tools_says_so(self):
        with tempfile.TemporaryDirectory() as empty:
            code, _, err = _run(["live"], pathlib.Path(empty))
            self.assertEqual(code, 2)
            self.assertIn("(none yet)", err)

    def test_ship_and_dev_still_parse_as_before(self):
        parser = haipro_hot.build_parser()
        self.assertEqual(parser.parse_args(["ship", "--hot", "--dry-run"]).subcommand, "ship")
        self.assertEqual(parser.parse_args(["dev", "--hot"]).subcommand, "dev")


class ShellWarmCutChannelTest(unittest.TestCase):
    SHELL_PATHS = {
        "system/island/src/com/android/systemui/taku/island/IslandPolicy.kt": "systemui",
        "system/lockscreen/src/com/android/systemui/taku/lockscreen/TakuLockscreenPolicy.kt": "systemui",
        "image/island/systemui-probe.patch": "systemui",
        "image/lockscreen/systemui-lockscreen.patch": "systemui",
        "image/recents/manifest.json": "launcher",
        "image/launcher/navbar.patch": "launcher",
    }

    def test_without_a_backend_it_blocks_with_exit_code_3_like_before_and_prints_the_commands(self):
        for path, unit in self.SHELL_PATHS.items():
            with self.subTest(path=path):
                self.assertEqual(haipro_hot.classify_path(path), haipro_hot.TRACK_SHELL_WARM)
                plan = _plan([path], shell_backend=lambda root: None)
                self.assertTrue(plan["blocked"])
                self.assertTrue(plan["requires_reboot"])
                self.assertEqual(plan["decision"], "block_route_to_apex_rom")
                self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_APEX_ROM])
                self.assertIsNone(plan["shell_backend"])
                self.assertTrue(any("SHELL_WARM_CUT_UNAVAILABLE" in w for w in plan["warnings"]))
                self.assertTrue(all(c.get("advisory") for c in plan["commands"]), plan["commands"])
                cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
                self.assertTrue(any(f"scripts/haipro live shell build --unit {unit} --backend tree" in c for c in cmds), cmds)
                self.assertTrue(any(f"scripts/haipro live shell cut --unit {unit} --apk " in c for c in cmds), cmds)

    def test_the_default_backend_probe_finds_none_in_this_checkout_before_a4(self):
        # No flavors/haipro/liveos/cli/shell.py with ship_backend yet (A4 adds it): the default stays blocked.
        if (REPO_ROOT / "flavors/haipro/liveos/cli/shell.py").exists():
            self.skipTest("A4's shell.py is present")
        self.assertIsNone(haipro_hot.detect_shell_backend(REPO_ROOT))
        plan = _plan(["system/island/src/com/android/systemui/taku/island/IslandPolicy.kt"])
        self.assertTrue(plan["blocked"])

    def test_main_returns_3_for_a_blocked_shell_change(self):
        def fake_git(cmd, **kwargs):
            out = ""
            if cmd[0] == "git" and "diff" in cmd and "--cached" not in cmd:
                out = "M\0system/lockscreen/src/Foo.kt\0"
            return subprocess.CompletedProcess(cmd, 0, stdout=out, stderr="")
        with tempfile.TemporaryDirectory() as empty, contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(haipro_hot.main(["ship", "--hot", "--no-untracked"], repo_root=pathlib.Path(empty), runner=fake_git), 3)

    def test_with_a_backend_it_routes_to_the_warm_cut_in_order(self):
        plan = _plan(
            ["image/recents/manifest.json", "system/lockscreen/src/Foo.kt", "flavors/haipro/hotcut/supervisor/supervisor.go"],
            shell_backend=lambda root: "prebuilt",
            device="PIXEL9USB",
        )
        self.assertFalse(plan["blocked"])
        self.assertEqual(plan["shell_backend"], "prebuilt")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_DAEMON, haipro_hot.TRACK_SHELL_WARM])
        shell = [c for c in plan["commands"] if c["track"] == haipro_hot.TRACK_SHELL_WARM]
        self.assertEqual([c["step"] for c in shell], ["shell_build_launcher", "shell_build_systemui", "shell_cut_launcher", "shell_cut_systemui"])
        self.assertFalse(any(c.get("advisory") for c in shell))
        self.assertIn("--backend prebuilt", " ".join(shell[0]["cmd"]))
        self.assertEqual(shell[2]["cmd"][-2:], ["--serial", "PIXEL9USB"])
        self.assertTrue(shell[2]["cmd"][shell[2]["cmd"].index("--apk") + 1].endswith("shell/launcher/launcher.apk"))
        single = _plan(["image/launcher/navbar.patch"], shell_backend=lambda root: "tree")
        self.assertEqual(single["decision"], "route_shell_warm_cut")

    def test_rom_files_inside_shell_dirs_and_rom_neighbours_still_block_as_rom(self):
        for path in ("system/island/Android.bp", "image/launcher/launcher.mk", "image/taku.mk", "image/display-audio/x.patch"):
            with self.subTest(path=path):
                self.assertEqual(haipro_hot.classify_path(path), haipro_hot.TRACK_APEX_ROM)
        plan = _plan(["image/recents/manifest.json", "sepolicy/private/x.te"], shell_backend=lambda root: "tree")
        self.assertTrue(plan["blocked"])
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_APEX_ROM])
        reasons = {u["from"]: u["reason"] for u in plan["upgrades"]}
        self.assertIn("low-level/native/build", reasons[haipro_hot.TRACK_SHELL_WARM])
        shell_only = _plan(["image/recents/manifest.json"], shell_backend=lambda root: None)
        self.assertEqual([u["reason"] for u in shell_only["upgrades"]],
                         ["Blocked and routed to Staged APEX / ROM because no shell build backend is available."])

    def test_island_sources_shared_with_taku_home_also_ride_the_app_lane(self):
        path = "system/island/src/org/agentos/island/IslandWire.kt"
        self.assertEqual(haipro_hot.classify_path_tracks(path), [haipro_hot.TRACK_SHELL_WARM, haipro_hot.TRACK_PRIV_APP])
        plan = _plan([path], shell_backend=lambda root: "tree", device="S")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_PRIV_APP, haipro_hot.TRACK_SHELL_WARM])

    def test_units_json_from_the_lane_overrides_the_fallback_mapping(self):
        fake = FakeRoot({})
        self.addCleanup(fake.close)
        units = fake.root / "flavors/haipro/liveos/shell"
        units.mkdir(parents=True)
        (units / "units.json").write_text('{"units": {"sysui2": {"sources": ["system/island"]}}}')
        plan = _plan(["system/island/src/Foo.kt"], repo_root=fake.root, shell_backend=lambda root: "prebuilt")
        self.assertEqual([c["step"] for c in plan["commands"]], ["shell_build_sysui2", "shell_cut_sysui2"])
        (units / "units.json").write_text("not json")
        plan = _plan(["system/island/src/Foo.kt"], repo_root=fake.root, shell_backend=lambda root: "prebuilt")
        self.assertEqual(plan["commands"][0]["step"], "shell_build_systemui")

    def test_detect_shell_backend_follows_the_a4_contract(self):
        cases = {
            "def ship_backend(repo_root):\n    return 'tree'\n": "tree",
            "def ship_backend(repo_root):\n    return ''\n": None,
            "def ship_backend(repo_root):\n    raise RuntimeError('no docker')\n": None,
            "ship_backend = 'prebuilt'\n": None,
            "def main(argv):\n    return 0\n": None,
            "raise ImportError('broken module')\n": None,
        }
        for body, expected in cases.items():
            with self.subTest(body=body):
                fake = FakeRoot({"shell": body})
                try:
                    self.assertEqual(haipro_hot.detect_shell_backend(fake.root), expected)
                finally:
                    fake.close()


class LiveKernelRoutingTest(unittest.TestCase):
    def test_shared_kernel_prepares_both_shells_before_any_broker_or_agent_push(self):
        path = "system/live-kernel/java/com/haipro/live/LiveKernel.java"
        self.assertEqual(haipro_hot.classify_path(path), haipro_hot.TRACK_PRIV_APP)
        self.assertEqual(haipro_hot.classify_path_tracks(path), [
            haipro_hot.TRACK_PRIV_APP, haipro_hot.TRACK_BG_DAEMON, haipro_hot.TRACK_SHELL_WARM,
        ])
        plan = _plan([path, "system/assistant/src/Service.java"], device="PIXEL9USB", shell_backend=lambda _: "tree")
        self.assertFalse(plan["blocked"])
        self.assertEqual(plan["execution_tracks"], [
            haipro_hot.TRACK_BG_DAEMON, haipro_hot.TRACK_PRIV_APP, haipro_hot.TRACK_SHELL_WARM,
        ])
        steps = [c["step"] for c in plan["commands"]]
        self.assertEqual(steps[:2], ["shell_build_launcher", "shell_build_systemui"])
        self.assertEqual(steps[-2:], ["shell_cut_launcher", "shell_cut_systemui"])
        self.assertIn("build_broker_jar", steps)
        self.assertIn("push_priv_app_agent", steps)
        self.assertIn("push_priv_app_assistant", steps)

    def test_generated_patch_exclusions_and_source_languages(self):
        root = "system/live-kernel/java/com/haipro/live/"
        for rel in ("policy/PolicyCli.java", "policy/PolicyReplay.java", "state/AgentCells.java"):
            with self.subTest(rel=rel):
                plan = _plan([root + rel], shell_backend=lambda _: None)
                self.assertFalse(plan["blocked"])
                self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_DAEMON, haipro_hot.TRACK_PRIV_APP])
        self.assertEqual(haipro_hot.classify_path_tracks(root + "AgentOnly.kt"), [haipro_hot.TRACK_PRIV_APP])

    def test_missing_shell_backend_or_stale_generated_patch_prevents_partial_release(self):
        path = "system/live-kernel/java/com/haipro/live/policy/PolicyHost.java"
        plan = _plan([path], shell_backend=lambda _: None)
        self.assertTrue(plan["blocked"])
        self.assertTrue(all(c.get("advisory") for c in plan["commands"]))
        with mock.patch.object(haipro_hot.verify_consumers, "preflight", return_value=["launcher: stale"]) as verify:
            plan = _plan([path, "system/agent-app/index.ts"], shell_backend=lambda _: "tree")
            verify.assert_called_once_with(REPO_ROOT, ["launcher", "systemui"])
        self.assertTrue(plan["blocked"])
        self.assertIn("SHELL_SOURCE_MISMATCH", plan["warnings"][0])
        self.assertTrue(all(c.get("advisory") for c in plan["commands"]))

    def test_shared_island_glue_matches_both_shells_even_after_rename(self):
        path = "system/island/src/com/haipro/live/shell/ShellLivePolicy.java"
        changes = haipro_hot.parse_git_name_status(f"R100\0{path}\0docs/retired.md\0M\0image/recents/manifest.json\0")
        plan = haipro_hot.plan_hot_ship(changes, shell_backend=lambda _: None)
        self.assertTrue(plan["blocked"])
        self.assertEqual([c["step"] for c in plan["commands"] if c["step"].startswith("shell_build_")],
                         ["shell_build_launcher", "shell_build_systemui"])

    def test_kernel_tests_docs_and_scripts_are_not_runtime(self):
        for path in ("system/live-kernel/README.md", "system/live-kernel/test.sh", "system/live-kernel/tests/PolicyParserTest.java",
                     "flavors/haipro/liveos/cli/_adb.py", "flavors/haipro/liveos/shell/units.json", "spec/live-policy/ports/x.json",
                     "docs/live-os/README.md"):
            with self.subTest(path=path):
                self.assertEqual(haipro_hot.classify_path(path), haipro_hot.TRACK_NON_RUNTIME)


class FakeAdb:
    def __init__(self, devices="List of devices attached\n", returncode=0):
        self.calls = []
        self.devices = devices
        self.returncode = returncode

    def __call__(self, cmd, **kwargs):
        self.calls.append(cmd)
        if cmd == ["adb", "devices"]:
            return subprocess.CompletedProcess(cmd, 0, stdout=self.devices, stderr="")
        return subprocess.CompletedProcess(cmd, self.returncode, stdout="", stderr="boom" if self.returncode else "")


class AdbHelpersTest(unittest.TestCase):
    def test_resolve_serial_order(self):
        adb = FakeAdb("List of devices attached\nAAA\tdevice\nBBB\toffline\n")
        self.assertEqual(_adb.resolve_serial("X", env={"ANDROID_SERIAL": "Y"}, runner=adb), "X")
        self.assertEqual(_adb.resolve_serial(None, env={"ANDROID_SERIAL": "Y"}, runner=adb), "Y")
        self.assertEqual(_adb.resolve_serial(None, env={"HAIPRO_SERIAL": "H", "ANDROID_SERIAL": "Y"}, runner=adb), "H")
        self.assertEqual(_adb.resolve_serial(None, env={}, runner=adb), "AAA")
        self.assertEqual(adb.calls, [["adb", "devices"]])

    def test_resolve_serial_refuses_to_guess(self):
        with self.assertRaises(_adb.AdbError) as none:
            _adb.resolve_serial(None, env={}, runner=FakeAdb())
        self.assertEqual(none.exception.code, "ADB_NO_DEVICE")
        with self.assertRaises(_adb.AdbError) as many:
            _adb.resolve_serial(None, env={}, runner=FakeAdb("List\nA\tdevice\nB\tdevice\n"))
        self.assertEqual(many.exception.code, "ADB_MANY_DEVICES")

    def test_root_shell_quotes_one_su_script(self):
        adb = FakeAdb()
        _adb.root_shell("S1", "echo 'a b' && id -u", runner=adb)
        self.assertEqual(adb.calls[0][:4], ["adb", "-s", "S1", "shell"])
        self.assertEqual(adb.calls[0][4], _adb.ROOT_SH_C + "'echo '\"'\"'a b'\"'\"' && id -u'")
        with self.assertRaises(_adb.AdbError) as failed:
            _adb.root_shell("S1", "false", runner=FakeAdb(returncode=1))
        self.assertEqual(failed.exception.code, "ADB_ROOT_SHELL_FAILED")

    def _device_sh(self, shell_arg, uid, with_su):
        """Runs an `adb shell` argument with a real sh whose PATH holds only a fake `id` and maybe a `su`."""
        with tempfile.TemporaryDirectory() as bin_dir:
            def tool(name, body):
                path = os.path.join(bin_dir, name)
                with open(path, "w") as handle:
                    handle.write("#!/bin/sh\n" + body + "\n")
                os.chmod(path, 0o755)
            tool("id", f'[ "$1" = -u ] && echo {uid}')
            if with_su:  # `su 0 sh -c X`: drop "0", run the rest as uid 0 (marked for the test)
                tool("su", 'shift; SU_USED=1 exec "$@"')
            os.symlink("/bin/sh", os.path.join(bin_dir, "sh"))
            return subprocess.run(["/bin/sh", "-c", shell_arg], env={"PATH": bin_dir}, capture_output=True, text=True)

    def test_root_prefix_runs_direct_on_a_uid0_adb_without_su(self):
        # Pixel 9 userdebug: `adb shell` is uid=0 and there is no su binary at all.
        proc = self._device_sh(_adb.root_sh_c("echo \"ran:${SU_USED:-direct}\""), uid=0, with_su=False)
        self.assertEqual((proc.returncode, proc.stdout.strip()), (0, "ran:direct"), proc.stderr)
        failed = self._device_sh(_adb.root_sh_c("exit 7"), uid=0, with_su=False)
        self.assertEqual(failed.returncode, 7)

    def test_root_prefix_uses_su_when_adb_shell_is_not_root(self):
        proc = self._device_sh(_adb.root_sh_c("echo \"ran:${SU_USED:-direct}\""), uid=2000, with_su=True)
        self.assertEqual((proc.returncode, proc.stdout.strip()), (0, "ran:1"), proc.stderr)
        missing = self._device_sh(_adb.root_sh_c("echo hi"), uid=2000, with_su=False)
        self.assertNotEqual(missing.returncode, 0)
        self.assertNotIn("hi", missing.stdout)

    def test_atomic_push_stages_then_renames_with_the_reference_owner_and_label(self):
        with tempfile.NamedTemporaryFile() as local:
            adb = FakeAdb()
            _adb.atomic_push("S1", local.name, "/data/user/0/org.agentos.agent/files/live_policy/t.json",
                             like="/data/user/0/org.agentos.agent", mode="0640", runner=adb)
        push, shell = adb.calls
        self.assertEqual(push[:5], ["adb", "-s", "S1", "push", local.name])
        self.assertRegex(push[5], r"^/data/local/tmp/haipro-live-[0-9a-f]{32}\.part$")
        script = shell[4]
        target = "/data/user/0/org.agentos.agent/files/live_policy/t.json"
        for needle in ("set -e", "stat -c %u:%g", "stat -c %C", f"cp {push[5]} {target}.part", f"chmod 0640 {target}.part",
                       f"mv -f {target}.part {target}", "ref=/data/user/0/org.agentos.agent", "mkdir -p"):
            self.assertIn(needle, script)
        self.assertLess(script.index("chcon"), script.index("mv -f"))

    def test_atomic_push_refuses_bad_inputs_before_touching_the_device(self):
        adb = FakeAdb()
        with tempfile.NamedTemporaryFile() as local:
            for remote in ("relative/x", "/data/../etc/x", "/data/x y", "/data/x;rm", "/data/dir/"):
                with self.subTest(remote=remote), self.assertRaises(_adb.AdbError) as bad:
                    _adb.atomic_push("S1", local.name, remote, runner=adb)
                self.assertEqual(bad.exception.code, "ADB_BAD_PATH")
            with self.assertRaises(_adb.AdbError) as mode:
                _adb.atomic_push("S1", local.name, "/data/x", mode="777; reboot", runner=adb)
            self.assertEqual(mode.exception.code, "ADB_BAD_MODE")
        with self.assertRaises(_adb.AdbError) as missing:
            _adb.atomic_push("S1", "/nonexistent/file", "/data/x", runner=adb)
        self.assertEqual(missing.exception.code, "ADB_LOCAL_MISSING")
        self.assertEqual(adb.calls, [])

    def test_a_failed_push_stops_before_the_root_step(self):
        adb = FakeAdb(returncode=1)
        with tempfile.NamedTemporaryFile() as local, self.assertRaises(_adb.AdbError) as failed:
            _adb.atomic_push("S1", local.name, "/data/x", runner=adb)
        self.assertEqual(failed.exception.code, "ADB_PUSH_FAILED")
        self.assertEqual(len(adb.calls), 1)


if __name__ == "__main__":
    unittest.main()

# SPDX-License-Identifier: Apache-2.0
"""Host-only source and plan checks. No Android/AOSP builder, network or device."""

import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from liveos.shell import build_tree, verify_consumers as verify  # noqa: E402

ROOT = verify.ROOT
SHARED = "system/live-kernel/java/com/haipro/live/policy/PolicyHost.java"
GLUE = "system/island/src/com/haipro/live/shell/ShellPolicyDirectory.java"
HOME = "system/island/src/org/agentos/island/IslandContentProtocol.java"
UNITS = json.loads((ROOT / verify.REGISTRY).read_text())["units"]


class ShellConsumersTest(unittest.TestCase):
    def test_real_compiled_sources_match_every_route(self):
        with patch("subprocess.run", side_effect=AssertionError("unexpected external command")):
            report = verify.audit()
        self.assertEqual(report["errors"], [])
        self.assertEqual(report["missing_routes"], {})
        self.assertEqual(report["extra_routes"], {})
        self.assertTrue(report["ok"])
        sources = report["consumers"]
        self.assertEqual(sources[SHARED], ["agent", "broker", "systemui", "launcher"])
        self.assertEqual(sources[GLUE], ["systemui", "launcher"])
        self.assertEqual(sources[HOME], ["agent", "systemui"])
        for path, expected in sources.items():
            with self.subTest(path=path):
                self.assertEqual(verify.consumers_for(path), tuple(expected))
        builds = report["build_inputs"]
        self.assertEqual(builds["rom_broker"], builds["broker"])
        self.assertEqual(builds["rom_assistant"], builds["rom_broker"])
        self.assertIn(SHARED, builds["rom_assistant"])
        self.assertNotIn(HOME, builds["broker"])

    def test_pure_rules_also_cover_deletions_and_exclude_host_tools(self):
        prefix = "system/live-kernel/java/com/haipro/live/"
        for name in ("policy/PolicyReplay.java", "policy/PolicyCli.java", "state/AgentCells.java"):
            self.assertEqual(verify.consumers_for(prefix + name), ("agent", "broker"))
        self.assertEqual(verify.consumers_for(prefix + "New.kt"), ("agent",))
        self.assertEqual(verify.shell_units_for("./" + prefix + "Deleted.java"), ("systemui", "launcher"))
        self.assertEqual(verify.shell_units_for(verify.GLUE + "sub/Other.java"), ("systemui",))
        self.assertEqual(verify.shell_units_for(verify.GLUE + "Other.kt"), ("systemui",))
        for path in ("system/live-kernel/tests/Test.java", "../" + SHARED, "/" + SHARED, "image/islands/One.kt"):
            self.assertEqual(verify.consumers_for(path), ())

    def test_static_overlays_and_product_wallpaper_are_not_compiled_into_systemui(self):
        for role, target in (("framework", "TakuLockscreenFrameworkOverlay"),
                             ("systemui", "TakuLockscreenSystemUIOverlay")):
            root = f"system/lockscreen/overlay/{role}/"
            self.assertIn(f'name: "{target}"', (ROOT / root / "Android.bp").read_text())
            for suffix in ("AndroidManifest.xml", "res/values/config.xml", "res/values/removed.xml"):
                self.assertEqual(verify.shell_units_for(root + suffix), ())
                self.assertEqual(verify.image_consumers(root + suffix), (target,))
        media = "system/lockscreen/media/default_lock_wallpaper.jpg"
        self.assertEqual(verify.shell_units_for(media), ())
        self.assertEqual(verify.image_consumers(media), ("product",))
        self.assertEqual(verify.shell_units_for("system/lockscreen/src/Surface.kt"), ("systemui",))

    def test_manual_release_names_all_independent_consumers(self):
        self.assertEqual(set(verify.manual_consumers("flavors/haipro/apps/shared/res/values/colors.xml")),
                         {"suite.daily", "suite.inkboard", "suite.memory", "suite.pulse"})
        self.assertEqual(verify.manual_consumers("flavors/haipro/apps/pulse/res/values/colors.xml"),
                         ("suite.pulse",))
        self.assertEqual(verify.manual_consumers("system/assistant/assets/native/protocol.json"),
                         ("assistant", "broker"))

    def test_old_single_shell_plan_is_detected(self):
        original = verify.runpy.run_path

        def stale_router(filename):
            result = original(filename)
            if filename.endswith("/haipro_hot.py"):
                commands = result["_shell_warm_commands"]
                result["_shell_warm_commands"] = lambda *a, **kw: [
                    c for c in commands(*a, **kw) if not c["step"].endswith("_launcher")]
            return result

        with patch.object(verify.runpy, "run_path", side_effect=stale_router):
            report = verify.audit()
        self.assertFalse(report["ok"])
        self.assertEqual(report["missing_routes"][GLUE], ["launcher"])
        self.assertEqual(report["missing_routes"][SHARED], ["launcher"])
        self.assertNotIn(HOME, report["missing_routes"])

    def test_reject_changed_shared_source_before_either_build(self):
        original = Path.read_bytes

        def changed(path):
            return original(path) + (b"\n" if path == ROOT / SHARED else b"")

        with patch.object(Path, "read_bytes", changed):
            errors = verify.preflight(ROOT, UNITS)
            self.assertEqual({error.split(":")[0] for error in errors}, {"systemui", "launcher"})
            with self.assertRaises(build_tree.BuildError) as failed:
                self.plan("launcher")
            self.assertEqual(failed.exception.code, "SHELL_INPUT_MISMATCH")

    def test_deleted_recents_input_cannot_leave_an_old_patch_member(self):
        original = verify.runpy.run_path

        def missing_glue(filename):
            result = original(filename)
            if filename.endswith("/recents/update-patch.py"):
                owned = result["owned_files"]()
                result["owned_files"] = lambda: {k: v for k, v in owned.items() if v != ROOT / GLUE}
            return result

        with patch.object(verify.runpy, "run_path", side_effect=missing_glue):
            errors = verify.preflight(ROOT, ["launcher"])
        self.assertIn("orphaned", errors[0])

    def test_bad_input_is_a_diagnostic_even_if_an_upstream_script_exits(self):
        with patch.object(verify.runpy, "run_path", side_effect=SystemExit("invalid contract")):
            self.assertEqual(verify.preflight(ROOT, ["launcher"]), ["launcher: invalid contract"])
        self.assertTrue(verify.preflight(ROOT, ["unknown"]))

    def test_soong_drift_is_reported_separately_from_local_broker(self):
        original = Path.read_text

        def missing_kernel(path, *args, **kwargs):
            data = original(path, *args, **kwargs)
            return data.replace("system/live-kernel/java/**/*.java", "") if path == ROOT / "Android.bp" else data

        with patch.object(Path, "read_text", missing_kernel):
            errors = []
            inputs = verify._build_inputs(ROOT, errors)
        self.assertIn(SHARED, inputs["broker"])
        self.assertNotIn(SHARED, inputs["rom_broker"])
        self.assertTrue(any("Android.bp" in error for error in errors))

    def plan(self, unit):
        cfg = {"transport": "ssh", "host": "builder", "tree": "/srv/src", "workdir": "/srv/build",
               "lunch": "lineage_tokay-bp4a-userdebug", "jobs": 2}
        return build_tree.plan(ROOT, unit, UNITS[unit], cfg, ROOT / "out")

    def test_ssh_plan_has_only_needed_inputs_and_uses_fresh_staging(self):
        with patch("subprocess.run", side_effect=AssertionError("plan must not run SSH")):
            systemui = self.plan("systemui")[1]
            launcher = self.plan("launcher")[1]
            self.assertNotEqual(systemui[-1], self.plan("systemui")[1][-1])
        for cmd in (systemui, launcher):
            self.assertEqual(cmd[0], "rsync")
            self.assertNotIn("--delete", cmd)
            self.assertNotIn("./image/", cmd)
            self.assertNotIn("./system/live-kernel/", cmd)
            self.assertNotIn("./system/island/", cmd)
            self.assertTrue(cmd[-1].startswith("builder:/srv/build/taku/"))
        for path in (SHARED, GLUE, HOME, "image/manifests/platform.xml", "image/apply-island-patches.py",
                     "image/apply-lockscreen-patches.py"):
            self.assertIn("./" + path, systemui)
            self.assertNotIn("./" + path, launcher)
        self.assertFalse(any(p.endswith("/PolicyCli.java") for p in systemui))
        for path in ("image/recents/", "image/apply-recents-patches.py", "image/apply-launcher-patches.py"):
            self.assertIn("./" + path, launcher)
            self.assertNotIn("./" + path, systemui)


if __name__ == "__main__":
    unittest.main()

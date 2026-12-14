# SPDX-License-Identifier: Apache-2.0
"""W1 only reads local build inputs. A valid report never accepts runtime replacement."""

from __future__ import annotations

import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "flavors/haipro"))
from liveos.cli import coverage  # noqa: E402


class CoverageTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.report = coverage.inspect_coverage(ROOT, paths=True)
        cls.rows = {row["path"]: row for row in cls.report["source"]["paths"]}

    def test_local_only_report_never_certifies_runtime_or_estimates_percentage(self):
        report = self.report
        self.assertEqual(report["schema"], "haipro.live-coverage/1")
        self.assertEqual(report["status"], "source_only")
        self.assertFalse(report["accepted"])
        self.assertEqual(report["check_errors"], [])
        self.assertIn("TARGET_FILES_MISSING", report["blockers"])
        self.assertIn("DEVICE_CUTOVER_UNVERIFIED", report["blockers"])
        self.assertNotIn("percentage", json.dumps(report))
        self.assertFalse(report["daemon"]["hot"])
        self.assertFalse(report["image"]["hot"])
        self.assertTrue(report["shell"]["ok"])
        self.assertGreater(report["shell"]["consumer_count"], 0)
        self.assertGreater(report["source"]["unrecognized"]["count"], 0)
        self.assertEqual(report["source"]["entries"], len(self.rows))
        self.assertEqual(sum(report["source"]["by_impact"].values()), len(self.rows))

    def test_owners_and_update_effects_do_not_collapse_to_one_lane(self):
        row = self.rows["system/live-kernel/java/com/haipro/live/policy/PolicyHost.java"]
        self.assertEqual(set(row["owners"]), {"agent", "broker", "systemui", "launcher"})
        self.assertEqual(set(row["tracks"]), {"bg_daemon_hotcut", "priv_app_overlay", "shell_warm_cut"})
        self.assertEqual(set(row["track_impacts"].values()), {"process", "install"})
        self.assertIn("agentos-task-broker", row["soong"])
        shared = self.rows[coverage.BROKER + "ComposerInput.java"]
        self.assertEqual(shared["owners"], ["assistant", "broker"])
        self.assertEqual(self.rows[coverage.BROKER + "OtaSelfTest.java"]["impact"], "process")
        self.assertEqual(self.rows[coverage.GUARD + "guard.sh"]["impact"], "reboot")
        self.assertEqual(self.rows["system/agent-app/index.ts"]["impact"], "shared_bundle")
        self.assertEqual(self.rows["image/home/framework-home.patch"]["owners"], ["system_server"])
        self.assertIn("taku-codex-launcher", self.rows["adapters/codex-runtime/codex"]["soong"])
        self.assertEqual(self.rows["system/assistant/assets/skills/haipro-live-os/SKILL.md"]["impact"], "install")
        self.assertEqual(self.report["source"]["unrouted_build_inputs"]["count"], 0)

    def test_independent_programs_do_not_make_the_loader_hot(self):
        items = {item["name"]: item for item in self.report["runtime_inputs"]}
        self.assertEqual(items["livedata/set"]["impact"], "data")
        self.assertEqual(items["policy/put"]["impact"], "configuration")
        self.assertEqual(items["region/apply"]["impact"], "hot_code")
        self.assertFalse(any(item["verified_on_device"] for item in items.values()))
        linked = {"notifications.order", "livedata.resolve", "assistant.threadOrder", "systemui.islandOrder"}
        for target in linked | {"agy.skillHint", "agy.context", "service.*", "runtime.dispatch"}:
            self.assertEqual(items[target]["impact"], "hot_code", target)
            self.assertEqual(items[target]["linked_candidate"], target in linked, target)
            self.assertTrue(any("/RegionSlots.kt:" in loc for loc in items[target]["evidence_chain"]))
        for path in ("systemcode/SystemProgram.kt", "systemcode/LiveBinding.kt", "systemcode/LiveServices.kt",
                     "systemcode/LiveBatch.kt", "regions/RegionRuntime.kt", "hotbundle/HotBundleWatchdog.kt"):
            self.assertEqual(self.rows[coverage.BRIDGE + path]["impact"], "install")
        self.assertEqual(self.rows[coverage.BROKER + "LiveDataActions.java"]["impact"], "process")

    def test_damaged_execution_paths_stay_in_the_inventory_as_unknown(self):
        programs = {"service.*", "runtime.dispatch", "agy.context"}
        peers = {"assistant.threadOrder", "systemui.islandOrder"}
        cases = [
            ("OrderPeer.kt", "token.linkToDeath(", peers),
            ("RemoteOrderBinding.kt", "override fun prepareReset(", peers),
            ("IslandOrderClient.kt", 'IslandOrder.decode(exchange("invokeIsland"', {"systemui.islandOrder"}),
            ("IslandEngine.kt", "presentation?.render(ordered, orderOnly)", {"systemui.islandOrder"}),
            ("SystemPrograms.kt", "IslandOrder.TARGET to { islandOrder }", {"systemui.islandOrder"}),
            ("RegionSlots.kt", "manager.stageChecked(envelope.toByteArray()", programs | peers |
             {"notifications.order", "livedata.resolve", "agy.skillHint"}),
            ("LiveBinding.kt", 'const val ROUTER = "runtime.dispatch"', {"runtime.dispatch"}),
            ("LiveServices.kt", "db.setTransactionSuccessful()", {"service.*", "runtime.dispatch"}),
            ("LiveBatch.kt", "commit(pending)", {"service.*", "runtime.dispatch"}),
            ("LiveBatch.kt", "dispatch?.invoke(request)", {"runtime.dispatch"}),
            ("SystemCodeProvider.kt", "SystemPrograms.agyContext(ctx, body)", {"agy.context"}),
            ("PanelNativeServices.kt", "decision?.apply(prefs, thread, options)", {"agy.context"}),
            ("HarnessEnvironment.java", 'request.optString("responseStyle","concise")', {"agy.context"}),
            ("AgyAcpRuntime.java", 'c.request("session/prompt",', {"agy.context"}),
        ]
        original = coverage._read
        initial = {item["name"] for item in self.report["runtime_inputs"]}
        for file, anchor, affected in cases:
            with self.subTest(file=file, anchor=anchor):
                def broken(root, path):
                    text = original(root, path)
                    return text.replace(anchor, "") if str(path).endswith("/" + file) else text

                errors = []
                with patch.object(coverage, "_read", broken):
                    entries = {row["name"]: row for row in coverage._inputs(ROOT, errors)}
                self.assertEqual(set(entries), initial)
                self.assertEqual({key for key, row in entries.items() if row["impact"] == "unknown"}, affected)
                self.assertTrue(all(not entries[name]["linked_candidate"] for name in affected))
                self.assertTrue(all(not row["verified_on_device"] for row in entries.values()))
                for name in affected:
                    self.assertTrue(any(f"SYSTEM_CODE_INPUT_MISSING {name} " in e for e in errors))

    def test_provider_without_broker_is_not_a_callable_program(self):
        original = coverage._read
        def disconnected(root, path):
            if str(path) == coverage.BROKER + "BrokerProgramClient.java":
                return ""
            return original(root, path)
        errors = []
        with patch.object(coverage, "_read", disconnected):
            bindings = {row["name"]: row for row in coverage._inputs(ROOT, errors)}
        self.assertEqual(bindings["agy.skillHint"]["impact"], "unknown")
        self.assertTrue(any("SYSTEM_CODE_INPUT_MISSING agy.skillHint" in e for e in errors))

    def test_missing_group_recovery_is_not_a_linked_path(self):
        original = coverage._read

        def damaged(root, path):
            if str(path) == coverage.BRIDGE + "systemcode/ProgramClaims.kt":
                return ""
            return original(root, path)

        errors = []
        with patch.object(coverage, "_read", damaged):
            bindings = {row["name"]: row for row in coverage._inputs(ROOT, errors)}
        for key in ("notifications.order", "livedata.resolve"):
            self.assertEqual(bindings[key]["impact"], "unknown")
            self.assertFalse(bindings[key]["linked_candidate"])
        self.assertTrue(any("ProgramClaims.kt" in error for error in errors))
        self.assertEqual(bindings["agy.skillHint"]["impact"], "hot_code")

    def test_thread_order_needs_both_real_consumers(self):
        original = coverage._read
        for name in ("AgentGatewayProvider.kt", "AssistantManagement.kt", "LiveProgramClient.kt"):
            def removed(root, path):
                return "" if str(path).endswith("/" + name) else original(root, path)
            errors = []
            with patch.object(coverage, "_read", removed):
                bindings = {row["name"]: row for row in coverage._inputs(ROOT, errors)}
            self.assertFalse(bindings["assistant.threadOrder"]["linked_candidate"])
            self.assertEqual(bindings["assistant.threadOrder"]["impact"], "unknown")
            self.assertTrue(any("SYSTEM_CODE_INPUT_MISSING assistant.threadOrder" in e for e in errors))

    def test_scripts_and_make_declarations_are_checked_outside_soong(self):
        suite = [row for path, row in self.rows.items() if path.startswith("flavors/haipro/apps/") and "/res/" in path]
        self.assertGreaterEqual(len(suite), 23)
        for row in suite:
            self.assertTrue(row["blocked"])
            self.assertEqual(row["impact"], "install")
            self.assertEqual(len(row["owners"]), 4 if "/shared/" in row["path"] else 1)
        for source, dest in self.report["image"]["product_copies"].items():
            row = self.rows[source]
            self.assertIn(dest.partition("/")[0].lower(), row["owners"])
            self.assertEqual(row["impact"], "reboot")
        font = self.rows["system/assistant/res/font/hanken_grotesk_medium.ttf"]
        self.assertEqual(font["owner_impacts"], {"assistant": "install", "product": "reboot"})
        protocol = self.rows["system/assistant/assets/native/protocol.json"]
        self.assertTrue(protocol["blocked"])
        self.assertEqual(protocol["owner_impacts"], {"assistant": "install", "broker": "process"})
        self.assertIn("MANUAL_RELEASE_REQUIRED", self.report["blockers"])

    def test_partial_route_for_packaged_input_is_a_check_error(self):
        real = coverage.router.classify_path_tracks
        protocol = "system/assistant/assets/native/protocol.json"
        asset = "tooling/app-kit/menu-app/template/menu.js"
        def incomplete(path):
            if path == protocol:
                return ["priv_app_overlay"]
            if path == asset:
                return ["non_runtime"]
            return real(path)
        with patch.object(coverage.router, "classify_path_tracks", side_effect=incomplete):
            errors = []
            coverage._package_inputs(ROOT, list(self.rows), self.report["image"], errors)
        self.assertIn("PACKAGED_INPUT_ROUTE_MISMATCH " + protocol, errors)
        self.assertIn("PACKAGED_INPUT_ROUTE_MISMATCH " + asset, errors)

    def test_unknown_product_and_missing_known_routes_stay_visible(self):
        unknown = coverage._row("system/future/v2/handler.xyz", self.report["shell"], ())
        self.assertEqual(unknown["impact"], "unknown")
        self.assertEqual(unknown["owners"], [])
        errors = []
        with patch.object(coverage.router, "classify_path_tracks", return_value=["non_runtime"]):
            result = coverage._source(ROOT, self.report["shell"], False, errors)
        self.assertGreater(result["unrouted_build_inputs"]["count"], 0)
        self.assertIn("UNROUTED_SOONG_INPUTS", errors)
        self.assertTrue(any(error.startswith("SHARED_BROKER_ROUTE_MISSING") for error in errors))

    def test_missing_evidence_is_check_failure_without_device_commands(self):
        with patch.object(coverage, "INPUTS", (("test", "hot_code", "no/file", "nonexistent"),)), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            code = coverage.main(["--check", "--json"])
        self.assertEqual(code, 1)
        report = json.loads(out.getvalue())
        self.assertIn("INPUT_EVIDENCE_MISSING no/file", report["check_errors"])
        self.assertEqual(report["runtime_inputs"][0]["impact"], "unknown")

    def test_soong_distinguishes_missing_declared_source_from_unbuilt_artifact(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "Android.bp").write_text(
                'sh_binary {\n name: "needed",\n src: "bin/launcher",\n}\n'
                'android_app_import {\n name: "pending",\n apk: "out/Example.apk",\n}\n')
            errors = []
            _, unavailable = coverage._soong_inputs(root, ["Android.bp"], errors)
            self.assertEqual(errors, ["SOONG_SOURCE_MISSING bin/launcher"])
            self.assertEqual(unavailable, ["out/Example.apk"])

    def test_source_walk_uses_only_git_and_keeps_untracked_sources(self):
        with patch.object(coverage.subprocess, "check_output", return_value=b"system/new/input\0") as git:
            self.assertEqual(coverage._paths(ROOT), ["system/new/input"])
        args = git.call_args.args[0]
        self.assertEqual(args[:4], ["git", "-C", str(ROOT), "ls-files"])
        self.assertIn("--others", args)
        self.assertIn("--exclude-standard", args)

    def test_user_supplied_archive_is_checked_even_if_partial_or_invalid(self):
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "target-files.zip"
            with zipfile.ZipFile(archive, "w") as z:
                z.writestr("VENDOR/lib64/hw/camera.so", b"x")
                z.writestr("NEW_COMPONENT/unknown", b"x")
            with contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(coverage.main(["--json", "--target-files", str(archive), "--check"]), 1)
            result = json.loads(out.getvalue())
            self.assertEqual(result["image"]["inventory"]["hal"]["count"], 1)
            self.assertEqual(result["image"]["unrecognized"]["count"], 1)
            self.assertIn("MISSING_PARTITION_IMAGES", result["check_errors"])
            self.assertFalse(result["accepted"])
            archive.write_bytes(b"not a zip")
            invalid = coverage.inspect_coverage(ROOT, archive)
            self.assertIn("INVALID_TARGET_FILES", invalid["check_errors"])
            self.assertIn("REQUESTED_IMAGE_UNAVAILABLE", invalid["check_errors"])

    def test_real_command_is_discoverable_from_another_directory(self):
        with tempfile.TemporaryDirectory() as work:
            proc = subprocess.run(
                [str(ROOT / "scripts/haipro"), "live", "coverage", "--json", "--check"],
                cwd=work, text=True, capture_output=True, env=dict(os.environ, PYTHONDONTWRITEBYTECODE="1"))
            self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout[:500])
            result = json.loads(proc.stdout)
            self.assertNotIn("paths", result["source"])
            self.assertFalse(result["accepted"])
            self.assertEqual(result["status"], "source_only")
            self.assertFalse(list(Path(work).iterdir()))


if __name__ == "__main__":
    unittest.main()

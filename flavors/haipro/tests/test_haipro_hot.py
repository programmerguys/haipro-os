# SPDX-License-Identifier: Apache-2.0
"""Unit tests for M2.3 haipro_hot.py (`haipro ship --hot` & `haipro dev --hot`)."""

from __future__ import annotations

import contextlib
import io
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

OTA_DIR = pathlib.Path(__file__).resolve().parents[1] / "ota"
REPO_ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(OTA_DIR))
import haipro_hot  # noqa: E402


def _completed(stdout: str = "", returncode: int = 0) -> subprocess.CompletedProcess:
    return subprocess.CompletedProcess(args=[], returncode=returncode, stdout=stdout, stderr="")


class ClassifyAndSingleTrackTest(unittest.TestCase):
    def test_l1_genui_ast_single_track(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/agent-app/src/genui/weather_card.json\n"
            "A\tspec/genui/layout.fbs\n"
            "M\tsystem/agent-app/src/home.ast.json\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertEqual(plan["decision"], "route_l1_genui_ast")
        self.assertFalse(plan["blocked"])
        self.assertFalse(plan["requires_reboot"])
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_L1_GENUI])
        self.assertEqual(plan["estimated_ms"]["label"], "~10-12ms")
        self.assertTrue(any("hot-bundle-publish.py" in " ".join(c["cmd"]) for c in plan["commands"]))

    def test_l2_hbc_single_track(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/agent-app/src/components/AgentChatScreen.tsx\n"
            "A\tapp/settings.tsx\n"
        )
        plan = haipro_hot.plan_hot_ship(changes, build_id="b-101", rollback_index=7)
        self.assertEqual(plan["decision"], "route_l2_hbc_hot")
        self.assertFalse(plan["blocked"])
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_L2_HBC])
        self.assertEqual(plan["estimated_ms"]["label"], "~200-300ms")
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertTrue(any("expo export:embed" in c for c in cmds))
        self.assertTrue(any("hot-bundle-publish.py sign" in c and "--build-id b-101" in c for c in cmds))
        self.assertTrue(any("ota-push.py" in c for c in cmds))

    def test_l2_hbc_adb_mode_uses_drill_commands(self):
        changes = haipro_hot.parse_git_name_status("M\tsystem/agent-app/src/App.tsx\n")
        plan = haipro_hot.plan_hot_ship(changes, use_adb=True, device="PIXEL9USB")
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertTrue(any("hot-bundle-publish.py drill-commands" in c and "--serial PIXEL9USB" in c for c in cmds))

    def test_bg_rcu_rules_single_track(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tbundles/routing/default.json\n"
            "A\tflavors/haipro/bundles/triggers.json\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertEqual(plan["decision"], "route_bg_rcu_rules")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_RCU])
        self.assertEqual(plan["estimated_ms"]["label"], "~0.1s")
        self.assertFalse(plan["blocked"])

    def test_bg_daemon_hotcut_single_track(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tflavors/haipro/hotcut/mux/mux.go\n"
            "M\tflavors/haipro/connect/tunnel.go\n"
            "M\tsystem/assistant/broker/org/agentos/lab/InvokeBus.java\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertEqual(plan["decision"], "route_bg_daemon_hotcut")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_DAEMON])
        self.assertEqual(plan["estimated_ms"]["label"], "30-50ms")
        self.assertFalse(plan["blocked"])

    def test_priv_app_overlay_single_track(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/agent-app/modules/taku-agent/android/src/main/java/org/agentos/HotBundleSlotManager.kt\n"
            "M\tsystem/agent-app/modules/taku-agent/android/src/main/AndroidManifest.xml\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertEqual(plan["decision"], "route_priv_app_overlay")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_PRIV_APP])
        self.assertEqual(plan["estimated_ms"]["label"], "5-15s")
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertTrue(any("scripts/push-l3-apk.py --component agent-app" in c for c in cmds))

    def test_apex_rom_single_track_blocks_hot_push(self):
        for path in (
            "framework/base/core/java/android/app/Activity.java",
            "services/core/java/com/android/server/wm/WindowManagerService.java",
            "sepolicy/private/haipro_agent.te",
            "apex/com.haipro.runtime/apex_manifest.json",
        ):
            with self.subTest(path=path):
                plan = haipro_hot.plan_hot_ship(haipro_hot.parse_git_name_status(f"M\t{path}\n"))
                self.assertEqual(plan["decision"], "block_route_to_apex_rom")
                self.assertTrue(plan["blocked"])
                self.assertTrue(plan["requires_reboot"])
                self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_APEX_ROM])
                self.assertTrue(plan["warnings"])

    def test_non_runtime_docs_and_tests_yield_noop(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tdocs/README.md\n"
            "A\tflavors/haipro/tests/test_haipro_hot.py\n"
            "M\tsystem/agent-app/src/chat/foo.test.mjs\n"
            "M\tsystem/agent-app/modules/taku-agent/android/src/test/java/FooTest.kt\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertEqual(plan["decision"], "noop")
        self.assertFalse(plan["blocked"])
        self.assertEqual(plan["execution_tracks"], [])
        self.assertEqual(plan["commands"], [])
        self.assertEqual(len(plan["non_runtime_files"]), 4)


class MultiTrackSafetyMergeTest(unittest.TestCase):
    def test_kotlin_plus_js_upgrades_to_priv_app_overlay(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/agent-app/modules/taku-agent/android/src/main/java/Bridge.kt\n"
            "M\tsystem/agent-app/src/components/ChatView.tsx\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertFalse(plan["blocked"])
        self.assertEqual(plan["decision"], "route_priv_app_overlay")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_PRIV_APP])
        self.assertEqual(len(plan["upgrades"]), 1)
        self.assertEqual(plan["upgrades"][0]["from"], haipro_hot.TRACK_L2_HBC)
        self.assertEqual(plan["upgrades"][0]["to"], haipro_hot.TRACK_PRIV_APP)
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertFalse(any("hot-bundle-publish.py" in c for c in cmds))
        self.assertTrue(any("scripts/push-l3-apk.py --component agent-app" in c for c in cmds))

    def test_sepolicy_plus_js_and_daemon_is_blocked(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsepolicy/private/haipro.te\n"
            "M\tsystem/agent-app/src/App.tsx\n"
            "M\tflavors/haipro/hotcut/supervisor/supervisor.go\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertTrue(plan["blocked"])
        self.assertTrue(plan["requires_reboot"])
        self.assertEqual(plan["decision"], "block_route_to_apex_rom")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_APEX_ROM])
        upgraded_from = {u["from"] for u in plan["upgrades"]}
        self.assertEqual(upgraded_from, {haipro_hot.TRACK_L2_HBC, haipro_hot.TRACK_BG_DAEMON})
        self.assertTrue(all(c.get("advisory") for c in plan["commands"]))

    def test_compatible_multi_track_dependency_safe_order(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/agent-app/src/genui/card.json\n"
            "M\tsystem/agent-app/src/App.tsx\n"
            "M\tbundles/policy/rules.json\n"
            "M\tflavors/haipro/hotcut/mux/mux.go\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertFalse(plan["blocked"])
        self.assertEqual(plan["decision"], "route_multi_track")
        self.assertEqual(
            plan["execution_tracks"],
            [
                haipro_hot.TRACK_BG_DAEMON,
                haipro_hot.TRACK_BG_RCU,
                haipro_hot.TRACK_L2_HBC,
                haipro_hot.TRACK_L1_GENUI,
            ],
        )
        self.assertEqual(plan["estimated_ms"]["min"], 30 + 80 + 200 + 10)
        self.assertEqual(plan["estimated_ms"]["max"], 50 + 120 + 300 + 12)


class DeleteAndRenameEdgeCasesTest(unittest.TestCase):
    def test_deleted_js_file_still_routes_to_l2_hbc(self):
        changes = haipro_hot.parse_git_name_status("D\tsystem/agent-app/src/old_screen.tsx\n")
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_L2_HBC])

    def test_deleted_sepolicy_file_still_blocks(self):
        changes = haipro_hot.parse_git_name_status("D\tsepolicy/private/legacy.te\n")
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertTrue(plan["blocked"])
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_APEX_ROM])

    def test_rename_out_of_sepolicy_still_triggers_apex_gate(self):
        changes = haipro_hot.parse_git_name_status("R100\tsepolicy/private/old.te\tdocs/archived.md\n")
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertTrue(plan["blocked"])
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_APEX_ROM])
        self.assertIn("sepolicy/private/old.te", plan["track_files"][haipro_hot.TRACK_APEX_ROM])

    def test_rename_js_into_native_triggers_priv_app_upgrade(self):
        changes = haipro_hot.parse_git_name_status(
            "R085\tapp/helper.ts\tsystem/agent-app/modules/taku-agent/android/Helper.kt\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_PRIV_APP])
        self.assertEqual(len(plan["upgrades"]), 1)
        self.assertEqual(plan["upgrades"][0]["from"], haipro_hot.TRACK_L2_HBC)

    def test_copy_rule_bundle_routes_to_rcu(self):
        changes = haipro_hot.parse_git_name_status("C100\tbundles/a.json\tbundles/b.json\n")
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_RCU])


class ShipCliAndGitIntegrationTest(unittest.TestCase):
    def test_ship_dry_run_json_against_real_temp_git_repo(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = pathlib.Path(tmp)
            subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.email", "local-test"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.name", "Test"], cwd=repo, check=True)
            (repo / "README.md").write_text("init\n", encoding="utf-8")
            subprocess.run(["git", "add", "README.md"], cwd=repo, check=True)
            subprocess.run(["git", "commit", "-q", "-m", "init"], cwd=repo, check=True)

            # Create an untracked JS file and a staged RCU bundle
            js_file = repo / "system/agent-app/src/NewCard.tsx"
            js_file.parent.mkdir(parents=True, exist_ok=True)
            js_file.write_text("export const x = 1;\n", encoding="utf-8")
            rcu_file = repo / "bundles/routes.json"
            rcu_file.parent.mkdir(parents=True, exist_ok=True)
            rcu_file.write_text("{}\n", encoding="utf-8")
            subprocess.run(["git", "add", "bundles/routes.json"], cwd=repo, check=True)

            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = haipro_hot.main(["ship", "--hot", "--dry-run", "--json"], repo_root=repo)
            self.assertEqual(rc, 0)
            payload = json.loads(buf.getvalue())
            self.assertEqual(payload["schema"], "haipro.hot-ship-plan/1")
            self.assertEqual(payload["decision"], "route_multi_track")
            self.assertEqual(
                payload["execution_tracks"],
                [haipro_hot.TRACK_BG_RCU, haipro_hot.TRACK_L2_HBC],
            )
            self.assertIn("system/agent-app/src/NewCard.tsx", payload["track_files"][haipro_hot.TRACK_L2_HBC])
            self.assertIn("bundles/routes.json", payload["track_files"][haipro_hot.TRACK_BG_RCU])

    def test_ship_non_dry_run_returns_3_when_blocked_by_sepolicy(self):
        def fake_runner(cmd, **kwargs):
            if "diff" in cmd:
                return _completed("M\tsepolicy/private/haipro.te\n")
            return _completed("")

        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = haipro_hot.main(["ship", "--hot", "--json"], runner=fake_runner)
        self.assertEqual(rc, 3)
        payload = json.loads(buf.getvalue())
        self.assertTrue(payload["blocked"])

    def test_scripts_haipro_wrapper_invokes_cli(self):
        wrapper = REPO_ROOT / "scripts" / "haipro"
        self.assertTrue(wrapper.is_file())
        proc = subprocess.run(
            [str(wrapper), "ship", "--hot", "--dry-run", "--json", "--base", "HEAD", "--no-untracked"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        payload = json.loads(proc.stdout)
        self.assertEqual(payload["schema"], "haipro.hot-ship-plan/1")


class DevHotDiscoveryAndEnvTest(unittest.TestCase):
    def _mock_runner(self, adb_devices: str = "", adb_mdns: str = "", ts_json: str = ""):
        def runner(cmd, **kwargs):
            if cmd[:2] == ["adb", "devices"]:
                return _completed(adb_devices)
            if cmd[:2] == ["adb", "mdns"]:
                return _completed(adb_mdns)
            if cmd[:2] == ["tailscale", "status"]:
                return _completed(ts_json)
            return _completed("", returncode=1)

        return runner

    def test_priority_usb_beats_lan_and_tailscale(self):
        adb_out = (
            "List of devices attached\n"
            "192.0.2.42:37891       device product:tokay model:Pixel_9 device:tokay\n"
            "100.88.12.34:5555      device product:tokay model:Pixel_9 device:tokay\n"
            "48071FDAP00012         device usb:1-1 product:tokay model:Pixel_9 device:tokay\n"
        )
        plan = haipro_hot.plan_hot_dev(runner=self._mock_runner(adb_devices=adb_out), env={})
        self.assertEqual(plan["selected_link"]["transport"], "usb")
        self.assertEqual(plan["selected_link"]["target"], "48071FDAP00012")
        self.assertEqual(plan["env"]["HAIPRO_FAST_TRANSFORM"], "1")
        self.assertEqual(plan["env"]["HAIPRO_HMR_DEBOUNCE_MS"], "8")
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertIn("adb -s 48071FDAP00012 reverse tcp:8081 tcp:8081", cmds)
        self.assertTrue(any("expo start --dev-client --port 8081 --localhost" in c for c in cmds))

    def test_priority_lan_beats_tailscale_when_no_usb(self):
        mdns_out = "adb-48071FDAP00012\t_adb-tls-connect._tcp\t192.0.2.19:41235\n"
        ts_out = json.dumps(
            {
                "Peer": {
                    "p1": {
                        "Online": True,
                        "OS": "android",
                        "HostName": "pixel-9",
                        "TailscaleIPs": ["100.90.1.5"],
                    }
                }
            }
        )
        plan = haipro_hot.plan_hot_dev(
            runner=self._mock_runner(adb_devices="List of devices attached\n", adb_mdns=mdns_out, ts_json=ts_out),
            env={},
        )
        self.assertEqual(plan["selected_link"]["transport"], "lan")
        self.assertEqual(plan["selected_link"]["target"], "192.0.2.19:41235")
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertIn("adb connect 192.0.2.19:41235", cmds)
        self.assertTrue(any("--lan" in c for c in cmds))

    def test_priority_tailscale_fallback_when_no_usb_or_lan(self):
        ts_out = json.dumps(
            {
                "Peer": {
                    "p1": {
                        "Online": True,
                        "OS": "android",
                        "HostName": "pixel9-pro",
                        "TailscaleIPs": ["100.101.20.30"],
                    }
                }
            }
        )
        plan = haipro_hot.plan_hot_dev(
            runner=self._mock_runner(adb_devices="List of devices attached\n", ts_json=ts_out),
            env={},
        )
        self.assertEqual(plan["selected_link"]["transport"], "tailscale")
        self.assertEqual(plan["selected_link"]["target"], "100.101.20.30:5555")
        self.assertTrue(plan["selected_link"]["is_pixel9"])

    def test_usb_prefers_pixel9_among_multiple_usb_devices(self):
        adb_out = (
            "List of devices attached\n"
            "AAA11111               device usb:1-1 product:generic model:Generic_Phone\n"
            "ZZZ99999               device usb:1-2 product:caiman model:Pixel_9_Pro\n"
        )
        plan = haipro_hot.plan_hot_dev(runner=self._mock_runner(adb_devices=adb_out), env={})
        self.assertEqual(plan["selected_link"]["target"], "ZZZ99999")
        self.assertTrue(plan["selected_link"]["is_pixel9"])

    def test_dev_cli_dry_run_json_and_explicit_device(self):
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = haipro_hot.main(
                ["dev", "--hot", "--dry-run", "--json", "--device", "PIXEL9SER", "--port", "8082"],
                env={},
            )
        self.assertEqual(rc, 0)
        payload = json.loads(buf.getvalue())
        self.assertEqual(payload["schema"], "haipro.hot-dev-plan/1")
        self.assertEqual(payload["selected_link"]["transport"], "usb")
        self.assertEqual(payload["selected_link"]["target"], "PIXEL9SER")
        self.assertEqual(payload["env"], {"HAIPRO_FAST_TRANSFORM": "1", "HAIPRO_HMR_DEBOUNCE_MS": "8"})
        self.assertEqual(payload["port"], 8082)

    def test_dev_no_device_graceful_fallback(self):
        plan = haipro_hot.plan_hot_dev(
            runner=self._mock_runner(adb_devices="List of devices attached\n"),
            env={},
        )
        self.assertIsNone(plan["selected_link"])
        self.assertTrue(any("No USB/LAN/Tailscale" in n for n in plan["notes"]))
        self.assertEqual(plan["env"], {"HAIPRO_FAST_TRANSFORM": "1", "HAIPRO_HMR_DEBOUNCE_MS": "8"})


if __name__ == "__main__":
    unittest.main()

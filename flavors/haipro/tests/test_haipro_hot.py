# SPDX-License-Identifier: Apache-2.0
"""Unit & downstream-CLI integration tests for M2.3 haipro_hot.py (`haipro ship --hot` & `haipro dev --hot`)."""

from __future__ import annotations

import contextlib
import io
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

OTA_DIR = pathlib.Path(__file__).resolve().parents[1] / "ota"
REPO_ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(OTA_DIR))
import haipro_hot  # noqa: E402


def _completed(stdout: str = "", returncode: int = 0) -> subprocess.CompletedProcess:
    return subprocess.CompletedProcess(args=[], returncode=returncode, stdout=stdout, stderr="")


class ClassifyAndSingleTrackTest(unittest.TestCase):
    def test_l1_genui_ast_single_track_never_signs_as_hermes_bundle(self):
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
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        # P1 #4: NEVER disguise JSON/.fbs as index.android.bundle via hot-bundle-publish.py
        self.assertFalse(any("hot-bundle-publish.py" in c for c in cmds))
        self.assertFalse(any("index.android.bundle" in c for c in cmds))
        self.assertTrue(any(c.get("channel") == "l1_genui_ast" for c in plan["commands"]))

    def test_l2_hbc_uses_split_hbc_absolute_paths_and_real_adb_inbox(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/agent-app/src/components/AgentChatScreen.tsx\n"
            "A\tapp/settings.tsx\n"
        )
        plan = haipro_hot.plan_hot_ship(
            changes,
            build_id="b-101",
            rollback_index=7,
            device="PIXEL9USB",
            out_dir="out/hot-ship",
        )
        self.assertEqual(plan["decision"], "route_l2_hbc_hot")
        self.assertFalse(plan["blocked"])
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_L2_HBC])
        self.assertEqual(plan["estimated_ms"]["label"], "~200-300ms")

        by_step = {c["step"]: c for c in plan["commands"]}
        # P1 #3: build-split-hbc.cjs and sign-split share the exact same absolute path
        build_cmd = by_step["build_split_hbc"]["cmd"]
        sign_cmd = by_step["sign_split_hbc"]["cmd"]
        out_idx = build_cmd.index("--out") + 1
        split_out = pathlib.Path(build_cmd[out_idx])
        self.assertTrue(split_out.is_absolute())
        self.assertEqual(sign_cmd[sign_cmd.index("--vendor") + 1], str(split_out / "vendor.hbc"))
        self.assertEqual(sign_cmd[sign_cmd.index("--app") + 1], str(split_out / "app.hbc"))

        # P1 #2 & #3: never send haipro.hot-bundle-signed/1 to ota-push.py, never fake-exec drill-commands
        all_cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertFalse(any("ota-push.py" in c for c in all_cmds))
        self.assertFalse(any("drill-commands" in c for c in all_cmds))
        self.assertIn("adb_push_hot_bundle", by_step)
        self.assertIn("PIXEL9USB", by_step["adb_push_hot_bundle"]["cmd"])

    def test_l2_hbc_with_prev_build_dir_and_prev_signed_dir_split_paths(self):
        changes = haipro_hot.parse_git_name_status("M\tsystem/agent-app/src/App.tsx\n")
        plan = haipro_hot.plan_hot_ship(
            changes,
            build_id="b-102",
            rollback_index=8,
            prev_build_dir="out/prev-build",
            prev_signed_dir="out/prev-signed",
        )
        by_step = {c["step"]: c for c in plan["commands"]}
        build_cmd = by_step["build_split_hbc"]["cmd"]
        sign_cmd = by_step["sign_split_hbc"]["cmd"]
        self.assertTrue(build_cmd[build_cmd.index("--base") + 1].endswith("out/prev-build"))
        self.assertTrue(sign_cmd[sign_cmd.index("--base-dir") + 1].endswith("out/prev-signed"))
        self.assertIn("--app-alt", sign_cmd)
        # P2: default signing key expands ~
        self.assertFalse(sign_cmd[sign_cmd.index("--signing-key") + 1].startswith("~"))

    def test_bg_rcu_rules_validates_and_pushes_atomically_without_ota_publish(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tbundles/routing/default.json\n"
            "A\tflavors/haipro/bundles/triggers.json\n"
        )
        plan = haipro_hot.plan_hot_ship(changes, device="PIXEL9USB")
        self.assertEqual(plan["decision"], "route_bg_rcu_rules")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_RCU])
        self.assertEqual(plan["estimated_ms"]["label"], "~0.1s")
        self.assertFalse(plan["blocked"])
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        # P1 #6: never misroute RCU JSON bundles to ota-publish.py
        self.assertFalse(any("ota-publish.py" in c for c in cmds))
        self.assertTrue(any(".default.json.tmp" in c for c in cmds))
        self.assertTrue(any(f"mv {haipro_hot.RCU_BUNDLES_DIR}/.default.json.tmp" in c for c in cmds))

    def test_bg_rcu_rules_deleted_file_skips_json_validation_and_removes_on_device(self):
        changes = haipro_hot.parse_git_name_status("D\tbundles/routing/obsolete.json\n")
        plan = haipro_hot.plan_hot_ship(changes, device="PIXEL9USB")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_RCU])
        steps = [c["step"] for c in plan["commands"]]
        self.assertNotIn("validate_rcu_bundles", steps)
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertTrue(any(f"rm -f {haipro_hot.RCU_BUNDLES_DIR}/obsolete.json" in c for c in cmds))

    def test_bg_daemon_hotcut_worker_cross_compiles_signs_pushes_and_deploys_slot(self):
        changes = haipro_hot.parse_git_name_status("M\tflavors/haipro/hotcut/worker/worker.go\n")
        plan = haipro_hot.plan_hot_ship(
            changes,
            device="PIXEL9USB",
            build_id="w-9",
            rollback_index=9,
            signing_key="~/ota-signing.pem",
            slot_key="~/slot-signing.json",
        )
        self.assertEqual(plan["decision"], "route_bg_daemon_hotcut")
        self.assertEqual(plan["warnings"], [])
        by_step = {c["step"]: c for c in plan["commands"]}
        self.assertEqual(
            by_step["build_hotcut_worker_arm64"]["env"],
            {"GOOS": "linux", "GOARCH": "arm64", "CGO_ENABLED": "0"},
        )
        sign_cmd = by_step["sign_hotcut_worker_slot"]["cmd"]
        self.assertIn("sign", sign_cmd)
        key_val = sign_cmd[sign_cmd.index("-key") + 1]
        self.assertFalse(key_val.startswith("~"))
        self.assertTrue(key_val.endswith("slot-signing.json"))
        self.assertFalse(by_step["sign_hotcut_worker_slot"].get("advisory", False))
        self.assertIn("/data/haipro/slots/b/", by_step["push_hotcut_worker_slot"]["cmd"])
        self.assertEqual(
            by_step["supervisor_deploy_slot"]["cmd"],
            ["adb", "-s", "PIXEL9USB", "shell", "haipro-supervisor", "deploy", "-slot", "b"],
        )

    def test_slot_key_and_signing_key_are_independent_in_mixed_worker_and_js_change(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tflavors/haipro/hotcut/worker/worker.go\n"
            "M\tsystem/agent-app/src/App.tsx\n"
        )
        plan = haipro_hot.plan_hot_ship(
            changes,
            signing_key="~/keys/ota.pem",
            slot_key="~/keys/slot.json",
            device="PIXEL9USB",
        )
        by_step = {c["step"]: c for c in plan["commands"]}
        slot_cmd = by_step["sign_hotcut_worker_slot"]["cmd"]
        hbc_cmd = by_step["sign_split_hbc"]["cmd"]
        slot_key_val = slot_cmd[slot_cmd.index("-key") + 1]
        ota_key_val = hbc_cmd[hbc_cmd.index("--signing-key") + 1]
        self.assertTrue(slot_key_val.endswith("/keys/slot.json"))
        self.assertTrue(ota_key_val.endswith("/keys/ota.pem"))
        self.assertNotEqual(slot_key_val, ota_key_val)

    def test_missing_slot_key_warns_on_dry_run_and_fails_fast_on_exec(self):
        def fake_runner(cmd, **kwargs):
            if "diff" in cmd:
                return _completed("M\0flavors/haipro/hotcut/worker/worker.go\0")
            return _completed("")

        buf_dry = io.StringIO()
        with contextlib.redirect_stdout(buf_dry):
            rc_dry = haipro_hot.main(["ship", "--hot", "--dry-run", "--json"], runner=fake_runner)
        self.assertEqual(rc_dry, 0)
        plan = json.loads(buf_dry.getvalue())
        self.assertTrue(any(w.startswith("MISSING_SLOT_KEY:") for w in plan["warnings"]))
        by_step = {c["step"]: c for c in plan["commands"]}
        self.assertTrue(by_step["sign_hotcut_worker_slot"].get("advisory"))
        self.assertTrue(by_step["supervisor_deploy_slot"].get("advisory"))

        buf_exec = io.StringIO()
        err_exec = io.StringIO()
        with contextlib.redirect_stdout(buf_exec), contextlib.redirect_stderr(err_exec):
            rc_exec = haipro_hot.main(["ship", "--hot", "--json"], runner=fake_runner)
        self.assertEqual(rc_exec, 2)
        self.assertIn("--slot-key", err_exec.getvalue())

    def test_bg_daemon_hotcut_resident_and_connect_do_not_fake_slot_deploy(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tflavors/haipro/hotcut/mux/mux.go\n"
            "M\tflavors/haipro/connect/cmd/haipro-connect/main.go\n"
        )
        plan = haipro_hot.plan_hot_ship(changes, device="PIXEL9USB")
        self.assertEqual(plan["decision"], "route_bg_daemon_hotcut")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_DAEMON])
        by_step = {c["step"]: c for c in plan["commands"]}
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertFalse(any("ota-publish.py" in c for c in cmds))
        # P1-A: resident broker-mux / supervisor & connect MUST NOT pretend `deploy -slot b` hot-swaps them
        self.assertFalse(any("haipro-supervisor deploy" in c for c in cmds))
        self.assertEqual(
            by_step["build_hotcut_resident_arm64"]["env"],
            {"GOOS": "linux", "GOARCH": "arm64", "CGO_ENABLED": "0"},
        )
        self.assertTrue(by_step["stage_hotcut_resident_restart"].get("advisory"))
        self.assertTrue(by_step["reload_haipro_connect_mbb"].get("advisory"))

    def test_bg_daemon_broker_java_uses_ota_publish_broker(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/assistant/broker/org/agentos/lab/InvokeBus.java\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_DAEMON])
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertTrue(any("ota-publish.py publish" in c and "--broker" in c for c in cmds))
        self.assertTrue(any("ota-push.py" in c and "--components broker" in c for c in cmds))

    def test_priv_app_overlay_uses_real_push_l3_apk_positional_args(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/agent-app/modules/taku-agent/android/src/main/java/org/agentos/HotBundleSlotManager.kt\n"
            "M\tsystem/agent-app/modules/taku-agent/android/src/main/AndroidManifest.xml\n"
        )
        plan = haipro_hot.plan_hot_ship(changes, device="PIXEL9USB", build_id="b-55")
        self.assertEqual(plan["decision"], "route_priv_app_overlay")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_PRIV_APP])
        self.assertEqual(plan["estimated_ms"]["label"], "5-15s")
        cmd = plan["commands"][0]["cmd"]
        # P1 #1: positional "agent-app", required --serial, required --backup-dir, NO --component flag
        self.assertEqual(cmd[:3], ["python3", "scripts/push-l3-apk.py", "agent-app"])
        self.assertNotIn("--component", cmd)
        self.assertIn("--serial", cmd)
        self.assertIn("PIXEL9USB", cmd)
        self.assertIn("--backup-dir", cmd)

    def test_priv_app_default_ota_route_builds_apk_before_ota_publish(self):
        # P1-B: without --adb/--device, must build fresh APK before calling ota-publish.py
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/agent-app/modules/taku-agent/android/src/main/java/Bridge.kt\n"
            "M\tsystem/assistant/src/main/java/Main.kt\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        steps = [c["step"] for c in plan["commands"]]
        self.assertIn("build_priv_app_agent_apk", steps)
        self.assertIn("build_priv_app_assistant_apk", steps)
        self.assertLess(steps.index("build_priv_app_agent_apk"), steps.index("ota_publish_priv_app"))
        self.assertLess(steps.index("build_priv_app_assistant_apk"), steps.index("ota_publish_priv_app"))
        pub_cmd = next(c["cmd"] for c in plan["commands"] if c["step"] == "ota_publish_priv_app")
        self.assertIn("--agent-apk", pub_cmd)
        self.assertIn("--assistant-apk", pub_cmd)
        self.assertFalse(pub_cmd[pub_cmd.index("--signing-key") + 1].startswith("~"))

    def test_high_risk_native_system_and_build_files_always_blocked(self):
        # P1 #5: every single one of these MUST hit TRACK_APEX_ROM (blocked=True)
        high_risk_paths = (
            "framework/base/core/java/android/app/Activity.java",
            "services/core/java/com/android/server/wm/WindowManagerService.java",
            "sepolicy/private/haipro_agent.te",
            "apex/com.haipro.runtime/apex_manifest.json",
            "system/camera-pipeline/lut/native/lut.cpp",
            "system/camera-pipeline/lut/native/taku_lut.c",
            "system/audio-engine/Android.bp",
            "system/agent-app/Android.bp",
            "Android.bp",
            "image/taku.mk",
            "adapters/network-client/Android.bp",
            "tooling/diagnostics/src/org/agentos/Probe.java",
            "core/native_hook.h",
            "flavors/haipro/apps/custom/Main.kt",
            "scripts/build-android.sh",
            "scripts/pixel9-ota.py",
        )
        for path in high_risk_paths:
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

    def test_platform_inputs_and_boot_recovery_cannot_be_pushed_as_app_assets(self):
        for path in (
            "boot.img", "vendor_kernel_boot.img.lz4", "RADIO/modem.bin", "PVMFW/pvmfw",
            "INIT_BOOT/RAMDISK/init", "BOOT/kernel", "VENDOR/bin/hw/vendor.camera-service",
            "common/gki/Kconfig", "private/google-modules/display/BUILD.bazel",
            "vendor_dlkm/lib/modules/sensor.ko", "out/lib/modules/display.ko.zst",
            "VENDOR_DLKM/lib/modules/modules.load", "SYSTEM/bin/app_process64",
            "hardware/interfaces/media/Codec.aidl", "vendor/google/tokay/proprietary/keymaster.xml",
            "art/runtime/BUILD", "bionic/linker/linker.map", "frameworks/base/services/core/file.aidl",
            "system/agent-app/modules/foo/android/lib/libnative.so", "image/island/blob.apex",
            "system/lockscreen/fstab.tokay", "system/island/lib64/libandroid.so.1",
            "out/com.android.art.capex", "custom/firmware/radio.bin", "out/a.dtbo",
            "flavors/haipro/liveos/shell/guard.sh", "flavors/haipro/liveos/shell/haipro-shell-guard.rc",
            "system/assistant/agentos-codex.rc", "scripts/ota_chain.py", "scripts/ota_release.py",
            "scripts/build-native-protocol.py", "scripts/prepare-image-assets.py",
            "flavors/haipro/apply-flavor.py", "flavors/haipro/ota-manifest.template.json",
        ):
            with self.subTest(path=path):
                plan = haipro_hot.plan_hot_ship([haipro_hot.GitChange("M", path)])
                self.assertTrue(plan["blocked"])
                self.assertEqual(plan["track_files"], {haipro_hot.TRACK_APEX_ROM: [path]})
                self.assertTrue(all(c.get("advisory") for c in plan["commands"]))

    def test_java_test_suffix_alone_does_not_remove_production_code(self):
        for path, track, step in (
            ("system/assistant/broker/org/agentos/lab/OtaSelfTest.java",
             haipro_hot.TRACK_BG_DAEMON, "build_broker_jar"),
            ("system/assistant/src/org/agentos/assistant/StartupTest.java",
             haipro_hot.TRACK_PRIV_APP, "build_priv_app_assistant_apk"),
            ("system/agent-app/modules/taku-agent/android/src/main/java/BootTest.kt",
             haipro_hot.TRACK_PRIV_APP, "build_priv_app_agent_apk"),
        ):
            with self.subTest(path=path):
                plan = haipro_hot.plan_hot_ship([haipro_hot.GitChange("M", path)])
                self.assertEqual(plan["execution_tracks"], [track])
                self.assertIn(step, [c["step"] for c in plan["commands"]])
        for path in ("system/assistant/tests/org/agentos/lab/OtaSelfTest.java",
                     "system/agent-app/modules/m/android/src/androidTest/java/BootTest.kt"):
            self.assertEqual(haipro_hot.classify_path(path), haipro_hot.TRACK_NON_RUNTIME)

    def test_locked_kernel_device_and_target_file_roots_cover_extensionless_members(self):
        image = REPO_ROOT / "image"
        paths = []
        for source in ("devices", "kernel"):
            manifest = ET.parse(image / "manifests" / f"{source}.xml")
            paths.extend(p.attrib["path"] + "/binary" for p in manifest.iter("project"))
        for side in ("vendor", "framework"):
            listing = image / "mixed-build" / "tokay" / f"{side}-item-list.txt"
            paths.extend(line.replace("*", "binary") for line in listing.read_text().splitlines())
        for path in paths:
            with self.subTest(path=path):
                self.assertEqual(haipro_hot.classify_path(path), haipro_hot.TRACK_APEX_ROM)

    def test_packaged_skills_and_extensionless_rom_launcher_are_not_repository_metadata(self):
        for path in ("system/assistant/assets/skills/tools/SKILL.md", "system/assistant/assets/emoji/reactions.tsv"):
            plan = haipro_hot.plan_hot_ship([haipro_hot.GitChange("M", path)])
            self.assertIn("build_priv_app_assistant_apk", [step["step"] for step in plan["commands"]])
        for path in ("adapters/codex-runtime/codex", "adapters/codex-runtime/licenses/OpenAI-NOTICE.txt",
                     "system/assistant/assets/licenses/Kotlin-LICENSE.txt"):
            self.assertEqual(haipro_hot.classify_path(path), haipro_hot.TRACK_APEX_ROM)

    def test_production_source_set_wins_over_fixture_names(self):
        base = "system/agent-app/modules/taku-home/android/src/"
        for rel in ("main/assets/tests/help.md", "main/java/tools/tests/Home.kt", "main/res/raw/test_model.json"):
            self.assertEqual(haipro_hot.classify_path(base + rel), haipro_hot.TRACK_PRIV_APP)
        self.assertEqual(haipro_hot.classify_path(base + "test/java/tools/Home.kt"), haipro_hot.TRACK_NON_RUNTIME)

    def test_shared_broker_class_needs_both_deployments_even_on_delete(self):
        path = "system/assistant/broker/org/agentos/lab/ComposerInput.java"
        plan = haipro_hot.plan_hot_ship([haipro_hot.GitChange("D", path)])
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_DAEMON, haipro_hot.TRACK_PRIV_APP])
        steps = [cmd["step"] for cmd in plan["commands"]]
        self.assertIn("build_broker_jar", steps)
        self.assertIn("build_priv_app_assistant_apk", steps)
        self.assertNotIn("build_priv_app_agent_apk", steps)


class MultiTrackSafetyMergeTest(unittest.TestCase):
    def test_unsupported_releases_stop_all_ship_commands_for_both_sides_of_rename(self):
        for path in (
            "flavors/haipro/apps/shared/res/values/styles.xml",
            "flavors/haipro/apps/daily/res/values/strings.xml",
            "tooling/capcut-draft-tool/src/capcut-20.5.0-templates.json",
            "system/assistant/assets/native/protocol.json",
        ):
            for change in (f"M\0{path}\0", f"D\0{path}\0", f"R100\0{path}\0docs/old.md\0",
                           f"R100\0docs/old.md\0{path}\0"):
                def git_only(cmd, **kwargs):
                    self.assertEqual(cmd[0], "git")
                    return _completed(change + "M\0system/agent-app/index.ts\0M\0image/island/manifest.json\0")

                with self.subTest(change=change), contextlib.redirect_stdout(io.StringIO()) as buf:
                    code = haipro_hot.main(["ship", "--hot", "--json", "--no-untracked"], runner=git_only)
                    self.assertEqual(code, 3)
                    plan = json.loads(buf.getvalue())
                    self.assertEqual(plan["decision"], "block_incomplete_release")
                    self.assertEqual(plan["commands"], [])
                    self.assertEqual(plan["execution_tracks"], [])
                    self.assertTrue(plan["blocked_consumers"][path])
                    self.assertNotIn("No runtime changes", haipro_hot.render_ship_human(plan, False))

    def test_product_copies_and_static_overlays_never_ship_only_a_shell_or_apk(self):
        for path in ("system/lockscreen/overlay/framework/res/values/config.xml",
                     "system/lockscreen/overlay/systemui/AndroidManifest.xml",
                     "system/lockscreen/media/default_lock_wallpaper.jpg",
                     "system/assistant/res/font/space_grotesk_regular.ttf",
                     "tooling/app-kit/menu-app/template/menu.js"):
            with self.subTest(path=path):
                changes = [haipro_hot.GitChange("R", "docs/retired.md", path),
                           haipro_hot.GitChange("M", "system/agent-app/index.ts")]
                plan = haipro_hot.plan_hot_ship(changes, shell_backend=lambda _: "tree")
                self.assertTrue(plan["blocked"])
                self.assertTrue(plan["requires_reboot"])
                self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_APEX_ROM])
                self.assertTrue(all(step.get("advisory") for step in plan["commands"]))

    def test_deleted_or_moved_boot_inputs_block_mixed_release_before_any_command(self):
        for change in (
            "D\0flavors/haipro/liveos/shell/guard.sh\0",
            "R100\0flavors/haipro/liveos/shell/haipro-shell-guard.rc\0docs/old.md\0",
            "R090\0docs/old.md\0vendor/bin/hw/camera-provider\0",
            "C100\0firmware/modem.bin\0docs/old.dat\0",
        ):
            def runner(cmd, **kwargs):
                self.assertEqual(cmd[0], "git", "blocked plan tried to execute a shipping command")
                return _completed(change + "M\0system/agent-app/index.ts\0"
                                  "M\0system/assistant/broker/org/agentos/lab/OtaSelfTest.java\0")

            with self.subTest(change=change), contextlib.redirect_stdout(io.StringIO()) as buf:
                rc = haipro_hot.main(["ship", "--hot", "--json", "--no-untracked"], runner=runner)
                self.assertEqual(rc, 3)
                plan = json.loads(buf.getvalue())
                self.assertEqual(set(plan["raw_tracks"]), {
                    haipro_hot.TRACK_L2_HBC, haipro_hot.TRACK_BG_DAEMON, haipro_hot.TRACK_APEX_ROM,
                })
                self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_APEX_ROM])
                self.assertTrue(all(c.get("advisory") for c in plan["commands"]))

    def test_kotlin_plus_js_upgrades_to_priv_app_overlay(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/agent-app/modules/taku-agent/android/src/main/java/Bridge.kt\n"
            "M\tsystem/agent-app/src/components/ChatView.tsx\n"
        )
        plan = haipro_hot.plan_hot_ship(changes, device="PIXEL9USB")
        self.assertFalse(plan["blocked"])
        self.assertEqual(plan["decision"], "route_priv_app_overlay")
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_PRIV_APP])
        self.assertEqual(len(plan["upgrades"]), 1)
        self.assertEqual(plan["upgrades"][0]["from"], haipro_hot.TRACK_L2_HBC)
        self.assertEqual(plan["upgrades"][0]["to"], haipro_hot.TRACK_PRIV_APP)
        cmds = [" ".join(c["cmd"]) for c in plan["commands"]]
        self.assertFalse(any("hot-bundle-publish.py" in c for c in cmds))
        self.assertTrue(any("scripts/push-l3-apk.py agent-app --serial PIXEL9USB" in c for c in cmds))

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


class DeleteRenameAndNullDelimitedEdgeCasesTest(unittest.TestCase):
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
        changes = haipro_hot.parse_git_name_status("R100\0sepolicy/private/old.te\0docs/archived.md\0")
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertTrue(plan["blocked"])
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_APEX_ROM])
        self.assertIn("sepolicy/private/old.te", plan["track_files"][haipro_hot.TRACK_APEX_ROM])

    def test_null_delimited_handles_unicode_quotes_and_tabs_without_bypass(self):
        # P2: Chinese path, quotes, and embedded tab in sepolicy path cannot bypass high-risk gate
        raw_z = (
            "M\0system/agent-app/src/组件 \"聊天\".tsx\0"
            "A\0sepolicy/private/weird\tname.te\0"
            "R090\0bundles/旧规则.json\0bundles/新规则.json\0"
        )
        changes = haipro_hot.parse_git_name_status(raw_z)
        self.assertEqual(len(changes), 3)
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertTrue(plan["blocked"])
        self.assertIn("sepolicy/private/weird\tname.te", plan["track_files"][haipro_hot.TRACK_APEX_ROM])

    def test_copy_rule_bundle_routes_to_rcu(self):
        changes = haipro_hot.parse_git_name_status("C100\0bundles/a.json\0bundles/b.json\0")
        plan = haipro_hot.plan_hot_ship(changes)
        self.assertEqual(plan["execution_tracks"], [haipro_hot.TRACK_BG_RCU])


class DownstreamScriptArgparseIntegrationTest(unittest.TestCase):
    """P2: Verify generated commands match real downstream script argparse/CLI parsers."""

    def test_push_l3_apk_real_dry_run_accepts_generated_args(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/agent-app/modules/taku-agent/android/src/main/java/Bridge.kt\n"
        )
        plan = haipro_hot.plan_hot_ship(changes, device="PIXEL9TEST", build_id="b-int")
        cmd = plan["commands"][0]["cmd"] + ["--dry-run"]
        proc = subprocess.run(cmd, cwd=REPO_ROOT, capture_output=True, text=True, check=False)
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("PIXEL9TEST", proc.stdout)

    def test_hot_bundle_publish_sign_split_accepts_generated_flags(self):
        changes = haipro_hot.parse_git_name_status("M\tsystem/agent-app/src/App.tsx\n")
        plan = haipro_hot.plan_hot_ship(changes, build_id="b-int", rollback_index=3, prev_build_dir="out/prev")
        sign_cmd = next(c["cmd"] for c in plan["commands"] if c["step"] == "sign_split_hbc")
        # Verify hot-bundle-publish.py's real argparse parses every single flag (fails only on missing files, not argparse)
        proc = subprocess.run(
            ["python3", "flavors/haipro/ota/hot-bundle-publish.py", "sign-split", "--help"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            check=True,
        )
        for flag in ("--signing-key", "--vendor", "--app", "--app-alt", "--base-dir", "--build-id", "--rollback-index", "--out-dir"):
            self.assertIn(flag, proc.stdout)
            self.assertIn(flag, sign_cmd)

    def test_build_split_hbc_parse_args_accepts_generated_flags(self):
        changes = haipro_hot.parse_git_name_status("M\tsystem/agent-app/src/App.tsx\n")
        plan = haipro_hot.plan_hot_ship(changes, prev_build_dir="out/prev")
        build_cmd = next(c["cmd"] for c in plan["commands"] if c["step"] == "build_split_hbc")
        script_args = build_cmd[2:]  # ["--out", ..., "--base", ...]
        node_check = (
            "const m = require('./scripts/build-split-hbc.cjs'); "
            "const r = m.parseArgs(process.argv.slice(1)); "
            "console.log(JSON.stringify(r));"
        )
        proc = subprocess.run(
            ["node", "-e", node_check, "--", *script_args],
            cwd=REPO_ROOT / "system" / "agent-app",
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        parsed = json.loads(proc.stdout)
        self.assertTrue(pathlib.Path(parsed["out"]).is_absolute())
        self.assertTrue(pathlib.Path(parsed["base"]).is_absolute())

    def test_ota_publish_and_ota_push_accept_generated_flags(self):
        changes = haipro_hot.parse_git_name_status(
            "M\tsystem/assistant/broker/org/agentos/lab/InvokeBus.java\n"
        )
        plan = haipro_hot.plan_hot_ship(changes)
        pub_cmd = next(c["cmd"] for c in plan["commands"] if c["step"] == "publish_broker_ota")
        push_cmd = next(c["cmd"] for c in plan["commands"] if c["step"] == "push_broker_ota")

        pub_help = subprocess.run(
            ["python3", "flavors/haipro/ota/ota-publish.py", "publish", "--help"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            check=True,
        ).stdout
        for flag in ("--signing-key", "--out-dir", "--broker"):
            self.assertIn(flag, pub_help)
            self.assertIn(flag, pub_cmd)

        push_help = subprocess.run(
            ["python3", "flavors/haipro/ota/ota-push.py", "--help"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            check=True,
        ).stdout
        for flag in ("--manifest-file", "--components"):
            self.assertIn(flag, push_help)
            self.assertIn(flag, push_cmd)


class ShipCliAndGitIntegrationTest(unittest.TestCase):
    def test_missing_hot_flag_is_rejected_by_argparse(self):
        # P2: --hot is required and not silently ignored
        for argv in (["ship", "--dry-run"], ["dev", "--dry-run"]):
            with self.subTest(argv=argv), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as ctx:
                    haipro_hot.main(argv)
                self.assertEqual(ctx.exception.code, 2)

    def test_ship_dry_run_json_against_real_temp_git_repo(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = pathlib.Path(tmp)
            subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.email", "local-test"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.name", "Test"], cwd=repo, check=True)
            (repo / "README.md").write_text("init\n", encoding="utf-8")
            subprocess.run(["git", "add", "README.md"], cwd=repo, check=True)
            subprocess.run(["git", "commit", "-q", "-m", "init"], cwd=repo, check=True)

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

    def test_ship_non_dry_run_returns_3_when_blocked_by_native_cpp(self):
        def fake_runner(cmd, **kwargs):
            if "diff" in cmd:
                return _completed("M\0system/camera-pipeline/lut/native/lut.cpp\0")
            return _completed("")

        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = haipro_hot.main(["ship", "--hot", "--json"], runner=fake_runner)
        self.assertEqual(rc, 3)
        payload = json.loads(buf.getvalue())
        self.assertTrue(payload["blocked"])

    def test_scripts_haipro_wrapper_works_through_symlink(self):
        # P2: symlink resolution via realpath
        wrapper = REPO_ROOT / "scripts" / "haipro"
        self.assertTrue(wrapper.is_file())
        with tempfile.TemporaryDirectory() as tmp:
            link = pathlib.Path(tmp) / "haipro-link"
            os.symlink(wrapper, link)
            proc = subprocess.run(
                [str(link), "ship", "--hot", "--dry-run", "--json", "--base", "HEAD", "--no-untracked"],
                cwd=tmp,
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

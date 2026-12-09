#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Host unit tests for M4.1: Custom APEX skeleton & wireless overlay sync.

100% offline with mocked ADB device state and temporary directories.
Never touches any real device or network.
"""

from __future__ import annotations

import ast
import contextlib
import importlib.util
import io
import json
import pathlib
import shlex
import shutil
import subprocess
import tempfile
import unittest
from typing import Any

FLAVOR_DIR = pathlib.Path(__file__).resolve().parents[1]
APEX_DIR = FLAVOR_DIR / "apex" / "com.haipro.runtime"
APEX_BUILDER_PATH = APEX_DIR / "apex_builder.py"
OVERLAY_SYNC_PATH = FLAVOR_DIR / "ota" / "haipro_overlay_sync.py"


def _load_module(name: str, path: pathlib.Path):
    spec = importlib.util.spec_from_file_location(name, path)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    # Register in sys.modules so dataclasses / typing resolve annotations cleanly.
    import sys
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


APEX = _load_module("haipro_apex_builder", APEX_BUILDER_PATH)
SYNC = _load_module("haipro_overlay_sync", OVERLAY_SYNC_PATH)


def _run_cli(mod, argv: list[str], **kwargs: Any) -> tuple[int, str, str]:
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = mod.main(argv, **kwargs)
    return code, out.getvalue(), err.getvalue()


class MockDevice:
    """In-memory fake ADB runner simulating a userdebug Android device."""

    WRITE_SUBCOMMANDS = frozenset({"root", "wait-for-device", "remount", "push", "enable-verity", "reboot"})

    def __init__(self, *, build_type: str = "userdebug") -> None:
        self.build_type = build_type
        self.manifest_text: str = ""
        self.pushed: list[tuple[str, str]] = []
        self.deleted: list[str] = []
        self.commands: list[list[str]] = []
        self.write_commands: list[list[str]] = []
        self.overlay_mounts: list[str] = [
            "overlay /system overlay rw,seclabel,noatime,lowerdir=/system,upperdir=/mnt/scratch/overlay/system/upper 0 0",
            "overlay /system_ext overlay rw,seclabel,noatime,lowerdir=/system_ext,upperdir=/mnt/scratch/overlay/system_ext/upper 0 0",
        ]
        self._staged_tmp: dict[str, str] = {}

    def runner(self, cmd: list[str]) -> subprocess.CompletedProcess[str]:
        self.commands.append(list(cmd))
        # Strip leading adb [-s serial]
        args = cmd[1:]
        if len(args) >= 2 and args[0] == "-s":
            args = args[2:]

        sub = args[0] if args else ""
        if sub in self.WRITE_SUBCOMMANDS:
            self.write_commands.append(list(cmd))

        if sub == "shell":
            shell_args = args[1:]
            joined = " ".join(shell_args)
            if shell_args == ["getprop", "ro.build.type"]:
                return subprocess.CompletedProcess(cmd, 0, stdout=f"{self.build_type}\n", stderr="")
            if shell_args == ["mount"]:
                return subprocess.CompletedProcess(cmd, 0, stdout="\n".join(self.overlay_mounts) + "\n", stderr="")
            if joined.startswith("if [ -f ") and "; then cat " in joined:
                return subprocess.CompletedProcess(cmd, 0, stdout=self.manifest_text, stderr="")
            # Mutating shell commands
            self.write_commands.append(list(cmd))
            if joined.startswith("rm -f "):
                tokens = shlex.split(joined)
                target = tokens[2]
                self.deleted.append(target)
                if target == SYNC.DEFAULT_DEVICE_MANIFEST:
                    self.manifest_text = ""
            elif joined.startswith("mv -f "):
                tokens = shlex.split(joined)
                src, dst = tokens[2], tokens[3]
                if src in self._staged_tmp and dst == SYNC.DEFAULT_DEVICE_MANIFEST:
                    self.manifest_text = self._staged_tmp.pop(src)
            return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

        if sub == "push":
            local_src, remote_dst = args[1], args[2]
            if remote_dst.endswith(".tmp"):
                self._staged_tmp[remote_dst] = pathlib.Path(local_src).read_text(encoding="utf-8")
            else:
                self.pushed.append((local_src, remote_dst))
            return subprocess.CompletedProcess(cmd, 0, stdout="1 file pushed.\n", stderr="")

        return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")


class ApexBuilderTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.work_apex = pathlib.Path(self.tmp.name) / "com.haipro.runtime"
        shutil.copytree(APEX_DIR, self.work_apex)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _edit_manifest(self, fn) -> None:
        p = self.work_apex / "apex_manifest.json"
        data = json.loads(p.read_text(encoding="utf-8"))
        fn(data)
        p.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")

    def test_committed_apex_skeleton_validates_and_dry_runs(self) -> None:
        code, out, err = _run_cli(APEX, ["--apex-dir", str(APEX_DIR), "--validate", "--dry-run", "--json"])
        self.assertEqual(code, 0, err)
        payload = json.loads(out)
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["apex_name"], "com.haipro.runtime")
        self.assertEqual(payload["version"], 1)
        self.assertTrue(payload["supports_rebootless_update"])
        self.assertEqual(payload["plan"]["mode"], "dry-run")
        self.assertIn("--force-non-staged", payload["plan"]["install_command_template"])

    def test_missing_or_false_supports_rebootless_update_rejected(self) -> None:
        self._edit_manifest(lambda d: d.pop("supportsRebootlessUpdate", None))
        code, out, _ = _run_cli(APEX, ["--apex-dir", str(self.work_apex), "--validate", "--json"])
        self.assertEqual(code, 1)
        self.assertTrue(any("supportsRebootlessUpdate" in e for e in json.loads(out)["errors"]))

        self._edit_manifest(lambda d: d.update(supportsRebootlessUpdate=False))
        code, out, _ = _run_cli(APEX, ["--apex-dir", str(self.work_apex), "--validate", "--json"])
        self.assertEqual(code, 1)
        self.assertTrue(any("supportsRebootlessUpdate" in e for e in json.loads(out)["errors"]))

    def test_invalid_version_and_name_rejected(self) -> None:
        for bad_version in (0, -2, "1", True, None):
            self._edit_manifest(lambda d, v=bad_version: d.update(version=v))
            res = APEX.validate_apex_dir(self.work_apex)
            self.assertFalse(res.ok, f"version={bad_version!r} should fail")
            self.assertTrue(any("version" in e.lower() for e in res.errors))

        self._edit_manifest(lambda d: d.update(version=1))
        for bad_name in ("InvalidName", "singlelabel", "com.android.runtime", "com.google.runtime"):
            self._edit_manifest(lambda d, n=bad_name: d.update(name=n))
            res = APEX.validate_apex_dir(self.work_apex)
            self.assertFalse(res.ok, f"name={bad_name!r} should fail")

    def test_version_monotonic_increment_check(self) -> None:
        code, out, _ = _run_cli(
            APEX, ["--apex-dir", str(self.work_apex), "--validate", "--prev-version", "1", "--json"]
        )
        self.assertEqual(code, 1)
        self.assertTrue(any("strictly increase" in e for e in json.loads(out)["errors"]))

        self._edit_manifest(lambda d: d.update(version=2))
        code, out, err = _run_cli(
            APEX, ["--apex-dir", str(self.work_apex), "--validate", "--prev-version", "1", "--json"]
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(json.loads(out)["version"], 2)

        prev_manifest = pathlib.Path(self.tmp.name) / "prev.json"
        prev_manifest.write_text(json.dumps({"name": "com.haipro.runtime", "version": 2}), encoding="utf-8")
        code, _, _ = _run_cli(
            APEX, ["--apex-dir", str(self.work_apex), "--validate", "--prev-manifest", str(prev_manifest)]
        )
        self.assertEqual(code, 1)

    def test_invalid_native_libs_rejected(self) -> None:
        self._edit_manifest(lambda d: d.update(provideNativeLibs=["../libevil.so"]))
        res = APEX.validate_apex_dir(self.work_apex)
        self.assertFalse(res.ok)
        self.assertTrue(any("provideNativeLibs" in e for e in res.errors))

        self._edit_manifest(lambda d: d.update(provideNativeLibs=["libfoo.so", "libfoo.so"]))
        res = APEX.validate_apex_dir(self.work_apex)
        self.assertFalse(res.ok)
        self.assertTrue(any("Duplicate" in e for e in res.errors))

    def test_private_key_files_in_apex_dir_rejected(self) -> None:
        for fname in ("com.haipro.runtime.pem", "release.pk8"):
            key_file = self.work_apex / fname
            key_file.write_text("dummy-key-placeholder\n", encoding="utf-8")
            res = APEX.validate_apex_dir(self.work_apex)
            self.assertFalse(res.ok, f"{fname} should be rejected")
            self.assertTrue(any("private key file" in e.lower() for e in res.errors), res.errors)
            key_file.unlink()

    def test_classpath_fragment_conflicts_with_rebootless_update(self) -> None:
        bp_path = self.work_apex / "Android.bp"
        bp_path.write_text(
            bp_path.read_text(encoding="utf-8")
            + '\nsystemserverclasspath_fragment {\n    name: "bad-fragment",\n}\n',
            encoding="utf-8",
        )
        res = APEX.validate_apex_dir(self.work_apex)
        self.assertFalse(res.ok)
        self.assertTrue(any("systemserverclasspath_fragment" in e for e in res.errors))

    def test_selinux_redline_violations_blocked(self) -> None:
        bad_rules = [
            ("allow haipro_runtime bpfloader:process transition;", "bpfloader"),
            ("allow haipro_runtime self:bpf { map_create };", "eBPF"),
            ("allow haipro_runtime self:io_uring { sqpoll };", "io_uring"),
            ("allow haipro_runtime self:capability { ipc_lock };", "ipc_lock"),
            ("allow haipro_runtime self:process { execmem };", "execmem"),
            ("permissive haipro_runtime;", "permissive"),
            ("allow haipro_runtime system_file:file *;", "wildcard"),
        ]
        te_path = self.work_apex / "sepolicy" / "haipro_runtime.te"
        original = te_path.read_text(encoding="utf-8")
        for rule, expected_substr in bad_rules:
            te_path.write_text(original + "\n" + rule + "\n", encoding="utf-8")
            res = APEX.validate_apex_dir(self.work_apex)
            self.assertFalse(res.ok, f"Rule should be rejected: {rule}")
            self.assertTrue(
                any(expected_substr.lower() in e.lower() for e in res.errors),
                f"Expected {expected_substr!r} in {res.errors}",
            )


class OverlaySyncTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.product_out = pathlib.Path(self.tmp.name) / "product_out"
        (self.product_out / "system" / "priv-app" / "AgentOSAssistant").mkdir(parents=True)
        (self.product_out / "system" / "framework").mkdir(parents=True)
        (self.product_out / "system_ext" / "app" / "HaiproDaily").mkdir(parents=True)
        (self.product_out / "product" / "overlay").mkdir(parents=True)

        self._write("system/priv-app/AgentOSAssistant/AgentOSAssistant.apk", b"apk-v1")
        self._write("system/framework/services.jar", b"jar-v1")
        self._write("system_ext/app/HaiproDaily/HaiproDaily.apk", b"daily-v1")
        self._write("product/overlay/HaiproOverlay.apk", b"overlay-v1")

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _write(self, rel: str, content: bytes) -> pathlib.Path:
        p = self.product_out / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(content)
        return p

    def test_no_shell_true_in_sync_or_apex_scripts(self) -> None:
        for script_path in (OVERLAY_SYNC_PATH, APEX_BUILDER_PATH):
            tree = ast.parse(script_path.read_text(encoding="utf-8"), filename=str(script_path))
            for node in ast.walk(tree):
                if isinstance(node, ast.Call):
                    for kw in node.keywords:
                        if kw.arg == "shell" and isinstance(kw.value, ast.Constant):
                            self.assertNotEqual(kw.value.value, True, f"shell=True found in {script_path}")

    def test_initial_full_sync_then_incremental_only_pushes_modified(self) -> None:
        device = MockDevice()
        client = SYNC.AdbClient(serial="emulator-5554", runner=device.runner)

        # 1. First sync: all 4 files added; root -> wait-for-device -> remount; uses restorecon (never chcon)
        code, out, err = _run_cli(
            SYNC,
            ["--product-out", str(self.product_out), "--json"],
            client=client,
        )
        self.assertEqual(code, 0, err)
        report1 = json.loads(out)
        self.assertTrue(report1["executed"])
        self.assertEqual(report1["summary"], {"added": 4, "modified": 0, "deleted": 0, "unchanged": 0})
        self.assertEqual(report1["risk"]["restart_action"], "soft_restart")
        self.assertEqual(len(device.pushed), 4)
        idx_root = device.commands.index(["adb", "-s", "emulator-5554", "root"])
        idx_wait = device.commands.index(["adb", "-s", "emulator-5554", "wait-for-device"])
        idx_remount = device.commands.index(["adb", "-s", "emulator-5554", "remount"])
        self.assertLess(idx_root, idx_wait)
        self.assertLess(idx_wait, idx_remount)
        shell_cmds = [c[4] for c in device.commands if len(c) >= 5 and c[3] == "shell"]
        self.assertTrue(any(s.startswith("restorecon ") for s in shell_cmds))
        self.assertFalse(any(s.startswith("chcon ") for s in shell_cmds))
        self.assertNotIn("system_bin_file", OVERLAY_SYNC_PATH.read_text(encoding="utf-8"))

        # 2. Second sync with no changes: zero pushes, zero writes
        device.pushed.clear()
        device.write_commands.clear()
        code, out, err = _run_cli(
            SYNC,
            ["--product-out", str(self.product_out), "--json"],
            client=client,
        )
        self.assertEqual(code, 0, err)
        report2 = json.loads(out)
        self.assertFalse(report2["executed"])
        self.assertEqual(report2["summary"], {"added": 0, "modified": 0, "deleted": 0, "unchanged": 4})
        self.assertEqual(report2["risk"]["restart_action"], "none")
        self.assertEqual(device.write_commands, [])

        # 3. Modify only 1 pure app APK -> incremental push of ONLY that file + targeted_restart
        self._write("system_ext/app/HaiproDaily/HaiproDaily.apk", b"daily-v2-updated")
        device.pushed.clear()
        code, out, err = _run_cli(
            SYNC,
            ["--product-out", str(self.product_out), "--json"],
            client=client,
        )
        self.assertEqual(code, 0, err)
        report3 = json.loads(out)
        self.assertTrue(report3["executed"])
        self.assertEqual(report3["summary"], {"added": 0, "modified": 1, "deleted": 0, "unchanged": 3})
        self.assertEqual(report3["modified"], ["/system_ext/app/HaiproDaily/HaiproDaily.apk"])
        self.assertEqual(report3["risk"]["restart_action"], "targeted_restart")
        self.assertEqual(report3["risk"]["targeted_components"], ["HaiproDaily"])
        self.assertEqual(len(device.pushed), 1)
        self.assertEqual(device.pushed[0][1], "/system_ext/app/HaiproDaily/HaiproDaily.apk")

    def test_deleted_file_cleanup(self) -> None:
        device = MockDevice()
        client = SYNC.AdbClient(runner=device.runner)

        code, _, err = _run_cli(SYNC, ["--product-out", str(self.product_out)], client=client)
        self.assertEqual(code, 0, err)

        # Delete one file locally
        (self.product_out / "product/overlay/HaiproOverlay.apk").unlink()
        device.pushed.clear()
        device.deleted.clear()

        code, out, err = _run_cli(
            SYNC,
            ["--product-out", str(self.product_out), "--json"],
            client=client,
        )
        self.assertEqual(code, 0, err)
        report = json.loads(out)
        self.assertEqual(report["summary"], {"added": 0, "modified": 0, "deleted": 1, "unchanged": 3})
        self.assertEqual(report["deleted"], ["/product/overlay/HaiproOverlay.apk"])
        self.assertEqual(device.pushed, [])
        self.assertEqual(device.deleted, ["/product/overlay/HaiproOverlay.apk"])

    def test_high_risk_paths_blocked_without_allow_reboot(self) -> None:
        high_risk_samples = [
            "system/etc/selinux/plat_sepolicy.cil",
            "system/etc/init/haipro_runtime.rc",
            "system_ext/etc/selinux/system_ext_file_contexts",
            "system/apex/com.haipro.runtime.apex",
            "system/bin/linker64",
        ]
        for rel in high_risk_samples:
            tmp_out = pathlib.Path(self.tmp.name) / ("hr_" + pathlib.Path(rel).name)
            p = tmp_out / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(b"high-risk-payload")

            device = MockDevice()
            client = SYNC.AdbClient(runner=device.runner)
            code, out, _ = _run_cli(
                SYNC,
                ["--product-out", str(tmp_out), "--json"],
                client=client,
            )
            self.assertEqual(code, SYNC.EXIT_BLOCKED_HIGH_RISK, f"{rel} must be blocked")
            report = json.loads(out)
            self.assertFalse(report["ok"])
            self.assertTrue(report["risk"]["blocked"])
            self.assertEqual(report["risk"]["restart_action"], "reboot_required")
            # Zero ADB writes occurred
            self.assertEqual(device.write_commands, [], f"Blocked path {rel} must perform zero ADB writes")

            # Now permit with --allow-reboot
            code, out, err = _run_cli(
                SYNC,
                ["--product-out", str(tmp_out), "--allow-reboot", "--json"],
                client=client,
            )
            self.assertEqual(code, 0, err)
            report_ok = json.loads(out)
            self.assertTrue(report_ok["ok"])
            self.assertTrue(report_ok["executed"])
            self.assertIn(["adb", "reboot"], device.commands)

    def test_dry_run_has_zero_adb_writes(self) -> None:
        device = MockDevice()
        client = SYNC.AdbClient(dry_run=True, runner=device.runner)

        code, out, err = _run_cli(
            SYNC,
            ["--product-out", str(self.product_out), "--dry-run", "--json"],
            client=client,
        )
        self.assertEqual(code, 0, err)
        report = json.loads(out)
        self.assertTrue(report["dry_run"])
        self.assertFalse(report["executed"])
        self.assertEqual(report["summary"]["added"], 4)
        self.assertGreater(len(report["plan"]), 0)
        self.assertEqual(device.write_commands, [])
        self.assertEqual(device.pushed, [])

        # Direct write guard on AdbClient
        with self.assertRaises(SYNC.SyncError):
            client.remount()

    def test_status_and_reset_overlay_plan(self) -> None:
        device = MockDevice()
        client_live = SYNC.AdbClient(runner=device.runner)
        self.assertEqual(_run_cli(SYNC, ["--product-out", str(self.product_out)], client=client_live)[0], 0)

        # --status
        code, out, err = _run_cli(SYNC, ["--status", "--json"], client=client_live)
        self.assertEqual(code, 0, err)
        status = json.loads(out)
        self.assertEqual(status["tracked_files"], 4)
        self.assertEqual(len(status["overlay_mounts"]), 2)

        # --reset-overlay --dry-run (zero writes)
        device.write_commands.clear()
        client_dry = SYNC.AdbClient(dry_run=True, runner=device.runner)
        code, out, err = _run_cli(SYNC, ["--reset-overlay", "--dry-run", "--json"], client=client_dry)
        self.assertEqual(code, 0, err)
        reset_dry = json.loads(out)
        self.assertTrue(reset_dry["dry_run"])
        self.assertFalse(reset_dry["executed"])
        self.assertEqual(device.write_commands, [])
        self.assertIn(["adb", "enable-verity"], reset_dry["plan"])
        self.assertIn(["adb", "reboot"], reset_dry["plan"])

        # --reset-overlay live
        code, out, err = _run_cli(SYNC, ["--reset-overlay", "--json"], client=client_live)
        self.assertEqual(code, 0, err)
        reset_live = json.loads(out)
        self.assertTrue(reset_live["executed"])
        self.assertEqual(device.manifest_text, "")
        self.assertIn(["adb", "enable-verity"], device.commands)
        self.assertIn(["adb", "reboot"], device.commands)

    def test_special_filenames_spaces_chinese_and_metacharacters_safe(self) -> None:
        special_out = pathlib.Path(self.tmp.name) / "special_out"
        special_files = [
            "system/app/My App/My App v1.apk",
            "system/app/海豚助手/中文测试 空格.apk",
            "system/framework/-leading-dash;touch $(id).jar",
        ]
        for rel in special_files:
            p = special_out / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(b"payload")

        device = MockDevice()
        client = SYNC.AdbClient(runner=device.runner)
        code, out, err = _run_cli(
            SYNC,
            ["--product-out", str(special_out), "--json"],
            client=client,
        )
        self.assertEqual(code, 0, err)
        report = json.loads(out)
        self.assertEqual(report["summary"]["added"], 3)
        self.assertEqual(len(device.pushed), 3)

        # Every local path passed to adb push must be absolute (safe against leading '-')
        for local_src, _remote_dst in device.pushed:
            self.assertTrue(local_src.startswith("/"), f"Local push path must be absolute: {local_src}")

        # Every shell chmod/restorecon command must properly quote metacharacters
        shell_cmds = [c[2] for c in device.commands if len(c) >= 3 and c[1] == "shell"]
        dash_chmod = [s for s in shell_cmds if "leading-dash" in s and s.startswith("chmod ")]
        self.assertEqual(len(dash_chmod), 1)
        tokens = shlex.split(dash_chmod[0])
        self.assertEqual(tokens[0], "chmod")
        self.assertEqual(tokens[1], "0644")
        self.assertEqual(tokens[2], "/system/framework/-leading-dash;touch $(id).jar")

        dash_restorecon = [s for s in shell_cmds if "leading-dash" in s and s.startswith("restorecon ")]
        self.assertEqual(len(dash_restorecon), 1)
        r_tokens = shlex.split(dash_restorecon[0])
        self.assertEqual(r_tokens, ["restorecon", "/system/framework/-leading-dash;touch $(id).jar"])
        self.assertFalse(any(s.startswith("chcon ") for s in shell_cmds))

    def test_partial_partition_sync_preserves_other_partitions_and_never_deletes_them(self) -> None:
        device = MockDevice()
        client = SYNC.AdbClient(runner=device.runner)

        # Full sync of system, system_ext, product
        code, _, err = _run_cli(SYNC, ["--product-out", str(self.product_out)], client=client)
        self.assertEqual(code, 0, err)

        # Now modify a file in `system` and sync ONLY `--partitions system`
        self._write("system/framework/services.jar", b"jar-v2")
        device.pushed.clear()
        device.deleted.clear()
        code, out, err = _run_cli(
            SYNC,
            ["--product-out", str(self.product_out), "--partitions", "system", "--json"],
            client=client,
        )
        self.assertEqual(code, 0, err)
        report = json.loads(out)
        self.assertTrue(report["executed"])
        self.assertEqual(report["partitions"], ["system"])
        self.assertEqual(report["deleted"], [])
        self.assertEqual(device.deleted, [])
        self.assertEqual(report["modified"], ["/system/framework/services.jar"])

        # Persisted manifest must still retain untouched system_ext & product records
        persisted = json.loads(device.manifest_text)
        self.assertIn("/system_ext/app/HaiproDaily/HaiproDaily.apk", persisted["files"])
        self.assertIn("/product/overlay/HaiproOverlay.apk", persisted["files"])
        self.assertIn("/system/framework/services.jar", persisted["files"])

    def test_malicious_manifest_path_outside_partitions_rejected_with_zero_deletes(self) -> None:
        malicious_manifests = [
            {
                "schema_version": 1,
                "partitions": ["system"],
                "files": {
                    "/data/system/packages.xml": {
                        "partition": "system",
                        "rel_path": "packages.xml",
                        "sha256": "deadbeef",
                        "size": 10,
                        "mode": "0644",
                    }
                },
            },
            {
                "schema_version": 1,
                "partitions": ["data"],
                "files": {
                    "/data/system/packages.xml": {
                        "partition": "data",
                        "rel_path": "system/packages.xml",
                        "sha256": "deadbeef",
                        "size": 10,
                        "mode": "0644",
                    }
                },
            },
            {
                "schema_version": 1,
                "partitions": ["system"],
                "files": {
                    "/system/../data/system/packages.xml": {
                        "partition": "system",
                        "rel_path": "../data/system/packages.xml",
                        "sha256": "deadbeef",
                        "size": 10,
                        "mode": "0644",
                    }
                },
            },
        ]
        for bad in malicious_manifests:
            device = MockDevice()
            device.manifest_text = json.dumps(bad)
            client = SYNC.AdbClient(runner=device.runner)
            code, out, _ = _run_cli(
                SYNC,
                ["--product-out", str(self.product_out), "--json"],
                client=client,
            )
            self.assertEqual(code, SYNC.EXIT_ERROR)
            self.assertFalse(json.loads(out)["ok"])
            self.assertEqual(device.deleted, [])
            self.assertEqual(device.write_commands, [])

    def test_user_build_rejected_for_live_sync(self) -> None:
        device = MockDevice(build_type="user")
        client = SYNC.AdbClient(runner=device.runner)
        code, out, _ = _run_cli(
            SYNC,
            ["--product-out", str(self.product_out), "--json"],
            client=client,
        )
        self.assertEqual(code, SYNC.EXIT_ERROR)
        self.assertIn("userdebug", json.loads(out)["error"])
        self.assertEqual(device.write_commands, [])


if __name__ == "__main__":
    unittest.main()

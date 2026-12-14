# SPDX-License-Identifier: Apache-2.0
"""Only local responses. No adb transport, network connection or device access."""

from __future__ import annotations

import contextlib
import io
import json
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from liveos.cli import inventory  # noqa: E402

SERIAL = "fixture-2345678"
SECRET = "privateFingerPrint"
SAMPLE = {
    "binder_services": """Found 4 services:
0  activity: [android.app.IActivityManager]
1  package: [android.content.pm.IPackageManager]
2  private.app.secret: [private.app.Secret]
3  android.hardware.power.IPower/default: [android.hardware.power.IPower]""",
    "boot_classpath": ("/apex/com.android.art/javalib/core-oj.jar:/system/framework/framework.jar:"
                       "/data/user/0/private.app/secret.jar:/apex/private.vendor/javalib/hidden.jar"),
    "system_server_classpath": ("/system/framework/services.jar:/system_ext/framework/vendor-services.jar:"
                                "/system/framework/services.jar:/system/framework/com.private.app.jar"),
    "kernel_modules": "exynos_drm\nhid_generic\nexynos_drm\n",
    "active_apex": """<?xml version="1.0" encoding="utf-8"?>
      <apex-info-list>
        <!-- device-private diagnostic -->
        <apex-info moduleName="com.android.art" versionCode="9999999" isActive="true"
            modulePath="/data/apex/privateFingerPrint" />
        <apex-info moduleName="com.android.runtime" isActive="false" />
        <apex-info moduleName="com.private.app" isActive="true" />
        <apex-info moduleName="com.android.permission" isActive="true" />
      </apex-info-list>""",
    "hosts": """UID NAME
    0 /system/bin/init
    1000 system_server
    1013 audioserver
    2000 broker-mux
    10765 com.android.systemui
    1010759 org.agentos.agent
    1012222 com.private.app
    1000 app_process
    1000 system_server:child
    1000 org.agentos.assistant:worker""",
    "broker_init": "running",
    "broker_service": """service unrelated /data/local/privateFingerPrint
    user root
    seclabel u:r:su:s0
service taku_broker /system_ext/bin/taku-runtime-start broker
    user system
    seclabel u:r:taku_broker:s0
service other /private/secret
    user root""",
    "broker_launcher": """export CLASSPATH=/private/privateFingerPrint
exec /system/bin/app_process /system/bin other.app.Class
export CLASSPATH=/system_ext/framework/agentos-task-broker.jar
exec /system/bin/app_process /system/bin org.agentos.lab.TaskBroker""",
    "broker_jar": "a" * 64 + "  /system_ext/framework/agentos-task-broker.jar",
    "system_ext_mount": "/dev/privateFingerPrint /system_ext ext4 ro,noatime 0 0",
}


class FakeTransport:
    def __init__(self, **changes):
        self.calls = []
        self.results = {**SAMPLE, **changes}

    def __call__(self, cmd, **options):
        self.calls.append((cmd, options))
        self_key = next(k for k, value in inventory.PROBES.items() if value == cmd[-1])
        value = self.results[self_key]
        if isinstance(value, BaseException):
            raise value
        if isinstance(value, tuple):
            return subprocess.CompletedProcess(cmd, *value)
        return subprocess.CompletedProcess(cmd, 0, value, "")


class InventoryTest(unittest.TestCase):
    def test_exact_serial_and_fixed_reads_only(self):
        runner = FakeTransport()
        report = inventory.inspect_inventory(SERIAL, runner=runner)
        self.assertEqual(report["schema"], "haipro.live-inventory/1")
        self.assertFalse(report["accepted"])
        self.assertFalse(report["hot"])
        self.assertIn("DEVICE_CUTOVER_UNVERIFIED", report["blockers"])
        self.assertEqual(len(runner.calls), 11)
        for cmd, opts in runner.calls:
            self.assertEqual(cmd[:4], ["adb", "-s", SERIAL, "shell"])
            self.assertEqual(len(cmd), 5)
            self.assertFalse(opts.get("shell", False))
            self.assertTrue(0 < opts["timeout"] <= 15)
            self.assertNotIn(SERIAL, cmd[-1])
            self.assertNotRegex(cmd[-1], r"(?:^|\s)(su|root|connect|push|pull|reboot|remount|dumpsys|am|pm|setprop|start|stop)\b")
        self.assertEqual(set(cmd[-1] for cmd, _ in runner.calls), {
            "service list", "printenv BOOTCLASSPATH", "printenv SYSTEMSERVERCLASSPATH",
            "cut -d ' ' -f1 /proc/modules", "cat /apex/apex-info-list.xml",
            "getprop init.svc.taku_broker", inventory.PROBES["hosts"],
            inventory.PROBES["broker_service"], inventory.PROBES["broker_launcher"],
            "sha256sum /system_ext/framework/agentos-task-broker.jar", inventory.PROBES["system_ext_mount"],
        })
        self.assertTrue(inventory.PROBES["hosts"].startswith("ps -A -o UID,NAME | grep -E "))
        self.assertTrue(inventory.PROBES["broker_service"].endswith("/system_ext/etc/init/*taku*runtime*.rc"))
        self.assertTrue(inventory.PROBES["broker_launcher"].endswith("/system_ext/bin/taku-runtime-start"))
        self.assertTrue(inventory.PROBES["system_ext_mount"].endswith("/proc/mounts"))

    def test_no_implicit_serial_or_argument_interpolation(self):
        runner = FakeTransport()
        for bad in ("", " ", "-s", "a;echo", "a\nb", "a/b", "a --help", None):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                inventory.inspect_inventory(bad, runner=runner)
        with patch.dict("os.environ", ANDROID_SERIAL=SERIAL, HAIPRO_SERIAL=SERIAL), \
                contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as exc:
            inventory.main(["--json"], runner=runner)
        self.assertEqual(exc.exception.code, 2)
        self.assertEqual(runner.calls, [])

    def test_bad_cli_arguments_never_echo_device_identifiers(self):
        runner = FakeTransport()
        for argv in (["--serial", SERIAL, "--serial", SECRET], ["--serial", SERIAL, SECRET],
                     ["--serial", SERIAL + ";x"], ["--serial", SERIAL, "--json=" + SECRET]):
            with self.subTest(size=len(argv)), contextlib.redirect_stderr(io.StringIO()) as err, \
                    self.assertRaises(SystemExit) as exc:
                inventory.main(argv, runner=runner)
            self.assertEqual(exc.exception.code, 2)
            self.assertNotIn(SERIAL, err.getvalue())
            self.assertNotIn(SECRET, err.getvalue())
        self.assertEqual(runner.calls, [])

    def test_only_system_metadata_is_retained(self):
        groups = inventory.inspect_inventory(SERIAL, runner=FakeTransport())["inventory"]
        self.assertEqual(set(groups["binder_services"]["items"]),
                         {"activity", "package", "android.hardware.power.IPower/default"})
        self.assertTrue(groups["binder_services"]["filtered"])
        self.assertEqual(groups["active_apex"]["items"], ["com.android.art", "com.android.permission"])
        self.assertEqual(groups["kernel_modules"]["items"], ["exynos_drm", "hid_generic"])
        self.assertEqual(groups["boot_classpath"]["items"],
                         ["/apex/com.android.art/javalib/core-oj.jar", "/system/framework/framework.jar"])
        self.assertEqual(groups["system_server_classpath"]["items"], [
            "/system/framework/services.jar", "/system_ext/framework/vendor-services.jar",
            "/system/framework/services.jar"])
        self.assertEqual(groups["broker_init"]["state"], "running")
        hosts = groups["hosts"]["items"]
        self.assertEqual(hosts["broker"]["status"], "unknown")
        self.assertEqual(hosts["assistant"]["status"], "unknown")
        self.assertNotIn("present", hosts["assistant"])
        for host, expected in (("init", "root"), ("system_server", "system"), ("audioserver", "system_service"),
                               ("broker-mux", "shell"), ("agent", "application_range"), ("systemui", "application_range")):
            self.assertTrue(hosts[host]["present"])
            self.assertEqual(hosts[host]["uid_level"], expected)

    def test_no_raw_output_even_for_denied_disconnected_or_timed_out_probes(self):
        for args in (["--json"], []):
            runner = FakeTransport(
                kernel_modules=(1, "", "Permission denied " + SERIAL),
                broker_init=OSError(SECRET),
                system_server_classpath=subprocess.TimeoutExpired(["adb", SERIAL], 1, output=SECRET),
            )
            with contextlib.redirect_stdout(io.StringIO()) as out, contextlib.redirect_stderr(io.StringIO()) as err:
                self.assertEqual(inventory.main(["--serial", SERIAL, *args], runner=runner), 0)
            output = out.getvalue() + err.getvalue()
            for private in (SECRET, SERIAL, "private.app", "private.vendor", "/data/user/", "10765",
                            "1010759", "9999999", "IActivityManager", "org.agentos.agent"):
                self.assertNotIn(private, output)
            if args:
                result = json.loads(output)
                self.assertEqual(result["status"], "partial")
                for name, reason in (("kernel_modules", "PERMISSION_DENIED"), ("broker_init", "ADB_UNAVAILABLE"),
                                     ("system_server_classpath", "TIMEOUT")):
                    self.assertEqual(result["inventory"][name], {"status": "unknown", "reason": reason})
                    self.assertNotIn(name, result["evidence"])
                    self.assertIn(name, result["attempted"])

    def test_empty_or_unrecognized_is_never_a_successful_empty_inventory(self):
        fixtures = [
            {k: "" for k in SAMPLE},
            {k: (1, "", "offline " + SERIAL) for k in SAMPLE},
            dict(binder_services="Found 2 services:\n0 activity: []", hosts="UID NAME\n11222 com.private.app",
                 kernel_modules="denied 0x555555", boot_classpath="/data/app/com.private.app/foo.jar",
                 system_server_classpath="unparseable", broker_init="unexpected",
                 active_apex="<apex-info-list><apex-info isActive='true'/></apex-info-list>",
                 broker_service="", broker_launcher="", broker_jar="", system_ext_mount=""),
        ]
        for fixture in fixtures:
            with self.subTest(keys=list(fixture)), contextlib.redirect_stdout(io.StringIO()) as buf:
                self.assertEqual(inventory.main(["--serial", SERIAL, "--json"], runner=FakeTransport(**fixture)), 1)
                result = json.loads(buf.getvalue())
                self.assertEqual(result["status"], "unknown")
                self.assertEqual(result["evidence"], [])
                for group in result["inventory"].values():
                    self.assertEqual(group["status"], "unknown")
                    self.assertNotIn("items", group)

    def test_broker_evidence_matches_project_and_discloses_only_known_fields(self):
        report = inventory.inspect_inventory(SERIAL, runner=FakeTransport())
        groups = report["inventory"]
        service = groups["broker_service"]
        self.assertEqual(service["project_match"], "match")
        self.assertEqual((service["user"], service["seclabel"]), ("system", "u:r:taku_broker:s0"))
        self.assertEqual(groups["broker_launcher"]["project_match"], "match")
        self.assertEqual(groups["broker_launcher"]["main"], "org.agentos.lab.TaskBroker")
        self.assertEqual(groups["broker_jar"]["sha256"], "a" * 64)
        self.assertEqual(groups["system_ext_mount"]["mode"], "ro")
        self.assertNotIn(SECRET, json.dumps(report))

    def test_root_service_and_rw_mount_are_distinct_from_the_source_identity(self):
        service = SAMPLE["broker_service"].replace("user system", "user root").replace("taku_broker:s0", "su:s0")
        report = inventory.inspect_inventory(SERIAL, runner=FakeTransport(
            broker_service=service, system_ext_mount="overlay /system_ext overlay rw,lowerdir=/secret 0 0"))
        group = report["inventory"]["broker_service"]
        self.assertEqual((group["user"], group["seclabel"]), ("root", "u:r:su:s0"))
        self.assertEqual(group["project_match"], "mismatch")
        self.assertEqual(group["project_differences"], ["seclabel", "user"])
        self.assertIn("BROKER_SERVICE_PROJECT_MISMATCH", report["blockers"])
        self.assertEqual(report["inventory"]["system_ext_mount"]["mode"], "rw")
        self.assertEqual(report["inventory"]["system_ext_mount"]["write_access"], "unknown")
        self.assertNotIn("lowerdir", json.dumps(report))
        self.assertFalse(report["accepted"])

    def test_missing_broker_inputs_and_permission_errors_are_independent(self):
        report = inventory.inspect_inventory(SERIAL, runner=FakeTransport(
            broker_service=(1, "", "permission denied " + SECRET),
            broker_launcher="export CLASSPATH=/private/privateFingerPrint\n"
                            "exec /system/bin/app_process /system/bin org.agentos.lab.TaskBroker",
            system_ext_mount="/dev/block/foo /system_ext_alt ext4 rw 0 0"))
        groups = report["inventory"]
        self.assertEqual(groups["broker_service"]["reason"], "PERMISSION_DENIED")
        self.assertEqual(groups["broker_launcher"]["project_match"], "unknown")
        self.assertEqual(groups["system_ext_mount"]["status"], "unknown")
        self.assertEqual(groups["broker_jar"]["status"], "observed")
        self.assertNotIn(SECRET, json.dumps(report))

    def test_ambiguous_or_unrecognized_details_do_not_pass(self):
        service = SAMPLE["broker_service"]
        for raw in (service + "\n" + service, "service taku_broker /private/" + SECRET,
                    service.replace("user system", "user " + SECRET)):
            self.assertEqual(inventory._broker_service(raw)["status"], "unknown")
            self.assertNotIn(SECRET, json.dumps(inventory._broker_service(raw)))
        self.assertEqual(inventory._jar("f" * 64 + "  /private/jar")["status"], "unknown")

    def test_stacked_mounts_report_only_unanimous_flags_never_write_access(self):
        base = SAMPLE["system_ext_mount"]
        overlay = "overlay /system_ext overlay ro,lowerdir=/private/secret 0 0"
        for rows in ((base, overlay), (overlay, base)):
            result = inventory._mount("\n".join(rows))
            self.assertEqual(result["status"], "observed")
            self.assertEqual(result["mode"], "ro")
            self.assertEqual(result["count"], 2)
            self.assertEqual(sorted(result["types"]), ["ext4", "overlay"])
            self.assertEqual(result["write_access"], "unknown")
            self.assertNotIn("private", json.dumps(result))
        both_rw = inventory._mount((base + "\n" + overlay).replace(" ro,", " rw,"))
        self.assertEqual((both_rw["mode"], both_rw["write_access"]), ("rw", "unknown"))
        mixed = inventory._mount(base + "\n" + overlay.replace(" ro,", " rw,"))
        self.assertEqual(mixed["status"], "unknown")
        self.assertEqual(mixed["reason"], "MIXED_MOUNT_MODES")
        self.assertEqual(mixed["write_access"], "unknown")
        for partial in ("dev /system_ext ext4", "dev /system_ext ext4 rw,ro 0 0", "dev /system_ext ext4 sync 0 0"):
            self.assertEqual(inventory._mount(base + "\n" + partial)["status"], "unknown")
        other = inventory._mount("private /system_ext privateFingerPrint ro 0 0")
        self.assertEqual(other["types"], ["unknown"])
        self.assertNotIn(SECRET, json.dumps(other))

    def test_known_identity_drift_remains_visible_with_unrecognized_entry(self):
        raw = "service taku_broker /private/secret\n user root\n seclabel u:r:su:s0"
        result = inventory.inspect_inventory(SERIAL, runner=FakeTransport(broker_service=raw))
        service = result["inventory"]["broker_service"]
        self.assertEqual(service["status"], "unknown")
        self.assertEqual(service["project_match"], "mismatch")
        self.assertEqual(service["project_differences"], ["seclabel", "user"])
        self.assertNotIn("/private/secret", json.dumps(result))

    def test_help_and_router_discovery_do_not_start_adb(self):
        sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ota"))
        try:
            import haipro_hot
        finally:
            sys.path.pop(0)
        with patch.object(subprocess, "run", side_effect=AssertionError("unexpected external call")), \
                contextlib.redirect_stdout(io.StringIO()) as output:
            code = haipro_hot.run_live(["inventory", "--help"])
        self.assertEqual(code, 0)
        self.assertIn("--serial", output.getvalue())

    def test_unknown_uid_and_conflicting_hosts_do_not_assert_process_identity(self):
        runner = FakeTransport(hosts="1000 system_server\n2000 system_server\nnot-a-uid zygote64")
        hosts = inventory.inspect_inventory(SERIAL, runner=runner)["inventory"]["hosts"]["items"]
        self.assertEqual(hosts["system_server"]["uid_level"], "unknown")
        self.assertEqual(hosts["zygote64"]["uid_level"], "unknown")

    def test_malformed_or_oversized_responses_never_leak_raw_metadata(self):
        for value in ("<apex-info-list>", "<!DOCTYPE root><apex-info-list/>", "x" * (inventory.LIMIT + 1)):
            runner = FakeTransport(active_apex=value, kernel_modules=SERIAL, boot_classpath=f"/system/framework/{SERIAL}.jar")
            result = inventory.inspect_inventory(SERIAL, runner=runner)
            self.assertNotIn(SERIAL, json.dumps(result))
            for name in ("active_apex", "kernel_modules", "boot_classpath"):
                self.assertEqual(result["inventory"][name]["status"], "unknown")


if __name__ == "__main__":
    unittest.main()

# SPDX-License-Identifier: Apache-2.0
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "hotpush-wifi.sh"
MOCK = """#!/usr/bin/env python3
import json
import os
import sys

args = sys.argv[1:]
stdin = sys.stdin.read() if len(args) > 3 and args[3].startswith("sh -s ") else ""
with open(os.environ["ADB_TRACE_FILE"], "a") as trace:
    trace.write(json.dumps([args, stdin]) + "\\n")
outputs = {
    ("devices",): os.environ["MOCK_DEVICES"],
    ("mdns", "services"): os.environ["MOCK_MDNS"],
    ("get-state",): "device",
    ("shell", "getprop", "ro.build.type"): os.environ["MOCK_BUILD"],
    ("shell", "id", "-u"): "0",
    ("remount",): os.environ["MOCK_REMOUNT"],
    ("shell", "getprop", "init.svc.taku_broker"): "running",
    ("shell", "ps", "-A", "-o", "ARGS"): "app_process /system/bin org.agentos.lab.TaskBroker",
    ("shell", "settings", "--user", "current", "get", "secure", "default_input_method"): "org.test/.Ime",
    ("shell", "ime", "list", "--user", "current", "-s"): "org.test/.Ime",
}
command = tuple(args[2:] if args[0] == "-s" else args)
if args[0] == "-s" and args[1] == os.environ.get("MOCK_STALE_SERIAL") and command in {("shell", "id", "-u"), ("root",)}:
    sys.exit(1)
if len(command) == 2 and command[0] == "shell":
    if command[1].startswith("date "):
        print("01-01 00:00:00.000")
    if command[1].startswith("p=$(getprop init.svc_debug_pid.taku_broker)"):
        print(os.environ.get("MOCK_BROKER_CMDLINE", "/system/bin/app_process /system/bin org.agentos.lab.TaskBroker "))
    if command[1].startswith("logcat "):
        print(os.environ["MOCK_LOGCAT"])
print(outputs.get(command, ""))
"""


class HotpushWifiTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)
        self.trace = self.directory / "trace.jsonl"
        adb = self.directory / "adb"
        adb.write_text(MOCK)
        adb.chmod(0o755)
        self.env = dict(
            os.environ,
            ADB=str(adb),
            ADB_TRACE_FILE=str(self.trace),
            MOCK_DEVICES="List of devices attached\nusb-test\tdevice",
            MOCK_MDNS="",
            MOCK_BUILD="userdebug",
            MOCK_REMOUNT="Remounted /system_ext as RW\nRemount succeeded",  # current platform-tools wording
            MOCK_LOGCAT="",
        )
        self.broker = self.artifact("Broker candidate.jar")
        self.assistant = self.artifact("Assistant.apk")
        self.agent = self.artifact("Agent.apk")

    def artifact(self, filename):
        path = self.directory / filename
        path.write_bytes(b"mock artifact")
        return str(path)

    def invoke(self, *args, success=True):
        result = subprocess.run(
            [str(SCRIPT), *args], env=self.env, capture_output=True, text=True, timeout=20
        )
        self.assertEqual(result.returncode == 0, success, result.stdout + result.stderr)
        calls = [json.loads(line) for line in self.trace.read_text().splitlines()]
        return result, calls

    def test_usb_reuse(self):
        _, calls = self.invoke("--assistant-apk", self.assistant, "--skip-smoke")
        self.assertEqual([args for args, _ in calls], [
            ["devices"],
            ["-s", "usb-test", "get-state"],
            ["-s", "usb-test", "shell", "getprop", "ro.build.type"],
            ["-s", "usb-test", "install", "-r", self.assistant],
        ])

    def test_broker_accepts_legacy_lowercase_remount(self):
        self.env.update(MOCK_REMOUNT="remount succeeded")
        result, _ = self.invoke("--broker", self.broker, "--skip-smoke")
        self.assertIn("Hot push completed.", result.stdout)

    def test_mdns_connect_ignores_pairing_service(self):
        self.env.update(
            MOCK_DEVICES="List of devices attached\nusb-test\toffline",
            MOCK_MDNS="pair\t_adb-tls-pairing._tcp\t192.0.2.10:1234\n"
                      "connect\t_adb-tls-connect._tcp\t192.0.2.10:4321",
        )
        _, calls = self.invoke("--agent-apk", self.agent, "--skip-smoke")
        self.assertEqual(calls[1][0], ["mdns", "services"])
        self.assertEqual(calls[2][0], ["connect", "192.0.2.10:4321"])
        self.assertEqual(calls[-1][0], [
            "-s", "192.0.2.10:4321", "install", "-r", self.agent
        ])

    def test_explicit_endpoint_overrides_usb(self):
        _, calls = self.invoke(
            "--target", "192.0.2.10:5555", "--agent-apk", self.agent, "--skip-smoke"
        )
        self.assertEqual(calls[1][0], ["connect", "192.0.2.10:5555"])
        self.assertEqual(calls[2][0], ["-s", "192.0.2.10:5555", "get-state"])

    def test_root_follows_moved_tls_port(self):
        self.env.update(
            MOCK_DEVICES="List of devices attached\n192.0.2.10:4321\tdevice",
            MOCK_MDNS="other\t_adb-tls-connect._tcp\t192.0.2.11:1111\n"
                      "phone\t_adb-tls-connect._tcp\t192.0.2.10:5678",
            MOCK_STALE_SERIAL="192.0.2.10:4321",
        )
        result, calls = self.invoke(
            "--target", "192.0.2.10:4321", "--broker", self.broker, "--skip-smoke"
        )
        self.assertIn("192.0.2.10:4321 -> 192.0.2.10:5678", result.stdout)
        commands = [args for args, _ in calls]
        self.assertIn(["disconnect", "192.0.2.10:4321"], commands)
        self.assertIn(["connect", "192.0.2.10:5678"], commands)
        self.assertEqual(commands[-1][:2], ["-s", "192.0.2.10:5678"])
        self.assertIn(["-s", "192.0.2.10:5678", "remount"], commands)

    def test_dry_run_only_discovers(self):
        self.env.update(
            MOCK_DEVICES="List of devices attached",
            MOCK_MDNS="connect\t_adb-tls-connect._tcp\t192.0.2.10:4321",
        )
        result, calls = self.invoke("--broker", self.broker, "--dry-run")
        self.assertIn("Would connect to 192.0.2.10:4321", result.stdout)
        self.assertIn("atomically replace", result.stdout)
        self.assertEqual([args for args, _ in calls], [["devices"], ["mdns", "services"]])

    def test_rejects_non_userdebug(self):
        self.env["MOCK_BUILD"] = "user"
        result, calls = self.invoke("--broker", self.broker, success=False)
        self.assertIn("requires ro.build.type=userdebug", result.stderr)
        self.assertEqual(calls[-1][0], ["-s", "usb-test", "shell", "getprop", "ro.build.type"])
        self.assertEqual(len(calls), 3)

    def test_remount_requiring_reboot_stops_before_staging(self):
        self.env["MOCK_REMOUNT"] = "Please reboot"
        _, calls = self.invoke("--broker", self.broker, "--skip-smoke", success=False)
        self.assertEqual(calls[-1][0], ["-s", "usb-test", "remount"])

    def test_broker_backup_replace_and_install_order(self):
        result, calls = self.invoke(
            "--broker", self.broker, "--assistant-apk", self.assistant, "--agent-apk", self.agent
        )
        self.assertIn("Smoke checks passed", result.stdout)
        operations = [args[2:] for args, _ in calls[1:]]
        backup, replace = [(index, body) for index, (_, body) in enumerate(calls[1:]) if body]
        backup_index, backup_body = backup
        replace_index, replace_body = replace
        self.assertLess(operations.index(["root"]), operations.index(["remount"]))
        self.assertLess(operations.index(["remount"]), backup_index)
        self.assertIn("/data/local/tmp/haipro-backup", backup_body)
        self.assertIn('cp -p "$live"', backup_body)
        self.assertIn("permissions.txt", backup_body)
        self.assertIn("selinux.txt", backup_body)
        self.assertEqual(operations[backup_index + 1], [
            "push", self.broker, "/system_ext/framework/.haipro-hotpush/broker.jar"
        ])
        self.assertEqual(replace_index, backup_index + 2)
        expected = ["chown 0:0", "chmod 0644", 'chcon "$context"', "mv -f", "ctl.restart taku_broker"]
        positions = [replace_body.index(command) for command in expected]
        self.assertEqual(positions, sorted(positions))
        self.assertLess(replace_index, operations.index(["install", "-r", self.assistant]))
        self.assertLess(
            operations.index(["install", "-r", self.assistant]),
            operations.index(["install", "-r", self.agent]),
        )

    def test_smoke_detects_crashes(self):
        self.env["MOCK_LOGCAT"] = "java.lang.NoClassDefFoundError"
        result, _ = self.invoke("--assistant-apk", self.assistant, success=False)
        self.assertIn("Smoke check failed", result.stderr)

    def test_smoke_detects_haipro_fatal(self):
        self.env["MOCK_LOGCAT"] = ("E AndroidRuntime: FATAL EXCEPTION: main\n"
                                   "E AndroidRuntime: Process: org.agentos.agent, PID: 42")
        result, _ = self.invoke("--agent-apk", self.agent, success=False)
        self.assertIn("org.agentos.agent", result.stderr)

    def test_smoke_ignores_unrelated_app_crash(self):
        self.env["MOCK_LOGCAT"] = ("E AndroidRuntime: FATAL EXCEPTION: GoogleApiHandler\n"
                                   "E AndroidRuntime: Process: com.google.android.mosey, PID: 7")
        result, _ = self.invoke("--agent-apk", self.agent)
        self.assertIn("Smoke checks passed.", result.stdout)

    def test_smoke_requires_broker_process(self):
        self.env["MOCK_BROKER_CMDLINE"] = "/system/bin/app_process /system/bin org.agentos.lab.ResolverBridge "
        result, _ = self.invoke("--agent-apk", self.agent, success=False)
        self.assertIn("Broker is not running", result.stderr)

    def test_pair_passes_only_endpoint(self):
        _, calls = self.invoke("--pair", "192.0.2.10:1234")
        self.assertEqual(calls, [[["pair", "192.0.2.10:1234"], ""]])


if __name__ == "__main__":
    unittest.main()

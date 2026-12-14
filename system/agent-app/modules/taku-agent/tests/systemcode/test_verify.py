# SPDX-License-Identifier: Apache-2.0
"""Host-only guard tests. No emulator, adb or installed application needed."""
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import verify


class Guards(unittest.TestCase):
    def test_serial_and_disposable_required_before_any_process(self):
        with patch.object(verify.subprocess, "run") as command:
            for serial, disposable in (("012345ABC", True), ("127.0.0.1:5555", True),
                                       ("emulator-5692", False), ("", True)):
                with self.assertRaises(verify.Failure):
                    verify.Device(serial, "Test", disposable, 2000)
            command.assert_not_called()

    def test_wrong_name_stops_before_shell(self):
        with patch.object(verify.Device, "adb", return_value="Other\nOK\n") as adb:
            with self.assertRaises(verify.Failure):
                verify.Device("emulator-5692", "Test", True, 0)
            adb.assert_called_once_with("emu", "avd", "name")

    def test_guards_survive_optimized_python_and_precede_every_shell_command(self):
        with patch.object(verify.Device, "adb", return_value="Test\nOK\n") as adb:
            device = verify.Device("emulator-5692", "Test", True, 2000)
            device.shell("echo work")
            script = adb.call_args.args[-1]
            self.assertIn("ro.kernel.qemu", script)
            self.assertIn("ranchu", script)
            self.assertIn("getenforce", script)
            self.assertIn("am get-current-user", script)
            self.assertIn("id -u", script)
            self.assertLess(script.index("exit 81"), script.index("echo work"))

    def test_stale_target_and_pid_do_not_pass(self):
        trial = verify.Trial.__new__(verify.Trial)
        trial.pid, trial.target = 123, verify.DATA
        for target, pid in ((verify.NOTIFICATIONS, 123), (verify.DATA, 456)):
            reply = json.dumps({"ok": True, "result": {"revision": "builtin", "target": target, "process": pid}})
            trial.device = SimpleNamespace(shell=lambda _: "result=" + reply)
            with self.assertRaises(verify.Failure):
                trial.call("read")

    def test_listener_restored_after_failure_even_when_cleanup_fails(self):
        for original in (True, False):
            grants = []
            trial = SimpleNamespace(device=SimpleNamespace(shell=lambda _: ""), report={},
                                    cleanup=lambda: verify.require(False, "cleanup stopped"))
            with patch.object(verify, "granted", return_value=original), \
                    patch.object(verify, "permission", side_effect=lambda _, on: grants.append(on)):
                with self.assertRaisesRegex(verify.Failure, "cleanup stopped"):
                    with verify.listener(trial):
                        raise ValueError("injected")
            self.assertEqual([True, original], grants)
            self.assertTrue(trial.report["grantRestored"])

    def test_cleanup_never_resets_foreign_revision(self):
        trial = verify.Trial.__new__(verify.Trial)
        trial.sources = {"ours"}
        with patch.object(trial, "call", return_value={"active": True, "source": "foreign"}) as call:
            with self.assertRaises(verify.Failure):
                trial.cleanup()
            call.assert_called_once_with("read")


class LocalShell:
    """Exercise the real POSIX staging and cleanup fragments in a temporary folder.

    Stand in for Android's metadata commands and the package manager. Never perform
    chown, SELinux changes or actions outside this directory.
    """
    def __init__(self, directory):
        self.directory = directory
        self.commands = []

    def shell(self, command, data=b""):
        if command.startswith("pm list packages"):
            return f"package:{verify.APP} uid:12345\n"
        if f"cd -P {self.directory}\n" not in command:
            raise AssertionError("unexpected shell fragment")
        self.commands.append(command)
        script = """
stat() {
    case "$2" in
        %u) echo 12345 ;;
        %s) wc -c < "$3" ;;
        *) exit 98 ;;
    esac
}
chown() { :; }
restorecon() { :; }
sha256sum() { python3 -c 'import hashlib,sys;print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$1"; }
""" + command
        result = subprocess.run(["/bin/sh", "-c", script], cwd=self.directory, input=data, capture_output=True)
        if result.returncode:
            raise verify.Failure("local fragment failed " + str(result.returncode))
        return result.stdout.decode()


class FileSafety(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory = Path(tmp.name).resolve()
        patcher = patch.object(verify, "DIRECTORY", str(self.directory))
        patcher.start()
        self.addCleanup(patcher.stop)
        self.device = LocalShell(self.directory)
        self.local = self.directory / "local.json"
        self.bus = self.directory / "bus.json"
        self.trial = SimpleNamespace(nonce="a" * 32, device=self.device)
        self.entry = {"value": "PRIVATE-$HOME-'$(echo x)", "at": 721, "ttlMs": 0}
        self.local.write_bytes(verify.encode(dict(schema=verify.SCHEMA, topics={"live.topic": self.entry})))
        self.digest = hashlib.sha256(self.local.read_bytes()).hexdigest()

    def fixture(self):
        return verify.BrokerFixture(self.trial, "live.topic")

    def test_existing_bus_or_symlink_is_never_adopted(self):
        self.bus.write_text("existing")
        with self.assertRaises(verify.Failure):
            self.fixture()
        self.assertEqual("existing", self.bus.read_text())
        self.bus.unlink()
        self.bus.symlink_to("missing-file")
        with self.assertRaises(verify.Failure):
            self.fixture()
        self.assertTrue(self.bus.is_symlink())

    def test_app_source_symlinks_are_not_followed(self):
        self.local.rename(self.directory / "elsewhere")
        self.local.symlink_to("elsewhere")
        with self.assertRaises(verify.Failure):
            self.fixture()

    def test_changed_app_source_and_foreign_replacement_fail_closed(self):
        fixture = self.fixture()
        fixture.send({"live.topic": self.entry})
        self.local.write_text("newer app data")
        with self.assertRaises(verify.Failure):
            fixture.unchanged()
        self.bus.write_text("unrelated producer")
        with self.assertRaises(verify.Failure):
            fixture.send({})
        with self.assertRaises(verify.Failure):
            fixture.remove_owned()
        self.assertEqual("unrelated producer", self.bus.read_text())
        self.assertEqual("newer app data", self.local.read_text())

    def test_staging_replaces_only_own_files_and_never_puts_values_in_argv(self):
        fixture = self.fixture()
        fixture.send({"live.topic": self.entry})
        self.assertEqual(self.entry, json.loads(self.bus.read_bytes())["topics"]["live.topic"])
        fixture.send({})
        self.assertEqual(2, json.loads(self.bus.read_bytes())["seq"])
        fixture.remove_owned()
        self.assertEqual([self.local], list(self.directory.iterdir()))
        self.assertEqual(self.digest, hashlib.sha256(self.local.read_bytes()).hexdigest())
        self.assertNotIn("PRIVATE", str(self.device.commands))


if __name__ == "__main__":
    unittest.main()

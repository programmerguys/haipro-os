# SPDX-License-Identifier: Apache-2.0
"""Local invariant checks. No emulator, application or external transport is started."""
import itertools
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import verify_live_window as window


def element(index, name, y, package=window.APP, label=None):
    description = label or name
    return (f'<node package="{package}" resource-id="bot-proj_{index}" text="" '
            f'content-desc="{description}, 12:10" bounds="[40,{y}][980,{y+64}]" clickable="true"/>')


def tree(xml):
    return window.hierarchy('UI dump\n<hierarchy>' + xml + '</hierarchy>\nOK')


class WindowTest(unittest.TestCase):
    def setUp(self):
        self.projects = {"proj_" + str(i): (name, f"id{i}") for i, name in enumerate(window.NAMES)}
        self.ids = {"bot-" + key: row[0] for key, row in self.projects.items()}

    def test_reject_real_or_ambiguous_targets_before_any_shell(self):
        with patch.object(window.service.subprocess, "run") as run:
            for serial, name, disposable in [("real-device", "test", True), ("emulator-5566", "a/b", True),
                                              ("emulator-5555", "test", False), ("emulator-000", "test", True)]:
                with self.assertRaises(window.service.Failure):
                    window.service.Device(serial, name, disposable, 0)
            run.assert_not_called()

    def test_button_uses_actual_bounds_and_owner(self):
        label = '<node package="{}" content-desc="Open menu" bounds="[100,42][200,112]" clickable="true"/>'
        self.assertEqual(window.button(tree(label.format(window.APP))), (150, 77))
        self.assertIsNone(window.button(tree(label.format("other.app"))))
        self.assertIsNone(window.button(tree(label.format(window.APP).replace("true", "false"))))

    def test_visible_order_uses_row_positions_not_xml_sequence(self):
        nodes = [element(i, name, (3-i)*70) for i, name in enumerate(window.NAMES)]
        order, _ = window.read_rows(tree("".join(nodes)), self.ids)
        self.assertEqual(order, list(reversed(window.NAMES)))
        other = element(0, window.PIN, 36, "other.app")
        self.assertEqual(window.read_rows(tree(other), self.ids), ([], {}))

    def test_ambiguous_and_misbound_rows_rejected(self):
        with self.assertRaises(window.service.Failure):
            window.read_rows(tree(element(0, window.PIN, 0) + element(0, window.PIN, 80)), self.ids)
        with self.assertRaises(window.service.Failure):
            window.read_rows(tree(element(1, window.PIN, 0)), self.ids)

    def test_every_tie_break_has_two_distinct_visible_permutations(self):
        for ids in itertools.permutations(["main", "id0", "id1", "id2", "id3"]):
            for rest in itertools.permutations(window.NAMES[1:]):
                baseline = [window.PIN, *rest]
                a, b = window.programs(ids, self.projects, baseline)
                self.assertEqual(len({tuple(baseline), tuple(a[2]), tuple(b[2])}), 3)
                for _, ranks, rows in (a, b):
                    self.assertEqual(sorted(ranks), list(range(5)))
                    self.assertEqual(sorted(rows), sorted(window.NAMES))
                    self.assertEqual(rows[0], window.PIN)
                    ranked = [ids[i] for i in ranks if ids[i] not in ("id0", "main")]
                    self.assertEqual(rows[1:], [window.NAMES[int(suffix[2:])] for suffix in ranked])

    def test_programs_produce_the_asserted_permutations(self):
        ids = ["main", "id1", "id0", "id2", "id3"]
        programs = window.programs(ids, self.projects, list(window.NAMES))
        for source, order, _ in programs:
            body = json.dumps({"items": [{"id": i} for i in range(5)]})
            output = subprocess.check_output(["node", "-e",
                f"console.log(JSON.stringify(({source})({body})))"], text=True)
            self.assertEqual(json.loads(output), {"order": order})

    def test_binding_set_must_be_complete_and_the_pin_must_be_first(self):
        with self.assertRaises(window.service.Failure):
            window.programs(["main", "id0", "id1", "id2", "other"], self.projects, list(window.NAMES))
        with self.assertRaises(window.service.Failure):
            window.programs(["main", "id0", "id1", "id2", "id3"], self.projects, list(reversed(window.NAMES)))

    def test_never_reset_a_foreign_program(self):
        program = window.Program(None, 100)
        program.owned.add("last test revision")
        with patch.object(program, "call", return_value={"active": True, "source": "foreign"}) as call:
            with self.assertRaises(window.service.Failure):
                program.cleanup()
            call.assert_called_once_with("read")

    def test_recording_uses_a_guarded_child_and_checks_transferred_media(self):
        screen = b"\x00\x00\x00\x20ftyp" + b"moov"
        calls = []

        def command(args, **kwargs):
            calls.append(args)
            kwargs["stdout"].write(screen)
            return Mock(returncode=0)

        with tempfile.TemporaryDirectory() as temp:
            for valid in (True, False):
                device = Mock(serial="emulator-6000")
                digest = window.service.sha(screen) if valid else "wrong-digest"
                device.shell.return_value = digest + "  sidebar.mp4"
                report = {}
                ui = window.Window(device, Path(temp) / f"window{valid}.json", report, self.ids)
                ui.focused = Mock()
                child = Mock(stdout=io.BytesIO(b"READY\n"), returncode=0)
                with patch.object(window.subprocess, "Popen", return_value=child) as spawn, \
                        patch.object(window.subprocess, "run", side_effect=command), \
                        patch.object(window.select, "select", return_value=([child.stdout], [], [])):
                    if valid:
                        with ui.recording():
                            self.assertNotIn("video", report)
                        self.assertEqual(report["video"]["sha256"], digest)
                    else:
                        with self.assertRaises(window.service.Failure):
                            with ui.recording():
                                pass
                        self.assertNotIn("video", report)
                script = spawn.call_args.args[0][-1]
                self.assertIn("getprop ro.kernel.qemu", script)
                self.assertIn('kill -INT "$child"', script)
                self.assertNotIn("pkill", script)
                self.assertEqual(calls[-1][:5], ["adb", "-s", device.serial, "exec-out", "cat"])
                child.communicate.assert_called_once()
                self.assertEqual(device.guard.call_count, 2)
                self.assertIn("rmdir", device.shell.call_args.args[0])


if __name__ == "__main__":
    unittest.main()

# SPDX-License-Identifier: Apache-2.0
"""PR FM-0: the Fusion host tools (flavors/haipro/fusion/) against fakes; no device, no network.

Covers `haipro fusion feed` (check-fixtures, the stdlib schema validator, dump / watch / inject over a fake adb that
answers like the phone's LivePolicyActions$Client), the red-line source scan, the pixel probe, the `haipro fusion`
entry in haipro_hot, and the demo helper library."""

from __future__ import annotations

import base64
import contextlib
import io
import json
import os
import pathlib
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
sys.path.insert(0, str(HAIPRO / "ota"))
sys.path.insert(0, str(HAIPRO))
import haipro_hot  # noqa: E402
from fusion.cli import feed  # noqa: E402
from fusion.tools import probe, redline_scan  # noqa: E402

try:
    from PIL import Image
except ImportError:  # pragma: no cover - Pillow is optional for these tests
    Image = None

SERIAL = "FAKE123"
JAR = "/data/local/agentos/hot/agentos-task-broker.jar"


class FakePhone:
    """Stands in for `adb`: the broker-jar probe, `cat` of the feed file, and the app_process socket client."""

    def __init__(self, answers=None, feed_text=None):
        self.calls = []
        self.requests = []
        self.answers = list(answers or [])
        self.feed_text = feed_text

    def __call__(self, cmd, **kwargs):
        self.calls.append(cmd)
        if cmd[:2] == ["adb", "devices"]:
            return subprocess.CompletedProcess(cmd, 0, f"List of devices attached\n{SERIAL}\tdevice\n", "")
        self.assert_root_shell(cmd)
        script = shlex.split(cmd[-1][len(feed._adb.ROOT_SH_C):])[0]
        if "pgrep -f org.agentos.lab.TaskBroker" in script:
            return subprocess.CompletedProcess(cmd, 0, JAR + "\n", "")
        if script.startswith("cat "):
            if self.feed_text is None:
                return subprocess.CompletedProcess(cmd, 1, "", "No such file or directory")
            return subprocess.CompletedProcess(cmd, 0, self.feed_text, "")
        if "app_process" in script:
            assert f"CLASSPATH={JAR}" in script, script
            assert feed.CLIENT_CLASS in script
            request = json.loads(base64.b64decode(script.split()[-1]))
            self.requests.append(request)
            answer = self.answers.pop(0) if self.answers else {"ok": False, "message": "FUSION_FAKE_EMPTY"}
            return subprocess.CompletedProcess(cmd, 0, "noise\n" + json.dumps(answer) + "\n", "")
        raise AssertionError(f"unexpected script: {script}")

    @staticmethod
    def assert_root_shell(cmd):
        assert cmd[:4] == ["adb", "-s", SERIAL, "shell"], cmd
        assert cmd[4].startswith(feed._adb.ROOT_SH_C), cmd


def snapshot(seq, boot="b1", **extra):
    return dict({"schema": feed.SCHEMA, "seq": seq, "at": 1765339440000 + seq, "boot": boot}, **extra)


def run_main(argv, phone):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = feed.main(argv, runner=phone, env={})
    return code, out.getvalue(), err.getvalue()


class FixturesTest(unittest.TestCase):
    def test_repo_fixtures_are_as_named(self):
        self.assertEqual(feed.check_fixtures(), [])
        self.assertGreaterEqual(len(list(feed.FIXTURES_DIR.glob("*.json"))), 12)

    def test_check_fixtures_fails_on_a_corrupted_copy(self):
        with tempfile.TemporaryDirectory() as tmp:
            copy = pathlib.Path(tmp) / "feed"
            shutil.copytree(feed.FIXTURES_DIR, copy)
            (copy / "valid-empty.json").write_text('{"schema": "haipro.fusion-feed/1", "seq": 1}', encoding="utf-8")
            shutil.copy(copy / "valid-full.json", copy / "invalid-actually-valid.json")
            failures = feed.check_fixtures(feed.SCHEMA_FILE, copy)
            self.assertEqual(len(failures), 2, failures)
            code, _, err = run_main(["check-fixtures", "--fixtures", str(copy)], FakePhone())
            self.assertEqual(code, 1)
            self.assertIn("valid-empty.json", err)

    def test_cli_entry_through_haipro_hot(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = haipro_hot.main(["fusion", "feed", "check-fixtures"], repo_root=REPO_ROOT)
        self.assertEqual(code, 0)
        self.assertIn("as expected", out.getvalue())

    def test_haipro_fusion_usage_and_unknown_tool(self):
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            self.assertEqual(haipro_hot.main(["fusion"], repo_root=REPO_ROOT), 2)
            self.assertEqual(haipro_hot.main(["fusion", "nope"], repo_root=REPO_ROOT), 2)
        self.assertIn("feed", err.getvalue())
        self.assertIn("feed", haipro_hot.fusion_tools(REPO_ROOT))


class ValidatorTest(unittest.TestCase):
    SCHEMA = {
        "type": "object", "additionalProperties": False, "required": ["a"],
        "properties": {
            "a": {"type": ["integer", "null"], "minimum": 0},
            "b": {"enum": ["x", "y"]},
            "c": {"type": "array", "maxItems": 2, "items": {"$ref": "#/$defs/s"}},
            "d": {"const": True},
        },
        "$defs": {"s": {"type": "string", "minLength": 1, "maxLength": 3}},
    }

    def problems(self, value):
        return feed.validate(value, self.SCHEMA)

    def test_cases(self):
        self.assertEqual(self.problems({"a": 1, "b": "x", "c": ["ab"], "d": True}), [])
        self.assertEqual(self.problems({"a": None}), [])
        self.assertTrue(self.problems({}))                      # required
        self.assertTrue(self.problems({"a": -1}))               # minimum
        self.assertTrue(self.problems({"a": True}))             # bool is not an integer
        self.assertTrue(self.problems({"a": 1.5}))              # float is not an integer
        self.assertTrue(self.problems({"a": 1, "z": 0}))        # additionalProperties false
        self.assertTrue(self.problems({"a": 1, "b": "q"}))      # enum
        self.assertTrue(self.problems({"a": 1, "c": ["", "a"]}))  # minLength through $ref
        self.assertTrue(self.problems({"a": 1, "c": ["abcd"]}))  # maxLength
        self.assertTrue(self.problems({"a": 1, "c": ["a", "b", "c"]}))  # maxItems
        self.assertTrue(self.problems({"a": 1, "d": 1}))        # const True is not 1
        self.assertTrue(feed.snapshot_problems("{not json"))


class FeedDeviceTest(unittest.TestCase):
    def test_dump_reads_the_delivered_file(self):
        phone = FakePhone(feed_text=json.dumps(snapshot(7)))
        code, out, err = run_main(["dump"], phone)
        self.assertEqual(code, 0, err)
        self.assertEqual(json.loads(out)["seq"], 7)
        self.assertEqual(err, "")
        self.assertIn(feed.FEED_FILE, phone.calls[-1][-1])

    def test_dump_warns_on_a_malformed_file_and_reports_a_missing_one(self):
        code, _, err = run_main(["dump"], FakePhone(feed_text=json.dumps({"seq": 1})))
        self.assertEqual(code, 0)
        self.assertIn("does not match", err)
        code, _, err = run_main(["dump"], FakePhone())
        self.assertEqual(code, 2)
        self.assertIn("FUSION_FEED_MISSING", err)

    def test_dump_status_asks_the_broker(self):
        phone = FakePhone(answers=[{"ok": True, "result": snapshot(3)}])
        code, out, _ = run_main(["dump", "--status"], phone)
        self.assertEqual(code, 0)
        self.assertEqual(phone.requests, [{"action": "fusion/status"}])
        self.assertEqual(json.loads(out)["seq"], 3)

    def test_watch_keeps_seq_monotonic_and_realigns_on_boot_change(self):
        answers = [{"ok": True, "result": s} for s in (snapshot(5), snapshot(5), snapshot(4), snapshot(6), snapshot(1, boot="b2"))]
        phone = FakePhone(answers=answers)
        lines = []
        device = feed.Device(SERIAL, phone)
        printed = feed.watch(device, wait_ms=99_999, count=3, out=lines.append)
        self.assertEqual(printed, 3)
        events = [json.loads(line) for line in lines]
        self.assertEqual([e.get("seq") for e in events if "schema" in e], [5, 6, 1])
        self.assertEqual(events[2], {"event": "boot-changed", "boot": "b2", "seq": 1})
        self.assertNotIn("afterSeq", phone.requests[0])
        self.assertEqual(phone.requests[1]["afterSeq"], 5)
        self.assertEqual(phone.requests[3]["afterSeq"], 5)
        self.assertEqual(phone.requests[4]["afterSeq"], 6)
        self.assertTrue(all(r["waitMs"] == feed.MAX_WAIT_MS for r in phone.requests))

    def test_follower_drops_stale_and_malformed(self):
        follower = feed.Follower()
        self.assertEqual(follower.accept(snapshot(2)), "new")
        self.assertIsNone(follower.accept(snapshot(2)))
        self.assertIsNone(follower.accept({"seq": "3", "boot": "b1"}))
        self.assertEqual(follower.accept(snapshot(0, boot="b9")), "reboot")
        self.assertEqual(follower.accept(snapshot(1, boot="b9")), "new")

    def test_inject_reports_group_unavailable_cleanly(self):
        phone = FakePhone(answers=[{"ok": False, "code": "FUSION_GROUP_UNAVAILABLE", "message": "FUSION_GROUP_UNAVAILABLE"}])
        code, out, err = run_main(["inject", '{"state": "running", "title": "probe"}'], phone)
        self.assertEqual(code, 1)
        self.assertEqual(out, "")
        self.assertIn("FUSION_GROUP_UNAVAILABLE", err)
        self.assertEqual(phone.requests, [{"state": "running", "title": "probe", "action": "fusion/task/inject"}])

    def test_inject_reads_a_file_and_refuses_op_or_action(self):
        with tempfile.TemporaryDirectory() as tmp:
            spec = pathlib.Path(tmp) / "task.json"
            spec.write_text('{"title": "t"}', encoding="utf-8")
            phone = FakePhone(answers=[{"ok": True, "result": {"id": "probe-1"}}])
            code, out, _ = run_main(["inject", str(spec)], phone)
            self.assertEqual(code, 0)
            self.assertEqual(json.loads(out), {"id": "probe-1"})
        code, _, err = run_main(["inject", '{"action": "fusion/status"}'], FakePhone())
        self.assertEqual(code, 2)
        self.assertIn("FUSION_ARG_INVALID", err)

    def test_other_refusals_print_the_answer(self):
        phone = FakePhone(answers=[{"ok": False, "message": "HAIPRO_ACTION_INVALID: nope"}])
        code, out, err = run_main(["dump", "--status"], phone)
        self.assertEqual(code, 1)
        self.assertIn("HAIPRO_ACTION_INVALID", err)
        self.assertIn('"ok": false', out)


class RedlineScanTest(unittest.TestCase):
    def test_tree_is_clean(self):
        report = redline_scan.scan(REPO_ROOT)
        self.assertEqual(report["violations"], [])
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(redline_scan.main([]), 0)

    def test_each_forbidden_token_is_flagged(self):
        home = redline_scan.HOME_FUSION
        cases = {
            f"{home}/notch/NotchWindow.kt": ("windowManager.addView(view, params)", "R1"),
            f"{home}/entry/Open.kt": ("context.startActivity(intent)", "R1"),
            "system/agent-app/src/fusion/page/x.ts": ("const v: Vibrator = null", "R5"),
            f"{home}/ask/Ask.kt": ("view.performHapticFeedback(1)", "R5"),
            "system/assistant/broker/org/agentos/lab/FusionX.java": ("b.setSound(null, null);", "R5"),
            "system/assistant/src/org/agentos/assistant/FusionChannel.kt": ("val i = NotificationManager.IMPORTANCE_DEFAULT", "R5"),
            "system/assistant/src/org/agentos/assistant/FusionTaskNotices.kt": ("b.setRequestPromotedOngoing(true)", "R6"),
            f"{home}/field/FusionFieldHelper.kt": ("node.performAction(AccessibilityNodeInfo.ACTION_CLICK)", "R7"),
            f"{home}/field/FusionFieldHelperIme.kt": ("ic.performEditorAction(EditorInfo.IME_ACTION_SEND)", "R7"),
        }
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            for rel, (line, _) in cases.items():
                path = root / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(f"// header\nfun f() {{\n  {line}\n}}\n", encoding="utf-8")
            report = redline_scan.scan(root)
            found = {(v["file"], v["rule"]) for v in report["violations"]}
            for rel, (_, rule) in cases.items():
                self.assertIn((rel, rule), found)
            self.assertTrue(all(v["line"] == 3 for v in report["violations"]))
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(redline_scan.main(["--root", str(root)]), 1)

    def test_comments_surfaces_and_allowed_actions_pass(self):
        text = ("/** Never calls startActivity( or Vibrator. */\n// windowManager.addView(x)\n"
                "val s = \"\"\"raw // not a comment\"\"\"\n"
                "node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {\n"
                "  putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t) })\n"
                "node.performAction(AccessibilityNodeInfo.ACTION_PASTE)\n")
        home = redline_scan.HOME_FUSION
        self.assertEqual(redline_scan.scan_text(f"{home}/field/FusionFieldHelper.kt", text), [])
        surfaces = "fun show() { windowManager.addView(v, p); context.startActivity(i) }"
        self.assertEqual(redline_scan.scan_text(f"{home}/core/FusionSurfaces.kt", surfaces), [])
        # Only core/FusionSurfaces.kt: a file of the same name in a part is scanned like any other.
        self.assertEqual({v["token"] for v in redline_scan.scan_text(f"{home}/notch/FusionSurfaces.kt", surfaces)},
                         {"addView", "startActivity"})

    def test_parts_calling_the_surfaces_entry_points_pass(self):
        # FM-1 … FM-4 show windows and Activities through FusionSurfaces, never touching ALLOWED.
        home = redline_scan.HOME_FUSION
        part = ("FusionSurfaces.addOverlayView(windowManager, view, params, Surface.ReplyCard, Cause.UserKey)\n"
                "FusionSurfaces.addLineView(windowManager, line, params)\n"
                "FusionSurfaces.removeOverlayView(windowManager, view)\n"
                "FusionSurfaces.startFusionActivity(context, intent, Surface.AskBar, Cause.UserSelectionMenu)\n")
        self.assertEqual(redline_scan.ALLOWED, {})
        for rel in (f"{home}/notch/NotchPart.kt", f"{home}/ask/AskPart.kt", f"{home}/draft/DraftPart.kt",
                    f"{home}/entry/SelectionPart.kt"):
            self.assertEqual(redline_scan.scan_text(rel, part), [], rel)
        self.assertEqual([v["token"] for v in redline_scan.scan_text("x/FusionFieldHelper.kt", "ACTION_SCROLL_FORWARD")],
                         ["ACTION_SCROLL_FORWARD"])


@unittest.skipIf(Image is None, "Pillow not installed")
class ProbeTest(unittest.TestCase):
    def test_measures_a_synthetic_line(self):
        density, cx, cy = 2.625, 541.0, 50.0
        image = Image.new("RGB", (1082, 400), (227, 227, 227))
        left, top, width, height = probe.rect_px("line", cx, cy, density)
        for x in range(left, left + width):
            for y in range(top, top + height):
                image.putpixel((x, y), (0xFF, 0x5A, 0x1F))
        report = probe.probe(image, density=density, cx=cx, cy=cy)
        line = report["line"]
        self.assertTrue(line["found"])
        self.assertEqual(line["mean"], "#FF5A1F")
        self.assertEqual(line["px"], {"left": left, "top": top, "width": width, "height": height})
        self.assertAlmostEqual(line["dp"]["width"], 76.0, delta=0.5)
        self.assertAlmostEqual(line["dp"]["height"], 2.0, delta=0.5)
        self.assertAlmostEqual(line["dp"]["left"], -38.0, delta=0.5)
        self.assertAlmostEqual(line["dp"]["top"], 15.0, delta=0.5)
        self.assertFalse(report["camera"]["guessed"])

    def test_no_line_and_cli(self):
        image = Image.new("RGB", (1082, 400), (0, 0, 0))
        self.assertFalse(probe.probe(image)["line"]["found"])
        with tempfile.TemporaryDirectory() as tmp:
            shot = pathlib.Path(tmp) / "shot.png"
            image.save(shot)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(probe.main([str(shot)]), 0)
            self.assertTrue(json.loads(out.getvalue())["camera"]["guessed"])
            from fusion.tools import audit_sheet
            sheet = pathlib.Path(tmp) / "sheet.png"
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(audit_sheet.main([str(shot), str(shot), "-o", str(sheet), "--grid-dp", "8",
                                                   "--crop-dp", "0,0,412,100"]), 0)
            self.assertTrue(sheet.is_file())


class DemoLibTest(unittest.TestCase):
    LIB = HAIPRO / "fusion" / "demo" / "_lib.sh"

    def test_syntax(self):
        subprocess.run(["bash", "-n", str(self.LIB)], check=True)

    def test_root_and_restore_with_a_fake_adb(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = pathlib.Path(tmp) / "adb.log"
            fake = pathlib.Path(tmp) / "adb"
            fake.write_text("#!/bin/sh\nfor a in \"$@\"; do printf '%s\\n' \"$a\" >> \"$ADB_LOG\"; done\necho --- >> \"$ADB_LOG\"\n")
            fake.chmod(0o755)
            env = dict(os.environ, PATH=f"{tmp}:{os.environ['PATH']}", ADB_LOG=str(log), ANDROID_SERIAL=SERIAL)
            script = f". {shlex.quote(str(self.LIB))}; set -u; fusion_root \"echo it's\"; fusion_restore"
            subprocess.run(["bash", "-c", script], check=True, env=env)
            text = log.read_text()
            self.assertIn(f"-s\n{SERIAL}\nshell\n", text)
            self.assertIn("""$([ "$(id -u)" = 0 ] || echo su 0) sh -c 'echo it'\\''s'""", text)
            self.assertIn("screen_off_timeout\n60000", text)


if __name__ == "__main__":
    unittest.main()

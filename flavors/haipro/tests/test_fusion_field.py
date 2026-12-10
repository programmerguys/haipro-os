# SPDX-License-Identifier: Apache-2.0
"""PR FM-3: in-place write-back, host side. No device, no network.

* Red line R7 (contract §2.8) on the real writer: ``FusionFieldHelper.java`` uses only paste / set text / set
  selection, and the scan catches a click, an Enter key, an editor action or any other accessibility action the
  moment one is added.
* The tool never sends and only proposes: the definition text and the Home strings say so.
* ``haipro fusion field`` builds the right ``haipro`` requests and ``clear`` discards only live or parked drafts.
"""

from __future__ import annotations

import contextlib
import io
import pathlib
import re
import sys
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
sys.path.insert(0, str(HAIPRO))
from fusion.cli import field  # noqa: E402
from fusion.tools import redline_scan  # noqa: E402

LAB = REPO_ROOT / "system/assistant/broker/org/agentos/lab"
HELPER = LAB / "FusionFieldHelper.java"
HELPER_REL = "system/assistant/broker/org/agentos/lab/FusionFieldHelper.java"
HOME_RES = REPO_ROOT / "system/agent-app/modules/taku-home/android/src/main/res"


class RedLineR7(unittest.TestCase):
    def test_writer_is_scanned_and_clean(self) -> None:
        report = redline_scan.scan(REPO_ROOT)
        self.assertEqual([v for v in report["violations"] if v["rule"] == "R7"], [])
        scanned = {p.relative_to(REPO_ROOT).as_posix() for p in redline_scan.sources(REPO_ROOT)}
        for name in ("FusionFieldHelper.java", "FusionFieldActions.java", "FusionFieldTarget.java", "FusionFieldDrafts.java"):
            self.assertIn(f"system/assistant/broker/org/agentos/lab/{name}", scanned)

    def test_only_three_accessibility_actions(self) -> None:
        code = redline_scan.strip_comments(HELPER.read_text(encoding="utf-8"))
        actions = set(re.findall(r"\bACTION_(?!ARGUMENT_)[A-Z_]+\b", code))
        self.assertEqual(actions, {"ACTION_PASTE", "ACTION_SET_TEXT", "ACTION_SET_SELECTION"})

    def test_scan_catches_a_submit_added_to_the_writer(self) -> None:
        text = HELPER.read_text(encoding="utf-8")
        for injected, token in (
            ("editor.performAction(AccessibilityNodeInfo.ACTION_CLICK);", "ACTION_CLICK"),
            ("automation.injectInputEvent(new KeyEvent(0, KeyEvent.KEYCODE_ENTER), true);", "KEYCODE_ENTER"),
            ("connection.performEditorAction(EditorInfo.IME_ACTION_SEND);", "performEditorAction"),
            ("editor.performAction(AccessibilityNodeInfo.ACTION_IME_ENTER);", "ACTION_IME_ENTER"),
        ):
            with self.subTest(token=token):
                bad = text.replace("    // ---- inspection", f"    void sneak() {{ {injected} }}\n    // ---- inspection", 1)
                tokens = {v["token"] for v in redline_scan.scan_text(HELPER_REL, bad) if v["rule"] == "R7"}
                self.assertIn(token, tokens)

    def test_a_comment_naming_a_banned_call_is_fine(self) -> None:
        text = HELPER.read_text(encoding="utf-8") + "\n// never ACTION_CLICK, never KEYCODE_ENTER\n"
        self.assertEqual(redline_scan.scan_text(HELPER_REL, text), [])


class NeverSends(unittest.TestCase):
    def test_tool_definition_and_strings_say_draft_not_sent(self) -> None:
        actions = (LAB / "FusionFieldActions.java").read_text(encoding="utf-8")
        self.assertIn('"propose_field_text"', actions)
        self.assertIn("nothing is sent", actions)
        self.assertIn("never say it was sent or inserted", actions)
        self.assertIn('.put("sent", false)', actions)
        zh = (HOME_RES / "values-zh/fusion_field_strings.xml").read_text(encoding="utf-8")
        self.assertIn("不会替你发送", zh)
        self.assertIn("已插入 · 检查后再发送", zh)
        self.assertNotIn("已发送", zh)
        en = (HOME_RES / "values/fusion_field_strings.xml").read_text(encoding="utf-8")
        self.assertEqual(set(re.findall(r'name="([a-z_]+)"', en)), set(re.findall(r'name="([a-z_]+)"', zh)))


class FakeDevice:
    def __init__(self, drafts: list) -> None:
        self.calls: list = []
        self.drafts = drafts

    def call(self, request: dict, timeout: float = 60) -> dict:
        self.calls.append(request)
        if request["action"] == "fusion/field/get":
            return {"drafts": self.drafts, "field": {}}
        return {"ok": True}


class Cli(unittest.TestCase):
    def ns(self, *argv: str):
        return field.build_parser().parse_args(list(argv))

    def test_requests(self) -> None:
        self.assertEqual(field.request(self.ns("get")), {"action": "fusion/field/get"})
        self.assertEqual(field.request(self.ns("get", "fd-1")), {"action": "fusion/field/get", "draftId": "fd-1"})
        self.assertEqual(field.request(self.ns("propose", "--pkg", "com.ss.android.lark", "--text", "好", "--app", "飞书", "--title", "Ricky")),
                         {"action": "fusion/field/propose", "text": "好",
                          "target": {"app": "飞书", "pkg": "com.ss.android.lark", "title": "Ricky", "label": ""}})
        self.assertEqual(field.request(self.ns("insert", "fd-1", "--mode", "setText")),
                         {"action": "fusion/field/insert", "draftId": "fd-1", "mode": "setText", "waitMs": 14000})
        self.assertEqual(field.request(self.ns("discard", "fd-1", "--park")),
                         {"action": "fusion/field/discard", "draftId": "fd-1", "park": True, "parkMinutes": 10})
        self.assertEqual(field.request(self.ns("probe", "fd-1")), {"action": "fusion/field/probe", "draftId": "fd-1"})
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            self.ns("insert", "fd-1", "--mode", "click")

    def test_clear_discards_only_live_or_parked(self) -> None:
        device = FakeDevice([{"draftId": "a", "state": "proposed"}, {"draftId": "b", "state": "inserted"},
                             {"draftId": "c", "state": "parked"}, {"draftId": "d", "state": "inserting"}])
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(field.main(["clear"], device=device), 0)  # type: ignore[arg-type]
        discarded = [c["draftId"] for c in device.calls if c["action"] == "fusion/field/discard"]
        self.assertEqual(discarded, ["a", "c"])


if __name__ == "__main__":
    unittest.main()

"""Offline tests of the external regression observer. No adb, devices or transcripts."""
from importlib.util import module_from_spec, spec_from_file_location
import json
from pathlib import Path
from types import SimpleNamespace
import unittest
from xml.etree import ElementTree as ET

PATH = Path(__file__).resolve().parents[1] / "liveos/acceptance/author-controls-regression.py"
spec = spec_from_file_location("author_controls", PATH)
qa = module_from_spec(spec)
spec.loader.exec_module(qa)

FOCUS = "mCurrentFocus=Window{abc u0 org.agentos.agent/org.agentos.agent.MainActivity}"
SAFE = "1: lo: <UP,LOOPBACK>\n2: eth0: <BROADCAST>\ndefault dev dummy0 table dummy0\n" + FOCUS + "\nchecked"


def node(parent, key, x=0, right=1000, kind="View", **attrs):
    return ET.SubElement(parent, "node", {
        "package": qa.APP, "resource-id": key, "class": "android.widget." + kind, "enabled": "true",
        "password": "false", "bounds": f"[{x},0][{right},1600]", **attrs})


def tree(text, action=False):
    root = ET.Element("hierarchy")
    chat = node(root, "chat")
    for key in ("open-history", "open-all-tasks", "chat-title", "taku-header-face"):
        node(chat, key)
    node(chat, "user-message-test", text="Private fixture mentions Fix spaces")
    node(chat, "message-input", 100, 560, "EditText", text=text, focused="true")
    node(chat, "composer-tools", 20, 80, "Button")
    node(chat, "voice-input", 800, 900, "Button")
    node(chat, "send-message" if text.strip() else "live-talk-start", 900, 1000, "Button")
    if action:
        control = node(chat, "action", 600, 780, "Button", clickable="true")
        node(control, "label", 600, 780, "TextView", text="Fix spaces")
    return root


def xml(root):
    return ET.tostring(root, encoding="unicode")


class AuthorControlsRegression(unittest.TestCase):
    def test_no_real_device_or_implicit_reopen(self):
        with self.assertRaises(qa.Halt):
            qa.Trial(SimpleNamespace(serial="phone"))
        with self.assertRaises(qa.Halt):
            qa.Trial(SimpleNamespace(serial="emulator-5554", avd="   "))
        with self.assertRaises(qa.Halt):
            qa.Trial(SimpleNamespace(serial="emulator-5554", avd="Lab",
                                     reopen_synthetic_chat=False, cases=["basic", "multi"]))

    def test_guards_before_any_input(self):
        qa.environment(SAFE)
        for invalid in [SAFE.replace("u0", "u10"), SAFE.replace(qa.APP, "elsewhere"),
                        SAFE.replace("BROADCAST", "UP,BROADCAST"), SAFE.replace("dev dummy0", "dev eth0"),
                        SAFE.replace("1: lo:", "1: wlan0:"), SAFE + "\n" + FOCUS, SAFE.replace("checked", "")]:
            with self.assertRaises(qa.Halt):
                qa.environment(invalid)

    def test_exact_synthetic_strings_and_redaction(self):
        for name, source, result in (("tabonly", "AA\t\tBB", "AA\t\tBB"),
                                     ("mixed", "AA\t\tBB  CC", "AA\t\tBB CC"),
                                     ("multi", "AA  BB\nCC   DD", "AA BB\nCC DD")):
            self.assertEqual(qa.CASES[name], (source, result))
            visible = name != "tabonly"
            observed = qa.inspect(xml(tree(source, visible)), source, visible)
            self.assertEqual(observed["action"], (690, 800) if visible else None)
            self.assertEqual(observed["editor"], (330, 800))
            self.assertNotIn("Private fixture", json.dumps(observed))
            self.assertNotIn("AA", json.dumps(observed))
            qa.inspect(xml(tree(result)), result, False)
            with self.assertRaises(qa.Halt):
                qa.inspect(xml(tree(source, not visible)), source, visible)
            with self.assertRaises(qa.Halt):
                qa.inspect(xml(tree(result.replace("\t", " ").replace("\n", " "))), result, False)

    def test_placeholder_empty_spaces_and_single(self):
        for text in ("", "  ", "Hello world"):
            plain = tree(text)
            if not text:
                field = plain.find(".//node[@resource-id='message-input']")
                field.attrib.update({"text": "Hint", "content-desc": "Hint", "hint": "Hint"})
            state = qa.inspect(xml(plain), text, False)
            self.assertEqual(state["primary"], "send-message" if text.strip() else "live-talk-start")
            with self.assertRaises(qa.Halt):
                qa.inspect(xml(tree(text, True)), text, False)

    def test_multiline_composer_above_transcript(self):
        source = qa.CASES["multi"][0]
        root = tree(source, True)
        chat = root[0]
        # One gesture target in a lower scroll branch geometrically spans
        # both the editor's center and the entire independent test action.
        transcript = ET.Element("node", {"class": "android.widget.LinearLayout", "package": qa.APP,
                                         "password": "false", "bounds": "[0,0][1000,1600]"})
        chat.insert(0, transcript)
        scroll = node(transcript, "feed", 0, 1000, "ScrollView", scrollable="true")
        bubble = node(scroll, "user-message-test", 160, 1000, "ViewGroup", clickable="true")
        bubble.set("class", "android.view.ViewGroup")
        for i, child in enumerate(chat):
            child.attrib.update({"index": str(i), "drawing-order": str(i + 1)})
        state = qa.inspect(xml(root), source, True)
        self.assertEqual(state["editor"], (132, 800))
        self.assertEqual(state["action"], (690, 800))
        for element, attr, bad in [(bubble, "resource-id", "other-action"),
                                   (scroll, "scrollable", "false"),
                                   (transcript, "drawing-order", "999"),
                                   (transcript, "drawing-order", "2"),
                                   (transcript, "drawing-order", ""),
                                   (transcript, "index", "5")]:
            saved = element.get(attr)
            element.set(attr, bad)
            with self.subTest(attr=attr, bad=bad), self.assertRaises(qa.Halt):
                qa.inspect(xml(root), source, True)
            element.set(attr, saved)
        bubble.set("bounds", "[0,0][1000,1600]")
        state = qa.inspect(xml(root), source, True)
        self.assertIsNone(state["editor"])
        # No tap even if intent is to focus a covered editor.
        trial = object.__new__(qa.Trial)
        trial.state = state
        trial.act = lambda _: self.fail("unexpected input emission")
        with self.assertRaises(qa.Halt):
            trial.tap("editor")
        # A real foreground overlay must invalidate the previous safe frame.
        overlay = node(chat, "overlay", 600, 780, "Button", clickable="true")
        overlay.attrib.update({"index": str(len(chat) - 1), "drawing-order": str(len(chat))})
        for clickable in ("true", "false"):
            overlay.set("clickable", clickable)
            with self.assertRaises(qa.Halt):
                qa.inspect(xml(root), source, True)

    def test_keyboard_over_paired_transcript_reply(self):
        source = qa.CASES["multi"][0]
        root = tree(source, True)
        chat = root[0]
        transcript = ET.Element("node", {"class": "android.widget.LinearLayout", "package": qa.APP,
                                         "password": "false", "bounds": "[0,0][1000,1600]"})
        chat.insert(0, transcript)
        scroll = node(transcript, "feed", 0, 1000, "ScrollView", scrollable="true")
        row = node(scroll, "row")
        marker = node(row, "task-turn-example", 570, 810, clickable="false")
        reply = node(row, "reply-body-example", 570, 810, clickable="true")
        for i, part in enumerate(row):
            part.attrib.update({"class": "android.view.ViewGroup", "drawing-order": str(i + 1)})
        for i, child in enumerate(chat):
            child.attrib.update({"index": str(i), "drawing-order": str(i + 1)})
        self.assertEqual(qa.inspect(xml(root), source, True)["action"], (690, 800))
        for element, key, value in [(marker, "clickable", "true"), (marker, "bounds", "[0,0][10,10]"),
                                    (marker, "resource-id", "task-turn-other"), (reply, "drawing-order", "1"),
                                    (transcript, "drawing-order", "99"), (scroll, "scrollable", "false")]:
            saved = element.get(key)
            element.set(key, value)
            with self.subTest(key=key, value=value), self.assertRaises(qa.Halt):
                qa.inspect(xml(root), source, True)
            element.set(key, saved)
        node(reply, "untrusted-nested-action", 610, 760, "Button", clickable="true")
        with self.assertRaises(qa.Halt):
            qa.inspect(xml(root), source, True)

    def test_refuse_ambiguous_or_unsafe_action(self):
        valid = xml(tree("x  y", True))
        for frame in [valid[:-8], "<!DOCTYPE hierarchy>" + valid, valid.replace('enabled="true"', 'enabled="false"'),
                      valid.replace('resource-id="action"', 'resource-id="task-turn"'),
                      valid.replace('password="false"', 'password="true"', 1),
                      valid.replace(qa.APP, "other", 1), valid.replace('clickable="true"', 'clickable="false"'),
                      valid.replace('resource-id="chat-title"', 'resource-id="stop-turn"'),
                      valid.replace('[600,0][780,1600]', '[925,0][980,1600]'),
                      valid.replace('[600,0][780,1600]', '[100,0][500,1600]'),
                      valid.replace("Fix spaces", "Fix spaces now"), valid.replace("x  y", "x y")]:
            with self.assertRaises(qa.Halt):
                qa.inspect(frame, "x  y", True)
        overlay = tree("x  y", True)
        node(overlay[0], "other-action", 600, 780, "Button", clickable="true")
        with self.assertRaises(qa.Halt):
            qa.inspect(xml(overlay), "x  y", True)
        duplicate = tree("x  y", True)
        node(duplicate[0], "extra", 600, 780, "Button", text="Fix spaces", clickable="true")
        with self.assertRaises(qa.Halt):
            qa.inspect(xml(duplicate), "x  y", True)


if __name__ == "__main__":
    unittest.main()

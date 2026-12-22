"""Offline UI tree validation. No device, engine or live UI required."""
import base64
from contextlib import ExitStack
from pathlib import Path
import json
import sys
import tempfile
import types
import unittest
from unittest.mock import patch
from xml.sax.saxutils import quoteattr

import device_checks as dc


def element(desc="", text="", *, press=False, enabled=True, rect="[8,9][110,81]", children="", package=dc.PACKAGE):
    return (f'<node package="{package}" text={quoteattr(text)} content-desc={quoteattr(desc)} '
            f'enabled="{str(enabled).lower()}" clickable="{str(press).lower()}" '
            f'bounds="{rect}">{children}</node>')


def dump(children, ms=0, package=dc.PACKAGE):
    stamp = 1_800_000_000_000 + ms
    root = element(children=children, rect="[0,0][900,2100]", package=package)
    raw = f"QA_TIME={stamp}000000\n<hierarchy>{root}</hierarchy>dumped\nQA_TIME={stamp+200}000000\n"
    return raw.encode()


def timer(n, ms, button):
    text = f"{n // 60:02d}:{n % 60:02d}"
    return dc._parse(dump(element(text=text, rect="[0,180][760,400]") + element(button, press=True), ms=ms))


class DeviceChecks(unittest.TestCase):
    def test_parent_and_combined_description(self):
        screen = dc._parse(dump(element(press=True, children=element(text="开始专注"),
                                        rect="[0,0][125,91]")))
        self.assertEqual(dc.find(dc.START, screen=screen, clickable=True).target, (0, 0, 125, 91))
        for name, label in [("start", "▶ 开始，25:00"), ("pause", "⏸ 暂停"), ("reset", "重置，按钮"),
                            ("add", "＋１ 分钟"), ("rest", "休息 · 5分钟"), ("focus", "专注 25:00")]:
            screen = dc._parse(dump(element(label, press=True)))
            self.assertIsNotNone(dc.find(dc.GROUPS[name], screen=screen, clickable=True))

    def test_reject_if_missing_or_ambiguous(self):
        for label in ("重新开始", "先不要开始", "开始，重置", "开始休息", "已开始"):
            self.assertIsNone(dc.find(dc.START, screen=dc._parse(dump(element(label, press=True)))))
        for label in ("+10", "+10分", "+10 分钟", "+11", "增加5分钟"):
            self.assertIsNone(dc.find(dc.ADD, screen=dc._parse(dump(element(label, press=True)))))
        dup = dc._parse(dump(element("开始", press=True) + element("开始", press=True, rect="[0,90][200,174]")))
        with self.assertRaisesRegex(dc.CheckError, "AMBIGUOUS_CONTROL"):
            dc.find(dc.START, screen=dup, clickable=True)
        for bad in (element("开始", press=True, enabled=False), element("开始", package="other", press=True),
                    element("开始", press=True, rect="[0,0][999,999]"), element("开始")):
            self.assertIsNone(dc.find(dc.START, screen=dc._parse(dump(bad)), clickable=True))

    def test_timer_ranking(self):
        controls = element("05:00", press=True) + element("25:00", press=True, rect="[22,90][88,122]")
        for label in ("24:03", "24：03", "当前专注，24:03", "24分03秒"):
            self.assertEqual(dc._timer(dc._parse(dump(controls + element(label, rect="[10,0][800,240]")))), 1443)
        with self.assertRaisesRegex(dc.CheckError, "AMBIGUOUS_COUNTDOWN"):
            dc._timer(dc._parse(dump(element("24:01") + element("25:00"))))
        with self.assertRaisesRegex(dc.CheckError, "UNEXPECTED_WINDOW"):
            dc._parse(dump("", package="other"))

    def test_split_time_and_annotated_switch(self):
        view = dc._parse(dump(element("专注") + element("切换模式", press=True) +
                             element(text="24分", rect="[0,100][100,200]") +
                             element(text="3秒", rect="[101,100][155,180]")))
        self.assertEqual(dc._timer(view), 1443)
        self.assertEqual(dc._timer(dc._parse(dump(element(text="24分3秒")))), 1443)
        with tempfile.TemporaryDirectory() as folder, patch.object(dc, "_screen", return_value=view), \
                patch.object(dc.time, "sleep"), patch.object(dc, "_press") as press:
            checks = dc._Checks(folder, "continuity")
            checks.press("rest")
            with self.assertRaisesRegex(dc.CheckError, "MODE_NOT_FOUND"):
                checks.press("focus")
            press.assert_called_once()

    def test_probe_requires_bounded_signed_success(self):
        payload = base64.b64encode(dump(element(text="24:09")))
        ok = b"INSTRUMENTATION_RESULT: stage_tree=" + payload + b"\r\nINSTRUMENTATION_CODE: -1\r\n"
        self.assertEqual(dc._timer(dc._probe_result(ok)), 1449)
        for invalid in [ok + ok, ok.replace(b"-1", b"0"), ok.replace(payload, b"#"),
                        b"INSTRUMENTATION_RESULT: stage_error=UNEXPECTED_NODE\n",
                        b"raw output", b"x"*190000]:
            with self.assertRaises(dc.CheckError):
                dc._probe_result(invalid)

    def test_tap_uses_current_target_and_derived_center(self):
        calls = []
        def cmd(args, timeout):
            calls.append(args[-1])
            raw = dump(element("开始", press=True, rect="[100,380][840,512]"))
            if args[-1].startswith("am instrument"):
                return b"INSTRUMENTATION_RESULT: stage_tree=" + base64.b64encode(raw) + b"\nINSTRUMENTATION_CODE: -1\n"
            return raw
        def guard():
            calls.append("guard")
        fake = types.SimpleNamespace(ADB=["adb","-s","emulator-5588"], _target=guard, _cmd=cmd)
        with patch.dict(sys.modules, {"liveui": fake}):
            dc.tap("开始")
            self.assertEqual(calls[::2], ["guard", "guard"])
            self.assertIn("input tap 470 446", calls[-1])
            fake.ADB[-1] = "wrong"
            with self.assertRaisesRegex(dc.CheckError, "WRONG_DEVICE"):
                dc.tap("开始")

    def test_continuity_and_pause(self):
        screens = iter([
            timer(1500, 0, "开始"), timer(1500, 300, "开始"), timer(1497, 4000, "暂停"),
            timer(1487, 14000, "暂停"), timer(1484, 17000, "暂停"), timer(1483, 18000, "暂停"),
            timer(1482, 20500, "继续"), timer(1482, 24000, "继续"),
            timer(1482, 26000, "+1分钟"), timer(1542, 27500, "重置"),
            timer(1542, 28000, "重置"), timer(1500, 29000, "休息"),
            timer(1500, 30000, "休息"), timer(300, 32000, "专注"),
            timer(300, 34000, "专注"), timer(1500, 36000, "开始"),
        ])
        start = 1_800_000_000_000
        press = [dict(start_ms=start+n, end_ms=start+n+50) for n in (1000, 19000, 26400, 28400, 30400, 34400)]
        with ExitStack() as stack:
            folder = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            stack.enter_context(patch.object(dc.time, "sleep"))
            stack.enter_context(patch.object(dc, "_screen", side_effect=lambda: next(screens)))
            stack.enter_context(patch.object(dc._Checks, "_shot", return_value="not-captured"))
            clicks = stack.enter_context(patch.object(dc, "_press", side_effect=press))
            initial = dc.first(folder)
            result = dc.continuity(folder, initial)
            self.assertTrue(result["ok"])
            self.assertEqual(result["across_cut"]["decrement"], 10)
            self.assertEqual(clicks.call_count, 6)
            self.assertEqual(result, json.loads((folder / "checks-continuity.json").read_text()))

    def test_no_blind_input_on_reset_or_drift(self):
        with ExitStack() as stack:
            folder = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            stack.enter_context(patch.object(dc._Checks, "_shot", return_value="not-captured"))
            clicks = stack.enter_context(patch.object(dc, "_press"))
            previous = dict(ok=True,phase="first",actions={"start":{}},readings={
                "running":dict(seconds=1498,start_ms=1799999990000,end_ms=1799999991000)})
            for value in (1500,1498,1497,64):
                with patch.object(dc, "_screen", return_value=timer(value,0,"暂停")):
                    with self.assertRaises(dc.CheckError):
                        dc.continuity(folder, previous)
            clicks.assert_not_called()
            self.assertFalse(json.loads((folder / "checks-continuity.json").read_text())["ok"])


if __name__ == "__main__":
    unittest.main()

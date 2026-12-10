# SPDX-License-Identifier: Apache-2.0
"""PR FM-1: `haipro fusion task` against a fake adb (no device): requests sent, output, refusals, Home's notch state."""

from __future__ import annotations

import contextlib
import io
import json
import pathlib
import subprocess
import sys
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
sys.path.insert(0, str(HAIPRO / "ota"))
sys.path.insert(0, str(HAIPRO))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import haipro_hot  # noqa: E402
from fusion.cli import feed, task  # noqa: E402
from test_fusion_cli import SERIAL, FakePhone  # noqa: E402

NOW = 1_765_339_440_000


def running(task_id="probe-1", **extra):
    return dict({"id": task_id, "source": "probe", "state": "running", "title": "整理邮件", "startedAt": NOW - 25_000,
                 "updatedAt": NOW, "needs": None, "ack": False, "tracked": True, "hidden": False}, **extra)


class HomePhone(FakePhone):
    """Also answers `content call` on Home's provider."""

    def __init__(self, answers=None, home=None):
        super().__init__(answers)
        self.home = home
        self.content = []

    def __call__(self, cmd, **kwargs):
        if cmd[:2] != ["adb", "devices"] and "content call" in cmd[-1]:
            self.content.append(cmd[-1])
            if self.home is None:
                return subprocess.CompletedProcess(cmd, 1, "", "Error while accessing provider")
            return subprocess.CompletedProcess(cmd, 0, "Result: Bundle[{result=" + json.dumps(self.home) + "}]\n", "")
        return super().__call__(cmd, **kwargs)


def run(argv, phone):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = task.main(argv, runner=phone, env={}, now_ms=NOW)
    return code, out.getvalue(), err.getvalue()


class TaskCliTest(unittest.TestCase):
    def test_list_prints_one_line_per_task_and_the_counts(self):
        needs = running("probe-2", state="needs", tracked=False,
                        needs={"askId": "probe:probe-2:3", "text": "要推送吗？", "options": [{"id": "o0", "label": "批准"}], "answerable": True})
        phone = FakePhone([{"ok": True, "result": {"tasks": [needs, running()], "counts": {"running": 1, "needs": 1, "done": 0}}}])
        code, out, _ = run(["list"], phone)
        self.assertEqual(code, 0)
        self.assertEqual(phone.requests, [{"action": "fusion/task/list"}])
        self.assertIn("running  probe-1", out)
        self.assertIn("25s tracked", out)
        self.assertIn("ask probe:probe-2:3: 要推送吗？ [o0=批准]", out)
        self.assertIn("2 tasks: 1 running, 1 needs, 0 done", out)

    def test_each_command_sends_its_request(self):
        cases = [
            (["get", "t1"], {"action": "fusion/task/get", "taskId": "t1"}),
            (["hide", "t1"], {"action": "fusion/task/hide", "taskId": "t1"}),
            (["unhide", "t1"], {"action": "fusion/task/unhide", "taskId": "t1"}),
            (["open", "t1"], {"action": "fusion/task/open", "taskId": "t1"}),
            (["track", "t1"], {"action": "fusion/task/track", "taskId": "t1"}),
            (["answer", "t1", "q-19", "o0"], {"action": "fusion/task/answer", "taskId": "t1", "askId": "q-19", "optionId": "o0"}),
            (["clear"], {"action": "fusion/task/clear"}),
            (["clear", "probe-3"], {"action": "fusion/task/clear", "taskId": "probe-3"}),
            (["ledger"], {"action": "fusion/ledger/get"}),
            (["ledger", "--reset", "all"], {"action": "fusion/ledger/reset", "what": "all"}),
            (["inject", '{"state": "running", "ageMs": 25000}'], {"state": "running", "ageMs": 25000, "action": "fusion/task/inject"}),
        ]
        for argv, request in cases:
            with self.subTest(argv=argv):
                phone = FakePhone([{"ok": True, "result": {"task": running()}}])
                code, _, _ = run(argv, phone)
                self.assertEqual(code, 0)
                self.assertEqual(phone.requests, [request])

    def test_refusals(self):
        code, _, err = run(["answer", "t1", "q", "o0"], FakePhone([{"ok": False, "message": "FUSION_ASK_CLOSED"}]))
        self.assertEqual(code, 1)
        self.assertIn("FUSION_ASK_CLOSED", err)
        code, _, err = run(["list"], FakePhone([{"ok": False, "message": "FUSION_GROUP_UNAVAILABLE"}]))
        self.assertEqual(code, 1)
        self.assertIn("not in this broker jar", err)
        code, _, err = run(["inject", '{"action": "fusion/status"}'], FakePhone())
        self.assertEqual(code, 2)

    def test_notch_reads_and_acts_on_homes_provider(self):
        phone = HomePhone(home={"ok": True, "result": {"notch": {"presentation": "line", "fidelity": "trusted"}}})
        code, out, _ = run(["notch"], phone)
        self.assertEqual(code, 0)
        self.assertIn('"presentation": "line"', out)
        self.assertIn("--method fusion/state", phone.content[0])
        code, _, _ = run(["notch", "--act", '{"action": "hint", "text": "已存好"}'], phone)
        self.assertEqual(code, 0)
        self.assertIn("--method fusion/act", phone.content[1])
        self.assertIn('"part":"notch"', phone.content[1])
        code, _, err = run(["notch"], HomePhone(home=None))
        self.assertEqual(code, 2)
        self.assertIn("FUSION_HOME_UNAVAILABLE", str(err))

    def test_reachable_through_haipro_fusion(self):
        self.assertIn("task", haipro_hot.fusion_tools(REPO_ROOT))

    def test_device_script_parses_and_only_makes_probes(self):
        script = HAIPRO / "fusion" / "demo" / "fm1-notch.sh"
        subprocess.run(["bash", "-n", str(script)], check=True)
        text = script.read_text(encoding="utf-8")
        self.assertIn("trap fusion_restore EXIT", text)
        self.assertIn("FUSION_RESTORE_HOOKS+=(fm1_clear)", text)
        for forbidden in ("reboot", "pm uninstall", "rm -rf", "upstream"):
            self.assertNotIn(forbidden, text)


if __name__ == "__main__":
    unittest.main()

# SPDX-License-Identifier: Apache-2.0
"""PR FM-5: `haipro fusion rules` against a fake adb; no device, no network.

Covers get / set (each of the four changes, one a call) / recent / apps over the root app_process client, the
argument checks made before the phone is asked, the refusals, and the `haipro fusion rules` entry in haipro_hot."""

from __future__ import annotations

import base64
import contextlib
import io
import json
import pathlib
import shlex
import subprocess
import sys
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
sys.path.insert(0, str(HAIPRO / "ota"))
sys.path.insert(0, str(HAIPRO))
import haipro_hot  # noqa: E402
from fusion.cli import feed, rules  # noqa: E402

SERIAL = "FAKE123"
JAR = "/data/local/agentos/hot/agentos-task-broker.jar"


class FakePhone:
    """`adb` stand-in: the broker-jar probe and the app_process client."""

    def __init__(self, answers=None):
        self.answers = list(answers or [])
        self.requests = []

    def __call__(self, cmd, **kwargs):
        if cmd[:2] == ["adb", "devices"]:
            return subprocess.CompletedProcess(cmd, 0, f"List of devices attached\n{SERIAL}\tdevice\n", "")
        assert cmd[:4] == ["adb", "-s", SERIAL, "shell"], cmd
        script = shlex.split(cmd[-1][len(feed._adb.ROOT_SH_C):])[0]
        if "pgrep -f org.agentos.lab.TaskBroker" in script:
            return subprocess.CompletedProcess(cmd, 0, JAR + "\n", "")
        if "app_process" in script:
            self.requests.append(json.loads(base64.b64decode(script.split()[-1])))
            answer = self.answers.pop(0) if self.answers else {"ok": False, "message": "FUSION_FAKE_EMPTY"}
            return subprocess.CompletedProcess(cmd, 0, json.dumps(answer) + "\n", "")
        raise AssertionError(f"unexpected script: {script}")


def ok(result):
    return {"ok": True, "result": result}


def run(argv, phone):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = rules.main(argv, runner=phone, env={})
    return code, out.getvalue(), err.getvalue()


class RulesCliTest(unittest.TestCase):
    def test_get_recent_and_apps_are_the_page_s_own_calls(self):
        phone = FakePhone([ok({"schema": "haipro.fusion-rules/1", "rules": []}), ok({"events": []}), ok({"events": []}), ok({"apps": []})])
        code, out, _ = run(["get"], phone)
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(out)["schema"], "haipro.fusion-rules/1")
        self.assertEqual(run(["recent"], phone)[0], 0)
        self.assertEqual(run(["recent", "--kind", "released", "--limit", "5"], phone)[0], 0)
        self.assertEqual(run(["apps"], phone)[0], 0)
        self.assertEqual(phone.requests, [
            {"action": "fusion/rules/get"}, {"action": "fusion/rules/recent", "limit": 20},
            {"action": "fusion/rules/recent", "limit": 5, "kind": "released"}, {"action": "fusion/apps/list"}])

    def test_set_sends_one_change_a_call(self):
        cases = [
            (["set", "--rule", "boss", "--off"], {"action": "fusion/rules/set", "rule": "boss", "enabled": False}),
            (["set", "--rule", "boss", "--on", "--expected-revision", "7"], {"action": "fusion/rules/set", "rule": "boss", "enabled": True, "expectedRevision": 7}),
            (["set", "--rest", "silent"], {"action": "fusion/rules/set", "rest": "silent"}),
            (["set", "--hour-limit", "0"], {"action": "fusion/rules/set", "hourLimit": 0}),
            (["set", "--long-tasks", "off"], {"action": "fusion/rules/set", "longTasks": False}),
        ]
        phone = FakePhone([ok({"schema": "haipro.fusion-rules/1"}) for _ in cases])
        for argv, _ in cases:
            self.assertEqual(run(argv, phone)[0], 0, argv)
        self.assertEqual(phone.requests, [request for _, request in cases])

    def test_bad_arguments_never_reach_the_phone(self):
        phone = FakePhone()
        for argv in (["set"], ["set", "--rule", "boss"], ["set", "--rule", "boss", "--on", "--off"], ["set", "--rest", "wake", "--on"],
                     ["set", "--rule", "Bad Id", "--on"], ["set", "--rest", "silent", "--hour-limit", "1"], ["set", "--hour-limit", "13"],
                     ["set", "--hour-limit", "-1"], ["set", "--hour-limit", "2", "--expected-revision", "3"], ["set", "--rest", "wake", "--expected-revision", "0"],
                     ["recent", "--limit", "0"], ["recent", "--limit", "51"]):
            code, _, err = run(argv, phone)
            self.assertEqual(code, 2, argv)
            self.assertIn("error:", err, argv)
        self.assertEqual(phone.requests, [])
        # argparse refuses an unknown preset itself.
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            rules.main(["set", "--rest", "loud"], runner=phone, env={})

    def test_refusals_are_reported_with_their_code(self):
        phone = FakePhone([{"ok": False, "code": "FUSION_SETTING_UNAVAILABLE", "message": "FUSION_SETTING_UNAVAILABLE"},
                           {"ok": False, "message": "AMBIENT_CONFIG_STALE"},
                           {"ok": False, "code": "FUSION_GROUP_UNAVAILABLE", "message": "FUSION_GROUP_UNAVAILABLE"}])
        code, _, err = run(["set", "--hour-limit", "1"], phone)
        self.assertEqual(code, 1)
        self.assertIn("FUSION_SETTING_UNAVAILABLE", err)
        code, _, err = run(["set", "--rest", "silent", "--expected-revision", "3"], phone)
        self.assertEqual(code, 1)
        self.assertIn("AMBIENT_CONFIG_STALE", err)
        code, _, err = run(["get"], phone)
        self.assertEqual(code, 1)
        self.assertIn("FM-5's rules/apps group is not in this broker jar yet", err)

    def test_the_cli_and_the_broker_agree_on_names_and_limits(self):
        view = (REPO_ROOT / "system/assistant/broker/org/agentos/lab/FusionRulesView.java").read_text(encoding="utf-8")
        for preset in rules.PRESETS:
            self.assertIn(f'm.put("{preset}"', view)
        self.assertIn(f"MAX_HOUR_LIMIT = {rules.MAX_HOUR_LIMIT}", view)
        self.assertIn(f"MAX_RECENT = {rules.MAX_RECENT}", view)
        for key in ("rule", "rest", "hourLimit", "longTasks", "expectedRevision"):
            self.assertIn(f'"{key}"', view)

    def test_haipro_fusion_runs_the_tool(self):
        phone = FakePhone()
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = haipro_hot.main(["fusion", "rules", "recent", "--limit", "99"])
        self.assertEqual(code, 2)
        self.assertIn("--limit", err.getvalue())
        self.assertEqual(phone.requests, [])


if __name__ == "__main__":
    unittest.main()

# SPDX-License-Identifier: Apache-2.0
"""PR B4: `haipro live evolve` (flavors/haipro/liveos/cli/evolve.py) against a fake adb that plays the broker's
inbox: it reads the pushed request, answers it the way EvolveActions.serveInbox does, and records every command."""

from __future__ import annotations

import io
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HAIPRO))
from liveos.cli import _adb, evolve  # noqa: E402


class FakeAdb:
    """`adb push` stores files; `adb shell <root prefix> sh -c SCRIPT` answers the inbox request found in the script."""

    def __init__(self, answer=None, silent=False):
        self.pushed = {}
        self.calls = []
        self.requests = []
        self.answer = answer or (lambda req: {"ok": True, "result": {"echo": req["action"]}})
        self.silent = silent

    def __call__(self, cmd, **kwargs):
        self.calls.append(cmd)
        if cmd[:2] == ["adb", "devices"]:
            return subprocess.CompletedProcess(cmd, 0, "List of devices attached\nSER1\tdevice\n", "")
        args = cmd[3:] if cmd[1] == "-s" else cmd[1:]
        if args[0] == "push":
            with open(args[1], "rb") as handle:
                self.pushed[args[2]] = handle.read()
            return subprocess.CompletedProcess(cmd, 0, "", "")
        if args[0] == "shell":
            script = args[1]
            if "inbox" not in script:
                return subprocess.CompletedProcess(cmd, 0, "", "")
            staged = next(p for p in self.pushed if p.endswith(".json") and p in script)
            request = json.loads(self.pushed[staged])
            self.requests.append(request)
            if self.silent:
                return subprocess.CompletedProcess(cmd, 7, "", "EVOLVE_NO_ANSWER\n")
            body = dict(self.answer(request), id=request["id"])
            return subprocess.CompletedProcess(cmd, 0, json.dumps(body) + "\n", "")
        raise AssertionError(cmd)


def run(argv, adb):
    out, err = io.StringIO(), io.StringIO()
    code = evolve.main(argv, runner=adb, out=out, err=err)
    return code, out.getvalue(), err.getvalue()


class EvolveCliTest(unittest.TestCase):
    def test_simple_actions_map_to_requests(self):
        cases = [
            (["status"], "evolve/status", {}),
            (["log", "--limit", "5"], "evolve/log", {"limit": 5}),
            (["show", "abc1234"], "evolve/show", {"commit": "abc1234"}),
            (["diff", "clean"], "evolve/diff", {"a": "clean", "b": "HEAD"}),
            (["undo", "-n", "2"], "evolve/undo", {"n": 2}),
            (["checkout", "7"], "evolve/checkout", {"commit": "7"}),
            (["clean"], "evolve/clean", {}),
            (["call", "shell/status", '{"unit":"systemui"}'], "shell/status", {"unit": "systemui"}),
        ]
        for argv, action, spec in cases:
            adb = FakeAdb()
            code, out, err = run(["--json", *argv], adb)
            self.assertEqual(code, 0, err)
            self.assertEqual(adb.requests[-1]["action"], action)
            self.assertEqual(adb.requests[-1]["spec"], spec)
            self.assertEqual(json.loads(out)["result"]["echo"], action)

    def test_request_goes_through_a_dot_part_rename_and_waits_for_the_outbox(self):
        adb = FakeAdb()
        run(["--serial", "S9", "undo"], adb)
        shell = [c for c in adb.calls if "shell" in c][-1]
        self.assertEqual(shell[:4], ["adb", "-s", "S9", "shell"])
        script = shell[4]
        rid = adb.requests[0]["id"]
        self.assertIn(f"/data/haipro/evolve/inbox/.{rid}.part", script)
        self.assertIn(f"mv -f /data/haipro/evolve/inbox/.{rid}.part /data/haipro/evolve/inbox/{rid}.json", script)
        self.assertIn(f"/data/haipro/evolve/outbox/{rid}.json", script)
        self.assertIn(f"rm -f /data/haipro/evolve/inbox/{rid}.json", script, "an unanswered request is withdrawn")

    def test_commit_pushes_local_files_and_cleans_them_up(self):
        with tempfile.TemporaryDirectory() as tmp:
            table = pathlib.Path(tmp, "t.json")
            table.write_text(json.dumps({"schema": "haipro.policy/1", "id": "home.minusone.ime-focus"}))
            module = pathlib.Path(tmp, "m.js")
            module.write_text("__d(function(){})")
            apk = pathlib.Path(tmp, "SystemUI.apk")
            apk.write_bytes(b"PK\x03\x04")
            adb = FakeAdb(lambda req: {"ok": True, "result": {"outcome": "committed", "seq": 3, "commit": "f" * 64, "micros": 4200}})
            code, out, err = run(["--serial", "S", "commit", "-m", "orange", "--policy", str(table),
                                  "--overlay", f"src/minusone/Feed.tsx={module}", "--shell", f"systemui={apk}",
                                  "--reset", "rules:old"], adb)
            self.assertEqual(code, 0, err)
            self.assertIn("committed  seq 3", out)
            spec = adb.requests[0]["spec"]
            self.assertEqual(spec["message"], "orange")
            lanes = [(c["lane"], c["unit"]) for c in spec["changes"]]
            self.assertEqual(lanes, [("policy", "home.minusone.ime-focus"), ("overlay", "src/minusone/Feed.tsx"),
                                     ("shell", "systemui"), ("rules", "old")])
            self.assertEqual(spec["changes"][0]["content"]["id"], "home.minusone.ime-focus")
            self.assertIsNone(spec["changes"][3]["content"])
            remote = spec["changes"][1]["path"]
            self.assertTrue(remote.startswith("/data/local/tmp/haipro-evolve-"))
            self.assertEqual(adb.pushed[remote], b"__d(function(){})")
            self.assertEqual(adb.pushed[spec["changes"][2]["path"]], b"PK\x03\x04")
            cleanup = [c for c in adb.calls if c[-1].startswith(_adb.ROOT_SH_C + "'rm -f") or "rm -f /data/local/tmp/haipro-evolve-" in c[-1]]
            self.assertTrue(any(remote in c[-1] for c in cleanup), "pushed files removed")

    def test_errors_and_exit_codes(self):
        code, _, err = run(["--serial", "S", "undo"], FakeAdb(lambda req: {"ok": False, "code": "EVOLVE_NOTHING_TO_UNDO", "message": "x"}))
        self.assertEqual(code, 1)
        self.assertIn("EVOLVE_NOTHING_TO_UNDO", err)
        code, _, err = run(["--serial", "S", "clean"], FakeAdb(silent=True))
        self.assertEqual(code, 3)
        self.assertIn("EVOLVE_NO_ANSWER", err)
        self.assertEqual(run(["commit", "-m", "x"], FakeAdb())[0], 2)
        self.assertEqual(run(["call", "policy/put", "{}"], FakeAdb())[0], 2)
        self.assertEqual(run(["call", "evolve/status", "[1]"], FakeAdb())[0], 2)
        self.assertEqual(run(["commit", "-m", "x", "--overlay", "nofile"], FakeAdb())[0], 2)
        self.assertEqual(run(["commit", "-m", "x", "--reset", "kernel:x"], FakeAdb())[0], 2)
        self.assertEqual(run(["undo", "-n", "0"], FakeAdb())[0], 2)
        self.assertEqual(run(["bogus"], FakeAdb())[0], 2)

    def test_human_rendering(self):
        log = evolve.render("log", {"commits": [
            {"seq": 2, "id": "a" * 64, "kind": "undo", "outcome": "committed", "actor": "tile", "lanes": ["overlay"], "message": "undo the last change"},
            {"id": "b" * 64, "truncated": "EVOLVE_OBJECT_MISSING"}]})
        self.assertIn("undo", log)
        self.assertIn("history damaged", log)
        status = evolve.render("status", {"head": "c" * 64, "seq": 4, "inSync": False, "readonly": False,
                                          "state": {"policy": ["home.minusone.ime-focus"]},
                                          "lanes": {"policy": {"available": True, "drift": ["home.minusone.ime-focus"]},
                                                    "shell": {"available": False}}})
        self.assertIn("DRIFT", status)
        self.assertIn("drift: home.minusone.ime-focus", status)
        self.assertIn("unavailable", status)
        self.assertEqual(evolve.render("undo", {"noop": True}), "nothing to change")
        self.assertIn("not recorded", evolve.render("clean", {"outcome": "committed", "readonly": True, "readonlyReason": "HEAD_MISSING"}))


if __name__ == "__main__":
    unittest.main()

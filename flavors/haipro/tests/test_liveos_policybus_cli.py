# SPDX-License-Identifier: Apache-2.0
"""PR A3: `haipro live policybus` (flavors/haipro/liveos/cli/policybus.py) against a fake adb/phone.

The fake answers the three things the tool runs on the phone: the broker-jar probe, the
`LivePolicyActions$Client` socket client (its base64 request is decoded and checked), and the inbox push and
result read-back."""

from __future__ import annotations

import base64
import contextlib
import io
import json
import os
import pathlib
import shlex
import subprocess
import sys
import tempfile
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
sys.path.insert(0, str(HAIPRO / "ota"))
sys.path.insert(0, str(HAIPRO))
import haipro_hot  # noqa: E402
from liveos.cli import _adb, policybus  # noqa: E402

IME_TABLE = REPO_ROOT / "spec" / "live-policy" / "tables" / "home.minusone.ime-focus.json"


class FakePhone:
    """Stands in for `adb`: records every command and answers like the phone would."""

    def __init__(self, jar="/data/local/agentos/hot/agentos-task-broker.jar", answers=None, inbox_results=None):
        self.calls = []
        self.requests = []
        self.jar = jar
        self.answers = answers or {}
        self.inbox_results = list(inbox_results or [])
        self.pushed = {}
        self.client_output = None  # override the client's stdout (e.g. a crash)

    def __call__(self, cmd, **kwargs):
        self.calls.append(cmd)
        ok = lambda out="": subprocess.CompletedProcess(cmd, 0, stdout=out, stderr="")
        if cmd == ["adb", "devices"]:
            return ok("List of devices attached\nPIXEL9\tdevice\n")
        if len(cmd) >= 5 and cmd[3] == "push":
            self.pushed[cmd[5]] = pathlib.Path(cmd[4]).read_text(encoding="utf-8")
            return ok()
        assert cmd[:4] == ["adb", "-s", "PIXEL9", "shell"], cmd
        shell = cmd[4]
        assert shell.startswith(_adb.ROOT_SH_C), shell
        script = shlex.split(shell[len(_adb.ROOT_SH_C):])[0]
        if "pgrep -f org.agentos.lab.TaskBroker" in script:
            return ok(self.jar + "\n" if self.jar else "")
        if "app_process" in script:
            words = shlex.split(script)
            assert words[0].startswith("CLASSPATH="), words
            assert words[1:4] == ["exec", "app_process", "/system/bin"], words
            assert words[4] == "org.agentos.lab.LivePolicyActions$Client", words
            request = json.loads(base64.b64decode(words[5]))
            self.requests.append({"classpath": words[0].split("=", 1)[1], **request})
            if self.client_output is not None:
                return subprocess.CompletedProcess(cmd, 1, stdout=self.client_output, stderr="dalvikvm: class not found")
            answer = self.answers.get(request["action"], {"ok": True, "result": {"echo": request["action"]}})
            return ok("WARNING: linker noise\n" + json.dumps(answer) + "\n")
        if "mv -f" in script and "/policy/inbox/" in script:
            return ok()
        if script.startswith("cat "):
            if self.inbox_results:
                nxt = self.inbox_results.pop(0)
                return subprocess.CompletedProcess(cmd, 0 if nxt else 1, stdout=nxt, stderr="")
            return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="")
        raise AssertionError("unexpected script: " + script)


def run(argv, phone, sleep=lambda s: None):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        try:
            code = policybus.main(argv, runner=phone, env={}, sleep=sleep)
        except SystemExit as exc:  # argparse
            code = exc.code
    return code, out.getvalue(), err.getvalue()


class SocketPathTest(unittest.TestCase):
    def test_put_sends_the_table_text_and_trial_through_the_root_client(self):
        phone = FakePhone(answers={"policy/put": {"ok": True, "result": {"seq": 7, "hosts": {"agent": {"state": "applied"}}}}})
        code, out, err = run(["put", str(IME_TABLE), "--trial-mode", "pin", "--trial-ms", "1500", "--note", "demo act 1"], phone)
        self.assertEqual(code, 0, err)
        self.assertEqual(json.loads(out)["seq"], 7)
        req = phone.requests[0]
        self.assertEqual(req["action"], "policy/put")
        self.assertEqual(req["table"], IME_TABLE.read_text(encoding="utf-8"), "the author's bytes, as a string")
        self.assertEqual((req["trialMode"], req["trialMs"], req["note"]), ("pin", 1500, "demo act 1"))
        self.assertNotIn("op", req, "the phone-side client adds op=haipro itself")
        self.assertEqual(req["classpath"], phone.jar, "the running broker's own jar")

    def test_broker_jar_falls_back_and_can_be_given(self):
        phone = FakePhone(jar="")
        self.assertEqual(run(["status"], phone)[0], 0)
        self.assertEqual(phone.requests[0]["classpath"], policybus.DEFAULT_BROKER_JAR)
        phone = FakePhone()
        self.assertEqual(run(["--broker-jar", "/data/local/tmp/b.jar", "list"], phone)[0], 0)
        self.assertEqual(phone.requests[0]["classpath"], "/data/local/tmp/b.jar")
        self.assertFalse(any("pgrep" in " ".join(c) for c in phone.calls), "no probe when the jar is given")

    def test_each_command_maps_to_its_action(self):
        cases = [
            (["status"], {"action": "policy/status"}),
            (["status", "--id", "x.y"], {"action": "policy/status", "id": "x.y"}),
            (["list"], {"action": "policy/list"}),
            (["revert", "--id", "x.y"], {"action": "policy/revert", "id": "x.y"}),
            (["revert", "--id", "x.y", "--to", "4"], {"action": "policy/revert", "id": "x.y", "to": 4}),
            (["reset", "--id", "x.y"], {"action": "policy/reset", "id": "x.y"}),
            (["trace", "--id", "x.y"], {"action": "policy/trace", "id": "x.y", "host": "agent", "limit": 64}),
            (["trace", "--id", "x.y", "--host", "broker", "--limit", "5"], {"action": "policy/trace", "id": "x.y", "host": "broker", "limit": 5}),
        ]
        for argv, expected in cases:
            phone = FakePhone()
            code, _, err = run(argv, phone)
            self.assertEqual(code, 0, (argv, err))
            got = {k: v for k, v in phone.requests[0].items() if k != "classpath"}
            self.assertEqual(got, expected, argv)
        phone = FakePhone()
        self.assertEqual(run(["replay", "--id", "home.minusone.ime-focus", "--table", str(IME_TABLE)], phone)[0], 0)
        self.assertEqual(phone.requests[0]["table"], IME_TABLE.read_text(encoding="utf-8"))

    def test_a_refusal_prints_the_answer_and_its_code_and_exits_1(self):
        phone = FakePhone(answers={"policy/revert": {"ok": False, "message": "POLICY_SEQ_UNKNOWN: home.minusone.ime-focus seq 9"}})
        code, out, err = run(["revert", "--id", "home.minusone.ime-focus", "--to", "9"], phone)
        self.assertEqual(code, 1)
        self.assertIn("POLICY_SEQ_UNKNOWN", err)
        self.assertFalse(json.loads(out)["ok"])

    def test_a_client_that_prints_no_answer_is_a_device_error(self):
        phone = FakePhone()
        phone.client_output = "java.lang.ClassNotFoundException: org.agentos.lab.LivePolicyActions$Client\n"
        code, _, err = run(["status"], phone)
        self.assertEqual(code, 2)
        self.assertIn("POLICY_CLIENT_FAILED", err)
        self.assertIn("ClassNotFound", err, "the device's own words help: is A3 on the phone?")

    def test_the_largest_table_fits_one_shell_argument(self):
        # MAX_ARG_STRLEN on Linux is 128 KiB per argument; a 64 KiB table must fit after base64 and the envelope.
        req = {"action": "policy/put", "table": "x" * policybus.MAX_TABLE_BYTES, "trialMode": "auto", "trialMs": 600000, "note": "n" * 512}
        payload = base64.b64encode(json.dumps(req, separators=(",", ":")).encode()).decode()
        self.assertLess(len(payload), 128 * 1024 - 1024)


class DirectRootTest(unittest.TestCase):
    """Pixel 9 userdebug: `adb shell` is already uid=0 and there is no `su` binary. The real `adb shell` argument
    runs in a real sh whose PATH has a uid-0 `id`, a `su` that fails loudly, and stand-ins for the phone tools."""

    def test_status_reaches_the_client_without_su(self):
        with tempfile.TemporaryDirectory() as bin_dir:
            def tool(name, body):
                path = os.path.join(bin_dir, name)
                pathlib.Path(path).write_text("#!/bin/sh\n" + body + "\n")
                os.chmod(path, 0o755)
            tool("id", '[ "$1" = -u ] && echo 0')
            tool("su", 'echo "su: not found" >&2; exit 127')
            tool("pgrep", "exit 1")
            tool("app_process", 'printf \'{"ok":true,"result":{"classpath":"%s","action":"%s"}}\\n\' '
                 '"$CLASSPATH" "$(echo "$3" | base64 -d | sed -n \'s/.*"action":"\\([^"]*\\)".*/\\1/p\')"')
            calls = []

            def device(cmd, **kwargs):
                calls.append(cmd)
                if cmd == ["adb", "devices"]:
                    return subprocess.CompletedProcess(cmd, 0, "List of devices attached\nPIXEL9\tdevice\n", "")
                self.assertEqual(cmd[:4], ["adb", "-s", "PIXEL9", "shell"])
                return subprocess.run(["/bin/sh", "-c", cmd[4]], env={"PATH": bin_dir + ":/usr/bin:/bin"},
                                      capture_output=True, text=True, timeout=20)

            out, err = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                code = policybus.main(["status"], runner=device, env={}, sleep=lambda s: None)
        self.assertEqual(code, 0, err.getvalue())
        self.assertEqual(json.loads(out.getvalue()), {"classpath": policybus.DEFAULT_BROKER_JAR, "action": "policy/status"})
        self.assertNotIn("su: not found", err.getvalue())
        self.assertEqual(len([c for c in calls if c[3:4] == ["shell"]]), 2, "probe + client, no extra uid probe")


class LocalChecksTest(unittest.TestCase):
    def test_bad_table_files_never_reach_the_phone(self):
        with tempfile.TemporaryDirectory() as d:
            cases = {"notjson.json": "{nope", "array.json": "[]", "big.json": "{\"a\":\"" + "x" * 70000 + "\"}"}
            for name, body in cases.items():
                p = pathlib.Path(d) / name
                p.write_text(body)
                phone = FakePhone()
                code, _, err = run(["put", str(p)], phone)
                self.assertEqual(code, 2, name)
                self.assertTrue("POLICY_JSON_INVALID" in err or "POLICY_TOO_LARGE" in err, (name, err))
                self.assertEqual(phone.requests, [], name)
            phone = FakePhone()
            code, _, err = run(["put", str(pathlib.Path(d) / "missing.json")], phone)
            self.assertEqual(code, 2)
            self.assertIn("TABLE_UNREADABLE", err)

    def test_usage_errors_exit_2(self):
        for argv in (["put"], ["revert"], ["put", "t.json", "--trial-mode", "yolo"], ["bogus"]):
            self.assertEqual(run(argv, FakePhone())[0], 2, argv)


class InboxPathTest(unittest.TestCase):
    def test_put_via_inbox_pushes_atomically_and_reads_the_result(self):
        result = {"ok": True, "seq": 3, "file": "x"}
        phone = FakePhone(inbox_results=["", json.dumps(result)[:10], json.dumps(result)])
        sleeps = []
        code, out, err = run(["put", str(IME_TABLE), "--via", "inbox", "--trial-mode", "pin", "--trial-ms", "800"], phone, sleep=sleeps.append)
        self.assertEqual(code, 0, err)
        self.assertEqual(json.loads(out)["seq"], 3)
        self.assertEqual(len(sleeps), 2, "polled until the result was whole")
        staged, body = next(iter(phone.pushed.items()))
        self.assertTrue(staged.startswith("/data/local/tmp/haipro-live-"), staged)
        pushed = json.loads(body)
        self.assertEqual(pushed["bus"], {"trial": {"mode": "pin", "ms": 800}}, "trial travels in the table")
        self.assertEqual(pushed["id"], "home.minusone.ime-focus")
        mv = [c for c in phone.calls if "mv -f" in c[-1]][0][-1]
        self.assertIn(policybus.INBOX + "/cli-", mv)
        self.assertIn("chcon", mv, "the inbox's own label")
        self.assertIn("chmod 0600", mv)
        self.assertFalse(phone.requests, "no socket client involved")

    def test_inbox_refusal_and_timeout(self):
        phone = FakePhone(inbox_results=[json.dumps({"ok": False, "code": "POLICY_PORT_ABI", "detail": "table abi 2, port abi 1"})])
        code, out, err = run(["put", str(IME_TABLE), "--via", "inbox"], phone)
        self.assertEqual(code, 1)
        self.assertIn("POLICY_PORT_ABI", err)
        phone = FakePhone()
        with self.assertRaises(_adb.AdbError) as timeout:
            policybus.inbox_put("PIXEL9", IME_TABLE.read_text(), trial_mode=None, trial_ms=None, runner=phone, wait=0, sleep=lambda s: None)
        self.assertEqual(timeout.exception.code, "POLICY_INBOX_TIMEOUT")


class RoutingTest(unittest.TestCase):
    def test_haipro_live_finds_the_tool(self):
        module = haipro_hot._load_liveos_tool(REPO_ROOT, "policybus")
        self.assertTrue(callable(module.main))
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            try:
                code = haipro_hot.main(["live", "policybus", "--help"], repo_root=REPO_ROOT)
            except SystemExit as exc:
                code = exc.code
        self.assertEqual(code, 0, err.getvalue())
        self.assertIn("put", out.getvalue())


if __name__ == "__main__":
    unittest.main()

# SPDX-License-Identifier: Apache-2.0
"""PR FM-4: `haipro fusion saved` against a fake adb; no device, no network.

Covers list / get / read (chunked file pull) / add (text, link, staged file) / delete / translate over the root
app_process client, the Home Agent port through `content call` (entry state / apply / dismiss), argument checks,
the FUSION_GROUP_UNAVAILABLE refusal, and the `haipro fusion saved` entry in haipro_hot."""

from __future__ import annotations

import base64
import contextlib
import io
import json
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
from fusion.cli import feed, saved  # noqa: E402

SERIAL = "FAKE123"
JAR = "/data/local/agentos/hot/agentos-task-broker.jar"
ITEM = "s-0123456789abcdef"


class FakePhone:
    """`adb` stand-in: broker-jar probe, the app_process client, `content call`, push and the staging copy."""

    def __init__(self, answers=None, provider=None):
        self.answers = list(answers or [])
        self.requests = []
        self.scripts = []
        self.pushed = []
        self.provider = provider or {}

    def __call__(self, cmd, **kwargs):
        if cmd[:2] == ["adb", "devices"]:
            return subprocess.CompletedProcess(cmd, 0, f"List of devices attached\n{SERIAL}\tdevice\n", "")
        if cmd[:4] == ["adb", "-s", SERIAL, "push"]:
            self.pushed.append((cmd[4], cmd[5]))
            return subprocess.CompletedProcess(cmd, 0, "1 file pushed\n", "")
        assert cmd[:4] == ["adb", "-s", SERIAL, "shell"], cmd
        script = shlex.split(cmd[-1][len(feed._adb.ROOT_SH_C):])[0]
        self.scripts.append(script)
        if "pgrep -f org.agentos.lab.TaskBroker" in script:
            return subprocess.CompletedProcess(cmd, 0, JAR + "\n", "")
        if "app_process" in script:
            request = json.loads(base64.b64decode(script.split()[-1]))
            self.requests.append(request)
            answer = self.answers.pop(0) if self.answers else {"ok": False, "message": "FUSION_FAKE_EMPTY"}
            return subprocess.CompletedProcess(cmd, 0, json.dumps(answer) + "\n", "")
        if script.startswith("content call"):
            parts = shlex.split(script)
            method = parts[parts.index("--method") + 1]
            arg = json.loads(parts[parts.index("--arg") + 1])
            self.requests.append({"provider": method, "arg": arg})
            answer = self.provider.get(method, {"ok": False, "code": "UNAVAILABLE", "message": "Fusion Mode is not installed"})
            return subprocess.CompletedProcess(cmd, 0, "Result: Bundle[{result=" + json.dumps(answer) + "}]\n", "")
        if script.startswith("mkdir -p "):
            return subprocess.CompletedProcess(cmd, 0, "", "")
        raise AssertionError(f"unexpected script: {script}")


def ok(result):
    return {"ok": True, "result": result}


def run(argv, phone):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = saved.main(argv, runner=phone, env={})
    return code, out.getvalue(), err.getvalue()


class SavedCliTest(unittest.TestCase):
    def test_list_passes_query_kind_and_paging(self):
        phone = FakePhone([ok({"items": [], "offset": 5, "limit": 10, "hasMore": False, "notebook": "ok"})])
        code, out, _ = run(["list", "--query", "quiet", "--kind", "link", "--limit", "10", "--offset", "5"], phone)
        self.assertEqual(code, 0)
        self.assertEqual(phone.requests[0], {"action": "fusion/saved/list", "limit": 10, "offset": 5, "query": "quiet", "kind": "link"})
        self.assertEqual(json.loads(out)["notebook"], "ok")

    def test_list_limit_is_checked_before_the_phone(self):
        phone = FakePhone()
        code, _, err = run(["list", "--limit", "51"], phone)
        self.assertEqual(code, 2)
        self.assertIn("--limit", err)
        self.assertEqual(phone.requests, [])

    def test_get_and_delete_check_the_id(self):
        phone = FakePhone([ok({"id": ITEM, "text": "hi"}), ok({"id": ITEM, "deleted": True})])
        self.assertEqual(run(["get", ITEM], phone)[0], 0)
        self.assertEqual(run(["delete", ITEM], phone)[0], 0)
        self.assertEqual([r["action"] for r in phone.requests], ["fusion/saved/get", "fusion/saved/delete"])
        code, _, err = run(["get", "../etc"], FakePhone())
        self.assertEqual(code, 2)
        self.assertIn("not a saved item id", err)

    def test_read_pulls_every_chunk_of_a_file(self):
        data = bytes(range(256)) * 3
        chunks = [data[:300], data[300:600], data[600:]]
        answers, offset = [], 0
        for i, c in enumerate(chunks):
            answers.append(ok({"id": ITEM, "kind": "file", "offset": offset, "length": len(c), "size": len(data),
                               "eof": i == len(chunks) - 1, "base64": base64.b64encode(c).decode()}))
            offset += len(c)
        phone = FakePhone(answers)
        with tempfile.TemporaryDirectory() as tmp:
            out_file = pathlib.Path(tmp) / "x.bin"
            code, out, _ = run(["read", ITEM, "--out", str(out_file)], phone)
            self.assertEqual(code, 0)
            self.assertEqual(out_file.read_bytes(), data)
        self.assertEqual([r.get("offset") for r in phone.requests], [None, 300, 600])
        self.assertEqual(json.loads(out)["bytes"], len(data))

    def test_read_of_a_file_needs_out_and_text_prints(self):
        phone = FakePhone([ok({"id": ITEM, "kind": "file", "offset": 0, "length": 1, "size": 1, "eof": True, "base64": "AA=="})])
        self.assertEqual(run(["read", ITEM], phone)[0], 2)
        phone = FakePhone([ok({"id": ITEM, "kind": "text", "text": "字"})])
        code, out, _ = run(["read", ITEM], phone)
        self.assertEqual((code, json.loads(out)["text"]), (0, "字"))

    def test_add_text_link_and_a_staged_file(self):
        phone = FakePhone([ok({"item": {"id": ITEM}, "duplicate": False})] * 3)
        self.assertEqual(run(["add", "--text", "hello", "--note", "n"], phone)[0], 0)
        self.assertEqual(run(["add", "--url", "https://a.example", "--title", "A"], phone)[0], 0)
        with tempfile.TemporaryDirectory() as tmp:
            f = pathlib.Path(tmp) / "paper.pdf"
            f.write_bytes(b"%PDF")
            self.assertEqual(run(["add", "--file", str(f)], phone)[0], 0)
        adds = [r for r in phone.requests if r.get("action") == "fusion/saved/add"]
        self.assertEqual(adds[0], {"action": "fusion/saved/add", "kind": "text", "text": "hello", "note": "n"})
        self.assertEqual(adds[1], {"action": "fusion/saved/add", "kind": "link", "url": "https://a.example", "title": "A"})
        self.assertEqual(adds[2]["kind"], "file")
        self.assertTrue(adds[2]["path"].startswith(saved.STAGE_ROOT + "/cli-") and adds[2]["path"].endswith("/paper.pdf"))
        self.assertEqual(len(phone.pushed), 1)
        stage = [s for s in phone.scripts if s.startswith("mkdir -p ")][0]
        self.assertIn(saved.STAGE_ROOT, stage)
        self.assertIn("rm -f /data/local/tmp/fusion-saved-cli-", stage)

    def test_add_needs_something(self):
        self.assertEqual(run(["add", "--title", "x"], FakePhone())[0], 2)

    def test_translate_and_explain(self):
        phone = FakePhone([ok({"kind": "translate", "result": "你好"}), ok({"kind": "explain", "result": "…"})])
        self.assertEqual(run(["translate", "hello"], phone)[0], 0)
        self.assertEqual(run(["translate", "hello", "--explain"], phone)[0], 0)
        self.assertEqual([r["kind"] for r in phone.requests], ["translate", "explain"])

    def test_group_unavailable_is_a_clean_refusal(self):
        phone = FakePhone([{"ok": False, "message": "FUSION_GROUP_UNAVAILABLE"}])
        code, _, err = run(["list"], phone)
        self.assertEqual(code, 1)
        self.assertIn("not in this broker jar", err)
        phone = FakePhone([{"ok": False, "message": "SAVED_FULL"}])
        code, _, err = run(["add", "--text", "x"], phone)
        self.assertEqual(code, 1)
        self.assertIn("SAVED_FULL", err)

    def test_entry_goes_to_homes_agent_port(self):
        phone = FakePhone(provider={"fusion/state": ok({"entry": {"processText": True, "share": False, "open": None}}),
                                    "fusion/act": ok({"processText": True, "share": True, "changed": 1})})
        code, out, _ = run(["entry", "state"], phone)
        self.assertEqual((code, json.loads(out)["share"]), (0, False))
        code, out, _ = run(["entry", "apply"], phone)
        self.assertEqual(code, 0)
        self.assertEqual(phone.requests[-1], {"provider": "fusion/act", "arg": {"part": "entry", "action": "apply"}})
        code, _, err = run(["entry", "dismiss"], FakePhone())
        self.assertEqual(code, 1)
        self.assertIn("UNAVAILABLE", err)

    def test_cli_entry_through_haipro_hot(self):
        self.assertIn("saved", haipro_hot.fusion_tools(REPO_ROOT))
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
            try:
                code = haipro_hot.main(["fusion", "saved", "--help"], repo_root=REPO_ROOT)
            except SystemExit as done:  # argparse --help
                code = done.code
        self.assertEqual(code, 0)
        self.assertIn("haipro fusion saved", out.getvalue())


if __name__ == "__main__":
    unittest.main()

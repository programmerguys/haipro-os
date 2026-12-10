# SPDX-License-Identifier: Apache-2.0
"""PR B3: `haipro live hotpatch` (flavors/haipro/liveos/cli/hotpatch.py) against a fake adb that plays the phone's root
`app_process` client (default transport) or a fake broker socket behind `adb forward` (``--via forward``), the kit
build through build-evolve-kit.cjs, and the golden vectors regenerated with hot-bundle-publish.py."""

from __future__ import annotations

import base64
import contextlib
import io
import os
import re
import json
import pathlib
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import unittest

HAIPRO = pathlib.Path(__file__).resolve().parents[1]
REPO_ROOT = HAIPRO.parents[1]
FIXTURES = HAIPRO / "tests" / "fixtures" / "liveos-hotpatch"
sys.path.insert(0, str(HAIPRO / "ota"))
sys.path.insert(0, str(HAIPRO))
import haipro_hot  # noqa: E402
import otalib  # noqa: E402
from liveos.cli import _adb, hotpatch  # noqa: E402


class FakeBroker:
    """A TCP stand-in for the broker's native socket (what `adb forward` connects to): reads to EOF, answers once."""

    def __init__(self, answer):
        self.answer = answer
        self.requests = []
        self.server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.server.bind(("127.0.0.1", 0))
        self.server.listen(4)
        self.port = self.server.getsockname()[1]
        self.thread = threading.Thread(target=self._serve, daemon=True)
        self.thread.start()

    def _serve(self):
        while True:
            try:
                conn, _ = self.server.accept()
            except OSError:
                return
            with conn:
                data = b""
                while True:
                    chunk = conn.recv(65536)
                    if not chunk:
                        break
                    data += chunk
                request = json.loads(data)
                self.requests.append(request)
                answer = self.answer(request) if callable(self.answer) else self.answer
                conn.sendall(json.dumps(answer).encode())

    def close(self):
        self.server.close()


BROKER_JAR = "/system_ext/framework/agentos-task-broker.jar:/system/framework/x.jar"
CLIENT = re.compile(r"CLASSPATH=(\S+) (?:exec )?app_process /system/bin 'org\.agentos\.lab\.LivePolicyActions\$Client' (.+)$")


class FakeAdb:
    """adb with a direct-root shell: answers the broker-jar lookup, plays the app_process client (handing the decoded
    request to ``broker.answer``), keeps pushed files, and serves ``adb forward`` for the old transport."""

    def __init__(self, broker):
        self.broker = broker
        self.port = broker.port
        self.calls = []
        self.pushed = {}
        self.scripts = []

    def __call__(self, cmd, **kwargs):
        self.calls.append(cmd)
        if cmd[-3:-1] == ["forward", "tcp:0"]:
            return subprocess.CompletedProcess(cmd, 0, f"{self.port}\n", "")
        if "push" in cmd:
            self.pushed[cmd[-1]] = pathlib.Path(cmd[-2]).read_bytes()
            return subprocess.CompletedProcess(cmd, 0, "1 file pushed\n", "")
        if cmd[-2] == "shell" and cmd[-1].startswith(_adb.ROOT_SH_C):
            script = cmd[-1][len(_adb.ROOT_SH_C):].strip("'").replace("'\"'\"'", "'")
            self.scripts.append(script)
            if "pgrep -f org.agentos.lab.TaskBroker" in script:
                return subprocess.CompletedProcess(cmd, 0, BROKER_JAR + "\n", "")
            m = CLIENT.search(script)
            if m:
                arg = m.group(2)
                cat = re.fullmatch(r'"\$\(cat (\S+)\)"', arg)
                payload = self.pushed[cat.group(1)].decode() if cat else arg
                request = json.loads(base64.b64decode(payload))
                request["op"] = "haipro"  # the client sets it, as the Java client does
                self.broker.requests.append(request)
                answer = self.broker.answer(request) if callable(self.broker.answer) else self.broker.answer
                if answer is None:  # the client crashed before printing (no socket, wrong owner)
                    return subprocess.CompletedProcess(cmd, 1, "", "java.io.IOException: POLICY_BUS_FAILED: native socket owned by uid 2000")
                return subprocess.CompletedProcess(cmd, 0, "WARNING: linker noise\n" + json.dumps(answer) + "\n", "")
        return subprocess.CompletedProcess(cmd, 0, "", "")


def _main(argv, broker, env=None):
    adb = FakeAdb(broker)
    out = io.StringIO()
    original = hotpatch.run

    def run(args, **kwargs):
        return original(args, runner=adb, env=env if env is not None else {"HAIPRO_SERIAL": "pixel9"})

    hotpatch.run = run
    try:
        with contextlib.redirect_stdout(out):
            code = hotpatch.main(argv)
    finally:
        hotpatch.run = original
    return code, json.loads(out.getvalue() or "{}"), adb


class BrokerCallTest(unittest.TestCase):
    def test_status_goes_through_the_root_app_process_client(self):
        broker = FakeBroker({"ok": True, "result": {"enabled": True, "rollbackIndex": 7}})
        try:
            code, out, adb = _main(["status"], broker)
        finally:
            broker.close()
        self.assertEqual(code, 0, out)
        self.assertEqual(out["rollbackIndex"], 7)
        self.assertEqual(broker.requests, [{"op": "haipro", "action": "hotpatch/status"}])
        # no adb forward: that arrives as the shell uid, which NativeBridge refuses
        self.assertFalse([c for c in adb.calls if "forward" in c], adb.calls)
        client = [s for s in adb.scripts if "app_process" in s]
        self.assertEqual(len(client), 1)
        # the running broker's own jar (first CLASSPATH entry), through the uid-0-or-su prefix
        self.assertIn("CLASSPATH=/system_ext/framework/agentos-task-broker.jar exec app_process", client[0])
        self.assertTrue(all(c[-1].startswith(_adb.ROOT_SH_C) for c in adb.calls if c[-2:-1] == ["shell"]))

    def test_explicit_jar_skips_the_lookup_and_client_failure_is_a_transport_error(self):
        broker = FakeBroker(None)
        try:
            code, out, adb = _main(["status", "--broker-jar", "/data/local/tmp/b.jar"], broker)
        finally:
            broker.close()
        self.assertEqual((code, out["code"]), (2, "BROKER_CLIENT_FAILED"))
        self.assertIn("uid 2000", out["message"])
        self.assertFalse([s for s in adb.scripts if "pgrep" in s])
        self.assertIn("CLASSPATH=/data/local/tmp/b.jar", adb.scripts[0])

    def test_large_request_travels_as_a_pushed_file_and_huge_one_is_refused(self):
        broker = FakeBroker(lambda r: {"ok": True, "result": {"outcome": "committed", "bytes": len(r["modules"][0]["source"])}})
        try:
            with tempfile.TemporaryDirectory() as tmp:
                edit = pathlib.Path(tmp) / "big.module.js"
                edit.write_text("// @module src/big.ts\n" + "x" * 30000)
                code, out, adb = _main(["apply", str(edit)], broker)
                self.assertEqual(code, 0, out)
                self.assertGreater(out["bytes"], 30000)
                staged = [c[-1] for c in adb.calls if "push" in c]
                self.assertEqual(len(staged), 1)
                self.assertRegex(staged[0], r"^/data/local/tmp/haipro-hotpatch-[0-9a-f]{32}\.b64$")
                client = next(s for s in adb.scripts if "app_process" in s)
                self.assertIn(f"trap 'rm -f {staged[0]}' EXIT", client)
                edit.write_text("// @module src/huge.ts\n" + "x" * 100000)
                code, out, adb = _main(["apply", str(edit)], broker)
                self.assertEqual((code, out["code"]), (2, "BROKER_REQUEST_TOO_LARGE"))
                self.assertFalse([s for s in adb.scripts if "app_process" in s])
        finally:
            broker.close()

    def test_via_forward_keeps_the_old_transport_and_removes_it(self):
        broker = FakeBroker({"ok": True, "result": {"enabled": True, "rollbackIndex": 7}})
        try:
            code, out, adb = _main(["--via", "forward", "status"], broker)
        finally:
            broker.close()
        self.assertEqual(code, 0)
        self.assertEqual(out["rollbackIndex"], 7)
        self.assertEqual(broker.requests, [{"op": "haipro", "action": "hotpatch/status"}])
        self.assertEqual(adb.calls[0], ["adb", "-s", "pixel9", "forward", "tcp:0", "localabstract:taku-agent-native"])
        self.assertEqual(adb.calls[-1], ["adb", "-s", "pixel9", "forward", "--remove", f"tcp:{broker.port}"])

    def test_apply_sends_sources_keys_removals_and_waits_long_enough(self):
        broker = FakeBroker(lambda r: {"ok": True, "result": {"outcome": "committed", "commitMs": 231.5}})
        try:
            with tempfile.TemporaryDirectory() as tmp:
                edit = pathlib.Path(tmp) / "feed.module.js"
                shutil.copy(FIXTURES / "edits" / "feed-color.module.js", edit)
                code, out, _ = _main(["apply", str(edit), "--remove", "src/lazy.ts", "--note", "orange", "--wait-ms", "4000"], broker)
        finally:
            broker.close()
        self.assertEqual(code, 0)
        self.assertEqual(out["outcome"], "committed")
        request = broker.requests[0]
        self.assertEqual(request["action"], "hotpatch/apply")
        self.assertEqual(request["modules"][0]["key"], "src/minusone/Feed.tsx")
        self.assertIn("'#FF5A1F'", request["modules"][0]["source"])
        self.assertEqual(request["remove"], ["src/lazy.ts"])
        self.assertEqual((request["note"], request["waitMs"]), ("orange", 4000))

    def test_a_refusal_keeps_the_broker_code(self):
        broker = FakeBroker({"ok": False, "message": "HOTPATCH_DEP_UNKNOWN: src/App.tsx depends on src/x.ts"})
        try:
            code, out, _ = _main(["reset"], broker)
        finally:
            broker.close()
        self.assertEqual(code, 1)
        self.assertEqual(out["code"], "HOTPATCH_DEP_UNKNOWN")
        broker = FakeBroker({"ok": False, "message": "The native interface cannot complete this operation right now"})
        try:
            code, out, _ = _main(["enable"], broker)
        finally:
            broker.close()
        self.assertEqual((code, out["code"]), (1, "BROKER_REFUSED"))

    def test_get_writes_the_source_to_a_file(self):
        broker = FakeBroker({"ok": True, "result": {"key": "src/a.ts", "source": "// @module src/a.ts\nx\n", "origin": "kit"}})
        try:
            with tempfile.TemporaryDirectory() as tmp:
                target = pathlib.Path(tmp) / "a.module.js"
                code, out, _ = _main(["get", "src/a.ts", "--out", str(target)], broker)
                self.assertEqual(target.read_text(), "// @module src/a.ts\nx\n")
        finally:
            broker.close()
        self.assertEqual((code, out["origin"], "source" in out), (0, "kit", False))

    def test_kit_push_stages_installs_and_cleans_up(self):
        broker = FakeBroker({"ok": True, "result": {"baseBuildId": "hp-fixture-base", "modules": 7}})
        try:
            code, out, adb = _main(["kit", "push", "--zip", str(FIXTURES / "kit.zip")], broker)
        finally:
            broker.close()
        self.assertEqual(code, 0)
        push = next(c for c in adb.calls if "push" in c)
        remote = push[-1]
        self.assertRegex(remote, r"^/data/local/tmp/haipro-evolve-kit-[0-9a-f]{32}\.zip$")
        self.assertEqual(broker.requests[0], {"op": "haipro", "action": "hotpatch/kit/install", "path": remote})
        self.assertIn(["adb", "-s", "pixel9", "shell", "rm", "-f", remote], adb.calls)
        self.assertEqual(out["pushedBytes"], (FIXTURES / "kit.zip").stat().st_size)

    def test_transport_failures_and_usage(self):
        def no_forward(cmd, **kwargs):
            return subprocess.CompletedProcess(cmd, 1, "", "error: no devices/emulators found")
        with self.assertRaises(_adb.AdbError) as caught:
            hotpatch.broker_call("x", "hotpatch/status", runner=no_forward, via="forward")
        self.assertEqual(caught.exception.code, "ADB_FORWARD_FAILED")
        with self.assertRaises(_adb.AdbError) as caught:
            hotpatch.broker_call("x", "hotpatch/status", runner=no_forward, jar="/j.jar")
        self.assertEqual(caught.exception.code, "BROKER_CLIENT_FAILED")
        broker = FakeBroker({"ok": True, "result": {}})
        try:
            code, out, _ = _main(["apply"], broker)
        finally:
            broker.close()
        self.assertEqual((code, out["code"]), (2, "USAGE"))
        self.assertEqual(hotpatch.module_key("// @module src/a b.ts  \nbody"), "src/a b.ts")
        with self.assertRaises(ValueError):
            hotpatch.module_key("var x")


@unittest.skipUnless(shutil.which("node"), "node is needed for build-evolve-kit.cjs")
class KitBuildTest(unittest.TestCase):
    def test_kit_build_calls_the_node_builder(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = hotpatch.main(["kit", "build", "--base", str(FIXTURES / "base"), "--build-id", "hp-fixture-base",
                                      "--out", str(pathlib.Path(tmp) / "kit"), "--zip", str(pathlib.Path(tmp) / "kit.zip")])
            result = json.loads(out.getvalue())
            self.assertEqual(code, 0, result)
            self.assertEqual((result["modules"], result["baseBuildId"]), (7, "hp-fixture-base"))
            for module in sorted((FIXTURES / "kit" / "modules").iterdir()):
                self.assertEqual((pathlib.Path(tmp) / "kit" / "modules" / module.name).read_bytes(), module.read_bytes())

    def test_haipro_live_routes_to_the_tool(self):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = haipro_hot.main(["live", "hotpatch", "kit", "build", "--base", str(FIXTURES / "missing"), "--build-id", "x1",
                                    "--out", tempfile.mkdtemp()], repo_root=REPO_ROOT)
        self.assertEqual(code, 1)
        self.assertEqual(json.loads(out.getvalue())["code"], "KIT_BUILD_FAILED")


@unittest.skipUnless(shutil.which("node") and otalib.openssl_binary(), "node and an Ed25519 openssl regenerate the vectors")
class GoldenVectorsTest(unittest.TestCase):
    def test_vectors_regenerate_identically_with_the_python_publisher(self):
        proc = subprocess.run([sys.executable, str(FIXTURES / "generate.py"), "--check"], capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertTrue(json.loads(proc.stdout)["ok"])


class GoldenShapeTest(unittest.TestCase):
    def test_manifests_verify_with_the_python_verifier_rules(self):
        trust = json.loads((FIXTURES / "trust.json").read_text())
        for name in ("overlay", "reset"):
            envelope = json.loads((FIXTURES / "signed" / name / "manifest.json").read_text())
            payload = json.loads(envelope["payload"])
            self.assertEqual(envelope["signature"]["keyId"], trust["keys"][0]["keyId"])
            self.assertEqual(envelope["payload"], (FIXTURES / "signed" / name / "payload.json").read_text())
            self.assertEqual(envelope["payload"], json.dumps(payload, sort_keys=True, separators=(",", ":")))
        overlay = json.loads(json.loads((FIXTURES / "signed" / "overlay" / "manifest.json").read_text())["payload"])
        self.assertEqual([layer["file"] for layer in overlay["layers"]], ["vendor.hbc", "overlay.hbc", "app.hbc"])
        self.assertEqual({p["codec"] for p in overlay["patches"]}, {"reuse"})


if __name__ == "__main__":
    unittest.main()

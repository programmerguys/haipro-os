# SPDX-License-Identifier: Apache-2.0
"""PR B3: `haipro live hotpatch` (flavors/haipro/liveos/cli/hotpatch.py) against a fake adb and a fake broker socket,
the kit build through build-evolve-kit.cjs, and the golden vectors regenerated with hot-bundle-publish.py."""

from __future__ import annotations

import contextlib
import io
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


class FakeAdb:
    def __init__(self, port):
        self.port = port
        self.calls = []

    def __call__(self, cmd, **kwargs):
        self.calls.append(cmd)
        if cmd[-3:-1] == ["forward", "tcp:0"]:
            return subprocess.CompletedProcess(cmd, 0, f"{self.port}\n", "")
        return subprocess.CompletedProcess(cmd, 0, "", "")


def _main(argv, broker, env=None):
    adb = FakeAdb(broker.port)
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
    def test_status_goes_through_adb_forward_and_removes_it(self):
        broker = FakeBroker({"ok": True, "result": {"enabled": True, "rollbackIndex": 7}})
        try:
            code, out, adb = _main(["status"], broker)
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
            hotpatch.broker_call("x", "hotpatch/status", runner=no_forward)
        self.assertEqual(caught.exception.code, "ADB_FORWARD_FAILED")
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

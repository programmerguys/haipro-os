"""Host tests for flavors/haipro/bridge/haipro-node-bridge.py (standard library only)."""
import importlib.util
import json
import os
import pathlib
import shlex
import stat
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)

# Test-only shared secret (32 characters). Real secrets live in owner-only files.
SECRET = b"0123456789abcdef0123456789abcdef"
NOW = 1_800_000_000


def signed_headers(method, path, body, now=NOW, node="mac-mini", secret=SECRET):
    timestamp = str(now)
    return {"X-HaiPro-Node": node, "X-HaiPro-Timestamp": timestamp,
            "X-HaiPro-Signature": bridge.signature(secret, timestamp, method, path, body)}


def dispatch_body(task="echo", task_input=None, task_id="rt_0123456789abcdef01234567", node="mac-mini"):
    return json.dumps({"eventId": task_id, "taskId": task_id, "node": node, "task": task,
                       "input": task_input if task_input is not None else {"text": "hello"}, "issuedAt": NOW * 1000}).encode("utf-8")


class Recorder:
    def __init__(self):
        self.requests = []

    def deliver(self, request):
        self.requests.append(request)
        return "recorded"


class SignatureTests(unittest.TestCase):
    def test_shared_vector_matches_java(self):
        # Same vector as HaiproRemoteBridgeTest.signatures(): both sides must agree byte for byte.
        body = b'{"eventId":"evt-00000001","kind":"event","topic":"demo"}'
        self.assertEqual(bridge.signature(SECRET, "1700000000", "POST", "/v1/ingest", body),
                         "v1=7126f242a211ac29f1201d8a5d0ec434a8476a15af8ff885ba2a5adc277c8774")

    def test_verify_window_and_tampering(self):
        body = b"{}"
        good = bridge.signature(SECRET, str(NOW), "POST", "/v1/tasks/dispatch", body)
        bridge.verify(SECRET, str(NOW), good, "POST", "/v1/tasks/dispatch", body, NOW + 300)
        cases = [
            (str(NOW), good, "/v1/tasks/dispatch", body, NOW + 301, "TIMESTAMP_SKEW"),
            (str(NOW), good, "/v1/tasks/dispatch", body, NOW - 301, "TIMESTAMP_SKEW"),
            ("abc", good, "/v1/tasks/dispatch", body, NOW, "TIMESTAMP_INVALID"),
            (str(NOW), good, "/v1/ingest", body, NOW, "SIGNATURE_INVALID"),
            (str(NOW), good, "/v1/tasks/dispatch", b'{"x":1}', NOW, "SIGNATURE_INVALID"),
            (str(NOW), "", "/v1/tasks/dispatch", body, NOW, "SIGNATURE_INVALID"),
        ]
        for timestamp, given, path, data, now, code in cases:
            with self.assertRaises(bridge.BridgeError) as raised:
                bridge.verify(SECRET, timestamp, given, "POST", path, data, now)
            self.assertEqual(raised.exception.code, code)

    def test_secret_sources(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "node.key"
            path.write_text(SECRET.decode() + "\n", encoding="utf-8")
            os.chmod(str(path), 0o644)
            with self.assertRaises(bridge.BridgeError) as raised:
                bridge.load_secret(str(path))
            self.assertEqual(raised.exception.code, "SECRET_PERMISSIONS")
            os.chmod(str(path), 0o600)
            self.assertEqual(bridge.load_secret(str(path)), SECRET)
            path.write_text("short", encoding="utf-8")
            with self.assertRaises(bridge.BridgeError) as raised:
                bridge.load_secret(str(path))
            self.assertEqual(raised.exception.code, "SECRET_WEAK")
        self.assertEqual(bridge.load_secret(None, {"HAIPRO_NODE_SECRET": SECRET.decode()}), SECRET)
        with self.assertRaises(bridge.BridgeError) as raised:
            bridge.load_secret(None, {})
        self.assertEqual(raised.exception.code, "SECRET_MISSING")

    def test_replay_guard_expires_after_window(self):
        now = [NOW]
        guard = bridge.ReplayGuard(lambda: now[0])
        self.assertTrue(guard.accept("evt-00000001"))
        self.assertFalse(guard.accept("evt-00000001"))
        now[0] += bridge.SEEN_RETAIN_SECONDS + 1
        self.assertTrue(guard.accept("evt-00000001"))


class NodeTests(unittest.TestCase):
    def node(self, tasks=("echo", "notes.search"), **kwargs):
        self.recorder = Recorder()
        return bridge.Node("mac-mini", SECRET, list(tasks), self.recorder, clock=lambda: NOW, **kwargs)

    def test_dispatch_runs_task_and_signs_receipt(self):
        node = self.node()
        body = dispatch_body()
        status, payload = node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, body), body, background=False)
        self.assertEqual((status, payload["accepted"], payload["taskId"]), (202, True, "rt_0123456789abcdef01234567"))
        request = self.recorder.requests[0]
        self.assertEqual(request["nodeId"], "mac-mini")
        bridge.verify(SECRET, request["timestamp"], request["signature"], "POST", bridge.INGEST_PATH, request["body"].encode("utf-8"), NOW)
        receipt = json.loads(request["body"])
        self.assertEqual((receipt["kind"], receipt["status"], receipt["taskId"], receipt["summary"]),
                         ("receipt", "completed", "rt_0123456789abcdef01234567", "hello"))
        self.assertNotIn(SECRET.decode(), json.dumps(request))
        # A replayed dispatch is acknowledged but never runs twice.
        status, payload = node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, body), body, background=False)
        self.assertEqual((status, payload.get("duplicate")), (200, True))
        self.assertEqual(len(self.recorder.requests), 1)
        result = node.status(signed_headers("GET", "/v1/tasks/rt_0123456789abcdef01234567", b""), "rt_0123456789abcdef01234567")
        self.assertEqual((result["status"], result["delivery"]), ("completed", "recorded"))

    def test_dispatch_refusals(self):
        node = self.node()
        cases = [
            (dispatch_body(task="shell.write"), None, 403, "TASK_NOT_ALLOWED"),
            (dispatch_body(task_id="../etc"), None, 400, "TASK_ID_INVALID"),
            (dispatch_body(node="linux-box"), None, 401, "NODE_MISMATCH"),
            (dispatch_body(task_input=["x"]), None, 400, "INPUT_INVALID"),
        ]
        for body, headers, status, code in cases:
            with self.assertRaises(bridge.BridgeError) as raised:
                node.dispatch(headers or signed_headers("POST", bridge.DISPATCH_PATH, body), body, background=False)
            self.assertEqual((raised.exception.status, raised.exception.code), (status, code))
        body = dispatch_body()
        forged = signed_headers("POST", bridge.DISPATCH_PATH, body, secret=b"another-secret-another-secret-xx")
        skewed = signed_headers("POST", bridge.DISPATCH_PATH, body, now=NOW - 600)
        wrong_node = signed_headers("POST", bridge.DISPATCH_PATH, body, node="linux-box")
        for headers, code in ((forged, "SIGNATURE_INVALID"), (skewed, "TIMESTAMP_SKEW"), (wrong_node, "NODE_MISMATCH")):
            with self.assertRaises(bridge.BridgeError) as raised:
                node.dispatch(headers, body, background=False)
            self.assertEqual((raised.exception.status, raised.exception.code), (401, code))
        self.assertEqual(self.recorder.requests, [])
        with self.assertRaises(bridge.BridgeError):
            bridge.Node("mac-mini", SECRET, ["rm.everything"], Recorder())
        with self.assertRaises(bridge.BridgeError):
            bridge.Node("mac-mini", SECRET, ["command.run"], Recorder())

    def test_notes_search_stays_inside_notes_dir(self):
        with tempfile.TemporaryDirectory() as tmp:
            notes, outside = pathlib.Path(tmp) / "notes", pathlib.Path(tmp) / "outside"
            notes.mkdir()
            outside.mkdir()
            (notes / "contracts.md").write_text("# Draft\nThe contract draft is v3\n", encoding="utf-8")
            (outside / "secret.md").write_text("contract draft hidden\n", encoding="utf-8")
            os.symlink(str(outside / "secret.md"), str(notes / "link.md"))
            node = self.node(notes_dir=str(notes))
            body = dispatch_body(task="notes.search", task_input={"query": "contract draft"})
            node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, body), body, background=False)
            receipt = json.loads(self.recorder.requests[0]["body"])
            self.assertEqual(receipt["status"], "completed")
            self.assertEqual([m["file"] for m in receipt["data"]["matches"]], ["contracts.md"])
            self.assertEqual(receipt["data"]["matches"][0]["line"], 2)

    def test_command_run_only_named_argv(self):
        commands = {"py-version": [sys.executable, "-c", "print('ok')"]}
        node = self.node(tasks=("command.run",), commands=commands)
        body = dispatch_body(task="command.run", task_input={"name": "py-version"})
        node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, body), body, background=False)
        receipt = json.loads(self.recorder.requests[0]["body"])
        self.assertEqual((receipt["status"], receipt["data"]["stdout"].strip()), ("completed", "ok"))
        body = dispatch_body(task="command.run", task_input={"name": "rm -rf /"}, task_id="rt_0123456789abcdef01234568")
        node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, body), body, background=False)
        receipt = json.loads(self.recorder.requests[1]["body"])
        self.assertEqual((receipt["status"], receipt["summary"]), ("failed", "COMMAND_NOT_ALLOWED"))
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "commands.json"
            path.write_text(json.dumps({"bad": "ls -la"}), encoding="utf-8")
            with self.assertRaises(bridge.BridgeError):
                bridge.load_commands(str(path))
            path.write_text(json.dumps({"relative": ["ls"]}), encoding="utf-8")
            with self.assertRaises(bridge.BridgeError):
                bridge.load_commands(str(path))


class DeliveryTests(unittest.TestCase):
    def test_outbox_files_are_owner_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            outbox = pathlib.Path(tmp) / "outbox"
            request = bridge.ingest_request("mac-mini", SECRET, {"eventId": "evt-00000002", "kind": "event", "topic": "demo"}, NOW)
            where = bridge.Deliverer("outbox", outbox).deliver(request)
            self.assertEqual(stat.S_IMODE(os.stat(where).st_mode), 0o600)
            self.assertEqual(stat.S_IMODE(os.stat(str(outbox)).st_mode), 0o700)
            self.assertEqual(json.loads(pathlib.Path(where).read_text(encoding="utf-8")), request)

    def test_adb_command_round_trips_through_the_remote_shell(self):
        event = bridge.connector_event("mac-mini", "mail.vip", "Quote's \"here\" $HOME", {"count": 2}, "evt-mail-0001")
        request = bridge.ingest_request("mac-mini", SECRET, event, NOW)
        argv = bridge.adb_command(request, "SERIAL1")
        self.assertEqual(argv[:4], ["adb", "-s", "SERIAL1", "shell"])
        remote = shlex.split(argv[4])
        self.assertEqual(remote[:6], ["content", "call", "--uri", bridge.OPEN_ACCESS_URI, "--method", "remote/ingest"])
        relayed = json.loads(remote[7])
        self.assertEqual(relayed, request)
        bridge.verify(SECRET, relayed["timestamp"], relayed["signature"], "POST", bridge.INGEST_PATH, relayed["body"].encode("utf-8"), NOW)
        calls = []

        def runner(argv, **kwargs):
            calls.append(argv)
            return type("Done", (), {"returncode": 0, "stdout": 'Result: Bundle[{result={"ok":true}}]'})()
        self.assertEqual(bridge.Deliverer("adb", serial="SERIAL1", runner=runner).deliver(request), "adb")
        self.assertEqual(calls[0], argv)

        def failing(argv, **kwargs):
            return type("Done", (), {"returncode": 0, "stdout": 'Result: Bundle[{result={"ok":false,"error":{}}}]'})()
        with self.assertRaises(bridge.BridgeError):
            bridge.Deliverer("adb", runner=failing).deliver(request)

    def test_connector_event_validation(self):
        with self.assertRaises(bridge.BridgeError):
            bridge.connector_event("mac-mini", "Bad Topic", "", {})
        with self.assertRaises(bridge.BridgeError):
            bridge.connector_event("mac-mini", "mail", "", [])
        self.assertTrue(bridge.connector_event("mac-mini", "mail", "", {})["eventId"].startswith("evt-"))


class HttpTests(unittest.TestCase):
    def test_http_endpoints(self):
        recorder = Recorder()
        node = bridge.Node("mac-mini", SECRET, ["echo"], recorder)
        server = bridge.http.server.ThreadingHTTPServer(("localhost", 0), bridge.make_handler(node))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        base = "http://localhost:{}".format(server.server_address[1])
        try:
            with urllib.request.urlopen(base + "/health", timeout=5) as response:
                self.assertEqual(json.loads(response.read()), {"ok": True, "node": "mac-mini", "tasks": ["echo"], "version": 1,
                                                               "eventQueue": False, "templates": 0})
            import time
            body = dispatch_body()
            request = urllib.request.Request(base + bridge.DISPATCH_PATH, data=body, method="POST",
                                             headers=dict(signed_headers("POST", bridge.DISPATCH_PATH, body, now=int(time.time())), **{"Content-Type": "application/json"}))
            with urllib.request.urlopen(request, timeout=5) as response:
                self.assertEqual(response.status, 202)
            for _ in range(100):
                if recorder.requests:
                    break
                time.sleep(0.02)
            self.assertEqual(json.loads(recorder.requests[0]["body"])["status"], "completed")
            forged = urllib.request.Request(base + bridge.DISPATCH_PATH, data=body, method="POST",
                                            headers={"X-HaiPro-Timestamp": str(int(time.time())), "X-HaiPro-Signature": "v1=00"})
            with self.assertRaises(urllib.error.HTTPError) as raised:
                urllib.request.urlopen(forged, timeout=5)
            self.assertEqual(raised.exception.code, 401)
            raised.exception.close()
            status = urllib.request.Request(base + "/v1/tasks/rt_0123456789abcdef01234567",
                                            headers=signed_headers("GET", "/v1/tasks/rt_0123456789abcdef01234567", b"", now=int(time.time())))
            with urllib.request.urlopen(status, timeout=5) as response:
                self.assertEqual(json.loads(response.read())["status"], "completed")
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()

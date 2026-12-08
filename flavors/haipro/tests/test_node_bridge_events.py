"""Host tests for the Phase 4 node bridge: durable cursor queue, signed pull and emit, template executor."""
import importlib.util
import json
import os
import pathlib
import stat
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_events", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)

# Test-only shared secret (32 characters). Real secrets live in owner-only files.
SECRET = b"0123456789abcdef0123456789abcdef"
NOW = 1_800_000_000
TASK_ID = "rt_0123456789abcdef01234567"


def signed_headers(method, path, body, now=NOW, node="mac-mini"):
    timestamp = str(now)
    return {"X-HaiPro-Node": node, "X-HaiPro-Timestamp": timestamp,
            "X-HaiPro-Signature": bridge.signature(SECRET, timestamp, method, path, body)}


def dispatch_body(task="template.run", task_input=None, task_id=TASK_ID):
    return json.dumps({"eventId": task_id, "taskId": task_id, "node": "mac-mini", "task": task,
                       "input": task_input if task_input is not None else {}, "issuedAt": NOW * 1000}).encode("utf-8")


def event(n, topic="mail.vip", size=0):
    return {"eventId": "evt-{:08d}".format(n), "kind": "event", "node": "mac-mini", "topic": topic, "summary": "x" * size}


def pull(node, after, limit=50, now=NOW):
    path = "{}?after={}&limit={}".format(bridge.EVENTS_PATH, after, limit)
    envelope = node.events(signed_headers("GET", path, b"", now), path)
    # The phone's check: the whole answer is signed with method RESPONSE over the same path.
    bridge.verify(SECRET, envelope["timestamp"], envelope["signature"], bridge.RESPONSE_METHOD, path,
                  envelope["payload"].encode("utf-8"), now)
    return json.loads(envelope["payload"])


class Temp(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.temp.name).resolve()

    def tearDown(self):
        self.temp.cleanup()

    def queue(self, retain=10_000):
        queue = bridge.EventQueue(self.root / "state" / "events.sqlite3", retain, clock=lambda: NOW)
        self.addCleanup(queue.close)
        return queue


class QueueTests(Temp):
    def test_sequence_idempotence_and_restart(self):
        queue = self.queue()
        self.assertEqual(queue.append(event(1)), (1, False))
        self.assertEqual(queue.append(event(2)), (2, False))
        self.assertEqual(queue.append(event(1)), (1, True))
        self.assertEqual(stat.S_IMODE(os.stat(str(queue.path)).st_mode), 0o600)
        self.assertEqual(stat.S_IMODE(os.stat(str(queue.path.parent)).st_mode), 0o700)
        queue.close()
        reopened = self.queue()
        self.assertEqual(reopened.head(), 2)
        self.assertEqual(reopened.append(event(3)), (3, False))
        rows, head = reopened.page(1, 10)
        self.assertEqual(([seq for seq, _ in rows], head), ([2, 3], 3))

    def test_pruning_never_reuses_sequence_numbers(self):
        queue = self.queue(retain=100)
        for n in range(1, 151):
            queue.append(event(n))
        rows, head = queue.page(0, 100)
        self.assertEqual((rows[0][0], head), (51, 150))
        queue.db.execute("DELETE FROM events")
        self.assertEqual(queue.head(), 150)
        self.assertEqual(queue.append(event(999)), (151, False))

    def test_oversized_event_refused(self):
        with self.assertRaises(bridge.BridgeError) as raised:
            self.queue().append(event(1, size=bridge.MAX_EVENT_BYTES))
        self.assertEqual(raised.exception.code, "EVENT_TOO_LARGE")


class PullTests(Temp):
    def node(self, **kwargs):
        return bridge.Node("mac-mini", SECRET, ["echo"], bridge.Deliverer("queue"), clock=lambda: NOW, queue=self.queue(), **kwargs)

    def test_signed_pages_with_cursor(self):
        node = self.node()
        for n in range(1, 6):
            node.queue.append(event(n))
        page = pull(node, 0, 2)
        self.assertEqual((page["node"], page["after"], page["nextCursor"], page["head"]), ("mac-mini", 0, 2, 5))
        self.assertEqual([e["seq"] for e in page["events"]], [1, 2])
        for item in page["events"]:
            # Each event is a ready remote/ingest request, signed at serve time.
            bridge.verify(SECRET, item["timestamp"], item["signature"], "POST", bridge.INGEST_PATH, item["body"].encode("utf-8"), NOW)
        page = pull(node, page["nextCursor"], 50)
        self.assertEqual(([e["seq"] for e in page["events"]], page["nextCursor"]), ([3, 4, 5], 5))
        page = pull(node, 5)
        self.assertEqual((page["events"], page["nextCursor"], page["head"]), ([], 5, 5))
        # A phone ahead of a wiped queue sees head < after (it reports REMOTE_EVENTS_CURSOR_AHEAD).
        page = pull(node, 9)
        self.assertEqual((page["nextCursor"], page["head"]), (9, 5))

    def test_page_byte_budget(self):
        node = self.node()
        for n in range(1, 11):
            node.queue.append(event(n, size=10_000))
        page = pull(node, 0, 100)
        self.assertLess(len(json.dumps(page)), 64 * 1024)
        self.assertEqual(page["nextCursor"], page["events"][-1]["seq"])
        self.assertLess(page["nextCursor"], 10)

    def test_refusals(self):
        node = self.node()
        path = bridge.EVENTS_PATH + "?after=0&limit=10"
        with self.assertRaises(bridge.BridgeError) as raised:
            node.events({"X-HaiPro-Timestamp": str(NOW), "X-HaiPro-Signature": "v1=00"}, path)
        self.assertEqual(raised.exception.code, "SIGNATURE_INVALID")
        # The cursor is part of the signature: a relay cannot move it.
        with self.assertRaises(bridge.BridgeError) as raised:
            node.events(signed_headers("GET", path, b""), bridge.EVENTS_PATH + "?after=5&limit=10")
        self.assertEqual(raised.exception.code, "SIGNATURE_INVALID")
        for bad in ("?after=-1&limit=5", "?limit=5&after=0", "?after=0&limit=500", "?after=0&limit=0", "?after=0&x=1"):
            with self.assertRaises(bridge.BridgeError) as raised:
                node.events(signed_headers("GET", bridge.EVENTS_PATH + bad, b""), bridge.EVENTS_PATH + bad)
            self.assertEqual(raised.exception.code, "QUERY_INVALID", bad)
        plain = bridge.Node("mac-mini", SECRET, ["echo"], bridge.Deliverer("none"), clock=lambda: NOW)
        with self.assertRaises(bridge.BridgeError) as raised:
            plain.events(signed_headers("GET", path, b""), path)
        self.assertEqual(raised.exception.code, "QUEUE_DISABLED")
        with self.assertRaises(bridge.BridgeError) as raised:
            bridge.Node("mac-mini", SECRET, ["echo"], bridge.Deliverer("queue"))
        self.assertEqual(raised.exception.code, "QUEUE_REQUIRED")

    def test_response_signature_vector_matches_java(self):
        # Same vector as HaiproConnectTest: both sides must agree on the signed poll answer.
        self.assertEqual(bridge.signature(SECRET, "1700000000", "RESPONSE", "/v1/events?after=0&limit=50", b'{"events":[]}'),
                         "v1=129a6e355350f4f319007688b91ed654e61ff6df6710e5ddee607c65b374925a")

    def test_ambient_event(self):
        node = self.node()
        data = bridge.ambient_data("quota", category="subscription", title="Model quota at 90%", priority="high",
                                   dedupe_key="wk90", metadata={"percent": 90})
        self.assertEqual(data, {"source": "quota", "priority": "high", "category": "subscription", "title": "Model quota at 90%",
                                "dedupeKey": "wk90", "metadata": {"percent": 90}})
        body, headers = bridge.emit_request("mac-mini", SECRET, bridge.AMBIENT_TOPIC, data["title"], data, now=NOW)
        self.assertTrue(node.emit(headers, body)["queued"])
        stored = json.loads(node.queue.page(0, 5)[0][0][1])
        self.assertEqual((stored["topic"], stored["data"]["source"], stored["data"]["priority"]), ("ambient.event", "quota", "high"))
        self.assertEqual(bridge.ambient_data(summary="Render finished")["source"], "mac_bridge")
        for kwargs, code in (({"source": "ambient", "title": "x"}, "AMBIENT_SOURCE_INVALID"),
                             ({"source": "Bad", "title": "x"}, "AMBIENT_SOURCE_INVALID"),
                             ({"title": "x", "priority": "critical"}, "AMBIENT_PRIORITY_INVALID"),
                             ({}, "AMBIENT_EVENT_EMPTY"),
                             ({"title": "x", "dedupe_key": "has space"}, "AMBIENT_DEDUPE_KEY_INVALID"),
                             ({"title": "x", "metadata": {"nested": {}}}, "AMBIENT_METADATA_INVALID")):
            with self.assertRaises(bridge.BridgeError) as raised:
                bridge.ambient_data(**kwargs)
            self.assertEqual(raised.exception.code, code)

    def test_emit(self):
        node = self.node()
        body, headers = bridge.emit_request("mac-mini", SECRET, "github.pr", "Review requested", {"number": 5}, now=NOW)
        first = node.emit(headers, body)
        self.assertEqual((first["queued"], first["seq"], first["duplicate"]), (True, 1, False))
        # A replayed request (no explicit ID) stays one event: the ID derives from its signature.
        self.assertEqual(node.emit(headers, body), dict(first, duplicate=True))
        body2, headers2 = bridge.emit_request("mac-mini", SECRET, "github.pr", "Review requested", {"number": 5}, "evt-github-0005", now=NOW)
        self.assertEqual(node.emit(headers2, body2)["seq"], 2)
        self.assertTrue(node.emit(*reversed(bridge.emit_request("mac-mini", SECRET, "github.pr", "again", {}, "evt-github-0005", now=NOW)))["duplicate"])
        stored = json.loads(node.queue.page(0, 5)[0][0][1])
        self.assertEqual((stored["kind"], stored["node"], stored["topic"], stored["data"]), ("event", "mac-mini", "github.pr", {"number": 5}))
        cases = [
            (json.dumps({"topic": "Bad Topic"}).encode(), "TOPIC_INVALID"),
            (json.dumps({"topic": "mail", "data": [1]}).encode(), "DATA_INVALID"),
            (json.dumps({"topic": "mail", "kind": "receipt"}).encode(), "BODY_INVALID"),
            (json.dumps({"topic": "mail", "data": {"blob": "x" * 20_000}}).encode(), "EVENT_TOO_LARGE"),
            (b"not json", "BODY_INVALID"),
        ]
        for raw, code in cases:
            with self.assertRaises(bridge.BridgeError) as raised:
                node.emit(signed_headers("POST", bridge.EMIT_PATH, raw), raw)
            self.assertEqual(raised.exception.code, code)
        with self.assertRaises(bridge.BridgeError) as raised:
            node.emit(signed_headers("POST", bridge.DISPATCH_PATH, body), body)
        self.assertEqual(raised.exception.code, "SIGNATURE_INVALID")


class TemplateTests(Temp):
    def write_templates(self, templates, mode=0o600):
        path = self.root / "templates.json"
        path.write_text(json.dumps({"schema": bridge.TEMPLATE_SCHEMA, "templates": templates}))
        os.chmod(str(path), mode)
        return str(path)

    def setUp(self):
        super().setUp()
        self.work = self.root / "work"
        (self.work / "sub").mkdir(parents=True)
        (self.root / "outside").mkdir()
        os.symlink(str(self.root / "outside"), str(self.work / "escape"))

    def template(self, code, **extra):
        return dict({"enabled": True, "argv": [sys.executable, "-c", code], "allowedCwds": [str(self.work)],
                     "timeoutSeconds": 20, "maxOutputBytes": 4096}, **extra)

    def node(self, templates, max_running=0):
        return bridge.Node("mac-mini", SECRET, ["echo", "template.run"], bridge.Deliverer("queue"), clock=lambda: NOW,
                           queue=self.queue(), templates=bridge.load_templates(self.write_templates(templates)), max_running=max_running)

    def receipts(self, node):
        return [json.loads(body) for _, body in node.queue.page(0, 100)[0]]

    def test_loading_rules(self):
        self.assertEqual(bridge.load_templates(None), {})
        loaded = bridge.load_templates(self.write_templates({"on": self.template("pass"), "off": dict(self.template("pass"), enabled=False),
                                                             "unset": {k: v for k, v in self.template("pass").items() if k != "enabled"}}))
        self.assertEqual(list(loaded), ["on"])
        self.assertEqual(loaded["on"]["defaultCwd"], str(self.work))
        bad = [
            {"x": dict(self.template("pass"), argv=["python3", "-c", "pass"])},
            {"x": dict(self.template("pass"), allowedCwds=["/"])},
            {"x": dict(self.template("pass"), allowedCwds=["relative"])},
            {"x": dict(self.template("pass"), timeoutSeconds=99_999)},
            {"x": dict(self.template("pass"), timeoutSeconds=True)},
            {"x": dict(self.template("pass"), maxOutputBytes=10)},
            {"x": dict(self.template("pass"), defaultCwd=str(self.root / "outside"))},
            {"x": dict(self.template("pass"), shell="sh -c")},
            {"Bad Name": self.template("pass")},
        ]
        for templates in bad:
            with self.assertRaises(bridge.BridgeError) as raised:
                bridge.load_templates(self.write_templates(templates))
            self.assertTrue(raised.exception.code.startswith("TEMPLATES_INVALID"), templates)
        with self.assertRaises(bridge.BridgeError) as raised:
            bridge.load_templates(self.write_templates({"on": self.template("pass")}, mode=0o620))
        self.assertEqual(raised.exception.code, "TEMPLATES_PERMISSIONS")
        with self.assertRaises(bridge.BridgeError) as raised:
            bridge.Node("mac-mini", SECRET, ["template.run"], bridge.Deliverer("none"), templates={})
        self.assertEqual(raised.exception.code, "TEMPLATES_REQUIRED")

    def test_working_directory_allowlist(self):
        config = {"templates": bridge.load_templates(self.write_templates({"t": self.template("pass")}))}
        self.assertEqual(bridge.template_plan(config, {"template": "t"})[1], str(self.work))
        self.assertEqual(bridge.template_plan(config, {"template": "t", "cwd": str(self.work / "sub")})[1], str(self.work / "sub"))
        for task_input, code in [({"template": "t", "cwd": str(self.root / "outside")}, "CWD_NOT_ALLOWED"),
                                 ({"template": "t", "cwd": str(self.work / "escape")}, "CWD_NOT_ALLOWED"),
                                 ({"template": "t", "cwd": str(self.work) + "-sibling"}, "CWD_NOT_ALLOWED"),
                                 ({"template": "t", "cwd": "relative"}, "CWD_NOT_ALLOWED"),
                                 ({"template": "t", "cwd": str(self.work / "missing")}, "CWD_NOT_ALLOWED"),
                                 ({"template": "nope"}, "TEMPLATE_NOT_ALLOWED"),
                                 ({"template": "t", "argv": ["/bin/sh"]}, "INPUT_INVALID")]:
            with self.assertRaises(bridge.BridgeError) as raised:
                bridge.template_plan(config, task_input)
            self.assertEqual(raised.exception.code, code, task_input)

    def test_run_writes_receipt_to_queue(self):
        code = "import os;print('cwd=' + os.getcwd());print(sorted(k for k in os.environ if k.startswith('HAIPRO')))"
        node = self.node({"probe": self.template(code)})
        os.environ["HAIPRO_NODE_SECRET"] = SECRET.decode()
        try:
            body = dispatch_body(task_input={"template": "probe", "cwd": str(self.work / "sub")})
            status, _ = node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, body), body, background=False)
        finally:
            del os.environ["HAIPRO_NODE_SECRET"]
        self.assertEqual(status, 202)
        receipt = self.receipts(node)[0]
        self.assertEqual((receipt["kind"], receipt["status"], receipt["taskId"]), ("receipt", "completed", TASK_ID))
        self.assertEqual(receipt["data"]["exitCode"], 0)
        self.assertIn("cwd=" + str(self.work / "sub"), receipt["data"]["stdoutTail"])
        self.assertIn("[]", receipt["data"]["stdoutTail"])  # No HAIPRO_* variable reaches the child.
        self.assertNotIn(SECRET.decode(), json.dumps(receipt))
        result = node.status(signed_headers("GET", "/v1/tasks/" + TASK_ID, b""), TASK_ID)
        self.assertEqual((result["status"], result["delivery"]), ("completed", "queue:1"))
        # The receipt pulled through /v1/events is exactly what the phone ingests.
        page = pull(node, 0)
        self.assertEqual(json.loads(page["events"][0]["body"])["taskId"], TASK_ID)

    def test_refused_inputs_fail_fast(self):
        node = self.node({"t": self.template("pass")})
        for task_input, status, code in [({"template": "t", "cwd": str(self.root / "outside")}, 403, "CWD_NOT_ALLOWED"),
                                         ({"template": "other"}, 403, "TEMPLATE_NOT_ALLOWED")]:
            body = dispatch_body(task_input=task_input)
            with self.assertRaises(bridge.BridgeError) as raised:
                node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, body), body, background=False)
            self.assertEqual((raised.exception.status, raised.exception.code), (status, code))
        self.assertEqual(self.receipts(node), [])

    def test_timeout_and_truncation(self):
        node = self.node({"slow": self.template("import time;time.sleep(30)", timeoutSeconds=1),
                          "loud": self.template("print('a' * 50000 + 'END')", maxOutputBytes=1024)})
        started = time.time()
        body = dispatch_body(task_input={"template": "slow"})
        node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, body), body, background=False)
        self.assertLess(time.time() - started, 15)
        receipt = self.receipts(node)[0]
        self.assertEqual((receipt["status"], receipt["data"]["timedOut"]), ("failed", True))
        body = dispatch_body(task_input={"template": "loud"}, task_id="rt_0123456789abcdef01234568")
        node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, body), body, background=False)
        receipt = self.receipts(node)[1]
        self.assertTrue(receipt["data"]["truncated"])
        self.assertGreater(receipt["data"]["stdoutBytes"], 50_000)
        self.assertTrue(receipt["data"]["stdoutTail"].rstrip().endswith("END"))
        self.assertLessEqual(len(node.status(signed_headers("GET", "/v1/tasks/rt_0123456789abcdef01234568", b""),
                                             "rt_0123456789abcdef01234568")["output"]), 1024)

    def test_no_cap_by_default(self):
        node = self.node({"wait": self.template("import time;time.sleep(1.0)")})
        self.assertIsNone(node.running)
        for i in range(4):
            body = dispatch_body(task_input={"template": "wait"}, task_id="rt_0123456789abcdef0123457%d" % i)
            self.assertEqual(node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, body), body)[0], 202)
        for _ in range(200):
            if len(self.receipts(node)) >= 4:
                break
            time.sleep(0.05)
        self.assertEqual(len(self.receipts(node)), 4)

    def test_concurrency_cap(self):
        node = self.node({"wait": self.template("import time;time.sleep(1.5)")}, max_running=1)
        first = dispatch_body(task_input={"template": "wait"})
        self.assertEqual(node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, first), first)[0], 202)
        second = dispatch_body(task_input={"template": "wait"}, task_id="rt_0123456789abcdef01234569")
        with self.assertRaises(bridge.BridgeError) as raised:
            node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, second), second)
        self.assertEqual((raised.exception.status, raised.exception.code), (429, "BUSY"))
        for _ in range(200):
            if self.receipts(node):
                break
            time.sleep(0.05)
        time.sleep(0.1)
        # The refused task was not burned by the replay guard: the phone may retry it.
        self.assertEqual(node.dispatch(signed_headers("POST", bridge.DISPATCH_PATH, second), second, background=False)[0], 202)
        self.assertEqual(len(self.receipts(node)), 2)


class HttpTests(Temp):
    def test_default_bind_is_loopback(self):
        args = bridge.build_parser().parse_args(["--node-id", "mac-mini", "serve"])
        self.assertEqual((args.bind, args.deliver), ("127.0.0.1", "queue"))

    def test_emit_and_pull_over_http(self):
        queue = self.queue()
        node = bridge.Node("mac-mini", SECRET, ["echo"], bridge.Deliverer("queue"), queue=queue)
        server = bridge.http.server.ThreadingHTTPServer(("127.0.0.1", 0), bridge.make_handler(node))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        base = "http://127.0.0.1:{}".format(server.server_address[1])
        try:
            with urllib.request.urlopen(base + "/health", timeout=5) as response:
                self.assertTrue(json.loads(response.read())["eventQueue"])
            body, headers = bridge.emit_request("mac-mini", SECRET, "feishu.message", "New message", {"chat": "team"})
            result = bridge.post_emit(base, body, headers)
            self.assertEqual((result["seq"], result["duplicate"]), (1, False))
            with self.assertRaises(bridge.BridgeError) as raised:
                bridge.post_emit(base, body, dict(headers, **{"X-HaiPro-Signature": "v1=00"}))
            self.assertEqual((raised.exception.status, raised.exception.code), (401, "SIGNATURE_INVALID"))
            path = bridge.EVENTS_PATH + "?after=0&limit=10"
            now = int(time.time())
            request = urllib.request.Request(base + path, headers=signed_headers("GET", path, b"", now=now))
            with urllib.request.urlopen(request, timeout=5) as response:
                envelope = json.loads(response.read())
            bridge.verify(SECRET, envelope["timestamp"], envelope["signature"], "RESPONSE", path, envelope["payload"].encode("utf-8"))
            page = json.loads(envelope["payload"])
            self.assertEqual((page["head"], json.loads(page["events"][0]["body"])["topic"]), (1, "feishu.message"))
            unsigned = urllib.request.Request(base + path)
            with self.assertRaises(urllib.error.HTTPError) as raised:
                urllib.request.urlopen(unsigned, timeout=5)
            self.assertEqual(raised.exception.code, 401)
            raised.exception.close()
            with self.assertRaises(bridge.BridgeError):
                bridge.post_emit("file:///etc", body, headers)
        finally:
            server.shutdown()
            server.server_close()

    def test_chat_send_data_and_cli(self):
        self.assertEqual(bridge.chat_send_data("hello"), {"text": "hello", "target": "main"})
        self.assertEqual(
            bridge.chat_send_data("ping", target="project:Renma Bot", sender="Kairos\n\t(mac)"),
            {"text": "ping", "target": "project:Renma Bot", "sender": "Kairos (mac)"},
        )
        self.assertEqual(
            bridge.chat_send_data("hi", target="conversation:aaaaaaaa-0000-4000-8000-000000000001"),
            {"text": "hi", "target": "conversation:aaaaaaaa-0000-4000-8000-000000000001"},
        )
        for bad_args in (
            ("   ", "main", ""),
            ("x" * (bridge.CHAT_SEND_MAX_TEXT + 1), "main", ""),
            ("hi", "unknown:foo", ""),
            ("hi", "project:   ", ""),
            ("hi", "conversation:../bad", ""),
            ("hi", "main", "s" * (bridge.CHAT_SEND_MAX_SENDER + 1)),
        ):
            with self.assertRaises(bridge.BridgeError):
                bridge.chat_send_data(*bad_args)

        secret_file = self.root / "secret"
        secret_file.write_text(SECRET.decode("utf-8"), encoding="utf-8")
        os.chmod(str(secret_file), 0o600)
        queue = self.queue()
        node = bridge.Node("mac-mini", SECRET, ["echo"], bridge.Deliverer("queue"), queue=queue)
        server = bridge.http.server.ThreadingHTTPServer(("127.0.0.1", 0), bridge.make_handler(node))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        base = "http://127.0.0.1:{}".format(server.server_address[1])
        try:
            rc = bridge.main([
                "--node-id", "mac-mini",
                "--secret-file", str(secret_file),
                "chat-send",
                "--text", "hello TAKU",
                "--target", "project:proj_0123456789abcdef",
                "--sender", "Kairos",
                "--event-id", "evt-chat-send-0001",
                "--bridge-url", base,
            ])
            self.assertEqual(rc, 0)
            # Duplicate event-id stays idempotent.
            rc_dup = bridge.main([
                "--node-id", "mac-mini",
                "--secret-file", str(secret_file),
                "chat-send",
                "--text", "hello TAKU",
                "--target", "project:proj_0123456789abcdef",
                "--sender", "Kairos",
                "--event-id", "evt-chat-send-0001",
                "--bridge-url", base,
            ])
            self.assertEqual(rc_dup, 0)
            rows, head = queue.page(0, 10)
            self.assertEqual((len(rows), head), (1, 1))
            queued = json.loads(rows[0][1])
            self.assertEqual(queued["topic"], "chat.send")
            self.assertEqual(queued["eventId"], "evt-chat-send-0001")
            self.assertEqual(queued["data"], {"text": "hello TAKU", "target": "project:proj_0123456789abcdef", "sender": "Kairos"})
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()

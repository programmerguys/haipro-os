# SPDX-License-Identifier: Apache-2.0
"""Fusion FM-6B, the Mac half of the approval round trip: ``acpPermission: "ask"``, ``delegate.question`` and
``delegate.answer`` (both ends of the bridge: the native runner's parser and the node bridge's executor).

A real child process stands in for an ACP agent (it blocks on the permission reply exactly like an agent does), the
events go through the bridge's real durable queue and are pulled and verified the way the phone verifies
``delegate.result`` (a signed page, each body a signed ``remote/ingest`` request). A scripted client stands in for a
T3 Server whose thread has a pending request. Nothing here talks to a real provider.
"""
import importlib.util
import json
import os
import pathlib
import sys
import tempfile
import textwrap
import threading
import time
import unittest

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_fusion_question", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)
native = bridge.native

# Test-only shared secret (32 characters). Real secrets live in owner-only files.
SECRET = b"0123456789abcdef0123456789abcdef"

# An ACP agent that asks for permission once per prompt (twice for a prompt starting with "two") and reports what it got.
MOCK_ACP = textwrap.dedent('''\
    import json, sys, uuid
    def send(obj):
        sys.stdout.write(json.dumps(obj) + "\\n")
        sys.stdout.flush()
    def read():
        line = sys.stdin.readline()
        return json.loads(line) if line else None
    def update(sid, body):
        send({"jsonrpc": "2.0", "method": "session/update", "params": {"sessionId": sid, "update": body}})
    sid = ""
    while True:
        msg = read()
        if msg is None:
            break
        method = msg.get("method")
        if method == "initialize":
            send({"jsonrpc": "2.0", "id": msg["id"], "result": {"protocolVersion": 1, "agentCapabilities": {"loadSession": True}}})
        elif method == "session/new":
            sid = "acp-" + uuid.uuid4().hex[:10]
            send({"jsonrpc": "2.0", "id": msg["id"], "result": {"sessionId": sid}})
        elif method == "session/load":
            sid = msg["params"]["sessionId"]
            send({"jsonrpc": "2.0", "id": msg["id"], "result": {}})
        elif method == "session/prompt":
            text = msg["params"]["prompt"][0]["text"]
            asks = 2 if "two" in text else 1
            got = []
            for n in range(asks):
                send({"jsonrpc": "2.0", "id": "perm-%d" % n, "method": "session/request_permission", "params": {
                    "sessionId": sid, "toolCall": {"toolCallId": "t%d" % n, "title": "Push the fix to PR #148? (%d)" % n,
                                                   "kind": "execute", "rawInput": {"command": "git push"}},
                    "options": [{"optionId": "always", "kind": "allow_always", "name": "Always allow"},
                                {"optionId": "yes", "kind": "allow_once", "name": "Allow"},
                                {"optionId": "no", "kind": "reject_once", "name": "Reject"}]}})
                if not text.startswith("both"):
                    reply = read()
                    got.append(reply["result"]["outcome"].get("optionId", "cancelled"))
            if text.startswith("both"):  # Two requests in flight at once, answered in any order.
                for _ in range(asks):
                    reply = read()
                    got.append("%s=%s" % (reply["id"], reply["result"]["outcome"].get("optionId", "cancelled")))
            update(sid, {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "perm=" + ",".join(sorted(got))}})
            send({"jsonrpc": "2.0", "id": msg["id"], "result": {"stopReason": "end_turn"}})
''')


def wait_for(predicate, timeout=15.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        value = predicate()
        if value:
            return value
        time.sleep(0.02)
    raise AssertionError("condition not met in {} s".format(timeout))


def request(options, title="Run git push", request_id="perm-1"):
    return json.dumps({"jsonrpc": "2.0", "id": request_id, "method": "session/request_permission",
                       "params": {"sessionId": "s", "toolCall": {"toolCallId": "t", "title": title, "rawInput": {"command": "git push"}},
                                  "options": options}})


FULL = [{"optionId": "always", "kind": "allow_always", "name": "Always allow"}, {"optionId": "yes", "kind": "allow_once", "name": "Allow"},
        {"optionId": "no", "kind": "reject_once", "name": "Reject"}, {"optionId": "never", "kind": "reject_always", "name": "Never"}]


class ParserTests(unittest.TestCase):
    def prompting(self, permission="ask", ask_timeout=600, clock=None):
        parser = native.AcpParser("", permission, cwd="/w", ask_timeout=ask_timeout, clock=clock or time.monotonic)
        parser.state = "prompting"
        return parser

    def test_ask_parks_the_request_and_offers_only_once_scoped_choices(self):
        parser = self.prompting()
        events = parser.feed(request(FULL))
        self.assertEqual(parser.take_outbox(), [], "an ask is not answered at once")
        (kind, data), = events
        self.assertEqual((kind, data["phase"], data["decision"]), ("status", "permission", "pending"))
        self.assertRegex(data["askId"], r"^q-[0-9a-f]{16}$")
        self.assertEqual(data["title"], "Run git push")
        self.assertEqual(data["options"], [{"id": "yes", "label": "Allow", "kind": "allow"}, {"id": "no", "label": "Reject", "kind": "reject"}])
        self.assertEqual(data["timeoutMs"], 600_000)
        self.assertEqual(parser.open_asks(), [data["askId"]])
        with self.assertRaises(native.NativeError) as refused:
            parser.answer(data["askId"], "always")  # Never grantable from the phone.
        self.assertEqual(refused.exception.code, "ASK_OPTION_INVALID")
        self.assertEqual(parser.open_asks(), [data["askId"]], "a refused option leaves the ask pending")
        self.assertEqual(parser.answer(data["askId"], "yes"), {"decision": "allowed", "optionId": "yes"})
        self.assertEqual(parser.take_outbox(), [{"jsonrpc": "2.0", "id": "perm-1", "result": {"outcome": {"outcome": "selected", "optionId": "yes"}}}])
        self.assertIsNone(parser.answer(data["askId"], "no"), "only the first answer counts")
        self.assertEqual(parser.outcome(data["askId"]), ("answered", "yes"))
        self.assertEqual(parser.take_outbox(), [])

    def test_timeout_answers_like_reject(self):
        now = [100.0]
        parser = self.prompting(ask_timeout=600, clock=lambda: now[0])
        (_, data), = parser.feed(request(FULL))
        self.assertEqual(parser.expire(), [])
        now[0] += 600
        self.assertEqual(parser.expire(), [data["askId"]])
        # reject_once comes before reject_always in the agent's list: the same choice "reject" makes today.
        self.assertEqual(parser.take_outbox(), [{"jsonrpc": "2.0", "id": "perm-1", "result": {"outcome": {"outcome": "selected", "optionId": "no"}}}])
        self.assertIsNone(parser.answer(data["askId"], "yes"), "an answer after the timeout changes nothing")
        self.assertEqual(parser.outcome(data["askId"]), ("expired", ""))
        reject_only = self.prompting(ask_timeout=0)
        (_, data), = reject_only.feed(request([{"optionId": "ok", "kind": "allow_once", "name": "OK"}]))
        reject_only.expire()
        self.assertEqual(reject_only.take_outbox()[0]["result"], {"outcome": {"outcome": "cancelled"}}, "no reject option: cancelled, as today")

    def test_nothing_to_ask_without_allow_once(self):
        parser = self.prompting()
        events = parser.feed(request([{"optionId": "always", "kind": "allow_always", "name": "Always"},
                                      {"optionId": "never", "kind": "reject_always", "name": "Never"}]))
        self.assertEqual(events, [("status", {"phase": "permission", "decision": "rejected"})])
        self.assertEqual(parser.take_outbox()[0]["result"]["outcome"], {"outcome": "selected", "optionId": "never"})
        self.assertEqual(parser.open_asks(), [])

    def test_turn_end_closes_open_asks_and_other_modes_are_unchanged(self):
        parser = self.prompting()
        (_, data), = parser.feed(request(FULL))
        parser.end()
        self.assertEqual((parser.open_asks(), parser.outcome(data["askId"])), ([], ("ended", "")))
        self.assertIsNone(parser.answer(data["askId"], "yes"))
        for mode, chosen in (("reject", "no"), ("allow", "always")):
            plain = self.prompting(permission=mode)
            plain.feed(request(FULL))
            self.assertEqual(plain.take_outbox()[0]["result"]["outcome"]["optionId"], chosen)
        with self.assertRaises(native.NativeError):
            native.make_parser("acp", permission="always")

    def test_agent_words_are_kept_and_clipped_never_rewritten(self):
        parser = self.prompting()
        (_, data), = parser.feed(request(FULL, title="  要把修复推送到 PR #148 吗？\n" + "x" * 900))
        self.assertTrue(data["title"].startswith("要把修复推送到 PR #148 吗？ x"))
        self.assertEqual(len(data["title"]), native.ASK_TEXT_CHARS)
        self.assertEqual(data["detail"], '{"command":"git push"}')


class ConfigTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name).resolve()

    def runners(self, permission):
        path = self.root / "runners.json"
        path.write_text(json.dumps({"schema": bridge.DELEGATE_RUNNERS_SCHEMA, "runners": {"agy": {
            "argv": [sys.executable, "agent", "--acp"], "promptVia": "acp", "stream": "acp", "acpPermission": permission}}}))
        os.chmod(str(path), 0o600)
        return bridge.load_runners(path)

    def test_ask_is_accepted_and_needs_delegate_answer(self):
        self.assertEqual(self.runners("ask")["agy"]["acpPermission"], "ask")
        with self.assertRaises(bridge.BridgeError):
            self.runners("always")
        state = self.root / "state"
        queue = bridge.EventQueue(state / "events.sqlite3")
        store = bridge.DelegateStore(state / "delegate.sqlite3")
        self.addCleanup(queue.close)
        self.addCleanup(store.close)
        executor = bridge.DelegateExecutor("mac-mini", store, queue, self.runners("ask"), [str(self.root)], state / "logs")
        tasks = ["delegate.start", "delegate.status"]
        with self.assertRaises(bridge.BridgeError) as refused:
            bridge.Node("mac-mini", SECRET, tasks, bridge.Deliverer("queue"), queue=queue, delegate=executor)
        self.assertEqual(refused.exception.code, "DELEGATE_ANSWER_REQUIRED")
        node = bridge.Node("mac-mini", SECRET, tasks + ["delegate.answer"], bridge.Deliverer("queue"), queue=queue, delegate=executor)
        self.assertIn("delegate.answer", node.health()["tasks"])
        self.assertEqual(node.health()["delegate"]["asks"], {"runners": ["agy"], "open": 0})


class RoundTripBase(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.temp.name).resolve()
        self.work = self.root / "work"
        self.work.mkdir()
        script = self.root / "mock_acp.py"
        script.write_text(MOCK_ACP, encoding="utf-8")
        self.runners_file = self.root / "runners.json"
        self.runners_file.write_text(json.dumps({"schema": bridge.DELEGATE_RUNNERS_SCHEMA, "runners": {
            "agy": {"argv": [sys.executable, str(script), "--acp"], "promptVia": "acp", "stream": "acp", "provider": "gemini",
                    "acpPermission": "ask"}}}), encoding="utf-8")
        os.chmod(str(self.runners_file), 0o600)
        self.clock = [1_800_000_000.0]

    def tearDown(self):
        self.temp.cleanup()

    def make(self, store=None, queue=None):
        state = self.root / "state"
        queue = queue or bridge.EventQueue(state / "events.sqlite3")
        store = store or bridge.DelegateStore(state / "delegate.sqlite3")
        self.addCleanup(queue.close)
        self.addCleanup(store.close)
        executor = bridge.DelegateExecutor("mac-mini", store, queue, bridge.load_runners(self.runners_file),
                                           bridge.parse_roots([str(self.work)]), state / "delegate-logs", kill_grace=0.5)
        self.addCleanup(self.stop_all, executor)
        node = bridge.Node("mac-mini", SECRET, ["delegate.start", "delegate.status", "delegate.cancel", "delegate.send", "delegate.events",
                                                "delegate.answer"], bridge.Deliverer("queue"), queue=queue, delegate=executor,
                           clock=lambda: self.clock[0])
        return executor, node, queue

    @staticmethod
    def stop_all(executor):
        for run in list(executor.native_runs.values()):
            process = run.get("process")
            if process is not None and process.poll() is None:
                native.terminate_tree(process, 0.5)
            run["thread"].join(10)

    def pulled(self, node, after=0):
        """The phone's pull: a signed page whose every body is a signed remote/ingest request (the delegate.result checks)."""
        path = "{}?after={}&limit=100".format(bridge.EVENTS_PATH, after)
        now = str(int(self.clock[0]))
        headers = {"X-HaiPro-Node": "mac-mini", "X-HaiPro-Timestamp": now,
                   "X-HaiPro-Signature": bridge.signature(SECRET, now, "GET", path, b"")}
        envelope = node.events(headers, path)
        bridge.verify(SECRET, envelope["timestamp"], envelope["signature"], bridge.RESPONSE_METHOD, path,
                      envelope["payload"].encode("utf-8"), self.clock[0])
        out = []
        for item in json.loads(envelope["payload"])["events"]:
            bridge.verify(SECRET, item["timestamp"], item["signature"], "POST", bridge.INGEST_PATH, item["body"].encode("utf-8"), self.clock[0])
            out.append(json.loads(item["body"]))
        return out

    def questions(self, node, task_id=None):
        return [e for e in self.pulled(node) if e["topic"] == bridge.DELEGATE_QUESTION_TOPIC
                and (task_id is None or e["data"]["taskId"] == task_id)]

    def open_question(self, node, task_id, count=1):
        return wait_for(lambda: (lambda q: q if len(q) >= count else None)(
            [e for e in self.questions(node, task_id) if not e["data"].get("resolved")]))

    def finished(self, executor, task_id, timeout=20.0):
        return wait_for(lambda: (lambda r: r if r["status"] not in ("running", "queued") and task_id not in executor.native_runs else None)(
            executor.status({"taskId": task_id})), timeout)

    def answer(self, node, task_id, ask_id, option_id, n=1):
        """delegate.answer over the signed synchronous call, as the phone sends it; returns the verified result."""
        request_id = "rt_{:024x}".format(n)
        body = json.dumps({"eventId": request_id, "taskId": request_id, "node": "mac-mini", "task": "delegate.answer",
                           "input": {"taskId": task_id, "askId": ask_id, "optionId": option_id}, "issuedAt": 0}).encode("utf-8")
        now = str(int(self.clock[0]))
        headers = {"X-HaiPro-Node": "mac-mini", "X-HaiPro-Timestamp": now,
                   "X-HaiPro-Signature": bridge.signature(SECRET, now, "POST", bridge.DISPATCH_PATH, body)}
        try:
            status, response = node.dispatch(headers, body)
        except bridge.BridgeError as refused:  # What the HTTP handler turns into {"error": code} with its status.
            return {"error": refused.code, "status": refused.status}
        self.assertEqual(status, 200)
        if "result" not in response:
            return response  # The replay guard's answer to a request ID it has seen.
        envelope = response["result"]
        bridge.verify(SECRET, envelope["timestamp"], envelope["signature"], bridge.RESPONSE_METHOD, bridge.DISPATCH_PATH,
                      envelope["payload"].encode("utf-8"), self.clock[0])
        return json.loads(envelope["payload"])


class RoundTripTests(RoundTripBase):
    def test_question_answer_and_continue(self):
        executor, node, queue = self.make()
        started = executor.start({"title": "Push fix", "prompt": "push it", "backend": "native", "runner": "agy"})
        task_id = started["taskId"]
        question, = self.open_question(node, task_id)
        data = question["data"]
        self.assertEqual(question["eventId"], "dlq-{}-{}".format(task_id, data["askId"]))
        self.assertEqual((question["kind"], question["node"]), ("event", "mac-mini"))
        self.assertEqual({k: data[k] for k in ("taskId", "nodeId", "turn", "kind", "text", "answerable", "timeoutMs", "title")},
                         {"taskId": task_id, "nodeId": "mac-mini", "turn": 1, "kind": "permission", "text": "Push the fix to PR #148? (0)",
                          "answerable": True, "timeoutMs": 600_000, "title": "Push fix"})
        self.assertEqual([o["id"] for o in data["options"]], ["yes", "no"])
        self.assertEqual(executor.status({"taskId": task_id})["status"], "running", "the turn waits for the owner")
        self.assertEqual(node.health()["delegate"]["asks"]["open"], 1)
        refused = self.answer(node, task_id, data["askId"], "always", n=1)
        self.assertEqual(refused["error"], "ASK_OPTION_INVALID")
        answered = self.answer(node, task_id, data["askId"], "yes", n=2)["result"]
        self.assertEqual((answered["decision"], answered["optionId"], answered["duplicate"]), ("allowed", "yes", False))
        row = self.finished(executor, task_id)
        self.assertEqual((row["status"], row["summary"]), ("completed", "perm=yes"), "approved: the Mac's turn goes on and ends")
        again = self.answer(node, task_id, data["askId"], "no", n=3)["result"]
        self.assertEqual((again["optionId"], again["duplicate"]), ("yes", True), "idempotent: the first answer is the answer")
        replay = self.answer(node, task_id, data["askId"], "no", n=3)
        self.assertTrue(replay.get("duplicate"), "a replayed request ID is the bridge's replay guard")
        resolved = [e["data"] for e in self.questions(node, task_id) if e["data"].get("resolved")]
        self.assertEqual([(r["askId"], r["outcome"], r["optionId"]) for r in resolved], [(data["askId"], "answered", "yes")])
        events = executor.events({"taskId": task_id, "afterSeq": 0, "limit": 200})["events"]
        decisions = [e["data"]["decision"] for e in events if e["kind"] == "status" and e["data"].get("phase") == "permission"]
        self.assertEqual(decisions, ["pending", "allowed"])
        topics = [e["topic"] for e in self.pulled(node)]
        self.assertEqual(topics, ["delegate.question", "delegate.question", "delegate.result"], "question before its result")

    def test_reject_from_the_phone(self):
        executor, node, _ = self.make()
        task_id = executor.start({"title": "Push fix", "prompt": "push it", "backend": "native", "runner": "agy"})["taskId"]
        question, = self.open_question(node, task_id)
        self.assertEqual(self.answer(node, task_id, question["data"]["askId"], "no")["result"]["decision"], "rejected")
        self.assertEqual(self.finished(executor, task_id)["summary"], "perm=no")

    def test_timeout_answers_reject_and_tells_the_phone(self):
        executor, node, _ = self.make()
        runners = bridge.load_runners(self.runners_file)
        executor.runners = runners
        original = native.make_parser
        native.make_parser = lambda *a, **k: original(*a, **dict(k, ask_timeout=0.3))
        self.addCleanup(setattr, native, "make_parser", original)
        task_id = executor.start({"title": "Push fix", "prompt": "push it", "backend": "native", "runner": "agy"})["taskId"]
        row = self.finished(executor, task_id)
        self.assertEqual(row["summary"], "perm=no", "no answer in time: rejected, as acpPermission reject would")
        questions = [e["data"] for e in self.questions(node, task_id)]
        self.assertEqual([q.get("outcome") for q in questions], [None, "expired"])
        late = self.answer(node, task_id, questions[0]["askId"], "yes")
        self.assertEqual(late["error"], "ASK_EXPIRED", "a late answer is refused, never taken as consent")

    def test_two_questions_in_one_turn_and_a_cancelled_turn(self):
        executor, node, _ = self.make()
        task_id = executor.start({"title": "Two", "prompt": "two asks", "backend": "native", "runner": "agy"})["taskId"]
        first, = self.open_question(node, task_id)
        self.answer(node, task_id, first["data"]["askId"], "yes", n=1)
        second = self.open_question(node, task_id, count=2)[1]
        self.assertNotEqual(first["data"]["askId"], second["data"]["askId"], "every ask has its own ID")
        self.answer(node, task_id, second["data"]["askId"], "no", n=2)
        self.assertEqual(self.finished(executor, task_id)["summary"], "perm=no,yes")
        both = executor.start({"title": "Both", "prompt": "both at once two", "backend": "native", "runner": "agy"})["taskId"]
        asks = self.open_question(node, both, count=2)
        # Answered in the other order: each reply carries its own request ID.
        self.answer(node, both, asks[1]["data"]["askId"], "no", n=3)
        self.answer(node, both, asks[0]["data"]["askId"], "yes", n=4)
        self.assertEqual(self.finished(executor, both)["summary"], "perm=perm-0=yes,perm-1=no")
        stopped = executor.start({"title": "Stop", "prompt": "push it", "backend": "native", "runner": "agy"})["taskId"]
        question, = self.open_question(node, stopped)
        executor.cancel({"taskId": stopped})
        self.assertEqual(self.finished(executor, stopped)["status"], "cancelled")
        gone = self.answer(node, stopped, question["data"]["askId"], "yes", n=5)
        self.assertEqual(gone["error"], "ASK_ENDED", "an answer that arrives after the turn was cancelled does nothing")

    def test_bridge_restart_ends_the_pending_ask(self):
        executor, node, queue = self.make()
        task_id = executor.start({"title": "Push fix", "prompt": "push it", "backend": "native", "runner": "agy"})["taskId"]
        question, = self.open_question(node, task_id)
        pid = executor.native_runs[task_id]["process"].pid
        # The bridge dies: its stdin pipe to the agent closes with it, and the next bridge process recovers the turn.
        run = executor.native_runs[task_id]
        run["process"].stdin.close()
        run["thread"].join(10)
        executor.store.update(task_id, status="running", finished_at=None)  # As left by a killed process: still open on disk.
        again = bridge.DelegateExecutor("mac-mini", executor.store, queue, bridge.load_runners(self.runners_file),
                                        bridge.parse_roots([str(self.work)]), self.root / "state" / "delegate-logs", kill_grace=0.5)
        row = again.status({"taskId": task_id})
        self.assertEqual((row["status"], row["summary"].split(":")[0]), ("failed", "BRIDGE_RESTARTED"))
        node2 = bridge.Node("mac-mini", SECRET, ["delegate.status", "delegate.answer"], bridge.Deliverer("queue"), queue=queue,
                            delegate=again, clock=lambda: self.clock[0])
        self.assertEqual(self.answer(node2, task_id, question["data"]["askId"], "yes")["error"], "ASK_NOT_FOUND")
        self.assertGreater(pid, 0)

    def test_answer_refusals(self):
        executor, node, _ = self.make()
        task_id = executor.start({"title": "Push fix", "prompt": "push it", "backend": "native", "runner": "agy"})["taskId"]
        question, = self.open_question(node, task_id)
        ask = question["data"]["askId"]
        for n, (task_input, code) in enumerate((
                ({"taskId": task_id, "askId": "q-zz", "optionId": "yes"}, "INPUT_INVALID"),
                ({"taskId": task_id, "askId": ask}, "INPUT_INVALID"),
                ({"taskId": task_id, "askId": ask, "optionId": "yes", "extra": 1}, "INPUT_INVALID"),
                ({"taskId": "dg_000000000000000000000000", "askId": ask, "optionId": "yes"}, "DELEGATE_UNKNOWN"),
                ({"taskId": task_id, "askId": "q-0000000000000000", "optionId": "yes"}, "ASK_NOT_FOUND"),
                ({"taskId": task_id, "askId": ask, "optionId": "yes now"}, "INPUT_INVALID")), start=10):
            with self.assertRaises(bridge.BridgeError) as refused:
                executor.answer(task_input)
            self.assertEqual(refused.exception.code, code)
        self.assertEqual(executor.answer({"taskId": task_id, "askId": ask, "optionId": "yes"})["decision"], "allowed")
        self.finished(executor, task_id)


class ScriptedT3:
    """The three calls the T3 follower makes, scripted: the thread runs, waits for its owner in T3, then completes."""

    def __init__(self, shows):
        self.shows, self.index, self.lock = shows, 0, threading.Lock()

    def start(self, project, prompt, title, instance, model, effort):
        return {"threadId": "thr-1", "answer": None}

    def show(self, thread_id):
        with self.lock:
            answer = self.shows[min(self.index, len(self.shows) - 1)]
            self.index += 1
        return answer

    def interrupt(self, thread_id):
        return True


def t3_show(status, text="", pending=0):
    return {"thread": {"threadId": "thr-1", "status": status, "pendingRequestCount": pending},
            "messages": [{"role": "assistant", "text": text}] if text else []}


class T3WaitingTests(RoundTripBase):
    def test_pending_request_is_an_unanswerable_question_until_t3_moves_on(self):
        token = self.root / "t3.token"
        token.write_text("test-token\n")
        os.chmod(str(token), 0o600)
        t3 = bridge.parse_t3_config({"schema": bridge.T3_SCHEMA, "transport": "jsonrpc", "t3Endpoint": "http://127.0.0.1:9/rpc",
                                     "t3TokenFile": str(token), "defaultProjectId": "proj", "defaultModels": {"claude": "claude-opus-5-5"}})
        script = ScriptedT3([t3_show("running", "working")] * 3 + [t3_show("running", "要把修复推送到 PR #148 吗？", pending=1)] * 4
                            + [t3_show("running", "pushing")] * 3 + [t3_show("completed", "pushed")])
        state = self.root / "state"
        queue = bridge.EventQueue(state / "events.sqlite3")
        store = bridge.DelegateStore(state / "delegate.sqlite3")
        self.addCleanup(queue.close)
        self.addCleanup(store.close)
        executor = bridge.DelegateExecutor("mac-mini", store, queue, {}, [], state / "logs", t3=t3, t3_client_impl=script, t3_poll=0.02,
                                           t3_state_db=str(self.root / "none.sqlite"))
        node = bridge.Node("mac-mini", SECRET, ["delegate.start", "delegate.status", "delegate.answer"], bridge.Deliverer("queue"),
                           queue=queue, delegate=executor, clock=lambda: self.clock[0])
        task_id = executor.start({"title": "Push", "prompt": "go", "provider": "claude"})["taskId"]
        wait_for(lambda: executor.status({"taskId": task_id})["status"] == "completed")
        questions = [e["data"] for e in self.questions(node, task_id)]
        self.assertEqual(len(questions), 2)
        opened, resolved = questions
        self.assertEqual((opened["kind"], opened["answerable"], opened["text"], opened["options"]),
                         ("t3", False, "要把修复推送到 PR #148 吗？", []))
        self.assertEqual((resolved["askId"], resolved["outcome"]), (opened["askId"], "resolved"))
        self.assertEqual(self.answer(node, task_id, opened["askId"], "yes")["error"], "ASK_NOT_ANSWERABLE")
        self.assertTrue(bridge.t3_waiting(t3_show("waiting")) and not bridge.t3_waiting(t3_show("running")) and not bridge.t3_waiting(None))


if __name__ == "__main__":
    unittest.main()

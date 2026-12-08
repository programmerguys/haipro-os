"""Host tests for the native streaming engine of the node bridge (backend "native").

Real child processes stand in for the agent CLIs (a Claude Code ``stream-json`` mock, a Codex ``exec --json``
mock and an ACP agent mock, all written to a temporary directory), real temporary git repositories are used
for worktree isolation, and cancellation is checked against a real process tree (including a descendant that
left the process group with ``setsid``). Nothing here talks to a real provider.
"""
import http.server
import importlib.util
import json
import os
import pathlib
import sqlite3
import subprocess
import sys
import tempfile
import textwrap
import threading
import time
import unittest
import urllib.request

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_native", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)
native = bridge.native

# Test-only shared secret (32 characters). Real secrets live in owner-only files.
SECRET = b"0123456789abcdef0123456789abcdef"

MOCK_CLAUDE = textwrap.dedent('''\
    import json, os, subprocess, sys, time, uuid
    args = sys.argv[1:]
    with open(os.environ["MOCK_ARGV_FILE"], "a") as log:
        log.write(json.dumps({"tool": "claude", "argv": args, "cwd": os.getcwd()}) + "\\n")
    prompt = sys.stdin.read()
    state = os.environ["MOCK_STATE"]
    def out(obj):
        print(json.dumps(obj), flush=True)
    resume = args[args.index("--resume") + 1] if "--resume" in args else ""
    if resume:
        path = os.path.join(state, resume + ".json")
        if not os.path.exists(path):
            out({"type": "result", "subtype": "error_during_execution", "is_error": True, "session_id": resume,
                 "errors": ["No conversation found with session ID: " + resume]})
            sys.exit(1)
        history, sid = json.load(open(path)), resume
    else:
        history, sid = [], "sess-" + uuid.uuid4().hex[:12]
    history.append(prompt)
    json.dump(history, open(os.path.join(state, sid + ".json"), "w"))
    out({"type": "system", "subtype": "init", "session_id": sid, "model": "mock-model"})
    if prompt.startswith("sleep"):
        child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(120)"])
        escapee = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(120)"], start_new_session=True)
        with open(os.environ["MOCK_PID_FILE"], "w") as pids:
            pids.write("%d %d" % (child.pid, escapee.pid))
        time.sleep(120)
    if prompt.startswith("ratelimit"):
        out({"type": "result", "subtype": "success", "is_error": True, "session_id": sid,
             "result": "API Error: 429 {\\"type\\":\\"error\\",\\"error\\":{\\"type\\":\\"rate_limit_error\\"}}"})
        sys.exit(1)
    if prompt.startswith("notloggedin"):
        out({"type": "result", "subtype": "success", "is_error": True, "session_id": sid,
             "result": "Invalid API key · Please run /login"})
        sys.exit(1)
    if prompt.startswith("write"):
        open("agent-notes.txt", "w").write("uncommitted work\\n")
    out({"type": "stream_event", "session_id": sid, "event": {"type": "message_start", "message": {"id": "m1"}}})
    out({"type": "stream_event", "session_id": sid, "event": {"type": "content_block_delta", "index": 0,
         "delta": {"type": "text_delta", "text": "Looking "}}})
    out({"type": "stream_event", "session_id": sid, "event": {"type": "content_block_delta", "index": 0,
         "delta": {"type": "text_delta", "text": "at it. "}}})
    out({"type": "assistant", "session_id": sid, "message": {"id": "m1", "content": [
        {"type": "text", "text": "Looking at it. "},
        {"type": "tool_use", "id": "tu1", "name": "Bash", "input": {"command": "ls"}}]}})
    out({"type": "user", "session_id": sid, "message": {"content": [
        {"type": "tool_result", "tool_use_id": "tu1", "content": [{"type": "text", "text": "README.md"}]}]}})
    answer = "turn %d; history: %s" % (len(history), " | ".join(history))
    out({"type": "assistant", "session_id": sid, "message": {"id": "m2", "content": [{"type": "text", "text": answer}]}})
    out({"type": "result", "subtype": "success", "is_error": False, "result": answer, "session_id": sid,
         "total_cost_usd": 0.01, "num_turns": 2})
''')

MOCK_CODEX = textwrap.dedent('''\
    import json, os, sys, uuid
    args = sys.argv[1:]
    with open(os.environ["MOCK_ARGV_FILE"], "a") as log:
        log.write(json.dumps({"tool": "codex", "argv": args, "cwd": os.getcwd()}) + "\\n")
    prompt = sys.stdin.read()
    def out(obj):
        print(json.dumps(obj), flush=True)
    tid = args[args.index("resume") + 1] if "resume" in args else "thr-" + uuid.uuid4().hex[:12]
    out({"type": "thread.started", "thread_id": tid})
    out({"type": "turn.started"})
    out({"type": "item.started", "item": {"id": "c1", "type": "command_execution", "command": "pytest -q", "status": "in_progress"}})
    out({"type": "item.completed", "item": {"id": "c1", "type": "command_execution", "command": "pytest -q",
         "aggregated_output": "3 passed", "exit_code": 0, "status": "completed"}})
    out({"type": "item.completed", "item": {"id": "a1", "type": "agent_message", "text": "codex says: " + prompt}})
    out({"type": "turn.completed", "usage": {"input_tokens": 10, "output_tokens": 5}})
''')

MOCK_ACP = textwrap.dedent('''\
    import json, os, sys, uuid
    with open(os.environ["MOCK_ARGV_FILE"], "a") as log:
        log.write(json.dumps({"tool": "acp", "argv": sys.argv[1:], "cwd": os.getcwd()}) + "\\n")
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
            update(sid, {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "OLD REPLAY"}})
            send({"jsonrpc": "2.0", "id": msg["id"], "result": {}})
        elif method == "session/prompt":
            text = msg["params"]["prompt"][0]["text"]
            update(sid, {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "ACP heard: "}})
            update(sid, {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": text}})
            update(sid, {"sessionUpdate": "tool_call", "toolCallId": "t1", "title": "Read file", "kind": "read",
                         "status": "pending", "rawInput": {"path": "a.txt"}})
            send({"jsonrpc": "2.0", "id": "perm-1", "method": "session/request_permission", "params": {
                "sessionId": sid, "toolCall": {"toolCallId": "t1"},
                "options": [{"optionId": "yes", "kind": "allow_once", "name": "Allow"},
                            {"optionId": "no", "kind": "reject_once", "name": "Reject"}]}})
            reply = read()
            chosen = reply["result"]["outcome"].get("optionId", "cancelled")
            update(sid, {"sessionUpdate": "tool_call_update", "toolCallId": "t1",
                         "status": "completed" if chosen == "yes" else "failed", "rawOutput": "perm=" + chosen})
            send({"jsonrpc": "2.0", "id": msg["id"], "result": {"stopReason": "end_turn"}})
''')


def wait_for(predicate, timeout=15.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        value = predicate()
        if value:
            return value
        time.sleep(0.05)
    raise AssertionError("condition not met in {} s".format(timeout))


def alive(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    state = subprocess.run(["ps", "-o", "stat=", "-p", str(pid)], capture_output=True, text=True).stdout.strip()
    return bool(state) and not state.startswith("Z")


def git(cwd, *args):
    done = subprocess.run(["git", "-C", str(cwd), "-c", "user.name=Test", "-c", "user.email=test@localhost",
                           "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null"] + list(args),
                          capture_output=True, text=True, check=True)
    return done.stdout.strip()


class NativeBase(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.temp.name).resolve()
        self.work = self.root / "work"
        self.repo = self.work / "repo"
        self.repo.mkdir(parents=True)
        self.outside = self.root / "outside"
        self.outside.mkdir()
        self.mock_state = self.root / "mock-state"
        self.mock_state.mkdir()
        self.argv_file = self.root / "argv.jsonl"
        self.pid_file = self.root / "pids"
        for key, value in (("MOCK_ARGV_FILE", self.argv_file), ("MOCK_STATE", self.mock_state), ("MOCK_PID_FILE", self.pid_file)):
            os.environ[key] = str(value)
            self.addCleanup(os.environ.pop, key, None)
        scripts = {}
        for name, source in (("claude", MOCK_CLAUDE), ("codex", MOCK_CODEX), ("acp", MOCK_ACP)):
            path = self.root / "mock_{}.py".format(name)
            path.write_text(source, encoding="utf-8")
            scripts[name] = str(path)
        py = sys.executable
        self.runners_file = self.root / "runners.json"
        self.write_runners({
            "claude": {"argv": [py, scripts["claude"], "-p", "--output-format", "stream-json", "--verbose"], "promptVia": "stdin",
                       "stream": "claude", "resumeArgv": [py, scripts["claude"], "-p", "--output-format", "stream-json", "--resume", "{sessionId}"],
                       "modelArgv": ["--model", "{model}"], "defaultTimeoutSec": 60, "maxTimeoutSec": 600},
            "codex": {"argv": [py, scripts["codex"], "exec", "--json", "-"], "promptVia": "stdin", "stream": "codex",
                      "resumeArgv": [py, scripts["codex"], "exec", "--json", "resume", "{sessionId}", "-"]},
            "agy": {"argv": [py, scripts["acp"], "--acp"], "promptVia": "acp", "stream": "acp", "provider": "gemini"},
            "agy-allow": {"argv": [py, scripts["acp"], "--acp"], "promptVia": "acp", "stream": "acp", "provider": "gemini",
                          "acpPermission": "allow"},
            "plain": {"argv": [py, scripts["claude"], "-p"], "promptVia": "stdin"},
        })
        self.worktrees_root = self.root / "state" / "delegate-worktrees"

    def tearDown(self):
        self.temp.cleanup()

    def write_runners(self, runners):
        self.runners_file.write_text(json.dumps({"schema": bridge.DELEGATE_RUNNERS_SCHEMA, "runners": runners}), encoding="utf-8")
        os.chmod(str(self.runners_file), 0o600)

    def make(self, grace=0.5, max_running=3, worktrees=True, store=None, queue=None):
        state = self.root / "state"
        queue = queue or bridge.EventQueue(state / "events.sqlite3")
        store = store or bridge.DelegateStore(state / "delegate.sqlite3")
        self.addCleanup(queue.close)
        self.addCleanup(store.close)
        manager = native.WorktreeManager(str(self.worktrees_root)) if worktrees else None
        executor = bridge.DelegateExecutor("mac-mini", store, queue, bridge.load_runners(self.runners_file),
                                           bridge.parse_roots([str(self.work)]), state / "delegate-logs",
                                           max_running=max_running, kill_grace=grace, worktrees=manager)
        self.addCleanup(self.stop_all, executor)
        return executor, store, queue

    @staticmethod
    def stop_all(executor):
        for run in list(executor.native_runs.values()):
            process = run.get("process")
            if process is not None and process.poll() is None:
                native.terminate_tree(process, 0.5)
            run["thread"].join(10)

    def finished(self, executor, task_id, timeout=20.0):
        def done():
            row = executor.status({"taskId": task_id})
            return row if row["status"] not in ("running", "queued") and task_id not in executor.native_runs else None
        return wait_for(done, timeout)

    def events(self, executor, task_id, after=0):
        return executor.events({"taskId": task_id, "afterSeq": after, "limit": 200})["events"]

    def results(self, queue):
        rows, _ = queue.page(0, 100)
        return [json.loads(body) for _, body in rows if json.loads(body).get("topic") == bridge.DELEGATE_RESULT_TOPIC]

    def argv_log(self):
        return [json.loads(line) for line in self.argv_file.read_text().splitlines()] if self.argv_file.exists() else []

    def init_repo(self):
        git(self.repo, "init", "-q", "-b", "main")
        (self.repo / "README.md").write_text("hello\n")
        git(self.repo, "add", "README.md")
        git(self.repo, "commit", "-q", "-m", "init")
        return git(self.repo, "rev-parse", "HEAD")


class ParserTests(unittest.TestCase):
    def feed_all(self, parser, lines):
        events = []
        for line in lines:
            events.extend(parser.feed(json.dumps(line) if isinstance(line, dict) else line))
        return events

    def test_claude_partial_text_is_not_repeated_and_tools_are_parsed(self):
        parser = native.make_parser("claude")
        events = self.feed_all(parser, [
            {"type": "system", "subtype": "init", "session_id": "s-1", "model": "m"},
            {"type": "stream_event", "event": {"type": "message_start", "message": {"id": "m1"}}},
            {"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "Hi"}}},
            {"type": "assistant", "message": {"id": "m1", "content": [{"type": "text", "text": "Hi"},
                                                                     {"type": "tool_use", "id": "t", "name": "Edit", "input": {"f": 1}}]}},
            {"type": "assistant", "parent_tool_use_id": "t", "message": {"id": "m9", "content": [{"type": "text", "text": "sub"}]}},
            {"type": "user", "message": {"content": [{"type": "tool_result", "tool_use_id": "t", "content": "ok", "is_error": True}]}},
            {"type": "result", "subtype": "success", "is_error": False, "result": "All done", "session_id": "s-1", "total_cost_usd": 0.5},
        ])
        self.assertEqual([k for k, _ in events], ["status", "text_delta", "tool_call", "tool_result"])
        self.assertEqual(events[1][1]["text"], "Hi")
        self.assertEqual(events[2][1]["name"], "Edit")
        self.assertTrue(events[3][1]["isError"])
        self.assertEqual((parser.session_id, parser.final_text, parser.failed, parser.extra["costUsd"]), ("s-1", "All done", False, 0.5))

    def test_claude_error_classes(self):
        for result, code in ((
                {"type": "result", "subtype": "success", "is_error": True, "result": "API Error: 529 overloaded_error"}, "overloaded"),
                ({"type": "result", "subtype": "error_max_turns", "errors": []}, "max_turns"),
                ({"type": "result", "subtype": "success", "is_error": True, "result": "Invalid API key · Please run /login"}, "auth"),
                ({"type": "result", "subtype": "error_during_execution", "errors": ["No conversation found with session ID: x"]},
                 "resume_not_found")):
            parser = native.make_parser("claude")
            events = parser.feed(json.dumps(result))
            self.assertTrue(parser.failed)
            self.assertEqual((parser.error_code, events[-1][0]), (code, "error"))

    def test_claude_session_id_must_be_argv_safe(self):
        parser = native.make_parser("claude")
        parser.feed(json.dumps({"type": "system", "subtype": "init", "session_id": "--dangerous"}))
        self.assertEqual(parser.session_id, "")
        self.assertEqual(native.make_parser("claude", session_id="-x").session_id, "")

    def test_codex_current_and_legacy_formats(self):
        parser = native.make_parser("codex")
        events = self.feed_all(parser, [
            {"type": "thread.started", "thread_id": "thr-1"},
            {"type": "item.started", "item": {"id": "c", "type": "command_execution", "command": "ls"}},
            {"type": "item.completed", "item": {"id": "c", "type": "command_execution", "exit_code": 2, "aggregated_output": "boom"}},
            {"type": "item.completed", "item": {"id": "f", "type": "file_change", "changes": [{"path": "a.py", "kind": "update"}]}},
            {"type": "item.completed", "item": {"id": "a", "type": "agent_message", "text": "fixed"}},
            "not json at all",
            {"type": "turn.completed", "usage": {"input_tokens": 3}},
        ])
        kinds = [k for k, _ in events]
        self.assertEqual(kinds, ["status", "tool_call", "tool_result", "tool_call", "tool_result", "text_delta"])
        self.assertTrue(events[2][1]["isError"])
        self.assertEqual(events[2][1]["exitCode"], 2)
        self.assertEqual((parser.session_id, parser.final_text, parser.finished), ("thr-1", "fixed", True))
        failed = native.make_parser("codex")
        failed.feed(json.dumps({"type": "turn.failed", "error": {"message": "stream disconnected before completion"}}))
        self.assertEqual((failed.failed, failed.error_code), (True, "network"))
        legacy = native.make_parser("codex")
        events = self.feed_all(legacy, [{"id": "0", "msg": {"type": "session_configured", "session_id": "old-1"}},
                                        {"id": "1", "msg": {"type": "exec_command_begin", "call_id": "x", "command": ["ls"]}},
                                        {"id": "2", "msg": {"type": "exec_command_end", "call_id": "x", "exit_code": 0, "stdout": "a"}},
                                        {"id": "3", "msg": {"type": "task_complete", "last_agent_message": "bye"}}])
        self.assertEqual([k for k, _ in events], ["status", "tool_call", "tool_result"])
        self.assertEqual((legacy.session_id, legacy.final_text), ("old-1", "bye"))

    def test_acp_replay_is_not_recorded_and_unknown_requests_are_refused(self):
        parser = native.make_parser("acp", session_id="acp-1", cwd="/tmp/x")
        self.assertIsNone(parser.initial_input("go"))
        self.assertEqual(parser.outbox[0]["method"], "initialize")
        parser.outbox = []
        parser.feed(json.dumps({"jsonrpc": "2.0", "id": 1, "result": {"agentCapabilities": {"loadSession": True}}}))
        self.assertEqual(parser.outbox[0]["method"], "session/load")
        replay = parser.feed(json.dumps({"jsonrpc": "2.0", "method": "session/update", "params": {
            "sessionId": "acp-1", "update": {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "old"}}}}))
        self.assertEqual(replay, [])
        parser.feed(json.dumps({"jsonrpc": "2.0", "id": 2, "result": {}}))
        self.assertEqual(parser.outbox[-1]["method"], "session/prompt")
        parser.feed(json.dumps({"jsonrpc": "2.0", "id": 77, "method": "fs/read_text_file", "params": {"path": "/etc/passwd"}}))
        self.assertEqual(parser.outbox[-1]["error"]["code"], -32601)
        parser.feed(json.dumps({"jsonrpc": "2.0", "id": 3, "result": {"stopReason": "end_turn"}}))
        self.assertTrue(parser.finished and parser.close_stdin and not parser.failed)
        no_load = native.make_parser("acp", session_id="acp-1")
        no_load.initial_input("go")
        no_load.feed(json.dumps({"jsonrpc": "2.0", "id": 1, "result": {"agentCapabilities": {}}}))
        self.assertEqual((no_load.failed, no_load.error_code), (True, "resume_unsupported"))

    def test_coalescer_batches_deltas_and_keeps_order(self):
        sink = []
        clock = [0.0]
        coalescer = native.TextCoalescer(lambda k, d: sink.append((k, d)), max_chars=10, max_age=0.3, clock=lambda: clock[0])
        for piece in ("a", "b", "c"):
            coalescer.add("text_delta", {"text": piece})
        self.assertEqual(sink, [])
        coalescer.add("tool_call", {"name": "x"})
        self.assertEqual(sink, [("text_delta", {"text": "abc"}), ("tool_call", {"name": "x"})])
        coalescer.add("text_delta", {"text": "z"})
        clock[0] = 1.0
        coalescer.tick()
        coalescer.add("text_delta", {"text": "0123456789AB"})
        self.assertEqual([d["text"] for _, d in sink[2:]], ["z", "0123456789AB"])


class NativeRunTests(NativeBase):
    def test_claude_streams_events_and_resumes_the_same_session(self):
        executor, store, queue = self.make()
        started = executor.start({"taskId": "dg_00000000000000000000c1a0", "title": "Fix it", "prompt": "first", "backend": "native",
                                  "runner": "claude", "cwd": str(self.repo), "model": "mock-opus"})
        self.assertEqual((started["backend"], started["status"], started["turn"]), ("native", "queued", 1))
        row = self.finished(executor, started["taskId"])
        self.assertEqual(row["status"], "completed")
        self.assertEqual(row["summary"], "turn 1; history: first")
        session = row["providerSessionId"]
        self.assertTrue(session.startswith("sess-"))
        events = self.events(executor, started["taskId"])
        self.assertEqual([e["seq"] for e in events], list(range(1, len(events) + 1)))
        kinds = [e["kind"] for e in events]
        for kind in ("status", "text_delta", "tool_call", "tool_result", "done"):
            self.assertIn(kind, kinds)
        text = "".join(e["data"]["text"] for e in events if e["kind"] == "text_delta")
        self.assertEqual(text.count("Looking at it."), 1)  # Partial deltas and the full message are not doubled.
        self.assertIn("turn 1; history: first", text)
        tool = [e for e in events if e["kind"] == "tool_call"][0]["data"]
        self.assertEqual((tool["name"], tool["input"]), ("Bash", '{"command":"ls"}'))
        self.assertEqual([e for e in events if e["kind"] == "tool_result"][0]["data"]["output"], "README.md")
        done = events[-1]
        self.assertEqual((done["kind"], done["data"]["status"], done["data"]["sessionId"], done["data"]["costUsd"]),
                         ("done", "completed", session, 0.01))
        first_argv = self.argv_log()[0]["argv"]
        self.assertNotIn("--resume", first_argv)
        self.assertEqual(first_argv[-2:], ["--model", "mock-opus"])
        # Turn 2 continues the provider's own session.
        last = events[-1]["seq"]
        sent = executor.send({"taskId": started["taskId"], "prompt": "second", "turn": 2})
        self.assertEqual((sent["turn"], sent["status"]), (2, "queued"))
        self.assertTrue(executor.send({"taskId": started["taskId"], "prompt": "second", "turn": 2})["duplicate"])
        row = self.finished(executor, started["taskId"])
        self.assertEqual(row["summary"], "turn 2; history: first | second")
        self.assertEqual(row["providerSessionId"], session)
        second_argv = self.argv_log()[1]["argv"]
        self.assertEqual(second_argv[second_argv.index("--resume") + 1], session)
        newer = self.events(executor, started["taskId"], after=last)
        self.assertTrue(newer and all(e["turn"] == 2 and e["seq"] > last for e in newer))
        self.assertEqual([r["eventId"] for r in self.results(queue)],
                         ["dlg-{}-completed".format(started["taskId"]), "dlg-{}-t2-completed".format(started["taskId"])])
        self.assertEqual(self.results(queue)[1]["data"]["turn"], 2)
        self.assertTrue(self.results(queue)[1]["data"]["canContinue"])

    def test_codex_jsonl_and_exec_resume(self):
        executor, _, _ = self.make()
        started = executor.start({"title": "Codex", "prompt": "run the tests", "backend": "native", "provider": "codex"})
        self.assertEqual(started["runner"], "codex")
        row = self.finished(executor, started["taskId"])
        self.assertEqual((row["status"], row["summary"]), ("completed", "codex says: run the tests"))
        thread = row["providerSessionId"]
        events = self.events(executor, started["taskId"])
        calls = [e["data"] for e in events if e["kind"] in ("tool_call", "tool_result")]
        self.assertEqual([c["name"] for c in calls], ["command_execution", "command_execution"])
        self.assertEqual(calls[1]["output"], "3 passed")
        self.assertEqual(events[-1]["data"]["usage"], {"input_tokens": 10, "output_tokens": 5})
        executor.send({"taskId": started["taskId"], "prompt": "and again"})
        row = self.finished(executor, started["taskId"])
        self.assertEqual((row["turn"], row["summary"], row["providerSessionId"]), (2, "codex says: and again", thread))
        self.assertEqual(self.argv_log()[1]["argv"][-3:], ["resume", thread, "-"])

    def test_acp_agent_session_load_and_permissions(self):
        executor, _, _ = self.make()
        started = executor.start({"title": "Antigravity", "prompt": "look around", "backend": "native", "runner": "agy"})
        row = self.finished(executor, started["taskId"])
        self.assertEqual((row["status"], row["summary"], row["provider"]), ("completed", "ACP heard: look around", "gemini"))
        events = self.events(executor, started["taskId"])
        result = [e["data"] for e in events if e["kind"] == "tool_result"][0]
        self.assertEqual((result["isError"], result["output"]), (True, "perm=no"))  # Permission requests are rejected by default.
        last = events[-1]["seq"]
        executor.send({"taskId": started["taskId"], "prompt": "continue"})
        row = self.finished(executor, started["taskId"])
        self.assertEqual(row["summary"], "ACP heard: continue")
        newer = self.events(executor, started["taskId"], after=last)
        self.assertNotIn("OLD REPLAY", json.dumps(newer))  # session/load replays history; it is not recorded twice.
        self.assertTrue(all("--acp" in e["argv"] for e in self.argv_log()))  # Same argv; the prompt never enters it.
        allowed = executor.start({"title": "Allowed", "prompt": "read it", "backend": "native", "runner": "agy-allow"})
        self.finished(executor, allowed["taskId"])
        result = [e["data"] for e in self.events(executor, allowed["taskId"]) if e["kind"] == "tool_result"][0]
        self.assertEqual((result["isError"], result["output"]), (False, "perm=yes"))

    def test_events_long_poll_and_incremental_reads(self):
        executor, _, _ = self.make()
        started = executor.start({"title": "Poll", "prompt": "sleep a while", "backend": "native", "runner": "claude"})
        began = time.monotonic()
        page = executor.events({"taskId": started["taskId"], "afterSeq": 0, "waitMs": 5000})
        self.assertLess(time.monotonic() - began, 4.5)  # Woken by the first event, not by the timeout.
        self.assertTrue(page["events"])
        self.assertFalse(page["done"])
        wait_for(lambda: self.pid_file.exists() and self.pid_file.read_text().strip())
        cursor = page["nextSeq"]
        executor.cancel({"taskId": started["taskId"]})
        self.finished(executor, started["taskId"])
        rest = executor.events({"taskId": started["taskId"], "afterSeq": cursor, "waitMs": 3000})
        self.assertTrue(all(e["seq"] > cursor for e in rest["events"]))
        self.assertEqual(rest["events"][-1]["kind"], "done")
        self.assertTrue(rest["done"])
        empty = executor.events({"taskId": started["taskId"], "afterSeq": rest["nextSeq"], "waitMs": 3000})
        self.assertEqual((empty["events"], empty["done"]), ([], True))
        for bad in ({"taskId": started["taskId"], "waitMs": 60000}, {"taskId": started["taskId"], "limit": 0},
                    {"taskId": started["taskId"], "afterSeq": -1}, {"taskId": started["taskId"], "extra": 1}):
            with self.assertRaises(bridge.BridgeError):
                executor.events(bad)

    def test_cancel_reaps_the_whole_tree_including_a_setsid_descendant(self):
        executor, _, queue = self.make()
        started = executor.start({"title": "Long", "prompt": "sleep forever", "backend": "native", "runner": "claude"})
        child, escapee = map(int, wait_for(lambda: self.pid_file.exists() and self.pid_file.read_text().split()))
        self.assertNotEqual(os.getpgid(escapee), os.getpgid(child))  # It left the run's process group.
        answer = executor.cancel({"taskId": started["taskId"]})
        self.assertEqual(answer["status"], "cancelled")
        wait_for(lambda: not alive(child) and not alive(escapee), 10)
        self.assertEqual([r["data"]["status"] for r in self.results(queue)], ["cancelled"])
        self.assertTrue(executor.cancel({"taskId": started["taskId"]})["alreadyFinished"])

    def test_timeout_and_error_classes(self):
        saved = bridge.MIN_DELEGATE_TIMEOUT
        bridge.MIN_DELEGATE_TIMEOUT = 1  # Test-only: a real one-second timeout on a real child.
        self.addCleanup(setattr, bridge, "MIN_DELEGATE_TIMEOUT", saved)
        executor, store, _ = self.make()
        slow = executor.start({"title": "Slow", "prompt": "sleep", "backend": "native", "runner": "claude", "timeoutSec": 1})
        row = self.finished(executor, slow["taskId"])
        self.assertEqual((row["status"], row["timedOut"]), ("failed", True))
        self.assertEqual(self.events(executor, slow["taskId"])[-1]["data"]["errorCode"], "timeout")
        limited = executor.start({"title": "Limited", "prompt": "ratelimit please", "backend": "native", "runner": "claude"})
        row = self.finished(executor, limited["taskId"])
        self.assertEqual(row["status"], "failed")
        self.assertTrue(row["summary"].startswith("rate_limit:"))
        # A session the provider no longer knows: classified, and the run can be read back.
        lost = executor.start({"title": "Lost", "prompt": "first", "backend": "native", "runner": "claude"})
        self.finished(executor, lost["taskId"])
        store.update(lost["taskId"], provider_session_id="sess-missing")
        executor.send({"taskId": lost["taskId"], "prompt": "again"})
        row = self.finished(executor, lost["taskId"])
        self.assertEqual(row["status"], "failed")
        self.assertEqual(self.events(executor, lost["taskId"])[-1]["data"]["errorCode"], "resume_not_found")

    def test_send_refusals(self):
        executor, _, _ = self.make()
        cli = executor.start({"title": "Old", "prompt": "hello", "runner": "plain"})
        self.assertEqual(cli["backend"], "cli")
        with self.assertRaises(bridge.BridgeError) as caught:
            executor.send({"taskId": cli["taskId"], "prompt": "more"})
        self.assertEqual(caught.exception.code, "DELEGATE_NOT_NATIVE")
        running = executor.start({"title": "Busy", "prompt": "sleep", "backend": "native", "runner": "claude"})
        wait_for(lambda: self.pid_file.exists())
        with self.assertRaises(bridge.BridgeError) as caught:
            executor.send({"taskId": running["taskId"], "prompt": "more"})
        self.assertEqual((caught.exception.code, caught.exception.status), ("DELEGATE_BUSY", 409))
        executor.cancel({"taskId": running["taskId"]})
        with self.assertRaises(bridge.BridgeError) as caught:
            executor.send({"taskId": running["taskId"], "prompt": "x", "turn": 5})
        self.assertEqual(caught.exception.code, "DELEGATE_TURN_MISMATCH")
        with self.assertRaises(bridge.BridgeError) as caught:
            executor.send({"taskId": "dg_ffffffffffffffffffffffff", "prompt": "x"})
        self.assertEqual(caught.exception.code, "DELEGATE_UNKNOWN")
        with self.assertRaises(bridge.BridgeError) as caught:
            executor.start({"title": "x", "prompt": "x", "backend": "native", "runner": "plain"})
        self.assertEqual(caught.exception.code, "RUNNER_NOT_NATIVE")
        with self.assertRaises(bridge.BridgeError) as caught:
            executor.start({"title": "x", "prompt": "x", "runner": "agy"})
        self.assertEqual(caught.exception.code, "RUNNER_NEEDS_NATIVE")

    def test_restart_stops_an_orphaned_native_tree(self):
        executor, store, queue = self.make()
        started = executor.start({"title": "Orphan", "prompt": "sleep", "backend": "native", "runner": "claude"})
        child, escapee = map(int, wait_for(lambda: self.pid_file.exists() and self.pid_file.read_text().split()))
        leader = wait_for(lambda: store.get(started["taskId"])["pid"])
        self.assertTrue(store.get(started["taskId"])["pid_start"])
        # A second executor over the same database is the bridge after a restart.
        restarted, _, _ = self.make(store=store, queue=queue)
        row = restarted.status({"taskId": started["taskId"]})
        self.assertEqual(row["status"], "failed")
        self.assertTrue(row["summary"].startswith("BRIDGE_RESTARTED"))
        wait_for(lambda: not alive(leader) and not alive(child) and not alive(escapee), 10)
        self.assertEqual(len(self.results(queue)), 1)


class WorktreeTests(NativeBase):
    def test_worktree_is_created_used_and_removed_then_reattached_for_the_next_turn(self):
        base = self.init_repo()
        sibling = self.work / "sibling-wt"
        git(self.repo, "worktree", "add", "-q", "-b", "someone-else", str(sibling))
        executor, _, queue = self.make()
        started = executor.start({"taskId": "dg_0000000000000000000077a1", "title": "Isolated", "prompt": "first", "backend": "native",
                                  "runner": "claude", "isolation": "worktree", "repoPath": str(self.repo), "baseRef": "main"})
        path = started["worktree"]["path"]
        self.assertTrue(path.startswith(str(self.worktrees_root.resolve()) + os.sep))
        self.assertEqual(started["worktree"]["branch"], "haipro/dg_0000000000000000000077a1")
        self.assertEqual(started["cwd"], path)
        row = self.finished(executor, started["taskId"])
        self.assertEqual((row["status"], row["worktree"]["state"]), ("completed", "removed"))
        self.assertEqual(self.argv_log()[0]["cwd"], path)  # The agent ran inside the worktree.
        self.assertFalse(os.path.exists(path))
        self.assertEqual(git(self.repo, "rev-parse", "haipro/dg_0000000000000000000077a1"), base)  # The branch stays.
        self.assertEqual(git(self.repo, "rev-parse", "HEAD"), base)
        self.assertEqual(git(self.repo, "status", "--porcelain"), "")
        self.assertTrue((sibling / "README.md").exists())  # A sibling worktree is never touched.
        self.assertEqual(self.results(queue)[0]["data"]["worktreeState"], "removed")
        kinds = [(e["kind"], e["data"].get("phase")) for e in self.events(executor, started["taskId"])]
        self.assertIn(("status", "worktree_ready"), kinds)
        executor.send({"taskId": started["taskId"], "prompt": "second"})
        row = self.finished(executor, started["taskId"])
        self.assertEqual((row["summary"], row["worktree"]["state"]), ("turn 2; history: first | second", "removed"))
        self.assertEqual(self.argv_log()[1]["cwd"], path)  # Same directory again, so the provider session still fits.
        self.assertTrue((sibling / "README.md").exists())

    def test_dirty_worktree_is_kept_until_cleanup(self):
        base = self.init_repo()
        executor, _, _ = self.make()
        started = executor.start({"title": "Dirty", "prompt": "write notes", "backend": "native", "runner": "claude",
                                  "isolation": "worktree", "repoPath": str(self.repo)})
        row = self.finished(executor, started["taskId"])
        path = row["worktree"]["path"]
        self.assertEqual(row["worktree"]["state"], "kept")
        self.assertTrue((pathlib.Path(path) / "agent-notes.txt").exists())
        self.assertFalse((self.repo / "agent-notes.txt").exists())  # The main checkout never sees the run's files.
        answer = executor.cleanup({"taskId": started["taskId"], "deleteBranch": True})
        self.assertEqual(answer["cleanup"], {"worktree": "removed", "branchDeleted": True})
        self.assertEqual(answer["worktree"]["state"], "deleted")
        self.assertFalse(os.path.exists(path))
        self.assertEqual(git(self.repo, "branch", "--list", "haipro/*"), "")
        self.assertEqual(git(self.repo, "rev-parse", "HEAD"), base)
        with self.assertRaises(bridge.BridgeError) as caught:
            executor.send({"taskId": started["taskId"], "prompt": "more"})
        self.assertEqual(caught.exception.code, "DELEGATE_WORKTREE_DELETED")

    def test_branch_with_commits_is_never_deleted(self):
        self.init_repo()
        executor, _, _ = self.make()
        started = executor.start({"title": "Keep", "prompt": "write notes", "backend": "native", "runner": "claude",
                                  "isolation": "worktree", "repoPath": str(self.repo), "branch": "feature/agent-work",
                                  "cleanupOnFinish": False})
        row = self.finished(executor, started["taskId"])
        self.assertEqual(row["worktree"]["state"], "kept")
        git(row["worktree"]["path"], "add", "agent-notes.txt")
        git(row["worktree"]["path"], "commit", "-q", "-m", "agent work")
        answer = executor.cleanup({"taskId": started["taskId"], "deleteBranch": True})
        self.assertEqual(answer["cleanup"], {"worktree": "removed", "branchDeleted": False, "branchKept": "HAS_COMMITS"})
        self.assertTrue(git(self.repo, "rev-parse", "feature/agent-work"))

    def test_cancel_removes_the_worktree(self):
        self.init_repo()
        executor, _, _ = self.make()
        started = executor.start({"title": "Stop", "prompt": "sleep", "backend": "native", "runner": "claude",
                                  "isolation": "worktree", "repoPath": str(self.repo)})
        wait_for(lambda: self.pid_file.exists() and self.pid_file.read_text().strip())
        self.assertTrue(os.path.isdir(started["worktree"]["path"]))
        executor.cancel({"taskId": started["taskId"]})
        row = self.finished(executor, started["taskId"])
        self.assertEqual((row["status"], row["worktree"]["state"]), ("cancelled", "removed"))
        self.assertFalse(os.path.exists(started["worktree"]["path"]))

    def test_path_and_ref_defenses(self):
        self.init_repo()
        git(self.repo, "branch", "taken")
        (self.repo / "sub").mkdir()
        plain = self.work / "plain"
        plain.mkdir()
        executor, _, _ = self.make()
        base = {"title": "x", "prompt": "x", "backend": "native", "runner": "claude", "isolation": "worktree"}
        cases = (
            ({"repoPath": str(self.repo) + "/../repo"}, "REPO_PATH_INVALID"),
            ({"repoPath": "relative/repo"}, "REPO_PATH_INVALID"),
            ({"repoPath": str(self.outside)}, "REPO_INVALID"),
            ({"repoPath": str(self.work / "missing")}, "CWD_NOT_ALLOWED"),
            ({"repoPath": str(self.repo / "sub")}, "REPO_NOT_TOPLEVEL"),
            ({"repoPath": str(plain)}, "REPO_INVALID"),
            ({"repoPath": str(self.repo), "baseRef": "--upload-pack=evil"}, "WORKTREE_BASE_INVALID"),
            ({"repoPath": str(self.repo), "baseRef": "no-such-branch"}, "WORKTREE_BASE_INVALID"),
            ({"repoPath": str(self.repo), "baseRef": "main..HEAD"}, "WORKTREE_BASE_INVALID"),
            ({"repoPath": str(self.repo), "branch": "../escape"}, "WORKTREE_BRANCH_INVALID"),
            ({"repoPath": str(self.repo), "branch": "-delete"}, "WORKTREE_BRANCH_INVALID"),
            ({"repoPath": str(self.repo), "branch": "taken"}, "WORKTREE_BRANCH_EXISTS"),
            ({"repoPath": str(self.repo), "cwd": str(self.repo)}, "INPUT_INVALID"),
            ({}, "INPUT_INVALID"),
        )
        for extra, code in cases:
            with self.assertRaises(bridge.BridgeError, msg=str(extra)) as caught:
                executor.start(dict(base, **extra))
            self.assertEqual(caught.exception.code, code, extra)
        with self.assertRaises(bridge.BridgeError) as caught:
            executor.start({"title": "x", "prompt": "x", "runner": "plain", "isolation": "worktree", "repoPath": str(self.repo)})
        self.assertEqual(caught.exception.code, "DELEGATE_ISOLATION_UNSUPPORTED")
        self.assertEqual(git(self.repo, "worktree", "list", "--porcelain").count("worktree "), 1)  # Nothing was created.
        no_worktrees, _, _ = self.make(worktrees=False)
        with self.assertRaises(bridge.BridgeError) as caught:
            no_worktrees.start(dict(base, repoPath=str(self.repo)))
        self.assertEqual(caught.exception.code, "WORKTREES_NOT_CONFIGURED")

    def test_manager_refuses_to_remove_anything_it_does_not_manage(self):
        self.init_repo()
        sibling = self.work / "sibling-wt"
        git(self.repo, "worktree", "add", "-q", "-b", "sibling", str(sibling))
        manager = native.WorktreeManager(str(self.worktrees_root))
        root = pathlib.Path(manager.root)
        link = root / "link-out"
        os.symlink(str(sibling), str(link))
        stray = root / "group" / "stray"
        stray.mkdir(parents=True)
        for path, code in ((str(self.repo), "WORKTREE_PATH_INVALID"), (str(sibling), "WORKTREE_PATH_INVALID"),
                           (str(root), "WORKTREE_PATH_INVALID"), (str(root / ".." / "outside"), "WORKTREE_PATH_INVALID"),
                           (str(link), "WORKTREE_PATH_INVALID"), (str(root / "group"), "WORKTREE_PATH_INVALID"),
                           (str(root / "group" / ".." / "group" / "stray"), "WORKTREE_PATH_INVALID"),
                           (str(stray), "WORKTREE_NOT_LINKED")):
            with self.assertRaises(native.NativeError, msg=path) as caught:
                manager.remove(str(self.repo), path)
            self.assertEqual(caught.exception.code, code, path)
        # A linked worktree inside the managed folder that belongs to another repository is not this repo's to remove.
        other = self.work / "other"
        other.mkdir()
        git(other, "init", "-q", "-b", "main")
        git(other, "commit", "-q", "--allow-empty", "-m", "x")
        foreign = root / "group" / "foreign"
        git(other, "worktree", "add", "-q", "-b", "f", str(foreign))
        with self.assertRaises(native.NativeError) as caught:
            manager.remove(str(self.repo), str(foreign))
        self.assertEqual(caught.exception.code, "WORKTREE_NOT_REGISTERED")
        self.assertTrue((sibling / "README.md").exists() and (foreign / ".git").exists() and stray.is_dir())
        with self.assertRaises(native.NativeError):
            native.WorktreeManager("/")
        with self.assertRaises(native.NativeError):
            native.WorktreeManager("relative/dir")


class CompatibilityTests(NativeBase):
    def test_old_calls_and_runner_files_keep_working(self):
        self.write_runners({"mock": {"argv": [sys.executable, "-c", "print('legacy ok')"], "promptVia": "stdin"}})
        executor, _, _ = self.make(worktrees=False)
        started = executor.start({"title": "Legacy", "prompt": "hi", "runner": "mock"})
        self.assertEqual(started["backend"], "cli")
        self.assertNotIn("turn", started)
        row = wait_for(lambda: (lambda r: r if r["status"] != "running" else None)(executor.status({"taskId": started["taskId"]})))
        self.assertEqual((row["status"], row["summary"]), ("completed", "legacy ok"))
        self.assertNotIn("native", executor.describe())
        auto = executor.start({"title": "Auto", "prompt": "hi"})
        self.assertEqual(auto["backend"], "cli")
        wait_for(lambda: executor.status({"taskId": auto["taskId"]})["status"] != "running")
        executor.watchers[auto["taskId"]].join(5)

    def test_runner_file_rules_for_native_fields(self):
        py = sys.executable
        bad = (
            {"argv": [py, "x"], "promptVia": "stdin", "stream": "bogus"},
            {"argv": [py, "x"], "promptVia": "acp", "stream": "claude"},
            {"argv": [py, "x"], "promptVia": "stdin", "stream": "acp"},
            {"argv": [py, "x"], "promptVia": "stdin", "stream": "claude", "resumeArgv": [py, "--resume"]},
            {"argv": [py, "x"], "promptVia": "stdin", "stream": "claude", "resumeArgv": ["relative", "{sessionId}"]},
            {"argv": [py, "x"], "promptVia": "stdin", "stream": "claude", "resumeArgv": [py, "{sessionId}", "{prompt}"]},
            {"argv": [py, "x", "{sessionId}"], "promptVia": "stdin", "stream": "claude"},
            {"argv": [py, "x"], "promptVia": "stdin", "stream": "text", "resumeArgv": [py, "{sessionId}"]},
            {"argv": [py, "x"], "promptVia": "acp", "stream": "acp", "acpPermission": "always"},
        )
        for runner in bad:
            self.write_runners({"r": runner})
            with self.assertRaises(bridge.BridgeError, msg=json.dumps(runner)):
                bridge.load_runners(self.runners_file)

    def test_old_database_gains_native_columns(self):
        path = self.root / "old" / "delegate.sqlite3"
        path.parent.mkdir()
        db = sqlite3.connect(str(path))
        db.execute("CREATE TABLE delegated_tasks (task_id TEXT PRIMARY KEY, title TEXT NOT NULL, runner TEXT NOT NULL,"
                   " model TEXT NOT NULL DEFAULT '', cwd TEXT NOT NULL, status TEXT NOT NULL, summary TEXT NOT NULL DEFAULT '',"
                   " output_tail TEXT NOT NULL DEFAULT '', exit_code INTEGER, timed_out INTEGER NOT NULL DEFAULT 0, pid INTEGER,"
                   " timeout_sec INTEGER NOT NULL, cancel_requested INTEGER NOT NULL DEFAULT 0, prompt_chars INTEGER NOT NULL,"
                   " log_path TEXT NOT NULL, result_seq INTEGER, created_at INTEGER NOT NULL, started_at INTEGER, finished_at INTEGER,"
                   " elapsed_ms INTEGER)")
        db.execute("INSERT INTO delegated_tasks (task_id, title, runner, cwd, status, timeout_sec, prompt_chars, log_path, created_at)"
                   " VALUES ('dg_000000000000000000000001', 'Old', 'mock', '/x', 'completed', 60, 1, '/x.log', 1)")
        db.commit()
        db.close()
        store = bridge.DelegateStore(path)
        self.addCleanup(store.close)
        row = store.get("dg_000000000000000000000001")
        self.assertEqual((row["backend"], row["turns"], row["isolation"], row["provider_session_id"], row["last_seq"]),
                         ("cli", 1, "shared", "", 0))


class SignedNativeTests(NativeBase):
    def node(self):
        executor, _, queue = self.make()
        node = bridge.Node("mac-mini", SECRET, list(bridge.DELEGATE_TASKS), bridge.Deliverer("queue"), queue=queue, delegate=executor)
        return node, executor

    @staticmethod
    def dispatch(node, task, task_input, task_id):
        body = json.dumps({"eventId": task_id, "taskId": task_id, "node": "mac-mini", "task": task, "input": task_input}).encode("utf-8")
        timestamp = str(int(time.time()))
        headers = {"X-HaiPro-Node": "mac-mini", "X-HaiPro-Timestamp": timestamp,
                   "X-HaiPro-Signature": bridge.signature(SECRET, timestamp, "POST", bridge.DISPATCH_PATH, body)}
        _, answer = node.dispatch(headers, body)
        envelope = answer["result"]
        bridge.verify(SECRET, envelope["timestamp"], envelope["signature"], bridge.RESPONSE_METHOD, bridge.DISPATCH_PATH,
                      envelope["payload"].encode("utf-8"))
        return json.loads(envelope["payload"])["result"]

    def test_dispatch_send_events_and_health(self):
        node, executor = self.node()
        health = node.health()["delegate"]
        self.assertEqual(health["native"], {"runners": ["agy", "agy-allow", "claude", "codex"], "resume": ["agy", "agy-allow", "claude", "codex"],
                                            "worktrees": True})
        started = self.dispatch(node, "delegate.start", {"title": "Signed", "prompt": "first", "backend": "native", "runner": "claude"},
                                "rt_000000000000000000000101")
        page = self.dispatch(node, "delegate.events", {"taskId": started["taskId"], "afterSeq": 0, "waitMs": 3000},
                             "rt_000000000000000000000102")
        self.assertTrue(page["events"])
        self.finished(executor, started["taskId"])
        sent = self.dispatch(node, "delegate.send", {"taskId": started["taskId"], "prompt": "second"}, "rt_000000000000000000000103")
        self.assertEqual(sent["turn"], 2)
        self.finished(executor, started["taskId"])
        page = self.dispatch(node, "delegate.events", {"taskId": started["taskId"], "afterSeq": 0, "limit": 200},
                             "rt_000000000000000000000104")
        self.assertEqual(sorted({e["turn"] for e in page["events"]}), [1, 2])
        self.assertTrue(page["done"])

    def test_server_sent_events_are_signed_frames(self):
        node, executor = self.node()
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), bridge.make_handler(node))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        started = executor.start({"title": "Live", "prompt": "first", "backend": "native", "runner": "codex"})
        path = "{}?taskId={}&after=0".format(bridge.DELEGATE_STREAM_PATH, started["taskId"])
        timestamp = str(int(time.time()))
        request = urllib.request.Request("http://127.0.0.1:{}{}".format(server.server_address[1], path), headers={
            "X-HaiPro-Node": "mac-mini", "X-HaiPro-Timestamp": timestamp,
            "X-HaiPro-Signature": bridge.signature(SECRET, timestamp, "GET", path, b"")})
        frames, ended = [], None
        with urllib.request.urlopen(request, timeout=20) as response:
            self.assertTrue(response.headers["Content-Type"].startswith("text/event-stream"))
            event = None
            for raw in response:
                line = raw.decode("utf-8").rstrip("\n")
                if line.startswith("event: "):
                    event = line[len("event: "):]
                elif line.startswith("data: ") and event == "delegate":
                    frame = json.loads(line[len("data: "):])
                    bridge.verify(SECRET, frame["timestamp"], frame["signature"], bridge.RESPONSE_METHOD, path, frame["payload"].encode("utf-8"))
                    frames.append(json.loads(frame["payload"]))
                elif line.startswith("data: ") and event == "end":
                    ended = json.loads(line[len("data: "):])
                    break
        events = [e for f in frames for e in f["result"]["events"]]
        self.assertEqual(ended, {"reason": "done"})
        self.assertEqual([e["seq"] for e in events], list(range(1, len(events) + 1)))
        self.assertEqual(events[-1]["kind"], "done")
        # Unsigned or for a task that is not enabled: refused before any stream starts.
        bad = urllib.request.Request("http://127.0.0.1:{}{}".format(server.server_address[1], path))
        with self.assertRaises(urllib.error.HTTPError) as caught:
            urllib.request.urlopen(bad, timeout=5)
        self.assertEqual(caught.exception.code, 401)
        caught.exception.close()
        limited = bridge.Node("mac-mini", SECRET, ["delegate.status"], bridge.Deliverer("queue"), queue=node.queue, delegate=executor)
        with self.assertRaises(bridge.BridgeError) as refused:
            limited.delegate_stream_open({}, path)
        self.assertEqual(refused.exception.code, "TASK_NOT_ALLOWED")

    def test_reopen_cas_and_concurrent_send_no_aba_duplicate(self):
        """CE-07: DelegateStore.reopen enforces AND turns = ? CAS, and concurrent send() never ABA-executes twice."""
        executor, store, _ = self.make(max_running=8)
        started = executor.start({"title": "CAS", "prompt": "turn one", "backend": "native", "runner": "claude"})
        task_id = started["taskId"]
        first = self.finished(executor, task_id)
        self.assertEqual(first["status"], "completed")
        self.assertEqual(first["turn"], 1)

        # Direct CAS check: reopen with stale expected_turns=0 must fail even when status != 'running'.
        self.assertFalse(store.reopen(task_id, expected_turns=0, status="running", turns=2))
        row = store.get(task_id)
        self.assertEqual(row["status"], "completed")
        self.assertEqual(row["turns"], 1)

        # Concurrent send() for turn=2: exactly one executes turn 2, all others return duplicate=True,
        # even if turn 2 finishes before sibling threads enter the lock (ABA window).
        workers = 8
        barrier = threading.Barrier(workers)
        results = []
        errors = []
        lock = threading.Lock()

        def call_send():
            try:
                barrier.wait(timeout=5)
                res = executor.send({"taskId": task_id, "prompt": "turn two", "turn": 2})
                with lock:
                    results.append(res)
            except Exception as err:
                with lock:
                    errors.append(err)

        threads = [threading.Thread(target=call_send) for _ in range(workers)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=15)

        self.assertEqual(errors, [], "concurrent turn=2 sends must not raise errors")
        self.assertEqual(len(results), workers)
        fresh = [r for r in results if not r.get("duplicate")]
        dupes = [r for r in results if r.get("duplicate")]
        self.assertEqual(len(fresh), 1)
        self.assertEqual(len(dupes), workers - 1)
        second = self.finished(executor, task_id)
        self.assertEqual(second["status"], "completed")
        self.assertEqual(second["turn"], 2)
        invocations = [json.loads(line) for line in self.argv_file.read_text(encoding="utf-8").splitlines() if line.strip()]
        self.assertEqual(len(invocations), 2, f"expected exactly 2 claude invocations (turn 1 + turn 2), got {len(invocations)}")


if __name__ == "__main__":
    unittest.main()

"""Host tests for delegated work with a named provider, model and effort on two engines.

* T3 Server: a real JSON-RPC 2.0 HTTP server on loopback (thread.start / thread.show / thread.interrupt) and a mock
  ``t3`` command (the stock ``thread start|show --json`` CLI) record exactly what the bridge sent, so success,
  cancel, errors, the bearer token and argv/stdin separation are checked end to end.
* CLI fallback: runner templates chosen by provider, ``effortArgv``, and prompts that never reach a shell.

No real T3 Server, agent CLI or credential is used; every path is a temporary directory.
"""
import http.server
import importlib.util
import json
import os
import pathlib
import sqlite3
import sys
import tempfile
import textwrap
import threading
import time
import unittest

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_delegate_t3", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)

# Test-only bearer token; real tokens live in owner-only files outside any repository.
TOKEN = "test-token-0123456789abcdef"
INJECTION = "$(touch /tmp/haipro-pwned); `id`; echo 'quoted' && rm -rf ~ | cat"

MOCK_T3 = textwrap.dedent('''\
    import json, os, sys
    state_path = os.environ["MOCK_T3_STATE"]
    with open(state_path) as handle:
        state = json.load(handle)
    args = sys.argv[1:]
    stdin = sys.stdin.read() if "-" in args else ""
    state.setdefault("calls", []).append({"argv": args, "stdin": stdin})
    def save():
        with open(state_path, "w") as handle:
            json.dump(state, handle)
    if args[:2] == ["thread", "start"]:
        if state.get("startFails"):
            save(); sys.stderr.write("no such project\\n"); sys.exit(1)
        save(); print(json.dumps({"threadId": "thr-cli-1", "status": "starting"})); sys.exit(0)
    if args[:2] == ["thread", "show"]:
        shows = state.get("shows", [])
        index = min(state.get("showIndex", 0), len(shows) - 1)
        state["showIndex"] = state.get("showIndex", 0) + 1
        save(); print(json.dumps(shows[index])); sys.exit(0)
    if args[:2] == ["thread", "interrupt"]:
        state["interrupted"] = args[2]
        save(); sys.exit(0)
    save(); sys.exit(2)
''')

MOCK_AGENT = textwrap.dedent('''\
    import sys
    prompt = sys.stdin.read()
    print("argv=" + "|".join(sys.argv[1:]))
    print("prompt=" + prompt)
''')


def wait_for(predicate, timeout=10.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        value = predicate()
        if value:
            return value
        time.sleep(0.02)
    raise AssertionError("condition not met in {} s".format(timeout))


def show(status, text="", pending=0):
    messages = [{"role": "assistant", "runId": "run-1", "text": text}] if text else []
    return {"thread": {"threadId": "thr-1", "status": status, "pendingRequestCount": pending}, "messages": messages}


class FakeT3Server:
    """A loopback JSON-RPC 2.0 server with the three methods the bridge's jsonrpc transport calls."""

    def __init__(self):
        self.calls, self.headers = [], []
        self.shows = [show("running", "working on it"), show("completed", "All tests pass; PR opened")]
        self.show_index = 0
        self.start_error = None
        self.interrupted = []
        owner = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                owner.calls.append(body)
                owner.headers.append(dict(self.headers))
                method, params = body["method"], body["params"]
                if self.headers.get("Authorization") != "Bearer " + TOKEN:
                    answer = {"jsonrpc": "2.0", "id": body["id"], "error": {"code": "UNAUTHORIZED", "message": "token"}}
                elif method == "thread.start":
                    answer = {"jsonrpc": "2.0", "id": body["id"], "error": owner.start_error} if owner.start_error else \
                        {"jsonrpc": "2.0", "id": body["id"], "result": {"threadId": "thr-1", "status": "starting"}}
                elif method == "thread.show":
                    result = owner.shows[min(owner.show_index, len(owner.shows) - 1)]
                    owner.show_index += 1
                    answer = {"jsonrpc": "2.0", "id": body["id"], "result": result}
                elif method == "thread.interrupt":
                    owner.interrupted.append(params["threadId"])
                    owner.shows = [show("interrupted", "stopped by request")]
                    owner.show_index = 0
                    answer = {"jsonrpc": "2.0", "id": body["id"], "result": {}}
                else:
                    answer = {"jsonrpc": "2.0", "id": body["id"], "error": {"code": -32601, "message": "method"}}
                data = json.dumps(answer).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.url = "http://127.0.0.1:{}/rpc".format(self.server.server_address[1])

    def close(self):
        self.server.shutdown()
        self.server.server_close()

    def methods(self):
        return [c["method"] for c in self.calls]


class Base(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name).resolve()
        self.work = self.root / "work"
        (self.work / "repo").mkdir(parents=True)
        self.token_file = self.root / "t3.token"
        self.token_file.write_text(TOKEN + "\n", encoding="utf-8")
        os.chmod(str(self.token_file), 0o600)

    def owner_file(self, name, data):
        path = self.root / name
        path.write_text(json.dumps(data), encoding="utf-8")
        os.chmod(str(path), 0o600)
        return path

    def make(self, t3=None, runners=None, roots=True, client=None, max_running=2, t3_state_db=None):
        state = self.root / "state"
        queue = bridge.EventQueue(state / "events.sqlite3")
        store = bridge.DelegateStore(state / "delegate.sqlite3")
        self.addCleanup(queue.close)
        self.addCleanup(store.close)
        executor = bridge.DelegateExecutor("mac-mini", store, queue, runners or {}, bridge.parse_roots([str(self.work)]) if roots else [],
                                           state / "delegate-logs", max_running=max_running, kill_grace=0.5, t3=t3,
                                           t3_client_impl=client, t3_poll=0.05,
                                           t3_state_db=str(t3_state_db or self.root / "no-t3-state.sqlite"))
        self.addCleanup(self.join, executor)
        return executor, store, queue

    @staticmethod
    def join(executor):
        for task_id in list(executor.wakeups):
            executor.store.update(task_id, cancel_requested=1)
            wake = executor.wakeups.get(task_id)
            if wake:
                wake.set()
        for process in list(executor.processes.values()):
            if process.poll() is None:
                executor.terminate(process)
        for watcher in list(executor.watchers.values()):
            watcher.join(10)

    def closed(self, executor, task_id):
        return wait_for(lambda: (lambda r: r if r["status"] not in ("queued", "running") else None)(executor.status({"taskId": task_id})))

    @staticmethod
    def results(queue):
        rows, _ = queue.page(0, 100)
        return [json.loads(body)["data"] for _, body in rows if json.loads(body).get("topic") == bridge.DELEGATE_RESULT_TOPIC]

    def jsonrpc_config(self, server, **extra):
        data = {"schema": bridge.T3_SCHEMA, "transport": "jsonrpc", "t3Endpoint": server.url, "t3TokenFile": str(self.token_file),
                "defaultProjectId": "proj-main", "defaultModels": {"claude": "claude-opus-5-5"}}
        data.update(extra)
        return bridge.parse_t3_config(data)


class T3JsonRpcTests(Base):
    def setUp(self):
        super().setUp()
        self.server = FakeT3Server()
        self.addCleanup(self.server.close)

    def test_success_queued_running_completed_with_thread_and_summary(self):
        executor, store, queue = self.make(t3=self.jsonrpc_config(self.server))
        answer = executor.start({"taskId": "dg_00000000000000000000a001", "title": "Fix the flaky test", "prompt": INJECTION,
                                 "provider": "claudeAgent", "model": "claude-fable-5-2", "effort": "max"})
        self.assertEqual(answer["status"], "queued")
        self.assertEqual((answer["backend"], answer["provider"], answer["model"], answer["effort"]), ("t3", "claude", "claude-fable-5-2", "max"))
        row = self.closed(executor, answer["taskId"])
        self.assertEqual(row["status"], "completed")
        self.assertEqual(row["remoteThreadId"], "thr-1")
        self.assertEqual(row["summary"], "All tests pass; PR opened")
        start = self.server.calls[0]
        self.assertEqual(start["method"], "thread.start")
        self.assertEqual(start["params"], {"project": "proj-main", "message": INJECTION, "title": "Fix the flaky test",
                                           "provider": "claudeAgent", "model": "claude-fable-5-2", "effort": "max"})
        self.assertTrue(all(h.get("Authorization") == "Bearer " + TOKEN for h in self.server.headers))
        events = self.results(queue)
        self.assertEqual(len(events), 1)
        self.assertEqual({k: events[0][k] for k in ("status", "provider", "model", "effort", "backend", "remoteThreadId")},
                         {"status": "completed", "provider": "claude", "model": "claude-fable-5-2", "effort": "max", "backend": "t3",
                          "remoteThreadId": "thr-1"})
        # The token is read per call and never stored or sent to the phone.
        dump = json.dumps(events) + json.dumps(row) + json.dumps(executor.describe())
        self.assertNotIn(TOKEN, dump)
        with sqlite3.connect(str(self.root / "state" / "delegate.sqlite3")) as db:
            self.assertNotIn(TOKEN, json.dumps(db.execute("SELECT * FROM delegated_tasks").fetchall()))

    def test_running_state_is_reported_while_open(self):
        self.server.shows = [show("running", "step 2 of 5")]
        executor, _, _ = self.make(t3=self.jsonrpc_config(self.server))
        answer = executor.start({"title": "Long run", "prompt": "go", "provider": "claude"})
        live = wait_for(lambda: (lambda r: r if r["status"] == "running" else None)(executor.status({"taskId": answer["taskId"]})))
        self.assertEqual(live["remoteThreadId"], "thr-1")
        self.assertEqual(live["summary"], "step 2 of 5")
        self.assertEqual(live["model"], "claude-opus-5-5", "the provider's default model fills an empty model")
        self.assertEqual(executor.list({"status": "running"})["running"], 1)

    def test_cancel_interrupts_the_thread(self):
        self.server.shows = [show("running", "busy")]
        executor, _, queue = self.make(t3=self.jsonrpc_config(self.server))
        answer = executor.start({"title": "Stop me", "prompt": "go", "provider": "claude"})
        wait_for(lambda: executor.status({"taskId": answer["taskId"]})["status"] == "running")
        cancelled = executor.cancel({"taskId": answer["taskId"]})
        self.assertEqual(cancelled["status"], "cancelled")
        self.assertIn("T3 thread interrupted", cancelled["summary"])
        self.assertEqual(self.server.interrupted, ["thr-1"])
        self.assertEqual([e["status"] for e in self.results(queue)], ["cancelled"])
        self.assertTrue(executor.cancel({"taskId": answer["taskId"]})["alreadyFinished"])

    def test_rpc_error_and_bad_token_fail_the_run(self):
        self.server.start_error = {"code": "PROJECT_NOT_FOUND", "message": "no project"}
        executor, _, queue = self.make(t3=self.jsonrpc_config(self.server))
        failed = self.closed(executor, executor.start({"title": "Broken", "prompt": "go", "provider": "claude"})["taskId"])
        self.assertEqual(failed["status"], "failed")
        self.assertEqual(failed["summary"], "T3_START_FAILED: T3_ERROR:PROJECT_NOT_FOUND")
        self.server.start_error = None
        self.token_file.write_text("wrong-token\n", encoding="utf-8")
        denied = self.closed(executor, executor.start({"title": "Denied", "prompt": "go", "provider": "claude"})["taskId"])
        self.assertEqual(denied["summary"], "T3_START_FAILED: T3_ERROR:UNAUTHORIZED")
        self.assertEqual([e["status"] for e in self.results(queue)], ["failed", "failed"])

    def test_remote_failure_and_waiting_states(self):
        self.server.shows = [show("running", "", pending=1), show("failed", "build broke")]
        executor, _, _ = self.make(t3=self.jsonrpc_config(self.server))
        row = self.closed(executor, executor.start({"title": "x", "prompt": "go", "provider": "claude"})["taskId"])
        self.assertEqual((row["status"], row["summary"]), ("failed", "build broke"))

    def test_bridge_restart_follows_the_thread_again(self):
        self.server.shows = [show("running", "busy")]
        config = self.jsonrpc_config(self.server)
        executor, store, _ = self.make(t3=config)
        task_id = executor.start({"title": "Survive", "prompt": "go", "provider": "claude"})["taskId"]
        wait_for(lambda: store.get(task_id)["remote_thread_id"] == "thr-1")
        # Simulate the old process dying: its follower stops without closing the run.
        executor.wakeups.clear()
        self.server.shows = [show("completed", "finished after restart")]
        queue2 = bridge.EventQueue(self.root / "state" / "events.sqlite3")
        self.addCleanup(queue2.close)
        again = bridge.DelegateExecutor("mac-mini", store, queue2, {}, [], self.root / "logs", t3=config, t3_poll=0.05,
                                        t3_state_db=str(self.root / "no-t3-state.sqlite"))
        self.addCleanup(self.join, again)
        row = self.closed(again, task_id)
        self.assertEqual((row["status"], row["summary"]), ("completed", "finished after restart"))


class T3CliTests(Base):
    def setUp(self):
        super().setUp()
        self.mock = self.root / "mock_t3.py"
        self.mock.write_text(MOCK_T3, encoding="utf-8")
        self.state = self.root / "t3-state.json"
        self.write_state({"shows": [{"thread": {"threadId": "thr-cli-1", "status": "running"}, "messages": []},
                                    {"thread": {"threadId": "thr-cli-1", "status": "completed"},
                                     "messages": [{"role": "user", "text": "ignored"}, {"role": "assistant", "text": "Release notes drafted"}]}]})
        os.environ["MOCK_T3_STATE"] = str(self.state)
        self.addCleanup(os.environ.pop, "MOCK_T3_STATE", None)

    def write_state(self, data):
        self.state.write_text(json.dumps(data), encoding="utf-8")

    def read_state(self):
        return json.loads(self.state.read_text(encoding="utf-8"))

    def config(self, **extra):
        data = {"schema": bridge.T3_SCHEMA, "transport": "cli", "t3Argv": [sys.executable, str(self.mock)],
                "defaultProjectId": "proj-main", "providerMap": {"claudeAgent": "claudeAgent", "codex": "codex", "antigravity": "antigravity"},
                "defaultModels": {"gemini": "gemini-4-neon"}}
        data.update(extra)
        return bridge.parse_t3_config(data)

    def test_argv_shape_prompt_on_stdin_and_completion(self):
        executor, _, queue = self.make(t3=self.config())
        answer = executor.start({"title": "Draft notes", "prompt": INJECTION, "provider": "antigravity", "cwd": str(self.work / "repo")})
        row = self.closed(executor, answer["taskId"])
        self.assertEqual((row["status"], row["summary"], row["remoteThreadId"]), ("completed", "Release notes drafted", "thr-cli-1"))
        self.assertEqual((row["provider"], row["model"], row["backend"]), ("gemini", "gemini-4-neon", "t3"))
        start = self.read_state()["calls"][0]
        self.assertEqual(start["argv"], ["thread", "start", "--json", "--title", "Draft notes", "--provider", "antigravity",
                                         "--model", "gemini-4-neon", str(self.work / "repo"), "-"])
        self.assertEqual(start["stdin"], INJECTION, "the prompt travels on stdin only")
        self.assertFalse(any(INJECTION in part for part in start["argv"]))
        self.assertFalse(os.path.exists("/tmp/haipro-pwned"))
        show_call = self.read_state()["calls"][1]["argv"]
        self.assertEqual(show_call, ["thread", "show", "--json", "--messages", "3", "thr-cli-1"])
        self.assertEqual(self.results(queue)[0]["remoteThreadId"], "thr-cli-1")

    def test_auto_without_provider_uses_the_project_default(self):
        executor, _, _ = self.make(t3=self.config())
        row = self.closed(executor, executor.start({"title": "Anything", "prompt": "go"})["taskId"])
        self.assertEqual(row["provider"], "auto")
        self.assertNotIn("--provider", self.read_state()["calls"][0]["argv"])

    def test_cancel_with_interrupt_argv(self):
        self.write_state({"shows": [{"thread": {"threadId": "thr-cli-1", "status": "running"}, "messages": []}]})
        executor, _, _ = self.make(t3=self.config(interruptArgv=[sys.executable, str(self.mock), "thread", "interrupt", "{threadId}"]))
        task_id = executor.start({"title": "Stop", "prompt": "go", "provider": "codex", "model": "gpt-6.2-sol"})["taskId"]
        wait_for(lambda: executor.status({"taskId": task_id})["status"] == "running")
        cancelled = executor.cancel({"taskId": task_id})
        self.assertEqual(cancelled["status"], "cancelled")
        self.assertEqual(self.read_state()["interrupted"], "thr-cli-1")
        self.assertIn("T3 thread interrupted", cancelled["summary"])
        self.assertTrue(executor.describe()["t3"]["cancel"])

    def test_cancel_without_interrupt_is_honest(self):
        self.write_state({"shows": [{"thread": {"threadId": "thr-cli-1", "status": "running"}, "messages": []}]})
        executor, _, _ = self.make(t3=self.config())
        task_id = executor.start({"title": "Stop", "prompt": "go", "provider": "codex", "model": "gpt-6.2-sol"})["taskId"]
        wait_for(lambda: executor.status({"taskId": task_id})["status"] == "running")
        cancelled = executor.cancel({"taskId": task_id})
        self.assertEqual(cancelled["status"], "cancelled")
        self.assertIn("left to finish (no interrupt configured)", cancelled["summary"])
        self.assertFalse(executor.describe()["t3"]["cancel"])

    def test_cli_start_failure(self):
        self.write_state({"startFails": True, "shows": [{}]})
        executor, _, _ = self.make(t3=self.config())
        row = self.closed(executor, executor.start({"title": "x", "prompt": "go", "provider": "claude", "model": "claude-opus-5-5"})["taskId"])
        self.assertEqual(row["status"], "failed")
        self.assertTrue(row["summary"].startswith("T3_START_FAILED: T3_COMMAND_FAILED:no such project"), row["summary"])


class CliFallbackTests(Base):
    def setUp(self):
        super().setUp()
        self.agent = self.root / "agent.py"
        self.agent.write_text(MOCK_AGENT, encoding="utf-8")
        self.runners = bridge.load_runners(self.owner_file("runners.json", {"schema": bridge.DELEGATE_RUNNERS_SCHEMA, "runners": {
            "claude": {"argv": [sys.executable, str(self.agent), "claude"], "promptVia": "stdin", "modelArgv": ["--model", "{model}"],
                       "effortArgv": ["--effort", "{effort}"]},
            "codex": {"argv": [sys.executable, str(self.agent), "codex"], "promptVia": "stdin", "modelArgv": ["-m", "{model}"]},
            "agy": {"argv": [sys.executable, str(self.agent), "agy"], "promptVia": "stdin", "modelArgv": ["--model", "{model}"]},
        }}))

    def test_provider_picks_the_runner_and_effort_reaches_argv(self):
        executor, _, queue = self.make(runners=self.runners)
        claude = executor.start({"title": "Plan", "prompt": INJECTION, "provider": "claudeAgent", "model": "claude-opus-5-5", "effort": "max"})
        self.assertEqual((claude["backend"], claude["runner"], claude["provider"], claude["effort"]), ("cli", "claude", "claude", "max"))
        row = self.closed(executor, claude["taskId"])
        self.assertIn("argv=claude|--model|claude-opus-5-5|--effort|max", row["outputTail"])
        self.assertIn("prompt=" + INJECTION, row["outputTail"], "the prompt arrives literally on stdin")
        self.assertFalse(os.path.exists("/tmp/haipro-pwned"))
        gemini = executor.start({"title": "Research", "prompt": "go", "provider": "antigravity", "effort": "high"})
        self.assertEqual((gemini["runner"], gemini["provider"], gemini["effort"]), ("agy", "gemini", ""),
                         "a runner without effortArgv does not claim the effort")
        codex = self.closed(executor, executor.start({"title": "Ops", "prompt": "go", "provider": "codex", "model": "gpt-6.2-sol",
                                                       "backend": "cli"})["taskId"])
        self.assertIn("argv=codex|-m|gpt-6.2-sol", codex["outputTail"])
        self.closed(executor, gemini["taskId"])
        self.assertEqual({e["provider"] for e in self.results(queue)}, {"claude", "gemini", "codex"})
        self.assertEqual({e["backend"] for e in self.results(queue)}, {"cli"})

    def test_auto_falls_back_to_cli_and_t3_without_config_is_refused(self):
        executor, _, _ = self.make(runners=self.runners)
        auto = executor.start({"title": "Anything", "prompt": "go"})
        self.assertEqual((auto["backend"], auto["runner"]), ("cli", "claude"))
        with self.assertRaises(bridge.BridgeError) as refused:
            executor.start({"title": "x", "prompt": "go", "backend": "t3"})
        self.assertEqual(refused.exception.code, "T3_NOT_CONFIGURED")

    def test_explicit_runner_keeps_cli_even_with_t3(self):
        server = FakeT3Server()
        self.addCleanup(server.close)
        executor, _, _ = self.make(runners=self.runners, t3=self.jsonrpc_config(server))
        legacy = executor.start({"title": "Legacy", "prompt": "go", "runner": "codex"})
        self.assertEqual(legacy["backend"], "cli")
        routed = executor.start({"title": "Routed", "prompt": "go", "provider": "claude"})
        self.assertEqual(routed["backend"], "t3")
        with self.assertRaises(bridge.BridgeError) as mismatch:
            executor.start({"title": "x", "prompt": "go", "runner": "codex", "provider": "claude"})
        self.assertEqual(mismatch.exception.code, "RUNNER_PROVIDER_MISMATCH")

    def test_validation(self):
        executor, _, _ = self.make(runners=self.runners)
        cases = [({"provider": "mistral"}, "DELEGATE_PROVIDER_INVALID"), ({"effort": "ultra"}, "DELEGATE_EFFORT_INVALID"),
                 ({"backend": "ssh"}, "DELEGATE_BACKEND_INVALID"), ({"model": "--dangerously-skip-permissions"}, "DELEGATE_MODEL_INVALID"),
                 ({"model": "a b"}, "DELEGATE_MODEL_INVALID"), ({"title": "-rf"}, "DELEGATE_TITLE_INVALID"),
                 ({"shell": "sh -c"}, "INPUT_INVALID"), ({"cwd": str(self.work / "missing")}, "CWD_NOT_ALLOWED")]
        for extra, code in cases:
            task = dict({"title": "ok", "prompt": "go", "provider": "claude"}, **extra)
            with self.assertRaises(bridge.BridgeError, msg=str(extra)) as refused:
                executor.start(task)
            self.assertEqual(refused.exception.code, code, extra)


class ConfigTests(Base):
    def base(self, **extra):
        data = {"schema": bridge.T3_SCHEMA, "transport": "jsonrpc", "t3Endpoint": "http://127.0.0.1:9/rpc", "defaultProjectId": "p"}
        data.update(extra)
        return data

    def test_loader_rules(self):
        path = self.owner_file("t3.json", self.base(providerMap={"claudeAgent": "claudeAgent", "antigravity": "antigravity"}))
        config = bridge.load_t3_config(path)
        self.assertEqual(config["providerMap"], {"claude": "claudeAgent", "gemini": "antigravity"})
        os.chmod(str(path), 0o644)
        with self.assertRaises(bridge.BridgeError) as loose:
            bridge.load_t3_config(path)
        self.assertEqual(loose.exception.code, "T3_CONFIG_PERMISSIONS")
        for bad, code in [(self.base(t3Endpoint="http://example.net/rpc"), "T3_ENDPOINT_NOT_LOOPBACK"),
                          (self.base(extra=1), "T3_CONFIG_INVALID"), (self.base(transport="ssh"), "T3_CONFIG_INVALID"),
                          (self.base(defaultProjectId="--all"), "T3_CONFIG_INVALID"),
                          (self.base(providerMap={"mistral": "m"}), "T3_CONFIG_INVALID"),
                          ({"schema": bridge.T3_SCHEMA, "transport": "cli", "t3Argv": ["t3"]}, "T3_CONFIG_INVALID"),
                          ({"schema": bridge.T3_SCHEMA, "transport": "cli", "t3Argv": ["/bin/t3"], "interruptArgv": ["/bin/t3", "{prompt}"]},
                           "T3_CONFIG_INVALID")]:
            with self.assertRaises(bridge.BridgeError, msg=str(bad)) as refused:
                bridge.parse_t3_config(bad)
            self.assertEqual(refused.exception.code, code, bad)
        self.assertEqual(bridge.parse_t3_config(self.base(t3Endpoint="https://t3.example.net/rpc"))["t3Endpoint"], "https://t3.example.net/rpc")
        loose_token = self.root / "loose.token"
        loose_token.write_text("x", encoding="utf-8")
        os.chmod(str(loose_token), 0o644)
        with self.assertRaises(bridge.BridgeError) as token:
            bridge.parse_t3_config(self.base(t3TokenFile=str(loose_token)))
        self.assertEqual(token.exception.code, "T3_TOKEN_PERMISSIONS")

    def test_provider_names_and_progress_mapping(self):
        self.assertEqual([bridge.normalize_provider(v) for v in ("claudeAgent", "antigravity", "agy", "Codex", "auto", "bash", 7)],
                         ["claude", "gemini", "gemini", "codex", "auto", None, None])
        self.assertEqual(bridge.t3_progress(show("completed", "done")), ("completed", "done"))
        self.assertEqual(bridge.t3_progress(show("interrupted")), ("cancelled", ""))
        self.assertEqual(bridge.t3_progress(show("error"))[0], "failed")
        self.assertEqual(bridge.t3_progress(show("starting")), ("queued", ""))
        self.assertEqual(bridge.t3_progress(show("idle")), ("queued", ""))
        self.assertEqual(bridge.t3_progress(show("idle"), seen_running=True), ("completed", ""))
        self.assertEqual(bridge.t3_progress(show("running", pending=2)), ("running", "waiting for an answer in T3"))
        self.assertEqual(bridge._thread_id_of({"thread": {"threadId": "abc"}}), "abc")
        self.assertEqual(bridge._thread_id_of("noise line\nthr-9\n"), "thr-9")
        self.assertIsNone(bridge._thread_id_of({"threadId": "-rf"}))

    def test_t3_only_executor_and_old_database(self):
        state = self.root / "state"
        state.mkdir()
        db_path = state / "delegate.sqlite3"
        with sqlite3.connect(str(db_path)) as db:
            db.execute("CREATE TABLE delegated_tasks (task_id TEXT PRIMARY KEY, title TEXT NOT NULL, runner TEXT NOT NULL,"
                       " model TEXT NOT NULL DEFAULT '', cwd TEXT NOT NULL, status TEXT NOT NULL, summary TEXT NOT NULL DEFAULT '',"
                       " output_tail TEXT NOT NULL DEFAULT '', exit_code INTEGER, timed_out INTEGER NOT NULL DEFAULT 0, pid INTEGER,"
                       " timeout_sec INTEGER NOT NULL, cancel_requested INTEGER NOT NULL DEFAULT 0, prompt_chars INTEGER NOT NULL,"
                       " log_path TEXT NOT NULL, result_seq INTEGER, created_at INTEGER NOT NULL, started_at INTEGER, finished_at INTEGER,"
                       " elapsed_ms INTEGER)")
            db.execute("INSERT INTO delegated_tasks (task_id, title, runner, cwd, status, timeout_sec, prompt_chars, log_path, created_at,"
                       " elapsed_ms) VALUES ('dg_00000000000000000000b001', 'Old', 'claude', '/w', 'completed', 60, 1, '', 1, 5)")
        server = FakeT3Server()
        self.addCleanup(server.close)
        executor, _, _ = self.make(t3=self.jsonrpc_config(server), roots=False)
        old = executor.status({"taskId": "dg_00000000000000000000b001"})
        self.assertEqual((old["backend"], old["provider"], old["remoteThreadId"]), ("cli", "", ""))
        started = executor.start({"title": "x", "prompt": "go", "provider": "claude", "cwd": str(self.work)})
        self.assertEqual(started["cwd"], str(self.work))
        with self.assertRaises(bridge.BridgeError) as bad_dir:
            executor.start({"title": "x", "prompt": "go", "provider": "claude", "cwd": str(self.work / "missing")})
        self.assertEqual(bad_dir.exception.code, "CWD_NOT_ALLOWED")
        with self.assertRaises(bridge.BridgeError) as no_cli:
            executor.start({"title": "x", "prompt": "go", "backend": "cli"})
        self.assertEqual(no_cli.exception.code, "RUNNER_NOT_ALLOWED")


class FakeT3State:
    """A T3 Server state database with the one projection table the bridge mirrors (only the columns it reads)."""

    def __init__(self, path, thread_id):
        self.path, self.thread_id, self.ordinal = str(path), thread_id, 1000000
        with sqlite3.connect(self.path) as db:
            db.execute("CREATE TABLE orchestration_v2_projection_turn_items (turn_item_id TEXT PRIMARY KEY, thread_id TEXT NOT NULL,"
                       " run_id TEXT, node_id TEXT, provider_thread_id TEXT, provider_turn_id TEXT, parent_item_id TEXT,"
                       " ordinal INTEGER NOT NULL, type TEXT NOT NULL, status TEXT NOT NULL, updated_at TEXT NOT NULL, payload_json TEXT NOT NULL)")
        self.tick = 0

    def stamp(self):
        self.tick += 1
        return "2026-12-08T00:00:{:02d}.{:03d}Z".format(self.tick // 1000, self.tick % 1000)

    def put(self, item_id, kind, status, run=1, parent=None, **payload):
        with sqlite3.connect(self.path) as db:
            row = db.execute("SELECT ordinal FROM orchestration_v2_projection_turn_items WHERE turn_item_id = ?", (item_id,)).fetchone()
            if row is None:
                self.ordinal += 1
            ordinal = row[0] if row else self.ordinal
            body = dict(payload, type=kind, status=status)
            db.execute("INSERT OR REPLACE INTO orchestration_v2_projection_turn_items (turn_item_id, thread_id, run_id, parent_item_id,"
                       " ordinal, type, status, updated_at, payload_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                       (item_id, self.thread_id, "run:thread:{}:ordinal:{}".format(self.thread_id, run), parent, ordinal, kind, status,
                        self.stamp(), json.dumps(body)))


class T3ActivityTests(Base):
    """A T3-backed run streams its thread's activity through delegate.events like a native run (no more DELEGATE_NOT_NATIVE)."""

    def setUp(self):
        super().setUp()
        self.server = FakeT3Server()
        self.addCleanup(self.server.close)
        self.t3_state = FakeT3State(self.root / "statev2.sqlite", "thr-1")

    def read(self, executor, task_id, after=0, **extra):
        return executor.handle("delegate.events", dict({"taskId": task_id, "afterSeq": after, "limit": 200}, **extra))

    def test_activity_streams_incrementally_then_done(self):
        self.server.shows = [show("running", "working")]
        executor, store, _ = self.make(t3=self.jsonrpc_config(self.server), t3_state_db=self.t3_state.path)
        task_id = executor.start({"title": "Stream me", "prompt": "Fix the build", "provider": "claude"})["taskId"]
        wait_for(lambda: store.get(task_id)["remote_thread_id"] == "thr-1")
        state = self.t3_state
        state.put("u1", "user_message", "completed", text="Fix the build")
        state.put("r1", "reasoning", "running", text="Looking at", streaming=True)
        first = self.read(executor, task_id)
        self.assertEqual(first["status"], "running")
        self.assertFalse(first["done"])
        self.assertEqual([(e["kind"], e["data"].get("text")) for e in first["events"]],
                         [("user_message", "Fix the build"), ("reasoning", "Looking at")])
        # The thinking grows, a command starts: only the new text and the call come next.
        state.put("r1", "reasoning", "completed", text="Looking at the failing test.")
        state.put("c1", "command_execution", "running", input="npm test")
        second = self.read(executor, task_id, first["nextSeq"])
        self.assertEqual([(e["kind"], e["data"].get("text") or e["data"].get("name")) for e in second["events"]],
                         [("reasoning", " the failing test."), ("tool_call", "Bash")])
        self.assertEqual(second["events"][1]["data"]["input"], {"command": "npm test"})
        self.assertEqual(second["events"][0]["data"]["itemId"], first["events"][1]["data"]["itemId"])
        # Nothing changed: nothing new (and the cursor holds).
        idle = self.read(executor, task_id, second["nextSeq"])
        self.assertEqual((idle["events"], idle["nextSeq"]), ([], second["nextSeq"]))
        # The command ends with output; a file change, an MCP tool, a subagent, an error and the answer follow.
        state.put("c1", "command_execution", "failed", input="npm test", output="1 failing")
        state.put("f1", "file_change", "completed", title="Changed files", fileName="/w/src/a.ts")
        state.put("d1", "dynamic_tool", "completed", toolName="mcp__t3__link", input={"url": "https://x"}, output={"content": "linked"})
        state.put("s1", "subagent", "running", title="Study the logs", prompt="Read the logs", progress="Running grep")
        state.put("e1", "error", "failed", title="Usage limit reached", failure={"class": "usage_limit", "message": "try later"})
        state.put("a1", "assistant_message", "completed", text="Fixed the flaky test.")
        state.put("x1", "checkpoint", "completed")
        state.put("child", "command_execution", "running", parent="s1", input="ignored child")
        third = self.read(executor, task_id, idle["nextSeq"])
        kinds = [(e["kind"], e["data"].get("name") or e["data"].get("code") or e["data"].get("text")) for e in third["events"]]
        self.assertEqual(kinds, [("tool_result", None), ("tool_call", "Edit"), ("tool_result", None), ("tool_call", "mcp__t3__link"),
                                 ("tool_result", None), ("tool_call", "Agent"), ("error", "usage_limit"), ("text_delta", "Fixed the flaky test.")])
        self.assertEqual((third["events"][0]["data"]["output"], third["events"][0]["data"]["isError"]), ("1 failing", True))
        self.assertEqual(third["events"][0]["data"]["id"], second["events"][1]["data"]["id"], "a result names its call")
        self.assertEqual(third["events"][4]["data"]["output"], "linked")
        # The thread finishes: the subagent's result, then the run's done; the answer reports done.
        state.put("s1", "subagent", "completed", title="Study the logs", prompt="Read the logs", result="Logs say: timeout")
        self.server.shows = [show("completed", "Fixed the flaky test.")]
        row = self.closed(executor, task_id)
        self.assertEqual(row["status"], "completed")
        last = self.read(executor, task_id, third["nextSeq"])
        self.assertEqual([e["kind"] for e in last["events"]], ["tool_result", "done"])
        self.assertEqual(last["events"][-1]["data"]["status"], "completed")
        self.assertTrue(last["done"])
        # A full reread from 0 is the same stream once (nothing mirrored twice).
        full = self.read(executor, task_id)
        self.assertEqual(len(full["events"]), len(first["events"]) + len(second["events"]) + len(third["events"]) + len(last["events"]))
        self.assertEqual(sum(1 for e in full["events"] if e["kind"] == "done"), 1)
        with sqlite3.connect(self.t3_state.path) as db:  # T3's own database is only ever read.
            self.assertEqual(db.execute("SELECT COUNT(*) FROM orchestration_v2_projection_turn_items").fetchone()[0], 10)

    def test_long_poll_wakes_on_new_t3_activity(self):
        self.server.shows = [show("running", "working")]
        executor, store, _ = self.make(t3=self.jsonrpc_config(self.server), t3_state_db=self.t3_state.path)
        task_id = executor.start({"title": "Wait", "prompt": "go", "provider": "claude"})["taskId"]
        wait_for(lambda: store.get(task_id)["remote_thread_id"] == "thr-1")
        timer = threading.Timer(0.3, lambda: self.t3_state.put("c1", "command_execution", "running", input="ls"))
        timer.start()
        self.addCleanup(timer.cancel)
        started = time.monotonic()
        answer = self.read(executor, task_id, waitMs=4000)
        self.assertEqual([e["kind"] for e in answer["events"]], ["tool_call"])
        self.assertLess(time.monotonic() - started, 3.5)

    def test_without_the_state_database_the_messages_stream(self):
        self.server.shows = [show("running", "First finding"), show("running", "First finding"), show("completed", "All done")]
        executor, _, _ = self.make(t3=self.jsonrpc_config(self.server))
        task_id = executor.start({"title": "No db", "prompt": "go", "provider": "claude"})["taskId"]
        self.closed(executor, task_id)
        answer = self.read(executor, task_id)
        self.assertEqual([(e["kind"], e["data"].get("text") or e["data"].get("status")) for e in answer["events"]],
                         [("text_delta", "First finding"), ("text_delta", "All done"), ("done", "completed")])
        self.assertTrue(answer["done"])

    def test_a_finished_run_from_before_the_mirror_reads_with_a_done(self):
        executor, store, _ = self.make(t3=self.jsonrpc_config(self.server), t3_state_db=self.t3_state.path)
        task_id = executor.start({"title": "Old", "prompt": "go", "provider": "claude"})["taskId"]
        self.closed(executor, task_id)
        with store.lock:  # As an older bridge left it: no mirrored rows at all.
            store.db.execute("DELETE FROM delegate_events WHERE task_id = ?", (task_id,))
            store.db.execute("DELETE FROM t3_mirror WHERE task_id = ?", (task_id,))
            store.db.execute("UPDATE delegated_tasks SET last_seq = 0 WHERE task_id = ?", (task_id,))
        self.t3_state.put("a1", "assistant_message", "completed", text="Earlier answer")
        answer = self.read(executor, task_id)
        self.assertEqual([e["kind"] for e in answer["events"]], ["text_delta", "done"])
        self.assertTrue(answer["done"])

    def test_cli_runs_still_have_no_events(self):
        script = self.root / "agent.py"
        script.write_text(MOCK_AGENT, encoding="utf-8")
        runners = bridge.load_runners(self.owner_file("runners.json", {"schema": bridge.DELEGATE_RUNNERS_SCHEMA, "runners": {
            "plain": {"argv": [sys.executable, str(script)], "promptVia": "stdin"}}}))
        executor, _, _ = self.make(runners=runners)
        task_id = executor.start({"title": "cli", "prompt": "go", "runner": "plain"})["taskId"]
        self.closed(executor, task_id)
        with self.assertRaises(bridge.BridgeError) as caught:
            self.read(executor, task_id)
        self.assertEqual(caught.exception.code, "DELEGATE_NOT_NATIVE")

    def test_item_mapping_and_config(self):
        events, after = bridge.t3_item_events({"id": "w", "type": "web_search", "status": "running", "payload": {"patterns": ["a", "b"]}},
                                              {"phase": "", "text": 0})
        self.assertEqual(events, [("tool_call", {"id": "w", "name": "WebSearch", "input": {"query": "a | b"}})])
        self.assertEqual(after, {"phase": "called", "text": 0})
        events, _ = bridge.t3_item_events({"id": "w", "type": "web_search", "status": "running", "payload": {}}, after)
        self.assertEqual(events, [])
        big = {"blob": "x" * 5000}
        events, _ = bridge.t3_item_events({"id": "d", "type": "dynamic_tool", "status": "running", "payload": {"toolName": "t", "input": big}},
                                          {"phase": "", "text": 0})
        self.assertIsInstance(events[0][1]["input"], str)
        self.assertLessEqual(len(events[0][1]["input"]), 2003)
        self.assertEqual(bridge.t3_item_events({"id": "n", "type": "notification", "status": "completed", "payload": {}}, {"phase": "", "text": 0}),
                         ([], {"phase": "", "text": 0}))
        self.assertEqual(bridge.t3_turn_of("run:thread:mcp%3Aabc:ordinal:3"), 3)
        self.assertEqual(bridge.t3_turn_of(""), 1)
        self.assertEqual(bridge.t3_state_db_path({"baseDir": "/srv/t3"}), "/srv/t3/userdata/statev2.sqlite")
        self.assertEqual(bridge.t3_state_db_path({"baseDir": "", "stateDb": "/x/s.sqlite"}), "/x/s.sqlite")
        self.assertTrue(bridge.t3_state_db_path({"baseDir": ""}).endswith("/.t3/userdata/statev2.sqlite"))
        self.assertIsNone(bridge.read_t3_items(str(self.root / "missing.sqlite"), "thr-1", ""))
        broken = self.root / "broken.sqlite"
        broken.write_text("not a database", encoding="utf-8")
        self.assertIsNone(bridge.read_t3_items(str(broken), "thr-1", ""))
        with self.assertRaises(bridge.BridgeError):
            self.jsonrpc_config(self.server, stateDb="relative/path.sqlite")
        self.assertEqual(self.jsonrpc_config(self.server, stateDb="/abs/s.sqlite")["stateDb"], "/abs/s.sqlite")


if __name__ == "__main__":
    unittest.main()

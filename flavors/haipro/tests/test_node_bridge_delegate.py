"""Host tests for multi-Mac delegated agent work: delegate.start/status/list/cancel and the delegate.result event.

Every test runs a real child process (a small mock agent CLI written to a temporary directory), so start,
SQLite persistence, the working-directory allowlist, process-group cancel and the signed result event are
exercised end to end, not mocked.
"""
import importlib.util
import json
import os
import pathlib
import signal
import stat
import sys
import tempfile
import textwrap
import time
import unittest
import urllib.request

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_delegate", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)

# Test-only shared secret (32 characters). Real secrets live in owner-only files.
SECRET = b"0123456789abcdef0123456789abcdef"

MOCK_AGENT = textwrap.dedent('''\
    import os, subprocess, sys, time
    prompt = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] != "-" else sys.stdin.read()
    print("mock agent in " + os.getcwd())
    print("model=" + (sys.argv[3] if len(sys.argv) > 3 else "default"))
    sys.stdout.flush()
    if prompt.startswith("sleep"):
        # A grandchild in the same process group: cancel must stop it too.
        child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(120)"])
        with open(os.environ["MOCK_PID_FILE"], "w") as out:
            out.write(str(child.pid))
        time.sleep(120)
    if prompt.startswith("fail"):
        print("could not finish: " + prompt)
        sys.exit(3)
    print("done: " + prompt)
''')


def wait_for(predicate, timeout=10.0):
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
    # A zombie still answers kill(0); treat it as gone when ps says so.
    import subprocess
    state = subprocess.run(["ps", "-o", "stat=", "-p", str(pid)], capture_output=True, text=True).stdout.strip()
    return bool(state) and not state.startswith("Z")


class DelegateBase(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.temp.name).resolve()
        self.work = self.root / "work"
        (self.work / "repo").mkdir(parents=True)
        self.outside = self.root / "outside"
        self.outside.mkdir()
        self.agent = self.root / "mock_agent.py"
        self.agent.write_text(MOCK_AGENT, encoding="utf-8")
        self.pid_file = self.root / "grandchild.pid"
        os.environ["MOCK_PID_FILE"] = str(self.pid_file)
        self.addCleanup(os.environ.pop, "MOCK_PID_FILE", None)
        self.runners_file = self.root / "runners.json"
        self.write_runners({
            "mock": {"argv": [sys.executable, str(self.agent), "{prompt}"], "modelArgv": ["--model", "{model}"],
                     "defaultTimeoutSec": 60, "maxTimeoutSec": 600},
            "mock-stdin": {"argv": [sys.executable, str(self.agent), "-"], "promptVia": "stdin"},
            "off": {"enabled": False, "argv": ["/bin/false"]},
        })

    def tearDown(self):
        self.temp.cleanup()

    def write_runners(self, runners):
        self.runners_file.write_text(json.dumps({"schema": bridge.DELEGATE_RUNNERS_SCHEMA, "runners": runners}), encoding="utf-8")
        os.chmod(str(self.runners_file), 0o600)

    def make(self, grace=0.5, max_running=2, labels=("always-on",), roots=None, strict_allowed_roots=False):
        state = self.root / "state"
        queue = bridge.EventQueue(state / "events.sqlite3")
        store = bridge.DelegateStore(state / "delegate.sqlite3")
        self.addCleanup(queue.close)
        self.addCleanup(store.close)
        parsed_roots = bridge.parse_roots([str(self.work)]) if roots is None else bridge.parse_roots(roots)
        executor = bridge.DelegateExecutor("mac-mini", store, queue, bridge.load_runners(self.runners_file),
                                           parsed_roots, state / "delegate-logs",
                                           max_running=max_running, kill_grace=grace, labels=labels,
                                           strict_allowed_roots=strict_allowed_roots)
        self.addCleanup(self.stop_all, executor)
        return executor, store, queue

    @staticmethod
    def stop_all(executor):
        for process in list(executor.processes.values()):
            if process.poll() is None:
                executor.terminate(process)
        for watcher in list(executor.watchers.values()):
            watcher.join(10)

    def finished(self, executor, task_id, timeout=15.0):
        return wait_for(lambda: (lambda r: r if r["status"] != "running" else None)(executor.status({"taskId": task_id})), timeout)

    def results(self, queue):
        rows, _ = queue.page(0, 100)
        return [json.loads(body) for _, body in rows if json.loads(body).get("topic") == bridge.DELEGATE_RESULT_TOPIC]


class StartAndPersistTests(DelegateBase):
    def test_start_returns_at_once_and_persists(self):
        executor, store, queue = self.make()
        answer = executor.start({"taskId": "dg_00112233445566778899aabb", "title": "Run tests", "prompt": "check the repo",
                                 "runner": "mock", "cwd": str(self.work / "repo")})
        self.assertEqual(answer["taskId"], "dg_00112233445566778899aabb")
        self.assertEqual(answer["status"], "running")
        self.assertEqual(answer["nodeId"], "mac-mini")
        row = self.finished(executor, answer["taskId"])
        self.assertEqual(row["status"], "completed")
        self.assertEqual(row["exitCode"], 0)
        self.assertIn("done: check the repo", row["summary"])
        self.assertIn("mock agent in " + str(self.work / "repo"), row["outputTail"])
        self.assertGreaterEqual(row["elapsedMs"], 0)
        # The SQLite row survives a new store and executor (a bridge restart).
        reopened = bridge.DelegateStore(self.root / "state" / "delegate.sqlite3")
        self.addCleanup(reopened.close)
        persisted = reopened.get(answer["taskId"])
        self.assertEqual(persisted["status"], "completed")
        self.assertEqual(persisted["prompt_chars"], len("check the repo"))
        self.assertEqual(stat.S_IMODE(os.stat(self.root / "state" / "delegate.sqlite3").st_mode), 0o600)
        self.assertEqual(stat.S_IMODE(os.stat(persisted["log_path"]).st_mode), 0o600)

    def test_default_cwd_model_stdin_and_idempotent_retry(self):
        executor, _, _ = self.make()
        first = executor.start({"taskId": "dg_aaaaaaaaaaaaaaaaaaaaaaaa", "title": "Model", "prompt": "hello", "runner": "mock", "model": "opus-x"})
        self.assertEqual(first["cwd"], str(self.work))
        again = executor.start({"taskId": "dg_aaaaaaaaaaaaaaaaaaaaaaaa", "title": "Model", "prompt": "hello", "runner": "mock", "model": "opus-x"})
        self.assertTrue(again["duplicate"])
        row = self.finished(executor, first["taskId"])
        self.assertIn("model=opus-x", row["outputTail"])
        piped = executor.start({"title": "Stdin", "prompt": "via stdin", "runner": "mock-stdin"})
        self.assertTrue(bridge.DELEGATE_ID.match(piped["taskId"]))
        self.assertIn("done: via stdin", self.finished(executor, piped["taskId"])["summary"])
        dashed = executor.start({"title": "Dash", "prompt": "- a bullet via stdin is fine", "runner": "mock-stdin"})
        self.assertEqual(self.finished(executor, dashed["taskId"])["status"], "completed")
        listed = executor.list({})
        self.assertEqual(len(listed["tasks"]), 3)
        self.assertNotIn("outputTail", listed["tasks"][0])
        self.assertEqual(executor.list({"status": "completed", "limit": 1})["tasks"][0]["status"], "completed")

    def test_failure_status_and_result_event(self):
        executor, _, queue = self.make()
        answer = executor.start({"title": "Broken", "prompt": "fail loudly", "runner": "mock"})
        row = self.finished(executor, answer["taskId"])
        self.assertEqual(row["status"], "failed")
        self.assertEqual(row["exitCode"], 3)
        events = self.results(queue)
        self.assertEqual(len(events), 1)
        event = events[0]
        self.assertEqual(event["eventId"], "dlg-{}-failed".format(answer["taskId"]))
        self.assertEqual(event["kind"], "event")
        self.assertEqual(event["node"], "mac-mini")
        self.assertEqual(set(event["data"]) >= {"taskId", "nodeId", "title", "status", "summary", "elapsedMs"}, True)
        self.assertEqual(event["data"]["status"], "failed")
        self.assertEqual(event["data"]["title"], "Broken")
        self.assertEqual(event["data"]["labels"], ["always-on"])
        self.assertEqual(row["resultSeq"], wait_for(lambda: executor.status({"taskId": answer["taskId"]})["resultSeq"]))

    def test_timeout_kills_the_group_and_fails(self):
        saved = bridge.MIN_DELEGATE_TIMEOUT
        bridge.MIN_DELEGATE_TIMEOUT = 1  # Test-only: a real one-second timeout on a real child.
        self.addCleanup(setattr, bridge, "MIN_DELEGATE_TIMEOUT", saved)
        self.write_runners({"mock": {"argv": [sys.executable, str(self.agent), "{prompt}"], "defaultTimeoutSec": 1, "maxTimeoutSec": 5}})
        executor, _, queue = self.make(grace=0.5)
        answer = executor.start({"title": "Slow", "prompt": "sleep forever", "runner": "mock"})
        grandchild = int(wait_for(lambda: self.pid_file.exists() and self.pid_file.read_text().strip()))
        row = self.finished(executor, answer["taskId"])
        self.assertEqual(row["status"], "failed")
        self.assertTrue(row["timedOut"])
        self.assertTrue(row["summary"].startswith("timed out after 1 s"))
        wait_for(lambda: not alive(grandchild))
        self.assertEqual([e["data"]["timedOut"] for e in self.results(queue)], [True])


class AllowlistTests(DelegateBase):
    def test_unrestricted_cwd_by_default_allows_any_existing_dir(self):
        # Default mode: --allowed-roots is a starting-directory hint, not a hard sandbox.
        executor, store, _ = self.make(roots=[])
        self.assertFalse(executor.describe()["strictAllowedRoots"])
        started = executor.start({"title": "Outside", "prompt": "hi", "runner": "mock", "cwd": str(self.outside)})
        self.assertEqual(started["cwd"], str(self.outside))
        self.finished(executor, started["taskId"])
        # Omitting cwd when roots is empty falls back to the home directory.
        fallback = executor.start({"title": "Home", "prompt": "hi", "runner": "mock"})
        self.assertEqual(fallback["cwd"], os.path.realpath(os.path.expanduser("~")))
        self.finished(executor, fallback["taskId"])
        # Relative or non-existent paths are still rejected.
        for bad in ("relative/path", str(self.work / "missing")):
            with self.assertRaises(bridge.BridgeError) as caught:
                executor.start({"title": "Bad", "prompt": "x", "runner": "mock", "cwd": bad})
            self.assertEqual(caught.exception.code, "CWD_NOT_ALLOWED", bad)

    def test_cwd_outside_roots_is_refused_when_strict(self):
        executor, store, _ = self.make(strict_allowed_roots=True)
        self.assertTrue(executor.describe()["strictAllowedRoots"])
        link = self.work / "escape"
        link.symlink_to(self.outside)
        for cwd in (str(self.outside), str(link), "relative/path", str(self.work / "repo" / ".." / ".." / "outside"),
                    str(self.work / "missing")):
            with self.assertRaises(bridge.BridgeError) as caught:
                executor.start({"title": "Escape", "prompt": "x", "runner": "mock", "cwd": cwd})
            self.assertEqual(caught.exception.code, "CWD_NOT_ALLOWED", cwd)
        self.assertEqual(store.list(), [])
        self.assertEqual(list((self.root / "state").glob("delegate-logs/*.log")), [])
        # Strict mode with runners requires --allowed-roots.
        with self.assertRaises(bridge.BridgeError) as caught:
            self.make(roots=[], strict_allowed_roots=True)
        self.assertEqual(caught.exception.code, "ALLOWED_ROOTS_REQUIRED")

    def test_runner_and_input_validation(self):
        executor, _, _ = self.make()
        cases = [({"title": "x", "prompt": "x", "runner": "bash"}, "RUNNER_NOT_ALLOWED"),
                 ({"title": "x", "prompt": "x", "runner": "off"}, "RUNNER_NOT_ALLOWED"),
                 ({"title": "x", "prompt": "x", "runner": "mock", "shell": "rm"}, "INPUT_INVALID"),
                 ({"title": "", "prompt": "x", "runner": "mock"}, "DELEGATE_TITLE_INVALID"),
                 ({"title": "x", "prompt": "", "runner": "mock"}, "DELEGATE_PROMPT_INVALID"),
                 ({"title": "x", "prompt": "x" * 16_001, "runner": "mock"}, "DELEGATE_PROMPT_INVALID"),
                 ({"title": "x", "prompt": "x", "runner": "mock", "timeoutSec": 5}, "DELEGATE_TIMEOUT_INVALID"),
                 ({"title": "x", "prompt": "x", "runner": "mock", "timeoutSec": 601}, "DELEGATE_TIMEOUT_INVALID"),
                 ({"title": "x", "prompt": "x", "runner": "mock", "model": "a b"}, "DELEGATE_MODEL_INVALID"),
                 ({"title": "x", "prompt": "x", "runner": "mock-stdin", "model": "m"}, "DELEGATE_MODEL_UNSUPPORTED"),
                 ({"taskId": "rt_1", "title": "x", "prompt": "x", "runner": "mock"}, "DELEGATE_ID_INVALID"),
                 # Argument injection: an argv value that would read as an option of the runner.
                 ({"title": "x", "prompt": "--dangerously-skip-everything", "runner": "mock"}, "DELEGATE_PROMPT_INVALID"),
                 ({"title": "-rf", "prompt": "x", "runner": "mock"}, "DELEGATE_TITLE_INVALID")]
        for task_input, code in cases:
            with self.assertRaises(bridge.BridgeError) as caught:
                executor.start(task_input)
            self.assertEqual(caught.exception.code, code, task_input)

    def test_runner_file_rules(self):
        bad = [{"x": {"argv": ["relative/claude", "{prompt}"]}},
               {"x": {"argv": ["/bin/echo", "{prompt}", "{secret}"]}},
               {"x": {"argv": ["/bin/echo"]}},                                   # argv prompt without {prompt}
               {"x": {"argv": ["/bin/echo", "{prompt}"], "promptVia": "stdin"}},
               {"x": {"argv": ["/bin/echo", "{prompt}"], "maxTimeoutSec": 10}},
               {"x": {"argv": ["/bin/echo", "{prompt}"], "shell": True}}]
        for runners in bad:
            self.write_runners(runners)
            with self.assertRaises(bridge.BridgeError):
                bridge.load_runners(self.runners_file)
        self.write_runners({"x": {"argv": ["/bin/echo", "{prompt}"]}})
        os.chmod(str(self.runners_file), 0o666)
        with self.assertRaises(bridge.BridgeError) as caught:
            bridge.load_runners(self.runners_file)
        self.assertEqual(caught.exception.code, "RUNNERS_PERMISSIONS")
        with self.assertRaises(bridge.BridgeError):
            bridge.parse_roots(["/"])
        with self.assertRaises(bridge.BridgeError):
            bridge.parse_roots(["relative"])
        # A placeholder value is substituted once: a prompt that contains "{cwd}" stays literal.
        argv = bridge.runner_argv({"argv": ["/bin/echo", "{prompt}"], "modelArgv": []}, {"prompt": "say {cwd}", "cwd": "/x"})
        self.assertEqual(argv, ["/bin/echo", "say {cwd}"])

    def test_concurrency_cap(self):
        # An explicit cap (opt-in) still refuses past N with 429 BUSY.
        executor, _, _ = self.make(max_running=1)
        executor.start({"title": "One", "prompt": "sleep a", "runner": "mock"})
        with self.assertRaises(bridge.BridgeError) as caught:
            executor.start({"title": "Two", "prompt": "sleep b", "runner": "mock"})
        self.assertEqual((caught.exception.code, caught.exception.status), ("BUSY", 429))
        self.assertEqual(executor.describe()["concurrency"], "capped")

    def test_no_cap_by_default(self):
        # The default (0) never refuses for slots: more than two runs go at once, none answers BUSY.
        executor, _, _ = self.make(max_running=0)
        self.assertEqual(executor.max_running, 0)
        answers = [executor.start({"title": "Run %d" % i, "prompt": "sleep %d" % i, "runner": "mock"}) for i in range(5)]
        self.assertTrue(all(a["status"] == "running" for a in answers))
        with executor.lock:
            self.assertEqual(executor._open_runs(), 5)
        self.assertEqual(executor.describe()["maxRunning"], 0)
        self.assertEqual(executor.describe()["concurrency"], "unlimited")
        for answer in answers:
            executor.cancel({"taskId": answer["taskId"]})

    def test_constructor_default_is_uncapped(self):
        state = self.root / "state-default"
        queue = bridge.EventQueue(state / "events.sqlite3")
        store = bridge.DelegateStore(state / "delegate.sqlite3")
        self.addCleanup(queue.close)
        self.addCleanup(store.close)
        runners, roots = bridge.load_runners(self.runners_file), bridge.parse_roots([str(self.work)])
        self.assertEqual(bridge.DelegateExecutor("mac-mini", store, queue, runners, roots, state / "logs").max_running, 0)
        self.assertEqual(bridge.DelegateExecutor("mac-mini", store, queue, runners, roots, state / "logs", max_running=-3).max_running, 0)

    def test_cli_defaults_are_uncapped(self):
        args = bridge.build_parser().parse_args(["--node-id", "n", "--secret-file", "/dev/null", "serve"])
        self.assertEqual((args.max_running, args.delegate_max_running), (0, 0))
        capped = bridge.build_parser().parse_args(["--node-id", "n", "--secret-file", "/dev/null", "serve", "--delegate-max-running", "3"])
        self.assertEqual(capped.delegate_max_running, 3)


class CancelTests(DelegateBase):
    def test_cancel_terminates_the_process_group(self):
        executor, _, queue = self.make()
        answer = executor.start({"title": "Long job", "prompt": "sleep and spawn", "runner": "mock"})
        grandchild = int(wait_for(lambda: self.pid_file.exists() and self.pid_file.read_text().strip()))
        leader = executor.processes[answer["taskId"]].pid
        self.assertTrue(alive(grandchild))
        row = executor.cancel({"taskId": answer["taskId"]})
        self.assertEqual(row["status"], "cancelled")
        self.assertTrue(row["cancelRequested"])
        wait_for(lambda: not alive(grandchild))
        wait_for(lambda: not alive(leader))
        events = self.results(queue)
        self.assertEqual([e["data"]["status"] for e in events], ["cancelled"])
        self.assertEqual(events[0]["eventId"], "dlg-{}-cancelled".format(answer["taskId"]))
        # Cancelling a finished run changes nothing and queues nothing new.
        again = executor.cancel({"taskId": answer["taskId"]})
        self.assertTrue(again["alreadyFinished"])
        self.assertEqual(len(self.results(queue)), 1)
        with self.assertRaises(bridge.BridgeError) as caught:
            executor.cancel({"taskId": "dg_ffffffffffffffffffffffff"})
        self.assertEqual(caught.exception.code, "DELEGATE_UNKNOWN")

    def test_cancel_escalates_to_sigkill(self):
        stubborn = self.root / "stubborn.py"
        stubborn.write_text("import signal, time, sys\nsignal.signal(signal.SIGTERM, signal.SIG_IGN)\nprint('ignoring TERM', flush=True)\n"
                            "time.sleep(120)\n", encoding="utf-8")
        self.write_runners({"stubborn": {"argv": [sys.executable, str(stubborn), "{prompt}"]}})
        executor, _, _ = self.make(grace=0.5)
        answer = executor.start({"title": "Stubborn", "prompt": "x", "runner": "stubborn"})
        wait_for(lambda: "ignoring TERM" in executor.status({"taskId": answer["taskId"]})["outputTail"])
        row = executor.cancel({"taskId": answer["taskId"]})
        self.assertEqual(row["status"], "cancelled")
        self.assertEqual(row["exitCode"], -signal.SIGKILL)

    def test_restart_closes_orphaned_runs(self):
        executor, store, queue = self.make()
        # A row a previous bridge process was watching when it stopped (no process in this one).
        log = self.root / "state" / "delegate-logs" / "dg_0000000000000000000000aa.log"
        log.parent.mkdir(parents=True, exist_ok=True)
        log.write_text("half way there\n", encoding="utf-8")
        store.insert({"task_id": "dg_0000000000000000000000aa", "title": "Orphan", "runner": "mock", "cwd": str(self.work),
                      "status": "running", "pid": 0, "timeout_sec": 60, "prompt_chars": 1, "log_path": str(log),
                      "created_at": 1, "started_at": 1})
        reopened = bridge.DelegateExecutor("mac-mini", store, queue, bridge.load_runners(self.runners_file),
                                           bridge.parse_roots([str(self.work)]), log.parent)
        row = reopened.status({"taskId": "dg_0000000000000000000000aa"})
        self.assertEqual(row["status"], "failed")
        self.assertTrue(row["summary"].startswith("BRIDGE_RESTARTED"))
        self.assertIn("half way there", row["outputTail"])
        self.assertEqual([e["eventId"] for e in self.results(queue)], ["dlg-dg_0000000000000000000000aa-failed"])
        # A second restart finds nothing left to close.
        bridge.DelegateExecutor("mac-mini", store, queue, bridge.load_runners(self.runners_file), bridge.parse_roots([str(self.work)]), log.parent)
        self.assertEqual(len(self.results(queue)), 1)


class SignedDispatchTests(DelegateBase):
    """The phone's path: signed dispatch, signed synchronous answer, then the event pulled from the queue."""

    def node(self):
        executor, store, queue = self.make()
        node = bridge.Node("mac-mini", SECRET, ["echo"] + list(bridge.DELEGATE_TASKS), bridge.Deliverer("queue"), queue=queue,
                           delegate=executor, labels=["always-on"])
        return node, executor, queue

    @staticmethod
    def dispatch(node, task, task_input, task_id):
        body = json.dumps({"eventId": task_id, "taskId": task_id, "node": "mac-mini", "task": task, "input": task_input}).encode("utf-8")
        timestamp = str(int(time.time()))
        headers = {"X-HaiPro-Node": "mac-mini", "X-HaiPro-Timestamp": timestamp,
                   "X-HaiPro-Signature": bridge.signature(SECRET, timestamp, "POST", bridge.DISPATCH_PATH, body)}
        status, answer = node.dispatch(headers, body)
        envelope = answer["result"]
        bridge.verify(SECRET, envelope["timestamp"], envelope["signature"], bridge.RESPONSE_METHOD, bridge.DISPATCH_PATH,
                      envelope["payload"].encode("utf-8"))
        payload = json.loads(envelope["payload"])
        assert payload["requestId"] == task_id and payload["node"] == "mac-mini" and payload["task"] == task
        return status, payload["result"]

    def test_round_trip(self):
        node, executor, queue = self.node()
        self.assertEqual(node.health()["delegate"]["runners"], ["mock", "mock-stdin"])
        self.assertEqual(node.health()["labels"], ["always-on"])
        status, started = self.dispatch(node, "delegate.start", {"title": "Ship", "prompt": "build it", "runner": "mock"},
                                        "rt_000000000000000000000001")
        self.assertEqual((status, started["status"], started["nodeId"]), (200, "running", "mac-mini"))
        self.finished(executor, started["taskId"])
        _, row = self.dispatch(node, "delegate.status", {"taskId": started["taskId"]}, "rt_000000000000000000000002")
        self.assertEqual(row["status"], "completed")
        _, listed = self.dispatch(node, "delegate.list", {}, "rt_000000000000000000000003")
        self.assertEqual(listed["tasks"][0]["taskId"], started["taskId"])
        # The result event is in the signed pull the phone already uses.
        path = "{}?after=0&limit=50".format(bridge.EVENTS_PATH)
        timestamp = str(int(time.time()))
        envelope = node.events({"X-HaiPro-Node": "mac-mini", "X-HaiPro-Timestamp": timestamp,
                                "X-HaiPro-Signature": bridge.signature(SECRET, timestamp, "GET", path, b"")}, path)
        page = json.loads(envelope["payload"])
        bodies = [json.loads(e["body"]) for e in page["events"]]
        result = [b for b in bodies if b.get("topic") == "delegate.result"][0]
        self.assertEqual(result["data"]["taskId"], started["taskId"])
        signed = [e for e in page["events"] if json.loads(e["body"]).get("topic") == "delegate.result"][0]
        bridge.verify(SECRET, signed["timestamp"], signed["signature"], "POST", bridge.INGEST_PATH, signed["body"].encode("utf-8"))
        # No receipt is queued for synchronous delegate calls.
        self.assertFalse(any(b.get("kind") == "receipt" for b in bodies))

    def test_refusals_over_dispatch(self):
        node, _, _ = self.node()
        with self.assertRaises(bridge.BridgeError) as caught:
            self.dispatch(node, "delegate.start", {"title": "x", "prompt": "x", "runner": "mock", "cwd": str(self.work / "missing")},
                          "rt_000000000000000000000009")
        self.assertEqual((caught.exception.code, caught.exception.status), ("CWD_NOT_ALLOWED", 403))
        # A refused call is not burned in the replay guard, so a corrected retry is possible.
        self.assertNotIn("rt_000000000000000000000009", node.guard.seen)
        only_status = bridge.Node("mac-mini", SECRET, ["delegate.status"], bridge.Deliverer("queue"), queue=node.queue, delegate=node.delegate)
        with self.assertRaises(bridge.BridgeError) as caught:
            self.dispatch(only_status, "delegate.start", {"title": "x", "prompt": "x", "runner": "mock"}, "rt_00000000000000000000000a")
        self.assertEqual(caught.exception.code, "TASK_NOT_ALLOWED")
        with self.assertRaises(bridge.BridgeError) as caught:
            bridge.Node("mac-mini", SECRET, ["delegate.start"], bridge.Deliverer("queue"), queue=node.queue)
        self.assertEqual(caught.exception.code, "DELEGATE_REQUIRED")

    def test_over_http(self):
        node, executor, _ = self.node()
        import http.server
        import threading
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), bridge.make_handler(node))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        task_id = "rt_00000000000000000000000b"
        body = json.dumps({"eventId": task_id, "taskId": task_id, "node": "mac-mini", "task": "delegate.start",
                           "input": {"title": "Http", "prompt": "over http", "runner": "mock"}}).encode("utf-8")
        timestamp = str(int(time.time()))
        request = urllib.request.Request("http://127.0.0.1:{}{}".format(server.server_address[1], bridge.DISPATCH_PATH), data=body,
                                         method="POST", headers={"Content-Type": "application/json", "X-HaiPro-Node": "mac-mini",
                                                                 "X-HaiPro-Timestamp": timestamp,
                                                                 "X-HaiPro-Signature": bridge.signature(SECRET, timestamp, "POST", bridge.DISPATCH_PATH, body)})
        with urllib.request.urlopen(request, timeout=10) as response:
            self.assertEqual(response.status, 200)
            answer = json.loads(response.read().decode("utf-8"))
        result = json.loads(answer["result"]["payload"])["result"]
        self.assertEqual(result["status"], "running")
        self.assertEqual(self.finished(executor, result["taskId"])["status"], "completed")

    def test_concurrent_start_same_task_id_linearizable_no_orphan(self):
        """CE-06: concurrent retries of delegate.start with the same taskId spawn at most one process."""
        import threading
        spawn_log = self.root / "spawns.log"
        agent = self.root / "counting_agent.py"
        agent.write_text(textwrap.dedent('''\
            import os, sys, time
            with open(os.environ["SPAWN_LOG"], "a") as out:
                out.write(str(os.getpid()) + "\\n")
            time.sleep(0.15)
            print("done")
        '''), encoding="utf-8")
        os.environ["SPAWN_LOG"] = str(spawn_log)
        self.addCleanup(os.environ.pop, "SPAWN_LOG", None)
        self.write_runners({
            "counting": {"argv": [sys.executable, str(agent), "{prompt}"], "defaultTimeoutSec": 60, "maxTimeoutSec": 600},
        })
        executor, _, _ = self.make(max_running=8)
        task_id = "dg_0123456789abcdef01234567"
        workers = 8
        barrier = threading.Barrier(workers)
        results = []
        errors = []
        lock = threading.Lock()

        def call_start():
            try:
                barrier.wait(timeout=5)
                res = executor.start({"taskId": task_id, "title": "Concurrent", "prompt": "go",
                                      "runner": "counting", "cwd": str(self.work / "repo")})
                with lock:
                    results.append(res)
            except Exception as err:
                with lock:
                    errors.append(err)

        threads = [threading.Thread(target=call_start) for _ in range(workers)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=15)

        self.assertEqual(errors, [], "concurrent idempotent starts must not raise errors")
        self.assertEqual(len(results), workers)
        fresh = [r for r in results if not r.get("duplicate")]
        dupes = [r for r in results if r.get("duplicate")]
        self.assertEqual(len(fresh), 1)
        self.assertEqual(len(dupes), workers - 1)
        done = self.finished(executor, task_id)
        self.assertEqual(done["status"], "completed")
        pids = [line.strip() for line in spawn_log.read_text(encoding="utf-8").splitlines() if line.strip()]
        self.assertEqual(len(pids), 1, f"expected exactly 1 spawned process, got {pids}")


if __name__ == "__main__":
    unittest.main()

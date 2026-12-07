"""Host tests for capability discovery (``capabilities.list``, the summary on ``GET /health``) and provider health.

Health marks come from real native runs of the mock agent CLIs of ``test_node_bridge_native`` (an expired login, a
rate limit, then a clean run that clears the mark), plus the TTL and the optional status-command probe on a fake
clock. Nothing here talks to a real provider.
"""
import importlib.util
import json
import os
import pathlib
import subprocess
import sys
import threading
import unittest

HERE = pathlib.Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("haipro_test_node_bridge_native_for_caps", HERE / "test_node_bridge_native.py")
base = importlib.util.module_from_spec(spec)
spec.loader.exec_module(base)
bridge, native = base.bridge, base.native


class Clock:
    def __init__(self, now=1_000_000.0):
        self.now = now

    def __call__(self):
        return self.now


class ProviderHealthTests(unittest.TestCase):
    def test_marks_expire_extend_and_clear(self):
        clock = Clock()
        health = native.ProviderHealth(ttl=900, clock=clock)
        self.assertEqual(health.state("claude"), {"status": "ready", "reason": ""})
        health.record("claude", "failed", "auth")
        state = health.state("claude")
        self.assertEqual((state["status"], state["errorCode"], state["failures"]), ("auth_expired", "auth", 1))
        self.assertEqual(state["until"], int((clock.now + 900) * 1000))
        self.assertNotIn("Invalid", state["reason"])  # A fixed reason, never the provider's words.
        clock.now += 600
        health.record("claude", "failed", "auth")  # Same kind again: extended, counted, same start.
        state = health.state("claude")
        self.assertEqual((state["failures"], state["since"], state["until"]), (2, 1_000_000_000, int((clock.now + 900) * 1000)))
        health.record("claude", "failed", "rate_limit")  # A different degrading kind replaces it.
        self.assertEqual((health.state("claude")["status"], health.state("claude")["failures"]), ("rate_limited", 1))
        for code in ("network", "timeout", "resume_not_found", "provider_error", "context_limit", ""):
            health.record("codex", "failed", code)  # One run's problem, not the account's.
        health.record("codex", "cancelled", "auth")
        self.assertEqual(health.state("codex")["status"], "ready")
        clock.now += 901
        self.assertEqual(health.state("claude")["status"], "ready")  # Lapsed on its own.
        health.record("claude", "failed", "auth")
        health.record("claude", "completed")  # The next clean run clears it at once.
        self.assertEqual(health.state("claude")["status"], "ready")
        health.record("", "failed", "auth")
        self.assertEqual(health.marks.get(""), None)

    def test_status_probe_is_cached_classified_and_never_kept(self):
        clock = Clock()
        calls = []
        answers = [(1, b"", b"Error: not logged in. Please run /login\n"), (0, b"Logged in as account-label-xyz\n", b""),
                   (2, b"", b"segfault"), (0, b"", b"")]

        def runner(argv, **kwargs):
            calls.append(argv)
            code, out, err = answers[min(len(calls) - 1, len(answers) - 1)]
            return subprocess.CompletedProcess(argv, code, out, err)

        health = native.ProviderHealth(ttl=900, probe_ttl=300, clock=clock, runner=runner)
        self.assertEqual(health.probe("claude", ["/bin/claude", "auth", "status"]), "auth_expired")
        self.assertEqual(health.state("claude")["status"], "auth_expired")
        self.assertEqual(health.probe("claude", ["/bin/claude", "auth", "status"]), "auth_expired")  # Cached.
        self.assertEqual(len(calls), 1)
        self.assertEqual(health.probe("claude", ["/bin/claude", "auth", "status"], force=True), "ready")
        self.assertEqual(health.state("claude")["status"], "ready")  # A clean status clears an expired login.
        self.assertNotIn("account-label-xyz", json.dumps(health.__dict__, default=str))  # Output is never kept.
        health.record("claude", "failed", "rate_limit")
        clock.now += 301
        self.assertEqual(health.probe("claude", ["/bin/claude", "auth", "status"]), "unknown")  # Unclassified failure.
        clock.now += 301
        self.assertEqual(health.probe("claude", ["/bin/claude", "auth", "status"]), "ready")
        self.assertEqual(health.state("claude")["status"], "rate_limited")  # A status command cannot see a rate limit.

        def broken(argv, **kwargs):
            raise subprocess.TimeoutExpired(argv, 8)
        hung = native.ProviderHealth(clock=clock, runner=broken)
        self.assertEqual(hung.probe("codex", ["/bin/codex", "login", "status"]), "unknown")
        self.assertEqual(hung.state("codex")["status"], "ready")


class CapabilitiesTests(base.NativeBase):
    def caps(self, executor, **kwargs):
        return executor.capabilities(kwargs)

    def provider(self, answer, name):
        return next(p for p in answer["providers"] if p["provider"] == name)

    def test_lists_providers_models_efforts_backends_and_isolation(self):
        py = sys.executable
        runners = json.loads(self.runners_file.read_text())["runners"]
        runners["claude"].update(defaultModel="mock-opus", models=["mock-opus", "mock-sonnet"], effortArgv=["--effort", "{effort}"])
        runners["missing"] = {"argv": [str(self.root / "no-such-cli"), "-p"], "promptVia": "stdin", "provider": "codex",
                              "defaultModel": "ghost-model"}
        self.write_runners(runners)
        executor, _, _ = self.make()
        answer = self.caps(executor)
        self.assertEqual(answer["schema"], "haipro.capabilities/1")
        self.assertEqual(answer["isolation"], ["shared", "worktree"])
        self.assertTrue(answer["worktrees"] and answer["multiTurn"] and answer["events"])
        claude = self.provider(answer, "claude")
        self.assertEqual((claude["status"], claude["available"], claude["defaultModel"]), ("ready", True, "mock-opus"))
        self.assertEqual(claude["models"], ["mock-opus", "mock-sonnet"])
        self.assertEqual(claude["efforts"], ["low", "medium", "high", "max"])
        self.assertEqual(claude["backends"], ["cli", "native"])
        runner = next(r for r in claude["runners"] if r["name"] == "claude")
        self.assertEqual((runner["stream"], runner["resume"], runner["binary"], runner["modelSelectable"]), ("claude", True, True, True))
        gemini = self.provider(answer, "gemini")
        self.assertEqual(gemini["backends"], ["native"])  # An ACP agent runs only natively.
        codex = self.provider(answer, "codex")
        self.assertEqual(codex["status"], "ready")  # One installed runner is enough.
        self.assertEqual(codex["defaultModel"], "")  # A model of an uninstalled runner is never the default.
        missing = next(r for r in codex["runners"] if r["name"] == "missing")
        self.assertEqual((missing["binary"], missing["command"]), (False, "no-such-cli"))
        # No folder of any command (they sit under a home or temporary directory), no key, no provider output.
        wire = json.dumps(answer)
        self.assertNotIn(str(self.root), wire)
        self.assertNotIn(py, wire)
        self.assertNotIn("/", "".join(r["command"] for p in answer["providers"] for r in p["runners"]))
        with self.assertRaises(bridge.BridgeError):
            executor.capabilities({"probe": "yes"})
        with self.assertRaises(bridge.BridgeError):
            executor.capabilities({"nodeId": "x"})

    def test_provider_without_any_installed_command_is_unavailable(self):
        self.write_runners({"codex": {"argv": [str(self.root / "gone"), "exec", "-"], "promptVia": "stdin"}})
        executor, _, _ = self.make(worktrees=False)
        answer = self.caps(executor)
        codex = self.provider(answer, "codex")
        self.assertEqual((codex["status"], codex["available"], codex["backends"]), ("unavailable", False, []))
        self.assertEqual(answer["isolation"], ["shared"])
        self.assertEqual(answer["backends"], [])
        self.assertEqual(executor.capability_summary(), {"providers": {"codex": "unavailable"}, "worktrees": False})

    def test_auth_failure_greys_out_the_provider_and_a_clean_run_heals_it(self):
        executor, _, _ = self.make()
        failed = executor.start({"title": "Login gone", "prompt": "notloggedin", "backend": "native", "runner": "claude"})
        row = self.finished(executor, failed["taskId"])
        self.assertEqual(row["status"], "failed")
        self.assertTrue(row["summary"].startswith("auth:"))
        claude = self.provider(self.caps(executor), "claude")
        self.assertEqual((claude["status"], claude["available"], claude["errorCode"]), ("auth_expired", False, "auth"))
        self.assertGreater(claude["until"], executor.now_ms())
        self.assertNotIn("API key", claude["reason"])
        self.assertEqual(executor.capability_summary()["providers"]["claude"], "auth_expired")
        self.assertEqual(self.provider(self.caps(executor), "codex")["status"], "ready")  # Only that provider.
        # Health follows the family: a CLI runner of the same account heals it too, as does any clean native run.
        healed = executor.start({"title": "Signed in", "prompt": "first", "backend": "native", "runner": "claude"})
        self.assertEqual(self.finished(executor, healed["taskId"])["status"], "completed")
        self.assertEqual(self.provider(self.caps(executor), "claude")["status"], "ready")

    def test_rate_limit_greys_out_until_ttl_and_cancel_or_timeout_change_nothing(self):
        clock = Clock(1_700_000_000.0)
        executor, _, _ = self.make()
        executor.health = native.ProviderHealth(ttl=900, clock=clock)
        limited = executor.start({"title": "Busy", "prompt": "ratelimit now", "backend": "native", "runner": "claude"})
        self.finished(executor, limited["taskId"])
        self.assertEqual(self.provider(self.caps(executor), "claude")["status"], "rate_limited")
        clock.now += 901
        self.assertEqual(self.provider(self.caps(executor), "claude")["status"], "ready")
        executor.health.record("claude", "failed", "rate_limit")
        slow = executor.start({"title": "Slow", "prompt": "sleep", "backend": "native", "runner": "claude"})
        base.wait_for(lambda: executor.status({"taskId": slow["taskId"]})["status"] == "running" or None, 20)
        executor.cancel({"taskId": slow["taskId"]})
        self.finished(executor, slow["taskId"])
        self.assertEqual(self.provider(self.caps(executor), "claude")["status"], "rate_limited")  # A cancel says nothing.

    def test_running_turn_reports_its_latest_step(self):
        executor, _, _ = self.make()
        slow = executor.start({"title": "Slow", "prompt": "sleep", "backend": "native", "runner": "claude"})
        base.wait_for(lambda: executor.status({"taskId": slow["taskId"]}).get("lastProgress") or None, 20)
        self.assertEqual(executor.status({"taskId": slow["taskId"]})["lastProgress"]["kind"], "status")
        self.assertEqual(bridge.progress_text("tool_call", {"name": "Bash", "input": '{"command":"pytest -q"}'}), "Bash pytest -q")
        self.assertEqual(bridge.progress_text("tool_call", {"name": "command_execution", "input": '"ls -la"'}), "command_execution ls -la")
        self.assertEqual(bridge.progress_text("tool_call", {"name": "Edit", "input": '{"file_path":"a.py","old'}), 'Edit {"file_path":"a.py","old')
        self.assertEqual(bridge.progress_text("text_delta", {"text": "x" * 500}), "…" + "x" * 139)
        self.assertEqual(bridge.progress_text("status", {"phase": "running"}), "")
        self.assertEqual(bridge.progress_text("status", {"phase": "plan"}), "plan")
        self.assertEqual(bridge.progress_text("tool_result", {"output": "secret"}), "")  # Tool output never reaches the card.
        executor.cancel({"taskId": slow["taskId"]})
        row = self.finished(executor, slow["taskId"])
        self.assertNotIn("lastProgress", row)  # Only while a turn is open.

    def test_status_last_progress_is_thread_safe_during_event_writes(self):
        executor, store, _ = self.make()
        slow = executor.start({"title": "Concurrent", "prompt": "sleep", "backend": "native", "runner": "claude"})
        task_id = slow["taskId"]
        errors = []
        stop = threading.Event()

        def writer():
            try:
                for idx in range(200):
                    store.add_event(task_id, 1, "tool_call", {"name": "Bash", "input": json.dumps({"command": "echo %d" % idx})})
            except BaseException as exc:
                errors.append(exc)
            finally:
                stop.set()

        def reader():
            try:
                while not stop.is_set():
                    view = executor.status({"taskId": task_id})
                    if view["status"] == "running" and "lastProgress" in view:
                        self.assertIn("text", view["lastProgress"])
            except BaseException as exc:
                errors.append(exc)

        w = threading.Thread(target=writer)
        r = threading.Thread(target=reader)
        w.start()
        r.start()
        w.join(timeout=20)
        r.join(timeout=20)
        self.assertFalse(w.is_alive())
        self.assertFalse(r.is_alive())
        self.assertEqual(errors, [])
        executor.cancel({"taskId": task_id})
        row = self.finished(executor, task_id)
        self.assertEqual(row["status"], "cancelled")
        self.assertNotIn("WATCHER_ERROR", row.get("summary", ""))

    def test_dispatch_and_health_summary(self):
        executor, _, queue = self.make()
        node = bridge.Node("mac-mini", base.SECRET, ["capabilities.list", "delegate.start"], bridge.Deliverer("queue"), queue=queue,
                           delegate=executor)
        health = node.health()
        self.assertEqual(health["capabilities"]["providers"], {"auto": "ready", "claude": "ready", "codex": "ready", "gemini": "ready"})
        self.assertTrue(health["capabilities"]["worktrees"])
        body = json.dumps({"taskId": "rt_" + "c" * 24, "eventId": "rt_" + "c" * 24, "task": "capabilities.list", "input": {}}).encode()
        timestamp = str(int(node.clock()))
        headers = {"X-HaiPro-Timestamp": timestamp,
                   "X-HaiPro-Signature": bridge.signature(base.SECRET, timestamp, "POST", bridge.DISPATCH_PATH, body)}
        status, answer = node.dispatch(headers, body)
        self.assertEqual(status, 200)
        payload = json.loads(answer["result"]["payload"])
        self.assertEqual((payload["task"], payload["result"]["schema"]), ("capabilities.list", "haipro.capabilities/1"))
        without = bridge.Node("mac-mini", base.SECRET, ["delegate.start"], bridge.Deliverer("queue"), queue=queue, delegate=executor)
        self.assertNotIn("capabilities", without.health())

    def test_runner_file_rules_for_discovery_fields(self):
        py = sys.executable
        good = {"argv": [py, "-c", "pass"], "promptVia": "stdin", "defaultModel": "m-1", "models": ["m-1", "m-2", "m-1"],
                "healthArgv": [py, "-c", "pass"]}
        self.write_runners({"claude": good})
        self.assertEqual(bridge.load_runners(self.runners_file)["claude"]["models"], ["m-1", "m-2"])
        for bad in ({"defaultModel": "-rf"}, {"models": "m-1"}, {"models": ["ok"] * 21}, {"healthArgv": ["relative", "x"]},
                    {"healthArgv": [py, "{prompt}"]}, {"defaultModel": 3}):
            self.write_runners({"claude": dict(good, **bad)})
            with self.assertRaises(bridge.BridgeError, msg=str(bad)):
                bridge.load_runners(self.runners_file)

    def test_capabilities_run_the_owner_status_command(self):
        script = self.root / "status.py"
        flag = self.root / "logged-out"
        script.write_text("import os, sys\nif os.path.exists(%r):\n    sys.stderr.write('not logged in\\n'); sys.exit(1)\n" % str(flag))
        runners = json.loads(self.runners_file.read_text())["runners"]
        runners["claude"]["healthArgv"] = [sys.executable, str(script)]
        self.write_runners(runners)
        executor, _, _ = self.make()
        flag.write_text("1")
        self.assertEqual(self.provider(self.caps(executor, probe=True), "claude")["status"], "auth_expired")
        os.unlink(str(flag))
        self.assertEqual(self.provider(self.caps(executor), "claude")["status"], "auth_expired")  # Cached between probes.
        self.assertEqual(self.provider(self.caps(executor, probe=True), "claude")["status"], "ready")


if __name__ == "__main__":
    unittest.main()

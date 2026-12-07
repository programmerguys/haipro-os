"""Host tests for conversation lookup and control on the Mac: sessions.list, sessions.read, sessions.send, sessions.stop.

Every call runs a real child process (a small mock session CLI written to a temporary directory), so the
provider file rules, argv substitution without a shell, refusal of option-like values, timeouts, exit codes,
normalization, the byte budget and the signed answer bound to the request are exercised end to end. The write
commands receive the message on stdin (never argv) and are refused for a provider without a send/stop command.
"""
import http.server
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
import urllib.request

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_sessions", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)

# Test-only shared secret (32 characters). Real secrets live in owner-only files.
SECRET = b"0123456789abcdef0123456789abcdef"

# A read-only session CLI: `list --limit N [--search Q]` and `show ID --limit N [--before B]`.
MOCK_CLI = textwrap.dedent('''\
    import json, os, sys, time
    with open(os.environ["MOCK_ARGV_LOG"], "a") as log:
        log.write(json.dumps({"argv": sys.argv[1:], "env": sorted(k for k in os.environ if k.startswith("HAIPRO_"))}) + "\\n")
    data = json.load(open(os.environ["MOCK_SESSIONS"]))[os.path.basename(sys.argv[0])]
    args = sys.argv[1:]
    if args[0] in ("send", "stop"):
        session = args[1]
        text = sys.stdin.read() if args[0] == "send" else None
        with open(os.environ["MOCK_WRITE_LOG"], "a") as log:
            log.write(json.dumps({"op": args[0], "argv": args[1:], "stdin": text}) + "\\n")
        if session == "missing":
            sys.exit(4)
        if session == "slow":
            time.sleep(30)
        if session == "crash":
            sys.exit(1)
        if session == "quiet":
            sys.exit(0)
        if session == "refused":
            print(json.dumps({"accepted": False, "stopped": False}))
            sys.exit(0)
        print(json.dumps({"accepted": True, "turnId": "turn-7", "stopped": True}))
        sys.exit(0)
    if args[0] == "list":
        print(json.dumps({"sessions": data["sessions"]}))
        sys.exit(0)
    session = args[1]
    if session == "missing":
        sys.exit(4)
    if session == "slow":
        time.sleep(30)
    if session == "crash":
        sys.exit(1)
    if session == "garbage":
        print("not json")
        sys.exit(0)
    messages = data["messages"].get(session, [])
    if "--before" in args:
        before = int(args[args.index("--before") + 1])
        messages = [m for m in messages if (m["seq"] if isinstance(m.get("seq"), int) else 0) < before]
    limit = int(args[args.index("--limit") + 1])
    print(json.dumps({"title": "Session " + session, "messages": messages[-limit:], "hasMore": len(messages) > limit}))
''')


class SessionsBase(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name).resolve()
        # Two providers are the same script under two names (basename selects its data).
        for name in ("codex_cli.py", "claude_cli.py"):
            (self.root / name).write_text(MOCK_CLI, encoding="utf-8")
        self.log = self.root / "argv.log"
        self.data = self.root / "sessions.json"
        now = int(time.time())
        codex_messages = [{"seq": "bad", "role": "user", "text": "dropped"}] + [{"seq": i, "role": "user" if i % 2 else "assistant", "text": "codex line {}".format(i), "at": now - 100 + i}
                          for i in range(1, 31)]
        codex_messages.append({"seq": 31, "role": "tool", "text": "x" * 3000})
        self.data.write_text(json.dumps({
            "codex_cli.py": {
                "sessions": [
                    {"sessionId": "019a-one", "title": "Refactor the trip planner", "updatedAt": now - 20, "preview": "split the module"},
                    {"sessionId": "019a-two", "title": "Release notes", "updatedAt": (now - 5000) * 1000},
                    {"sessionId": "-rf", "title": "option-like id dropped"},
                    {"sessionId": "019a-old", "title": "Archived trip", "updatedAt": now - 9000, "archived": True},
                    "not an object",
                ],
                "messages": {"019a-one": codex_messages, "cjk": [{"seq": i, "role": "assistant", "text": "会话内容" * 1500} for i in range(1, 51)],
                             # A long research report (60,000 characters) and a long code answer (30,000), plus the ask.
                             "long": [{"seq": 1, "role": "user", "text": "写一份完整的调研报告并附上代码"},
                                      {"seq": 2, "role": "assistant", "text": "调研结论与证据。" * 7500},
                                      {"seq": 3, "role": "assistant", "text": "def main():\n    print('x')\n" * 1000}]},
            },
            "claude_cli.py": {
                "sessions": [{"id": "sess_a", "title": "Trip photos", "updatedAt": now - 3000, "preview": "album"},
                             {"id": "sess_b", "title": "Budget", "updatedAt": now - 4000, "preview": "about money"}],
                "messages": {},
            },
        }), encoding="utf-8")
        self.write_log = self.root / "write.log"
        os.environ["MOCK_WRITE_LOG"] = str(self.write_log)
        self.addCleanup(os.environ.pop, "MOCK_WRITE_LOG", None)
        os.environ["MOCK_ARGV_LOG"] = str(self.log)
        os.environ["MOCK_SESSIONS"] = str(self.data)
        os.environ["HAIPRO_NODE_SECRET"] = SECRET.decode()
        for key in ("MOCK_ARGV_LOG", "MOCK_SESSIONS", "HAIPRO_NODE_SECRET"):
            self.addCleanup(os.environ.pop, key, None)
        self.providers_file = self.root / "session-providers.json"
        self.write_providers(self.providers())

    def providers(self):
        def entry(script, **extra):
            value = {"listArgv": [sys.executable, str(self.root / script), "list", "--limit", "{limit}"],
                     "listQueryArgv": ["--search", "{query}"],
                     "readArgv": [sys.executable, str(self.root / script), "show", "{sessionId}", "--limit", "{limit}"],
                     "readBeforeArgv": ["--before", "{beforeSeq}"], "timeoutSec": 2}
            value.update(extra)
            return value
        codex = entry("codex_cli.py", sendArgv=[sys.executable, str(self.root / "codex_cli.py"), "send", "{sessionId}"],
                      stopArgv=[sys.executable, str(self.root / "codex_cli.py"), "stop", "{sessionId}"])
        return {"codex": codex, "claude": entry("claude_cli.py", searchesContent=True),
                "off": {"enabled": False, "listArgv": ["relative"], "readArgv": []}}

    def write_providers(self, providers, mode=0o600, schema=None):
        self.providers_file.write_text(json.dumps({"schema": schema or bridge.SESSION_PROVIDERS_SCHEMA, "providers": providers}), encoding="utf-8")
        os.chmod(str(self.providers_file), mode)

    def reader(self):
        return bridge.SessionReader(bridge.load_session_providers(str(self.providers_file)))

    def writes(self):
        return [json.loads(line) for line in self.write_log.read_text(encoding="utf-8").splitlines()] if self.write_log.exists() else []

    def calls(self):
        return [json.loads(line) for line in self.log.read_text(encoding="utf-8").splitlines()] if self.log.exists() else []

    def node(self, tasks=("sessions.list", "sessions.read")):
        return bridge.Node("mac-mini", SECRET, list(tasks), bridge.Deliverer("none"), sessions=self.reader())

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
        return status, payload["result"], answer

    def refuses(self, code, function, *args):
        with self.assertRaises(bridge.BridgeError) as caught:
            function(*args)
        self.assertEqual(caught.exception.code, code)
        return caught.exception


class ProviderFileTests(SessionsBase):
    def test_valid_file_skips_disabled_entries(self):
        providers = bridge.load_session_providers(str(self.providers_file))
        self.assertEqual(sorted(providers), ["claude", "codex"])
        self.assertTrue(providers["claude"]["searchesContent"])

    def test_file_rules(self):
        self.refuses("SESSION_PROVIDERS_REQUIRED", bridge.load_session_providers, None)
        self.refuses("SESSION_PROVIDERS_MISSING", bridge.load_session_providers, str(self.root / "nope.json"))
        self.write_providers(self.providers(), mode=0o644)
        self.refuses("SESSION_PROVIDERS_PERMISSIONS", bridge.load_session_providers, str(self.providers_file))
        self.write_providers(self.providers(), schema="haipro.session-providers/0")
        self.refuses("SESSION_PROVIDERS_INVALID", bridge.load_session_providers, str(self.providers_file))
        base = self.providers()["codex"]
        bad_entries = {
            "relative argv[0]": dict(base, listArgv=["python3", "list"]),
            "placeholder in argv[0]": dict(base, readArgv=["/{sessionId}", "x"]),
            "unknown placeholder": dict(base, listArgv=base["listArgv"] + ["{prompt}"]),
            "query outside listQueryArgv": dict(base, listArgv=base["listArgv"] + ["{query}"]),
            "before outside readBeforeArgv": dict(base, readArgv=base["readArgv"] + ["{beforeSeq}"]),
            "read without sessionId": dict(base, readArgv=[sys.executable, "show"]),
            "query argv without query": dict(base, listQueryArgv=["--search"]),
            "timeout too long": dict(base, timeoutSec=30),
            "unknown key": dict(base, shell=True),
        }
        for label, entry in bad_entries.items():
            self.write_providers({"codex": entry})
            with self.assertRaises(bridge.BridgeError, msg=label) as caught:
                bridge.load_session_providers(str(self.providers_file))
            self.assertTrue(caught.exception.code.startswith("SESSION_PROVIDERS_INVALID"), label)
        for name in ("phone", "Bad Name", "-x"):
            self.write_providers({name: base})
            with self.assertRaises(bridge.BridgeError):
                bridge.load_session_providers(str(self.providers_file))

    def test_tasks_are_opt_in_and_need_providers(self):
        self.refuses("SESSION_PROVIDERS_REQUIRED", bridge.Node, "mac-mini", SECRET, ["sessions.list"], bridge.Deliverer("none"))
        plain = bridge.Node("mac-mini", SECRET, ["echo"], bridge.Deliverer("none"), sessions=self.reader())
        error = self.refuses("TASK_NOT_ALLOWED", self.dispatch, plain, "sessions.list", {}, "rt_000000000000000000000001")
        self.assertEqual(error.status, 403)
        self.assertNotIn("sessionProviders", plain.health())
        only_list = self.node(tasks=("sessions.list",))
        self.refuses("TASK_NOT_ALLOWED", self.dispatch, only_list, "sessions.read", {"provider": "codex", "sessionId": "019a-one"},
                     "rt_000000000000000000000002")
        self.assertEqual(self.node().health()["sessionProviders"], ["claude", "codex"])
        self.assertEqual(self.calls(), [], "Nothing ran for refused calls")


class ListTests(SessionsBase):
    def test_list_merges_providers_newest_first(self):
        status, result, _ = self.dispatch(self.node(), "sessions.list", {"limit": 10}, "rt_000000000000000000000010")
        self.assertEqual(status, 200)
        self.assertEqual([r["sessionId"] for r in result["sessions"]], ["019a-one", "sess_a", "sess_b", "019a-two"])
        first = result["sessions"][0]
        self.assertEqual((first["provider"], first["title"], first["preview"]), ("codex", "Refactor the trip planner", "split the module"))
        self.assertGreater(first["updatedAt"], 10 ** 12, "seconds become milliseconds")
        self.assertTrue(result["readOnly"])
        self.assertEqual(len(self.calls()), 2)
        for call in self.calls():
            self.assertEqual(call["argv"][:3], ["list", "--limit", "10"])
            self.assertEqual(call["env"], [], "The shared secret never reaches a provider")

    def test_query_provider_archived_and_limit(self):
        reader = self.reader()
        trip = reader.list({"query": "TRIP"})
        self.assertEqual([(r["sessionId"], r["match"]) for r in trip["sessions"]],
                         [("019a-one", "title"), ("sess_a", "title"), ("sess_b", "content")],
                         "Title matches everywhere; content matches only from a provider that searches content")
        self.assertEqual(self.calls()[-1]["argv"][-2:], ["--search", "TRIP"])
        archived = reader.list({"query": "trip", "includeArchived": True, "provider": "codex"})
        self.assertEqual([r["sessionId"] for r in archived["sessions"]], ["019a-one", "019a-old"])
        self.assertTrue(archived["sessions"][1]["archived"])
        self.assertEqual(len(reader.list({"limit": 1})["sessions"]), 1)
        self.refuses("PROVIDER_NOT_ALLOWED", reader.list, {"provider": "off"})
        self.refuses("PROVIDER_NOT_ALLOWED", reader.list, {"provider": "zsh"})

    def test_option_like_values_and_shell_text_are_refused_or_inert(self):
        reader = self.reader()
        for query in ("-rf", "  --exec=/bin/sh", "--help"):
            self.refuses("INPUT_INVALID", reader.list, {"query": query})
        for bad in ({"limit": 0}, {"limit": 51}, {"limit": "5"}, {"limit": True}, {"query": "a\nb"}, {"query": "q" * 201},
                    {"includeArchived": "yes"}, {"provider": "codex", "extra": 1}):
            self.refuses("INPUT_INVALID", reader.list, bad)
        before = len(self.calls())
        reader.list({"query": "notes; rm -rf ~ $(whoami) `id`", "provider": "codex"})
        call = self.calls()[before]
        self.assertEqual(call["argv"][-1], "notes; rm -rf ~ $(whoami) `id`", "One argv element, never a shell")
        self.assertEqual(len(self.calls()), before + 1)

    def test_one_failing_provider_does_not_hide_the_other(self):
        providers = self.providers()
        providers["claude"]["listArgv"] = [sys.executable, "-c", "import sys; sys.exit(2)"]
        self.write_providers(providers)
        result = self.reader().list({})
        self.assertEqual({r["provider"] for r in result["sessions"]}, {"codex"})
        self.assertEqual(result["errors"], [{"provider": "claude", "code": "PROVIDER_FAILED"}])
        self.refuses("PROVIDER_FAILED", self.reader().list, {"provider": "claude"})


class ReadTests(SessionsBase):
    def test_read_pages_and_normalizes_whole_messages(self):
        status, result, _ = self.dispatch(self.node(), "sessions.read", {"provider": "codex", "sessionId": "019a-one", "limit": 5},
                                          "rt_000000000000000000000020")
        self.assertEqual(status, 200)
        messages = result["messages"]
        self.assertEqual([m["seq"] for m in messages], [27, 28, 29, 30, 31])
        self.assertEqual(messages[-1]["role"], "other")
        self.assertEqual(len(messages[-1]["text"]), 3000, "No maxCharsPerMessage: the message comes back whole")
        self.assertNotIn("truncated", messages[-1])
        self.assertEqual(messages[-1]["chars"], 3000)
        self.assertGreater(messages[0]["at"], 10 ** 12)
        self.assertTrue(result["hasMore"])
        self.assertEqual(result["title"], "Session 019a-one")
        self.assertEqual(self.calls()[-1]["argv"], ["show", "019a-one", "--limit", "5"])
        older = self.reader().read({"provider": "codex", "sessionId": "019a-one", "beforeSeq": 27, "limit": 50, "maxCharsPerMessage": 80})
        self.assertEqual([m["seq"] for m in older["messages"]], list(range(1, 27)), "beforeSeq pages back; a bad seq is dropped")
        self.assertFalse(older["hasMore"])
        self.assertEqual(self.calls()[-1]["argv"], ["show", "019a-one", "--limit", "50", "--before", "27"])

    def test_read_refusals_and_provider_failures(self):
        reader = self.reader()
        for bad in ({"provider": "codex", "sessionId": "-p"}, {"provider": "codex", "sessionId": "../etc"}, {"provider": "codex"},
                    {"sessionId": "019a-one"}, {"provider": "codex", "sessionId": "x", "beforeSeq": 0},
                    {"provider": "codex", "sessionId": "x", "maxCharsPerMessage": -1}, {"provider": "codex", "sessionId": "x", "maxCharsPerMessage": "10"},
                    {"provider": "codex", "sessionId": "x", "maxCharsPerMessage": True}, {"provider": "codex", "sessionId": "x", "maxResponseBytes": 0},
                    {"provider": "codex", "sessionId": "x", "maxResponseBytes": "big"}, {"provider": "codex", "sessionId": "x", "write": "hi"}):
            self.refuses("INPUT_INVALID", reader.read, bad)
        self.assertEqual(self.refuses("SESSION_NOT_FOUND", reader.read, {"provider": "codex", "sessionId": "missing"}).status, 404)
        self.assertEqual(self.refuses("PROVIDER_FAILED", reader.read, {"provider": "codex", "sessionId": "crash"}).status, 502)
        self.refuses("PROVIDER_OUTPUT_INVALID", reader.read, {"provider": "codex", "sessionId": "garbage"})
        started = time.time()
        self.assertEqual(self.refuses("PROVIDER_TIMEOUT", reader.read, {"provider": "codex", "sessionId": "slow"}).status, 504)
        self.assertLess(time.time() - started, 10, "The provider is killed at its timeout")
        self.refuses("PROVIDER_NOT_ALLOWED", reader.read, {"provider": "off", "sessionId": "x"})

    def test_refused_call_is_not_burned_in_the_replay_guard(self):
        node = self.node()
        self.refuses("SESSION_NOT_FOUND", self.dispatch, node, "sessions.read", {"provider": "codex", "sessionId": "missing"},
                     "rt_000000000000000000000021")
        self.assertNotIn("rt_000000000000000000000021", node.guard.seen)

    def http_call(self, task, task_input, task_id):
        """One signed dispatch over real HTTP, as the phone sends it; returns (raw answer bytes, verified result)."""
        if not hasattr(self, "server"):
            self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), bridge.make_handler(self.node()))
            threading.Thread(target=self.server.serve_forever, daemon=True).start()
            self.addCleanup(self.server.server_close)
            self.addCleanup(self.server.shutdown)
        body = json.dumps({"eventId": task_id, "taskId": task_id, "node": "mac-mini", "task": task, "input": task_input}).encode("utf-8")
        timestamp = str(int(time.time()))
        request = urllib.request.Request("http://127.0.0.1:{}{}".format(self.server.server_address[1], bridge.DISPATCH_PATH), data=body,
                                         method="POST", headers={"Content-Type": "application/json", "X-HaiPro-Node": "mac-mini",
                                                                 "X-HaiPro-Timestamp": timestamp,
                                                                 "X-HaiPro-Signature": bridge.signature(SECRET, timestamp, "POST", bridge.DISPATCH_PATH, body)})
        with urllib.request.urlopen(request, timeout=10) as response:
            raw = response.read()
        envelope = json.loads(raw.decode("utf-8"))["result"]
        bridge.verify(SECRET, envelope["timestamp"], envelope["signature"], bridge.RESPONSE_METHOD, bridge.DISPATCH_PATH,
                      envelope["payload"].encode("utf-8"))
        return raw, json.loads(envelope["payload"])["result"]

    def test_long_messages_come_back_whole(self):
        """A phone that names its answer size gets every long message whole: > 8000 characters each, > 24,000 in all."""
        raw, result = self.http_call("sessions.read", {"provider": "codex", "sessionId": "long", "maxResponseBytes": 6 * 1024 * 1024},
                                     "rt_000000000000000000000040")
        messages = result["messages"]
        self.assertEqual([m["seq"] for m in messages], [1, 2, 3])
        self.assertEqual(messages[1]["text"], "调研结论与证据。" * 7500)
        self.assertEqual(messages[2]["text"], ("def main():\n    print('x')\n" * 1000).strip())
        self.assertEqual(messages[1]["chars"], 60_000)
        self.assertGreater(sum(len(m["text"]) for m in messages), 24_000)
        self.assertFalse(any(m.get("truncated") for m in messages))
        self.assertFalse(result["hasMore"])
        self.assertGreater(len(raw), 65536, "Larger than the old 64 KiB answer")
        _, whole_cjk = self.http_call("sessions.read", {"provider": "codex", "sessionId": "cjk", "limit": 50, "maxResponseBytes": 6 * 1024 * 1024},
                                      "rt_000000000000000000000041")
        self.assertEqual(len(whole_cjk["messages"]), 50)
        self.assertFalse(whole_cjk["hasMore"])
        self.assertTrue(all(m["text"] == "会话内容" * 1500 for m in whole_cjk["messages"]))
        # An explicit positive cap still clips, at any size (above the old 8000 too).
        skim = self.reader().read({"provider": "codex", "sessionId": "long", "maxCharsPerMessage": 9000, "maxResponseBytes": 6 * 1024 * 1024})
        self.assertEqual(len(skim["messages"][1]["text"]), 9000)
        self.assertTrue(skim["messages"][1]["truncated"])
        self.assertEqual(skim["messages"][1]["chars"], 60_000)
        self.assertNotIn("truncated", skim["messages"][0])
        self.assertEqual(self.reader().read({"provider": "codex", "sessionId": "long", "maxCharsPerMessage": 0,
                                             "maxResponseBytes": 6 * 1024 * 1024})["messages"][1]["text"], "调研结论与证据。" * 7500)
        # A bigger budget than this bridge honors is clamped, not refused.
        self.assertEqual(len(self.reader().read({"provider": "codex", "sessionId": "long", "maxResponseBytes": 2 ** 31})["messages"]), 3)

    def test_oversized_single_message_floor(self):
        """Only one message larger than a whole answer on its own is cut (the memory-bomb floor), and it says so."""
        original = bridge.SESSION_READ_WIRE_BYTES
        bridge.SESSION_READ_WIRE_BYTES = 200_000
        self.addCleanup(setattr, bridge, "SESSION_READ_WIRE_BYTES", original)
        result = self.reader().read({"provider": "codex", "sessionId": "long", "maxResponseBytes": 10 ** 9, "limit": 1, "beforeSeq": 3})
        report = result["messages"][-1]
        self.assertEqual(report["seq"], 2)
        self.assertTrue(report["truncated"])
        self.assertTrue(report["text"].endswith("…"))
        self.assertEqual(report["chars"], 60_000)
        self.assertLessEqual(bridge._wire_size(result), 200_000)
        self.assertGreater(bridge._wire_size(result), 150_000, "Cut to fit, not far below")
        self.assertGreater(original, 5 * 1024 * 1024, "The real floor is several MiB")

    def test_cjk_page_fits_what_a_legacy_phone_reads(self):
        """A phone that names no answer size predates it: it reads at most 64 KiB, so it gets at most that."""
        for task, task_input in (("sessions.read", {"provider": "codex", "sessionId": "cjk", "limit": 50, "maxCharsPerMessage": 8000}),
                                 ("sessions.read", {"provider": "codex", "sessionId": "long"}),
                                 ("sessions.list", {"limit": 50})):
            task_id = "rt_0000000000000000000000{}".format({"cjk": "30", "long": "32"}.get(task_input.get("sessionId"), "31"))
            raw, result = self.http_call(task, task_input, task_id)
            self.assertLessEqual(len(raw), 65536, "The phone reads at most 64 KiB")
            if task_input.get("sessionId") == "long":
                self.assertEqual(result["messages"][-1]["seq"], 3)
                self.assertTrue(result["hasMore"] or result["messages"][-1].get("truncated"), "Paged or flagged, never silently cut")
            elif task == "sessions.read":
                self.assertTrue(result["hasMore"])
                self.assertGreaterEqual(len(result["messages"]), 1)
                self.assertEqual(result["messages"][-1]["seq"], 50, "The newest messages are kept")


class WriteTests(SessionsBase):
    """sessions.send / sessions.stop: opt-in twice (--tasks and a per-provider command), message on stdin only."""

    WRITE = ("sessions.list", "sessions.read", "sessions.send", "sessions.stop")

    def test_write_tasks_need_a_provider_with_that_command(self):
        providers = self.providers()
        for key in ("sendArgv", "stopArgv"):
            del providers["codex"][key]
        self.write_providers(providers)
        reader = self.reader()
        self.refuses("SESSION_WRITE_PROVIDERS_REQUIRED:sendArgv",
                     lambda: bridge.Node("mac-mini", SECRET, ["sessions.send"], bridge.Deliverer("none"), sessions=reader))
        self.refuses("SESSION_WRITE_PROVIDERS_REQUIRED:stopArgv",
                     lambda: bridge.Node("mac-mini", SECRET, ["sessions.stop"], bridge.Deliverer("none"), sessions=reader))
        self.assertEqual(reader.writable("sessions.send"), [])

    def test_write_command_rules_in_the_provider_file(self):
        base = self.providers()["codex"]
        for label, entry in {"relative send": dict(base, sendArgv=["python3", "send", "{sessionId}"]),
                             "send without sessionId": dict(base, sendArgv=[sys.executable, "send"]),
                             "text placeholder in argv": dict(base, sendArgv=[sys.executable, "send", "{sessionId}", "{text}"]),
                             "query placeholder in stop": dict(base, stopArgv=[sys.executable, "stop", "{sessionId}", "{query}"]),
                             "placeholder in stop argv[0]": dict(base, stopArgv=["/{sessionId}", "stop"])}.items():
            self.write_providers({"codex": entry})
            with self.assertRaises(bridge.BridgeError, msg=label) as caught:
                bridge.load_session_providers(str(self.providers_file))
            self.assertTrue(caught.exception.code.startswith("SESSION_PROVIDERS_INVALID"), label)

    def test_send_is_opt_in_through_tasks(self):
        node = self.node()  # list + read only
        self.refuses("TASK_NOT_ALLOWED", self.dispatch, node, "sessions.send", {"provider": "codex", "sessionId": "019a-one", "text": "hi"},
                     "rt_000000000000000000000040")
        self.refuses("TASK_NOT_ALLOWED", self.dispatch, node, "sessions.stop", {"provider": "codex", "sessionId": "019a-one"},
                     "rt_000000000000000000000041")
        self.assertEqual(self.writes(), [], "Nothing ran for refused writes")
        self.assertNotIn("sessionWriters", node.health())
        self.assertEqual(self.node(tasks=self.WRITE).health()["sessionWriters"], {"sessions.send": ["codex"], "sessions.stop": ["codex"]})

    def test_send_runs_the_command_with_the_text_on_stdin(self):
        node = self.node(tasks=self.WRITE)
        text = "-rf --help $(whoami) `id`; 继续把迁移做完\n第二行"
        status, result, _ = self.dispatch(node, "sessions.send", {"provider": "codex", "sessionId": "019a-one", "text": text},
                                          "rt_000000000000000000000042")
        self.assertEqual(status, 200)
        self.assertEqual(result, {"provider": "codex", "sessionId": "019a-one", "sent": True, "accepted": True, "turnId": "turn-7"})
        call = self.writes()[-1]
        self.assertEqual(call["op"], "send")
        self.assertEqual(call["argv"], ["019a-one"], "Only the session ID reaches argv; an option-like message never does")
        self.assertEqual(call["stdin"], text, "The message arrives verbatim on stdin")

    def test_stop_runs_the_stop_command(self):
        node = self.node(tasks=self.WRITE)
        status, result, _ = self.dispatch(node, "sessions.stop", {"provider": "codex", "sessionId": "019a-one"}, "rt_000000000000000000000043")
        self.assertEqual((status, result), (200, {"provider": "codex", "sessionId": "019a-one", "stopped": True}))
        self.assertEqual(self.writes()[-1], {"op": "stop", "argv": ["019a-one"], "stdin": None})
        reader = self.reader()
        self.assertEqual(reader.stop({"provider": "codex", "sessionId": "quiet"})["stopped"], True, "Empty output means it stopped")
        self.assertEqual(reader.stop({"provider": "codex", "sessionId": "refused"})["stopped"], False)
        self.assertEqual(reader.send({"provider": "codex", "sessionId": "refused", "text": "x"})["accepted"], False)
        self.assertNotIn("turnId", reader.send({"provider": "codex", "sessionId": "quiet", "text": "x"}))

    def test_write_refusals_and_failures(self):
        reader = self.reader()
        for bad in ({"provider": "codex", "sessionId": "-p", "text": "hi"}, {"provider": "codex", "sessionId": "../x", "text": "hi"},
                    {"provider": "codex", "sessionId": "019a-one", "text": "   "}, {"provider": "codex", "sessionId": "019a-one", "text": "x" * 16001},
                    {"provider": "codex", "sessionId": "019a-one", "text": "a\x00b"}, {"provider": "codex", "sessionId": "019a-one", "text": 7},
                    {"provider": "codex", "sessionId": "019a-one", "text": "hi", "argv": ["--x"]}, {"provider": "codex", "sessionId": "019a-one"}):
            self.refuses("INPUT_INVALID", reader.send, bad)
        self.refuses("INPUT_INVALID", reader.stop, {"provider": "codex", "sessionId": "019a-one", "text": "hi"})
        self.assertEqual(self.refuses("PROVIDER_READ_ONLY", reader.send, {"provider": "claude", "sessionId": "sess_a", "text": "hi"}).status, 403)
        self.assertEqual(self.refuses("PROVIDER_READ_ONLY", reader.stop, {"provider": "claude", "sessionId": "sess_a"}).status, 403)
        self.refuses("PROVIDER_NOT_ALLOWED", reader.send, {"provider": "zsh", "sessionId": "x", "text": "hi"})
        self.assertEqual(self.refuses("SESSION_NOT_FOUND", reader.send, {"provider": "codex", "sessionId": "missing", "text": "hi"}).status, 404)
        self.assertEqual(self.refuses("PROVIDER_FAILED", reader.stop, {"provider": "codex", "sessionId": "crash"}).status, 502)
        started = time.time()
        self.assertEqual(self.refuses("PROVIDER_TIMEOUT", reader.send, {"provider": "codex", "sessionId": "slow", "text": "hi"}).status, 504)
        self.assertLess(time.time() - started, 10, "A send command is killed at its timeout")
        self.assertEqual([w["op"] for w in self.writes()], ["send", "stop", "send"], "Refused inputs never ran a command")


if __name__ == "__main__":
    unittest.main()

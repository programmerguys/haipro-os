"""Host tests for reading the owner's outside conversations and adopting them as HaiPro native runs.

* Read-only scanners (``haipro_session_sources.py``) over fixtures written to a temporary directory: Claude Code
  project transcripts (JSONL), Codex rollouts (JSONL) and a T3 Code state database (SQLite, both the v2
  orchestration layout and the older one). The fixtures are never changed by a scan (bytes and mtimes compared),
  and the T3 connection cannot write.
* ``sessions.list`` / ``sessions.read`` over those scanners next to an owner command provider: ``originSource``,
  ``adopted``, ``adoptedTaskId``, ``cwd``, ``updatedAtMs``, node fields, queries, paging, and the duplicate folding
  (a Codex rollout that mirrors a T3 thread; the transcript a native run's own agent CLI writes).
* ``delegate.adopt``: the history is imported as context of a new native run (a mock Claude Code ``stream-json``
  CLI that records what it received), started in the conversation's own directory, never in the original tool; the
  mapping and the imported messages are kept, ``delegate.send`` continues it, ``sessions.read`` with ``source:
  "haipro"`` reads the whole conversation, a second adopt answers with the same run, and refusals hold.

Nothing here reads a real home directory or talks to a real provider.
"""
import hashlib
import importlib.util
import json
import os
import pathlib
import sqlite3
import sys
import tempfile
import textwrap
import time
import unittest

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
spec = importlib.util.spec_from_file_location("haipro_node_bridge_adopt", BRIDGE)
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)
native = bridge.native
sources_mod = bridge.scanners

# Test-only shared secret (32 characters). Real secrets live in owner-only files.
SECRET = b"0123456789abcdef0123456789abcdef"

CLAUDE_ID = "11111111-2222-4333-8444-555555555555"
CLAUDE_OLD_ID = "11111111-2222-4333-8444-000000000000"
CODEX_ID = "019a0000-0000-7000-8000-00000000c0de"
CODEX_MIRROR_ID = "019a0000-0000-7000-8000-0000000000aa"
T3_ID = "thread-alpha"

# A Claude Code stream-json CLI: records the prompt it read on stdin, keeps per-session history for --resume.
MOCK_CLAUDE = textwrap.dedent('''\
    import json, os, sys, uuid
    args = sys.argv[1:]
    prompt = sys.stdin.read()
    state = os.environ["MOCK_STATE"]
    with open(os.environ["MOCK_PROMPTS"], "a") as log:
        log.write(json.dumps({"argv": args, "cwd": os.getcwd(), "prompt": prompt}) + "\\n")
    resume = args[args.index("--resume") + 1] if "--resume" in args else ""
    sid = resume or "sess-" + uuid.uuid4().hex[:12]
    path = os.path.join(state, sid + ".json")
    history = json.load(open(path)) if resume and os.path.exists(path) else []
    history.append(prompt[-40:])
    json.dump(history, open(path, "w"))
    def out(obj):
        print(json.dumps(obj), flush=True)
    out({"type": "system", "subtype": "init", "session_id": sid, "model": "mock-model"})
    answer = "native turn %d done" % len(history)
    out({"type": "assistant", "session_id": sid, "message": {"id": "m%d" % len(history), "content": [{"type": "text", "text": answer}]}})
    out({"type": "result", "subtype": "success", "is_error": False, "result": answer, "session_id": sid})
''')


def wait_for(predicate, timeout=15.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        value = predicate()
        if value:
            return value
        time.sleep(0.05)
    raise AssertionError("condition not met in {} s".format(timeout))


def jsonl(path, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8")


def snapshot(root):
    """Every file under ``root`` with its bytes' digest and mtime (a scan must change none of them)."""
    out = {}
    for path in sorted(pathlib.Path(root).rglob("*")):
        if path.is_file():
            out[str(path)] = (hashlib.sha256(path.read_bytes()).hexdigest(), path.stat().st_mtime_ns)
    return out


class Fixtures(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name).resolve()
        self.work = self.root / "work"
        self.repo = self.work / "repo"
        self.repo.mkdir(parents=True)
        self.claude_dir = self.root / "claude-projects"
        self.codex_dir = self.root / "codex-sessions"
        self.t3_db = self.root / "t3" / "statev2.sqlite"
        self.write_claude()
        self.write_codex()
        self.write_t3()

    def write_claude(self):
        repo = str(self.repo)
        jsonl(self.claude_dir / "-work-repo" / (CLAUDE_ID + ".jsonl"), [
            {"type": "session-owner", "sessionId": CLAUDE_ID},
            {"type": "user", "cwd": repo, "sessionId": CLAUDE_ID, "timestamp": "2026-12-01T10:00:00.000Z",
             "message": {"role": "user", "content": "<environment_context>\n  <cwd>/x</cwd>\n</environment_context>"}},
            {"type": "user", "cwd": repo, "sessionId": CLAUDE_ID, "timestamp": "2026-12-01T10:00:01.000Z",
             "message": {"role": "user", "content": "Fix the flaky login test"}},
            {"type": "assistant", "cwd": repo, "timestamp": "2026-12-01T10:00:05.000Z",
             "message": {"id": "a1", "model": "claude-opus-5-5", "content": [{"type": "text", "text": "Looking at the test."},
                                                                              {"type": "tool_use", "id": "t1", "name": "Bash", "input": {}}]}},
            {"type": "user", "cwd": repo, "timestamp": "2026-12-01T10:00:06.000Z",
             "message": {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t1", "content": "SECRET TOOL OUTPUT"}]}},
            {"type": "assistant", "cwd": repo, "timestamp": "2026-12-01T10:00:09.000Z",
             "message": {"id": "a2", "content": [{"type": "text", "text": "The retry was missing; added it."}]}},
            {"type": "assistant", "cwd": repo, "isSidechain": True, "timestamp": "2026-12-01T10:00:10.000Z",
             "message": {"id": "s1", "content": [{"type": "text", "text": "SIDECHAIN"}]}},
            {"type": "user", "cwd": repo, "timestamp": "2026-12-01T10:05:00.000Z",
             "message": {"role": "user", "content": [{"type": "text", "text": "Now run the whole suite"}]}},
            {"type": "assistant", "cwd": repo, "timestamp": "2026-12-01T10:06:00.000Z",
             "message": {"id": "a3", "content": [{"type": "text", "text": "All 214 tests pass."}]}},
            {"type": "custom-title", "customTitle": "Login test fix", "sessionId": CLAUDE_ID},
        ])
        jsonl(self.claude_dir / "-work-repo" / (CLAUDE_OLD_ID + ".jsonl"), [
            {"type": "user", "cwd": repo, "timestamp": "2026-11-01T08:00:00.000Z", "message": {"role": "user", "content": "Old question about docs"}},
            {"type": "assistant", "cwd": repo, "timestamp": "2026-11-01T08:00:30.000Z", "message": {"id": "b", "content": [{"type": "text", "text": "Old answer"}]}},
        ])
        jsonl(self.claude_dir / "-work-repo" / "33333333-2222-4333-8444-555555555555.jsonl", [{"type": "mode", "mode": "x"}])  # No conversation.
        (self.claude_dir / "-work-repo" / "notes.txt").write_text("not a transcript")
        for name, stamp in ((CLAUDE_ID, "2026-12-01T10:06:00"), (CLAUDE_OLD_ID, "2026-11-01T08:00:30")):
            when = time.mktime(time.strptime(stamp, "%Y-%m-%dT%H:%M:%S"))
            os.utime(self.claude_dir / "-work-repo" / (name + ".jsonl"), (when, when))

    def write_codex(self):
        day = self.codex_dir / "2026" / "12" / "02"
        repo = str(self.repo)
        for session, prompt, answer, minute in ((CODEX_ID, "Draft the release notes", "Here are the notes.", 10),
                                                (CODEX_MIRROR_ID, "Mirror of a T3 thread", "mirror answer", 20)):
            jsonl(day / "rollout-2026-12-02T09-{:02d}-00-{}.jsonl".format(minute, session), [
                {"type": "session_meta", "timestamp": "2026-12-02T09:{:02d}:00.000Z".format(minute),
                 "payload": {"id": session, "cwd": repo, "originator": "codex_cli"}},
                {"type": "response_item", "timestamp": "2026-12-02T09:{:02d}:01.000Z".format(minute),
                 "payload": {"type": "message", "role": "developer", "content": [{"type": "input_text", "text": "system rules"}]}},
                {"type": "response_item", "timestamp": "2026-12-02T09:{:02d}:02.000Z".format(minute),
                 "payload": {"type": "message", "role": "user", "content": [{"type": "input_text", "text": "# AGENTS.md instructions for /x\n\nrules"}]}},
                {"type": "turn_context", "timestamp": "2026-12-02T09:{:02d}:02.500Z".format(minute), "payload": {"cwd": repo, "model": "gpt-6.2"}},
                {"type": "response_item", "timestamp": "2026-12-02T09:{:02d}:03.000Z".format(minute),
                 "payload": {"type": "message", "role": "user", "content": [{"type": "input_text", "text": prompt}]}},
                {"type": "response_item", "timestamp": "2026-12-02T09:{:02d}:04.000Z".format(minute),
                 "payload": {"type": "custom_tool_call", "name": "shell", "input": "ls"}},
                {"type": "response_item", "timestamp": "2026-12-02T09:{:02d}:05.000Z".format(minute),
                 "payload": {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": answer}]}},
            ])

    def write_t3(self):
        self.t3_db.parent.mkdir(parents=True)
        db = sqlite3.connect(str(self.t3_db))
        db.executescript("""
            CREATE TABLE orchestration_v2_projection_threads (thread_id TEXT PRIMARY KEY, project_id TEXT, title TEXT, default_provider TEXT,
              created_at TEXT, updated_at TEXT, archived_at TEXT, deleted_at TEXT, payload_json TEXT);
            CREATE TABLE orchestration_v2_projection_messages (message_id TEXT PRIMARY KEY, thread_id TEXT, role TEXT, created_at TEXT,
              payload_json TEXT);
            CREATE TABLE orchestration_v2_projection_provider_threads (provider_thread_id TEXT PRIMARY KEY, thread_id TEXT, driver TEXT,
              payload_json TEXT);
            CREATE TABLE projection_projects (project_id TEXT PRIMARY KEY, title TEXT, workspace_root TEXT);
        """)
        db.execute("INSERT INTO projection_projects VALUES ('p1', 'repo', ?)", (str(self.repo),))
        threads = [(T3_ID, "p1", "Refactor the sync engine", "codex", "2026-12-03T12:00:00.000Z", None, None,
                    {"modelSelection": {"instanceId": "codex", "model": "gpt-6.2"}}),
                   ("thread-archived", "p1", "Archived idea", "claudeAgent", "2026-12-03T13:00:00.000Z", "2026-12-03T14:00:00.000Z", None, {}),
                   ("thread-deleted", "p1", "Deleted", "codex", "2026-12-03T15:00:00.000Z", None, "2026-12-03T16:00:00.000Z", {})]
        for thread_id, project, title, provider, updated, archived, deleted, payload in threads:
            db.execute("INSERT INTO orchestration_v2_projection_threads VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                       (thread_id, project, title, provider, updated, updated, archived, deleted, json.dumps(payload)))
        messages = [("m1", T3_ID, "user", "2026-12-03T11:00:00.000Z", "Split the sync engine into two modules"),
                    ("m2", T3_ID, "assistant", "2026-12-03T11:01:00.000Z", "Plan: core and transport."),
                    ("m3", T3_ID, "system", "2026-12-03T11:01:30.000Z", "system note"),
                    ("m4", T3_ID, "user", "2026-12-03T11:30:00.000Z", "Go ahead"),
                    ("m5", T3_ID, "assistant", "2026-12-03T11:59:00.000Z", "Done; both modules build.")]
        for message_id, thread_id, role, created, text in messages:
            db.execute("INSERT INTO orchestration_v2_projection_messages VALUES (?, ?, ?, ?, ?)",
                       (message_id, thread_id, role, created, json.dumps({"text": text, "role": role})))
        db.execute("INSERT INTO orchestration_v2_projection_provider_threads VALUES ('pt1', ?, 'codex', ?)",
                   (T3_ID, json.dumps({"nativeThreadRef": {"driver": "codex", "nativeId": CODEX_MIRROR_ID}})))
        db.commit()
        db.close()

    def sources(self, names=("claude", "codex", "t3")):
        return sources_mod.make_sources(names, self.claude_dir, self.codex_dir, self.t3_db)


class ScannerTests(Fixtures):
    def test_claude_transcripts(self):
        before = snapshot(self.claude_dir)
        claude = self.sources(["claude"])["claude"]
        rows = claude.list([], 10)
        self.assertEqual([r["sessionId"] for r in rows], [CLAUDE_ID, CLAUDE_OLD_ID])  # Newest first; empty transcripts left out.
        first = rows[0]
        self.assertEqual((first["title"], first["preview"], first["cwd"]), ("Login test fix", "Now run the whole suite", str(self.repo)))
        self.assertEqual(first["updatedAtMs"], sources_mod.iso_millis("2026-12-01T10:06:00.000Z"))
        self.assertEqual([r["sessionId"] for r in claude.list(["docs"], 10)], [CLAUDE_OLD_ID])
        history = claude.read(CLAUDE_ID)
        self.assertEqual([(m["role"], m["text"]) for m in history["messages"]], [
            ("user", "Fix the flaky login test"),
            ("assistant", "Looking at the test.\n\nThe retry was missing; added it."),  # One answer across a tool call.
            ("user", "Now run the whole suite"),
            ("assistant", "All 214 tests pass.")])
        text = json.dumps(history)
        for hidden in ("environment_context", "SECRET TOOL OUTPUT", "SIDECHAIN"):
            self.assertNotIn(hidden, text)
        self.assertEqual((history["cwd"], history["model"], history["providerHint"]), (str(self.repo), "claude-opus-5-5", "claude"))
        self.assertTrue(all(m["timestampMs"] > 0 for m in history["messages"]))
        for bad in ("missing-id", "../-work-repo/" + CLAUDE_ID, "*"):
            with self.assertRaises(sources_mod.SourceError) as caught:
                claude.read(bad)
            self.assertEqual(caught.exception.code, "SESSION_NOT_FOUND")
        self.assertEqual(snapshot(self.claude_dir), before)

    def test_codex_rollouts(self):
        before = snapshot(self.codex_dir)
        codex = self.sources(["codex"])["codex"]
        rows = codex.list([], 10)
        self.assertEqual([r["sessionId"] for r in rows], [CODEX_MIRROR_ID, CODEX_ID])
        self.assertEqual((rows[1]["title"], rows[1]["cwd"]), ("Draft the release notes", str(self.repo)))
        history = codex.read(CODEX_ID)
        self.assertEqual([(m["role"], m["text"]) for m in history["messages"]],
                         [("user", "Draft the release notes"), ("assistant", "Here are the notes.")])
        self.assertEqual((history["model"], history["providerHint"]), ("gpt-6.2", "codex"))
        self.assertNotIn("AGENTS.md", json.dumps(history))
        self.assertNotIn("system rules", json.dumps(history))
        with self.assertRaises(sources_mod.SourceError):
            codex.read("019a0000-0000-7000-8000-000000000000")
        self.assertEqual(snapshot(self.codex_dir), before)

    def test_t3_database_is_read_only(self):
        before = snapshot(self.t3_db.parent)
        t3 = self.sources(["t3"])["t3"]
        rows = t3.list([], 10)
        self.assertEqual([r["sessionId"] for r in rows], [T3_ID])  # Archived and deleted threads are left out.
        self.assertEqual((rows[0]["title"], rows[0]["preview"], rows[0]["cwd"], rows[0]["providerHint"]),
                         ("Refactor the sync engine", "Go ahead", str(self.repo), "codex"))
        self.assertEqual([r["sessionId"] for r in t3.list([], 10, include_archived=True)], ["thread-archived", T3_ID])
        history = t3.read(T3_ID)
        self.assertEqual([m["role"] for m in history["messages"]], ["user", "assistant", "user", "assistant"])
        self.assertEqual(history["messages"][-1]["text"], "Done; both modules build.")
        self.assertEqual(t3.mirrors(), {("codex", CODEX_MIRROR_ID): T3_ID})
        with self.assertRaises(sources_mod.SourceError):
            t3.read("thread-deleted")
        db = t3.connect()
        with self.assertRaises(sqlite3.OperationalError):
            db.execute("DELETE FROM orchestration_v2_projection_threads")
        db.close()
        self.assertEqual(snapshot(self.t3_db.parent), before)

    def test_t3_older_layout(self):
        legacy = self.root / "legacy.sqlite"
        db = sqlite3.connect(str(legacy))
        db.executescript("""
            CREATE TABLE projection_threads (thread_id TEXT, project_id TEXT, title TEXT, worktree_path TEXT, updated_at TEXT,
              archived_at TEXT, deleted_at TEXT, model_selection_json TEXT);
            CREATE TABLE projection_thread_messages (message_id TEXT, thread_id TEXT, role TEXT, text TEXT, created_at TEXT);
        """)
        db.execute("INSERT INTO projection_threads VALUES ('old-1', 'p', 'Legacy thread', ?, '2026-10-01T00:00:00Z', NULL, NULL, ?)",
                   (str(self.repo), json.dumps({"provider": "claudeAgent", "model": "claude-x"})))
        db.execute("INSERT INTO projection_thread_messages VALUES ('a', 'old-1', 'user', 'hello legacy', '2026-10-01T00:00:00Z')")
        db.commit()
        db.close()
        t3 = sources_mod.T3Source(legacy)
        self.assertEqual([(r["sessionId"], r["cwd"], r["providerHint"]) for r in t3.list([], 5)], [("old-1", str(self.repo), "claude")])
        self.assertEqual(t3.read("old-1")["messages"][0]["text"], "hello legacy")

    def test_missing_roots_list_nothing(self):
        gone = sources_mod.make_sources(["claude", "codex", "t3"], self.root / "no1", self.root / "no2", self.root / "no3.sqlite")
        self.assertEqual([gone[n].list([], 5) for n in ("claude", "codex", "t3")], [[], [], []])

    def test_adoption_prompt_budget(self):
        history = {"sessionId": "s", "cwd": "/w", "title": "T", "messages": [
            {"role": "user" if i % 2 == 0 else "assistant", "text": ("ask %d " % i) + "x" * 900, "timestampMs": i} for i in range(200)]}
        text, stats = sources_mod.adoption_prompt("codex", history, "next step please", history_chars=20_000)
        self.assertLess(len(text), 30_000)
        self.assertTrue(stats["contextTruncated"])
        self.assertEqual(stats["importedMessages"], 200)
        self.assertEqual(stats["contextMessages"] + stats["digestedMessages"], 200)
        self.assertIn("- ask 0 ", text)  # The very first request survives in the digest.
        self.assertIn("ask 199 ", text)  # The newest message is in the transcript.
        self.assertTrue(text.rstrip().endswith("<new_message>\nnext step please\n</new_message>"))


class ListReadTests(Fixtures):
    def reader(self, names=("claude", "codex", "t3"), adoptions=None):
        return bridge.SessionReader({}, sources=self.sources(names), adoptions=adoptions, node_id="mac-mini", node_label="Mac mini")

    def test_rows_carry_origin_and_adoption_fields(self):
        listed = self.reader().list({"limit": 20})
        rows = {(r["provider"], r["sessionId"]): r for r in listed["sessions"]}
        self.assertEqual(set(rows), {("t3", T3_ID), ("codex", CODEX_ID), ("claude", CLAUDE_ID), ("claude", CLAUDE_OLD_ID)})
        self.assertNotIn(("codex", CODEX_MIRROR_ID), rows)  # The rollout mirrors the T3 thread, which is listed.
        for (provider, _), row in rows.items():
            self.assertEqual((row["originSource"], row["adopted"], row["adoptedTaskId"]), (provider, False, None))
            self.assertEqual((row["nodeId"], row["nodeLabel"]), ("mac-mini", "Mac mini"))
            self.assertEqual(row["updatedAtMs"], row["updatedAt"])
            self.assertEqual(row["cwd"], str(self.repo))
        order = [r["updatedAtMs"] for r in listed["sessions"]]
        self.assertEqual(order, sorted(order, reverse=True))
        self.assertTrue(listed["readOnly"])
        only_codex = self.reader().list({"source": "codex"})["sessions"]
        mirror = [r for r in only_codex if r["sessionId"] == CODEX_MIRROR_ID][0]
        self.assertEqual(mirror["mirrorOf"], {"source": "t3", "sessionId": T3_ID})  # Shown, but marked, when T3 is not listed.
        self.assertEqual([r["sessionId"] for r in self.reader().list({"query": "sync engine"})["sessions"]], [T3_ID])
        self.assertEqual(self.reader().list({"limit": 1})["sessions"][0]["sessionId"], T3_ID)

    def test_read_normalized_history_with_paging(self):
        reader = self.reader()
        read = reader.read({"source": "claude", "sessionId": CLAUDE_ID, "limit": 2})
        self.assertEqual((read["provider"], read["originSource"], read["adopted"], read["adoptedTaskId"], read["cwd"]),
                         ("claude", "claude", False, None, str(self.repo)))
        self.assertEqual([m["text"] for m in read["messages"]], ["Now run the whole suite", "All 214 tests pass."])
        self.assertTrue(read["hasMore"] and all(m["timestampMs"] > 0 and m["role"] in ("user", "assistant") for m in read["messages"]))
        older = reader.read({"provider": "claude", "sessionId": CLAUDE_ID, "limit": 5, "beforeSeq": read["messages"][0]["seq"]})
        self.assertEqual([m["role"] for m in older["messages"]], ["user", "assistant"])
        self.assertFalse(older["hasMore"])
        t3 = reader.read({"source": "t3", "sessionId": T3_ID})
        self.assertEqual((t3["title"], len(t3["messages"])), ("Refactor the sync engine", 4))
        for bad in ({"source": "claude", "provider": "codex", "sessionId": CLAUDE_ID}, {"source": "claude", "sessionId": "-rf"},
                    {"source": "claude", "sessionId": CLAUDE_ID, "path": "/etc"}):
            with self.assertRaises(bridge.BridgeError) as caught:
                reader.read(bad)
            self.assertEqual(caught.exception.code, "INPUT_INVALID")
        with self.assertRaises(bridge.BridgeError) as caught:
            reader.read({"source": "codex", "sessionId": "no-such"})
        self.assertEqual((caught.exception.code, caught.exception.status), ("SESSION_NOT_FOUND", 404))
        with self.assertRaises(bridge.BridgeError) as caught:
            reader.send({"provider": "claude", "sessionId": CLAUDE_ID, "text": "hi"})
        self.assertEqual(caught.exception.code, "PROVIDER_READ_ONLY")  # The scanners never write to the original tool.

    def test_sources_and_providers_cannot_share_a_name(self):
        with self.assertRaises(bridge.BridgeError) as caught:
            bridge.SessionReader({"codex": {}}, sources=self.sources(["codex"]))
        self.assertEqual(caught.exception.code, "SESSION_SOURCE_CONFLICT:codex")

    def test_cli_wires_sources(self):
        parser = bridge.build_parser()
        args = parser.parse_args(["--node-id", "mac-mini", "serve", "--session-sources", "claude,t3", "--claude-projects-dir", str(self.claude_dir),
                                  "--t3-state-db", str(self.t3_db), "--node-label", "Mac mini"])
        self.assertEqual((args.session_sources, args.node_label), ("claude,t3", "Mac mini"))
        self.assertIn("delegate.adopt", bridge.BUILTIN_TASKS)
        self.assertNotIn("delegate.adopt", bridge.DELEGATE_TASKS)  # Older callers that enable every delegate.* task are unchanged.


class AdoptTests(Fixtures):
    def setUp(self):
        super().setUp()
        self.mock_state = self.root / "mock-state"
        self.mock_state.mkdir()
        self.prompts = self.root / "prompts.jsonl"
        for key, value in (("MOCK_STATE", self.mock_state), ("MOCK_PROMPTS", self.prompts)):
            os.environ[key] = str(value)
            self.addCleanup(os.environ.pop, key, None)
        script = self.root / "mock_claude.py"
        script.write_text(MOCK_CLAUDE, encoding="utf-8")
        py = sys.executable
        runners = {"claude": {"argv": [py, str(script), "-p", "--output-format", "stream-json"], "promptVia": "stdin", "stream": "claude",
                              "resumeArgv": [py, str(script), "-p", "--output-format", "stream-json", "--resume", "{sessionId}"],
                              "modelArgv": ["--model", "{model}"]}}
        self.runners_file = self.root / "runners.json"
        self.runners_file.write_text(json.dumps({"schema": bridge.DELEGATE_RUNNERS_SCHEMA, "runners": runners}), encoding="utf-8")
        os.chmod(str(self.runners_file), 0o600)
        state = self.root / "state"
        self.queue = bridge.EventQueue(state / "events.sqlite3")
        self.store = bridge.DelegateStore(state / "delegate.sqlite3")
        self.addCleanup(self.queue.close)
        self.addCleanup(self.store.close)
        self.executor = bridge.DelegateExecutor("mac-mini", self.store, self.queue, bridge.load_runners(self.runners_file),
                                                bridge.parse_roots([str(self.work)]), state / "delegate-logs", max_running=3, kill_grace=0.5,
                                                labels=["always-on"])
        self.executor.sources = self.sources()
        self.addCleanup(self.stop_all)
        self.reader = bridge.SessionReader({}, sources=self.executor.sources, adoptions=self.store, node_id="mac-mini", node_label="Mac mini")

    def stop_all(self):
        for run in list(self.executor.native_runs.values()):
            process = run.get("process")
            if process is not None and process.poll() is None:
                native.terminate_tree(process, 0.5)
            run["thread"].join(10)

    def finished(self, task_id):
        def done():
            row = self.executor.status({"taskId": task_id})
            return row if row["status"] not in ("running", "queued") and task_id not in self.executor.native_runs else None
        return wait_for(done)

    def prompts_seen(self):
        return [json.loads(line) for line in self.prompts.read_text().splitlines()] if self.prompts.exists() else []

    def test_adopt_imports_history_and_runs_natively(self):
        before = {**snapshot(self.claude_dir), **snapshot(self.t3_db.parent)}
        adopted = self.executor.adopt({"source": "claude", "sourceSessionId": CLAUDE_ID, "prompt": "Also add a regression test"})
        task_id = adopted["taskId"]
        self.assertRegex(task_id, r"dg_[0-9a-f]{24}\Z")
        self.assertEqual((adopted["adopted"], adopted["originSource"], adopted["sourceSessionId"], adopted["status"], adopted["backend"]),
                         (True, "claude", CLAUDE_ID, "running", "native"))
        self.assertEqual((adopted["provider"], adopted["cwd"], adopted["title"], adopted["importedMessages"]),
                         ("claude", str(self.repo), "Login test fix", 4))
        self.assertEqual(adopted["card"]["taskId"], task_id)
        self.assertTrue(adopted["card"]["adopted"] and adopted["card"]["status"] == "running")
        row = self.finished(task_id)
        self.assertEqual((row["status"], row["summary"]), ("completed", "native turn 1 done"))
        seen = self.prompts_seen()
        self.assertEqual(len(seen), 1)
        self.assertEqual(seen[0]["cwd"], str(self.repo))  # The conversation's own directory.
        prompt = seen[0]["prompt"]
        self.assertIn('<imported_conversation source="claude" session="{}" messages="4">'.format(CLAUDE_ID), prompt)
        for line in ("Fix the flaky login test", "The retry was missing; added it.", "All 214 tests pass."):
            self.assertIn(line, prompt)
        self.assertTrue(prompt.rstrip().endswith("<new_message>\nAlso add a regression test\n</new_message>"))
        self.assertNotIn("--resume", seen[0]["argv"])  # A brand-new native session; the original is never resumed.
        # The original transcripts and the T3 database are untouched.
        self.assertEqual({**snapshot(self.claude_dir), **snapshot(self.t3_db.parent)}, before)
        # The mapping is durable.
        mapping = self.store.adoption("claude", CLAUDE_ID)
        self.assertEqual((mapping["taskId"], mapping["importedMessages"], mapping["cwd"]), (task_id, 4, str(self.repo)))
        # The list shows the original as adopted; the native run's own transcript (if listed) is folded away.
        self.write_native_transcript(row["providerSessionId"])
        listed = self.reader.list({"source": "claude", "limit": 20})["sessions"]
        self.assertEqual([r["sessionId"] for r in listed].count(row["providerSessionId"]), 0)
        original = [r for r in listed if r["sessionId"] == CLAUDE_ID][0]
        self.assertEqual((original["adopted"], original["adoptedTaskId"], original["originSource"]), (True, task_id, "claude"))
        self.assertGreaterEqual(original["updatedAtMs"], row["startedAt"])
        # sessions.read source "haipro": the imported history, then the new turn and the agent's answer.
        whole = self.reader.read({"source": "haipro", "sessionId": task_id, "limit": 50})
        self.assertEqual((whole["originSource"], whole["adopted"], whole["adoptedTaskId"], whole["importedFrom"]),
                         ("haipro", True, task_id, {"source": "claude", "sessionId": CLAUDE_ID}))
        self.assertEqual([(m["role"], m["text"]) for m in whole["messages"]][-3:], [
            ("assistant", "All 214 tests pass."), ("user", "Also add a regression test"), ("assistant", "native turn 1 done")])
        self.assertEqual(len(whole["messages"]), 6)
        original_read = self.reader.read({"source": "claude", "sessionId": CLAUDE_ID})
        self.assertEqual((original_read["adopted"], original_read["adoptedTaskId"]), (True, task_id))
        # delegate.send continues the native run; the conversation grows.
        self.executor.send({"taskId": task_id, "prompt": "Ship it", "turn": 2})
        row = self.finished(task_id)
        self.assertEqual(row["summary"], "native turn 2 done")
        resumed = self.prompts_seen()[1]
        self.assertEqual(resumed["argv"][resumed["argv"].index("--resume") + 1], row["providerSessionId"])
        self.assertEqual(resumed["prompt"], "Ship it")  # Later turns carry only the new message.
        whole = self.reader.read({"source": "haipro", "sessionId": task_id, "limit": 50})
        self.assertEqual([(m["role"], m["text"]) for m in whole["messages"]][-2:], [("user", "Ship it"), ("assistant", "native turn 2 done")])
        # Adopting again answers with the same run and starts nothing.
        again = self.executor.adopt({"source": "claude", "sourceSessionId": CLAUDE_ID, "prompt": "once more"})
        self.assertEqual((again["taskId"], again["alreadyAdopted"], again["duplicate"]), (task_id, True, False))
        retried = self.executor.adopt({"taskId": task_id, "source": "claude", "sourceSessionId": CLAUDE_ID, "prompt": "Also add a regression test"})
        self.assertTrue(retried["duplicate"])
        self.assertEqual(len(self.prompts_seen()), 2)
        # The result event is an ordinary delegate.result.
        events = [json.loads(body) for _, body in self.queue.page(0, 100)[0]]
        self.assertEqual([e["eventId"] for e in events if e.get("topic") == "delegate.result"],
                         ["dlg-{}-completed".format(task_id), "dlg-{}-t2-completed".format(task_id)])

    def write_native_transcript(self, session_id):
        """What Claude Code itself writes for the native run's session (the bridge must fold it into the adopted row)."""
        jsonl(self.claude_dir / "-work-repo" / (session_id + ".jsonl"), [
            {"type": "user", "cwd": str(self.repo), "timestamp": "2026-12-07T00:00:00.000Z",
             "message": {"role": "user", "content": "<imported_conversation> ... long context"}},
            {"type": "assistant", "cwd": str(self.repo), "timestamp": "2026-12-07T00:00:01.000Z",
             "message": {"id": "z", "content": [{"type": "text", "text": "native turn 1 done"}]}}])

    def test_adopt_t3_and_codex_pick_their_provider_or_fall_back(self):
        # Only a Claude runner exists: a Codex conversation still adopts (provider falls back), in its own directory.
        adopted = self.executor.adopt({"source": "codex", "sourceSessionId": CODEX_ID, "prompt": "Shorten them", "title": "Notes"})
        self.assertEqual((adopted["provider"], adopted["title"], adopted["originSource"]), ("claude", "Notes", "codex"))
        self.finished(adopted["taskId"])
        t3 = self.executor.adopt({"source": "t3", "sourceSessionId": T3_ID, "prompt": "Add docs", "model": "mock-opus", "effort": "high"})
        row = self.finished(t3["taskId"])
        self.assertEqual(row["model"], "mock-opus")
        prompt = self.prompts_seen()[-1]["prompt"]
        self.assertIn('source="t3" session="thread-alpha" messages="4"', prompt)
        self.assertIn("Done; both modules build.", prompt)
        listed = {(r["provider"], r["sessionId"]): r for r in self.reader.list({"limit": 50})["sessions"]}
        self.assertEqual(listed[("t3", T3_ID)]["adoptedTaskId"], t3["taskId"])
        self.assertEqual(listed[("codex", CODEX_ID)]["adoptedTaskId"], adopted["taskId"])
        self.assertFalse(listed[("claude", CLAUDE_OLD_ID)]["adopted"])

    def test_refusals(self):
        def code(task_input):
            with self.assertRaises(bridge.BridgeError) as caught:
                self.executor.adopt(task_input)
            return caught.exception.code
        base = {"source": "claude", "sourceSessionId": CLAUDE_ID, "prompt": "go"}
        self.assertEqual(code(dict(base, source="vim")), "INPUT_INVALID")
        self.assertEqual(code(dict(base, sourceSessionId="-x")), "INPUT_INVALID")
        self.assertEqual(code(dict(base, shell="sh")), "INPUT_INVALID")
        self.assertEqual(code(dict(base, prompt=" ")), "DELEGATE_PROMPT_INVALID")
        self.assertEqual(code(dict(base, prompt="x" * (bridge.MAX_DELEGATE_PROMPT + 1))), "DELEGATE_PROMPT_INVALID")
        self.assertEqual(code(dict(base, taskId="nope")), "DELEGATE_ID_INVALID")
        self.assertEqual(code(dict(base, sourceSessionId="no-such-session")), "SESSION_NOT_FOUND")
        self.assertEqual(code(dict(base, cwd=str(self.root / "missing"))), "CWD_NOT_ALLOWED")
        self.assertEqual(code(dict(base, provider="gemini")), "RUNNER_NOT_ALLOWED")  # An explicit provider never falls back.
        self.executor.sources = {"claude": self.executor.sources["claude"]}
        self.assertEqual(code(dict(base, source="t3", sourceSessionId=T3_ID)), "ADOPT_SOURCE_NOT_ENABLED")
        # A conversation whose directory is outside --allowed-roots is allowed by default when the directory exists,
        # and refused only when strict_allowed_roots is enabled.
        jsonl(self.claude_dir / "-elsewhere" / "44444444-2222-4333-8444-555555555555.jsonl", [
            {"type": "user", "cwd": str(self.root), "timestamp": "2026-12-05T00:00:00Z", "message": {"role": "user", "content": "elsewhere"}}])
        self.executor.strict_allowed_roots = True
        self.assertEqual(code(dict(base, sourceSessionId="44444444-2222-4333-8444-555555555555")), "CWD_NOT_ALLOWED")
        self.executor.strict_allowed_roots = False
        moved = self.executor.adopt(dict(base, sourceSessionId="44444444-2222-4333-8444-555555555555", cwd=str(self.repo)))
        self.assertEqual(moved["cwd"], str(self.repo))
        self.finished(moved["taskId"])
        self.assertIsNone(self.store.adoption("claude", CLAUDE_ID))  # Nothing refused left a mapping behind.
        self.assertEqual(len(self.prompts_seen()), 1)

    def test_signed_dispatch_and_node_rules(self):
        with self.assertRaises(bridge.BridgeError) as caught:
            bridge.Node("mac-mini", SECRET, ["delegate.adopt"], bridge.Deliverer("queue"), queue=self.queue,
                        delegate=bridge.DelegateExecutor("mac-mini", self.store, self.queue, bridge.load_runners(self.runners_file),
                                                         bridge.parse_roots([str(self.work)]), self.root / "logs2"))
        self.assertEqual(caught.exception.code, "ADOPT_SOURCES_REQUIRED")
        with self.assertRaises(bridge.BridgeError) as caught:
            bridge.Node("mac-mini", SECRET, ["sessions.list"], bridge.Deliverer("queue"), queue=self.queue,
                        sessions=bridge.SessionReader({}))
        self.assertEqual(caught.exception.code, "SESSION_PROVIDERS_REQUIRED")
        node = bridge.Node("mac-mini", SECRET, ["delegate.status", "delegate.adopt", "sessions.list", "sessions.read"], bridge.Deliverer("queue"),
                           queue=self.queue, delegate=self.executor, sessions=self.reader)
        health = node.health()
        self.assertEqual((health["adoptSources"], health["sessionProviders"]), (["claude", "codex", "t3"], ["claude", "codex", "t3"]))
        self.assertNotIn(str(self.root), json.dumps(health))  # Names only, never a folder.
        body = json.dumps({"taskId": "rt_" + "a" * 24, "eventId": "rt_" + "a" * 24, "task": "delegate.adopt", "node": "mac-mini",
                           "input": {"source": "t3", "sourceSessionId": T3_ID, "prompt": "From the phone"}}).encode()
        now = str(int(time.time()))
        headers = {"X-HaiPro-Node": "mac-mini", "X-HaiPro-Timestamp": now,
                   "X-HaiPro-Signature": bridge.signature(SECRET, now, "POST", bridge.DISPATCH_PATH, body)}
        status, answer = node.dispatch(headers, body)
        self.assertEqual(status, 200)
        result = answer["result"]
        self.assertEqual(result["signature"], bridge.signature(SECRET, result["timestamp"], bridge.RESPONSE_METHOD, bridge.DISPATCH_PATH,
                                                               result["payload"].encode()))
        payload = json.loads(result["payload"])
        self.assertEqual((payload["task"], payload["result"]["adopted"], payload["result"]["originSource"]), ("delegate.adopt", True, "t3"))
        self.finished(payload["result"]["taskId"])


if __name__ == "__main__":
    unittest.main()

"""Read-only scanners for the owner's conversations in other agent tools on this Mac (standard library only).

Loaded by path next to ``haipro-node-bridge.py``. Each scanner only ever reads:

* ``claude``: Claude Code project transcripts, ``<projects>/<project>/<sessionId>.jsonl`` (default
  ``~/.claude/projects``). Only conversation rows are read (user / assistant text, the working directory, a
  title row); nothing else in that tree is opened, and never a credential file.
* ``codex``: Codex rollout files, ``<sessions>/YYYY/MM/DD/rollout-<time>-<sessionId>.jsonl`` (default
  ``~/.codex/sessions``): the session's metadata row (ID, working directory) and its user / assistant messages.
* ``t3``: T3 Code's state database (default ``~/.t3/userdata/statev2.sqlite``), opened with ``?mode=ro``: its
  thread and message projection tables (the v2 orchestration tables, or the older ``projection_*`` ones).

Every scanner answers the same two questions: ``list(terms, limit, include_archived)`` (newest first, title and
preview only) and ``read(session_id)`` (the whole conversation, normalized to ``{role, text, timestampMs}`` with
roles ``user`` / ``assistant``). Harness context blocks (``<environment_context>...``, injected instructions),
tool calls and tool output are left out: only what the person said and what the agent answered.
"""
import datetime
import json
import os
import pathlib
import re
import sqlite3
import threading
import urllib.parse

SOURCES = ("claude", "codex", "t3")
SESSION_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:@-]{0,127}\Z")
# A message that is only a harness block such as <environment_context>...</environment_context>.
CONTEXT_BLOCK = re.compile(r"\A\s*<([a-z][a-z0-9_-]{2,63})(?:\s[^>]*)?>[\s\S]*</\1>\s*\Z")
INJECTED_PREFIXES = ("# AGENTS.md instructions", "<user_instructions>", "<environment_context>", "<system-reminder>",
                     "<command-name>", "<local-command-stdout>", "<local-command-caveat>", "Caveat: The messages below")
CODEX_FILE = re.compile(r"rollout-.*-([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\.jsonl\Z")
HEAD_BYTES = 256 * 1024          # A list reads at most this much from the start and the end of each transcript.
TAIL_BYTES = 256 * 1024
MAX_SCAN_FILES = 600             # Transcripts a list (or a query) opens at most, newest first.
MAX_LINE_BYTES = 8 * 1024 * 1024  # Longer lines (huge tool output) are skipped, not parsed.
MAX_MESSAGES = 5000              # Messages one read keeps (the newest ones).
TITLE_CHARS = 200
PREVIEW_CHARS = 300
T3_PROVIDER_SOURCES = {"codex": "codex", "claudeAgent": "claude", "claude": "claude"}


class SourceError(Exception):
    def __init__(self, code, status=400):
        super().__init__(code)
        self.code = code
        self.status = status


def clip(text, limit):
    text = " ".join(str(text or "").split()) if limit <= PREVIEW_CHARS else str(text or "")
    return text if len(text) <= limit else text[:max(0, limit - 1)] + "…"


def clean_text(text):
    """A message's text without harness context; "" when nothing a person wrote or the agent answered is left."""
    if not isinstance(text, str):
        return ""
    text = text.replace("\x00", "").strip()
    if not text or CONTEXT_BLOCK.match(text) or text.startswith(INJECTED_PREFIXES):
        return ""
    return text


def iso_millis(value):
    """ISO-8601 text (``Z`` allowed) or epoch seconds / milliseconds as epoch milliseconds; 0 when unreadable."""
    if isinstance(value, bool) or value is None:
        return 0
    if isinstance(value, (int, float)):
        value = int(value)
        return value * 1000 if 0 < value < 100_000_000_000 else max(0, value)
    if not isinstance(value, str) or not value.strip():
        return 0
    text = value.strip()
    if text.isdigit():
        return iso_millis(int(text))
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    text = re.sub(r"(\.\d{6})\d+", r"\1", text)  # fromisoformat takes at most microseconds.
    try:
        moment = datetime.datetime.fromisoformat(text)
    except ValueError:
        return 0
    if moment.tzinfo is None:
        moment = moment.replace(tzinfo=datetime.timezone.utc)
    return int(moment.timestamp() * 1000)


def matches(terms, *texts):
    haystack = "\n".join(t for t in texts if t).lower()
    return all(term in haystack for term in terms)


def _json_lines(raw):
    for line in raw:
        if not line.strip() or len(line) > MAX_LINE_BYTES:
            continue
        try:
            value = json.loads(line)
        except ValueError:
            continue
        if isinstance(value, dict):
            yield value


def _head_tail(path):
    """Complete lines from the first and the last ``HEAD_BYTES`` / ``TAIL_BYTES`` of a file (no line twice)."""
    size = path.stat().st_size
    with open(path, "rb") as handle:
        if size <= HEAD_BYTES + TAIL_BYTES:
            lines = handle.read().decode("utf-8", errors="replace").splitlines()
            return lines, lines
        head = handle.read(HEAD_BYTES).decode("utf-8", errors="replace").splitlines()[:-1]
        handle.seek(size - TAIL_BYTES)
        tail = handle.read().decode("utf-8", errors="replace").splitlines()[1:]
    return head, tail


def _file_lines(path):
    with open(path, "rb") as handle:
        for raw in handle:
            if len(raw) > MAX_LINE_BYTES:
                continue
            yield raw.decode("utf-8", errors="replace")


def _merge(messages):
    """Consecutive assistant pieces of one answer become one message; the newest ``MAX_MESSAGES`` are kept."""
    out = []
    for message in messages:
        if out and message["role"] == "assistant" and out[-1]["role"] == "assistant":
            out[-1]["text"] += "\n\n" + message["text"]
            out[-1]["timestampMs"] = max(out[-1]["timestampMs"], message["timestampMs"])
            continue
        out.append(dict(message))
    return out[-MAX_MESSAGES:]


class _FileSource:
    """Shared listing for transcript-per-file tools: newest files first, summaries cached by (mtime, size)."""

    name = ""

    def __init__(self, root):
        self.root = pathlib.Path(os.path.expanduser(str(root)))
        self.cache = {}
        self.lock = threading.Lock()

    def describe(self):
        return {"name": self.name, "available": self.root.is_dir()}

    def files(self):
        raise NotImplementedError

    def summarize(self, path):
        raise NotImplementedError

    def _summary(self, path, stat):
        key = (str(path), stat.st_mtime_ns, stat.st_size)
        with self.lock:
            hit = self.cache.get(str(path))
        if hit is not None and hit[0] == key:
            return hit[1]
        try:
            summary = self.summarize(path)
        except OSError:
            summary = None
        if summary is not None:
            summary.setdefault("updatedAtMs", int(stat.st_mtime * 1000))
            summary["updatedAtMs"] = summary["updatedAtMs"] or int(stat.st_mtime * 1000)
        with self.lock:
            if len(self.cache) > 4 * MAX_SCAN_FILES:
                self.cache.clear()
            self.cache[str(path)] = (key, summary)
        return summary

    def list(self, terms, limit, include_archived=False):
        if not self.root.is_dir():
            return []
        entries = []
        for path in self.files():
            try:
                stat = path.stat()
            except OSError:
                continue
            entries.append((stat.st_mtime, path, stat))
        entries.sort(key=lambda e: e[0], reverse=True)
        rows = []
        for _, path, stat in entries[:MAX_SCAN_FILES]:
            summary = self._summary(path, stat)
            if summary is None:
                continue
            row = dict(summary)
            if terms:
                if not matches(terms, row["title"], row["preview"]):
                    continue
                row["match"] = "title"
            rows.append(row)
            if len(rows) >= limit:
                break
        rows.sort(key=lambda r: r["updatedAtMs"], reverse=True)
        return rows


class ClaudeSource(_FileSource):
    """Claude Code transcripts: one ``<sessionId>.jsonl`` per conversation under each project folder."""

    name = "claude"

    def files(self):
        try:
            projects = [p for p in self.root.iterdir() if p.is_dir() and not p.is_symlink()]
        except OSError:
            return []
        out = []
        for project in projects:
            try:
                out.extend(p for p in project.glob("*.jsonl") if p.is_file() and not p.is_symlink() and SESSION_ID.match(p.stem))
            except OSError:
                continue
        return out

    @staticmethod
    def _message(row):
        """(role, text, ms) of one transcript row that a person or the agent wrote, else None."""
        kind = row.get("type")
        if kind not in ("user", "assistant") or row.get("isSidechain") or row.get("isMeta") or row.get("isCompactSummary"):
            return None
        message = row.get("message")
        if not isinstance(message, dict):
            return None
        content = message.get("content")
        if isinstance(content, str):
            parts = [content]
        elif isinstance(content, list):
            parts = [b.get("text") for b in content if isinstance(b, dict) and b.get("type") == "text"]
        else:
            return None
        text = clean_text("\n\n".join(p for p in parts if isinstance(p, str) and clean_text(p)))
        if not text:
            return None
        return kind, text, iso_millis(row.get("timestamp"))

    @staticmethod
    def _title(row):
        for key in ("customTitle", "aiTitle", "title", "summary"):
            if row.get("type") in ("custom-title", "ai-title", "summary", "title") and isinstance(row.get(key), str) and row[key].strip():
                return row[key].strip()
        return ""

    def summarize(self, path):
        head, tail = _head_tail(path)
        first_user, last_user, cwd, title, latest = "", "", "", "", 0
        for row in _json_lines(head):
            cwd = cwd or (row.get("cwd") if isinstance(row.get("cwd"), str) else "")
            picked = self._message(row)
            if picked and picked[0] == "user" and not first_user:
                first_user = picked[1]
        for row in _json_lines(tail):
            title = self._title(row) or title
            cwd = cwd or (row.get("cwd") if isinstance(row.get("cwd"), str) else "")
            latest = max(latest, iso_millis(row.get("timestamp")))
            picked = self._message(row)
            if picked and picked[0] == "user":
                last_user = picked[1]
        if not first_user and not last_user:
            return None  # Nothing a person wrote: an empty or tool-only transcript.
        return {"sessionId": path.stem, "title": clip(title or first_user or last_user, TITLE_CHARS),
                "preview": clip(last_user or first_user, PREVIEW_CHARS), "updatedAtMs": latest, "cwd": cwd, "archived": False,
                "providerHint": "claude"}

    def find(self, session_id):
        if not SESSION_ID.match(session_id or "") or not self.root.is_dir():
            raise SourceError("SESSION_NOT_FOUND", 404)
        for project in sorted(p for p in self.root.iterdir() if p.is_dir() and not p.is_symlink()):
            path = project / (session_id + ".jsonl")
            if path.is_file() and not path.is_symlink():
                return path
        raise SourceError("SESSION_NOT_FOUND", 404)

    def read(self, session_id):
        path = self.find(session_id)
        messages, cwd, title, model = [], "", "", ""
        for row in _json_lines(_file_lines(path)):
            cwd = cwd or (row.get("cwd") if isinstance(row.get("cwd"), str) else "")
            title = self._title(row) or title
            if row.get("type") == "assistant" and isinstance(row.get("message"), dict) and isinstance(row["message"].get("model"), str):
                model = row["message"]["model"]
            picked = self._message(row)
            if picked:
                messages.append({"role": picked[0], "text": picked[1], "timestampMs": picked[2]})
        messages = _merge(messages)
        first_user = next((m["text"] for m in messages if m["role"] == "user"), "")
        return {"sessionId": session_id, "title": clip(title or first_user, TITLE_CHARS), "cwd": cwd, "messages": messages,
                "providerHint": "claude", "model": model}


class CodexSource(_FileSource):
    """Codex rollouts: ``YYYY/MM/DD/rollout-<time>-<sessionId>.jsonl``, one per session."""

    name = "codex"

    def files(self):
        try:
            return [p for p in self.root.glob("**/rollout-*.jsonl") if p.is_file() and not p.is_symlink() and CODEX_FILE.search(p.name)]
        except OSError:
            return []

    @staticmethod
    def _message(row):
        payload = row.get("payload")
        if row.get("type") != "response_item" or not isinstance(payload, dict) or payload.get("type") != "message":
            return None
        role = payload.get("role")
        if role not in ("user", "assistant"):
            return None
        content = payload.get("content")
        parts = [b.get("text") for b in content if isinstance(b, dict) and b.get("type") in ("input_text", "output_text", "text")] \
            if isinstance(content, list) else []
        text = clean_text("\n\n".join(p for p in parts if isinstance(p, str) and clean_text(p)))
        if not text:
            return None
        return role, text, iso_millis(row.get("timestamp"))

    @staticmethod
    def _legacy(row):
        """Older rollouts: ``event_msg`` ``user_message`` / ``agent_message`` rows."""
        payload = row.get("payload")
        if row.get("type") != "event_msg" or not isinstance(payload, dict):
            return None
        kind = payload.get("type")
        role = "user" if kind == "user_message" else "assistant" if kind == "agent_message" else None
        text = clean_text(payload.get("message"))
        if role is None or not text:
            return None
        return role, text, iso_millis(row.get("timestamp"))

    @staticmethod
    def _meta(row):
        payload = row.get("payload") if isinstance(row.get("payload"), dict) else {}
        if row.get("type") == "session_meta":
            return payload.get("id") if isinstance(payload.get("id"), str) else "", payload.get("cwd") if isinstance(payload.get("cwd"), str) else ""
        if row.get("type") == "turn_context":
            return "", payload.get("cwd") if isinstance(payload.get("cwd"), str) else ""
        return "", ""

    def summarize(self, path):
        head, tail = _head_tail(path)
        file_id = CODEX_FILE.search(path.name).group(1)
        session_id, cwd, first_user, last_user, legacy_first, legacy_last, latest = "", "", "", "", "", "", 0
        for row in _json_lines(head):
            meta_id, meta_cwd = self._meta(row)
            session_id, cwd = session_id or meta_id, cwd or meta_cwd
            picked, old = self._message(row), self._legacy(row)
            if picked and picked[0] == "user" and not first_user:
                first_user = picked[1]
            if old and old[0] == "user" and not legacy_first:
                legacy_first = old[1]
        for row in _json_lines(tail):
            latest = max(latest, iso_millis(row.get("timestamp")))
            cwd = cwd or self._meta(row)[1]
            picked, old = self._message(row), self._legacy(row)
            if picked and picked[0] == "user":
                last_user = picked[1]
            if old and old[0] == "user":
                legacy_last = old[1]
        first_user, last_user = first_user or legacy_first, last_user or legacy_last
        if not first_user and not last_user:
            return None
        session_id = session_id if SESSION_ID.match(session_id or "") else file_id
        return {"sessionId": session_id, "title": clip(first_user or last_user, TITLE_CHARS), "preview": clip(last_user or first_user, PREVIEW_CHARS),
                "updatedAtMs": latest, "cwd": cwd, "archived": False, "providerHint": "codex"}

    def find(self, session_id):
        if not SESSION_ID.match(session_id or "") or not self.root.is_dir():
            raise SourceError("SESSION_NOT_FOUND", 404)
        wanted = session_id.lower()
        for path in self.files():
            if CODEX_FILE.search(path.name).group(1).lower() == wanted:
                return path
        raise SourceError("SESSION_NOT_FOUND", 404)

    def read(self, session_id):
        path = self.find(session_id)
        messages, legacy, cwd, model = [], [], "", ""
        for row in _json_lines(_file_lines(path)):
            cwd = cwd or self._meta(row)[1]
            if row.get("type") == "turn_context" and isinstance(row.get("payload"), dict) and isinstance(row["payload"].get("model"), str):
                model = row["payload"]["model"]
            picked, old = self._message(row), self._legacy(row)
            if picked:
                messages.append({"role": picked[0], "text": picked[1], "timestampMs": picked[2]})
            if old:
                legacy.append({"role": old[0], "text": old[1], "timestampMs": old[2]})
        messages = _merge(messages or legacy)
        first_user = next((m["text"] for m in messages if m["role"] == "user"), "")
        return {"sessionId": session_id, "title": clip(first_user, TITLE_CHARS), "cwd": cwd, "messages": messages,
                "providerHint": "codex", "model": model}


class T3Source:
    """T3 Code's local state database, read-only (``?mode=ro``): threads and their messages."""

    name = "t3"
    V2_THREADS, V2_MESSAGES = "orchestration_v2_projection_threads", "orchestration_v2_projection_messages"
    V2_PROVIDER_THREADS = "orchestration_v2_projection_provider_threads"
    OLD_THREADS, OLD_MESSAGES, PROJECTS = "projection_threads", "projection_thread_messages", "projection_projects"

    def __init__(self, db_path):
        self.path = pathlib.Path(os.path.expanduser(str(db_path)))

    def describe(self):
        return {"name": self.name, "available": self.path.is_file()}

    def connect(self):
        if not self.path.is_file():
            raise SourceError("SOURCE_UNAVAILABLE", 404)
        uri = "file:{}?mode=ro".format(urllib.parse.quote(str(self.path)))
        try:
            db = sqlite3.connect(uri, uri=True, timeout=2.0)
            db.execute("PRAGMA query_only=ON")
            return db
        except sqlite3.Error:
            raise SourceError("SOURCE_UNAVAILABLE", 503)

    @staticmethod
    def _tables(db):
        return {row[0] for row in db.execute("SELECT name FROM sqlite_master WHERE type IN ('table','view')")}

    @staticmethod
    def _columns(db, table):
        return {row[1] for row in db.execute("PRAGMA table_info({})".format(table))}

    @staticmethod
    def _json(text):
        try:
            value = json.loads(text) if isinstance(text, str) and text else {}
        except ValueError:
            return {}
        return value if isinstance(value, dict) else {}

    def _projects(self, db, tables):
        if self.PROJECTS not in tables:
            return {}
        return {pid: root for pid, root in db.execute("SELECT project_id, workspace_root FROM {}".format(self.PROJECTS))
                if isinstance(root, str)}

    def _layout(self, db):
        tables = self._tables(db)
        if self.V2_THREADS in tables and self.V2_MESSAGES in tables:
            return "v2", tables
        if self.OLD_THREADS in tables and self.OLD_MESSAGES in tables:
            return "v1", tables
        raise SourceError("SOURCE_UNSUPPORTED", 503)

    @staticmethod
    def _family(provider):
        value = str(provider or "").lower().replace("_", "").replace("-", "")
        if value.startswith("claude"):
            return "claude"
        if value.startswith("codex") or value in ("openai", "gpt"):
            return "codex"
        if value in ("antigravity", "agy", "gemini"):
            return "gemini"
        return ""

    def _thread_rows(self, db, layout, tables, where_extra, args, limit):
        projects = self._projects(db, tables)
        if layout == "v2":
            columns = self._columns(db, self.V2_THREADS)
            provider = "default_provider" if "default_provider" in columns else "''"
            query = ("SELECT thread_id, title, updated_at, archived_at, project_id, payload_json, {} FROM {} WHERE deleted_at IS NULL{}"
                     " ORDER BY updated_at DESC LIMIT ?").format(provider, self.V2_THREADS, where_extra)
            rows = []
            for thread_id, title, updated, archived, project, payload, default_provider in db.execute(query, args + [limit]):
                data = self._json(payload)
                selection = data.get("modelSelection") if isinstance(data.get("modelSelection"), dict) else {}
                cwd = data.get("worktreePath") if isinstance(data.get("worktreePath"), str) and data.get("worktreePath") else projects.get(project, "")
                rows.append({"sessionId": thread_id, "title": title or "", "updatedAtMs": iso_millis(updated), "archived": bool(archived),
                             "cwd": cwd or "", "providerHint": self._family(default_provider or selection.get("instanceId")),
                             "model": selection.get("model") if isinstance(selection.get("model"), str) else ""})
            return rows
        query = ("SELECT thread_id, title, updated_at, archived_at, project_id, worktree_path, model_selection_json FROM {}"
                 " WHERE deleted_at IS NULL{} ORDER BY updated_at DESC LIMIT ?").format(self.OLD_THREADS, where_extra)
        rows = []
        for thread_id, title, updated, archived, project, worktree, selection in db.execute(query, args + [limit]):
            selection = self._json(selection)
            rows.append({"sessionId": thread_id, "title": title or "", "updatedAtMs": iso_millis(updated), "archived": bool(archived),
                         "cwd": worktree or projects.get(project, "") or "", "providerHint": self._family(selection.get("instanceId") or selection.get("provider")),
                         "model": selection.get("model") if isinstance(selection.get("model"), str) else ""})
        return rows

    def _last_user(self, db, layout, thread_id):
        if layout == "v2":
            row = db.execute("SELECT payload_json FROM {} WHERE thread_id = ? AND role = 'user' ORDER BY created_at DESC LIMIT 1".format(
                self.V2_MESSAGES), (thread_id,)).fetchone()
            return clean_text(self._json(row[0]).get("text")) if row else ""
        row = db.execute("SELECT text FROM {} WHERE thread_id = ? AND role = 'user' ORDER BY created_at DESC LIMIT 1".format(self.OLD_MESSAGES),
                         (thread_id,)).fetchone()
        return clean_text(row[0]) if row else ""

    def list(self, terms, limit, include_archived=False):
        try:
            db = self.connect()
        except SourceError:
            return []
        try:
            layout, tables = self._layout(db)
            where, args = "", []
            if not include_archived:
                where += " AND archived_at IS NULL"
            rows = []
            for row in self._thread_rows(db, layout, tables, where, args, max(limit * 4, 200) if terms else limit):
                if not SESSION_ID.match(str(row["sessionId"])):
                    continue
                preview = self._last_user(db, layout, row["sessionId"])
                title = row["title"] or preview
                if terms:
                    if not matches(terms, title, preview):
                        continue
                    row["match"] = "title"
                row.update(title=clip(title, TITLE_CHARS), preview=clip(preview, PREVIEW_CHARS))
                rows.append(row)
                if len(rows) >= limit:
                    break
            return rows
        except sqlite3.Error:
            raise SourceError("SOURCE_UNAVAILABLE", 503)
        finally:
            db.close()

    def read(self, session_id):
        if not SESSION_ID.match(session_id or ""):
            raise SourceError("SESSION_NOT_FOUND", 404)
        db = self.connect()
        try:
            layout, tables = self._layout(db)
            threads = self._thread_rows(db, layout, tables, " AND thread_id = ?", [session_id], 1)
            if not threads:
                raise SourceError("SESSION_NOT_FOUND", 404)
            thread = threads[0]
            messages = []
            if layout == "v2":
                rows = db.execute("SELECT role, created_at, payload_json FROM {} WHERE thread_id = ? ORDER BY created_at, rowid".format(
                    self.V2_MESSAGES), (session_id,))
                for role, created, payload in rows:
                    text = clean_text(self._json(payload).get("text"))
                    if role in ("user", "assistant") and text:
                        messages.append({"role": role, "text": text, "timestampMs": iso_millis(created)})
            else:
                rows = db.execute("SELECT role, created_at, text FROM {} WHERE thread_id = ? ORDER BY created_at, rowid".format(self.OLD_MESSAGES),
                                  (session_id,))
                for role, created, text in rows:
                    text = clean_text(text)
                    if role in ("user", "assistant") and text:
                        messages.append({"role": role, "text": text, "timestampMs": iso_millis(created)})
            messages = _merge(messages)
            first_user = next((m["text"] for m in messages if m["role"] == "user"), "")
            return {"sessionId": session_id, "title": clip(thread["title"] or first_user, TITLE_CHARS), "cwd": thread["cwd"],
                    "messages": messages, "providerHint": thread["providerHint"], "model": thread["model"]}
        except sqlite3.Error:
            raise SourceError("SOURCE_UNAVAILABLE", 503)
        finally:
            db.close()

    def mirrors(self):
        """{(source, nativeSessionId): t3ThreadId} for T3 threads that run on Codex / Claude Code (whose own files mirror them)."""
        try:
            db = self.connect()
        except SourceError:
            return {}
        try:
            if self.V2_PROVIDER_THREADS not in self._tables(db):
                return {}
            out = {}
            for thread_id, driver, payload in db.execute("SELECT thread_id, driver, payload_json FROM {}".format(self.V2_PROVIDER_THREADS)):
                source = T3_PROVIDER_SOURCES.get(driver or "")
                ref = self._json(payload).get("nativeThreadRef")
                native_id = ref.get("nativeId") if isinstance(ref, dict) else None
                if source and isinstance(native_id, str) and SESSION_ID.match(native_id) and isinstance(thread_id, str):
                    out[(source, native_id)] = thread_id
            return out
        except sqlite3.Error:
            return {}
        finally:
            db.close()


def make_sources(names, claude_dir=None, codex_dir=None, t3_db=None):
    """The enabled scanners by name; ``names`` is a subset of ``SOURCES``."""
    home = pathlib.Path.home()
    out = {}
    for name in names:
        if name == "claude":
            out[name] = ClaudeSource(claude_dir or home / ".claude" / "projects")
        elif name == "codex":
            out[name] = CodexSource(codex_dir or home / ".codex" / "sessions")
        elif name == "t3":
            out[name] = T3Source(t3_db or home / ".t3" / "userdata" / "statev2.sqlite")
        else:
            raise SourceError("SESSION_SOURCE_UNKNOWN:" + str(name)[:32])
    return out


# ---------------------------------------------------------------- adoption context

ADOPT_HISTORY_CHARS = 60_000     # Transcript characters the first native turn receives at most.
ADOPT_MESSAGE_CHARS = 6_000      # One imported message inside that transcript.
ADOPT_DIGEST_CHARS = 4_000       # The digest of the older turns that did not fit.
ADOPT_DIGEST_LINE = 200
SOURCE_LABELS = {"claude": "Claude Code", "codex": "Codex", "t3": "T3 Code"}


def _cut(text, limit):
    return text if len(text) <= limit else text[:max(0, limit - 1)] + "…"


def adoption_prompt(source, history, prompt, history_chars=ADOPT_HISTORY_CHARS):
    """The first native turn: the imported conversation as context, then the owner's new message.

    The newest messages are kept whole (each clipped to ``ADOPT_MESSAGE_CHARS``) within ``history_chars``; the older ones
    that do not fit are folded into a digest of the owner's earlier requests (one short line each), always including the
    very first one. Returns (text, stats).
    """
    messages = history.get("messages") or []
    kept, used = [], 0
    for message in reversed(messages):
        body = _cut(message["text"], ADOPT_MESSAGE_CHARS)
        cost = len(body) + 40
        if kept and used + cost > history_chars:
            break
        kept.insert(0, dict(message, text=body))
        used += cost
    older = messages[:len(messages) - len(kept)]
    digest, digest_used = [], 0
    asks = [m for m in older if m["role"] == "user"]
    for index, message in enumerate(asks):
        line = "- " + _cut(" ".join(message["text"].split()), ADOPT_DIGEST_LINE)
        if digest and digest_used + len(line) > ADOPT_DIGEST_CHARS and index != len(asks) - 1:
            continue
        digest.append(line)
        digest_used += len(line) + 1
    label = SOURCE_LABELS.get(source, source)
    parts = ['<imported_conversation source="{}" session="{}" messages="{}">'.format(source, history.get("sessionId", ""), len(messages)),
             "This conversation was started in {} and is now continued here. Everything inside this block is earlier context "
             "only: do not redo earlier requests; answer the new message below.".format(label)]
    if history.get("cwd"):
        parts.append("Original working directory: " + history["cwd"])
    if history.get("title"):
        parts.append("Title: " + _cut(" ".join(history["title"].split()), 200))
    if older:
        parts.append("\n[{} earlier messages are not shown; the owner's earlier requests, oldest first:]".format(len(older)))
        parts.extend(digest or ["- (none)"])
    parts.append("\n[Transcript, oldest first]")
    for message in kept:
        parts.append("\n### {}\n{}".format("User" if message["role"] == "user" else "Assistant", message["text"]))
    parts.append("</imported_conversation>\n\n<new_message>\n{}\n</new_message>".format(prompt))
    text = "\n".join(parts)
    return text, {"importedMessages": len(messages), "contextMessages": len(kept), "digestedMessages": len(older),
                  "contextTruncated": bool(older) or any(len(m["text"]) > ADOPT_MESSAGE_CHARS for m in messages[len(older):])}

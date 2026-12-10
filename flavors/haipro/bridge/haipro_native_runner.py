"""Native streaming runner for the HaiPro node bridge (Python standard library only).

Inspired by pingdotgg/t3code, MIT License (https://github.com/pingdotgg/t3code). The protocol readings
(Claude Code ``stream-json`` with ``--resume``, Codex ``exec --json`` with ``exec resume``, ACP
``session/new`` / ``session/load`` / ``session/prompt``), the error classes, the process-tree
cancellation (process identity = pid + start time) and the managed git worktree lifecycle follow
the designs of that project; the code here is an independent Python implementation and no T3 Code
name, trademark or logo is used by this bridge.

The module has four parts, all used by ``DelegateExecutor`` in ``haipro-node-bridge.py``:

* ``StreamParser`` and its providers: one stdout line in, structured events out
  (``text_delta``, ``tool_call``, ``tool_result``, ``status``, ``error``), plus the provider's
  session ID (for the next turn's resume), the final answer and a fixed error class.
* ``TextCoalescer``: joins many tiny text deltas into a few rows so a streaming CLI does not turn
  into one SQLite write per token.
* ``terminate_tree`` / ``terminate_pid``: SIGTERM to the run's process group and to descendants that
  left it (``setsid``), a grace period, then SIGKILL; a recorded pid is only signalled while its
  start time still matches, so a reused pid is never hit.
* ``WorktreeManager``: ``git worktree add`` of a new branch under one owner-configured directory,
  and a removal that refuses anything that is not a registered linked worktree inside it.
"""
import hashlib
import json
import os
import re
import secrets
import signal
import subprocess
import threading
import time

EVENT_KINDS = ("text_delta", "tool_call", "tool_result", "status", "error", "done")
STREAMS = ("claude", "codex", "acp", "text")
PREVIEW_CHARS = 600
TEXT_EVENT_CHARS = 2000
SESSION_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:@-]{0,127}\Z")  # Lands in argv: never starts with "-".
# acpPermission "ask": a permission request waits for the phone's answer (delegate.answer) at most this long, then it is
# answered exactly as "reject" answers it today (Fusion contract FM-6B, Q6).
PERMISSIONS = ("reject", "allow", "ask")
ASK_TIMEOUT_SECONDS = 600
ASK_ID = re.compile(r"q-[0-9a-f]{16}\Z")
ASK_TEXT_CHARS = 500
ASK_LABEL_CHARS = 40


class NativeError(Exception):
    def __init__(self, code, status=400):
        super().__init__(code)
        self.code = code
        self.status = status


def _clip(text, limit):
    text = "" if text is None else str(text)
    return text if len(text) <= limit else text[: limit - 1] + "…"


def _preview(value, limit=PREVIEW_CHARS):
    if isinstance(value, str):
        return _clip(value, limit)
    try:
        return _clip(json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True), limit)
    except (TypeError, ValueError):
        return _clip(repr(value), limit)


# ---------------------------------------------------------------- error classes

# Fixed classes only: provider output can echo prompts, paths or keys, so the class, never the matched text, is
# what reaches the phone as a code (the message itself is clipped and stays a preview).
_ERROR_PATTERNS = (
    (re.compile(r"no conversation found|session .*not found|unknown session|thread .*not found|no rollout found", re.I),
     "resume_not_found"),
    (re.compile(r"\b429\b|rate.?limit|usage limit|quota|too many requests", re.I), "rate_limit"),
    (re.compile(r"\b529\b|overloaded", re.I), "overloaded"),
    (re.compile(r"authenticat|unauthori[sz]ed|invalid api key|api key|please run /login|not logged in|\b401\b|forbidden", re.I),
     "auth"),
    (re.compile(r"prompt is too long|context (?:length|window)|maximum context|too many tokens", re.I), "context_limit"),
    (re.compile(r"error_max_turns|max(?:imum)? turns", re.I), "max_turns"),
    (re.compile(r"network|ECONNRESET|ETIMEDOUT|ENOTFOUND|connection (?:refused|reset|error)|stream disconnected", re.I),
     "network"),
)


def classify_error(text, default="provider_error"):
    text = text or ""
    for pattern, code in _ERROR_PATTERNS:
        if pattern.search(text):
            return code
    return default


def valid_session_id(value):
    return isinstance(value, str) and bool(SESSION_ID.match(value))


# ---------------------------------------------------------------- stream parsers

class StreamParser:
    """One provider's stdout, one line at a time.

    ``feed(line)`` returns a list of ``(kind, data)`` events. After the stream ends the turn reads
    ``session_id``, ``final_text``, ``failed``, ``error_code`` and ``error_message``. Parsers that talk
    back to the process (ACP) put JSON messages in ``outbox`` and set ``close_stdin`` when done.
    """

    name = "text"

    def __init__(self, session_id="", permission="reject"):
        self.session_id = session_id if valid_session_id(session_id) else ""
        self.resume = bool(self.session_id)
        self.permission = permission
        self.final_text = ""
        self.failed = False
        self.error_code = ""
        self.error_message = ""
        self.outbox = []
        self.outbox_lock = threading.Lock()  # The reader thread and delegate.answer (another thread) both queue messages.
        self.close_stdin = False
        self.finished = False
        self.extra = {}

    def send(self, message):
        """Queue one JSON-RPC message for the process's stdin (any thread)."""
        with self.outbox_lock:
            self.outbox.append(message)

    def take_outbox(self):
        """The queued messages, removed (any thread); the caller writes them to stdin in this order."""
        with self.outbox_lock:
            messages, self.outbox = self.outbox, []
        return messages

    def initial_input(self, prompt):
        """Bytes for stdin at start; ``None`` keeps stdin open (the parser writes through ``outbox``)."""
        return prompt.encode("utf-8")

    def feed(self, line):
        return []

    def fail(self, code, message):
        self.failed = True
        if not self.error_code:
            self.error_code = code
            self.error_message = _clip(message, 500)
        return ("error", {"code": code, "message": _clip(message, 500)})

    def set_session(self, value):
        if valid_session_id(value):
            self.session_id = value
            return True
        return False

    @staticmethod
    def json_line(line):
        line = line.strip()
        if not line.startswith("{"):
            return None
        try:
            value = json.loads(line)
        except ValueError:
            return None
        return value if isinstance(value, dict) else None


class TextParser(StreamParser):
    """Any CLI: every output line is assistant text; the summary is the last lines."""

    name = "text"

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.lines = []

    def feed(self, line):
        text = line.rstrip("\r\n")
        if not text.strip():
            return [("text_delta", {"text": "\n"})] if self.lines else []
        self.lines = (self.lines + [text.strip()])[-3:]
        self.final_text = " / ".join(self.lines)
        return [("text_delta", {"text": text + "\n"})]


class ClaudeStreamParser(StreamParser):
    """Claude Code ``-p --output-format stream-json --verbose`` (optionally ``--include-partial-messages``).

    ``system/init`` and ``result`` carry ``session_id``; ``assistant`` messages carry text and ``tool_use``
    blocks; ``user`` messages carry ``tool_result`` blocks; ``stream_event`` carries partial text deltas
    (then the same text in the full ``assistant`` message is not repeated). ``result`` ends the turn:
    ``subtype`` other than ``success`` or ``is_error`` means it failed.
    """

    name = "claude"

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.streamed = set()
        self.current_message = None
        self.texts = []

    def feed(self, line):
        message = self.json_line(line)
        if message is None:
            return [("text_delta", {"text": line})] if line.strip() and not line.lstrip().startswith("{") else []
        kind = message.get("type")
        events = []
        if message.get("session_id"):
            self.set_session(message["session_id"])
        if kind == "system":
            if message.get("subtype") == "init":
                events.append(("status", {"phase": "init", "model": _clip(message.get("model", ""), 80),
                                          "resumed": self.resume}))
            return events
        if kind == "stream_event":
            if message.get("parent_tool_use_id"):
                return events
            event = message.get("event") or {}
            if event.get("type") == "message_start":
                self.current_message = (event.get("message") or {}).get("id")
            elif event.get("type") == "content_block_delta":
                delta = event.get("delta") or {}
                if delta.get("type") == "text_delta" and delta.get("text"):
                    if self.current_message:
                        self.streamed.add(self.current_message)
                    events.append(("text_delta", {"text": delta["text"]}))
            return events
        if kind == "assistant":
            body = message.get("message") or {}
            nested = bool(message.get("parent_tool_use_id"))
            streamed = body.get("id") in self.streamed
            for block in body.get("content") or []:
                if not isinstance(block, dict):
                    continue
                if block.get("type") == "text" and block.get("text") and not nested:
                    self.texts.append(block["text"])
                    if not streamed:
                        events.append(("text_delta", {"text": block["text"]}))
                elif block.get("type") == "tool_use":
                    data = {"id": _clip(block.get("id", ""), 128), "name": _clip(block.get("name", ""), 80),
                            "input": _preview(block.get("input", {}))}
                    if nested:
                        data["parent"] = _clip(message["parent_tool_use_id"], 128)
                    events.append(("tool_call", data))
            return events
        if kind == "user":
            content = (message.get("message") or {}).get("content")
            for block in content if isinstance(content, list) else []:
                if isinstance(block, dict) and block.get("type") == "tool_result":
                    output = block.get("content")
                    if isinstance(output, list):
                        output = "\n".join(str(part.get("text", "")) for part in output if isinstance(part, dict))
                    events.append(("tool_result", {"id": _clip(block.get("tool_use_id", ""), 128),
                                                   "isError": bool(block.get("is_error")), "output": _preview(output or "")}))
            return events
        if kind == "result":
            self.finished = True
            subtype = message.get("subtype") or ""
            text = message.get("result") if isinstance(message.get("result"), str) else ""
            for key in ("total_cost_usd", "num_turns", "duration_ms"):
                if isinstance(message.get(key), (int, float)) and not isinstance(message.get(key), bool):
                    self.extra[{"total_cost_usd": "costUsd", "num_turns": "numTurns", "duration_ms": "durationMs"}[key]] = message[key]
            if subtype != "success" or message.get("is_error"):
                errors = message.get("errors") if isinstance(message.get("errors"), list) else []
                detail = text or "\n".join(str(e) for e in errors) or subtype or "error"
                default = {"error_max_turns": "max_turns", "error_during_execution": "execution_error"}.get(subtype, "provider_error")
                events.append(self.fail(classify_error(detail + " " + subtype, default), detail))
            self.final_text = text or (self.texts[-1] if self.texts else "")
            return events
        return events


class CodexJsonParser(StreamParser):
    """Codex ``exec --json`` (and ``exec resume <id>``): JSONL thread events.

    ``thread.started`` carries ``thread_id`` (the resume handle); ``item.started`` / ``item.completed``
    carry ``agent_message``, ``command_execution``, ``file_change``, ``mcp_tool_call``, ``web_search`` and
    ``error`` items; ``turn.failed`` and top-level ``error`` fail the turn. The older ``{"msg": {...}}``
    format (``session_configured``, ``agent_message``, ``exec_command_begin/end``, ``task_complete``) is
    read too.
    """

    name = "codex"
    TOOL_ITEMS = ("command_execution", "file_change", "mcp_tool_call", "web_search")

    def feed(self, line):
        message = self.json_line(line)
        if message is None:
            return []
        if isinstance(message.get("msg"), dict):
            return self.legacy(message["msg"])
        kind = message.get("type") or ""
        if kind == "thread.started":
            self.set_session(message.get("thread_id", ""))
            return [("status", {"phase": "init", "resumed": self.resume})]
        if kind == "turn.started":
            return [("status", {"phase": "turn_started"})]
        if kind == "turn.completed":
            self.finished = True
            usage = message.get("usage")
            if isinstance(usage, dict):
                self.extra["usage"] = {k: v for k, v in usage.items() if isinstance(v, int) and not isinstance(v, bool)}
            return []
        if kind == "turn.failed":
            self.finished = True
            error = message.get("error") or {}
            detail = error.get("message", "") if isinstance(error, dict) else str(error)
            return [self.fail(classify_error(detail), detail or "turn failed")]
        if kind == "error":
            detail = str(message.get("message", "error"))
            return [self.fail(classify_error(detail), detail)]
        if kind in ("item.started", "item.updated", "item.completed"):
            return self.item(kind, message.get("item") or {})
        return []

    def item(self, kind, item):
        if not isinstance(item, dict):
            return []
        item_type, item_id = item.get("type") or item.get("item_type") or "", _clip(item.get("id", ""), 128)
        if item_type in ("agent_message", "assistant_message"):
            if kind == "item.completed" and item.get("text"):
                self.final_text = item["text"]
                return [("text_delta", {"text": item["text"] + "\n"})]
            return []
        if item_type == "error":
            detail = str(item.get("message", "error"))
            return [("error", {"code": classify_error(detail), "message": _clip(detail, 500)})]  # A warning; the turn goes on.
        if item_type not in self.TOOL_ITEMS:
            return []
        if item_type == "command_execution":
            argument = item.get("command", "")
        elif item_type == "file_change":
            argument = [{"path": c.get("path", ""), "kind": c.get("kind", "")} for c in item.get("changes") or [] if isinstance(c, dict)]
        elif item_type == "mcp_tool_call":
            argument = {"server": item.get("server", ""), "tool": item.get("tool", "")}
        else:
            argument = item.get("query", "")
        if kind == "item.started":
            return [("tool_call", {"id": item_id, "name": item_type, "input": _preview(argument)})]
        if kind == "item.completed":
            status = item.get("status", "")
            exit_code = item.get("exit_code")
            failed = status in ("failed", "declined") or (isinstance(exit_code, int) and exit_code != 0)
            data = {"id": item_id, "name": item_type, "isError": failed,
                    "output": _preview(item.get("aggregated_output", "") if item_type == "command_execution" else argument)}
            if isinstance(exit_code, int):
                data["exitCode"] = exit_code
            # A file change or search may complete without a started item: announce it once.
            return ([] if item_type == "command_execution" else [("tool_call", {"id": item_id, "name": item_type,
                                                                                  "input": _preview(argument)})]) + [("tool_result", data)]
        return []

    def legacy(self, msg):
        kind = msg.get("type") or ""
        if kind == "session_configured":
            self.set_session(msg.get("session_id", ""))
            return [("status", {"phase": "init", "resumed": self.resume})]
        if kind == "agent_message" and msg.get("message"):
            self.final_text = msg["message"]
            return [("text_delta", {"text": msg["message"] + "\n"})]
        if kind == "exec_command_begin":
            return [("tool_call", {"id": _clip(msg.get("call_id", ""), 128), "name": "command_execution",
                                   "input": _preview(msg.get("command", ""))})]
        if kind == "exec_command_end":
            code = msg.get("exit_code")
            return [("tool_result", {"id": _clip(msg.get("call_id", ""), 128), "name": "command_execution",
                                     "isError": isinstance(code, int) and code != 0,
                                     "output": _preview(msg.get("aggregated_output") or msg.get("stdout", ""))})]
        if kind == "task_complete":
            self.finished = True
            if msg.get("last_agent_message"):
                self.final_text = msg["last_agent_message"]
            return []
        if kind in ("error", "stream_error"):
            detail = str(msg.get("message", "error"))
            return [self.fail(classify_error(detail), detail)]
        return []


class AcpParser(StreamParser):
    """An Agent Client Protocol agent (for example Antigravity's ACP mode): JSON-RPC 2.0, one message per line.

    The bridge is the client: ``initialize``, then ``session/new`` (first turn) or ``session/load`` (later
    turns; the agent replays the old conversation as ``session/update`` notifications before it answers,
    and that replay is not recorded again), then one ``session/prompt``. ``agent_message_chunk`` updates are
    text, ``tool_call`` / ``tool_call_update`` are tool events. The bridge offers no file system or terminal;
    permission requests are rejected unless the runner says ``"acpPermission": "allow"``.

    With ``"acpPermission": "ask"`` a permission request is not answered at once: it becomes a pending *ask* (a
    ``status`` event with ``phase: "permission"``, ``decision: "pending"``, its ``askId``, the agent's own title and the
    options the phone may pick) and waits for :meth:`answer` (the phone's ``delegate.answer``) or :meth:`expire` (after
    ``ask_timeout`` seconds, answered exactly as ``"reject"`` answers it). The phone is only ever offered the
    once-scoped choices: ``allow_once`` and ``reject_once`` (or ``reject_always`` when the agent offers no
    ``reject_once``); a phone tap never grants an ``allow_always``. A request without an ``allow_once`` option has
    nothing to ask and is rejected at once. Exactly one of answer / expire wins for each ask.
    """

    name = "acp"
    PROTOCOL_VERSION = 1

    def __init__(self, *args, cwd="", ask_timeout=ASK_TIMEOUT_SECONDS, clock=time.monotonic, **kwargs):
        super().__init__(*args, **kwargs)
        self.cwd = cwd
        self.prompt = ""
        self.next_id = 0
        self.pending = {}
        self.state = "init"
        self.texts = []
        self.tools = set()
        self.ask_timeout = ask_timeout
        self.clock = clock
        self.asks = {}  # askId -> {"requestId", "options": {optionId: kind}, "reject", "deadline"}; guarded by asks_lock.
        self.closed = {}  # askId -> ("answered", optionId) | ("expired", "") | ("ended", ""): who won each ask.
        self.asks_lock = threading.Lock()

    def request(self, method, params):
        self.next_id += 1
        self.pending[self.next_id] = method
        self.send({"jsonrpc": "2.0", "id": self.next_id, "method": method, "params": params})

    def initial_input(self, prompt):
        self.prompt = prompt
        self.request("initialize", {"protocolVersion": self.PROTOCOL_VERSION,
                                    "clientCapabilities": {"fs": {"readTextFile": False, "writeTextFile": False}, "terminal": False}})
        return None

    def end(self):
        self.finished = True
        self.close_stdin = True
        self.state = "done"
        with self.asks_lock:
            for ask_id in self.asks:  # The turn is over: nothing is left to answer.
                self.closed[ask_id] = ("ended", "")
            self.asks.clear()

    def feed(self, line):
        message = self.json_line(line)
        if message is None or self.state == "done":
            return []
        if "method" in message and "id" in message:
            return self.agent_request(message)
        if "method" in message:
            return self.notification(message)
        if "id" in message:
            return self.response(message)
        return []

    def response(self, message):
        method = self.pending.pop(message.get("id"), None)
        if method is None:
            return []
        if isinstance(message.get("error"), dict):
            detail = "{}: {}".format(method, message["error"].get("message", "error"))
            event = self.fail(classify_error(detail, "resume_not_found" if method == "session/load" else "provider_error"), detail)
            self.end()
            return [event]
        result = message.get("result") if isinstance(message.get("result"), dict) else {}
        if method == "initialize":
            if self.resume:
                if not (result.get("agentCapabilities") or {}).get("loadSession"):
                    event = self.fail("resume_unsupported", "the agent cannot load an earlier session")
                    self.end()
                    return [event]
                self.state = "loading"
                self.request("session/load", {"sessionId": self.session_id, "cwd": self.cwd, "mcpServers": []})
            else:
                self.state = "creating"
                self.request("session/new", {"cwd": self.cwd, "mcpServers": []})
            return []
        if method in ("session/new", "session/load"):
            if method == "session/new" and not self.set_session(result.get("sessionId", "")):
                event = self.fail("provider_error", "the agent returned no usable session ID")
                self.end()
                return [event]
            self.state = "prompting"
            self.request("session/prompt", {"sessionId": self.session_id, "prompt": [{"type": "text", "text": self.prompt}]})
            return [("status", {"phase": "init", "resumed": self.resume})]
        if method == "session/prompt":
            reason = result.get("stopReason", "")
            self.extra["stopReason"] = _clip(reason, 40)
            self.final_text = "".join(self.texts).strip()
            events = []
            if reason in ("refusal", "max_tokens", "max_turn_requests"):
                events.append(self.fail({"refusal": "refused", "max_tokens": "context_limit"}.get(reason, "max_turns"),
                                        "the agent stopped: " + reason))
            elif reason == "cancelled":
                events.append(self.fail("cancelled", "the agent cancelled the turn"))
            self.end()
            return events
        return []

    def notification(self, message):
        if message.get("method") != "session/update" or self.state != "prompting":
            return []  # Before the prompt this is session/load replaying history: already recorded last turn.
        params = message.get("params") or {}
        if params.get("sessionId") not in (None, self.session_id):
            return []
        update = params.get("update") or {}
        kind = update.get("sessionUpdate")
        if kind == "agent_message_chunk":
            content = update.get("content") or {}
            if content.get("type") == "text" and content.get("text"):
                self.texts.append(content["text"])
                return [("text_delta", {"text": content["text"]})]
            return []
        if kind in ("tool_call", "tool_call_update"):
            tool_id = _clip(update.get("toolCallId", ""), 128)
            events = []
            if tool_id not in self.tools:
                self.tools.add(tool_id)
                events.append(("tool_call", {"id": tool_id, "name": _clip(update.get("title") or update.get("kind") or "tool", 80),
                                             "input": _preview(update.get("rawInput", update.get("locations", "")))}))
            status = update.get("status")
            if status in ("completed", "failed"):
                output = update.get("rawOutput")
                if output is None:
                    output = [c.get("content", {}).get("text", "") for c in update.get("content") or [] if isinstance(c, dict)]
                events.append(("tool_result", {"id": tool_id, "isError": status == "failed", "output": _preview(output)}))
            return events
        if kind == "plan":
            entries = [e.get("content", "") for e in update.get("entries") or [] if isinstance(e, dict)]
            return [("status", {"phase": "plan", "plan": _preview(entries)})]
        return []

    @staticmethod
    def _option(options, kinds):
        """The first option (in the agent's order) whose kind is one of ``kinds``, as a dict; None without one."""
        return next((o for o in options if isinstance(o, dict) and o.get("kind") in kinds
                     and isinstance(o.get("optionId"), str) and o["optionId"]), None)

    def _reply(self, request_id, option_id):
        outcome = {"outcome": "selected", "optionId": option_id} if option_id else {"outcome": "cancelled"}
        self.send({"jsonrpc": "2.0", "id": request_id, "result": {"outcome": outcome}})

    def agent_request(self, message):
        method, request_id = message.get("method"), message.get("id")
        if method == "session/request_permission":
            params = message.get("params") or {}
            options = params.get("options") or []
            options = options if isinstance(options, list) else []
            reject = self._option(options, ("reject_once",)) or self._option(options, ("reject_always",))
            allow = self._option(options, ("allow_once",))
            if self.permission == "ask" and allow is not None and self.state == "prompting":
                return [self._open_ask(request_id, params, allow, reject)]
            wanted = ("allow_once", "allow_always") if self.permission == "allow" else ("reject_once", "reject_always")
            chosen = self._option(options, wanted)
            self._reply(request_id, chosen["optionId"] if chosen else None)
            return [("status", {"phase": "permission", "decision": "allowed" if chosen and self.permission == "allow" else "rejected"})]
        # No file system, terminal or extension methods are offered to the agent.
        self.send({"jsonrpc": "2.0", "id": request_id, "error": {"code": -32601, "message": "method not supported by the bridge"}})
        return []

    def _open_ask(self, request_id, params, allow, reject):
        """Park one permission request as an ask; returns its ``status`` event (``decision: "pending"``)."""
        tool = params.get("toolCall") if isinstance(params.get("toolCall"), dict) else {}
        # The agent's own words, clipped, never rewritten (contract R11); its raw input is the detail line.
        title = tool.get("title") if isinstance(tool.get("title"), str) else ""
        title = " ".join(title.split())
        detail = _preview(tool.get("rawInput"), 300) if tool.get("rawInput") not in (None, "", {}, []) else ""
        text = _clip(title or detail or (tool.get("kind") if isinstance(tool.get("kind"), str) else "") or "permission", ASK_TEXT_CHARS)
        offered = [allow] + ([reject] if reject is not None else [])
        ask_id = "q-" + secrets.token_hex(8)
        with self.asks_lock:
            self.asks[ask_id] = {"requestId": request_id, "options": {o["optionId"]: o["kind"] for o in offered},
                                 "reject": reject["optionId"] if reject is not None else None,
                                 "deadline": self.clock() + self.ask_timeout}
        data = {"phase": "permission", "decision": "pending", "askId": ask_id, "title": text,
                "options": [{"id": _clip(o["optionId"], 64), "label": _clip(o.get("name") or o["kind"], ASK_LABEL_CHARS),
                             "kind": "allow" if o["kind"].startswith("allow") else "reject"} for o in offered],
                "timeoutMs": int(self.ask_timeout * 1000)}
        if detail and detail != text:
            data["detail"] = detail
        return ("status", data)

    def answer(self, ask_id, option_id):
        """The phone's choice for one pending ask: queues the reply and returns ``{"decision", "optionId"}``.

        None when the ask is not pending any more (answered, expired or its turn ended); NativeError
        ``ASK_OPTION_INVALID`` (the ask stays pending) for an option that was not offered.
        """
        with self.asks_lock:
            ask = self.asks.get(ask_id)
            if ask is None:
                return None
            if option_id not in ask["options"]:
                raise NativeError("ASK_OPTION_INVALID")
            del self.asks[ask_id]
            self.closed[ask_id] = ("answered", option_id)
            self._reply(ask["requestId"], option_id)
        decision = "allowed" if ask["options"][option_id].startswith("allow") else "rejected"
        return {"decision": decision, "optionId": option_id}

    def expire(self, now=None):
        """Answers every ask past its deadline as ``"reject"`` would; returns their IDs (oldest deadline first)."""
        now = self.clock() if now is None else now
        with self.asks_lock:
            due = sorted((a["deadline"], ask_id) for ask_id, a in self.asks.items() if a["deadline"] <= now)
            expired = []
            for _, ask_id in due:
                ask = self.asks.pop(ask_id)
                self.closed[ask_id] = ("expired", "")
                self._reply(ask["requestId"], ask["reject"])
                expired.append(ask_id)
        return expired

    def outcome(self, ask_id):
        """How a closed ask ended: ``(state, optionId)``; None while it is open or unknown."""
        with self.asks_lock:
            return self.closed.get(ask_id)

    def open_asks(self):
        with self.asks_lock:
            return sorted(self.asks)


PARSERS = {"claude": ClaudeStreamParser, "codex": CodexJsonParser, "acp": AcpParser, "text": TextParser}


def make_parser(stream, session_id="", permission="reject", cwd="", ask_timeout=ASK_TIMEOUT_SECONDS):
    if stream not in PARSERS:
        raise NativeError("STREAM_UNKNOWN")
    if permission not in PERMISSIONS:
        raise NativeError("PERMISSION_UNKNOWN")
    if stream == "acp":
        return AcpParser(session_id, permission, cwd=cwd, ask_timeout=ask_timeout)
    return PARSERS[stream](session_id, permission)


class TextCoalescer:
    """Joins consecutive text deltas: flushed at ``max_chars``, after ``max_age`` seconds, or before any other event."""

    def __init__(self, sink, max_chars=800, max_age=0.3, clock=time.monotonic):
        self.sink = sink
        self.max_chars = max_chars
        self.max_age = max_age
        self.clock = clock
        self.buffer = []
        self.size = 0
        self.since = None
        self.lock = threading.Lock()

    def add(self, kind, data):
        with self.lock:
            if kind == "text_delta":
                text = data.get("text", "")
                if not text:
                    return
                if self.since is None:
                    self.since = self.clock()
                self.buffer.append(text)
                self.size += len(text)
                if self.size >= self.max_chars:
                    self._flush()
                return
            self._flush()
            self.sink(kind, data)

    def tick(self):
        with self.lock:
            if self.buffer and self.clock() - self.since >= self.max_age:
                self._flush()

    def flush(self):
        with self.lock:
            self._flush()

    def _flush(self):
        if not self.buffer:
            return
        text, self.buffer, self.size, self.since = "".join(self.buffer), [], 0, None
        for start in range(0, len(text), TEXT_EVENT_CHARS):
            self.sink("text_delta", {"text": text[start:start + TEXT_EVENT_CHARS]})


# ---------------------------------------------------------------- process trees

def _ps(args):
    try:
        return subprocess.run(["ps"] + args, capture_output=True, text=True, timeout=5, env={"LC_ALL": "C", "PATH": "/bin:/usr/bin"}).stdout
    except (OSError, subprocess.SubprocessError):
        return ""


def process_identity(pid):
    """The process start time as ``ps`` prints it, or "" when the pid is gone (or a zombie)."""
    if not isinstance(pid, int) or pid <= 1:
        return ""
    out = _ps(["-o", "stat=,lstart=", "-p", str(pid)]).strip()
    if not out or out.startswith("Z"):
        return ""
    return out.split(None, 1)[1].strip() if " " in out else ""


def process_table():
    """{pid: (ppid, start time)} for every live process."""
    table = {}
    for line in _ps(["-A", "-o", "pid=,ppid=,stat=,lstart="]).splitlines():
        parts = line.split(None, 3)
        if len(parts) == 4 and parts[0].isdigit() and parts[1].isdigit() and not parts[2].startswith("Z"):
            table[int(parts[0])] = (int(parts[1]), parts[3].strip())
    return table


def descendants(root_pid, table=None):
    """Every live descendant of ``root_pid`` as {pid: start time}, also those that left its process group."""
    table = process_table() if table is None else table
    children = {}
    for pid, (ppid, _) in table.items():
        children.setdefault(ppid, []).append(pid)
    found, stack = {}, list(children.get(root_pid, []))
    while stack:
        pid = stack.pop()
        if pid in found or pid == root_pid:
            continue
        found[pid] = table[pid][1]
        stack.extend(children.get(pid, []))
    return found


def _signal_tree(pgid, extra, sig):
    try:
        os.killpg(pgid, sig)
    except (ProcessLookupError, PermissionError, OSError):
        pass
    for pid, started in list(extra.items()):
        if process_identity(pid) != started:  # Exited, or the pid now belongs to someone else.
            extra.pop(pid, None)
            continue
        try:
            os.kill(pid, sig)
        except (ProcessLookupError, PermissionError, OSError):
            extra.pop(pid, None)


def _group_alive(pgid):
    try:
        os.killpg(pgid, 0)
        return True
    except (ProcessLookupError, PermissionError, OSError):
        return False


def terminate_tree(process, grace=3.0):
    """Stop a child started with ``start_new_session=True`` and everything it spawned.

    SIGTERM to its process group and to descendants that called ``setsid`` (snapshotted before the first
    signal, because they are reparented once their parent dies), up to ``grace`` seconds for them to go,
    then SIGKILL to whatever is left. Returns the leader's exit code.
    """
    pgid = process.pid
    extra = descendants(pgid) if process.poll() is None else {}
    extra = {pid: started for pid, started in extra.items() if _pgid_of(pid) != pgid}
    _signal_tree(pgid, extra, signal.SIGTERM)
    deadline = time.monotonic() + grace
    try:
        process.wait(timeout=grace)
    except subprocess.TimeoutExpired:
        pass
    while time.monotonic() < deadline and (_group_alive(pgid) or any(process_identity(p) == s for p, s in extra.items())):
        time.sleep(0.05)
    _signal_tree(pgid, extra, signal.SIGKILL)
    try:
        return process.wait(timeout=grace)
    except subprocess.TimeoutExpired:
        return None


def terminate_pid(pid, started, grace=3.0):
    """Stop a group leader the bridge no longer holds a handle for (after a restart), only while its identity matches."""
    if not started or process_identity(pid) != started:
        return False
    extra = {p: s for p, s in descendants(pid).items() if _pgid_of(p) != pid}
    _signal_tree(pid, extra, signal.SIGTERM)
    deadline = time.monotonic() + grace
    while time.monotonic() < deadline and _group_alive(pid):
        time.sleep(0.05)
    if process_identity(pid) in ("", started):  # Never SIGKILL a group whose leader pid was reused meanwhile.
        _signal_tree(pid, extra, signal.SIGKILL)
    return True


def _pgid_of(pid):
    try:
        return os.getpgid(pid)
    except (ProcessLookupError, PermissionError, OSError):
        return None


# ---------------------------------------------------------------- git worktrees

REF_NAME = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_./@^~-]{0,199}\Z")
BRANCH_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._/-]{0,99}\Z")
# Git's stderr can echo paths and remote URLs: only these fixed classes leave the bridge.
_GIT_FAILURES = (
    (re.compile(r"already exists", re.I), "WORKTREE_PATH_OR_BRANCH_EXISTS"),
    (re.compile(r"is already (?:used by worktree at|checked out at)", re.I), "WORKTREE_BRANCH_CHECKED_OUT"),
    (re.compile(r"invalid reference|not a valid object name|unknown revision|bad revision", re.I), "WORKTREE_BASE_INVALID"),
    (re.compile(r"not a git repository", re.I), "REPO_INVALID"),
    (re.compile(r"could not lock|unable to create .*\.lock|index\.lock", re.I), "WORKTREE_LOCKED"),
)


def _git_failure(stderr, default):
    for pattern, code in _GIT_FAILURES:
        if pattern.search(stderr or ""):
            return code
    return default


def _under(path, root):
    return path != root and path.startswith(root.rstrip(os.sep) + os.sep)


class WorktreeManager:
    """Managed git worktrees for isolated delegated runs, all under one owner-configured directory.

    A run's worktree is ``<root>/<repo name>-<hash of the repo path>/<taskId>`` on a new branch (default
    ``haipro/<taskId>``) cut from a verified ``baseRef`` commit. Removal only touches a path that is inside
    ``root``, is not the repository's own checkout, is a linked worktree (its ``.git`` is a file) and is
    registered in ``git worktree list`` of that repository; branches are never deleted by a cleanup unless
    asked, and then only while they still point at the base commit (no work can be lost).
    """

    def __init__(self, root, git=None, timeout=30, add_timeout=600):
        if not isinstance(root, str) or not os.path.isabs(root):
            raise NativeError("WORKTREE_ROOT_INVALID")
        os.makedirs(root, mode=0o700, exist_ok=True)
        real = os.path.realpath(root)
        if os.path.dirname(real) == real:
            raise NativeError("WORKTREE_ROOT_INVALID")  # The filesystem root is not a managed folder.
        self.root = real
        self.git = git or _which_git()
        if not self.git:
            raise NativeError("GIT_NOT_FOUND")
        self.timeout = timeout
        self.add_timeout = add_timeout

    def run(self, repo, args, timeout=None):
        env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": os.environ.get("HOME", "/"), "LC_ALL": "C",
               "GIT_TERMINAL_PROMPT": "0", "GIT_OPTIONAL_LOCKS": "0"}
        try:
            done = subprocess.run([self.git, "-C", repo] + list(args), capture_output=True, text=True, timeout=timeout or self.timeout,
                                  stdin=subprocess.DEVNULL, env=env)
        except subprocess.TimeoutExpired:
            raise NativeError("GIT_TIMEOUT", 504)
        except OSError:
            raise NativeError("GIT_NOT_FOUND", 500)
        return done.returncode, done.stdout, done.stderr

    # -- planning (fast, synchronous)

    def plan(self, task_id, repo_path, base_ref=None, branch=None, check_allowed=None):
        if not isinstance(repo_path, str) or not os.path.isabs(repo_path) or "\x00" in repo_path or len(repo_path) > 1024:
            raise NativeError("REPO_PATH_INVALID")
        if ".." in repo_path.split(os.sep):
            raise NativeError("REPO_PATH_INVALID")  # No traversal, even one that would resolve back inside.
        repo = os.path.realpath(repo_path)
        if check_allowed is not None:
            check_allowed(repo)
        if not os.path.isdir(repo):
            raise NativeError("REPO_INVALID")
        code, out, _ = self.run(repo, ["rev-parse", "--show-toplevel"])
        if code != 0:
            raise NativeError("REPO_INVALID")
        if os.path.realpath(out.strip()) != repo:
            raise NativeError("REPO_NOT_TOPLEVEL")
        if _under(repo, self.root) or repo == self.root:
            raise NativeError("REPO_INSIDE_WORKTREE_ROOT")
        base_ref = base_ref or "HEAD"
        if not isinstance(base_ref, str) or not REF_NAME.match(base_ref) or ".." in base_ref:
            raise NativeError("WORKTREE_BASE_INVALID")
        code, out, _ = self.run(repo, ["rev-parse", "--verify", "--quiet", base_ref + "^{commit}"])
        base_sha = out.strip()
        if code != 0 or not re.match(r"[0-9a-f]{40,64}\Z", base_sha):
            raise NativeError("WORKTREE_BASE_INVALID")
        branch = branch or "haipro/" + task_id
        if (not isinstance(branch, str) or not BRANCH_NAME.match(branch) or ".." in branch or "//" in branch
                or branch.endswith((".lock", "/", ".")) or "/." in branch):
            raise NativeError("WORKTREE_BRANCH_INVALID")
        code, _, _ = self.run(repo, ["check-ref-format", "--branch", branch])
        if code != 0:
            raise NativeError("WORKTREE_BRANCH_INVALID")
        code, _, _ = self.run(repo, ["show-ref", "--verify", "--quiet", "refs/heads/" + branch])
        if code == 0:
            raise NativeError("WORKTREE_BRANCH_EXISTS", 409)  # Never take over a branch someone else made.
        name = re.sub(r"[^A-Za-z0-9._-]", "-", os.path.basename(repo))[:40] or "repo"
        path = os.path.join(self.root, "{}-{}".format(name, hashlib.sha256(repo.encode("utf-8")).hexdigest()[:10]), task_id)
        if os.path.lexists(path):
            raise NativeError("WORKTREE_PATH_EXISTS", 409)
        return {"repo": repo, "baseRef": base_ref, "baseSha": base_sha, "branch": branch, "path": path}

    # -- lifecycle (may be slow: runs in the run's background thread)

    def create(self, plan):
        parent = os.path.dirname(plan["path"])
        os.makedirs(parent, mode=0o700, exist_ok=True)
        if os.path.realpath(parent) != parent or not _under(parent, self.root):
            raise NativeError("WORKTREE_PATH_INVALID")
        code, _, err = self.run(plan["repo"], ["worktree", "add", "-b", plan["branch"], "--", plan["path"], plan["baseSha"]],
                                timeout=self.add_timeout)
        if code != 0:
            raise NativeError(_git_failure(err, "WORKTREE_ADD_FAILED"), 500)
        if not self.is_linked(plan["path"]):
            raise NativeError("WORKTREE_ADD_FAILED", 500)
        return plan["path"]

    def reattach(self, repo, path, branch):
        """Bring back a removed worktree at the same path (a provider session may be bound to that directory)."""
        if self.is_linked(path):
            return path
        self.check_path(path)
        if not BRANCH_NAME.match(branch or ""):
            raise NativeError("WORKTREE_BRANCH_INVALID")
        self.run(repo, ["worktree", "prune"])
        os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
        code, _, err = self.run(repo, ["worktree", "add", "--", path, branch], timeout=self.add_timeout)
        if code != 0 or not self.is_linked(path):
            raise NativeError(_git_failure(err, "WORKTREE_ADD_FAILED"), 500)
        return path

    def is_linked(self, path):
        return os.path.isdir(path) and os.path.isfile(os.path.join(path, ".git")) and not os.path.islink(path)

    def is_dirty(self, path):
        """Uncommitted or untracked changes, ignoring a repository's ``status.showUntrackedFiles=no``; unknown counts as dirty."""
        code, out, _ = self.run(path, ["-c", "status.showUntrackedFiles=normal", "status", "--porcelain"])
        return code != 0 or bool(out.strip())

    def check_path(self, path):
        if not isinstance(path, str) or not os.path.isabs(path) or ".." in path.split(os.sep):
            raise NativeError("WORKTREE_PATH_INVALID", 403)
        parent = os.path.realpath(os.path.dirname(path))
        real = os.path.join(parent, os.path.basename(path))
        # Only the managed shape <root>/<repo folder>/<taskId>, never a link: nothing outside it can be removed.
        if os.path.dirname(parent) != self.root or not _under(real, self.root) or os.path.islink(path):
            raise NativeError("WORKTREE_PATH_INVALID", 403)
        return real

    def registered(self, repo, path):
        code, out, _ = self.run(repo, ["worktree", "list", "--porcelain"])
        if code != 0:
            return False
        listed = [line[len("worktree "):] for line in out.splitlines() if line.startswith("worktree ")]
        return any(os.path.realpath(item) == os.path.realpath(path) for item in listed[1:])  # listed[0] is the main checkout.

    def remove(self, repo, path):
        """Remove one managed linked worktree; returns "removed" (or "gone" when it was already deleted)."""
        real = self.check_path(path)
        repo = os.path.realpath(repo)
        if real == repo or _under(repo, real):
            raise NativeError("WORKTREE_PATH_INVALID", 403)
        if not os.path.lexists(real):
            self.run(repo, ["worktree", "prune"])
            return "gone"
        if not self.is_linked(real):
            raise NativeError("WORKTREE_NOT_LINKED", 403)
        if not self.registered(repo, real):
            raise NativeError("WORKTREE_NOT_REGISTERED", 403)
        code, _, err = self.run(repo, ["-c", "status.showUntrackedFiles=normal", "worktree", "remove", "--force", "--", real],
                                timeout=self.add_timeout)
        if code != 0 or os.path.lexists(real):
            raise NativeError(_git_failure(err, "WORKTREE_REMOVE_FAILED"), 500)
        try:
            os.rmdir(os.path.dirname(real))  # The per-repository folder, only when it is now empty.
        except OSError:
            pass
        return "removed"

    def delete_branch(self, repo, branch, base_sha):
        """Delete a run's branch only while it still points at its base commit; returns True when deleted."""
        if not BRANCH_NAME.match(branch or "") or not re.match(r"[0-9a-f]{40,64}\Z", base_sha or ""):
            return False
        code, out, _ = self.run(repo, ["rev-parse", "--verify", "--quiet", "refs/heads/" + branch])
        if code != 0 or out.strip() != base_sha:
            return False
        # Compare-and-delete in one step: a commit added meanwhile keeps the branch.
        code, _, _ = self.run(repo, ["update-ref", "-d", "refs/heads/" + branch, base_sha])
        return code == 0


def _which_git():
    for candidate in (os.environ.get("HAIPRO_GIT"), "/usr/bin/git", "/opt/homebrew/bin/git", "/usr/local/bin/git"):
        if candidate and os.path.isabs(candidate) and os.access(candidate, os.X_OK):
            return candidate
    return ""


# ---------------------------------------------------------------- provider health

HEALTH_STATES = ("ready", "auth_expired", "rate_limited", "unavailable")
HEALTH_TTL_SECONDS = 15 * 60
PROBE_TTL_SECONDS = 5 * 60
PROBE_TIMEOUT_SECONDS = 8
# The error classes that say "this account cannot run anything right now", and the state each one marks. Every
# other class (a bad prompt, a lost resume, a network blip, a timeout) is about one run and leaves the provider ready.
DEGRADING_ERRORS = {"auth": "auth_expired", "rate_limit": "rate_limited"}
# Fixed reasons only: the provider's own words can echo keys, paths or prompts, so none of them is ever repeated.
HEALTH_REASONS = {
    "auth_expired": "the last run was refused as not signed in or with an expired login; sign in again on this machine",
    "rate_limited": "the last run hit a usage or rate limit",
    "unavailable": "the provider's command is not installed on this machine",
}


class ProviderHealth:
    """In-memory health of each provider family on this node (``claude``, ``codex``, ``gemini``), fed by real runs.

    A run that fails with an ``auth`` or ``rate_limit`` class marks its provider ``auth_expired`` / ``rate_limited``
    for ``ttl`` seconds (a later failure of the same kind extends the mark, a different degrading kind replaces it);
    the next run of that provider that ends cleanly clears it at once. Failures of any other class, cancels and
    timeouts change nothing. The mark expires on its own, so a provider whose login was fixed out of band is tried
    again after the TTL even without a run in between. Nothing is persisted: a bridge restart starts every provider
    ``ready``, and the first real failure marks it again.

    An optional owner-configured probe (``healthArgv`` of a runner, e.g. a CLI's ``auth status``) is run at most once per
    ``probe_ttl`` seconds, without a shell and with a short timeout; a non-zero exit classified as ``auth`` marks
    ``auth_expired`` the same way, a clean exit clears an ``auth_expired`` mark (never a rate limit, which a status
    command cannot see). Its output is classified and discarded, never stored or returned.
    """

    def __init__(self, ttl=HEALTH_TTL_SECONDS, probe_ttl=PROBE_TTL_SECONDS, clock=time.time, runner=subprocess.run):
        self.ttl = ttl
        self.probe_ttl = probe_ttl
        self.clock = clock
        self.runner = runner
        self.lock = threading.Lock()
        self.marks = {}       # provider -> {"status", "since", "until", "errorCode", "failures"}
        self.probes = {}      # provider -> {"at", "status"}
        self.successes = {}   # provider -> last clean finish (unix seconds)

    def record(self, provider, status, error_code=""):
        """One finished run: ``completed`` clears the provider's mark, a degrading error class sets it."""
        if not provider:
            return
        now = self.clock()
        with self.lock:
            if status == "completed":
                self.marks.pop(provider, None)
                self.successes[provider] = now
                return
            state = DEGRADING_ERRORS.get(error_code or "")
            if status != "failed" or state is None:
                return
            before = self.marks.get(provider)
            failures = before["failures"] + 1 if before and before["status"] == state and before["until"] > now else 1
            self.marks[provider] = {"status": state, "since": before["since"] if failures > 1 else now, "until": now + self.ttl,
                                    "errorCode": error_code, "failures": failures}

    def probe(self, provider, argv, environ=None, force=False):
        """Run the provider's status command when it is due; returns the probed status or "" without a probe."""
        if not provider or not argv:
            return ""
        now = self.clock()
        with self.lock:
            last = self.probes.get(provider)
            if last and not force and now - last["at"] < self.probe_ttl:
                return last["status"]
        try:
            done = self.runner(list(argv), stdin=subprocess.DEVNULL, capture_output=True, timeout=PROBE_TIMEOUT_SECONDS,
                               env=environ, check=False)
            code = done.returncode
            text = (done.stdout or b"")[-4000:].decode("utf-8", "replace") + "\n" + (done.stderr or b"")[-4000:].decode("utf-8", "replace")
        except (OSError, subprocess.SubprocessError):
            code, text = None, ""
        if code == 0:
            probed = "ready"
        elif code is None:
            probed = "unknown"           # Could not run it (or it hung): says nothing about the account.
        else:
            probed = "auth_expired" if classify_error(text, "") == "auth" else "unknown"
        with self.lock:
            self.probes[provider] = {"at": now, "status": probed}
            mark = self.marks.get(provider)
            if probed == "auth_expired":
                failures = mark["failures"] + 1 if mark and mark["status"] == "auth_expired" else 1
                self.marks[provider] = {"status": "auth_expired", "since": mark["since"] if failures > 1 else now, "until": now + self.ttl,
                                        "errorCode": "auth", "failures": failures}
            elif probed == "ready" and mark and mark["status"] == "auth_expired":
                self.marks.pop(provider, None)
        return probed

    def state(self, provider):
        """{"status", "reason", "until"?, "since"?, "errorCode"?} for one provider; an expired mark reads ``ready``."""
        now = self.clock()
        with self.lock:
            mark = self.marks.get(provider)
            if mark and mark["until"] <= now:
                self.marks.pop(provider, None)
                mark = None
            if not mark:
                return {"status": "ready", "reason": ""}
            return {"status": mark["status"], "reason": HEALTH_REASONS[mark["status"]], "errorCode": mark["errorCode"],
                    "since": int(mark["since"] * 1000), "until": int(mark["until"] * 1000), "failures": mark["failures"]}


def binary_ready(path):
    """Whether an absolute command path is an executable file (no PATH search, nothing run)."""
    return isinstance(path, str) and os.path.isabs(path) and os.path.isfile(path) and os.access(path, os.X_OK)


def git_available():
    return bool(_which_git())

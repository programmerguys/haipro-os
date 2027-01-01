#!/usr/bin/env python3
"""HaiPro OS reference node bridge (Python standard library only).

Runs on a machine the phone owner controls (a Mac mini, a Linux box) and lets
the phone's broker hand it small asynchronous tasks:

* ``GET  /health``               liveness and the enabled task names (no secrets).
* ``POST /v1/tasks/dispatch``    HMAC-verified task from the phone; answers 202
                                 at once and runs the task in the background.
* ``GET  /v1/tasks/<taskId>``    signed status/result read for polling.
* ``GET  /v1/events?after=<seq>&limit=<n>``
                                 signed pull of the durable event queue; the
                                 answer itself is signed (method ``RESPONSE``).
* ``POST /v1/events/emit``       signed write of one connector event (GitHub,
                                 mail, chat scripts on this machine) into the queue.

Every finished task produces a signed receipt for the phone's ``remote/ingest``
call. By default (``--deliver queue``) receipts go into the same durable queue
(SQLite, owner-only, survives restarts) that the phone pulls with
``remote/events/poll``, directly or through a Taku Connect relay. ``--deliver
adb`` and ``--deliver outbox`` keep the Phase 2 push paths.

The server listens on ``127.0.0.1`` only by default: it is meant to be the
loopback target of a ``taku-connect`` daemon (or a TLS reverse proxy).

Signature scheme, identical to ``RemoteNodeBridge.java`` on the phone::

    canonical = "v1\\n" + timestamp + "\\n" + METHOD + "\\n" + path + "\\n" + sha256hex(body)
    X-HaiPro-Signature: v1=<hex(HMAC-SHA256(secret, canonical))>
    X-HaiPro-Timestamp: <unix seconds>   (accepted within +/- 300 s)

Each ``eventId`` is accepted once (replay guard kept past the time window).

Safety boundary: only the tasks named with ``--tasks`` run: ``echo``,
``system.status``, ``notes.search`` (inside ``--notes-dir`` only),
``command.run`` (only operator-defined argv lists from ``--commands-file``; no
shell, no caller-supplied arguments, bounded time and output) and
``template.run`` (only templates explicitly enabled in the owner's local
``--templates-file``: fixed argv, working directory inside the template's
allowlist, per-template timeout and output cap; ``--max-running`` is an optional
cap on how many run at once, 0 by default: no cap). ``template.run`` is off unless both the task and a template are enabled.
``ota.report`` only records the phone's answer to an ``ota.apply`` push (see
``flavors/haipro/ota/``) as an owner-only file under ``--ota-reports-dir``.

Delegated agent work (``delegate.start``, ``delegate.status``, ``delegate.list``,
``delegate.cancel``; each one opt-in through ``--tasks``) runs on one of two
engines. With an owner-only ``--delegate-t3-file`` it starts a thread on this
Mac's T3 Server with the requested ``provider`` (claude, codex, gemini), ``model``
and ``effort`` and follows it until it ends (``backend: "t3"``, or ``"auto"``);
otherwise, or with ``backend: "cli"`` or an explicit ``runner``, it starts one of
the owner's local agent CLIs (runner command templates from the owner-only
``--delegate-runners-file``, never a shell) inside a working directory under
``--allowed-roots``. Every run is kept in ``<state-dir>/delegate.sqlite3`` and,
when it ends, one ``delegate.result`` event is queued for the phone. A T3 run's
thread activity (thinking, the agent's text, commands, file changes, tools,
subagents, errors) is mirrored read-only from the T3 Server's own state database
(``stateDb`` in the T3 file, or ``--t3-state-db``, default
``~/.t3/userdata/statev2.sqlite``) into the same per-run events a native run
records, so ``delegate.events`` streams both alike. These four
answer synchronously inside the dispatch call with a signed result (method
``RESPONSE`` over ``/v1/tasks/dispatch``) instead of a receipt.

A third engine, ``backend: "native"`` (only when asked for; ``auto`` never picks
it), runs a runner that declares a ``stream`` format (Claude Code ``stream-json``,
Codex ``exec --json``, an ACP agent such as Antigravity, or plain text) without any
T3 Server: stdout is parsed live into per-run events (``delegate.events``, also as
signed server-sent events on ``GET /v1/delegate/events``), the provider's session
ID is kept so ``delegate.send`` continues the same conversation, and
``isolation: "worktree"`` gives each run its own git worktree under
``--delegate-worktrees-root`` that is removed again when that is safe
(``delegate.cleanup`` removes it on request). See ``haipro_native_runner.py``.

Conversation lookup and control (``sessions.list``, ``sessions.read``,
``sessions.send``, ``sessions.stop``; each one opt-in through ``--tasks``) lets
the phone find, read, message and stop the owner's sessions in other tools on
this machine. It runs only the commands the owner lists in the owner-only (0600)
``--session-providers-file`` (absolute argv, no shell, fixed placeholders whose
values are validated and never start with "-"; a message goes to the send
command on stdin, never into argv), with a short timeout, and answers
synchronously with a signed result like ``delegate.*``. ``sessions.send`` and
``sessions.stop`` additionally need a ``sendArgv`` / ``stopArgv`` for that
provider: without one the provider stays read-only. ``--session-sources``
(``claude``, ``codex``, ``t3``) adds built-in read-only scanners of Claude Code
transcripts, Codex rollouts and T3 Code's state database (opened ``mode=ro``;
see ``haipro_session_sources.py``); their rows say where each conversation
lives (``originSource``) and whether it became a native run (``adopted``,
``adoptedTaskId``). ``delegate.adopt`` (opt-in on its own) continues one of
them as a new native run on this Mac: the history is imported as context of
the first turn, the original tool is never written to, and the mapping is kept
in ``delegate.sqlite3`` (``adopted_sessions``, ``session_messages``).

Screens (``screen.info``, ``screen.snapshot``, ``screen.screenshot``,
``screen.click``, ``screen.type``, ``screen.press``, ``screen.scroll``,
``screen.launch``; each one opt-in through ``--tasks``, macOS only) let the
phone's Unified Screen Hub look at and operate this Mac's main display:
``screencapture`` + ``sips`` for a downscaled JPEG that fits one signed answer,
System Events for the accessibility tree, CoreGraphics events for input and
``open`` for apps, all fixed absolute argv without a shell. They need the
Screen Recording and Accessibility permissions for the process running this
bridge, or for Taku Connect when ``TAKU_CONNECT_HOST_SOCKET`` is set. They
answer synchronously with a signed result like ``sessions.*``.

The shared secret is read from ``--secret-file`` (must be owner-only) or the
``HAIPRO_NODE_SECRET`` environment variable. It is never logged, never sent and
never written by this program.
"""
import argparse
import base64
import collections
import errno
try:
    import fcntl
except ImportError:
    fcntl = None
import hashlib
import hmac
import http.server
import importlib.util
import json
import os
import pathlib
import platform
import re
import secrets
import shlex
import shutil
import signal
import sqlite3
import stat
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid


def _load_sibling(name):
    """``<name>.py`` next to this file (loaded by path, never from the working directory); None without it."""
    path = pathlib.Path(__file__).resolve().with_name(name + ".py")
    if not path.is_file():
        return None
    spec = importlib.util.spec_from_file_location(name, str(path))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def _load_native_runner():
    return _load_sibling("haipro_native_runner")


native = _load_native_runner()
scanners = _load_sibling("haipro_session_sources")  # Read-only Claude Code / Codex / T3 conversation scanners.

VERSION = 1
SKEW_SECONDS = 300
SEEN_RETAIN_SECONDS = 2 * SKEW_SECONDS + 60
MIN_SECRET_CHARS = 32
MAX_BODY_BYTES = 65536
MAX_RESULT_CHARS = 4000
DISPATCH_PATH = "/v1/tasks/dispatch"
INGEST_PATH = "/v1/ingest"
EVENTS_PATH = "/v1/events"
EMIT_PATH = "/v1/events/emit"
RESPONSE_METHOD = "RESPONSE"
MAX_PAGE = 100
MAX_PAGE_BYTES = 48_000          # The phone reads at most 64 KiB per answer.
MAX_EVENT_BYTES = 12_000         # The phone accepts ingest bodies up to 16384 characters.
EVENTS_QUERY = re.compile(r"after=([0-9]{1,15})(?:&limit=([0-9]{1,3}))?\Z")
TEMPLATE_SCHEMA = "haipro.node-templates/1"
MAX_TEMPLATE_TIMEOUT = 3600
MAX_TEMPLATE_OUTPUT = 1_048_576
RECEIPT_OUTPUT_CHARS = 2000
OPEN_ACCESS_URI = "content://org.agentos.assistant.open-access"
NODE_ID = re.compile(r"[a-z0-9][a-z0-9_-]{0,31}\Z")
TASK_NAME = re.compile(r"[a-z][a-z0-9_.-]{0,63}\Z")
TASK_ID = re.compile(r"rt_[0-9a-f]{24}\Z")
EVENT_ID = re.compile(r"[A-Za-z0-9_.:-]{8,128}\Z")
TOPIC = re.compile(r"[a-z][a-z0-9_.-]{0,63}\Z")
BUILTIN_TASKS = ("echo", "system.status", "notes.search", "command.run", "template.run", "ota.report",
                 "delegate.start", "delegate.status", "delegate.list", "delegate.cancel", "delegate.send", "delegate.events",
                 "delegate.cleanup", "delegate.answer", "delegate.adopt", "capabilities.list", "sessions.list", "sessions.read",
                 "sessions.send", "sessions.stop",
                 "screen.info", "screen.snapshot", "screen.screenshot", "screen.click", "screen.type", "screen.press", "screen.scroll",
                 "screen.launch", "files.read")
FILES_TASKS = ("files.read",)
FILES_MAX_TEXT_BYTES = 2 * 1024 * 1024
FILES_MAX_BINARY_BYTES = 10 * 1024 * 1024
FILES_MAX_PATH = 2048
DELEGATE_TASKS = ("delegate.start", "delegate.status", "delegate.list", "delegate.cancel", "delegate.send", "delegate.events",
                  "delegate.cleanup", "delegate.answer", "capabilities.list")
ADOPT_TASKS = ("delegate.adopt",)   # Needs --session-sources as well as the native engine; opt-in on its own.
CAPABILITIES_SCHEMA = "haipro.capabilities/1"
MAX_RUNNER_MODELS = 20
DELEGATE_RUNNERS_SCHEMA = "haipro.delegate-runners/1"
DELEGATE_ID = re.compile(r"dg_[0-9a-f]{8,32}\Z")
DELEGATE_STATES = ("running", "completed", "failed", "cancelled")
DELEGATE_PLACEHOLDERS = ("{prompt}", "{model}", "{cwd}", "{title}", "{taskId}", "{effort}")
DELEGATE_PROVIDERS = ("claude", "codex", "gemini")
DELEGATE_EFFORTS = ("low", "medium", "high", "max")
DELEGATE_BACKENDS = ("t3", "cli", "auto", "native")
DELEGATE_STREAMS = ("claude", "codex", "acp", "text")   # How a native runner's stdout reads (haipro_native_runner.py).
DELEGATE_ISOLATIONS = ("shared", "worktree")
DELEGATE_EVENTS_MAX = 4000       # Recorded events per run; past it only status, error and done rows are kept.
DELEGATE_EVENTS_PAGE = 200
DELEGATE_EVENTS_WIRE = 40_000    # One delegate.events answer, before signing and escaping.
DELEGATE_EVENTS_WAIT_MS = 8000   # Long poll inside one dispatch: the phone waits 10 s for a synchronous answer.
DELEGATE_STREAM_PATH = "/v1/delegate/events"
DELEGATE_STREAM_QUERY = re.compile(r"taskId=(dg_[0-9a-f]{8,32})&after=([0-9]{1,9})\Z")
DELEGATE_STREAM_SECONDS = 600    # One server-sent-events subscription; the phone reconnects with its last seq.
DELEGATE_STREAM_PING = 15
DELEGATE_MODEL = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:/@-]{0,79}\Z")
T3_SCHEMA = "haipro.delegate-t3/1"
T3_THREAD_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}\Z")
T3_PROJECT = re.compile(r"[A-Za-z0-9/][A-Za-z0-9_.:/@ -]{0,1023}\Z")
T3_INSTANCE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}\Z")
T3_START_TIMEOUT = 30            # The start runs in the background; the phone's answer never waits for it.
T3_SUMMARY_CHARS = 1000
DELEGATE_RESULT_TOPIC = "delegate.result"
# A run that waits for its owner (Fusion FM-6B): an ACP permission request of an "ask" runner (answerable from the phone
# with delegate.answer), or a T3 thread with a pending request (answered in T3 only). Same signed channel as the result.
DELEGATE_QUESTION_TOPIC = "delegate.question"
ASK_ID = re.compile(r"q-[0-9a-f]{16}\Z")
ASK_OPTION_ID = re.compile(r"[\x21-\x7e]{1,64}\Z")
ASK_RETAIN = 500                 # Closed asks remembered for an idempotent delegate.answer (this process only).
MAX_DELEGATE_PROMPT = 16_000
MIN_DELEGATE_TIMEOUT = 30
MAX_DELEGATE_TIMEOUT = 4 * 3600
DELEGATE_TAIL_CHARS = 2000
DELEGATE_KILL_GRACE = 3.0
SESSION_TASKS = ("sessions.list", "sessions.read", "sessions.send", "sessions.stop")
SESSION_WRITE_ARGV = {"sessions.send": "sendArgv", "sessions.stop": "stopArgv"}
SESSION_MAX_TEXT = 16_000        # One message, the phone composer's own cap.
SESSION_PROVIDERS_SCHEMA = "haipro.session-providers/1"
SESSION_PROVIDER = re.compile(r"[a-z][a-z0-9_.-]{0,63}\Z")
SESSION_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:@-]{0,127}\Z")  # Never starts with "-": no option injection.
SESSION_DEFAULT_TIMEOUT = 8
SESSION_MAX_TIMEOUT = 9          # The phone waits 10 s for a synchronous answer.
SESSION_MAX_LIMIT = 50
SESSION_MAX_ROWS = 200
SESSION_MAX_QUERY = 200
SESSION_MAX_OUTPUT = 8 * 1024 * 1024
SESSION_WIRE_BYTES = 56_000      # One signed sessions.list answer as sent (and a read for a phone that names no budget).
# sessions.read: the phone names the signed answer it accepts (``maxResponseBytes``); this bridge honors up to this much.
# A phone that names none predates it and reads at most 64 KiB, so it gets SESSION_WIRE_BYTES.
SESSION_READ_WIRE_BYTES = 6 * 1024 * 1024
SESSION_NOT_FOUND_EXIT = 4       # A provider exits 4 when the session does not exist.
SESSION_SOURCES = ("claude", "codex", "t3")   # Built-in read-only scanners (haipro_session_sources.py), --session-sources.
NATIVE_ORIGIN = "haipro"         # originSource of a conversation that already is a HaiPro native run.
ADOPT_MAX_STORED = 2000          # Imported messages kept with an adopted run (the newest ones).
ADOPT_STORED_CHARS = 16_000      # One imported message as kept.
LABEL = re.compile(r"[a-z0-9][a-z0-9_.-]{0,31}\Z")
REQUEST_ID = re.compile(r"[A-Za-z0-9_.:-]{8,128}\Z")
OTA_REPORT_STATES = ("succeeded", "failed", "rolled_back", "rollback_failed", "rejected", "up_to_date", "verified")


class BridgeError(Exception):
    def __init__(self, code, status=400):
        super().__init__(code)
        self.code = code
        self.status = status


# ---------------------------------------------------------------- signatures

def signature(secret, timestamp, method, path, body):
    """The v1 signature header value for one request."""
    if isinstance(secret, str):
        secret = secret.encode("utf-8")
    canonical = "v1\n{}\n{}\n{}\n{}".format(timestamp, method.upper(), path, hashlib.sha256(body).hexdigest())
    return "v1=" + hmac.new(secret, canonical.encode("utf-8"), hashlib.sha256).hexdigest()


def verify(secret, timestamp, given, method, path, body, now=None):
    if not isinstance(timestamp, str) or not re.fullmatch(r"[0-9]{1,12}", timestamp):
        raise BridgeError("TIMESTAMP_INVALID", 401)
    now = time.time() if now is None else now
    if abs(int(now) - int(timestamp)) > SKEW_SECONDS:
        raise BridgeError("TIMESTAMP_SKEW", 401)
    expected = signature(secret, timestamp, method, path, body)
    if not hmac.compare_digest(expected.encode("utf-8"), (given or "").encode("utf-8")):
        raise BridgeError("SIGNATURE_INVALID", 401)


def load_secret(secret_file=None, environ=None):
    """Owner-only file first, then HAIPRO_NODE_SECRET; at least 32 characters."""
    environ = os.environ if environ is None else environ
    if secret_file:
        path = pathlib.Path(secret_file)
        if not path.is_file():
            raise BridgeError("SECRET_MISSING")
        mode = path.stat().st_mode
        if mode & (stat.S_IRWXG | stat.S_IRWXO):
            raise BridgeError("SECRET_PERMISSIONS")
        value = path.read_text(encoding="utf-8").strip()
    else:
        value = (environ.get("HAIPRO_NODE_SECRET") or "").strip()
    if not value:
        raise BridgeError("SECRET_MISSING")
    if len(value) < MIN_SECRET_CHARS:
        raise BridgeError("SECRET_WEAK")
    return value.encode("utf-8")


class ReplayGuard:
    """Remembers accepted event IDs past the signature window."""

    def __init__(self, clock=time.time):
        self.clock = clock
        self.seen = {}
        self.lock = threading.Lock()

    def accept(self, event_id):
        now = self.clock()
        with self.lock:
            for key in [k for k, at in self.seen.items() if now - at > SEEN_RETAIN_SECONDS]:
                del self.seen[key]
            if event_id in self.seen:
                return False
            self.seen[event_id] = now
            return True


# ---------------------------------------------------------------- tasks (read-only)

def clip(text, limit=MAX_RESULT_CHARS):
    text = text if isinstance(text, str) else str(text)
    return text if len(text) <= limit else text[:limit] + "..."


def task_echo(config, task_input):
    return {"summary": clip(str(task_input.get("text", "")), 500), "data": {"echo": clip(str(task_input.get("text", "")), 500)}}


def task_system_status(config, task_input):
    usage = shutil.disk_usage(str(config.get("notes_dir") or pathlib.Path.cwd()))
    try:
        load = [round(value, 2) for value in os.getloadavg()]
    except (AttributeError, OSError):
        load = []
    data = {"platform": platform.system(), "release": platform.release(), "python": platform.python_version(),
            "loadAverage": load, "diskFreeGb": round(usage.free / 1e9, 1)}
    return {"summary": "{} {} - load {} - {} GB free".format(data["platform"], data["release"], load, data["diskFreeGb"]), "data": data}


def task_notes_search(config, task_input):
    root = config.get("notes_dir")
    if not root:
        raise BridgeError("NOTES_DIR_NOT_CONFIGURED")
    root = pathlib.Path(root).resolve()
    query = str(task_input.get("query", "")).strip()
    if not query or len(query) > 200:
        raise BridgeError("QUERY_INVALID")
    needle = query.lower()
    matches = []
    for path in sorted(root.rglob("*")):
        if len(matches) >= 20:
            break
        try:
            resolved = path.resolve()
            resolved.relative_to(root)  # Symlinks that leave the notes directory are skipped.
        except (ValueError, OSError):
            continue
        if not resolved.is_file() or resolved.suffix.lower() not in (".md", ".txt", ".org") or resolved.stat().st_size > 2_000_000:
            continue
        relative = str(path.relative_to(root))
        try:
            lines = resolved.read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            continue
        hit = next((i for i, line in enumerate(lines) if needle in line.lower()), None)
        if needle in relative.lower() or hit is not None:
            matches.append({"file": relative, "line": (hit or 0) + 1, "excerpt": clip(lines[hit].strip(), 200) if hit is not None else ""})
    return {"summary": "{} match(es) for '{}'".format(len(matches), clip(query, 60)), "data": {"matches": matches}}


def task_command_run(config, task_input):
    commands = config.get("commands") or {}
    name = str(task_input.get("name", ""))
    argv = commands.get(name)
    if not argv:
        raise BridgeError("COMMAND_NOT_ALLOWED", 403)
    try:
        completed = subprocess.run(argv, capture_output=True, text=True, timeout=20, shell=False,
                                   cwd=str(config.get("notes_dir") or pathlib.Path.home()))
    except subprocess.TimeoutExpired:
        raise BridgeError("COMMAND_TIMEOUT")
    output = clip(completed.stdout, MAX_RESULT_CHARS)
    return {"summary": "{} exited {}".format(name, completed.returncode),
            "data": {"exitCode": completed.returncode, "stdout": output, "stderr": clip(completed.stderr, 1000)},
            "status": "completed" if completed.returncode == 0 else "failed"}


def template_plan(config, task_input):
    """Validate a template.run request against the owner's templates; returns (template, cwd)."""
    if not isinstance(task_input, dict) or set(task_input) - {"template", "cwd"}:
        raise BridgeError("INPUT_INVALID")
    template = (config.get("templates") or {}).get(str(task_input.get("template", "")))
    if template is None:
        raise BridgeError("TEMPLATE_NOT_ALLOWED", 403)
    requested = task_input.get("cwd", template["defaultCwd"])
    if not isinstance(requested, str) or not os.path.isabs(requested) or len(requested) > 1024:
        raise BridgeError("CWD_NOT_ALLOWED", 403)
    cwd = os.path.realpath(requested)  # Symlinks cannot leave the allowlist.
    if not any(cwd == root or cwd.startswith(root.rstrip(os.sep) + os.sep) for root in template["allowedCwds"]) or not os.path.isdir(cwd):
        raise BridgeError("CWD_NOT_ALLOWED", 403)
    return template, cwd


def child_environment(environ=None):
    """The executor's environment: the bridge's own, minus every HAIPRO_* variable (the shared secret)."""
    environ = os.environ if environ is None else environ
    return {key: value for key, value in environ.items() if not key.startswith("HAIPRO_")}


def task_template_run(config, task_input):
    template, cwd = template_plan(config, task_input)
    limit = template["maxOutputBytes"]
    started = time.time()
    with tempfile.TemporaryFile() as out, tempfile.TemporaryFile() as err:
        process = subprocess.Popen(template["argv"], cwd=cwd, stdin=subprocess.DEVNULL, stdout=out, stderr=err,
                                   shell=False, start_new_session=True, env=child_environment())
        timed_out = False
        try:
            code = process.wait(timeout=template["timeoutSeconds"])
        except subprocess.TimeoutExpired:
            timed_out = True
            try:
                os.killpg(process.pid, signal.SIGKILL)  # The whole process group, not only the leader.
            except (ProcessLookupError, PermissionError):
                pass
            code = process.wait()

        def tail(handle, cap):
            size = handle.seek(0, os.SEEK_END)
            handle.seek(max(0, size - cap))
            return handle.read(cap).decode("utf-8", errors="replace"), size

        stdout, stdout_bytes = tail(out, limit)
        stderr, stderr_bytes = tail(err, min(limit, 16_384))
    data = {"template": task_input.get("template"), "cwd": cwd, "exitCode": code, "timedOut": timed_out,
            "durationMs": int((time.time() - started) * 1000), "stdoutBytes": stdout_bytes, "stderrBytes": stderr_bytes,
            "truncated": stdout_bytes > limit, "stdoutTail": stdout[-RECEIPT_OUTPUT_CHARS:], "stderrTail": stderr[-500:]}
    if timed_out:
        summary = "{} timed out after {} s".format(data["template"], template["timeoutSeconds"])
    else:
        summary = "{} exited {}".format(data["template"], code)
    return {"summary": summary, "data": data, "status": "completed" if code == 0 and not timed_out else "failed",
            "output": stdout}


def task_ota_report(config, task_input):
    """The phone's answer to an ota.apply push: one owner-only JSON file per request ID (read by ota-push.py --wait)."""
    directory = config.get("ota_reports_dir")
    if not directory:
        raise BridgeError("OTA_REPORTS_DIR_NOT_CONFIGURED")
    request_id, state = str(task_input.get("requestId", "")), str(task_input.get("state", ""))
    if not REQUEST_ID.match(request_id) or state not in OTA_REPORT_STATES:
        raise BridgeError("INPUT_INVALID")
    keep = ("requestId", "state", "jobId", "gitSha", "rolledBack", "durationMs", "error", "oldBrokerSha", "newBrokerSha", "installed")
    report = {key: task_input[key] for key in keep if key in task_input}
    report["receivedAt"] = int(time.time())
    directory = pathlib.Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    os.chmod(str(directory), 0o700)
    target = directory / (request_id + ".json")
    temp = directory / ("." + request_id + ".tmp")
    fd = os.open(str(temp), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as handle:
        json.dump(report, handle, ensure_ascii=False)
    os.replace(str(temp), str(target))
    summary = "OTA {}: {}".format(request_id, state) + (" ({})".format(clip(str(report.get("error")), 120)) if report.get("error") else "")
    return {"summary": summary, "data": {"requestId": request_id, "state": state}}


TASKS = {"echo": task_echo, "system.status": task_system_status, "notes.search": task_notes_search, "command.run": task_command_run,
         "template.run": task_template_run, "ota.report": task_ota_report}


def owner_only(path, code):
    """Refuse a configuration file other users could change."""
    mode = path.stat().st_mode
    if mode & (stat.S_IWGRP | stat.S_IWOTH):
        raise BridgeError(code)


def owner_private(path, code):
    """Refuse a secret-bearing file (a token, or settings that point at one) any other user can read or change: 0600 / 0400."""
    try:
        mode = path.stat().st_mode
    except OSError:
        raise BridgeError(code)
    if mode & (stat.S_IRWXG | stat.S_IRWXO):
        raise BridgeError(code)


def load_templates(path):
    """The owner's local task templates (never in the repository). Only "enabled": true entries are returned.

    {"schema": "haipro.node-templates/1", "templates": {"repo-test": {"enabled": true,
      "argv": ["/usr/bin/make", "test"], "allowedCwds": ["/srv/src/app"], "defaultCwd": "/srv/src/app",
      "timeoutSeconds": 600, "maxOutputBytes": 65536, "description": "..."}}}
    """
    if not path:
        return {}
    path = pathlib.Path(path)
    if not path.is_file():
        raise BridgeError("TEMPLATES_MISSING")
    owner_only(path, "TEMPLATES_PERMISSIONS")
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except ValueError:
        raise BridgeError("TEMPLATES_INVALID")
    if not isinstance(data, dict) or data.get("schema") != TEMPLATE_SCHEMA or not isinstance(data.get("templates"), dict):
        raise BridgeError("TEMPLATES_INVALID")
    allowed_keys = {"enabled", "argv", "allowedCwds", "defaultCwd", "timeoutSeconds", "maxOutputBytes", "description"}
    templates = {}
    for name, raw in data["templates"].items():
        if not TASK_NAME.match(name) or not isinstance(raw, dict) or set(raw) - allowed_keys:
            raise BridgeError("TEMPLATES_INVALID:" + str(name)[:64])
        if raw.get("enabled") is not True:
            continue  # Off unless the owner says otherwise, entry by entry.
        argv = raw.get("argv")
        if not isinstance(argv, list) or not argv or not all(isinstance(a, str) for a in argv) or not os.path.isabs(argv[0]):
            raise BridgeError("TEMPLATES_INVALID:" + name)
        roots = raw.get("allowedCwds")
        if not isinstance(roots, list) or not roots or not all(isinstance(r, str) and os.path.isabs(r) and os.path.isdir(r) for r in roots):
            raise BridgeError("TEMPLATES_INVALID:" + name)
        roots = [os.path.realpath(r) for r in roots]
        if any(r == os.sep for r in roots):
            raise BridgeError("TEMPLATES_INVALID:" + name)  # The whole filesystem is not an allowlist.
        timeout = raw.get("timeoutSeconds", 300)
        output = raw.get("maxOutputBytes", 65_536)
        if not isinstance(timeout, int) or isinstance(timeout, bool) or not 1 <= timeout <= MAX_TEMPLATE_TIMEOUT:
            raise BridgeError("TEMPLATES_INVALID:" + name)
        if not isinstance(output, int) or isinstance(output, bool) or not 1024 <= output <= MAX_TEMPLATE_OUTPUT:
            raise BridgeError("TEMPLATES_INVALID:" + name)
        default = os.path.realpath(raw.get("defaultCwd", roots[0])) if isinstance(raw.get("defaultCwd", roots[0]), str) else None
        if default is None or not any(default == r or default.startswith(r + os.sep) for r in roots):
            raise BridgeError("TEMPLATES_INVALID:" + name)
        templates[name] = {"argv": list(argv), "allowedCwds": roots, "defaultCwd": default, "timeoutSeconds": timeout,
                           "maxOutputBytes": output, "description": clip(str(raw.get("description", "")), 200)}
    return templates


def load_commands(path):
    """Operator-defined commands: {"name": ["/abs/program", "arg", ...]}; no shell strings."""
    if not path:
        return {}
    data = json.loads(pathlib.Path(path).read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise BridgeError("COMMANDS_INVALID")
    commands = {}
    for name, argv in data.items():
        if not TASK_NAME.match(name) or not isinstance(argv, list) or not argv or not all(isinstance(a, str) for a in argv):
            raise BridgeError("COMMANDS_INVALID")
        if not os.path.isabs(argv[0]):
            raise BridgeError("COMMANDS_INVALID")
        commands[name] = list(argv)
    return commands


# ---------------------------------------------------------------- delegated agent work

def parse_roots(values):
    """--allowed-roots: absolute existing directories (symlinks resolved); never the filesystem root."""
    roots = []
    for value in values or []:
        for raw in str(value).split(os.pathsep):
            raw = raw.strip()
            if not raw:
                continue
            if not os.path.isabs(raw) or not os.path.isdir(raw):
                raise BridgeError("ALLOWED_ROOT_INVALID")
            root = os.path.realpath(raw)
            if root == os.sep:
                raise BridgeError("ALLOWED_ROOT_INVALID")  # The whole filesystem is not an allowlist.
            if root not in roots:
                roots.append(root)
    return roots


def parse_labels(value):
    labels = [label.strip().lower() for label in (value or "").split(",") if label.strip()]
    if len(labels) > 16 or not all(LABEL.match(label) for label in labels):
        raise BridgeError("LABELS_INVALID")
    return labels


def _placeholders_ok(parts):
    return all(token in DELEGATE_PLACEHOLDERS for part in parts for token in re.findall(r"\{[^{}]*\}", part))


def load_runners(path):
    """The owner's local agent runners (keep the file out of any repository, owner-writable only).

    {"schema": "haipro.delegate-runners/1", "runners": {"claude": {
      "argv": ["/usr/local/bin/claude", "-p", "{prompt}"], "modelArgv": ["--model", "{model}"],
      "promptVia": "argv", "defaultTimeoutSec": 1800, "maxTimeoutSec": 7200, "description": "..."}}}

    ``argv[0]`` is absolute; the only placeholders are {prompt} {model} {cwd} {title} {taskId} {effort}, each
    substituted into one argv element (no shell). ``promptVia: "stdin"`` writes the prompt to the
    runner's standard input instead. ``modelArgv`` is appended only when the phone names a model, ``effortArgv``
    only when it names an effort. ``provider`` (claude | codex | gemini; inferred from the name when absent)
    lets the phone pick a runner by provider instead of by name. Entries with ``"enabled": false`` are skipped.

    Native streaming runs (``backend: "native"``) need ``stream``: ``claude`` (``stream-json``), ``codex``
    (``exec --json``), ``acp`` (an Agent Client Protocol agent such as Antigravity; ``promptVia: "acp"``, the
    prompt goes over the protocol on stdin) or ``text``. ``resumeArgv`` is the argv of a follow-up turn
    (``delegate.send``) and must contain ``{sessionId}``; ACP agents resume with ``session/load`` instead.
    ``acpPermission`` (``reject`` by default, ``allow``, or ``ask``) answers an ACP agent's permission requests; ``ask``
    parks each request, sends the phone a signed ``delegate.question`` and waits for ``delegate.answer`` (at most
    ``haipro_native_runner.ASK_TIMEOUT_SECONDS``, then it is answered as ``reject`` would). ``ask`` needs
    ``delegate.answer`` in ``--tasks``.
    """
    if not path:
        return {}
    path = pathlib.Path(path)
    if not path.is_file():
        raise BridgeError("RUNNERS_MISSING")
    owner_only(path, "RUNNERS_PERMISSIONS")
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except ValueError:
        raise BridgeError("RUNNERS_INVALID")
    if not isinstance(data, dict) or data.get("schema") != DELEGATE_RUNNERS_SCHEMA or not isinstance(data.get("runners"), dict):
        raise BridgeError("RUNNERS_INVALID")
    allowed_keys = {"enabled", "argv", "modelArgv", "effortArgv", "provider", "promptVia", "defaultTimeoutSec", "maxTimeoutSec", "description",
                    "stream", "resumeArgv", "acpPermission", "defaultModel", "models", "healthArgv"}
    runners = {}
    for name, raw in data["runners"].items():
        bad = BridgeError("RUNNERS_INVALID:" + str(name)[:64])
        if not TASK_NAME.match(name) or not isinstance(raw, dict) or set(raw) - allowed_keys:
            raise bad
        if raw.get("enabled", True) is not True:
            continue
        argv, model_argv, effort_argv = raw.get("argv"), raw.get("modelArgv", []), raw.get("effortArgv", [])
        if not isinstance(argv, list) or not argv or not all(isinstance(a, str) for a in argv) or not os.path.isabs(argv[0]):
            raise bad
        for extra in (model_argv, effort_argv):
            if not isinstance(extra, list) or not all(isinstance(a, str) for a in extra):
                raise bad
        if "{" in argv[0] or not _placeholders_ok(argv + model_argv + effort_argv):
            raise bad
        via = raw.get("promptVia", "argv")
        has_prompt = any("{prompt}" in a for a in argv)
        if via not in ("argv", "stdin", "acp") or (via == "argv") != has_prompt or any("{prompt}" in a for a in model_argv + effort_argv):
            raise bad
        stream, resume, permission = raw.get("stream", ""), raw.get("resumeArgv", []), raw.get("acpPermission", "reject")
        if stream not in ("",) + DELEGATE_STREAMS or (via == "acp") != (stream == "acp") or permission not in ("reject", "allow", "ask"):
            raise bad
        if not isinstance(resume, list) or not all(isinstance(a, str) for a in resume):
            raise bad
        if resume:
            if stream in ("", "acp", "text") or not os.path.isabs(resume[0]) or "{" in resume[0]:
                raise bad
            if not all(token in DELEGATE_PLACEHOLDERS + ("{sessionId}",) for part in resume for token in re.findall(r"\{[^{}]*\}", part)):
                raise bad
            if not any("{sessionId}" in a for a in resume) or (via == "argv") != any("{prompt}" in a for a in resume):
                raise bad
        named = normalize_provider(name)
        provider = raw.get("provider", named if named in DELEGATE_PROVIDERS else "")
        if provider and normalize_provider(provider) not in DELEGATE_PROVIDERS:
            raise bad
        maximum = raw.get("maxTimeoutSec", 7200)
        default = raw.get("defaultTimeoutSec", min(1800, maximum) if isinstance(maximum, int) else 1800)
        for value in (default, maximum):
            if not isinstance(value, int) or isinstance(value, bool) or not MIN_DELEGATE_TIMEOUT <= value <= MAX_DELEGATE_TIMEOUT:
                raise bad
        if default > maximum:
            raise bad
        # Discovery only (capabilities.list): the model a run gets without one, the models worth offering, and an
        # optional status command (e.g. a CLI's "auth status") whose exit code says whether the account is signed in.
        default_model, models, health = raw.get("defaultModel", ""), raw.get("models", []), raw.get("healthArgv", [])
        if not isinstance(default_model, str) or (default_model and not DELEGATE_MODEL.match(default_model)):
            raise bad
        if not isinstance(models, list) or len(models) > MAX_RUNNER_MODELS \
                or not all(isinstance(m, str) and DELEGATE_MODEL.match(m) for m in models):
            raise bad
        if not isinstance(health, list) or not all(isinstance(a, str) and a and "{" not in a for a in health) \
                or (health and not os.path.isabs(health[0])):
            raise bad
        runners[name] = {"argv": list(argv), "modelArgv": list(model_argv), "effortArgv": list(effort_argv), "promptVia": via,
                         "provider": normalize_provider(provider) if provider else "", "defaultTimeoutSec": default,
                         "maxTimeoutSec": maximum, "description": clip(str(raw.get("description", "")), 200),
                         "stream": stream, "resumeArgv": list(resume), "acpPermission": permission,
                         "defaultModel": default_model, "models": list(dict.fromkeys(models)), "healthArgv": list(health)}
    return runners


def runner_argv(runner, values, resume=False):
    """The runner's argv for one run: one substitution pass per element, so a value never expands again.

    ``resume`` builds a follow-up turn from ``resumeArgv`` (``{sessionId}`` = the provider's session ID).
    """
    def expand(part):
        return re.sub(r"\{(prompt|model|cwd|title|taskId|effort|sessionId)\}", lambda m: values.get(m.group(1), ""), part)
    argv = [expand(part) for part in (runner["resumeArgv"] if resume else runner["argv"])]
    if values.get("model"):
        argv += [expand(part) for part in runner["modelArgv"]]
    if values.get("effort"):
        argv += [expand(part) for part in runner.get("effortArgv", [])]
    return argv


def normalize_provider(value):
    """The provider family a caller or a T3 Server names: claude | codex | gemini | auto, else None.

    T3 Server instance names and runner names fold in: ``claudeAgent`` -> claude, ``antigravity`` / ``agy`` -> gemini.
    """
    if not isinstance(value, str):
        return None
    key = value.strip().lower().replace("_", "").replace("-", "")
    if key in ("claude", "claudeagent", "claudecode", "anthropic"):
        return "claude"
    if key in ("codex", "openai", "gpt"):
        return "codex"
    if key in ("gemini", "antigravity", "agy", "google"):
        return "gemini"
    if key == "auto":
        return "auto"
    return None


# ---------------------------------------------------------------- T3 Server engine (delegate.* with backend t3)

def _absolute_argv(value, bad):
    if not isinstance(value, list) or not value or not all(isinstance(a, str) and a for a in value) or not os.path.isabs(value[0]) \
            or any(a.startswith("{") for a in value[:1]):
        raise bad
    return list(value)


def load_t3_config(path):
    """The owner's T3 Server settings for delegated work (owner-only file, keep it out of any repository).

    {"schema": "haipro.delegate-t3/1", "transport": "cli", "t3Argv": ["/usr/local/bin/t3"],
     "defaultProjectId": "<project id or a folder inside the project>",
     "providerMap": {"claude": "claudeAgent", "codex": "codex", "gemini": "antigravity"},
     "defaultModels": {"claude": "<model>"}, "defaultProvider": "claude", "pollSeconds": 5}

    ``transport: "cli"`` drives the stock ``t3 thread start|show --json`` commands (argv only, the prompt on stdin);
    ``interruptArgv`` (placeholder ``{threadId}``) is how cancel stops a thread. ``transport: "jsonrpc"`` posts
    JSON-RPC 2.0 (``thread.start``, ``thread.show``, ``thread.interrupt``) to ``t3Endpoint`` (loopback http or https),
    with the bearer token read from the owner-only ``t3TokenFile`` on every call and never logged.
    """
    if not path:
        return None
    path = pathlib.Path(path)
    if not path.is_file():
        raise BridgeError("T3_CONFIG_MISSING")
    owner_private(path, "T3_CONFIG_PERMISSIONS")
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except ValueError:
        raise BridgeError("T3_CONFIG_INVALID")
    return parse_t3_config(data)


def parse_t3_config(data):
    bad = BridgeError("T3_CONFIG_INVALID")
    allowed = {"schema", "transport", "t3Argv", "baseDir", "t3Endpoint", "t3TokenFile", "defaultProjectId", "providerMap",
               "defaultModels", "defaultProvider", "interruptArgv", "effortArgv", "pollSeconds", "defaultTimeoutSec",
               "maxTimeoutSec", "commandTimeoutSec", "stateDb"}
    if not isinstance(data, dict) or data.get("schema") != T3_SCHEMA or set(data) - allowed:
        raise bad
    transport = data.get("transport", "cli")
    config = {"transport": transport}
    if transport == "cli":
        config["t3Argv"] = _absolute_argv(data.get("t3Argv"), bad)
        base_dir = data.get("baseDir")
        if base_dir is not None and (not isinstance(base_dir, str) or not os.path.isabs(base_dir)):
            raise bad
        config["baseDir"] = base_dir or ""
        interrupt = data.get("interruptArgv")
        if interrupt is not None:
            interrupt = _absolute_argv(interrupt, bad)
            if not all(token == "{threadId}" for part in interrupt for token in re.findall(r"\{[^{}]*\}", part)):
                raise bad
        config["interruptArgv"] = interrupt or []
    elif transport == "jsonrpc":
        endpoint = data.get("t3Endpoint")
        match = re.match(r"(https?)://(\[[0-9a-fA-F:.]+\]|[A-Za-z0-9.-]+)(?::[0-9]{1,5})?(/[^\s]*)?\Z", endpoint or "") \
            if isinstance(endpoint, str) else None
        if not match:
            raise bad
        host = match.group(2).strip("[]").lower()
        if match.group(1) == "http" and host not in ("127.0.0.1", "localhost", "::1"):
            raise BridgeError("T3_ENDPOINT_NOT_LOOPBACK")  # A token never crosses the network in clear text.
        config["t3Endpoint"] = endpoint
        token_file = data.get("t3TokenFile")
        if token_file is not None:
            if not isinstance(token_file, str) or not os.path.isabs(token_file):
                raise bad
            owner_private(pathlib.Path(token_file), "T3_TOKEN_PERMISSIONS")
        config["t3TokenFile"] = token_file or ""
    else:
        raise bad
    effort_argv = data.get("effortArgv", [])
    if not isinstance(effort_argv, list) or not all(isinstance(a, str) for a in effort_argv) \
            or not all(token == "{effort}" for part in effort_argv for token in re.findall(r"\{[^{}]*\}", part)):
        raise bad
    config["effortArgv"] = list(effort_argv)
    project = data.get("defaultProjectId", "")
    if not isinstance(project, str) or (project and (not T3_PROJECT.match(project) or project.startswith("-"))):
        raise bad
    config["defaultProjectId"] = project
    mapping = data.get("providerMap", {"claude": "claudeAgent", "codex": "codex", "gemini": "antigravity"})
    if not isinstance(mapping, dict) or not mapping:
        raise bad
    config["providerMap"] = {}
    for provider, instance in mapping.items():
        family = normalize_provider(provider)
        if family not in DELEGATE_PROVIDERS or not isinstance(instance, str) or not T3_INSTANCE.match(instance):
            raise bad
        config["providerMap"][family] = instance
    models = data.get("defaultModels", {})
    if not isinstance(models, dict):
        raise bad
    config["defaultModels"] = {}
    for provider, model in models.items():
        family = normalize_provider(provider)
        if family not in DELEGATE_PROVIDERS or not isinstance(model, str) or not DELEGATE_MODEL.match(model):
            raise bad
        config["defaultModels"][family] = model
    default_provider = data.get("defaultProvider", "")
    if default_provider and normalize_provider(default_provider) not in config["providerMap"]:
        raise bad
    config["defaultProvider"] = normalize_provider(default_provider) if default_provider else ""
    poll = data.get("pollSeconds", 5)
    if isinstance(poll, bool) or not isinstance(poll, (int, float)) or not 1 <= poll <= 60:
        raise bad
    config["pollSeconds"] = float(poll)
    maximum = data.get("maxTimeoutSec", MAX_DELEGATE_TIMEOUT)
    default = data.get("defaultTimeoutSec", min(3600, maximum) if isinstance(maximum, int) else 3600)
    for value in (default, maximum):
        if not isinstance(value, int) or isinstance(value, bool) or not MIN_DELEGATE_TIMEOUT <= value <= MAX_DELEGATE_TIMEOUT:
            raise bad
    if default > maximum:
        raise bad
    config["defaultTimeoutSec"], config["maxTimeoutSec"] = default, maximum
    command = data.get("commandTimeoutSec", 20)
    if not isinstance(command, int) or isinstance(command, bool) or not 2 <= command <= 120:
        raise bad
    config["commandTimeoutSec"] = command
    state_db = data.get("stateDb", "")
    if not isinstance(state_db, str) or (state_db and not os.path.isabs(state_db)):
        raise bad
    config["stateDb"] = state_db
    return config


def t3_state_db_path(config):
    """Where this Mac's T3 Server keeps its thread activity: ``stateDb``, else ``<baseDir or ~/.t3>/userdata/statev2.sqlite``."""
    if not config:
        return ""
    if config.get("stateDb"):
        return config["stateDb"]
    base = config.get("baseDir") or os.path.join(os.path.expanduser("~"), ".t3")
    return os.path.join(base, "userdata", "statev2.sqlite")


T3_ITEMS_SQL = ("SELECT turn_item_id, run_id, ordinal, type, status, updated_at, payload_json FROM orchestration_v2_projection_turn_items"
                " WHERE thread_id = ? AND parent_item_id IS NULL AND (updated_at >= ? OR status IN ('pending', 'running', 'waiting'))"
                " ORDER BY ordinal, turn_item_id LIMIT ?")
T3_ITEMS_PAGE = 400
T3_TEXT_CHUNK = 8000             # One mirrored text event; the phone clips each event's text at the same size.
T3_OUTPUT_CHARS = 4000
T3_CLOSED = ("completed", "failed", "cancelled", "canceled", "interrupted", "declined", "expired")
T3_TOOL_TYPES = ("command_execution", "dynamic_tool", "file_change", "file_search", "web_search", "subagent")
T3_DONE_ITEM = "__done__"


def t3_turn_of(run_id):
    """The turn a T3 run is: its ``:ordinal:<n>`` suffix (1 when absent)."""
    match = re.search(r":ordinal:(\d+)\Z", run_id or "")
    return max(1, int(match.group(1))) if match else 1


def read_t3_items(path, thread_id, since, limit=T3_ITEMS_PAGE):
    """A T3 thread's top-level activity items changed since ``since`` (or still open), oldest first; read-only.

    Returns None when the state database is missing or cannot be read (another machine's T3 Server, a schema change):
    the caller then falls back to the thread's messages. Nothing is ever written to T3's database.
    """
    if not path or not os.path.isfile(path):
        return None
    try:
        db = sqlite3.connect(pathlib.Path(path).as_uri() + "?mode=ro", uri=True, timeout=2, check_same_thread=False)
        try:
            rows = db.execute(T3_ITEMS_SQL, (thread_id, since or "", limit)).fetchall()
        finally:
            db.close()
    except sqlite3.Error as error:
        sys.stderr.write("t3 activity unreadable: {}\n".format(type(error).__name__))
        return None
    items = []
    for item_id, run_id, ordinal, kind, status, updated_at, payload in rows:
        try:
            body = json.loads(payload)
        except ValueError:
            body = {}
        items.append({"id": item_id, "turn": t3_turn_of(run_id), "ordinal": ordinal, "type": kind, "status": str(status or ""),
                      "updatedAt": str(updated_at or ""), "payload": body if isinstance(body, dict) else {}})
    return items


def _t3_text(value, limit):
    return clip(value, limit) if isinstance(value, str) else ""


def _t3_tool(kind, payload):
    """(name, input, output) of one T3 tool-like item, in the shape the phone reads native ``tool_call`` events in."""
    title = _t3_text(payload.get("title"), 200)
    if kind == "command_execution":
        return "Bash", {"command": _t3_text(payload.get("input"), 2000) or title}, _t3_text(payload.get("output"), T3_OUTPUT_CHARS)
    if kind == "file_change":
        return "Edit", {"file_path": _t3_text(payload.get("fileName"), 500) or title}, ""
    if kind == "file_search":
        results = payload.get("results") if isinstance(payload.get("results"), list) else []
        names = [r.get("fileName") for r in results if isinstance(r, dict) and isinstance(r.get("fileName"), str)]
        return "Grep", {"pattern": _t3_text(payload.get("pattern"), 500) or title}, clip("\n".join(names), T3_OUTPUT_CHARS)
    if kind == "web_search":
        patterns = payload.get("patterns") if isinstance(payload.get("patterns"), list) else []
        query = " | ".join(p for p in patterns if isinstance(p, str)) or _t3_text(payload.get("query"), 500) or title
        return "WebSearch", {"query": clip(query, 500)}, ""
    if kind == "subagent":
        return "Agent", {"description": title or "subagent", "prompt": _t3_text(payload.get("prompt"), 500)}, \
            _t3_text(payload.get("result"), T3_OUTPUT_CHARS) or _t3_text(payload.get("progress"), 500)
    # dynamic_tool: an MCP or provider tool, its input as given (clipped when large).
    name = _t3_text(payload.get("toolName"), 80) or title or "tool"
    raw = payload.get("input")
    encoded = json.dumps(raw, ensure_ascii=False) if raw is not None else ""
    tool_input = raw if isinstance(raw, dict) and len(encoded) <= 2000 else clip(encoded, 2000)
    output = payload.get("output")
    if isinstance(output, dict):
        output = output.get("content") if isinstance(output.get("content"), str) else json.dumps(output, ensure_ascii=False)
    return name, tool_input, _t3_text(output, T3_OUTPUT_CHARS)


def t3_item_events(item, state):
    """The ``delegate_events`` one T3 activity item adds since it was last mirrored, and its new mirror state.

    ``state`` is ``{"phase": "" | "open" | "called" | "closed", "text": <chars already sent>}``. Text items (thinking,
    the agent's message) send only the text added since; a tool sends ``tool_call`` when first seen and ``tool_result``
    once it ends; the first user message is the prompt; an error item is sent once. Everything else is not mirrored.
    """
    kind, status, payload, item_id = item["type"], item["status"], item["payload"], clip(item["id"], 200)
    phase, sent = state.get("phase", ""), int(state.get("text", 0) or 0)
    closed = status in T3_CLOSED
    out = []
    if kind in ("reasoning", "assistant_message"):
        text = payload.get("text") if isinstance(payload.get("text"), str) else ""
        if len(text) > sent:
            out.append(("reasoning" if kind == "reasoning" else "text_delta", {"text": text[sent:sent + T3_TEXT_CHUNK], "itemId": item_id}))
            sent = len(text)
        phase = "closed" if closed else "open"
    elif kind == "user_message":
        if not phase:
            text = _t3_text(payload.get("text"), T3_TEXT_CHUNK).strip()
            if text:
                out.append(("user_message", {"text": text, "itemId": item_id}))
            phase = "closed"
    elif kind in T3_TOOL_TYPES:
        name, tool_input, output = _t3_tool(kind, payload)
        if not phase:
            out.append(("tool_call", {"id": item_id, "name": name, "input": tool_input}))
            phase = "called"
        if closed and phase != "closed":
            out.append(("tool_result", {"id": item_id, "output": output, "isError": status == "failed"}))
            phase = "closed"
    elif kind == "error":
        if not phase:
            failure = payload.get("failure") if isinstance(payload.get("failure"), dict) else {}
            out.append(("error", {"code": _t3_text(failure.get("class"), 60) or "error",
                                  "message": _t3_text(failure.get("message"), 1000) or _t3_text(payload.get("title"), 1000)}))
            phase = "closed"
    return out, {"phase": phase, "text": sent}


def t3_message_events(answer, seen):
    """Fallback without T3's state database: each new assistant message of a ``thread show`` answer as (key, turn, event)."""
    messages = answer.get("messages") if isinstance(answer, dict) and isinstance(answer.get("messages"), list) else []
    out = []
    for message in messages:
        if not isinstance(message, dict) or message.get("role") != "assistant" or not isinstance(message.get("text"), str):
            continue
        text = message["text"].strip()
        run_id = message.get("runId") if isinstance(message.get("runId"), str) else ""
        if not text:
            continue
        key = "msg:" + hashlib.sha256((run_id + "\n" + text).encode("utf-8")).hexdigest()[:24]
        if key in seen:
            continue
        seen.add(key)
        out.append((key, t3_turn_of(run_id), ("text_delta", {"text": clip(text, T3_TEXT_CHUNK), "itemId": key})))
    return out


def _thread_id_of(value):
    """A T3 thread id out of a start answer: {"threadId"}, {"thread": {"threadId"}}, {"id"} or a bare id line."""
    if isinstance(value, dict):
        for candidate in (value.get("threadId"), (value.get("thread") or {}).get("threadId") if isinstance(value.get("thread"), dict) else None,
                          value.get("id")):
            if isinstance(candidate, str) and T3_THREAD_ID.match(candidate):
                return candidate
        return None
    if isinstance(value, str):
        for line in value.strip().splitlines():
            line = line.strip()
            if T3_THREAD_ID.match(line):
                return line
    return None


def t3_progress(answer, seen_running=False):
    """One T3 thread read as (state, summary): state is queued | running | completed | failed | cancelled.

    ``answer`` is a ``thread show`` result: {"thread": {"status", "pendingRequestCount", ...}, "messages": [...]}
    (or the thread itself). The summary is the newest assistant message (untrusted, clipped).
    """
    if not isinstance(answer, dict):
        return "running", ""
    thread = answer.get("thread") if isinstance(answer.get("thread"), dict) else answer
    status = str(thread.get("status") or "").strip().lower().replace("-", "_")
    summary = ""
    messages = answer.get("messages") if isinstance(answer.get("messages"), list) else []
    for message in reversed(messages):
        if isinstance(message, dict) and message.get("role") == "assistant" and isinstance(message.get("text"), str) and message["text"].strip():
            summary = clip(message["text"].strip(), T3_SUMMARY_CHARS)
            break
    if status in ("completed", "done", "succeeded", "success", "finished"):
        return "completed", summary
    if status in ("failed", "error", "errored"):
        return "failed", summary or "T3 thread failed"
    if status in ("interrupted", "stopped", "cancelled", "canceled", "aborted"):
        return "cancelled", summary
    if status in ("queued", "pending", "starting", "created", "new"):
        return "queued", summary
    if status == "idle":
        return ("completed" if seen_running or summary else "queued"), summary
    if isinstance(thread.get("pendingRequestCount"), int) and thread["pendingRequestCount"] > 0 or status in ("waiting", "needs_input", "blocked"):
        return "running", summary or "waiting for an answer in T3"
    return "running", summary


def t3_waiting(answer):
    """True when a ``thread show`` answer says the thread waits for its owner (a pending request in T3)."""
    if not isinstance(answer, dict):
        return False
    thread = answer.get("thread") if isinstance(answer.get("thread"), dict) else answer
    status = str(thread.get("status") or "").strip().lower().replace("-", "_")
    count = thread.get("pendingRequestCount")
    return (isinstance(count, int) and not isinstance(count, bool) and count > 0) or status in ("waiting", "needs_input", "blocked")


class T3CliClient:
    """The stock ``t3`` command: ``thread start`` (prompt on stdin), ``thread show --json``; no shell, fixed argv."""

    def __init__(self, config, runner=subprocess.run):
        self.config = config
        self.runner = runner

    def _base(self):
        return ["--base-dir", self.config["baseDir"]] if self.config.get("baseDir") else []

    def _run(self, argv, stdin_text=None, timeout=None):
        try:
            completed = self.runner(argv, input=(stdin_text or "").encode("utf-8"), capture_output=True, shell=False, check=False,
                                    timeout=timeout or self.config["commandTimeoutSec"], env=child_environment())
        except subprocess.TimeoutExpired:
            raise BridgeError("T3_TIMEOUT", 504)
        except OSError:
            raise BridgeError("T3_UNAVAILABLE", 503)
        out = completed.stdout.decode("utf-8", errors="replace") if isinstance(completed.stdout, bytes) else str(completed.stdout or "")
        if completed.returncode != 0:
            err = completed.stderr.decode("utf-8", errors="replace") if isinstance(completed.stderr, bytes) else str(completed.stderr or "")
            raise BridgeError("T3_COMMAND_FAILED:" + clip(" ".join((err or out).split()), 160), 502)
        return out

    def start(self, project, prompt, title, instance, model, effort):
        argv = list(self.config["t3Argv"]) + ["thread", "start"] + self._base() + ["--json", "--title", title]
        if instance:
            argv += ["--provider", instance, "--model", model]
        if effort:
            argv += [part.replace("{effort}", effort) for part in self.config.get("effortArgv", [])]
        argv += [project, "-"]
        out = self._run(argv, prompt, timeout=max(self.config["commandTimeoutSec"], T3_START_TIMEOUT))
        try:
            parsed = json.loads(out)
        except ValueError:
            parsed = out
        thread_id = _thread_id_of(parsed)
        if not thread_id:
            raise BridgeError("T3_START_ANSWER_INVALID", 502)
        return {"threadId": thread_id, "answer": parsed if isinstance(parsed, dict) else {}}

    def show(self, thread_id):
        out = self._run(list(self.config["t3Argv"]) + ["thread", "show"] + self._base() + ["--json", "--messages", "3", thread_id])
        try:
            return json.loads(out)
        except ValueError:
            raise BridgeError("T3_SHOW_ANSWER_INVALID", 502)

    def interrupt(self, thread_id):
        if not self.config.get("interruptArgv"):
            return False
        self._run([part.replace("{threadId}", thread_id) for part in self.config["interruptArgv"]])
        return True


class T3JsonRpcClient:
    """JSON-RPC 2.0 over HTTP(S): ``thread.start``, ``thread.show``, ``thread.interrupt``; bearer token from an owner-only file."""

    def __init__(self, config, opener=urllib.request.urlopen):
        self.config = config
        self.opener = opener
        self.ids = 0
        self.lock = threading.Lock()

    def call(self, method, params, timeout=None):
        with self.lock:
            self.ids += 1
            request_id = self.ids
        headers = {"Content-Type": "application/json", "Accept": "application/json"}
        if self.config.get("t3TokenFile"):
            token_path = pathlib.Path(self.config["t3TokenFile"])
            owner_private(token_path, "T3_TOKEN_PERMISSIONS")
            token = token_path.read_text(encoding="utf-8").strip()
            if not token or any(c.isspace() for c in token):
                raise BridgeError("T3_TOKEN_INVALID", 500)
            headers["Authorization"] = "Bearer " + token
        body = json.dumps({"jsonrpc": "2.0", "id": request_id, "method": method, "params": params}).encode("utf-8")
        request = urllib.request.Request(self.config["t3Endpoint"], data=body, headers=headers, method="POST")
        try:
            with self.opener(request, timeout=timeout or self.config["commandTimeoutSec"]) as response:
                raw = response.read(1_048_576)
        except urllib.error.HTTPError as error:
            raise BridgeError("T3_HTTP_{}".format(error.code), 502)
        except (urllib.error.URLError, OSError):
            raise BridgeError("T3_UNAVAILABLE", 503)
        try:
            answer = json.loads(raw.decode("utf-8"))
        except ValueError:
            raise BridgeError("T3_ANSWER_INVALID", 502)
        if not isinstance(answer, dict) or answer.get("id") != request_id:
            raise BridgeError("T3_ANSWER_INVALID", 502)
        if answer.get("error") is not None:
            error = answer["error"] if isinstance(answer["error"], dict) else {}
            code = str(error.get("code", "ERROR"))
            raise BridgeError("T3_ERROR:" + clip(re.sub(r"[^A-Za-z0-9_.:-]", "_", code), 40), 502)
        return answer.get("result")

    def start(self, project, prompt, title, instance, model, effort):
        params = {"project": project, "message": prompt, "title": title}
        if instance:
            params.update(provider=instance, model=model)
        if effort:
            params["effort"] = effort
        result = self.call("thread.start", params, timeout=max(self.config["commandTimeoutSec"], T3_START_TIMEOUT))
        thread_id = _thread_id_of(result)
        if not thread_id:
            raise BridgeError("T3_START_ANSWER_INVALID", 502)
        return {"threadId": thread_id, "answer": result if isinstance(result, dict) else {}}

    def show(self, thread_id):
        return self.call("thread.show", {"threadId": thread_id, "messages": 3})

    def interrupt(self, thread_id):
        self.call("thread.interrupt", {"threadId": thread_id})
        return True


def t3_client(config):
    if config is None:
        return None
    return T3CliClient(config) if config["transport"] == "cli" else T3JsonRpcClient(config)


# ---------------------------------------------------------------- sessions (sessions.list / read / send / stop)

def _session_placeholders_ok(parts, allowed):
    return all(token in allowed for part in parts for token in re.findall(r"\{[^{}]*\}", part))


def _session_argv(raw, key, allowed, bad, required=None):
    parts = raw.get(key, [])
    if not isinstance(parts, list) or not all(isinstance(a, str) and len(a) <= 4096 for a in parts) or len(parts) > 64:
        raise bad
    if not _session_placeholders_ok(parts, allowed):
        raise bad
    if required and parts and not any(required in a for a in parts):
        raise bad
    return list(parts)


def load_session_providers(path):
    """The owner's session sources (keep the file out of any repository; mode 0600).

    {"schema": "haipro.session-providers/1", "providers": {"codex": {
      "listArgv": ["/abs/path/tool", "sessions", "--json", "--limit", "{limit}"], "listQueryArgv": ["--search", "{query}"],
      "readArgv": ["/abs/path/tool", "show", "{sessionId}", "--json", "--limit", "{limit}"], "readBeforeArgv": ["--before", "{beforeSeq}"],
      "sendArgv": ["/abs/path/tool", "send", "{sessionId}"], "stopArgv": ["/abs/path/tool", "stop", "{sessionId}"],
      "timeoutSec": 8, "searchesContent": false, "description": "..."}}}

    ``listArgv[0]`` and ``readArgv[0]`` are absolute and run without a shell. Placeholders: {limit} (both),
    {query} (only in ``listQueryArgv``, appended only when the phone sends a query), {sessionId} (``readArgv``,
    required), {beforeSeq} (only in ``readBeforeArgv``, appended only when the phone pages back). Each value fills
    one argv element and is checked first: a query or ID that starts with "-" is refused. The list and read commands
    must only read. ``sendArgv`` (optional, ``{sessionId}`` required) sends one message to that session and starts it,
    returning within the timeout; the message text is written to its stdin, never put in argv. ``stopArgv``
    (optional, ``{sessionId}`` required) stops the session's running turn. A provider without them cannot be written
    to, whatever ``--tasks`` says. Entries with ``"enabled": false`` are skipped.
    """
    if not path:
        raise BridgeError("SESSION_PROVIDERS_REQUIRED")
    path = pathlib.Path(path)
    if not path.is_file():
        raise BridgeError("SESSION_PROVIDERS_MISSING")
    if path.stat().st_mode & 0o077:  # Owner-only: the file names the owner's tools and paths.
        raise BridgeError("SESSION_PROVIDERS_PERMISSIONS")
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except ValueError:
        raise BridgeError("SESSION_PROVIDERS_INVALID")
    if not isinstance(data, dict) or data.get("schema") != SESSION_PROVIDERS_SCHEMA or not isinstance(data.get("providers"), dict):
        raise BridgeError("SESSION_PROVIDERS_INVALID")
    allowed_keys = {"enabled", "listArgv", "listQueryArgv", "readArgv", "readBeforeArgv", "sendArgv", "stopArgv", "timeoutSec",
                    "searchesContent", "description"}
    providers = {}
    for name, raw in data["providers"].items():
        bad = BridgeError("SESSION_PROVIDERS_INVALID:" + str(name)[:64])
        if not SESSION_PROVIDER.match(str(name)) or name == "phone" or not isinstance(raw, dict) or set(raw) - allowed_keys:
            raise bad
        if raw.get("enabled", True) is not True:
            continue
        list_argv = _session_argv(raw, "listArgv", ("{limit}",), bad)
        query_argv = _session_argv(raw, "listQueryArgv", ("{query}", "{limit}"), bad, "{query}")
        read_argv = _session_argv(raw, "readArgv", ("{sessionId}", "{limit}"), bad, "{sessionId}")
        before_argv = _session_argv(raw, "readBeforeArgv", ("{beforeSeq}", "{limit}"), bad, "{beforeSeq}")
        send_argv = _session_argv(raw, "sendArgv", ("{sessionId}",), bad, "{sessionId}")
        stop_argv = _session_argv(raw, "stopArgv", ("{sessionId}",), bad, "{sessionId}")
        for argv in (list_argv, read_argv):
            if not argv or not os.path.isabs(argv[0]) or "{" in argv[0]:
                raise bad
        for argv in (send_argv, stop_argv):
            if argv and (not os.path.isabs(argv[0]) or "{" in argv[0]):
                raise bad
        timeout = raw.get("timeoutSec", SESSION_DEFAULT_TIMEOUT)
        if not isinstance(timeout, int) or isinstance(timeout, bool) or not 1 <= timeout <= SESSION_MAX_TIMEOUT:
            raise bad
        if not isinstance(raw.get("searchesContent", False), bool):
            raise bad
        providers[name] = {"listArgv": list_argv, "listQueryArgv": query_argv, "readArgv": read_argv, "readBeforeArgv": before_argv,
                           "sendArgv": send_argv, "stopArgv": stop_argv, "timeoutSec": timeout, "searchesContent": raw.get("searchesContent", False),
                           "description": clip(str(raw.get("description", "")), 200)}
    return providers


def session_argv(parts, values):
    """One substitution pass per element (a value never expands again)."""
    return [re.sub(r"\{(query|sessionId|limit|beforeSeq)\}", lambda m: values.get(m.group(1), ""), part) for part in parts]


def _int_field(task_input, key, default, low, high):
    value = task_input.get(key, default)
    if value is None or isinstance(value, bool) or not isinstance(value, int) or not low <= value <= high:
        raise BridgeError("INPUT_INVALID")
    return value


def _session_millis(value):
    if isinstance(value, bool) or not isinstance(value, (int, float)) or value <= 0:
        return 0
    value = int(value)
    return value * 1000 if value < 100_000_000_000 else value


def _wire_size(value):
    """Bytes ``value`` takes inside the signed answer: JSON text embedded as a string in an ASCII-escaped JSON reply."""
    return len(json.dumps(json.dumps(value, separators=(",", ":"), ensure_ascii=False)))


def _clip_chars(text, limit):
    """At most ``limit`` characters (a cut ends with "…"); returns (text, truncated)."""
    if len(text) <= limit:
        return text, False
    return text[:max(0, limit - 1)] + "…", True


def _fit_wire(text, budget):
    """The longest ``_clip_chars`` cut of ``text`` whose ``_wire_size`` fits ``budget`` (binary search over the length)."""
    low, high, best = 1, len(text), _clip_chars(text, 1)[0]
    while low <= high:
        middle = (low + high) // 2
        candidate = _clip_chars(text, middle)[0]
        if _wire_size(candidate) <= budget:
            best, low = candidate, middle + 1
        else:
            high = middle - 1
    return best


class SessionReader:
    """sessions.list / read / send / stop over the owner's session providers (absolute argv, no shell) and the built-in
    read-only scanners (``--session-sources``: ``claude``, ``codex``, ``t3``; see ``haipro_session_sources.py``).

    Every row and every read carries where the conversation lives (``originSource``) and whether it already became a
    HaiPro native run (``adopted``, ``adoptedTaskId``; ``delegate.adopt``). The list folds duplicates: a Codex / Claude
    Code transcript that only mirrors a T3 thread is left out when T3 is listed too, and the transcript an agent CLI wrote
    for one of this bridge's own native runs reads as that run (``originSource: "haipro"``), or is left out when that
    run is an adopted conversation (its original row already stands for it).
    """

    def __init__(self, providers, environ=None, sources=None, adoptions=None, node_id="", node_label=""):
        self.providers = providers
        self.environ = environ
        self.sources = dict(sources or {})
        clash = sorted(set(self.sources) & set(self.providers) | ({NATIVE_ORIGIN} & set(self.providers) if adoptions is not None else set()))
        if clash:
            raise BridgeError("SESSION_SOURCE_CONFLICT:" + ",".join(clash))
        self.adoptions = adoptions       # DelegateStore (adopted_sessions, session_messages), or None.
        self.node_id = node_id
        self.node_label = node_label or node_id

    def available(self):
        return bool(self.providers or self.sources)

    def describe(self):
        return sorted(set(self.providers) | set(self.sources))

    def writable(self, task):
        """Providers that can serve ``sessions.send`` / ``sessions.stop`` (their command is configured)."""
        key = SESSION_WRITE_ARGV[task]
        return sorted(name for name, provider in self.providers.items() if provider.get(key))

    def handle(self, task, task_input):
        if task == "sessions.list":
            return self.list(task_input)
        if task == "sessions.read":
            return self.read(task_input)
        if task == "sessions.send":
            return self.send(task_input)
        if task == "sessions.stop":
            return self.stop(task_input)
        raise BridgeError("TASK_NOT_ALLOWED", 403)

    def provider(self, name):
        if not isinstance(name, str) or not SESSION_PROVIDER.match(name):
            raise BridgeError("INPUT_INVALID")
        provider = self.providers.get(name)
        if provider is None:
            raise BridgeError("PROVIDER_READ_ONLY" if name in self.sources else "PROVIDER_NOT_ALLOWED", 403)
        return provider

    def run(self, provider, argv, stdin_text=None, empty_ok=False):
        """Run one provider command (``stdin_text`` on its stdin, else none); returns its parsed JSON stdout."""
        with tempfile.TemporaryFile() as out:
            try:
                process = subprocess.Popen(argv, stdin=subprocess.DEVNULL if stdin_text is None else subprocess.PIPE, stdout=out,
                                           stderr=subprocess.DEVNULL, shell=False, start_new_session=True,
                                           cwd=str(pathlib.Path.home()), env=child_environment(self.environ))
            except OSError:
                raise BridgeError("PROVIDER_FAILED", 502)
            try:
                if stdin_text is None:
                    code = process.wait(timeout=provider["timeoutSec"])
                else:
                    try:
                        process.communicate(stdin_text.encode("utf-8"), timeout=provider["timeoutSec"])
                    except BrokenPipeError:  # The command did not read its stdin; its exit code still counts.
                        process.wait(timeout=provider["timeoutSec"])
                    code = process.returncode
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except (ProcessLookupError, PermissionError):
                    pass
                process.wait()
                raise BridgeError("PROVIDER_TIMEOUT", 504)
            if code == SESSION_NOT_FOUND_EXIT:
                raise BridgeError("SESSION_NOT_FOUND", 404)
            if code != 0:
                raise BridgeError("PROVIDER_FAILED", 502)
            size = out.seek(0, os.SEEK_END)
            if size > SESSION_MAX_OUTPUT:
                raise BridgeError("PROVIDER_OUTPUT_TOO_LARGE", 502)
            out.seek(0)
            raw = out.read().decode("utf-8", errors="replace")
            if empty_ok and not raw.strip():
                return {}
            try:
                return json.loads(raw)
            except ValueError:
                raise BridgeError("PROVIDER_OUTPUT_INVALID", 502)

    def write_target(self, task, task_input, fields):
        """The provider and session a send/stop names, validated; refuses a provider without that command."""
        if not isinstance(task_input, dict) or set(task_input) - fields:
            raise BridgeError("INPUT_INVALID")
        name = task_input.get("provider")
        provider = self.provider(name)
        session_id = task_input.get("sessionId")
        if not isinstance(session_id, str) or not SESSION_ID.match(session_id):
            raise BridgeError("INPUT_INVALID")
        if not provider.get(SESSION_WRITE_ARGV[task]):
            raise BridgeError("PROVIDER_READ_ONLY", 403)
        return name, provider, session_id

    def send(self, task_input):
        """One message to a session, which then runs it: the text goes to ``sendArgv`` on stdin, never into argv."""
        name, provider, session_id = self.write_target("sessions.send", task_input, {"provider", "sessionId", "text"})
        text = task_input.get("text")
        if not isinstance(text, str) or not text.strip() or len(text) > SESSION_MAX_TEXT or "\x00" in text:
            raise BridgeError("INPUT_INVALID")
        answer = self.run(provider, session_argv(provider["sendArgv"], {"sessionId": session_id}), stdin_text=text, empty_ok=True)
        result = {"provider": name, "sessionId": session_id, "sent": True,
                  "accepted": not (isinstance(answer, dict) and answer.get("accepted") is False)}
        turn = answer.get("turnId") if isinstance(answer, dict) else None
        if isinstance(turn, str) and SESSION_ID.match(turn):
            result["turnId"] = turn
        return result

    def stop(self, task_input):
        """Stops a session's running turn with ``stopArgv``."""
        name, provider, session_id = self.write_target("sessions.stop", task_input, {"provider", "sessionId"})
        answer = self.run(provider, session_argv(provider["stopArgv"], {"sessionId": session_id}), empty_ok=True)
        return {"provider": name, "sessionId": session_id,
                "stopped": not (isinstance(answer, dict) and answer.get("stopped") is False)}

    @staticmethod
    def _name(task_input):
        """The provider a call names: ``provider``, or ``source`` (the same thing), never two different ones."""
        names = {task_input[key] for key in ("provider", "source") if key in task_input}
        if len(names) > 1:
            raise BridgeError("INPUT_INVALID")
        return names.pop() if names else None

    def _origin(self, name):
        return name

    def _annotate(self, row, cwd=""):
        row.setdefault("originSource", self._origin(row["provider"]))
        row.setdefault("adopted", False)
        row.setdefault("adoptedTaskId", None)
        row["updatedAtMs"] = row.get("updatedAt", 0)
        row.setdefault("cwd", cwd)
        row["nodeId"], row["nodeLabel"] = self.node_id, self.node_label
        return row

    def _fold(self, rows, listed):
        """Adoption marks and duplicate folding (see the class comment); returns the rows to show."""
        mirrors = self.sources["t3"].mirrors() if "t3" in self.sources and any(r["provider"] in ("codex", "claude") for r in rows) else {}
        adopted = self.adoptions.adoptions() if self.adoptions is not None else {}
        natives = self.adoptions.native_sessions() if self.adoptions is not None else {}
        runs = {}
        out = []
        for row in rows:
            key = (row["provider"], row["sessionId"])
            if row["provider"] in ("codex", "claude"):
                native_run = natives.get(row["sessionId"])
                if native_run is not None and native_run[1] == row["provider"]:
                    if native_run[2]:
                        continue  # An adopted run's own transcript: the adopted conversation's row stands for it.
                    row.update(originSource=NATIVE_ORIGIN, adopted=True, adoptedTaskId=native_run[0])
                elif key in mirrors:
                    if "t3" in listed:
                        continue  # The same conversation as a T3 thread, which is listed itself.
                    row["mirrorOf"] = {"source": "t3", "sessionId": mirrors[key]}
            task_id = adopted.get(key)
            if task_id is not None:
                row.update(adopted=True, adoptedTaskId=task_id)
                if task_id not in runs:
                    runs[task_id] = self.adoptions.get(task_id)
                run = runs[task_id]
                if run is not None:
                    latest = max(run["finished_at"] or 0, run["started_at"] or 0)
                    row["updatedAt"] = row["updatedAtMs"] = max(row["updatedAt"], latest)
            out.append(row)
        return out

    def list(self, task_input):
        if not isinstance(task_input, dict) or set(task_input) - {"query", "limit", "provider", "source", "includeArchived"}:
            raise BridgeError("INPUT_INVALID")
        query = task_input.get("query", "")
        if not isinstance(query, str) or len(query) > SESSION_MAX_QUERY or query.strip().startswith("-") or any(ord(c) < 32 for c in query):
            raise BridgeError("INPUT_INVALID")
        query = query.strip()
        limit = _int_field(task_input, "limit", 20, 1, SESSION_MAX_LIMIT)
        include_archived = task_input.get("includeArchived", False)
        if not isinstance(include_archived, bool):
            raise BridgeError("INPUT_INVALID")
        named = self._name(task_input)
        if named is not None and named in self.sources:
            names = [named]
        else:
            names = [named] if named is not None else self.describe()
        chosen = [(name, self.sources.get(name) or self.provider(name)) for name in names]
        terms = [t for t in query.lower().split() if t]
        rows, errors = [], []
        for name, provider in chosen:
            if name in self.sources:
                try:
                    found = provider.list(terms, min(SESSION_MAX_ROWS, limit * 2 + 10), include_archived)
                except scanners.SourceError as error:
                    if len(chosen) == 1:
                        raise BridgeError(error.code, error.status)
                    errors.append({"provider": name, "code": error.code})
                    continue
                for raw in found:
                    if not SESSION_ID.match(str(raw.get("sessionId", ""))):
                        continue
                    row = {"provider": name, "sessionId": raw["sessionId"], "title": clip(raw.get("title") or "", 200),
                           "preview": clip(raw.get("preview") or "", 300), "updatedAt": _session_millis(raw.get("updatedAtMs")),
                           "archived": raw.get("archived") is True}
                    if raw.get("match"):
                        row["match"] = raw["match"]
                    rows.append(self._annotate(row, clip(raw.get("cwd") or "", 1024)))
                continue
            values = {"query": query, "limit": str(limit)}
            argv = session_argv(provider["listArgv"], values) + (session_argv(provider["listQueryArgv"], values) if query else [])
            try:
                answer = self.run(provider, argv)
            except BridgeError as error:
                if len(chosen) == 1:
                    raise
                errors.append({"provider": name, "code": error.code})
                continue
            items = answer.get("sessions") if isinstance(answer, dict) else answer
            for raw in (items if isinstance(items, list) else [])[:SESSION_MAX_ROWS]:
                if not isinstance(raw, dict):
                    continue
                session_id = raw.get("sessionId", raw.get("id"))
                if not isinstance(session_id, str) or not SESSION_ID.match(session_id):
                    continue
                archived = raw.get("archived") is True
                if archived and not include_archived:
                    continue
                title = clip(str(raw.get("title") or ""), 200)
                preview = clip(str(raw.get("preview") or ""), 300)
                row = {"provider": name, "sessionId": session_id, "title": title, "preview": preview,
                       "updatedAt": _session_millis(raw.get("updatedAt")), "archived": archived}
                if terms:
                    haystack = (title + "\n" + preview).lower()
                    if all(t in haystack for t in terms):
                        row["match"] = "title"
                    elif provider["searchesContent"]:
                        row["match"] = "content"
                    else:
                        continue
                cwd = raw.get("cwd") if isinstance(raw.get("cwd"), str) and os.path.isabs(raw.get("cwd")) else ""
                rows.append(self._annotate(row, clip(cwd, 1024)))
        rows = self._fold(rows, {name for name, _ in chosen})
        rows.sort(key=lambda r: r["updatedAt"], reverse=True)
        result = {"sessions": rows[:limit], "total": len(rows), "readOnly": True}
        if errors:
            result["errors"] = errors
        while result["sessions"] and _wire_size(result) > SESSION_WIRE_BYTES:
            result["sessions"].pop()  # The oldest rows go first; the phone can narrow with a query.
            result["truncated"] = True
        return result

    def _native_conversation(self, task_id):
        """An adopted run as one conversation: the imported messages, then each turn's own message and the agent's answer."""
        if self.adoptions is None or not isinstance(task_id, str) or not DELEGATE_ID.match(task_id):
            raise BridgeError("SESSION_NOT_FOUND", 404)
        adoption = self.adoptions.adoption(task_id=task_id)
        run = self.adoptions.get(task_id)
        if adoption is None or run is None:
            raise BridgeError("SESSION_NOT_FOUND", 404)
        answers = self.adoptions.turn_texts(task_id)
        messages = []
        for stored in self.adoptions.session_messages(task_id):
            messages.append({"role": stored["role"], "text": stored["text"], "at": stored["at"]})
            if stored["turn"] >= 1 and stored["origin"] == NATIVE_ORIGIN and answers.get(stored["turn"], "").strip():
                messages.append({"role": "assistant", "text": answers[stored["turn"]].strip(), "at": 0})
        for index, message in enumerate(messages):
            message["seq"] = index + 1
        return {"title": run["title"], "messages": messages, "cwd": run["cwd"], "adoption": adoption}

    def read(self, task_input):
        if not isinstance(task_input, dict) or set(task_input) - {"provider", "source", "sessionId", "limit", "beforeSeq", "maxCharsPerMessage",
                                                                  "maxResponseBytes"}:
            raise BridgeError("INPUT_INVALID")
        provider_name = self._name(task_input)
        session_id = task_input.get("sessionId")
        if not isinstance(session_id, str) or not SESSION_ID.match(session_id):
            raise BridgeError("INPUT_INVALID")
        limit = _int_field(task_input, "limit", 20, 1, SESSION_MAX_LIMIT)
        before = _int_field(task_input, "beforeSeq", 0, 0, 2 ** 31) if "beforeSeq" in task_input else 0
        if "beforeSeq" in task_input and before < 1:
            raise BridgeError("INPUT_INVALID")
        # Absent or 0: every message whole. A positive value clips each text to it (an opt-in skim, any size).
        chars = _int_field(task_input, "maxCharsPerMessage", 0, 0, 2 ** 31)
        wire = _int_field(task_input, "maxResponseBytes", SESSION_WIRE_BYTES, 1, 2 ** 31)
        wire = max(SESSION_WIRE_BYTES, min(wire, SESSION_READ_WIRE_BYTES))
        cwd, extra = "", {}
        if provider_name == NATIVE_ORIGIN and self.adoptions is not None:
            answer = self._native_conversation(session_id)
            cwd = answer["cwd"]
            extra = {"originSource": NATIVE_ORIGIN, "adopted": True, "adoptedTaskId": session_id,
                     "importedFrom": {"source": answer["adoption"]["source"], "sessionId": answer["adoption"]["sessionId"]}}
        elif provider_name in self.sources:
            try:
                history = self.sources[provider_name].read(session_id)
            except scanners.SourceError as error:
                raise BridgeError(error.code, error.status)
            cwd = history.get("cwd") or ""
            answer = {"title": history.get("title") or "", "hasMore": False,
                      "messages": [{"seq": index + 1, "role": m["role"], "text": m["text"], "at": m.get("timestampMs") or 0}
                                   for index, m in enumerate(history.get("messages") or [])]}
        else:
            provider = self.provider(provider_name)
            values = {"sessionId": session_id, "limit": str(limit), "beforeSeq": str(before)}
            argv = session_argv(provider["readArgv"], values) + (session_argv(provider["readBeforeArgv"], values) if before else [])
            answer = self.run(provider, argv)
        if isinstance(answer, list):
            answer = {"messages": answer}
        if not isinstance(answer, dict):
            raise BridgeError("PROVIDER_OUTPUT_INVALID", 502)
        messages = []
        raw_messages = answer.get("messages")
        for index, raw in enumerate(raw_messages if isinstance(raw_messages, list) else []):
            if not isinstance(raw, dict):
                continue
            seq = raw.get("seq", index + 1)
            if isinstance(seq, bool) or not isinstance(seq, int) or seq < 1:
                continue
            if before and seq >= before:
                continue
            text = raw.get("text")
            if not isinstance(text, str) or not text.strip():
                continue
            role = raw.get("role") if raw.get("role") in ("user", "assistant", "system") else "other"
            messages.append({"seq": seq, "role": role, "text": text.strip(), "at": _session_millis(raw.get("at"))})
        messages.sort(key=lambda m: m["seq"])
        kept, budget = [], wire - 3000
        start = len(messages)
        while start > 0 and len(kept) < limit:
            message = dict(messages[start - 1])
            text, truncated = _clip_chars(message["text"], chars) if chars else (message["text"], False)
            size = _wire_size(text) + 140
            if size > budget and kept:
                break  # Older messages wait for the next page.
            if size > budget:
                # One message larger than a whole answer on its own: the only cut made without being asked.
                text, truncated = _fit_wire(text, budget - 140), True
                size = _wire_size(text) + 140
            budget -= size
            message.update({"text": text, "chars": len(messages[start - 1]["text"])})
            if truncated:
                message["truncated"] = True
            if message["at"]:
                message["timestampMs"] = message["at"]
            else:
                del message["at"]
            kept.insert(0, message)
            start -= 1
        result = {"provider": provider_name, "sessionId": session_id, "title": clip(str(answer.get("title") or ""), 200),
                  "messages": kept, "hasMore": start > 0 or answer.get("hasMore") is True, "readOnly": True}
        if not extra:
            extra = {"originSource": self._origin(provider_name), "adopted": False, "adoptedTaskId": None}
            adoption = self.adoptions.adoption(provider_name, session_id) if self.adoptions is not None else None
            if adoption is not None:
                extra.update(adopted=True, adoptedTaskId=adoption["taskId"])
        result.update(extra, cwd=clip(cwd, 1024), nodeId=self.node_id, nodeLabel=self.node_label)
        while len(kept) > 1 and _wire_size(result) > wire:
            kept.pop(0)  # Older messages wait for the next page.
            result["hasMore"] = True
        return result


class DelegateStore:
    """Every delegated run, durable across bridge restarts (SQLite, owner-only)."""

    FIELDS = ("task_id", "title", "runner", "model", "cwd", "status", "summary", "output_tail", "exit_code", "timed_out",
              "pid", "timeout_sec", "cancel_requested", "prompt_chars", "log_path", "result_seq", "created_at", "started_at",
              "finished_at", "elapsed_ms", "provider", "effort", "backend", "remote_thread_id", "remote_status", "project",
              "provider_session_id", "turns", "stream", "isolation", "worktree_path", "worktree_repo", "worktree_branch",
              "worktree_base", "worktree_state", "cleanup_on_finish", "pid_start", "last_seq")
    # Columns added after the first release, created on an older database at open.
    ADDED = (("provider", "TEXT NOT NULL DEFAULT ''"), ("effort", "TEXT NOT NULL DEFAULT ''"), ("backend", "TEXT NOT NULL DEFAULT 'cli'"),
             ("remote_thread_id", "TEXT NOT NULL DEFAULT ''"), ("remote_status", "TEXT NOT NULL DEFAULT ''"),
             ("project", "TEXT NOT NULL DEFAULT ''"),
             # Native streaming runs: the provider's own session (for --resume), the turn count, the stream format,
             # the isolated worktree and its state (pending | active | kept | removed | gone | deleted | failed | remove_failed),
             # the leader's start time (pid reuse guard) and the last event seq.
             ("provider_session_id", "TEXT NOT NULL DEFAULT ''"), ("turns", "INTEGER NOT NULL DEFAULT 1"),
             ("stream", "TEXT NOT NULL DEFAULT ''"), ("isolation", "TEXT NOT NULL DEFAULT 'shared'"),
             ("worktree_path", "TEXT NOT NULL DEFAULT ''"), ("worktree_repo", "TEXT NOT NULL DEFAULT ''"),
             ("worktree_branch", "TEXT NOT NULL DEFAULT ''"), ("worktree_base", "TEXT NOT NULL DEFAULT ''"),
             ("worktree_state", "TEXT NOT NULL DEFAULT ''"), ("cleanup_on_finish", "INTEGER NOT NULL DEFAULT 1"),
             ("pid_start", "TEXT NOT NULL DEFAULT ''"), ("last_seq", "INTEGER NOT NULL DEFAULT 0"))
    RETAIN = 500

    def __init__(self, path, clock=time.time):
        self.path = pathlib.Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        os.chmod(str(self.path.parent), 0o700)
        if not self.path.exists():
            os.close(os.open(str(self.path), os.O_WRONLY | os.O_CREAT, 0o600))
        os.chmod(str(self.path), 0o600)
        self.clock = clock
        self.lock = threading.Lock()
        self.db = sqlite3.connect(str(self.path), timeout=30.0, check_same_thread=False, isolation_level=None)
        self.db.execute("PRAGMA busy_timeout=30000")
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA synchronous=FULL")
        self.db.execute("CREATE TABLE IF NOT EXISTS delegated_tasks (task_id TEXT PRIMARY KEY, title TEXT NOT NULL, runner TEXT NOT NULL,"
                        " model TEXT NOT NULL DEFAULT '', cwd TEXT NOT NULL, status TEXT NOT NULL, summary TEXT NOT NULL DEFAULT '',"
                        " output_tail TEXT NOT NULL DEFAULT '', exit_code INTEGER, timed_out INTEGER NOT NULL DEFAULT 0, pid INTEGER,"
                        " timeout_sec INTEGER NOT NULL, cancel_requested INTEGER NOT NULL DEFAULT 0, prompt_chars INTEGER NOT NULL,"
                        " log_path TEXT NOT NULL, result_seq INTEGER, created_at INTEGER NOT NULL, started_at INTEGER, finished_at INTEGER,"
                        " elapsed_ms INTEGER)")
        present = {row[1] for row in self.db.execute("PRAGMA table_info(delegated_tasks)").fetchall()}
        for column, declaration in self.ADDED:
            if column not in present:
                self.db.execute("ALTER TABLE delegated_tasks ADD COLUMN {} {}".format(column, declaration))
        # One row per streamed event of a native run; seq is per run, strictly increasing across its turns.
        self.db.execute("CREATE TABLE IF NOT EXISTS delegate_events (task_id TEXT NOT NULL, seq INTEGER NOT NULL, turn INTEGER NOT NULL,"
                        " kind TEXT NOT NULL, data TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY (task_id, seq))")
        # delegate.adopt: which outside conversation (Claude Code / Codex / T3) became which native run, once per conversation.
        self.db.execute("CREATE TABLE IF NOT EXISTS adopted_sessions (source TEXT NOT NULL, source_session_id TEXT NOT NULL,"
                        " task_id TEXT NOT NULL UNIQUE, title TEXT NOT NULL DEFAULT '', cwd TEXT NOT NULL DEFAULT '',"
                        " imported_messages INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, PRIMARY KEY (source, source_session_id))")
        # A T3-backed run's activity mirrored into delegate_events: what each T3 item has sent so far, and the newest
        # item time read (the next read starts there).
        self.db.execute("CREATE TABLE IF NOT EXISTS t3_mirror (task_id TEXT NOT NULL, item_id TEXT NOT NULL, phase TEXT NOT NULL,"
                        " text_len INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (task_id, item_id))")
        self.db.execute("CREATE TABLE IF NOT EXISTS t3_mirror_marks (task_id TEXT PRIMARY KEY, watermark TEXT NOT NULL DEFAULT '')")
        # An adopted run's conversation as the owner sees it: the imported messages (turn 0), then each turn's own message.
        self.db.execute("CREATE TABLE IF NOT EXISTS session_messages (task_id TEXT NOT NULL, seq INTEGER NOT NULL, turn INTEGER NOT NULL,"
                        " role TEXT NOT NULL, text TEXT NOT NULL, at INTEGER NOT NULL, origin TEXT NOT NULL, PRIMARY KEY (task_id, seq))")

    def _row(self, values):
        return dict(zip(self.FIELDS, values)) if values else None

    def insert(self, row):
        columns = [field for field in self.FIELDS if field in row]
        with self.lock:
            self.db.execute("INSERT INTO delegated_tasks ({}) VALUES ({})".format(",".join(columns), ",".join("?" * len(columns))),
                            [row[c] for c in columns])
            old = self.db.execute("SELECT task_id, log_path FROM delegated_tasks WHERE status != 'running' ORDER BY created_at DESC"
                                  " LIMIT -1 OFFSET ?", (self.RETAIN,)).fetchall()
            for task_id, log_path in old:
                self.db.execute("DELETE FROM delegated_tasks WHERE task_id = ?", (task_id,))
                self.db.execute("DELETE FROM delegate_events WHERE task_id = ?", (task_id,))
                self.db.execute("DELETE FROM adopted_sessions WHERE task_id = ?", (task_id,))
                self.db.execute("DELETE FROM session_messages WHERE task_id = ?", (task_id,))
                self.db.execute("DELETE FROM t3_mirror WHERE task_id = ?", (task_id,))
                self.db.execute("DELETE FROM t3_mirror_marks WHERE task_id = ?", (task_id,))
                try:
                    os.unlink(log_path)
                except OSError:
                    pass

    def update(self, task_id, **fields):
        unknown = set(fields) - set(self.FIELDS)
        if unknown:
            raise ValueError(unknown)
        with self.lock:
            self.db.execute("UPDATE delegated_tasks SET {} WHERE task_id = ?".format(",".join(k + " = ?" for k in fields)),
                            list(fields.values()) + [task_id])

    def finish(self, task_id, **fields):
        """Move a running row to a terminal state once; returns False when it already was terminal."""
        with self.lock:
            cursor = self.db.execute("UPDATE delegated_tasks SET {} WHERE task_id = ? AND status = 'running'".format(
                ",".join(k + " = ?" for k in fields)), list(fields.values()) + [task_id])
            return cursor.rowcount == 1

    def reopen(self, task_id, expected_turns=None, **fields):
        """Move a finished row back to running for its next turn; returns False when running already or turns changed."""
        unknown = set(fields) - set(self.FIELDS)
        if unknown:
            raise ValueError(unknown)
        clauses = ["task_id = ?", "status != 'running'"]
        params = list(fields.values()) + [task_id]
        if expected_turns is not None:
            clauses.append("turns = ?")
            params.append(expected_turns)
        with self.lock:
            cursor = self.db.execute("UPDATE delegated_tasks SET {} WHERE {}".format(
                ",".join(k + " = ?" for k in fields), " AND ".join(clauses)), params)
            return cursor.rowcount == 1

    def add_event(self, task_id, turn, kind, data, cap=DELEGATE_EVENTS_MAX):
        """Append one event; returns its seq, or None when the run is past ``cap`` and this kind is dropped."""
        body = json.dumps(data, separators=(",", ":"), ensure_ascii=False)
        with self.lock:
            self.db.execute("BEGIN IMMEDIATE")
            try:
                row = self.db.execute("SELECT last_seq FROM delegated_tasks WHERE task_id = ?", (task_id,)).fetchone()
                if row is None or (row[0] >= cap and kind not in ("status", "error", "done")):
                    self.db.execute("COMMIT")
                    return None
                seq = row[0] + 1
                self.db.execute("INSERT INTO delegate_events (task_id, seq, turn, kind, data, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                                (task_id, seq, turn, kind, body, int(self.clock() * 1000)))
                self.db.execute("UPDATE delegated_tasks SET last_seq = ? WHERE task_id = ?", (seq, task_id))
                self.db.execute("COMMIT")
                return seq
            except BaseException:
                if self.db.in_transaction:
                    self.db.execute("ROLLBACK")
                raise

    def recent_turn_events(self, task_id, turn, limit=8):
        with self.lock:
            return self.db.execute("SELECT kind, data FROM delegate_events WHERE task_id = ? AND turn = ? AND kind != 'done'"
                                   " ORDER BY seq DESC LIMIT ?", (task_id, turn, limit)).fetchall()

    def events(self, task_id, after, limit):
        with self.lock:
            rows = self.db.execute("SELECT seq, turn, kind, data, created_at FROM delegate_events WHERE task_id = ? AND seq > ?"
                                   " ORDER BY seq LIMIT ?", (task_id, after, limit)).fetchall()
        return [{"seq": seq, "turn": turn, "kind": kind, "data": json.loads(data), "at": at} for seq, turn, kind, data, at in rows]

    def t3_mirror(self, task_id):
        """{item_id: {"phase", "text"}} of one T3-backed run, and its watermark."""
        with self.lock:
            rows = self.db.execute("SELECT item_id, phase, text_len FROM t3_mirror WHERE task_id = ?", (task_id,)).fetchall()
            mark = self.db.execute("SELECT watermark FROM t3_mirror_marks WHERE task_id = ?", (task_id,)).fetchone()
        return {item: {"phase": phase, "text": text} for item, phase, text in rows}, (mark[0] if mark else "")

    def set_t3_mirror(self, task_id, changes, watermark=None):
        with self.lock:
            self.db.execute("BEGIN IMMEDIATE")
            try:
                for item_id, state in changes.items():
                    self.db.execute("INSERT INTO t3_mirror (task_id, item_id, phase, text_len) VALUES (?, ?, ?, ?)"
                                    " ON CONFLICT (task_id, item_id) DO UPDATE SET phase = excluded.phase, text_len = excluded.text_len",
                                    (task_id, item_id, state["phase"], int(state["text"])))
                if watermark is not None:
                    self.db.execute("INSERT INTO t3_mirror_marks (task_id, watermark) VALUES (?, ?)"
                                    " ON CONFLICT (task_id) DO UPDATE SET watermark = excluded.watermark", (task_id, watermark))
                self.db.execute("COMMIT")
            except BaseException:
                self.db.execute("ROLLBACK")
                raise

    def get(self, task_id):
        with self.lock:
            return self._row(self.db.execute("SELECT {} FROM delegated_tasks WHERE task_id = ?".format(",".join(self.FIELDS)),
                                             (task_id,)).fetchone())

    def list(self, status=None, limit=20):
        query = "SELECT {} FROM delegated_tasks".format(",".join(self.FIELDS))
        args = []
        if status:
            query += " WHERE status = ?"
            args.append(status)
        query += " ORDER BY created_at DESC, rowid DESC LIMIT ?"
        args.append(limit)
        with self.lock:
            return [self._row(r) for r in self.db.execute(query, args).fetchall()]

    # -- adopted conversations (delegate.adopt)

    def record_adoption(self, source, session_id, task_id, title, cwd, messages, prompt, at):
        """Map ``source/session_id`` to ``task_id`` and keep its imported messages plus turn 1's message; False when it was adopted already."""
        rows = messages[-ADOPT_MAX_STORED:]
        with self.lock:
            self.db.execute("BEGIN IMMEDIATE")
            try:
                if self.db.execute("SELECT 1 FROM adopted_sessions WHERE source = ? AND source_session_id = ?", (source, session_id)).fetchone():
                    self.db.execute("ROLLBACK")
                    return False
                self.db.execute("INSERT INTO adopted_sessions (source, source_session_id, task_id, title, cwd, imported_messages, created_at)"
                                " VALUES (?, ?, ?, ?, ?, ?, ?)", (source, session_id, task_id, title, cwd, len(messages), at))
                seq = 0
                for message in rows:
                    seq += 1
                    self.db.execute("INSERT INTO session_messages (task_id, seq, turn, role, text, at, origin) VALUES (?, ?, 0, ?, ?, ?, ?)",
                                    (task_id, seq, message["role"], clip(message["text"], ADOPT_STORED_CHARS), int(message.get("timestampMs") or 0),
                                     "imported:" + source))
                self.db.execute("INSERT INTO session_messages (task_id, seq, turn, role, text, at, origin) VALUES (?, ?, 1, 'user', ?, ?, ?)",
                                (task_id, seq + 1, prompt, at, NATIVE_ORIGIN))
                self.db.execute("COMMIT")
                return True
            except BaseException:
                if self.db.in_transaction:
                    self.db.execute("ROLLBACK")
                raise

    def add_prompt(self, task_id, turn, prompt, at):
        """The owner's message of a later turn of an adopted run (other runs keep no message text)."""
        with self.lock:
            if not self.db.execute("SELECT 1 FROM adopted_sessions WHERE task_id = ?", (task_id,)).fetchone():
                return False
            if self.db.execute("SELECT 1 FROM session_messages WHERE task_id = ? AND turn = ? AND origin = ?", (task_id, turn, NATIVE_ORIGIN)).fetchone():
                return False
            seq = self.db.execute("SELECT COALESCE(MAX(seq), 0) FROM session_messages WHERE task_id = ?", (task_id,)).fetchone()[0] + 1
            self.db.execute("INSERT INTO session_messages (task_id, seq, turn, role, text, at, origin) VALUES (?, ?, ?, 'user', ?, ?, ?)",
                            (task_id, seq, turn, prompt, at, NATIVE_ORIGIN))
            return True

    def adoption(self, source=None, session_id=None, task_id=None):
        """One adoption by its outside conversation or by its run, as {source, sessionId, taskId, title, cwd, importedMessages, createdAt}."""
        query = "SELECT source, source_session_id, task_id, title, cwd, imported_messages, created_at FROM adopted_sessions WHERE "
        args = (task_id,) if task_id is not None else (source, session_id)
        query += "task_id = ?" if task_id is not None else "source = ? AND source_session_id = ?"
        with self.lock:
            row = self.db.execute(query, args).fetchone()
        if row is None:
            return None
        return dict(zip(("source", "sessionId", "taskId", "title", "cwd", "importedMessages", "createdAt"), row))

    def adoptions(self):
        """{(source, sessionId): taskId} of every adopted conversation."""
        with self.lock:
            return {(source, sid): task for source, sid, task in self.db.execute(
                "SELECT source, source_session_id, task_id FROM adopted_sessions").fetchall()}

    def native_sessions(self):
        """{providerSessionId: (taskId, stream, adopted)} of native runs: the agent CLI writes its own transcript under that ID."""
        with self.lock:
            rows = self.db.execute("SELECT t.task_id, t.provider_session_id, t.stream, a.task_id IS NOT NULL FROM delegated_tasks t"
                                   " LEFT JOIN adopted_sessions a ON a.task_id = t.task_id"
                                   " WHERE t.backend = 'native' AND t.provider_session_id != ''").fetchall()
        return {sid: (task, stream, bool(adopted)) for task, sid, stream, adopted in rows}

    def session_messages(self, task_id):
        with self.lock:
            rows = self.db.execute("SELECT seq, turn, role, text, at, origin FROM session_messages WHERE task_id = ? ORDER BY seq",
                                   (task_id,)).fetchall()
        return [dict(zip(("seq", "turn", "role", "text", "at", "origin"), row)) for row in rows]

    def turn_texts(self, task_id):
        """{turn: the agent's streamed answer text} of a native run, from its recorded events."""
        with self.lock:
            rows = self.db.execute("SELECT turn, kind, data FROM delegate_events WHERE task_id = ? AND kind IN ('text_delta', 'done') ORDER BY seq",
                                   (task_id,)).fetchall()
        texts, summaries = {}, {}
        for turn, kind, raw in rows:
            try:
                data = json.loads(raw)
            except ValueError:
                continue
            if kind == "text_delta" and isinstance(data.get("text"), str):
                texts[turn] = texts.get(turn, "") + data["text"]
            elif kind == "done" and isinstance(data.get("summary"), str):
                summaries[turn] = data["summary"]
        for turn, summary in summaries.items():
            if not texts.get(turn, "").strip() and summary.strip():
                texts[turn] = summary
        return texts

    def close(self):
        with self.lock:
            self.db.close()


def _tail_file(path, chars):
    try:
        with open(path, "rb") as handle:
            size = handle.seek(0, os.SEEK_END)
            handle.seek(max(0, size - chars * 4))
            return handle.read().decode("utf-8", errors="replace")[-chars:]
    except OSError:
        return ""


def _summary_of(output, limit=500):
    lines = [line.strip() for line in output.splitlines() if line.strip()]
    return clip(" / ".join(lines[-3:]), limit)


PROGRESS_CHARS = 140
PROGRESS_INPUT_KEYS = ("command", "cmd", "file_path", "path", "pattern", "query", "url", "description", "title")


def _one_line(value, limit=PROGRESS_CHARS):
    text = " ".join(str(value or "").split())
    return text if len(text) <= limit else text[:limit - 1] + "…"


def progress_text(kind, data):
    """One event of a native run as a short line for the phone's card (untrusted provider text, one line, clipped)."""
    if not isinstance(data, dict):
        return ""
    if kind == "tool_call":
        name, detail, raw = str(data.get("name") or "tool"), "", data.get("input")
        try:
            parsed = json.loads(raw) if isinstance(raw, str) and raw[:1] in "{[\"" else raw
        except ValueError:
            parsed = raw  # A preview cut mid-JSON: show its start as it is.
        if isinstance(parsed, dict):
            detail = next((parsed[k] for k in PROGRESS_INPUT_KEYS if isinstance(parsed.get(k), (str, list)) and parsed.get(k)), "")
            if isinstance(detail, list):
                detail = " ".join(str(part) for part in detail)
        elif isinstance(parsed, list):
            detail = " ".join(str(part) for part in parsed if isinstance(part, (str, int)))
        elif isinstance(parsed, str):
            detail = parsed
        return _one_line("{} {}".format(name, detail).strip())
    if kind == "status":
        phase = str(data.get("phase") or "")
        return "" if phase in ("", "init", "running") else _one_line(phase)
    if kind == "text_delta":
        text = " ".join(str(data.get("text") or "").split())  # The reply so far: its newest words, cut at the front.
        return text if len(text) <= PROGRESS_CHARS else "…" + text[-(PROGRESS_CHARS - 1):]
    if kind == "error":
        return _one_line("{}: {}".format(data.get("code") or "error", data.get("message") or ""))
    return ""


class DelegateExecutor:
    """Runs delegated agent work for the phone on one of two engines, with one task record and one result event.

    * T3 Server (``backend: "t3"``, or ``"auto"`` when a T3 config is present and maps the provider): a thread is
      started on this Mac's T3 Server with the requested provider, model and effort, then followed until it ends;
      ``delegate.cancel`` interrupts it.
    * Local CLI (``backend: "cli"``, an explicit ``runner``, or ``"auto"`` without T3): one of the owner's runner
      templates, argv only (the prompt on stdin or as one argv element), in its own process group.
    * Native streaming (``backend: "native"``, only when asked for): a runner with a ``stream`` format; its stdout
      is parsed live into ``delegate_events`` (``delegate.events``), the provider's session ID is kept so
      ``delegate.send`` continues the same conversation with ``resumeArgv`` (or ACP ``session/load``), and with
      ``isolation: "worktree"`` each run gets its own git worktree that is removed again when it is safe.
    """

    def __init__(self, node_id, store, queue, runners, roots, log_dir, max_running=0, clock=time.time,
                 kill_grace=DELEGATE_KILL_GRACE, labels=(), t3=None, t3_client_impl=None, t3_poll=None, worktrees=None, health=None,
                 t3_state_db=None, strict_allowed_roots=False):
        if not runners and t3 is None:
            raise BridgeError("RUNNERS_REQUIRED")
        if strict_allowed_roots and runners and not roots:
            raise BridgeError("ALLOWED_ROOTS_REQUIRED")
        if queue is None:
            raise BridgeError("QUEUE_REQUIRED")
        self.node_id = node_id
        self.store = store
        self.queue = queue
        self.runners = runners or {}
        self.roots = list(roots or [])
        self.strict_allowed_roots = bool(strict_allowed_roots)
        self.log_dir = pathlib.Path(log_dir)
        # Optional cap on runs at once (CLI, T3 and native together); 0 (the default) or less means no cap.
        self.max_running = max(0, int(max_running or 0))
        self.clock = clock
        self.kill_grace = kill_grace
        self.labels = list(labels)
        self.t3 = t3
        self.t3_client = t3_client_impl if t3_client_impl is not None else t3_client(t3)
        self.t3_poll = t3_poll if t3_poll is not None else (t3["pollSeconds"] if t3 else 5.0)
        # T3's own activity store (read-only), mirrored into delegate_events so a T3 run streams like a native one.
        self.t3_state_db = t3_state_db if t3_state_db is not None else t3_state_db_path(t3)
        self.t3_sync_lock = threading.Lock()
        self.worktrees = worktrees
        # Provider health fed by every finished run (auth / rate-limit marks with a TTL, cleared by the next clean run).
        self.health = health if health is not None else (native.ProviderHealth(clock=clock) if native is not None else None)
        self.processes = {}
        self.watchers = {}
        self.wakeups = {}
        self.native_runs = {}            # task_id -> {"thread", "process"} while a native turn (or its cleanup) is open.
        self.native_tails = {}           # task_id -> the open turn's latest assistant text.
        self.sources = {}                # delegate.adopt: the read-only conversation scanners by name (set by main / tests).
        # delegate.question asks by askId: {"taskId", "turn", "kind", "state": open | answered | expired | ended | resolved,
        # "optionId"}. Open ones are live in their turn's parser (permission) or T3 thread (t3); closed ones stay for an
        # idempotent delegate.answer, newest ASK_RETAIN. In memory: a restarted bridge has closed every turn it held.
        self.asks = collections.OrderedDict()
        self.ask_lock = threading.Lock()
        self.adopt_lock = threading.Lock()
        self.events_changed = threading.Condition()
        self.lock = threading.Lock()
        self.recover()

    def now_ms(self):
        return int(self.clock() * 1000)

    def recover(self):
        """Runs the previous bridge process was following: a T3 thread is followed again; a CLI process is closed as failed."""
        for row in self.store.list("running", limit=10_000):
            if row["backend"] == "t3" and row["remote_thread_id"] and self.t3_client is not None and not row["cancel_requested"]:
                self._follow_t3(row["task_id"], resumed=True)
                continue
            if row["backend"] == "native":
                self._recover_native(row)
                continue
            now = self.now_ms()
            if self.store.finish(row["task_id"], status="failed", summary="BRIDGE_RESTARTED: the bridge stopped while this run was active",
                                 finished_at=now, elapsed_ms=max(0, now - (row["started_at"] or now)),
                                 output_tail=_tail_file(row["log_path"], DELEGATE_TAIL_CHARS)):
                self.emit(row["task_id"])

    # -- validation

    def _default_cwd(self):
        return self.roots[0] if self.roots else os.path.expanduser("~")

    def _cwd(self, requested):
        if not isinstance(requested, str) or not os.path.isabs(requested) or len(requested) > 1024 or "\x00" in requested:
            raise BridgeError("CWD_NOT_ALLOWED", 403)
        cwd = os.path.realpath(requested)
        if not os.path.isdir(cwd):
            raise BridgeError("CWD_NOT_ALLOWED", 403)
        if self.strict_allowed_roots and not any(cwd == root or cwd.startswith(root.rstrip(os.sep) + os.sep) for root in self.roots):
            raise BridgeError("CWD_NOT_ALLOWED", 403)
        return cwd

    def _runner_for(self, name, provider, native_run=False):
        """The runner for a run: the named one, else the first enabled runner of the provider, else (auto) the first one.

        A native run needs a runner with a ``stream`` format; a CLI run cannot use an ACP runner (its prompt needs the protocol).
        """
        def fits(runner):
            return bool(runner.get("stream")) if native_run else runner.get("promptVia") != "acp"
        if name is not None:
            runner = self.runners.get(name) if isinstance(name, str) else None
            if runner is None:
                raise BridgeError("RUNNER_NOT_ALLOWED", 403)
            if provider not in (None, "auto") and runner["provider"] and runner["provider"] != provider:
                raise BridgeError("RUNNER_PROVIDER_MISMATCH")
            if not fits(runner):
                raise BridgeError("RUNNER_NOT_NATIVE" if native_run else "RUNNER_NEEDS_NATIVE")
            return name, runner
        for runner_name, runner in self.runners.items():
            if fits(runner) and (provider in (None, "auto") or runner["provider"] == provider):
                return runner_name, runner
        raise BridgeError("RUNNER_NOT_ALLOWED", 403)

    def plan(self, task_input):
        allowed = {"taskId", "title", "prompt", "runner", "provider", "model", "effort", "backend", "cwd", "timeoutSec",
                   "isolation", "repoPath", "baseRef", "branch", "cleanupOnFinish"}
        if not isinstance(task_input, dict) or set(task_input) - allowed:
            raise BridgeError("INPUT_INVALID")
        task_id = task_input.get("taskId") or "dg_" + secrets.token_hex(12)
        if not isinstance(task_id, str) or not DELEGATE_ID.match(task_id):
            raise BridgeError("DELEGATE_ID_INVALID")
        title, prompt = task_input.get("title"), task_input.get("prompt")
        # A value that lands in argv must not read as an option of the runner (argument injection).
        if not isinstance(title, str) or not title.strip() or len(title) > 120 or any(ord(c) < 32 for c in title) \
                or title.strip().startswith("-"):
            raise BridgeError("DELEGATE_TITLE_INVALID")
        if not isinstance(prompt, str) or not prompt.strip() or len(prompt) > MAX_DELEGATE_PROMPT or "\x00" in prompt:
            raise BridgeError("DELEGATE_PROMPT_INVALID")
        provider = None
        if task_input.get("provider") is not None:
            provider = normalize_provider(task_input["provider"])
            if provider is None:
                raise BridgeError("DELEGATE_PROVIDER_INVALID")
        model = task_input.get("model") or ""
        if not isinstance(model, str) or (model and not DELEGATE_MODEL.match(model)):
            raise BridgeError("DELEGATE_MODEL_INVALID")
        effort = task_input.get("effort") or ""
        if effort not in ("",) + DELEGATE_EFFORTS:
            raise BridgeError("DELEGATE_EFFORT_INVALID")
        backend = task_input.get("backend") or "auto"
        if backend not in DELEGATE_BACKENDS:
            raise BridgeError("DELEGATE_BACKEND_INVALID")
        runner_name = task_input.get("runner")
        if backend == "t3" and self.t3_client is None:
            raise BridgeError("T3_NOT_CONFIGURED", 409)
        if backend == "auto":
            # An explicit runner keeps the older meaning (that CLI); otherwise T3 when it can run this provider.
            t3_fits = self.t3_client is not None and (provider in (None, "auto") or provider in self.t3["providerMap"])
            backend = "t3" if runner_name is None and t3_fits else "cli"
        if backend == "cli" and not self.runners:
            raise BridgeError("RUNNER_NOT_ALLOWED", 403)
        isolation = task_input.get("isolation") or "shared"
        if isolation not in DELEGATE_ISOLATIONS:
            raise BridgeError("DELEGATE_ISOLATION_INVALID")
        if backend != "native" and (isolation != "shared" or any(k in task_input for k in ("repoPath", "baseRef", "branch", "cleanupOnFinish"))):
            raise BridgeError("DELEGATE_ISOLATION_UNSUPPORTED")  # Worktree isolation is a native-engine feature.
        plan = {"taskId": task_id, "title": title.strip(), "prompt": prompt, "model": model, "effort": effort, "backend": backend}
        if backend == "native":
            return self.plan_native(plan, task_input, runner_name, provider, isolation)
        if backend == "t3":
            if runner_name is not None:
                raise BridgeError("INPUT_INVALID")  # A runner is a CLI template; T3 picks by provider and model.
            family = provider if provider not in (None, "auto") else self.t3["defaultProvider"]
            instance = self.t3["providerMap"].get(family, "") if family else ""
            if family and not instance:
                raise BridgeError("T3_PROVIDER_NOT_MAPPED", 403)
            if not model and family:
                model = self.t3["defaultModels"].get(family, "")
            if instance and not model:
                raise BridgeError("T3_MODEL_REQUIRED")  # The T3 Server takes a provider only together with a model.
            if model and not instance:
                raise BridgeError("T3_PROVIDER_REQUIRED")
            requested = task_input.get("cwd")
            project = self._cwd(requested) if requested else self.t3["defaultProjectId"]
            if not project:
                raise BridgeError("T3_PROJECT_REQUIRED")
            timeout = task_input.get("timeoutSec", self.t3["defaultTimeoutSec"])
            if not isinstance(timeout, int) or isinstance(timeout, bool) or not MIN_DELEGATE_TIMEOUT <= timeout <= self.t3["maxTimeoutSec"]:
                raise BridgeError("DELEGATE_TIMEOUT_INVALID")
            plan.update(provider=family or "auto", instance=instance, model=model, project=project, cwd=project if requested else "",
                        runner="t3", timeoutSec=timeout,
                        effort=effort if (effort and self.t3.get("effortArgv")) or self.t3["transport"] == "jsonrpc" else "")
            return plan
        name, runner = self._runner_for(runner_name, provider)
        if runner["promptVia"] == "argv" and prompt.startswith("-"):
            raise BridgeError("DELEGATE_PROMPT_INVALID")
        if model and not runner["modelArgv"]:
            raise BridgeError("DELEGATE_MODEL_UNSUPPORTED")
        cwd = self._cwd(task_input.get("cwd") or self._default_cwd())
        timeout = task_input.get("timeoutSec", runner["defaultTimeoutSec"])
        if not isinstance(timeout, int) or isinstance(timeout, bool) or not MIN_DELEGATE_TIMEOUT <= timeout <= runner["maxTimeoutSec"]:
            raise BridgeError("DELEGATE_TIMEOUT_INVALID")
        # Effort reaches the CLI only through the runner's own effortArgv; without one it is not claimed.
        plan.update(provider=runner["provider"] or (provider if provider not in (None, "auto") else ""), runner=name, cwd=cwd,
                    timeoutSec=timeout, runnerSpec=runner, effort=effort if runner.get("effortArgv") else "")
        return plan

    # -- operations

    def handle(self, task, task_input):
        if task == "delegate.start":
            return self.start(task_input)
        if task == "delegate.status":
            return self.status(task_input)
        if task == "delegate.list":
            return self.list(task_input)
        if task == "delegate.send":
            return self.send(task_input)
        if task == "delegate.events":
            return self.events(task_input)
        if task == "delegate.cleanup":
            return self.cleanup(task_input)
        if task == "delegate.adopt":
            return self.adopt(task_input)
        if task == "delegate.answer":
            return self.answer(task_input)
        if task == "capabilities.list":
            return self.capabilities(task_input)
        return self.cancel(task_input)

    def _open_runs(self):
        cli = sum(1 for p in self.processes.values() if p.poll() is None)
        return cli + sum(1 for task_id in self.wakeups if task_id not in self.processes) + len(self.native_runs)

    def _check_capacity(self):
        """Refuses a new run with ``429 BUSY`` only when the owner set an explicit cap and it is reached; no cap by default."""
        if self.max_running > 0 and self._open_runs() >= self.max_running:
            raise BridgeError("BUSY", 429)

    def start(self, task_input):
        if isinstance(task_input, dict) and task_input.get("backend") == "native" and isinstance(task_input.get("taskId"), str):
            existing = self.store.get(task_input["taskId"])  # A retried native start: its worktree and branch exist by now.
            if existing is not None:
                return dict(self.view(existing), duplicate=True)
        plan = self.plan(task_input)
        task_id = plan["taskId"]
        existing = self.store.get(task_id)
        if existing is not None:  # The phone retried the same start: same answer, no second run.
            return dict(self.view(existing), duplicate=True)
        if plan["backend"] == "t3":
            return self.start_t3(plan)
        if plan["backend"] == "native":
            return self.start_native(plan)
        with self.lock:
            existing = self.store.get(task_id)
            if existing is not None:  # Concurrent retry with the same taskId: same answer, no second process.
                return dict(self.view(existing), duplicate=True)
            self._check_capacity()
            self.log_dir.mkdir(parents=True, exist_ok=True)
            os.chmod(str(self.log_dir), 0o700)
            log_path = self.log_dir / (task_id + ".log")
            values = {"prompt": plan["prompt"], "model": plan["model"], "cwd": plan["cwd"], "title": plan["title"], "taskId": task_id,
                      "effort": plan["effort"]}
            argv = runner_argv(plan["runnerSpec"], values)
            stdin = subprocess.PIPE if plan["runnerSpec"]["promptVia"] == "stdin" else subprocess.DEVNULL
            fd = os.open(str(log_path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            now = self.now_ms()
            try:
                with os.fdopen(fd, "wb") as log:
                    process = subprocess.Popen(argv, cwd=plan["cwd"], stdin=stdin, stdout=log, stderr=subprocess.STDOUT, shell=False,
                                               start_new_session=True, env=child_environment())
            except OSError:
                raise BridgeError("RUNNER_START_FAILED", 500)
            try:
                self.store.insert({"task_id": task_id, "title": plan["title"], "runner": plan["runner"], "model": plan["model"],
                                   "cwd": plan["cwd"], "status": "running", "pid": process.pid, "timeout_sec": plan["timeoutSec"],
                                   "prompt_chars": len(plan["prompt"]), "log_path": str(log_path), "created_at": now, "started_at": now,
                                   "provider": plan["provider"], "effort": plan["effort"], "backend": "cli"})
            except BaseException:
                self.terminate(process)
                raise
            self.processes[task_id] = process
            watcher = threading.Thread(target=self.watch, args=(task_id, process, plan["timeoutSec"],
                                       plan["prompt"] if stdin is subprocess.PIPE else None), daemon=True)
            self.watchers[task_id] = watcher
            watcher.start()
        return self.view(self.store.get(task_id))

    def start_t3(self, plan):
        """Record the run as queued and answer at once; the thread is created and followed in the background."""
        task_id = plan["taskId"]
        with self.lock:
            existing = self.store.get(task_id)
            if existing is not None:
                return dict(self.view(existing), duplicate=True)
            self._check_capacity()
            now = self.now_ms()
            self.store.insert({"task_id": task_id, "title": plan["title"], "runner": "t3", "model": plan["model"], "cwd": plan["cwd"],
                               "status": "running", "timeout_sec": plan["timeoutSec"], "prompt_chars": len(plan["prompt"]), "log_path": "",
                               "created_at": now, "started_at": now, "provider": plan["provider"], "effort": plan["effort"],
                               "backend": "t3", "remote_status": "queued", "project": plan["project"]})
            self._follow_t3(task_id, plan=plan)
        return self.view(self.store.get(task_id))

    def _follow_t3(self, task_id, plan=None, resumed=False):
        wake = threading.Event()
        self.wakeups[task_id] = wake
        watcher = threading.Thread(target=self.watch_t3, args=(task_id, plan, wake, resumed), daemon=True)
        self.watchers[task_id] = watcher
        watcher.start()

    def _finish_t3(self, task_id, status, summary):
        row = self.store.get(task_id)
        self._end_asks(task_id)
        now = self.now_ms()
        if self.store.finish(task_id, status=status, summary=clip(summary, T3_SUMMARY_CHARS), output_tail=clip(summary, DELEGATE_TAIL_CHARS),
                             finished_at=now, elapsed_ms=max(0, now - (row["started_at"] or now)), remote_status=status):
            if status in ("completed", "failed"):
                self._record_health(row["provider"], status, native.classify_error(summary, "") if status == "failed" and native else "")
            self._sync_t3_safely(task_id)  # The last activity, then the run's done, before the result event.
            self.emit(task_id)

    def _sync_t3_safely(self, task_id, answer=None):
        try:
            self.sync_t3(task_id, answer)
        except Exception as error:  # Mirroring is best effort: it never stops following or closing the run.
            sys.stderr.write("delegate t3 mirror {}: {}\n".format(task_id, type(error).__name__))

    def sync_t3(self, task_id, answer=None):
        """Mirror a T3-backed run's thread activity into ``delegate_events`` (only what changed), so ``delegate.events``
        streams it exactly like a native run's: thinking, the agent's text, commands, file changes, tools, subagents,
        errors, and the run's ``done`` once it closed. Without T3's state database (another machine's T3 Server) the
        thread's assistant messages from ``answer`` (a ``thread show``) are mirrored instead."""
        row = self.store.get(task_id)
        if row is None or row["backend"] != "t3":
            return
        with self.t3_sync_lock:
            row = self.store.get(task_id)
            states, watermark = self.store.t3_mirror(task_id)
            changes = {}
            items = read_t3_items(self.t3_state_db, row["remote_thread_id"], watermark) if row["remote_thread_id"] else None
            if items is not None:
                newest = watermark
                for item in items:
                    before = states.get(item["id"], {"phase": "", "text": 0})
                    events, after = t3_item_events(item, before)
                    for kind, data in events:
                        self._event(task_id, item["turn"], kind, data)
                    if after != before:
                        changes[item["id"]] = states[item["id"]] = after
                    newest = max(newest, item["updatedAt"])
                if changes or newest != watermark:
                    self.store.set_t3_mirror(task_id, changes, newest)
                    changes = {}
            elif answer is not None:
                for key, turn, (kind, data) in t3_message_events(answer, set(states)):
                    self._event(task_id, turn, kind, data)
                    changes[key] = states[key] = {"phase": "closed", "text": len(data["text"])}
            if row["status"] != "running" and T3_DONE_ITEM not in states:
                self._event(task_id, max(1, row["turns"] or 1), "done", {"status": row["status"], "summary": clip(row["summary"], T3_SUMMARY_CHARS),
                                                                       "turn": max(1, row["turns"] or 1)})
                changes[T3_DONE_ITEM] = {"phase": "closed", "text": 0}
            if changes:
                self.store.set_t3_mirror(task_id, changes)

    def watch_t3(self, task_id, plan, wake, resumed):
        try:
            self.follow_t3(task_id, plan, wake, resumed)
        except Exception as error:  # A watcher bug must not leave the run open forever.
            sys.stderr.write("delegate t3 watcher {}: {}\n".format(task_id, type(error).__name__))
            try:
                self._finish_t3(task_id, "failed", "WATCHER_ERROR")
            except Exception:
                pass
        finally:
            with self.lock:
                self.wakeups.pop(task_id, None)

    def follow_t3(self, task_id, plan, wake, resumed):
        row = self.store.get(task_id)
        if not resumed:
            if row["cancel_requested"]:
                self._finish_t3(task_id, "cancelled", "cancelled on request before the T3 thread started")
                return
            try:
                started = self.t3_client.start(plan["project"], plan["prompt"], plan["title"], plan["instance"], plan["model"], plan["effort"])
            except BridgeError as error:
                self._finish_t3(task_id, "failed", "T3_START_FAILED: " + error.code)
                return
            thread_id = started["threadId"]
            state, _ = t3_progress(started["answer"]) if started["answer"] else ("queued", "")
            self.store.update(task_id, remote_thread_id=thread_id, remote_status="running" if state == "running" else "queued")
            if self.store.get(task_id)["cancel_requested"]:  # Cancelled while the thread was being created.
                self._interrupt_and_close(task_id, thread_id, "cancelled", "cancelled on request")
                return
        thread_id = self.store.get(task_id)["remote_thread_id"]
        seen_running = resumed
        failures = 0
        while True:
            row = self.store.get(task_id)
            if row["status"] != "running":
                return
            if row["cancel_requested"]:
                self._interrupt_and_close(task_id, thread_id, "cancelled", "cancelled on request")
                return
            elapsed = self.now_ms() - (row["started_at"] or self.now_ms())
            if elapsed >= row["timeout_sec"] * 1000:
                self._interrupt_and_close(task_id, thread_id, "failed", "timed out after {} s".format(row["timeout_sec"]),
                                          timed_out=True)
                return
            try:
                answer = self.t3_client.show(thread_id)
                failures = 0
            except BridgeError as error:
                failures += 1
                if failures >= 5:
                    self._finish_t3(task_id, "failed", "T3_UNREACHABLE: " + error.code)
                    return
                answer = None
            self._sync_t3_safely(task_id, answer)
            if answer is not None:
                state, summary = t3_progress(answer, seen_running)
                if state in ("completed", "failed", "cancelled"):
                    if self.store.get(task_id)["cancel_requested"]:
                        state = "cancelled"
                    self._finish_t3(task_id, state, summary or "T3 thread {}".format(state))
                    return
                seen_running = seen_running or state == "running"
                self.store.update(task_id, remote_status=state, summary=summary)
                self._t3_waiting(task_id, max(1, row["turns"] or 1), t3_waiting(answer), summary)
            wake.wait(self.t3_poll)
            wake.clear()

    def _interrupt_and_close(self, task_id, thread_id, status, summary, timed_out=False):
        note = ""
        try:
            note = "; T3 thread interrupted" if self.t3_client.interrupt(thread_id) else "; the T3 thread was left to finish (no interrupt configured)"
        except BridgeError as error:
            note = "; interrupt failed: " + error.code
        if timed_out:
            self.store.update(task_id, timed_out=1)
        self._finish_t3(task_id, status, summary + note)

    def terminate(self, process):
        """SIGTERM to the whole process group, SIGKILL after the grace period."""
        for sig in (signal.SIGTERM, signal.SIGKILL):
            try:
                os.killpg(process.pid, sig)
            except (ProcessLookupError, PermissionError):
                return
            try:
                process.wait(timeout=self.kill_grace)
                # The leader is gone; anything else left in its group gets the final signal too.
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except (ProcessLookupError, PermissionError):
                    pass
                return
            except subprocess.TimeoutExpired:
                continue

    def watch(self, task_id, process, timeout, stdin_text):
        try:
            self.follow(task_id, process, timeout, stdin_text)
        except Exception as error:  # A watcher bug must not leave the run "running" forever.
            sys.stderr.write("delegate watcher {}: {}\n".format(task_id, type(error).__name__))
            try:
                if self.store.finish(task_id, status="failed", summary="WATCHER_ERROR", finished_at=self.now_ms()):
                    self.emit(task_id)
            except Exception:
                pass
            with self.lock:
                self.processes.pop(task_id, None)

    def follow(self, task_id, process, timeout, stdin_text):
        if stdin_text is not None:
            try:
                process.stdin.write(stdin_text.encode("utf-8"))
                process.stdin.close()
            except OSError:
                pass
        timed_out = False
        try:
            code = process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            timed_out = True
            self.terminate(process)
            code = process.wait()
        row = self.store.get(task_id)
        output = _tail_file(row["log_path"], DELEGATE_TAIL_CHARS)
        if row["cancel_requested"]:
            status, summary = "cancelled", "cancelled on request" + ((": " + _summary_of(output, 300)) if output.strip() else "")
        elif timed_out:
            status, summary = "failed", "timed out after {} s".format(timeout) + ((": " + _summary_of(output, 300)) if output.strip() else "")
        else:
            status = "completed" if code == 0 else "failed"
            summary = _summary_of(output) or "{} exited {}".format(row["runner"], code)
        now = self.now_ms()
        if self.store.finish(task_id, status=status, summary=summary, output_tail=output, exit_code=code, timed_out=1 if timed_out else 0,
                             finished_at=now, elapsed_ms=max(0, now - (row["started_at"] or now))):
            if not row["cancel_requested"] and not timed_out:
                self._record_health(row["provider"], status, native.classify_error(output, "") if status == "failed" and native else "")
            self.emit(task_id)
        with self.lock:
            self.processes.pop(task_id, None)

    def emit(self, task_id):
        """Queue the signed `delegate.result` event for the phone (one per run and final state)."""
        row = self.store.get(task_id)
        data = {"taskId": task_id, "nodeId": self.node_id, "title": row["title"], "status": row["status"], "summary": row["summary"],
                "elapsedMs": row["elapsed_ms"] or 0, "runner": row["runner"], "exitCode": row["exit_code"], "timedOut": bool(row["timed_out"]),
                "provider": row["provider"] or "", "model": row["model"] or "", "effort": row["effort"] or "",
                "backend": row["backend"] or "cli", "remoteThreadId": row["remote_thread_id"] or "",
                "startedAt": row["started_at"], "finishedAt": row["finished_at"]}
        if self.labels:
            data["labels"] = self.labels
        event_id = "dlg-{}-{}".format(task_id, row["status"])
        if row["backend"] == "native":
            data.update(turn=row["turns"], isolation=row["isolation"] or "shared", lastEventSeq=row["last_seq"],
                        canContinue=self._can_continue(row))
            if row["isolation"] == "worktree":
                data.update(worktreeBranch=row["worktree_branch"], worktreeState=row["worktree_state"])
            if row["turns"] > 1:
                event_id = "dlg-{}-t{}-{}".format(task_id, row["turns"], row["status"])  # One result per turn.
        event = connector_event(self.node_id, DELEGATE_RESULT_TOPIC, "{}: {}".format(row["title"], row["status"]), data, event_id)
        seq = self.queue.append(event)[0]
        self.store.update(task_id, result_seq=seq)
        return seq

    # -- the owner's answers (delegate.question / delegate.answer, Fusion FM-6B)

    def _queue_question(self, task_id, data, event_id, summary):
        try:
            self.queue.append(connector_event(self.node_id, DELEGATE_QUESTION_TOPIC, summary, data, event_id))
        except BridgeError as error:  # A question the phone cannot hear still times out as a reject; never stops the run.
            sys.stderr.write("delegate question {}: {}\n".format(task_id, error.code))

    def _remember_ask(self, ask_id, record):
        """Caller holds ask_lock."""
        self.asks[ask_id] = record
        self.asks.move_to_end(ask_id)
        while len(self.asks) > ASK_RETAIN:
            oldest = next(iter(self.asks))
            if self.asks[oldest]["state"] == "open":
                break  # Never forget a live one; it closes with its turn.
            self.asks.popitem(last=False)

    def _ask_opened(self, task_id, turn, kind, data):
        """An ask began: remember it and queue the signed ``delegate.question`` for the phone."""
        ask_id = data["askId"]
        answerable = kind == "permission"
        with self.ask_lock:
            self._remember_ask(ask_id, {"taskId": task_id, "turn": turn, "kind": kind, "state": "open", "optionId": ""})
        row = self.store.get(task_id)
        question = {"taskId": task_id, "nodeId": self.node_id, "turn": turn, "askId": ask_id, "kind": kind,
                    "text": clip(data.get("title", ""), 500), "options": list(data.get("options") or []), "answerable": answerable,
                    "askedAt": self.now_ms(), "title": row["title"] if row else ""}
        if answerable:
            question["timeoutMs"] = int(data.get("timeoutMs") or 0)
        if data.get("detail"):
            question["detail"] = clip(data["detail"], 300)
        self._queue_question(task_id, question, "dlq-{}-{}".format(task_id, ask_id), "{} waits: {}".format(
            question["title"] or task_id, question["text"]))

    def _ask_closed(self, task_id, turn, ask_id, state, option_id=""):
        """An open ask ended (answered, expired, answered in T3): record it and tell the phone it is gone."""
        with self.ask_lock:
            record = self.asks.get(ask_id)
            if record is None or record["state"] != "open":
                return False
            record.update(state=state, optionId=option_id)
        data = {"taskId": task_id, "nodeId": self.node_id, "turn": turn, "askId": ask_id, "resolved": True, "outcome": state}
        if option_id:
            data["optionId"] = option_id
        self._queue_question(task_id, data, "dlq-{}-{}-done".format(task_id, ask_id), "{}: {}".format(ask_id, state))
        return True

    def _end_asks(self, task_id):
        """The turn closed: its open asks end with it (the result event tells the phone; no extra event)."""
        with self.ask_lock:
            for record in self.asks.values():
                if record["taskId"] == task_id and record["state"] == "open":
                    record["state"] = "ended"

    def _t3_waiting(self, task_id, turn, waiting, summary):
        """A T3-backed run: one unanswerable ask while its thread has a pending request in T3."""
        with self.ask_lock:
            current = next((a for a, r in self.asks.items() if r["taskId"] == task_id and r["kind"] == "t3" and r["state"] == "open"), None)
        if waiting and current is None:
            # The agent's newest words are usually the question itself; the phone shows them as given.
            self._ask_opened(task_id, turn, "t3", {"askId": "q-" + secrets.token_hex(8), "title": summary or "", "options": []})
        elif not waiting and current is not None:
            self._ask_closed(task_id, turn, current, "resolved")

    def answer(self, task_input):
        """``delegate.answer {taskId, askId, optionId}``: the phone's choice for one pending permission request.

        Idempotent per ``askId``: only the first answer takes effect; later ones (any option) get that first answer back
        with ``duplicate: true``. An ask that already timed out, whose turn ended or that only T3 can answer is refused
        (``ASK_EXPIRED`` / ``ASK_ENDED`` / ``ASK_NOT_ANSWERABLE``, 409); one this bridge process never asked is
        ``ASK_NOT_FOUND`` (404), which is also what a restarted bridge says (its old turns were closed on restart).
        """
        row = self._task_row(task_input, ("taskId", "askId", "optionId"), required=("taskId", "askId", "optionId"))
        task_id, ask_id, option_id = row["task_id"], task_input["askId"], task_input["optionId"]
        if not isinstance(ask_id, str) or not ASK_ID.match(ask_id) or not isinstance(option_id, str) or not ASK_OPTION_ID.match(option_id):
            raise BridgeError("INPUT_INVALID")
        with self.ask_lock:
            record = self.asks.get(ask_id)
            record = dict(record) if record is not None and record["taskId"] == task_id else None
        if record is None:
            raise BridgeError("ASK_NOT_FOUND", 404)
        if record["state"] == "answered":
            return {"taskId": task_id, "askId": ask_id, "optionId": record["optionId"], "state": "answered", "duplicate": True}
        if record["kind"] != "permission":
            raise BridgeError("ASK_NOT_ANSWERABLE", 409)
        if record["state"] != "open":
            raise BridgeError("ASK_EXPIRED" if record["state"] == "expired" else "ASK_ENDED", 409)
        with self.lock:
            run = self.native_runs.get(task_id)
        parser = run.get("parser") if run is not None else None
        if parser is None or run.get("turn") != record["turn"]:
            raise BridgeError("ASK_ENDED", 409)
        try:
            chosen = parser.answer(ask_id, option_id)
        except native.NativeError as error:
            raise BridgeError(error.code)
        if chosen is None:  # Lost the race (another answer, the timeout or the turn's end): the parser says who won.
            state, first = parser.outcome(ask_id) or ("ended", "")
            if state == "answered":
                return {"taskId": task_id, "askId": ask_id, "optionId": first, "state": "answered", "duplicate": True}
            raise BridgeError("ASK_EXPIRED" if state == "expired" else "ASK_ENDED", 409)
        run["flush"]()
        self._ask_closed(task_id, record["turn"], ask_id, "answered", option_id)
        self._event(task_id, record["turn"], "status", {"phase": "permission", "decision": chosen["decision"], "askId": ask_id,
                                                        "via": "phone"})
        return {"taskId": task_id, "askId": ask_id, "optionId": option_id, "decision": chosen["decision"], "state": "answered",
                "duplicate": False}

    def view(self, row, tail=True):
        running = row["status"] == "running"
        t3 = row["backend"] == "t3"
        elapsed = self.now_ms() - (row["started_at"] or 0) if running else (row["elapsed_ms"] or 0)
        # An open T3 run waits for its thread (queued) until the T3 Server reports it working.
        status = "queued" if running and t3 and row["remote_status"] in ("", "queued") else row["status"]
        native_run = row["backend"] == "native"
        if native_run and running and row["remote_status"] in ("preparing", "starting"):
            status = "queued"  # The worktree is being created or the process is starting.
        out = {"taskId": row["task_id"], "nodeId": self.node_id, "title": row["title"], "runner": row["runner"], "model": row["model"],
               "provider": row["provider"] or "", "effort": row["effort"] or "", "backend": row["backend"] or "cli",
               "remoteThreadId": row["remote_thread_id"] or "",
               "cwd": row["cwd"], "status": status, "summary": row["summary"], "exitCode": row["exit_code"],
               "timedOut": bool(row["timed_out"]), "cancelRequested": bool(row["cancel_requested"]), "createdAt": row["created_at"],
               "startedAt": row["started_at"], "finishedAt": row["finished_at"], "elapsedMs": max(0, elapsed),
               "promptChars": row["prompt_chars"], "resultSeq": row["result_seq"]}
        if native_run:
            out.update(turn=row["turns"], stream=row["stream"], providerSessionId=row["provider_session_id"], lastEventSeq=row["last_seq"],
                       isolation=row["isolation"] or "shared")
            if running:
                progress = self._last_progress(row)
                if progress:
                    out["lastProgress"] = progress
            if row["isolation"] == "worktree":
                out["worktree"] = {"path": row["worktree_path"], "branch": row["worktree_branch"], "state": row["worktree_state"]}
            if tail:
                text = self.native_tails.get(row["task_id"], "") if running else (row["output_tail"] or "")
                out["outputTail"] = text[-1000:]
            return out
        if tail:
            if t3:
                out["outputTail"] = (row["summary"] if running else (row["output_tail"] or ""))[-1000:]
            else:
                text = _tail_file(row["log_path"], 1000) if running else (row["output_tail"] or "")[-1000:]
                out["outputTail"] = text
                if running:
                    out["summary"] = _summary_of(text, 300)
        return out

    def status(self, task_input):
        if not isinstance(task_input, dict) or set(task_input) != {"taskId"} or not DELEGATE_ID.match(str(task_input["taskId"])):
            raise BridgeError("INPUT_INVALID")
        row = self.store.get(task_input["taskId"])
        if row is None:
            raise BridgeError("DELEGATE_UNKNOWN", 404)
        return self.view(row)

    def list(self, task_input):
        if not isinstance(task_input, dict) or set(task_input) - {"status", "limit"}:
            raise BridgeError("INPUT_INVALID")
        status = task_input.get("status") or None
        limit = task_input.get("limit", 20)
        if status is not None and status not in DELEGATE_STATES + ("queued",):
            raise BridgeError("INPUT_INVALID")
        if not isinstance(limit, int) or isinstance(limit, bool) or not 1 <= limit <= 50:
            raise BridgeError("INPUT_INVALID")
        rows = [self.view(row, tail=False) for row in self.store.list("running" if status == "queued" else status, limit)]
        if status is not None:
            rows = [r for r in rows if r["status"] == status]
        return {"nodeId": self.node_id, "tasks": rows, "running": sum(1 for r in rows if r["status"] in ("queued", "running"))}

    def cancel(self, task_input):
        if not isinstance(task_input, dict) or set(task_input) != {"taskId"} or not DELEGATE_ID.match(str(task_input["taskId"])):
            raise BridgeError("INPUT_INVALID")
        task_id = task_input["taskId"]
        row = self.store.get(task_id)
        if row is None:
            raise BridgeError("DELEGATE_UNKNOWN", 404)
        if row["status"] != "running":
            return dict(self.view(row), alreadyFinished=True)
        self.store.update(task_id, cancel_requested=1)
        if row["backend"] == "native":
            return self.cancel_native(task_id)
        with self.lock:
            process, watcher, wake = self.processes.get(task_id), self.watchers.get(task_id), self.wakeups.get(task_id)
        if process is not None:
            self.terminate(process)
        if wake is not None:
            wake.set()  # The T3 follower interrupts the thread and closes the run now, not at its next poll.
        if watcher is not None:
            # The phone waits about 10 s for this answer: a T3 interrupt that takes longer still closes the run,
            # and its delegate.result event reaches the phone then.
            watcher.join(timeout=self.kill_grace + 2 if process is not None else 6)
        return self.view(self.store.get(task_id))

    def describe(self):
        out = {"runners": sorted(self.runners), "allowedRoots": len(self.roots), "strictAllowedRoots": self.strict_allowed_roots,
               "maxRunning": self.max_running, "concurrency": "capped" if self.max_running > 0 else "unlimited",
               "providers": sorted({r["provider"] for r in self.runners.values() if r["provider"]})}
        if self.t3 is not None:
            out["t3"] = {"transport": self.t3["transport"], "providers": sorted(self.t3["providerMap"]),
                         "cancel": bool(self.t3.get("interruptArgv")) or self.t3["transport"] == "jsonrpc"}
        streaming = sorted(name for name, r in self.runners.items() if r.get("stream"))
        if streaming and native is not None:
            out["native"] = {"runners": streaming, "resume": sorted(name for name in streaming if self._resumable(self.runners[name])),
                             "worktrees": self.worktrees is not None}
        asking = sorted(name for name, r in self.runners.items() if r.get("acpPermission") == "ask")
        if asking:
            with self.ask_lock:
                waiting = sum(1 for r in self.asks.values() if r["state"] == "open")
            out["asks"] = {"runners": asking, "open": waiting}
        return out

    # -- capability discovery (capabilities.list, and the summary on GET /health)

    def _record_health(self, provider, status, error_code=""):
        if self.health is not None and provider in DELEGATE_PROVIDERS:
            self.health.record(provider, status, error_code or "")

    def _runner_capability(self, name, runner):
        backends = (["native"] if runner.get("stream") and native is not None else []) + (["cli"] if runner["promptVia"] != "acp" else [])
        out = {"name": name, "backends": backends, "binary": native.binary_ready(runner["argv"][0]) if native is not None
               else os.access(runner["argv"][0], os.X_OK),
               "command": os.path.basename(runner["argv"][0]),  # The command's name only: never its folder (a home path).
               "models": list(runner.get("models", [])), "defaultModel": runner.get("defaultModel", ""),
               "modelSelectable": bool(runner["modelArgv"]), "efforts": list(DELEGATE_EFFORTS) if runner.get("effortArgv") else [],
               "maxTimeoutSec": runner["maxTimeoutSec"]}
        if runner.get("stream"):
            out.update(stream=runner["stream"], resume=self._resumable(runner))
        if runner.get("description"):
            out["description"] = runner["description"]
        return out

    def capabilities(self, task_input):
        """What this node can run now, per provider family: runners, models, efforts, backends and health.

        ``status`` per provider: ``unavailable`` when none of its runners' commands is installed (and no T3 mapping
        exists), else the health mark of its last runs (``auth_expired`` / ``rate_limited`` with a fixed reason and the
        time it lapses), else ``ready``. ``probe: true`` runs owner-configured status commands now instead of at most
        every few minutes. No path, key, account name or provider output is ever part of the answer.
        """
        if not isinstance(task_input, dict) or set(task_input) - {"probe"} or not isinstance(task_input.get("probe", False), bool):
            raise BridgeError("INPUT_INVALID")
        force = task_input.get("probe", False)
        families = {}
        for name, runner in sorted(self.runners.items()):
            family = runner["provider"] or "auto"
            families.setdefault(family, {"runners": [], "health": []})
            families[family]["runners"].append(self._runner_capability(name, runner))
            if runner.get("healthArgv"):
                families[family]["health"].append(runner["healthArgv"])
        t3_families = sorted(self.t3["providerMap"]) if self.t3 is not None else []
        for family in t3_families:
            families.setdefault(family, {"runners": [], "health": []})
        providers = []
        for family in sorted(families):
            entry = families[family]
            runners = entry["runners"]
            installed = any(r["binary"] for r in runners)
            backends = sorted({b for r in runners if r["binary"] for b in r["backends"]} | ({"t3"} if family in t3_families else set()))
            models, default_model = [], ""
            for r in runners:
                for model in r["models"] + ([r["defaultModel"]] if r["defaultModel"] else []):
                    if model not in models:
                        models.append(model)
                default_model = default_model or (r["defaultModel"] if r["binary"] else "")
            if family in t3_families:
                t3_model = self.t3["defaultModels"].get(family, "")
                if t3_model and t3_model not in models:
                    models.append(t3_model)
                default_model = default_model or t3_model
            efforts = sorted({e for r in runners if r["binary"] for e in r["efforts"]}, key=DELEGATE_EFFORTS.index)
            if family in t3_families and (self.t3.get("effortArgv") or self.t3["transport"] == "jsonrpc"):
                efforts = list(DELEGATE_EFFORTS)
            if not backends:
                health = {"status": "unavailable", "reason": native.HEALTH_REASONS["unavailable"] if native is not None else "not installed"}
            else:
                if self.health is not None and family in DELEGATE_PROVIDERS and installed:
                    for argv in entry["health"]:
                        if native.binary_ready(argv[0]):
                            self.health.probe(family, argv, child_environment(), force=force)
                            break
                health = self.health.state(family) if self.health is not None and family in DELEGATE_PROVIDERS else {"status": "ready", "reason": ""}
            providers.append(dict({"provider": family, "available": health["status"] == "ready", "backends": backends,
                                   "defaultModel": default_model, "models": models[:MAX_RUNNER_MODELS], "efforts": efforts,
                                   "runners": runners}, **health))
        worktrees = self.worktrees is not None and native is not None and native.git_available()
        with self.lock:
            running = self._open_runs()
        return {"schema": CAPABILITIES_SCHEMA, "nodeId": self.node_id, "generatedAt": self.now_ms(), "providers": providers,
                "backends": sorted({b for p in providers if p["status"] != "unavailable" for b in p["backends"]}),
                "isolation": ["shared", "worktree"] if worktrees else ["shared"], "worktrees": worktrees,
                "multiTurn": any(r.get("resume") for p in providers for r in p["runners"] if r["binary"]),
                "events": native is not None and any(r.get("stream") for r in self.runners.values()),
                "maxRunning": self.max_running, "concurrency": "capped" if self.max_running > 0 else "unlimited", "running": running, "healthTtlSec": native.HEALTH_TTL_SECONDS if native is not None else 0}

    def capability_summary(self):
        """The short form for GET /health: each provider's status, and whether worktrees work. Never runs a probe."""
        families = sorted({r["provider"] or "auto" for r in self.runners.values()} | (set(self.t3["providerMap"]) if self.t3 else set()))
        out = {}
        for family in families:
            runners = [r for r in self.runners.values() if (r["provider"] or "auto") == family]
            installed = any(native.binary_ready(r["argv"][0]) if native is not None else True for r in runners) \
                or (self.t3 is not None and family in self.t3["providerMap"])
            if not installed:
                out[family] = "unavailable"
            elif self.health is not None and family in DELEGATE_PROVIDERS:
                out[family] = self.health.state(family)["status"]
            else:
                out[family] = "ready"
        return {"providers": out, "worktrees": self.worktrees is not None and native is not None and native.git_available()}

    def _last_progress(self, row):
        """The open turn's latest step in one short line (a tool call, a status, the reply so far), or ""."""
        try:
            rows = self.store.recent_turn_events(row["task_id"], row["turns"], 8)
        except sqlite3.Error:
            return {}
        for kind, raw in rows:
            try:
                data = json.loads(raw)
            except ValueError:
                continue
            text = progress_text(kind, data)
            if text:
                return {"kind": kind, "text": text}
        return {}

    # -- native streaming engine (backend "native")

    def plan_native(self, plan, task_input, runner_name, provider, isolation):
        if native is None:
            raise BridgeError("NATIVE_UNAVAILABLE", 409)
        name, runner = self._runner_for(runner_name, provider, native_run=True)
        if runner["promptVia"] == "argv" and plan["prompt"].startswith("-"):
            raise BridgeError("DELEGATE_PROMPT_INVALID")
        if plan["model"] and not runner["modelArgv"]:
            raise BridgeError("DELEGATE_MODEL_UNSUPPORTED")
        cleanup = task_input.get("cleanupOnFinish", True)
        if not isinstance(cleanup, bool):
            raise BridgeError("INPUT_INVALID")
        worktree = None
        if isolation == "worktree":
            if self.worktrees is None:
                raise BridgeError("WORKTREES_NOT_CONFIGURED", 409)
            if task_input.get("cwd") or not task_input.get("repoPath"):
                raise BridgeError("INPUT_INVALID")  # The run's directory is the new worktree of repoPath.
            for key in ("baseRef", "branch"):
                if task_input.get(key) is not None and not isinstance(task_input[key], str):
                    raise BridgeError("INPUT_INVALID")
            try:
                worktree = self.worktrees.plan(plan["taskId"], task_input["repoPath"], task_input.get("baseRef"), task_input.get("branch"),
                                               check_allowed=self._cwd)
            except native.NativeError as error:
                raise BridgeError(error.code, error.status)
            cwd = worktree["path"]
        else:
            if any(k in task_input for k in ("repoPath", "baseRef", "branch")):
                raise BridgeError("INPUT_INVALID")
            cwd = self._cwd(task_input.get("cwd") or self._default_cwd())
        timeout = task_input.get("timeoutSec", runner["defaultTimeoutSec"])
        if not isinstance(timeout, int) or isinstance(timeout, bool) or not MIN_DELEGATE_TIMEOUT <= timeout <= runner["maxTimeoutSec"]:
            raise BridgeError("DELEGATE_TIMEOUT_INVALID")
        plan.update(provider=runner["provider"] or (provider if provider not in (None, "auto") else ""), runner=name, cwd=cwd,
                    timeoutSec=timeout, runnerSpec=runner, effort=plan["effort"] if runner.get("effortArgv") else "",
                    isolation=isolation, worktree=worktree, cleanupOnFinish=cleanup)
        return plan

    @staticmethod
    def _resumable(runner):
        return runner.get("stream") == "acp" or bool(runner.get("resumeArgv"))

    def _can_continue(self, row):
        runner = self.runners.get(row["runner"])
        return (row["status"] != "running" and bool(row["provider_session_id"]) and runner is not None and self._resumable(runner)
                and row["worktree_state"] not in ("deleted", "failed"))

    def start_native(self, plan):
        task_id = plan["taskId"]
        worktree = plan["worktree"]
        with self.lock:
            existing = self.store.get(task_id)
            if existing is not None:
                return dict(self.view(existing), duplicate=True)
            self._check_capacity()
            self.log_dir.mkdir(parents=True, exist_ok=True)
            os.chmod(str(self.log_dir), 0o700)
            now = self.now_ms()
            row = {"task_id": task_id, "title": plan["title"], "runner": plan["runner"], "model": plan["model"], "cwd": plan["cwd"],
                   "status": "running", "timeout_sec": plan["timeoutSec"], "prompt_chars": len(plan["prompt"]),
                   "log_path": str(self.log_dir / (task_id + ".log")), "created_at": now, "started_at": now, "provider": plan["provider"],
                   "effort": plan["effort"], "backend": "native", "stream": plan["runnerSpec"]["stream"], "turns": 1,
                   "isolation": plan["isolation"], "cleanup_on_finish": 1 if plan["cleanupOnFinish"] else 0,
                   "remote_status": "preparing" if worktree else "starting"}
            if worktree:
                row.update(worktree_path=worktree["path"], worktree_repo=worktree["repo"], worktree_branch=worktree["branch"],
                           worktree_base=worktree["baseSha"], worktree_state="pending")
            self.store.insert(row)
            self._launch_native(task_id, plan["prompt"])
        return self.view(self.store.get(task_id))

    def _launch_native(self, task_id, prompt):
        """Start one turn's thread (caller holds self.lock)."""
        run = {"process": None}
        run["thread"] = threading.Thread(target=self._native_turn, args=(task_id, prompt, run), daemon=True)
        self.native_runs[task_id] = run
        self.native_tails[task_id] = ""
        run["thread"].start()

    def _event(self, task_id, turn, kind, data):
        seq = self.store.add_event(task_id, turn, kind, data)
        if seq is not None:
            with self.events_changed:
                self.events_changed.notify_all()
        return seq

    def _native_turn(self, task_id, prompt, run):
        try:
            self._run_native_turn(task_id, prompt, run)
        except Exception as error:  # A watcher bug must not leave the run open forever.
            sys.stderr.write("delegate native {}: {}\n".format(task_id, type(error).__name__))
            try:
                self._close_native(task_id, "failed", "WATCHER_ERROR", {})
            except Exception:
                pass
        finally:
            with self.lock:
                self.native_runs.pop(task_id, None)
                self.native_tails.pop(task_id, None)
            with self.events_changed:
                self.events_changed.notify_all()

    def _prepare_worktree(self, task_id, row):
        """The run's worktree, created (first turn) or brought back at the same path (a later turn after a cleanup)."""
        turn = row["turns"]
        try:
            if row["worktree_state"] == "pending":
                self.worktrees.create({"repo": row["worktree_repo"], "branch": row["worktree_branch"], "path": row["worktree_path"],
                                       "baseSha": row["worktree_base"]})
            elif row["worktree_state"] in ("removed", "gone"):
                self.worktrees.reattach(row["worktree_repo"], row["worktree_path"], row["worktree_branch"])
            elif not self.worktrees.is_linked(row["worktree_path"]):
                raise native.NativeError("WORKTREE_MISSING", 409)
        except native.NativeError as error:
            self.store.update(task_id, worktree_state="failed" if row["worktree_state"] == "pending" else row["worktree_state"])
            self._event(task_id, turn, "error", {"code": error.code, "message": "the isolated worktree could not be prepared"})
            return error.code
        self.store.update(task_id, worktree_state="active", remote_status="starting")
        self._event(task_id, turn, "status", {"phase": "worktree_ready", "path": row["worktree_path"], "branch": row["worktree_branch"]})
        return None

    def _run_native_turn(self, task_id, prompt, run):
        row = self.store.get(task_id)
        turn = row["turns"]
        runner = self.runners.get(row["runner"])
        self._event(task_id, turn, "status", {"phase": "queued", "turn": turn})
        if runner is None or not runner.get("stream"):
            self._close_native(task_id, "failed", "RUNNER_REMOVED: the runner is no longer configured on this Mac", {})
            return
        if row["isolation"] == "worktree":
            failure = self._prepare_worktree(task_id, row)
            if failure:
                self._close_native(task_id, "failed", "WORKTREE: " + failure, {})
                return
        if self.store.get(task_id)["cancel_requested"]:
            self._close_native(task_id, "cancelled", "cancelled on request before the agent started", {})
            return
        resume = row["provider_session_id"] if turn > 1 else ""
        values = {"prompt": prompt, "model": row["model"], "cwd": row["cwd"], "title": row["title"], "taskId": task_id,
                  "effort": row["effort"], "sessionId": resume}
        argv = runner_argv(runner, values, resume=bool(resume) and runner["stream"] != "acp")
        parser = native.make_parser(runner["stream"], resume, runner["acpPermission"], row["cwd"])
        initial = parser.initial_input(prompt)
        coalescer = native.TextCoalescer(lambda kind, data: self._event(task_id, turn, kind, data))
        log_fd = os.open(row["log_path"], os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
        log = os.fdopen(log_fd, "ab")
        log_lock = threading.Lock()
        try:
            try:
                process = subprocess.Popen(argv, cwd=row["cwd"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                           shell=False, start_new_session=True, env=child_environment())
            except OSError:
                self._event(task_id, turn, "error", {"code": "start_failed", "message": "the runner could not be started"})
                self._close_native(task_id, "failed", "RUNNER_START_FAILED", {})
                return
            run["process"] = process
            self.store.update(task_id, pid=process.pid, pid_start=native.process_identity(process.pid), remote_status="running")
            if self.store.get(task_id)["cancel_requested"]:  # Cancelled while the process was being started.
                native.terminate_tree(process, self.kill_grace)
            self._event(task_id, turn, "status", {"phase": "running", "turn": turn, "resumed": bool(resume)})
            outcome = self._stream_native(task_id, turn, row, process, parser, initial, coalescer, log, log_lock)
        finally:
            with log_lock:
                log.close()
        self._close_native(task_id, outcome["status"], outcome["summary"], outcome)

    def _stream_native(self, task_id, turn, row, process, parser, initial, coalescer, log, log_lock):
        """Feed the process's stdout through its parser until it ends, the turn times out or it is cancelled."""
        stderr_tail = []
        state = {"timed_out": False, "parsed_at": None, "done": threading.Event()}
        stdin_lock = threading.Lock()

        def write_stdin(data, close=False):
            with stdin_lock:
                try:
                    if data:
                        process.stdin.write(data)
                        process.stdin.flush()
                    if close:
                        process.stdin.close()
                except (OSError, ValueError):
                    pass

        def read_stderr():
            for raw in process.stderr:
                with log_lock:
                    log.write(b"[stderr] " + raw)
                line = raw.decode("utf-8", errors="replace").strip()
                if line:
                    stderr_tail[:] = (stderr_tail + [line])[-20:]

        def flush_outbox():
            messages = parser.take_outbox()
            if messages:
                write_stdin(b"".join(json.dumps(m, separators=(",", ":")).encode("utf-8") + b"\n" for m in messages))

        run = self.native_runs.get(task_id)
        if run is not None:  # delegate.answer reaches this turn's parser through here.
            run["parser"], run["flush"], run["turn"] = parser, flush_outbox, turn

        def watchdog():
            deadline = time.monotonic() + row["timeout_sec"]
            while not state["done"].wait(0.25):
                coalescer.tick()
                if hasattr(parser, "expire"):
                    for ask_id in parser.expire():  # Unanswered past its time: answered as "reject" would.
                        flush_outbox()
                        self._ask_closed(task_id, turn, ask_id, "expired")
                        coalescer.add("status", {"phase": "permission", "decision": "timeout", "askId": ask_id})
                now = time.monotonic()
                ended = state["parsed_at"] is not None and now - state["parsed_at"] > self.kill_grace + 2
                if (now >= deadline or ended) and process.poll() is None:
                    # Past the deadline, or the turn's final message came and the process stayed: stop its whole tree.
                    state["timed_out"] = now >= deadline and state["parsed_at"] is None
                    native.terminate_tree(process, self.kill_grace)
                    return

        threads = [threading.Thread(target=read_stderr, daemon=True), threading.Thread(target=watchdog, daemon=True)]
        if initial is not None:
            threads.append(threading.Thread(target=write_stdin, args=(initial, True), daemon=True))  # A pipe never blocks the reader.
        for thread in threads:
            thread.start()
        flush_outbox()  # A protocol client (ACP) speaks first.
        tail = ""
        for raw in process.stdout:
            with log_lock:
                log.write(raw)
            for kind, data in parser.feed(raw.decode("utf-8", errors="replace")):
                coalescer.add(kind, data)
                if kind == "text_delta":
                    tail = (tail + data.get("text", ""))[-DELEGATE_TAIL_CHARS:]
                    self.native_tails[task_id] = tail
                elif kind == "status" and data.get("phase") == "permission" and data.get("decision") == "pending":
                    self._ask_opened(task_id, turn, "permission", data)  # After its own event row (add() sank it).
            messages = parser.take_outbox()
            if messages:
                write_stdin(b"".join(json.dumps(m, separators=(",", ":")).encode("utf-8") + b"\n" for m in messages),
                            close=parser.close_stdin)
            elif parser.close_stdin:
                write_stdin(b"", close=True)
            if parser.finished and state["parsed_at"] is None:
                state["parsed_at"] = time.monotonic()
        try:
            code = process.wait(timeout=self.kill_grace)
        except subprocess.TimeoutExpired:
            code = native.terminate_tree(process, self.kill_grace)  # stdout closed but the leader stays.
        state["done"].set()
        coalescer.flush()
        for thread in threads:
            thread.join(timeout=1)
        for pipe in (process.stdout, process.stderr):
            pipe.close()
        write_stdin(b"", close=True)
        cancelled = bool(self.store.get(task_id)["cancel_requested"])
        outcome = {"exitCode": code, "timedOut": state["timed_out"], "outputTail": parser.final_text or tail}
        outcome.update(parser.extra)
        if parser.session_id:
            outcome["sessionId"] = parser.session_id
        if cancelled:
            outcome.update(status="cancelled", summary="cancelled on request")
        elif state["timed_out"]:
            outcome.update(status="failed", summary="timed out after {} s".format(row["timeout_sec"]), errorCode="timeout")
            self._event(task_id, turn, "error", {"code": "timeout", "message": outcome["summary"]})
        elif parser.failed:
            outcome.update(status="failed", summary=clip("{}: {}".format(parser.error_code, parser.error_message), T3_SUMMARY_CHARS),
                           errorCode=parser.error_code)
        elif code != 0 and not (parser.finished and code is not None and code < 0):
            detail = stderr_tail[-1] if stderr_tail else "{} exited {}".format(row["runner"], code)
            error_code = native.classify_error(" ".join(stderr_tail), "exit_" + str(code))
            self._event(task_id, turn, "error", {"code": error_code, "message": clip(detail, 500)})
            outcome.update(status="failed", summary=clip("{}: {}".format(error_code, detail), T3_SUMMARY_CHARS), errorCode=error_code)
        else:
            outcome.update(status="completed", summary=clip(parser.final_text.strip(), T3_SUMMARY_CHARS) or "{} finished".format(row["runner"]))
        return outcome

    def _close_native(self, task_id, status, summary, outcome):
        """End one turn: clean up its worktree when that is safe, record ``done``, close the row and queue ``delegate.result``."""
        row = self.store.get(task_id)
        if row is None or row["status"] != "running":
            return  # Already closed (a cancel that raced the turn's own end).
        self._end_asks(task_id)
        session = outcome.get("sessionId") or row["provider_session_id"]
        state = self._auto_cleanup(row, status)
        done = {"status": status, "summary": clip(summary, T3_SUMMARY_CHARS), "turn": row["turns"]}
        for key in ("exitCode", "timedOut", "errorCode", "costUsd", "numTurns", "durationMs", "usage", "stopReason"):
            if outcome.get(key) is not None:
                done[key] = outcome[key]
        if session:
            done["sessionId"] = session
        if row["isolation"] == "worktree":
            done["worktreeState"] = state
        self._event(task_id, row["turns"], "done", done)
        now = self.now_ms()
        if self.store.finish(task_id, status=status, summary=clip(summary, T3_SUMMARY_CHARS),
                             output_tail=clip(outcome.get("outputTail", "") or summary, DELEGATE_TAIL_CHARS), exit_code=outcome.get("exitCode"),
                             timed_out=1 if outcome.get("timedOut") else 0, finished_at=now, elapsed_ms=max(0, now - (row["started_at"] or now)),
                             remote_status=status, provider_session_id=session, worktree_state=state):
            if status in ("completed", "failed") and not outcome.get("timedOut"):
                self._record_health(row["provider"], status, outcome.get("errorCode", ""))
            self.emit(task_id)

    def _auto_cleanup(self, row, status):
        """Remove the run's worktree after a cancel, or when it ended with nothing uncommitted; otherwise keep it."""
        state = row["worktree_state"]
        if row["isolation"] != "worktree" or state != "active" or self.worktrees is None:
            return state
        if not row["cleanup_on_finish"]:
            return "kept"
        try:
            if status == "cancelled" or not self.worktrees.is_dirty(row["worktree_path"]):
                return self.worktrees.remove(row["worktree_repo"], row["worktree_path"])
            return "kept"
        except native.NativeError as error:
            sys.stderr.write("delegate worktree cleanup {}: {}\n".format(row["task_id"], error.code))
            return "remove_failed"

    def _recover_native(self, row):
        """A native turn the previous bridge process left open: close the turn, then stop its process tree if it still runs.

        Its worktree is kept (it may hold work); ``delegate.cleanup`` removes it.
        """
        now = self.now_ms()
        state = "kept" if row["worktree_state"] == "active" else row["worktree_state"]
        closed = self.store.finish(row["task_id"], status="failed", summary="BRIDGE_RESTARTED: the bridge stopped while this run was active",
                                   finished_at=now, elapsed_ms=max(0, now - (row["started_at"] or now)), worktree_state=state)
        if row["pid"] and row["pid_start"] and native is not None:
            native.terminate_pid(row["pid"], row["pid_start"], self.kill_grace)
        if closed:
            self.store.add_event(row["task_id"], row["turns"], "done", {"status": "failed", "summary": "BRIDGE_RESTARTED", "turn": row["turns"]})
            self.emit(row["task_id"])

    def cancel_native(self, task_id):
        with self.lock:
            run = self.native_runs.get(task_id)
        if run is None:  # No turn thread holds it (it ended a moment ago): close it here.
            self._close_native(task_id, "cancelled", "cancelled on request", {})
            return self.view(self.store.get(task_id))
        process = run.get("process")
        if process is not None and process.poll() is None:
            native.terminate_tree(process, self.kill_grace)
        run["thread"].join(timeout=self.kill_grace + 4)
        return self.view(self.store.get(task_id))

    def _task_row(self, task_input, allowed, required=("taskId",)):
        if not isinstance(task_input, dict) or set(task_input) - set(allowed) or any(k not in task_input for k in required):
            raise BridgeError("INPUT_INVALID")
        if not DELEGATE_ID.match(str(task_input["taskId"])):
            raise BridgeError("INPUT_INVALID")
        row = self.store.get(task_input["taskId"])
        if row is None:
            raise BridgeError("DELEGATE_UNKNOWN", 404)
        return row

    def send(self, task_input):
        """The next turn of a native run's conversation: the provider resumes its own session (``--resume`` / ``session/load``)."""
        if not isinstance(task_input, dict) or set(task_input) - {"taskId", "prompt", "timeoutSec", "turn"} \
                or "taskId" not in task_input or "prompt" not in task_input:
            raise BridgeError("INPUT_INVALID")
        task_id = str(task_input["taskId"])
        if not DELEGATE_ID.match(task_id):
            raise BridgeError("INPUT_INVALID")
        prompt = task_input["prompt"]
        wanted = task_input.get("turn")
        if wanted is not None and (not isinstance(wanted, int) or isinstance(wanted, bool) or wanted < 2):
            raise BridgeError("INPUT_INVALID")
        if not isinstance(prompt, str) or not prompt.strip() or len(prompt) > MAX_DELEGATE_PROMPT or "\x00" in prompt:
            raise BridgeError("DELEGATE_PROMPT_INVALID")
        with self.lock:
            row = self.store.get(task_id)
            if row is None:
                raise BridgeError("DELEGATE_UNKNOWN", 404)
            if row["backend"] != "native":
                raise BridgeError("DELEGATE_NOT_NATIVE", 409)
            if wanted is not None:
                if row["turns"] >= wanted:  # The phone retried the same message: same answer, no second turn.
                    return dict(self.view(row), duplicate=True)
                if wanted != row["turns"] + 1:
                    raise BridgeError("DELEGATE_TURN_MISMATCH", 409)
            runner = self.runners.get(row["runner"])
            if runner is None or not runner.get("stream"):
                raise BridgeError("RUNNER_NOT_ALLOWED", 403)
            if runner["promptVia"] == "argv" and prompt.startswith("-"):
                raise BridgeError("DELEGATE_PROMPT_INVALID")
            if not self._resumable(runner):
                raise BridgeError("DELEGATE_RESUME_UNSUPPORTED", 409)
            if row["worktree_state"] in ("deleted", "failed"):
                raise BridgeError("DELEGATE_WORKTREE_DELETED", 409)
            timeout = task_input.get("timeoutSec", row["timeout_sec"])
            if not isinstance(timeout, int) or isinstance(timeout, bool) or not MIN_DELEGATE_TIMEOUT <= timeout <= runner["maxTimeoutSec"]:
                raise BridgeError("DELEGATE_TIMEOUT_INVALID")
            if row["status"] == "running" or task_id in self.native_runs:
                raise BridgeError("DELEGATE_BUSY", 409)
            if not row["provider_session_id"]:
                raise BridgeError("DELEGATE_NO_SESSION", 409)
            self._check_capacity()
            now = self.now_ms()
            expected_turns = row["turns"]
            next_turn = expected_turns + 1
            worktree = row["isolation"] == "worktree" and row["worktree_state"] != "active"
            if not self.store.reopen(task_id, expected_turns=expected_turns, status="running", turns=next_turn, summary="",
                                     exit_code=None, timed_out=0, cancel_requested=0, started_at=now, finished_at=None,
                                     elapsed_ms=None, result_seq=None, pid=None, pid_start="", timeout_sec=timeout,
                                     prompt_chars=len(prompt), remote_status="preparing" if worktree else "starting"):
                raise BridgeError("DELEGATE_BUSY", 409)
            self.store.add_prompt(task_id, next_turn, prompt, now)  # Only an adopted run keeps its conversation's text.
            self._launch_native(task_id, prompt)
        return self.view(self.store.get(task_id))

    # -- adopting an outside conversation (delegate.adopt)

    ADOPT_FIELDS = {"taskId", "source", "sourceSessionId", "prompt", "provider", "model", "effort", "title", "isolation", "runner", "cwd",
                    "timeoutSec", "baseRef", "branch", "cleanupOnFinish"}

    def _adopt_result(self, row, adoption, **extra):
        out = self.view(row)
        out.update(adopted=True, originSource=adoption["source"], sourceSessionId=adoption["sessionId"],
                   importedMessages=adoption["importedMessages"])
        out.update(extra)
        out["card"] = {key: out.get(key) for key in ("taskId", "nodeId", "title", "provider", "model", "effort", "backend", "status", "turn",
                                                     "isolation", "cwd", "originSource", "sourceSessionId", "adopted")}
        return out

    def adopt(self, task_input):
        """Continue a Claude Code / Codex / T3 conversation as a new native run of this bridge, never in the original tool.

        The outside conversation is only read (its scanner opens files / the database read-only). A new run starts on the
        native engine in the conversation's own working directory (inside ``--allowed-roots``; ``isolation: "worktree"``
        makes a worktree of it) with the imported history as context and the owner's new message; the mapping and the
        imported messages are kept in ``adopted_sessions`` / ``session_messages`` so ``sessions.read`` with ``source:
        "haipro"`` reads the whole conversation and ``sessions.list`` shows the original as adopted. A conversation is
        adopted once: asking again answers with the existing run (``alreadyAdopted``); continue it with ``delegate.send``.
        """
        if not isinstance(task_input, dict) or set(task_input) - self.ADOPT_FIELDS:
            raise BridgeError("INPUT_INVALID")
        source, session_id = task_input.get("source"), task_input.get("sourceSessionId")
        if source not in SESSION_SOURCES or not isinstance(session_id, str) or not SESSION_ID.match(session_id):
            raise BridgeError("INPUT_INVALID")
        scanner = self.sources.get(source)
        if scanner is None:
            raise BridgeError("ADOPT_SOURCE_NOT_ENABLED", 403)
        prompt = task_input.get("prompt")
        if not isinstance(prompt, str) or not prompt.strip() or len(prompt) > MAX_DELEGATE_PROMPT or "\x00" in prompt:
            raise BridgeError("DELEGATE_PROMPT_INVALID")
        task_id = task_input.get("taskId")
        if task_id is not None and (not isinstance(task_id, str) or not DELEGATE_ID.match(task_id)):
            raise BridgeError("DELEGATE_ID_INVALID")
        with self.adopt_lock:
            existing = self.store.adoption(source, session_id)
            if existing is not None and self.store.get(existing["taskId"]) is not None:
                return self._adopt_result(self.store.get(existing["taskId"]), existing, alreadyAdopted=True,
                                          duplicate=task_id == existing["taskId"])
            if task_id is not None and self.store.get(task_id) is not None:
                raise BridgeError("DELEGATE_ID_IN_USE", 409)
            try:
                history = scanner.read(session_id)
            except scanners.SourceError as error:
                raise BridgeError(error.code, error.status)
            cwd = task_input.get("cwd") or history.get("cwd") or ""
            if not cwd:
                raise BridgeError("ADOPT_CWD_UNKNOWN", 409)
            title = task_input.get("title")
            if title is None:
                base = " ".join(str(history.get("title") or "").split()).lstrip("-").strip()
                title = clip(base, 110) if base else "Continue {} session".format(scanners.SOURCE_LABELS.get(source, source))
            isolation = task_input.get("isolation") or "shared"
            plan_input = {"taskId": task_id or "dg_" + secrets.token_hex(12), "title": title, "prompt": prompt, "backend": "native",
                          "isolation": isolation}
            for key in ("model", "effort", "runner", "timeoutSec", "baseRef", "branch", "cleanupOnFinish"):
                if key in task_input:
                    plan_input[key] = task_input[key]
            if isolation == "worktree":
                plan_input["repoPath"] = cwd
            else:
                plan_input["cwd"] = cwd
            inferred = None
            if task_input.get("provider") is not None:
                plan_input["provider"] = task_input["provider"]
            elif "runner" not in task_input and history.get("providerHint"):
                inferred = plan_input["provider"] = history["providerHint"]  # Who ran it before, when this Mac has that agent.
            try:
                plan = self.plan(plan_input)
            except BridgeError as error:
                if inferred is None or error.code not in ("RUNNER_NOT_ALLOWED", "DELEGATE_PROVIDER_INVALID"):
                    raise
                plan_input.pop("provider")
                plan = self.plan(plan_input)
            composed, stats = scanners.adoption_prompt(source, history, prompt)
            plan["prompt"] = composed
            started = self.start_native(plan)
            now = self.now_ms()
            messages = history.get("messages") or []
            self.store.record_adoption(source, session_id, plan["taskId"], plan["title"], plan["cwd"], messages, prompt, now)
            adoption = self.store.adoption(task_id=plan["taskId"])
            result = self._adopt_result(self.store.get(plan["taskId"]), adoption, **stats)
            result["status"] = "running" if started["status"] in ("queued", "running") else started["status"]
            result["card"]["status"] = result["status"]
            return result

    def read_events(self, task_id, after, limit, wait_ms):
        """Events after ``after`` (waiting up to ``wait_ms`` for the first one while the run is open), within one answer's size."""
        deadline = time.monotonic() + wait_ms / 1000.0
        while True:
            self._sync_t3_safely(task_id)  # A T3-backed run: its newest thread activity first (no-op otherwise).
            rows = self.store.events(task_id, after, limit)
            row = self.store.get(task_id)
            if rows or row is None or row["status"] != "running" or time.monotonic() >= deadline:
                break
            with self.events_changed:
                self.events_changed.wait(min(0.5, max(0.0, deadline - time.monotonic())))
        out, size = [], 0
        for event in rows:
            size += len(json.dumps(event, ensure_ascii=False)) + 16
            if out and size > DELEGATE_EVENTS_WIRE:
                break
            out.append(event)
        next_seq = out[-1]["seq"] if out else after
        status = self.view(row, tail=False)["status"] if row else "unknown"
        last = row["last_seq"] if row else next_seq
        finished = row is not None and row["status"] != "running" and task_id not in self.native_runs
        return {"taskId": task_id, "nodeId": self.node_id, "status": status, "turn": row["turns"] if row else 0, "events": out,
                "nextSeq": next_seq, "lastSeq": last, "done": finished and next_seq >= last}

    def events(self, task_input):
        row = self._task_row(task_input, ("taskId", "afterSeq", "limit", "waitMs"))
        after, limit, wait_ms = task_input.get("afterSeq", 0), task_input.get("limit", 100), task_input.get("waitMs", 0)
        for value, low, high in ((after, 0, 10 ** 9), (limit, 1, DELEGATE_EVENTS_PAGE), (wait_ms, 0, DELEGATE_EVENTS_WAIT_MS)):
            if not isinstance(value, int) or isinstance(value, bool) or not low <= value <= high:
                raise BridgeError("INPUT_INVALID")
        if row["backend"] not in ("native", "t3"):
            raise BridgeError("DELEGATE_NOT_NATIVE", 409)  # A plain CLI run records no steps; its status carries the output tail.
        return self.read_events(row["task_id"], after, limit, wait_ms)

    def cleanup(self, task_input):
        """Remove a finished run's worktree now (even with uncommitted changes); ``deleteBranch`` drops its branch only while unused."""
        row = self._task_row(task_input, ("taskId", "deleteBranch"))
        delete_branch = task_input.get("deleteBranch", False)
        if not isinstance(delete_branch, bool):
            raise BridgeError("INPUT_INVALID")
        if row["isolation"] != "worktree" or self.worktrees is None:
            raise BridgeError("DELEGATE_NO_WORKTREE", 409)
        task_id = row["task_id"]
        with self.lock:
            if row["status"] == "running" or task_id in self.native_runs:
                raise BridgeError("DELEGATE_BUSY", 409)
            result = {"worktree": row["worktree_state"], "branchDeleted": False}
            try:
                if row["worktree_state"] in ("active", "kept", "remove_failed", "pending"):
                    result["worktree"] = self.worktrees.remove(row["worktree_repo"], row["worktree_path"])
                if delete_branch and row["worktree_state"] != "deleted":
                    result["branchDeleted"] = self.worktrees.delete_branch(row["worktree_repo"], row["worktree_branch"], row["worktree_base"])
                    if not result["branchDeleted"]:
                        result["branchKept"] = "HAS_COMMITS"
            except native.NativeError as error:
                self.store.update(task_id, worktree_state="remove_failed")
                raise BridgeError(error.code, error.status)
            state = "deleted" if result["branchDeleted"] or row["worktree_state"] == "deleted" else result["worktree"]
            self.store.update(task_id, worktree_state=state)
            self.store.add_event(task_id, row["turns"], "status", {"phase": "cleanup", "worktreeState": state,
                                                                    "branchDeleted": result["branchDeleted"]})
        return dict(self.view(self.store.get(task_id)), cleanup=result)


# ---------------------------------------------------------------- screens (screen.*)

SCREEN_TASKS = ("screen.info", "screen.snapshot", "screen.screenshot", "screen.click", "screen.type", "screen.press",
                "screen.scroll", "screen.launch")
SCREEN_OPERATIONS = ("snapshot", "screenshot", "click", "type", "press", "scroll", "launch")
SCREEN_WIRE_BYTES = 56_000       # One signed answer as sent: the phone reads at most 64 KiB.
SCREEN_DEFAULT_WIDTH = 1024
SCREEN_MIN_WIDTH = 320
SCREEN_MAX_WIDTH = 1600
SCREEN_QUALITIES = (62, 48, 36, 26)
SCREEN_COMMAND_TIMEOUT = 8       # The phone waits 10 s for a synchronous answer.
SCREEN_MAX_TEXT = 2000
SCREEN_MAX_SCROLL = 50
SCREEN_MAX_ELEMENTS = 400
SCREEN_MAX_COORDINATE = 100_000
SCREEN_APP = re.compile(r"[^\W_][\w ._()&'+-]{0,99}\Z")
SCREEN_BUNDLE_ID = re.compile(r"[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+\Z")
# macOS virtual key codes (Carbon kVK_*, US layout for letters and digits).
SCREEN_KEYCODES = {"enter": 36, "escape": 53, "backspace": 51, "tab": 48, "space": 49, "delete": 117, "up": 126, "down": 125,
                   "left": 123, "right": 124, "home": 115, "end": 119, "pageup": 116, "pagedown": 121, "back": 53}
SCREEN_KEYCODES.update(dict(zip("asdfhgzxcv", (0, 1, 2, 3, 4, 5, 6, 7, 8, 9))))
SCREEN_KEYCODES.update({"b": 11, "q": 12, "w": 13, "e": 14, "r": 15, "y": 16, "t": 17, "o": 31, "u": 32, "i": 34, "p": 35, "l": 37,
                        "j": 38, "k": 40, "n": 45, "m": 46, "1": 18, "2": 19, "3": 20, "4": 21, "6": 22, "5": 23, "9": 25, "7": 26,
                        "8": 28, "0": 29})
SCREEN_MODIFIER_FLAGS = {"shift": 0x20000, "ctrl": 0x40000, "alt": 0x80000, "cmd": 0x100000}
# Walks the frontmost app's accessibility tree breadth-first; argv[0] is the element budget. Points, not pixels.
SCREEN_SNAPSHOT_JXA = r'''
function run(argv) {
  var limit = parseInt(argv[0], 10) || 200;
  var se = Application("System Events");
  var proc = se.applicationProcesses.whose({frontmost: true})[0];
  var out = {app: proc.name(), window: "", elements: [], truncated: false};
  var wins = proc.windows();
  if (wins.length) { try { out.window = wins[0].name() || ""; } catch (e) {} }
  var queue = wins.length ? [[wins[0], 0]] : [];
  while (queue.length) {
    var item = queue.shift(), el = item[0], depth = item[1];
    if (out.elements.length >= limit) { out.truncated = true; break; }
    var row = {depth: depth};
    try { row.role = el.role(); } catch (e) { row.role = ""; }
    try { row.title = String(el.title() || el.name() || ""); } catch (e) {}
    try { var v = el.value(); if (v !== null && typeof v !== "object") row.value = String(v); } catch (e) {}
    try { row.description = String(el.description() || ""); } catch (e) {}
    try { var p = el.position(), s = el.size(); row.x = p[0]; row.y = p[1]; row.w = s[0]; row.h = s[1]; } catch (e) {}
    out.elements.push(row);
    if (depth < 8) { try { el.uiElements().forEach(function (c) { queue.push([c, depth + 1]); }); } catch (e) {} }
  }
  return JSON.stringify(out);
}
'''


def _screen_text(value, limit):
    """Outside UI text as one clean line: control characters become spaces, at most ``limit`` characters."""
    return _clip_chars(re.sub(r"[\x00-\x1f\x7f]+", " ", str(value or "")).strip(), limit)[0]


def jpeg_size(data):
    """(width, height) from a JPEG's first SOF marker, or None."""
    if len(data) < 4 or data[:2] != b"\xff\xd8":
        return None
    index = 2
    while index + 9 < len(data):
        if data[index] != 0xFF:
            return None
        marker = data[index + 1]
        if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD7:
            index += 2
            continue
        length = int.from_bytes(data[index + 2:index + 4], "big")
        if 0xC0 <= marker <= 0xCF and marker not in (0xC4, 0xC8, 0xCC):
            return int.from_bytes(data[index + 7:index + 9], "big"), int.from_bytes(data[index + 5:index + 7], "big")
        index += 2 + length
    return None


class _CoreGraphics:
    """The few CoreGraphics / ApplicationServices calls the screen driver needs, through ctypes (no third-party code)."""

    def __init__(self):
        import ctypes
        import ctypes.util
        self.ctypes = ctypes

        class Point(ctypes.Structure):
            _fields_ = [("x", ctypes.c_double), ("y", ctypes.c_double)]

        class Size(ctypes.Structure):
            _fields_ = [("width", ctypes.c_double), ("height", ctypes.c_double)]

        class Rect(ctypes.Structure):
            _fields_ = [("origin", Point), ("size", Size)]

        self.Point = Point
        cg = ctypes.cdll.LoadLibrary(ctypes.util.find_library("ApplicationServices"))
        cf = ctypes.cdll.LoadLibrary(ctypes.util.find_library("CoreFoundation"))
        void = ctypes.c_void_p
        cg.CGMainDisplayID.restype = ctypes.c_uint32
        cg.CGDisplayBounds.argtypes = [ctypes.c_uint32]
        cg.CGDisplayBounds.restype = Rect
        cg.CGDisplayPixelsWide.argtypes = [ctypes.c_uint32]
        cg.CGDisplayPixelsWide.restype = ctypes.c_size_t
        cg.CGEventCreateMouseEvent.argtypes = [void, ctypes.c_uint32, Point, ctypes.c_uint32]
        cg.CGEventCreateMouseEvent.restype = void
        cg.CGEventCreateKeyboardEvent.argtypes = [void, ctypes.c_uint16, ctypes.c_bool]
        cg.CGEventCreateKeyboardEvent.restype = void
        cg.CGEventKeyboardSetUnicodeString.argtypes = [void, ctypes.c_ulong, ctypes.POINTER(ctypes.c_uint16)]
        cg.CGEventSetFlags.argtypes = [void, ctypes.c_uint64]
        cg.CGEventSetIntegerValueField.argtypes = [void, ctypes.c_uint32, ctypes.c_int64]
        cg.CGEventCreateScrollWheelEvent2.argtypes = [void, ctypes.c_uint32, ctypes.c_uint32, ctypes.c_int32, ctypes.c_int32, ctypes.c_int32]
        cg.CGEventCreateScrollWheelEvent2.restype = void
        cg.CGEventPost.argtypes = [ctypes.c_uint32, void]
        cg.AXIsProcessTrusted.restype = ctypes.c_bool
        cf.CFRelease.argtypes = [void]
        self.cg, self.cf = cg, cf

    def display(self):
        """(point width, point height, scale) of the main display."""
        display = self.cg.CGMainDisplayID()
        bounds = self.cg.CGDisplayBounds(display)
        width, height = int(round(bounds.size.width)), int(round(bounds.size.height))
        pixels = int(self.cg.CGDisplayPixelsWide(display)) or width
        return width, height, round(pixels / float(width or 1), 3)

    def capture_allowed(self):
        try:
            self.cg.CGPreflightScreenCaptureAccess.restype = self.ctypes.c_bool
            return bool(self.cg.CGPreflightScreenCaptureAccess())
        except AttributeError:  # Before macOS 10.15 there is no Screen Recording permission.
            return True

    def input_allowed(self):
        return bool(self.cg.AXIsProcessTrusted())

    def _post(self, event):
        if not event:
            raise BridgeError("SCREEN_INPUT_FAILED", 500)
        try:
            self.cg.CGEventPost(0, event)  # kCGHIDEventTap
        finally:
            self.cf.CFRelease(event)

    def mouse(self, kind, x, y, button=0, clicks=1):
        event = self.cg.CGEventCreateMouseEvent(None, kind, self.Point(x, y), button)
        if event and clicks > 1:
            self.cg.CGEventSetIntegerValueField(event, 1, clicks)  # kCGMouseEventClickState
        self._post(event)

    def key(self, code, down, flags=0):
        event = self.cg.CGEventCreateKeyboardEvent(None, code, down)
        if event and flags:
            self.cg.CGEventSetFlags(event, flags)
        self._post(event)

    def unicode(self, text):
        units = text.encode("utf-16-le")
        values = (self.ctypes.c_uint16 * (len(units) // 2)).from_buffer_copy(units)
        for down in (True, False):
            event = self.cg.CGEventCreateKeyboardEvent(None, 0, down)
            if event:
                self.cg.CGEventKeyboardSetUnicodeString(event, len(values), values)
            self._post(event)

    def wheel(self, vertical, horizontal):
        self._post(self.cg.CGEventCreateScrollWheelEvent2(None, 1, 2, vertical, horizontal, 0))  # kCGScrollEventUnitLine


class MacScreenBackend:
    """This Mac's main display: screencapture + sips for pictures, System Events (osascript) for the UI tree,
    CoreGraphics events for input, ``open`` for apps. Every command is a fixed absolute argv without a shell.

    Needs the macOS Screen Recording permission (screenshots) and Accessibility (UI tree and input) for the
    process that runs this bridge; without them the call is refused with ``SCREEN_PERMISSION_REQUIRED``.
    ``runner`` and ``graphics`` are injectable so the logic runs in tests on any machine.
    """

    SCREENCAPTURE = "/usr/sbin/screencapture"
    SIPS = "/usr/bin/sips"
    OSASCRIPT = "/usr/bin/osascript"
    OPEN = "/usr/bin/open"

    def __init__(self, runner=subprocess.run, graphics=None, system=platform.system):
        if graphics is None:
            if system() != "Darwin":
                raise BridgeError("SCREEN_REQUIRES_MACOS")
            graphics = _CoreGraphics()
        self.runner = runner
        self.graphics = graphics

    def _run(self, argv, timeout=SCREEN_COMMAND_TIMEOUT):
        try:
            return self.runner(argv, stdin=subprocess.DEVNULL, capture_output=True, timeout=timeout, shell=False, check=False)
        except subprocess.TimeoutExpired:
            raise BridgeError("SCREEN_TIMEOUT", 504)
        except OSError:
            raise BridgeError("SCREEN_COMMAND_FAILED", 502)

    def info(self):
        width, height, scale = self.graphics.display()
        return {"platform": "macOS", "width": width, "height": height, "scale": scale}

    def capture(self, path):
        if not self.graphics.capture_allowed():
            raise BridgeError("SCREEN_PERMISSION_REQUIRED", 403)
        completed = self._run([self.SCREENCAPTURE, "-x", "-m", "-t", "png", str(path)])
        if completed.returncode != 0 or not os.path.isfile(str(path)) or os.path.getsize(str(path)) == 0:
            raise BridgeError("SCREEN_CAPTURE_FAILED", 502)

    def encode(self, source, target, width, quality):
        completed = self._run([self.SIPS, "-s", "format", "jpeg", "-s", "formatOptions", str(int(quality)),
                               "--resampleWidth", str(int(width)), str(source), "--out", str(target)])
        if completed.returncode != 0 or not os.path.isfile(str(target)):
            raise BridgeError("SCREEN_ENCODE_FAILED", 502)
        return pathlib.Path(target).read_bytes()

    def _require_input(self):
        if not self.graphics.input_allowed():
            raise BridgeError("SCREEN_PERMISSION_REQUIRED", 403)

    def snapshot(self, max_elements):
        self._require_input()
        completed = self._run([self.OSASCRIPT, "-l", "JavaScript", "-e", SCREEN_SNAPSHOT_JXA, str(int(max_elements))])
        if completed.returncode != 0:
            raise BridgeError("SCREEN_PERMISSION_REQUIRED" if b"-1719" in (completed.stderr or b"") or b"-25211" in (completed.stderr or b"")
                              else "SCREEN_SNAPSHOT_FAILED", 502)
        try:
            data = json.loads((completed.stdout or b"").decode("utf-8", errors="replace"))
        except ValueError:
            raise BridgeError("SCREEN_SNAPSHOT_FAILED", 502)
        if not isinstance(data, dict):
            raise BridgeError("SCREEN_SNAPSHOT_FAILED", 502)
        return data

    def click(self, x, y, button, count):
        self._require_input()
        down, up, code = (3, 4, 1) if button == "right" else (1, 2, 0)
        self.graphics.mouse(5, x, y)  # Move first, so hover-dependent controls see the pointer.
        for click in range(1, count + 1):
            self.graphics.mouse(down, x, y, code, click)
            self.graphics.mouse(up, x, y, code, click)

    def type_text(self, text):
        self._require_input()
        for part in re.split(r"([\n\t])", text):
            if part in ("\n", "\t"):
                code = SCREEN_KEYCODES["enter" if part == "\n" else "tab"]
                self.graphics.key(code, True)
                self.graphics.key(code, False)
            else:
                for start in range(0, len(part), 16):  # The event takes at most 20 UTF-16 units at once.
                    self.graphics.unicode(part[start:start + 16])

    def press(self, key, modifiers):
        self._require_input()
        flags = 0
        for name in modifiers:
            flags |= SCREEN_MODIFIER_FLAGS[name]
        code = SCREEN_KEYCODES[key]
        self.graphics.key(code, True, flags)
        self.graphics.key(code, False, flags)

    def scroll(self, dx, dy, x=None, y=None):
        self._require_input()
        if x is not None:
            self.graphics.mouse(5, x, y)
        # A positive wheel value scrolls toward the top; the phone's dy > 0 means further down the page.
        self.graphics.wheel(-dy, -dx)

    def launch(self, app):
        argv = [self.OPEN, "-b", app] if SCREEN_BUNDLE_ID.match(app) and " " not in app else [self.OPEN, "-a", app]
        completed = self._run(argv)
        if completed.returncode != 0:
            raise BridgeError("APP_NOT_FOUND", 404)


def _mac_screen_backend():
    local = MacScreenBackend()
    path = os.environ.get("TAKU_CONNECT_HOST_SOCKET")
    if path is None:
        return local
    adapter = _load_sibling("taku_connect_screen")
    if adapter is None:
        raise BridgeError("SCREEN_HOST_UNAVAILABLE", 503)
    return adapter.HostScreenBackend(path, local, BridgeError, SCREEN_COMMAND_TIMEOUT)


class AndroidScreenBackend:
    """Android display backend via system binaries (wm, screencap, uiautomator, input, monkey).
    Every command uses a fixed absolute argv without a shell. ``runner`` and ``encoder`` are
    injectable so the full logic is unit-testable on any host machine.
    """

    WM = "/system/bin/wm"
    SCREENCAP = "/system/bin/screencap"
    UIAUTOMATOR = "/system/bin/uiautomator"
    INPUT = "/system/bin/input"
    MONKEY = "/system/bin/monkey"
    KEYEVENTS = {
        "enter": "66", "escape": "111", "backspace": "67", "tab": "61",
        "space": "62", "delete": "112", "up": "19", "down": "20",
        "left": "21", "right": "22", "home": "3", "end": "123",
        "pageup": "92", "pagedown": "93", "back": "4",
    }

    def __init__(self, runner=subprocess.run, encoder=None):
        self.runner = runner
        self.encoder = encoder

    def _run(self, argv, timeout=SCREEN_COMMAND_TIMEOUT):
        try:
            return self.runner(argv, stdin=subprocess.DEVNULL, capture_output=True, timeout=timeout, shell=False, check=False)
        except subprocess.TimeoutExpired:
            raise BridgeError("SCREEN_TIMEOUT", 504)
        except OSError:
            raise BridgeError("SCREEN_COMMAND_FAILED", 502)

    def info(self):
        completed = self._run([self.WM, "size"])
        if completed.returncode != 0:
            raise BridgeError("SCREEN_UNAVAILABLE", 503)
        text = (completed.stdout or b"").decode("utf-8", errors="replace")
        # Prefer Override size when present, otherwise Physical size.
        match = re.search(r"Override size:\s*(\d+)x(\d+)", text) or re.search(r"Physical size:\s*(\d+)x(\d+)", text)
        if not match:
            raise BridgeError("SCREEN_UNAVAILABLE", 503)
        return {"platform": "Android", "width": int(match.group(1)), "height": int(match.group(2)), "scale": 1}

    def capture(self, path):
        completed = self._run([self.SCREENCAP, "-p", str(path)])
        if completed.returncode != 0 or not os.path.isfile(str(path)) or os.path.getsize(str(path)) == 0:
            raise BridgeError("SCREEN_CAPTURE_FAILED", 502)

    def encode(self, source, target, width, quality):
        if self.encoder is not None:
            return self.encoder(source, target, int(width), int(quality))
        try:
            from PIL import Image  # type: ignore
            with Image.open(str(source)) as img:
                rgb = img.convert("RGB")
                if rgb.width > int(width):
                    height = max(1, int(round(rgb.height * int(width) / float(rgb.width))))
                    rgb = rgb.resize((int(width), height))
                rgb.save(str(target), format="JPEG", quality=max(10, min(95, int(quality))))
            return pathlib.Path(target).read_bytes()
        except Exception:
            pass
        qscale = max(2, min(31, int(round((100 - int(quality)) * 29 / 90.0 + 2))))
        completed = self._run(["/usr/bin/ffmpeg", "-y", "-loglevel", "error", "-i", str(source),
                               "-vf", "scale={}:-1".format(int(width)), "-q:v", str(qscale), str(target)])
        if completed.returncode == 0 and os.path.isfile(str(target)):
            return pathlib.Path(target).read_bytes()
        raise BridgeError("SCREEN_ENCODE_FAILED", 502)

    def snapshot(self, max_elements):
        import xml.etree.ElementTree as ET
        with tempfile.TemporaryDirectory(prefix="haipro-ui-") as folder:
            dump = pathlib.Path(folder) / "window.xml"
            completed = self._run([self.UIAUTOMATOR, "dump", str(dump)])
            if completed.returncode != 0 or not dump.is_file():
                raise BridgeError("SCREEN_SNAPSHOT_FAILED", 502)
            raw_xml = dump.read_bytes()
        try:
            root = ET.fromstring(raw_xml)
        except ET.ParseError:
            raise BridgeError("SCREEN_SNAPSHOT_FAILED", 502)
        elements = []
        app_pkg = ""
        bounds_re = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
        for node in root.iter("node"):
            if len(elements) >= max_elements:
                break
            pkg = node.attrib.get("package", "")
            if pkg and not app_pkg:
                app_pkg = pkg
            entry = {"role": node.attrib.get("class", "node")}
            text = node.attrib.get("text", "")
            desc = node.attrib.get("content-desc", "")
            if text:
                entry["title"] = text
            if desc:
                entry["description"] = desc
            m = bounds_re.match(node.attrib.get("bounds", ""))
            if m:
                x1, y1, x2, y2 = (int(v) for v in m.groups())
                entry["x"], entry["y"], entry["w"], entry["h"] = x1, y1, max(0, x2 - x1), max(0, y2 - y1)
            elements.append(entry)
        return {"app": app_pkg, "window": app_pkg, "elements": elements}

    def click(self, x, y, button, count):
        argv = [self.INPUT, "tap", str(int(round(x))), str(int(round(y)))]
        for _ in range(max(1, int(count))):
            completed = self._run(argv)
            if completed.returncode != 0:
                raise BridgeError("SCREEN_COMMAND_FAILED", 502)

    def type_text(self, text):
        parts = text.split("\n")
        for idx, part in enumerate(parts):
            if part:
                escaped = part.replace(" ", "%s")
                completed = self._run([self.INPUT, "text", escaped])
                if completed.returncode != 0:
                    raise BridgeError("SCREEN_COMMAND_FAILED", 502)
            if idx < len(parts) - 1:
                self._run([self.INPUT, "keyevent", self.KEYEVENTS["enter"]])

    def press(self, key, modifiers):
        code = self.KEYEVENTS.get(key)
        if not code:
            raise BridgeError("INPUT_INVALID")
        completed = self._run([self.INPUT, "keyevent", code])
        if completed.returncode != 0:
            raise BridgeError("SCREEN_COMMAND_FAILED", 502)

    def scroll(self, dx, dy, x=None, y=None):
        info = self.info()
        cx = int(round(x)) if x is not None else info["width"] // 2
        cy = int(round(y)) if y is not None else info["height"] // 2
        step_x = max(-info["width"] // 2, min(info["width"] // 2, int(dx) * 80))
        step_y = max(-info["height"] // 2, min(info["height"] // 2, int(dy) * 80))
        # Positive dy scrolls down the page -> drag finger upward.
        x2 = max(0, min(info["width"] - 1, cx - step_x))
        y2 = max(0, min(info["height"] - 1, cy - step_y))
        completed = self._run([self.INPUT, "swipe", str(cx), str(cy), str(x2), str(y2), "200"])
        if completed.returncode != 0:
            raise BridgeError("SCREEN_COMMAND_FAILED", 502)

    def launch(self, app):
        completed = self._run([self.MONKEY, "-p", app, "-c", "android.intent.category.LAUNCHER", "1"])
        if completed.returncode != 0:
            raise BridgeError("APP_NOT_FOUND", 404)


class ScreenDriver:
    """screen.* over one backend: validates every input again (the phone already did), maps normalized
    coordinates to the display's points, fits screenshots into the signed answer and runs one operation at a time."""

    def __init__(self, backend, clock=time.time):
        self.backend = backend
        self.clock = clock
        self.lock = threading.Lock()

    def describe(self):
        return list(SCREEN_OPERATIONS)

    def handle(self, task, task_input):
        if task not in SCREEN_TASKS:
            raise BridgeError("TASK_NOT_ALLOWED", 403)
        if not isinstance(task_input, dict):
            raise BridgeError("INPUT_INVALID")
        operation = task[len("screen."):]
        with self.lock:
            return getattr(self, "op_" + operation)(task_input)

    @staticmethod
    def _only(task_input, allowed):
        if set(task_input) - set(allowed):
            raise BridgeError("INPUT_INVALID")

    def _display(self):
        info = self.backend.info()
        width, height = info.get("width"), info.get("height")
        if not all(isinstance(v, int) and 1 <= v <= 16384 for v in (width, height)):
            raise BridgeError("SCREEN_UNAVAILABLE", 503)
        return info

    def _point(self, task_input, display, required=True):
        if "x" not in task_input or "y" not in task_input:
            if required or "space" in task_input:
                raise BridgeError("INPUT_INVALID")
            return None, None
        space = task_input.get("space", "normalized")
        x, y = task_input["x"], task_input["y"]
        if space == "normalized":
            if not all(isinstance(v, (int, float)) and not isinstance(v, bool) and 0 <= v <= 1 for v in (x, y)):
                raise BridgeError("INPUT_INVALID")
            return min(display["width"] - 1, x * display["width"]), min(display["height"] - 1, y * display["height"])
        if space == "screen":
            if not all(isinstance(v, int) and not isinstance(v, bool) and 0 <= v < limit
                       for v, limit in ((x, display["width"]), (y, display["height"]))):
                raise BridgeError("INPUT_INVALID")
            return float(x), float(y)
        raise BridgeError("INPUT_INVALID")

    def op_info(self, task_input):
        self._only(task_input, ())
        info = self._display()
        return {"platform": str(info.get("platform", platform.system()))[:32], "width": info["width"], "height": info["height"],
                "scale": info.get("scale", 1), "capabilities": self.describe()}

    def op_screenshot(self, task_input):
        self._only(task_input, ("maxWidth",))
        display = self._display()
        requested = _int_field(task_input, "maxWidth", SCREEN_DEFAULT_WIDTH, SCREEN_MIN_WIDTH, SCREEN_MAX_WIDTH)
        with tempfile.TemporaryDirectory(prefix="haipro-screen-") as folder:
            raw = pathlib.Path(folder) / "screen.png"
            self.backend.capture(raw)
            width = min(requested, display["width"] * max(1, int(display.get("scale", 1) or 1)))
            widths = []
            while width >= SCREEN_MIN_WIDTH:
                widths.append(int(width))
                width = int(width * 0.8)
            for attempt, target_width in enumerate(widths or [SCREEN_MIN_WIDTH]):
                for quality in SCREEN_QUALITIES:
                    data = self.backend.encode(raw, pathlib.Path(folder) / "screen-{}-{}.jpg".format(attempt, quality), target_width, quality)
                    size = jpeg_size(data)
                    if size is None:
                        raise BridgeError("SCREEN_ENCODE_FAILED", 502)
                    result = {"mime": "image/jpeg", "width": size[0], "height": size[1],
                              "data": base64.b64encode(data).decode("ascii"),
                              "coordinateSpace": {"width": display["width"], "height": display["height"]},
                              "capturedAt": int(self.clock() * 1000), "quality": quality}
                    if _wire_size(result) + 300 <= SCREEN_WIRE_BYTES:
                        return result
        raise BridgeError("SCREEN_IMAGE_TOO_LARGE", 502)

    def op_snapshot(self, task_input):
        self._only(task_input, ("maxElements",))
        display = self._display()
        limit = _int_field(task_input, "maxElements", 200, 1, SCREEN_MAX_ELEMENTS)
        raw = self.backend.snapshot(limit)
        elements = []
        for item in (raw.get("elements") if isinstance(raw.get("elements"), list) else [])[:limit]:
            if not isinstance(item, dict):
                continue
            row = {"role": _screen_text(item.get("role"), 64)}
            for field in ("title", "value", "description"):
                text = _screen_text(item.get(field), 200)
                if text:
                    row[field] = text
            box = [item.get(k) for k in ("x", "y", "w", "h")]
            if all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in box):
                for key, value, scale in zip(("x", "y", "w", "h"), box, (display["width"], display["height"], display["width"], display["height"])):
                    row[key] = round(value / float(scale), 4)
            if isinstance(item.get("depth"), int):
                row["depth"] = max(0, min(32, item["depth"]))
            elements.append(row)
        result = {"app": _screen_text(raw.get("app"), 120), "window": _screen_text(raw.get("window"), 200),
                  "width": display["width"], "height": display["height"], "elements": elements}
        if raw.get("truncated") is True or len(raw.get("elements") or []) > len(elements):
            result["truncated"] = True
        while result["elements"] and _wire_size(result) > SCREEN_WIRE_BYTES:
            result["elements"].pop()
            result["truncated"] = True
        return result

    def op_click(self, task_input):
        self._only(task_input, ("x", "y", "space", "button", "count"))
        display = self._display()
        x, y = self._point(task_input, display)
        button = task_input.get("button", "left")
        count = _int_field(task_input, "count", 1, 1, 2)
        if button not in ("left", "right"):
            raise BridgeError("INPUT_INVALID")
        self.backend.click(x, y, button, count)
        return {"ok": True, "screenX": int(round(x)), "screenY": int(round(y))}

    def op_type(self, task_input):
        self._only(task_input, ("text",))
        text = task_input.get("text")
        if not isinstance(text, str) or not text or len(text) > SCREEN_MAX_TEXT or any(
                (ord(c) < 32 and c not in "\n\t") or ord(c) == 127 for c in text):
            raise BridgeError("INPUT_INVALID")
        self.backend.type_text(text)
        return {"ok": True, "typed": len(text)}

    def op_press(self, task_input):
        self._only(task_input, ("key", "modifiers"))
        key = task_input.get("key")
        modifiers = task_input.get("modifiers", [])
        if not isinstance(key, str) or key not in SCREEN_KEYCODES:
            raise BridgeError("INPUT_INVALID")
        if not isinstance(modifiers, list) or len(set(modifiers)) != len(modifiers) or any(m not in SCREEN_MODIFIER_FLAGS for m in modifiers):
            raise BridgeError("INPUT_INVALID")
        if len(key) == 1 and not modifiers:
            raise BridgeError("INPUT_INVALID")  # Plain characters go through screen.type.
        self.backend.press(key, list(modifiers))
        return {"ok": True}

    def op_scroll(self, task_input):
        self._only(task_input, ("dx", "dy", "x", "y", "space"))
        display = self._display()
        dx = _int_field(task_input, "dx", 0, -SCREEN_MAX_SCROLL, SCREEN_MAX_SCROLL)
        dy = _int_field(task_input, "dy", 0, -SCREEN_MAX_SCROLL, SCREEN_MAX_SCROLL)
        if dx == 0 and dy == 0:
            raise BridgeError("INPUT_INVALID")
        x, y = self._point(task_input, display, required=False)
        self.backend.scroll(dx, dy, x, y)
        return {"ok": True}

    def op_launch(self, task_input):
        self._only(task_input, ("app",))
        app = task_input.get("app")
        if not isinstance(app, str) or not SCREEN_APP.match(app.strip()) or app.strip().startswith("-") or ".." in app or "/" in app:
            raise BridgeError("INPUT_INVALID")
        self.backend.launch(app.strip())
        return {"ok": True, "app": app.strip()}


# ---------------------------------------------------------------- receipts and delivery

def event_body(event):
    return json.dumps(event, separators=(",", ":"), ensure_ascii=False)


def signed_body(node_id, secret, body, now=None):
    """The `remote/ingest` argument for an already serialized event body."""
    timestamp = str(int(time.time() if now is None else now))
    return {"nodeId": node_id, "timestamp": timestamp, "body": body,
            "signature": signature(secret, timestamp, "POST", INGEST_PATH, body.encode("utf-8"))}


def ingest_request(node_id, secret, event, now=None):
    """The `remote/ingest` argument for one event: the exact signed body plus its headers."""
    return signed_body(node_id, secret, event_body(event), now)


class EventQueue:
    """Durable, strictly increasing event log the phone pulls with a cursor (SQLite, owner-only).

    ``seq`` comes from SQLite AUTOINCREMENT, so it never goes backwards or repeats, also after old rows
    are pruned or the bridge restarts. ``eventId`` is unique: emitting the same ID again returns the
    existing ``seq`` (idempotent retries). Each append is one transaction with ``synchronous=FULL``.
    """

    def __init__(self, path, retain=10_000, clock=time.time):
        self.path = pathlib.Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        os.chmod(str(self.path.parent), 0o700)
        if not self.path.exists():
            os.close(os.open(str(self.path), os.O_WRONLY | os.O_CREAT, 0o600))
        os.chmod(str(self.path), 0o600)
        self.retain = max(100, int(retain))
        self.clock = clock
        self.lock = threading.Lock()
        self.db = sqlite3.connect(str(self.path), timeout=30.0, check_same_thread=False, isolation_level=None)
        self.db.execute("PRAGMA busy_timeout=30000")
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA synchronous=FULL")
        self.db.execute("CREATE TABLE IF NOT EXISTS events (seq INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT NOT NULL UNIQUE,"
                        " body TEXT NOT NULL, created_at INTEGER NOT NULL)")

    def append(self, event):
        """Store one event; returns (seq, duplicate)."""
        body = event_body(event)
        if len(body.encode("utf-8")) > MAX_EVENT_BYTES:
            raise BridgeError("EVENT_TOO_LARGE", 413)
        with self.lock:
            self.db.execute("BEGIN IMMEDIATE")
            try:
                row = self.db.execute("SELECT seq FROM events WHERE event_id = ?", (event["eventId"],)).fetchone()
                if row:
                    self.db.execute("COMMIT")
                    return row[0], True
                seq = self.db.execute("INSERT INTO events (event_id, body, created_at) VALUES (?, ?, ?)",
                                      (event["eventId"], body, int(self.clock()))).lastrowid
                self.db.execute("DELETE FROM events WHERE seq <= ?", (seq - self.retain,))
                self.db.execute("COMMIT")
                return seq, False
            except BaseException:
                if self.db.in_transaction:
                    self.db.execute("ROLLBACK")
                raise

    def head(self):
        with self.lock:
            row = self.db.execute("SELECT seq FROM sqlite_sequence WHERE name = 'events'").fetchone()
        return row[0] if row else 0

    def page(self, after, limit):
        """Events after ``after`` (at most ``limit`` and about MAX_PAGE_BYTES), plus the head sequence."""
        with self.lock:
            rows = self.db.execute("SELECT seq, body FROM events WHERE seq > ? ORDER BY seq LIMIT ?", (after, limit)).fetchall()
            head = self.db.execute("SELECT seq FROM sqlite_sequence WHERE name = 'events'").fetchone()
        out, size = [], 0
        for seq, body in rows:
            size += len(body.encode("utf-8")) + 200
            if out and size > MAX_PAGE_BYTES:
                break
            out.append((seq, body))
        return out, head[0] if head else 0

    def close(self):
        with self.lock:
            self.db.close()


def adb_command(request, serial=None, adb="adb"):
    """argv that relays one ingest request to the phone through the open-access provider."""
    remote = "content call --uri {} --method remote/ingest --arg {}".format(
        OPEN_ACCESS_URI, shlex.quote(json.dumps(request, separators=(",", ":"), ensure_ascii=False)))
    argv = [adb]
    if serial:
        argv += ["-s", serial]
    return argv + ["shell", remote]


class Deliverer:
    def __init__(self, mode="queue", outbox=None, serial=None, runner=subprocess.run):
        self.mode = mode
        self.outbox = pathlib.Path(outbox) if outbox else None
        self.serial = serial
        self.runner = runner

    def deliver(self, request):
        if self.mode == "adb":
            completed = self.runner(adb_command(request, self.serial), capture_output=True, text=True, timeout=30)
            if completed.returncode != 0 or '"ok":false' in (completed.stdout or ""):
                raise BridgeError("DELIVERY_FAILED", 502)
            return "adb"
        if self.mode == "outbox":
            if self.outbox is None:
                raise BridgeError("OUTBOX_NOT_CONFIGURED")
            self.outbox.mkdir(parents=True, exist_ok=True)
            os.chmod(str(self.outbox), 0o700)
            event_id = json.loads(request["body"])["eventId"]
            path = self.outbox / (event_id + ".json")
            descriptor = os.open(str(path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(descriptor, "w", encoding="utf-8") as out:
                json.dump(request, out, ensure_ascii=False)
            return str(path)
        return "none"


# ---------------------------------------------------------------- controlled read-only file access (files.read)

_FILE_SENSITIVE_EXTENSIONS = (
    ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".kdbx",
    ".keychain", ".keychain-db", ".mobileprovision", ".ppk", ".ovpn", ".secret",
)
_FILE_SENSITIVE_BASENAMES = frozenset((
    ".env", ".netrc", ".pgpass", ".npmrc", ".pypirc", ".htpasswd", ".git-credentials",
    ".zshrc", ".zprofile", ".zshenv", ".zlogin", ".zsh_history",
    ".bashrc", ".bash_profile", ".bash_login", ".bash_history", ".profile",
    "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa", "authorized_keys", "known_hosts",
    "credentials.json", "secrets.json", "secret.json", "token.json",
    "owner.token", "node.key", "tls.key", "bridge.secret", "node.secret", "haipro.secret",
    "remote-nodes.json", "shadow", "sudoers", "master.passwd",
))
_FILE_MIME_MAP = {
    ".md": "text/markdown",
    ".markdown": "text/markdown",
    ".txt": "text/plain",
    ".log": "text/plain",
    ".csv": "text/csv",
    ".tsv": "text/tab-separated-values",
    ".json": "application/json",
    ".jsonl": "application/x-ndjson",
    ".yaml": "text/yaml",
    ".yml": "text/yaml",
    ".toml": "text/plain",
    ".xml": "application/xml",
    ".html": "text/html",
    ".htm": "text/html",
    ".css": "text/css",
    ".js": "text/javascript",
    ".mjs": "text/javascript",
    ".ts": "text/typescript",
    ".tsx": "text/typescript",
    ".jsx": "text/javascript",
    ".py": "text/x-python",
    ".java": "text/x-java",
    ".kt": "text/x-kotlin",
    ".kts": "text/x-kotlin",
    ".swift": "text/x-swift",
    ".go": "text/x-go",
    ".rs": "text/x-rust",
    ".c": "text/x-c",
    ".h": "text/x-c",
    ".cpp": "text/x-c++",
    ".sh": "text/x-shellscript",
    ".zsh": "text/x-shellscript",
    ".sql": "text/x-sql",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".gif": "image/gif",
    ".webp": "image/webp",
    ".pdf": "application/pdf",
    ".zip": "application/zip",
    ".gz": "application/gzip",
}
_FILE_TEXT_MIMES = frozenset(("application/json", "application/x-ndjson", "application/xml", "image/svg+xml"))


def is_sensitive_file_path(raw_path):
    """True when [raw_path] points to a credential, private key, keychain or bridge/agent secret."""
    if not isinstance(raw_path, str) or not raw_path or "\x00" in raw_path:
        return True
    normalized = raw_path.replace("\\", "/").lower()
    while "//" in normalized:
        normalized = normalized.replace("//", "/")
    if normalized in ("/dev", "/proc", "/sys") or normalized.startswith(("/dev/", "/proc/", "/sys/")):
        return True
    if any(needle in normalized for needle in (
        "/library/keychains/",
        "/data/misc/keystore",
        "/data/misc/keychain",
        "/.config/haipro-connect",
        "/.haipro-bridge",
        "/.config/gh",
        "/.docker/config.json",
        "/.codex/auth.json",
        "/haipro/connect/",
        "/haipro/remote-nodes.json",
    )):
        return True
    for seg in normalized.split("/"):
        if not seg:
            continue
        if seg in (".ssh", ".gnupg", ".aws", ".kube", ".t3", ".haipro-bridge", ".haipro-connect"):
            return True
        if seg == ".claude" or seg.startswith(".claude"):
            return True
        if seg == ".env" or seg.startswith(".env.") or seg.endswith(".env"):
            return True
        if seg in _FILE_SENSITIVE_BASENAMES:
            return True
        if seg.startswith(("id_rsa", "id_ed25519", "id_ecdsa", "id_dsa")):
            return True
        if seg.endswith(_FILE_SENSITIVE_EXTENSIONS):
            return True
    return False


def _looks_binary(sample):
    if b"\x00" in sample:
        return True
    try:
        sample.decode("utf-8")
        return False
    except UnicodeDecodeError:
        if len(sample) >= 8192:
            for trim in (1, 2, 3):
                try:
                    sample[:-trim].decode("utf-8")
                    return False
                except UnicodeDecodeError:
                    pass
        return True


def _infer_file_mime(name, sample):
    ext = os.path.splitext(name.lower())[1]
    if ext in _FILE_MIME_MAP:
        return _FILE_MIME_MAP[ext]
    if _looks_binary(sample):
        return "application/octet-stream"
    return "text/plain"


def _is_binary_mime(mime_type, sample):
    if not mime_type:
        return _looks_binary(sample)
    if mime_type.startswith("text/") or mime_type in _FILE_TEXT_MIMES:
        return False
    return True


def _decode_utf8_trimmed(raw, truncated):
    if not truncated:
        return raw.decode("utf-8", errors="replace")
    for trim in range(0, min(4, len(raw) + 1)):
        chunk = raw[: len(raw) - trim] if trim else raw
        try:
            return chunk.decode("utf-8")
        except UnicodeDecodeError:
            pass
    return raw.decode("utf-8", errors="replace")


def _forbidden_path_set(forbidden_paths=None):
    """Canonicalized set of runtime secret files (e.g. --secret-file / HAIPRO_NODE_SECRET_FILE) that files.read must refuse."""
    candidates = list(forbidden_paths or ())
    env_secret = os.environ.get("HAIPRO_NODE_SECRET_FILE")
    if env_secret:
        candidates.append(env_secret)
    out = set()
    for item in candidates:
        if not isinstance(item, str) or not item.strip():
            continue
        expanded = os.path.expanduser(item.strip())
        out.add(os.path.normpath(expanded))
        try:
            out.add(os.path.realpath(expanded))
        except OSError:
            pass
    return out


def _matches_forbidden(path, forbidden_set):
    if not forbidden_set or not path:
        return False
    norm = os.path.normpath(path)
    if norm in forbidden_set:
        return True
    try:
        return os.path.realpath(norm) in forbidden_set
    except OSError:
        return False


def _fd_realpath(fd):
    """Best-effort kernel-verified path of an open file descriptor (F_GETPATH on macOS, /proc/self/fd on Linux)."""
    if fcntl is not None and sys.platform == "darwin":
        f_getpath = getattr(fcntl, "F_GETPATH", 50)
        try:
            buf = fcntl.fcntl(fd, f_getpath, b"\x00" * 1024)
            path = buf.split(b"\x00", 1)[0].decode("utf-8", errors="surrogateescape")
            return path or None
        except OSError:
            return None
    proc_link = "/proc/self/fd/{}".format(fd)
    try:
        return os.readlink(proc_link)
    except OSError:
        return None


def _open_nofollow_path(resolved_path):
    """Open an already-resolved absolute path segment-by-segment with O_NOFOLLOW so no component can swap to a symlink."""
    parts = [part for part in resolved_path.split(os.sep) if part]
    if not parts:
        raise BridgeError("FILE_NOT_REGULAR")
    dir_flags = os.O_RDONLY | getattr(os, "O_DIRECTORY", 0)
    step_flags = dir_flags | getattr(os, "O_NOFOLLOW", 0)
    leaf_flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    dir_fd = None
    try:
        dir_fd = os.open(os.sep, dir_flags)
        for part in parts[:-1]:
            try:
                next_fd = os.open(part, step_flags, dir_fd=dir_fd)
            except OSError as error:
                if error.errno == errno.ELOOP:
                    raise BridgeError("FILE_PATH_FORBIDDEN", 403)
                if error.errno in (errno.ENOENT, errno.ENOTDIR):
                    raise BridgeError("FILE_NOT_FOUND", 404)
                if error.errno in (errno.EACCES, errno.EPERM):
                    raise BridgeError("FILE_NOT_READABLE", 403)
                raise BridgeError("FILE_READ_FAILED", 500)
            os.close(dir_fd)
            dir_fd = next_fd
        try:
            return os.open(parts[-1], leaf_flags, dir_fd=dir_fd)
        except OSError as error:
            if error.errno == errno.ELOOP:
                raise BridgeError("FILE_PATH_FORBIDDEN", 403)
            if error.errno == errno.ENOENT:
                raise BridgeError("FILE_NOT_FOUND", 404)
            if error.errno in (errno.EACCES, errno.EPERM):
                raise BridgeError("FILE_NOT_READABLE", 403)
            if error.errno == errno.EISDIR:
                raise BridgeError("FILE_NOT_REGULAR")
            raise BridgeError("FILE_READ_FAILED", 500)
    finally:
        if dir_fd is not None:
            os.close(dir_fd)


def read_safe_file(task_input, forbidden_paths=None):
    """Controlled read-only file preview ({path, maxBytes?}) for files.read."""
    if not isinstance(task_input, dict):
        raise BridgeError("INPUT_INVALID")
    if set(task_input.keys()) - {"path", "maxBytes"}:
        raise BridgeError("INPUT_INVALID")
    raw_path = task_input.get("path")
    if not isinstance(raw_path, str):
        raise BridgeError("FILE_PATH_INVALID")
    raw_path = raw_path.strip()
    if not raw_path or len(raw_path) > FILES_MAX_PATH or "\x00" in raw_path:
        raise BridgeError("FILE_PATH_INVALID")
    expanded = os.path.expanduser(raw_path)
    if not os.path.isabs(expanded):
        raise BridgeError("FILE_PATH_INVALID")
    forbidden_set = _forbidden_path_set(forbidden_paths)
    if is_sensitive_file_path(raw_path) or is_sensitive_file_path(expanded) or _matches_forbidden(expanded, forbidden_set):
        raise BridgeError("FILE_PATH_FORBIDDEN", 403)

    max_bytes = None
    if "maxBytes" in task_input and task_input["maxBytes"] is not None:
        raw_max = task_input["maxBytes"]
        if isinstance(raw_max, bool) or not isinstance(raw_max, int) or raw_max < 1 or raw_max > FILES_MAX_BINARY_BYTES:
            raise BridgeError("FILE_MAX_BYTES_INVALID")
        max_bytes = raw_max

    resolved = os.path.realpath(expanded)
    if is_sensitive_file_path(resolved) or _matches_forbidden(resolved, forbidden_set):
        raise BridgeError("FILE_PATH_FORBIDDEN", 403)

    fd = _open_nofollow_path(resolved)
    handle = None
    try:
        try:
            st = os.fstat(fd)
        except OSError:
            raise BridgeError("FILE_NOT_FOUND", 404)
        if not stat.S_ISREG(st.st_mode):
            raise BridgeError("FILE_NOT_REGULAR")
        fd_path = _fd_realpath(fd)
        if fd_path:
            if is_sensitive_file_path(fd_path) or is_sensitive_file_path(os.path.realpath(fd_path)) \
                    or _matches_forbidden(fd_path, forbidden_set):
                raise BridgeError("FILE_PATH_FORBIDDEN", 403)
            resolved = fd_path
        handle = os.fdopen(fd, "rb")
        fd = None  # Owned by handle now.
        size_bytes = int(st.st_size)
        try:
            sample = handle.read(8192)
        except PermissionError:
            raise BridgeError("FILE_NOT_READABLE", 403)
        except OSError:
            raise BridgeError("FILE_READ_FAILED", 500)

        name = os.path.basename(resolved)
        mime_type = _infer_file_mime(name, sample)
        binary = _is_binary_mime(mime_type, sample)
        hard_limit = FILES_MAX_BINARY_BYTES if binary else FILES_MAX_TEXT_BYTES
        if max_bytes is not None and max_bytes > hard_limit:
            raise BridgeError("FILE_MAX_BYTES_INVALID")
        if max_bytes is None and size_bytes > hard_limit:
            raise BridgeError("FILE_TOO_LARGE", 413)

        read_limit = min(max_bytes, hard_limit) if max_bytes is not None else hard_limit
        truncated = size_bytes > read_limit
        to_read = min(size_bytes, read_limit)
        if to_read <= len(sample):
            raw_bytes = sample[:to_read]
        else:
            try:
                raw_bytes = sample + handle.read(to_read - len(sample))
            except PermissionError:
                raise BridgeError("FILE_NOT_READABLE", 403)
            except OSError:
                raise BridgeError("FILE_READ_FAILED", 500)
    finally:
        if handle is not None:
            handle.close()
        elif fd is not None:
            os.close(fd)

    if binary:
        encoding = "base64"
        content = base64.b64encode(raw_bytes).decode("ascii")
    else:
        encoding = "utf-8"
        content = _decode_utf8_trimmed(raw_bytes, truncated)

    return {
        "ok": True,
        "path": resolved,
        "name": name,
        "mimeType": mime_type,
        "sizeBytes": size_bytes,
        "encoding": encoding,
        "content": content,
        "truncated": truncated,
    }


# ---------------------------------------------------------------- node

class Node:
    def __init__(self, node_id, secret, tasks, deliverer, notes_dir=None, commands=None, clock=time.time,
                 queue=None, templates=None, max_running=0, ota_reports_dir=None, delegate=None, labels=(), sessions=None, screen=None,
                 secret_file=None):
        if not NODE_ID.match(node_id or ""):
            raise BridgeError("NODE_ID_INVALID")
        unknown = [t for t in tasks if t not in TASKS and t not in DELEGATE_TASKS and t not in ADOPT_TASKS and t not in SESSION_TASKS
                   and t not in SCREEN_TASKS and t not in FILES_TASKS]
        if unknown:
            raise BridgeError("TASK_UNKNOWN:" + ",".join(unknown))
        if "command.run" in tasks and not commands:
            raise BridgeError("COMMANDS_REQUIRED")
        if "template.run" in tasks and not templates:
            raise BridgeError("TEMPLATES_REQUIRED")
        if getattr(deliverer, "mode", None) == "queue" and queue is None:
            raise BridgeError("QUEUE_REQUIRED")
        if any(t in DELEGATE_TASKS or t in ADOPT_TASKS for t in tasks) and delegate is None:
            raise BridgeError("DELEGATE_REQUIRED")
        if any(t in SESSION_TASKS for t in tasks) and (sessions is None or not sessions.available()):
            raise BridgeError("SESSION_PROVIDERS_REQUIRED")
        if "delegate.adopt" in tasks and (delegate is None or not delegate.sources):
            raise BridgeError("ADOPT_SOURCES_REQUIRED")
        # An "ask" runner with no way to answer would park every permission request until it times out.
        if delegate is not None and "delegate.answer" not in tasks and any(
                r.get("acpPermission") == "ask" for r in delegate.runners.values()):
            raise BridgeError("DELEGATE_ANSWER_REQUIRED")
        for task, key in SESSION_WRITE_ARGV.items():
            if task in tasks and not sessions.writable(task):
                raise BridgeError("SESSION_WRITE_PROVIDERS_REQUIRED:" + key)
        if any(t in SCREEN_TASKS for t in tasks) and screen is None:
            raise BridgeError("SCREEN_DRIVER_REQUIRED")
        self.node_id = node_id
        self.screen = screen
        self.sessions = sessions
        self.forbidden_paths = (secret_file,) if secret_file else ()
        self.delegate = delegate
        self.labels = list(labels)
        self.secret = secret
        self.tasks = tuple(tasks)
        self.deliverer = deliverer
        self.config = {"notes_dir": notes_dir, "commands": commands or {}, "templates": templates or {}, "ota_reports_dir": ota_reports_dir}
        self.queue = queue
        # template.run's optional cap on runs at once; None (max_running 0, the default) means no cap.
        self.running = threading.BoundedSemaphore(int(max_running)) if int(max_running or 0) > 0 else None
        self.clock = clock
        self.guard = ReplayGuard(clock)
        self.results = {}
        self.lock = threading.Lock()

    def health(self):
        health = {"ok": True, "node": self.node_id, "tasks": list(self.tasks), "version": VERSION,
                  "eventQueue": self.queue is not None, "templates": len(self.config["templates"])}
        if self.labels:
            health["labels"] = self.labels
        if self.delegate is not None:
            health["delegate"] = self.delegate.describe()
            if "capabilities.list" in self.tasks:
                health["capabilities"] = self.delegate.capability_summary()
            if "delegate.adopt" in self.tasks:
                health["adoptSources"] = sorted(self.delegate.sources)
        if self.sessions is not None and any(t in SESSION_TASKS for t in self.tasks):
            health["sessionProviders"] = self.sessions.describe()
            for task in SESSION_WRITE_ARGV:
                if task in self.tasks:
                    health.setdefault("sessionWriters", {})[task] = self.sessions.writable(task)
        if self.screen is not None and any(t in SCREEN_TASKS for t in self.tasks):
            health["screen"] = [t[len("screen."):] for t in self.tasks if t in SCREEN_TASKS]
        return health

    def check(self, headers, method, path, body):
        if headers.get("X-HaiPro-Node", self.node_id) != self.node_id:
            raise BridgeError("NODE_MISMATCH", 401)
        verify(self.secret, headers.get("X-HaiPro-Timestamp"), headers.get("X-HaiPro-Signature"), method, path, body, self.clock())

    def dispatch(self, headers, body, background=True):
        """Verify, validate and accept one task; returns (status, response)."""
        if len(body) > MAX_BODY_BYTES:
            raise BridgeError("BODY_TOO_LARGE", 413)
        self.check(headers, "POST", DISPATCH_PATH, body)
        try:
            request = json.loads(body.decode("utf-8"))
        except ValueError:
            raise BridgeError("BODY_INVALID")
        task_id, task, event_id = request.get("taskId", ""), request.get("task", ""), request.get("eventId", "")
        if not isinstance(task_id, str) or not TASK_ID.match(task_id) or event_id != task_id:
            raise BridgeError("TASK_ID_INVALID")
        if request.get("node", self.node_id) != self.node_id:
            raise BridgeError("NODE_MISMATCH", 401)
        if task not in self.tasks:
            raise BridgeError("TASK_NOT_ALLOWED", 403)
        task_input = request.get("input") or {}
        if not isinstance(task_input, dict):
            raise BridgeError("INPUT_INVALID")
        limited = task == "template.run"
        if limited:
            template_plan(self.config, task_input)  # Refuse a bad template or directory now, not in a receipt.
        if not self.guard.accept(event_id):
            return 200, {"accepted": True, "duplicate": True, "taskId": task_id}
        if task in DELEGATE_TASKS or task in ADOPT_TASKS:
            return 200, self.delegate_call(task_id, task, task_input)
        if task in SESSION_TASKS:
            return 200, self.sync_call(task_id, task, task_input, self.sessions.handle, "SESSIONS_ERROR")
        if task in SCREEN_TASKS:
            return 200, self.sync_call(task_id, task, task_input, self.screen_call, "SCREEN_ERROR")
        if task in FILES_TASKS:
            return 200, self.sync_call(task_id, task, task_input, self.files_call, "FILES_ERROR")
        limited = limited and self.running is not None
        if limited and not self.running.acquire(blocking=False):
            with self.guard.lock:
                self.guard.seen.pop(event_id, None)  # Let the phone retry the same task later.
            raise BridgeError("BUSY", 429)
        with self.lock:
            self.results[task_id] = {"taskId": task_id, "task": task, "status": "running", "acceptedAt": int(self.clock())}
        if limited:
            run = self.run

            def bounded(*args):
                try:
                    run(*args)
                finally:
                    self.running.release()
            target = bounded
        else:
            target = self.run
        if background:
            threading.Thread(target=target, args=(task_id, task, task_input), daemon=True).start()
        else:
            target(task_id, task, task_input)
        return 202, {"accepted": True, "taskId": task_id}

    def delegate_call(self, task_id, task, task_input):
        """A delegate.* request answered at once: the result is signed (method RESPONSE over the dispatch path)."""
        return self.sync_call(task_id, task, task_input, self.delegate.handle, "DELEGATE_ERROR")

    def sync_call(self, task_id, task, task_input, handler, failure_code):
        """A delegate.*, sessions.* or screen.* request answered at once, signed (method RESPONSE over the dispatch path) and bound to the request."""
        try:
            result = handler(task, task_input)
        except Exception as error:
            with self.guard.lock:
                self.guard.seen.pop(task_id, None)  # A refused call may be sent again.
            if isinstance(error, BridgeError):
                raise
            sys.stderr.write("{}: {}\n".format(task, type(error).__name__))
            raise BridgeError(failure_code, 500)
        payload = json.dumps({"node": self.node_id, "requestId": task_id, "task": task, "result": result},
                             separators=(",", ":"), ensure_ascii=False)
        timestamp = str(int(self.clock()))
        return {"accepted": True, "taskId": task_id, "result": {"payload": payload, "timestamp": timestamp,
                "signature": signature(self.secret, timestamp, RESPONSE_METHOD, DISPATCH_PATH, payload.encode("utf-8"))}}

    def screen_call(self, task, task_input):
        """screen.* through the driver; screen.info reports only the operations enabled with --tasks."""
        result = self.screen.handle(task, task_input)
        if task == "screen.info":
            result["capabilities"] = [op for op in result.get("capabilities", []) if "screen." + op in self.tasks]
        return result

    def files_call(self, task, task_input):
        """files.read: controlled read-only file preview for artifacts and phone-side file taps."""
        if task != "files.read":
            raise BridgeError("TASK_NOT_ALLOWED", 403)
        return read_safe_file(task_input, forbidden_paths=self.forbidden_paths)

    def run(self, task_id, task, task_input):
        try:
            outcome = TASKS[task](self.config, task_input)
            status = outcome.get("status", "completed")
            summary, data = outcome.get("summary", ""), outcome.get("data", {})
            if "output" in outcome:
                with self.lock:  # The full captured output stays on this machine (GET /v1/tasks/<id>).
                    self.results[task_id]["output"] = outcome["output"]
        except BridgeError as error:
            status, summary, data = "failed", error.code, {"error": error.code}
        except Exception as error:  # A task bug must still produce a receipt.
            status, summary, data = "failed", "TASK_ERROR", {"error": type(error).__name__}
        receipt = {"eventId": "rcpt-{}-{}".format(task_id, status), "kind": "receipt", "node": self.node_id,
                   "taskId": task_id, "status": status, "summary": clip(summary, 1000), "data": data}
        with self.lock:
            self.results[task_id].update({"status": status, "summary": receipt["summary"], "data": data, "finishedAt": int(self.clock())})
        try:
            if getattr(self.deliverer, "mode", None) == "queue":
                if len(event_body(receipt).encode("utf-8")) > MAX_EVENT_BYTES:
                    receipt["data"] = {"dataDropped": True}
                where = "queue:{}".format(self.queue.append(receipt)[0])
            else:
                where = self.deliverer.deliver(ingest_request(self.node_id, self.secret, receipt, self.clock()))
            with self.lock:
                self.results[task_id]["delivery"] = where if where != "none" else "none"
        except BridgeError as error:
            with self.lock:
                self.results[task_id]["delivery"] = "failed:" + error.code
        return receipt

    def events(self, headers, raw_path):
        """Signed page of the queue after a cursor; the whole answer is signed for the phone."""
        if self.queue is None:
            raise BridgeError("QUEUE_DISABLED", 404)
        self.check(headers, "GET", raw_path, b"")
        match = EVENTS_QUERY.match(raw_path.partition("?")[2])
        if not raw_path.startswith(EVENTS_PATH + "?") or not match:
            raise BridgeError("QUERY_INVALID")
        after, limit = int(match.group(1)), int(match.group(2) or 50)
        if not 1 <= limit <= MAX_PAGE:
            raise BridgeError("QUERY_INVALID")
        rows, head = self.queue.page(after, limit)
        now = self.clock()
        events = []
        for seq, body in rows:
            item = signed_body(self.node_id, self.secret, body, now)  # Signed at serve time: fresh inside the window.
            events.append({"seq": seq, "timestamp": item["timestamp"], "body": body, "signature": item["signature"]})
        next_cursor = events[-1]["seq"] if events else after
        payload = json.dumps({"node": self.node_id, "after": after, "events": events, "nextCursor": next_cursor, "head": head},
                             separators=(",", ":"), ensure_ascii=False)
        timestamp = str(int(now))
        return {"payload": payload, "timestamp": timestamp,
                "signature": signature(self.secret, timestamp, RESPONSE_METHOD, raw_path, payload.encode("utf-8"))}

    def delegate_stream_open(self, headers, raw_path):
        """Check one server-sent-events subscription to a native or T3-backed run's events; returns (taskId, after)."""
        if self.delegate is None or "delegate.events" not in self.tasks:
            raise BridgeError("TASK_NOT_ALLOWED", 403)
        self.check(headers, "GET", raw_path, b"")
        match = DELEGATE_STREAM_QUERY.match(raw_path.partition("?")[2])
        if not raw_path.startswith(DELEGATE_STREAM_PATH + "?") or not match:
            raise BridgeError("QUERY_INVALID")
        row = self.delegate.store.get(match.group(1))
        if row is None:
            raise BridgeError("DELEGATE_UNKNOWN", 404)
        if row["backend"] not in ("native", "t3"):
            raise BridgeError("DELEGATE_NOT_NATIVE", 409)
        return match.group(1), int(match.group(2))

    def delegate_stream(self, task_id, after, raw_path, seconds=DELEGATE_STREAM_SECONDS, ping=DELEGATE_STREAM_PING):
        """SSE frames for one subscription: each ``data`` is a signed answer (method RESPONSE over the request path).

        A frame carries a page of events after the last one sent; the stream ends after the run's ``done`` was sent
        (``event: end``) or after ``seconds`` (the phone reconnects with its last ``nextSeq``); comments keep it open.
        """
        deadline = time.monotonic() + seconds
        while True:
            left = deadline - time.monotonic()
            if left <= 0:
                yield b"event: end\ndata: {\"reason\":\"timeout\"}\n\n"
                return
            page = self.delegate.read_events(task_id, after, DELEGATE_EVENTS_PAGE, int(min(ping, left) * 1000))
            if page["events"] or page["done"]:
                payload = json.dumps({"node": self.node_id, "after": after, "result": page}, separators=(",", ":"), ensure_ascii=False)
                timestamp = str(int(self.clock()))
                frame = {"payload": payload, "timestamp": timestamp,
                         "signature": signature(self.secret, timestamp, RESPONSE_METHOD, raw_path, payload.encode("utf-8"))}
                yield "id: {}\nevent: delegate\ndata: {}\n\n".format(page["nextSeq"], json.dumps(frame, separators=(",", ":"))).encode("utf-8")
                after = page["nextSeq"]
                if page["done"]:
                    yield b"event: end\ndata: {\"reason\":\"done\"}\n\n"
                    return
            else:
                yield b": ping\n\n"

    def emit(self, headers, body):
        """One connector event from a local adapter into the queue (signed like every other call)."""
        if self.queue is None:
            raise BridgeError("QUEUE_DISABLED", 404)
        if len(body) > MAX_BODY_BYTES:
            raise BridgeError("BODY_TOO_LARGE", 413)
        self.check(headers, "POST", EMIT_PATH, body)
        try:
            request = json.loads(body.decode("utf-8"))
        except ValueError:
            raise BridgeError("BODY_INVALID")
        if not isinstance(request, dict) or set(request) - {"topic", "summary", "data", "eventId"}:
            raise BridgeError("BODY_INVALID")
        # Without an explicit ID, the ID comes from the request signature: a replayed request stays one event.
        event_id = request.get("eventId") or "evt-" + hashlib.sha256((headers.get("X-HaiPro-Signature") or "").encode("utf-8")).hexdigest()[:32]
        event = connector_event(self.node_id, str(request.get("topic", "")), str(request.get("summary", "")),
                                request.get("data", {}), event_id)
        seq, duplicate = self.queue.append(event)
        return {"queued": True, "seq": seq, "eventId": event["eventId"], "duplicate": duplicate}

    def status(self, headers, task_id):
        self.check(headers, "GET", "/v1/tasks/" + task_id, b"")
        with self.lock:
            result = self.results.get(task_id)
        if result is None:
            raise BridgeError("TASK_UNKNOWN", 404)
        return dict(result)


def make_handler(node):
    class Handler(http.server.BaseHTTPRequestHandler):
        server_version = "HaiProNodeBridge/1"
        sys_version = ""

        def log_message(self, fmt, *args):  # Never log headers or bodies (signatures, content).
            sys.stderr.write("{} {}\n".format(self.command, self.path.split("?")[0]))

        def reply(self, status, payload):
            data = json.dumps(payload).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def stream(self, task_id, after):
            self.close_connection = True
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("X-Accel-Buffering", "no")  # A reverse proxy must not hold frames back.
            self.end_headers()
            try:
                for frame in node.delegate_stream(task_id, after, self.path):
                    self.wfile.write(frame)
                    self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError):
                pass

        def do_GET(self):
            try:
                if self.path == "/health":
                    return self.reply(200, node.health())
                if self.path == EVENTS_PATH or self.path.startswith(EVENTS_PATH + "?"):
                    return self.reply(200, node.events(self.headers, self.path))
                if self.path.startswith(DELEGATE_STREAM_PATH + "?"):
                    return self.stream(*node.delegate_stream_open(self.headers, self.path))
                if self.path.startswith("/v1/tasks/"):
                    task_id = self.path[len("/v1/tasks/"):]
                    if not TASK_ID.match(task_id):
                        raise BridgeError("TASK_ID_INVALID")
                    return self.reply(200, node.status(self.headers, task_id))
                self.reply(404, {"error": "NOT_FOUND"})
            except BridgeError as error:
                self.reply(error.status, {"error": error.code})

        def do_POST(self):
            try:
                if self.path not in (DISPATCH_PATH, EMIT_PATH):
                    return self.reply(404, {"error": "NOT_FOUND"})
                length = int(self.headers.get("Content-Length") or 0)
                if length <= 0 or length > MAX_BODY_BYTES:
                    raise BridgeError("BODY_TOO_LARGE", 413)
                body = self.rfile.read(length)
                if self.path == EMIT_PATH:
                    return self.reply(200, node.emit(self.headers, body))
                status, payload = node.dispatch(self.headers, body)
                self.reply(status, payload)
            except BridgeError as error:
                self.reply(error.status, {"error": error.code})
            except ValueError:
                self.reply(400, {"error": "BAD_REQUEST"})

    return Handler


# ---------------------------------------------------------------- CLI

def build_parser():
    parser = argparse.ArgumentParser(description="HaiPro OS reference node bridge")
    parser.add_argument("--node-id", default=os.environ.get("HAIPRO_NODE_ID", ""), help="this node's ID as configured on the phone")
    parser.add_argument("--secret-file", default=os.environ.get("HAIPRO_NODE_SECRET_FILE"), help="owner-only file with the shared secret")
    commands = parser.add_subparsers(dest="command", required=True)
    serve = commands.add_parser("serve", help="run the HTTP bridge")
    serve.add_argument("--bind", default="127.0.0.1", help="listen address (default 127.0.0.1: the loopback target of a taku-connect daemon or a TLS proxy)")
    serve.add_argument("--port", type=int, default=8787)
    serve.add_argument("--tasks", default="echo,system.status", help="comma-separated allowlist from: " + ", ".join(BUILTIN_TASKS))
    serve.add_argument("--notes-dir", help="root folder for notes.search (read-only)")
    serve.add_argument("--commands-file", help="JSON {name: [absolute argv]} for command.run")
    serve.add_argument("--templates-file", help="owner's local JSON task templates for template.run (keep it out of any repository)")
    serve.add_argument("--max-running", type=int, default=0,
                       help="optional cap on template.run tasks at once; 0 (the default) means no cap")
    serve.add_argument("--labels", default="", help="comma-separated labels the phone shows for this node (for example always-on,gpu)")
    serve.add_argument("--allowed-roots", action="append", default=[],
                       help="optional default starting directories for delegate.start (repeat or separate with '{}'); "
                            "only enforced as a hard allowlist when --strict-allowed-roots is also passed".format(os.pathsep))
    serve.add_argument("--strict-allowed-roots", action="store_true", default=False,
                       help="enforce --allowed-roots as a hard working-directory allowlist for delegate.start / delegate.adopt")
    serve.add_argument("--delegate-runners-file", help="owner's local JSON agent runner templates for delegate.start (keep it out of any repository)")
    serve.add_argument("--delegate-t3-file",
                       help="owner-only (0600) JSON of this Mac's T3 Server for delegate.start backend t3/auto (keep it out of any repository)")
    serve.add_argument("--session-providers-file",
                       help="owner-only (0600) JSON of session sources for sessions.list / read / send / stop (keep it out of any repository)")
    serve.add_argument("--session-sources", default="",
                       help="built-in read-only conversation scanners for sessions.list / sessions.read and delegate.adopt, "
                            "comma-separated from: " + ", ".join(SESSION_SOURCES) + " (default none)")
    serve.add_argument("--claude-projects-dir", help="Claude Code transcripts for --session-sources claude (default ~/.claude/projects)")
    serve.add_argument("--codex-sessions-dir", help="Codex rollouts for --session-sources codex (default ~/.codex/sessions)")
    serve.add_argument("--t3-state-db", help="T3 Code state database for --session-sources t3 and for mirroring T3-backed delegated runs' activity, opened read-only (default ~/.t3/userdata/statev2.sqlite)")
    serve.add_argument("--node-label", default="", help="this Mac's name in session rows (default the node ID)")
    serve.add_argument("--delegate-max-running", type=int, default=0,
                       help="optional cap on delegated agent runs at once (CLI, T3 and native together); 0 (the default) means no cap")
    serve.add_argument("--delegate-worktrees-root",
                       help="owner-only folder for isolated git worktrees of native runs (default <state-dir>/delegate-worktrees)")
    serve.add_argument("--deliver", choices=("queue", "outbox", "adb", "none"), default="queue",
                       help="where receipts go (default queue: the phone pulls them with remote/events/poll)")
    serve.add_argument("--state-dir", default=os.path.join(os.path.expanduser("~"), ".haipro-bridge"),
                       help="owner-only directory for the durable event queue (events.sqlite3)")
    serve.add_argument("--ota-reports-dir", help="where ota.report writes the phone's hot-update results (default <state-dir>/ota-reports)")
    serve.add_argument("--events-retain", type=int, default=10_000, help="events kept in the queue (oldest pruned)")
    serve.add_argument("--outbox-dir", default=os.path.join(os.path.expanduser("~"), ".haipro-bridge", "outbox"))
    serve.add_argument("--adb-serial", help="adb device serial for --deliver adb")
    push = commands.add_parser("push", help="send one signed connector event to the phone")
    push.add_argument("--topic", required=True)
    push.add_argument("--summary", default="")
    push.add_argument("--data", default="{}", help="JSON object attached to the event")
    push.add_argument("--event-id", help="stable ID for idempotent retries (default: random)")
    push.add_argument("--adb-serial")
    push.add_argument("--print", action="store_true", help="print the adb command instead of running it")
    emit = commands.add_parser("emit", help="queue one connector event on the running bridge (for local adapter scripts)")
    emit.add_argument("--topic", required=True)
    emit.add_argument("--summary", default="")
    emit.add_argument("--data", default="{}", help="JSON object attached to the event")
    emit.add_argument("--event-id", help="stable ID for idempotent retries (default: derived from the request)")
    emit.add_argument("--bridge-url", default="http://127.0.0.1:8787", help="the local bridge (default http://127.0.0.1:8787)")
    ambient = commands.add_parser("ambient", help="queue one ambient perception event (topic ambient.event) for the phone's single chat")
    ambient.add_argument("--source", default="mac_bridge", help="wechat, lark, quota, compute, task, mac_bridge, ... (default mac_bridge)")
    ambient.add_argument("--category", default="")
    ambient.add_argument("--sender", default="")
    ambient.add_argument("--channel", default="")
    ambient.add_argument("--title", default="")
    ambient.add_argument("--summary", default="")
    ambient.add_argument("--priority", choices=AMBIENT_PRIORITIES, default="normal")
    ambient.add_argument("--dedupe-key", help="stable key: repeats inside the phone's dedupe window merge into one event")
    ambient.add_argument("--metadata", default="{}", help="JSON object of up to 16 scalar values")
    ambient.add_argument("--event-id", help="stable ID for idempotent retries (default: derived from the request)")
    ambient.add_argument("--bridge-url", default="http://127.0.0.1:8787", help="the local bridge (default http://127.0.0.1:8787)")
    chat_send = commands.add_parser("chat-send", help="queue one signed direct chat message (topic chat.send) to the phone's main chat or a Bot")
    chat_send.add_argument("--text", required=True, help="message body (up to {} chars)".format(CHAT_SEND_MAX_TEXT))
    chat_send.add_argument("--target", default="main", help="main, project:<id-or-name>, or conversation:<id> (default main)")
    chat_send.add_argument("--sender", default="", help="optional sender label (for example Kairos)")
    chat_send.add_argument("--event-id", help="stable ID for idempotent retries (default: derived from the request)")
    chat_send.add_argument("--bridge-url", default="http://127.0.0.1:8787", help="the local bridge (default http://127.0.0.1:8787)")
    flush = commands.add_parser("flush", help="push receipts waiting in the outbox over adb")
    flush.add_argument("--outbox-dir", default=os.path.join(os.path.expanduser("~"), ".haipro-bridge", "outbox"))
    flush.add_argument("--adb-serial")
    commands.add_parser("gen-secret", help="print a new random 64-hex-character secret")
    return parser


def connector_event(node_id, topic, summary, data, event_id=None):
    if not TOPIC.match(topic):
        raise BridgeError("TOPIC_INVALID")
    if not isinstance(data, dict):
        raise BridgeError("DATA_INVALID")
    event_id = event_id or "evt-" + uuid.uuid4().hex
    if not EVENT_ID.match(event_id):
        raise BridgeError("EVENT_ID_INVALID")
    return {"eventId": event_id, "kind": "event", "node": node_id, "topic": topic, "summary": clip(summary, 1000), "data": data}


AMBIENT_TOPIC = "ambient.event"
AMBIENT_PRIORITIES = ("low", "normal", "high", "urgent")
AMBIENT_SOURCE = re.compile(r"[a-z][a-z0-9_]{1,31}\Z")
AMBIENT_METADATA_KEY = re.compile(r"[A-Za-z][A-Za-z0-9_]{0,31}\Z")

CHAT_SEND_TOPIC = "chat.send"
CHAT_SEND_MAX_TEXT = 8000
CHAT_SEND_MAX_SENDER = 80
CHAT_SEND_MAX_TARGET = 128
CHAT_SEND_CONVERSATION = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,127}\Z")


def chat_send_data(text, target="main", sender=""):
    """The `data` of a ``chat.send`` direct message event for the phone's main chat or a Bot."""
    if not isinstance(text, str) or not text.strip():
        raise BridgeError("CHAT_TEXT_EMPTY")
    if len(text) > CHAT_SEND_MAX_TEXT:
        raise BridgeError("CHAT_TEXT_TOO_LONG")
    if not isinstance(target, str):
        raise BridgeError("CHAT_TARGET_INVALID")
    target = target.strip() or "main"
    if len(target) > CHAT_SEND_MAX_TARGET or any(ord(ch) < 32 or ord(ch) == 127 for ch in target):
        raise BridgeError("CHAT_TARGET_INVALID")
    if target == "main":
        pass
    elif target.startswith("project:"):
        ref = target[len("project:"):].strip()
        if not ref:
            raise BridgeError("CHAT_TARGET_INVALID")
        target = "project:" + ref
    elif target.startswith("conversation:"):
        conv_id = target[len("conversation:"):].strip()
        if not conv_id or not CHAT_SEND_CONVERSATION.match(conv_id):
            raise BridgeError("CHAT_TARGET_INVALID")
        target = "conversation:" + conv_id
    else:
        raise BridgeError("CHAT_TARGET_INVALID")
    if not isinstance(sender, str):
        raise BridgeError("CHAT_SENDER_INVALID")
    sender_clean = re.sub(r"[\x00-\x1f\x7f]+", " ", sender).strip()
    if len(sender_clean) > CHAT_SEND_MAX_SENDER:
        raise BridgeError("CHAT_SENDER_INVALID")
    data = {"text": text, "target": target}
    if sender_clean:
        data["sender"] = sender_clean
    return data


def ambient_data(source="mac_bridge", category="", sender="", channel="", title="", summary="", priority="normal",
                 dedupe_key=None, metadata=None):
    """The `data` of an ``ambient.event``: the phone's standard perception fields, checked the way the phone checks them."""
    if not AMBIENT_SOURCE.match(source or "") or source == "ambient":
        raise BridgeError("AMBIENT_SOURCE_INVALID")
    if priority not in AMBIENT_PRIORITIES:
        raise BridgeError("AMBIENT_PRIORITY_INVALID")
    if not (title or "").strip() and not (summary or "").strip():
        raise BridgeError("AMBIENT_EVENT_EMPTY")
    data = {"source": source, "priority": priority}
    for key, value, limit in (("category", category, 64), ("sender", sender, 120), ("channel", channel, 120),
                              ("title", title, 200), ("summary", summary, 1000)):
        if value:
            data[key] = clip(value, limit)
    if dedupe_key:
        if len(dedupe_key) > 200 or not re.fullmatch(r"[\x21-\x7e]+", dedupe_key):
            raise BridgeError("AMBIENT_DEDUPE_KEY_INVALID")
        data["dedupeKey"] = dedupe_key
    metadata = metadata or {}
    if not isinstance(metadata, dict) or len(metadata) > 16 or any(
            not AMBIENT_METADATA_KEY.match(str(k)) or isinstance(v, (dict, list)) or v is None for k, v in metadata.items()):
        raise BridgeError("AMBIENT_METADATA_INVALID")
    if metadata:
        data["metadata"] = metadata
    return data


def emit_request(node_id, secret, topic, summary, data, event_id=None, now=None):
    """(body, headers) for POST /v1/events/emit; validated locally first."""
    connector_event(node_id, topic, summary, data, event_id or "evt-placeholder")
    request = {"topic": topic, "summary": summary, "data": data}
    if event_id:
        request["eventId"] = event_id
    body = json.dumps(request, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    timestamp = str(int(time.time() if now is None else now))
    return body, {"Content-Type": "application/json", "X-HaiPro-Node": node_id, "X-HaiPro-Timestamp": timestamp,
                  "X-HaiPro-Signature": signature(secret, timestamp, "POST", EMIT_PATH, body)}


def post_emit(url, body, headers, opener=urllib.request.urlopen):
    if not re.fullmatch(r"https?://[A-Za-z0-9.\-\[\]:]+", url):
        raise BridgeError("BRIDGE_URL_INVALID")
    request = urllib.request.Request(url + EMIT_PATH, data=body, headers=headers, method="POST")
    try:
        with opener(request, timeout=10) as response:
            return json.loads(response.read(65536).decode("utf-8"))
    except urllib.error.HTTPError as error:
        try:
            code = json.loads(error.read(4096).decode("utf-8")).get("error", "HTTP_{}".format(error.code))
        except ValueError:
            code = "HTTP_{}".format(error.code)
        finally:
            error.close()
        raise BridgeError(code, error.code)
    except OSError:
        raise BridgeError("BRIDGE_UNREACHABLE", 502)


def main(argv=None):
    args = build_parser().parse_args(argv)
    if args.command == "gen-secret":
        print(secrets.token_hex(32))
        return 0
    try:
        if not NODE_ID.match(args.node_id or ""):
            raise BridgeError("NODE_ID_INVALID")
        secret = load_secret(args.secret_file)
        if args.command == "push":
            request = ingest_request(args.node_id, secret, connector_event(args.node_id, args.topic, args.summary, json.loads(args.data), args.event_id))
            command = adb_command(request, args.adb_serial)
            if args.print:
                print(" ".join(shlex.quote(part) for part in command))
                return 0
            Deliverer("adb", serial=args.adb_serial).deliver(request)
            print("delivered " + json.loads(request["body"])["eventId"])
            return 0
        if args.command == "emit":
            body, headers = emit_request(args.node_id, secret, args.topic, args.summary, json.loads(args.data), args.event_id)
            result = post_emit(args.bridge_url.rstrip("/"), body, headers)
            print("queued {} as seq {}{}".format(result.get("eventId"), result.get("seq"), " (duplicate)" if result.get("duplicate") else ""))
            return 0
        if args.command == "ambient":
            data = ambient_data(args.source, args.category, args.sender, args.channel, args.title, args.summary, args.priority,
                                args.dedupe_key, json.loads(args.metadata))
            body, headers = emit_request(args.node_id, secret, AMBIENT_TOPIC, data.get("summary", data.get("title", "")), data, args.event_id)
            result = post_emit(args.bridge_url.rstrip("/"), body, headers)
            print("queued {} as seq {}{}".format(result.get("eventId"), result.get("seq"), " (duplicate)" if result.get("duplicate") else ""))
            return 0
        if args.command == "chat-send":
            data = chat_send_data(args.text, args.target, args.sender)
            body, headers = emit_request(args.node_id, secret, CHAT_SEND_TOPIC, clip(data["text"].strip(), 200), data, args.event_id)
            result = post_emit(args.bridge_url.rstrip("/"), body, headers)
            print("queued {} as seq {}{}".format(result.get("eventId"), result.get("seq"), " (duplicate)" if result.get("duplicate") else ""))
            return 0
        if args.command == "flush":
            outbox = pathlib.Path(args.outbox_dir)
            deliverer = Deliverer("adb", serial=args.adb_serial)
            for path in sorted(outbox.glob("*.json")):
                deliverer.deliver(json.loads(path.read_text(encoding="utf-8")))
                path.unlink()
                print("delivered " + path.stem)
            return 0
        tasks = [t.strip() for t in args.tasks.split(",") if t.strip()]
        queue = EventQueue(os.path.join(args.state_dir, "events.sqlite3"), args.events_retain)
        labels = parse_labels(args.labels)
        delegate = None
        if any(t in DELEGATE_TASKS or t in ADOPT_TASKS for t in tasks):
            runners = load_runners(args.delegate_runners_file)
            worktrees = None
            if native is not None and any(r.get("stream") for r in runners.values()):
                try:
                    worktrees = native.WorktreeManager(os.path.abspath(os.path.expanduser(
                        args.delegate_worktrees_root or os.path.join(args.state_dir, "delegate-worktrees"))))
                except native.NativeError as error:
                    if args.delegate_worktrees_root:  # Asked for explicitly: a bad folder stops the start.
                        raise BridgeError(error.code)
                    sys.stderr.write("native worktrees off: {}\n".format(error.code))
            delegate = DelegateExecutor(args.node_id, DelegateStore(os.path.join(args.state_dir, "delegate.sqlite3")), queue,
                                        runners, parse_roots(args.allowed_roots),
                                        os.path.join(args.state_dir, "delegate-logs"), args.delegate_max_running, labels=labels,
                                        t3=load_t3_config(args.delegate_t3_file), worktrees=worktrees,
                                        t3_state_db=args.t3_state_db, strict_allowed_roots=args.strict_allowed_roots)
        source_names = [n.strip() for n in args.session_sources.split(",") if n.strip()]
        if any(n not in SESSION_SOURCES for n in source_names) or len(set(source_names)) != len(source_names):
            raise BridgeError("SESSION_SOURCES_INVALID")
        if source_names and scanners is None:
            raise BridgeError("SESSION_SOURCES_UNAVAILABLE")
        sources = scanners.make_sources(source_names, args.claude_projects_dir, args.codex_sessions_dir, args.t3_state_db) if source_names else {}
        if delegate is not None:
            delegate.sources = sources
        sessions = None
        if any(t in SESSION_TASKS for t in tasks):
            # Built-in sources alone are enough to list and read; a providers file adds the owner's own commands.
            providers = load_session_providers(args.session_providers_file) if args.session_providers_file or not sources else {}
            sessions = SessionReader(providers, sources=sources, adoptions=delegate.store if delegate is not None else None,
                                     node_id=args.node_id, node_label=args.node_label)
        if any(t in SCREEN_TASKS for t in tasks):
            backend = AndroidScreenBackend() if (platform.system() != "Darwin" and os.path.exists(AndroidScreenBackend.SCREENCAP)) else _mac_screen_backend()
            screen = ScreenDriver(backend)
        else:
            screen = None
        node = Node(args.node_id, secret, tasks, Deliverer(args.deliver, args.outbox_dir, args.adb_serial),
                    notes_dir=args.notes_dir, commands=load_commands(args.commands_file), queue=queue,
                    templates=load_templates(args.templates_file) if "template.run" in tasks else {}, max_running=args.max_running,
                    ota_reports_dir=args.ota_reports_dir or os.path.join(args.state_dir, "ota-reports"), delegate=delegate, labels=labels, sessions=sessions, screen=screen,
                    secret_file=args.secret_file)
        server = http.server.ThreadingHTTPServer((args.bind, args.port), make_handler(node))
        if args.bind not in ("127.0.0.1", "::1", "localhost"):
            sys.stderr.write("warning: listening on {} (not loopback); put TLS in front of it\n".format(args.bind))
        sys.stderr.write("HaiPro node bridge '{}' on {}:{} tasks={} templates={} runners={} t3={} session-providers={}\n".format(
            node.node_id, args.bind, args.port, ",".join(node.tasks), ",".join(sorted(node.config["templates"])) or "-",
            ",".join(sorted(delegate.runners)) if delegate and delegate.runners else "-",
            delegate.t3["transport"] if delegate and delegate.t3 else "-", ",".join(sessions.describe()) if sessions else "-"))
        server.serve_forever()
        return 0
    except BridgeError as error:
        sys.stderr.write("error: {}\n".format(error.code))
        return 2


if __name__ == "__main__":
    sys.exit(main())

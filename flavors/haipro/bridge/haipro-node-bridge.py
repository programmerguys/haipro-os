#!/usr/bin/env python3
"""HaiPro OS reference node bridge (Python standard library only).

Runs on a machine the phone owner controls (a Mac mini, a Linux box) and lets
the phone's broker hand it small asynchronous tasks:

* ``GET  /health``               liveness and the enabled task names (no secrets).
* ``POST /v1/tasks/dispatch``    HMAC-verified task from the phone; answers 202
                                 at once and runs the task in the background.
* ``GET  /v1/tasks/<taskId>``    signed status/result read for polling.

Every finished task produces a signed receipt for the phone's ``remote/ingest``
call. Receipts are delivered over ``adb`` (``--deliver adb``) or written to an
owner-only outbox directory (``--deliver outbox``, the default) for later push.

Signature scheme, identical to ``RemoteNodeBridge.java`` on the phone::

    canonical = "v1\\n" + timestamp + "\\n" + METHOD + "\\n" + path + "\\n" + sha256hex(body)
    X-HaiPro-Signature: v1=<hex(HMAC-SHA256(secret, canonical))>
    X-HaiPro-Timestamp: <unix seconds>   (accepted within +/- 300 s)

Each ``eventId`` is accepted once (replay guard kept past the time window).

Safety boundary: only the tasks named with ``--tasks`` run, all of them read-only:
``echo``, ``system.status``, ``notes.search`` (inside ``--notes-dir`` only) and
``command.run`` (only operator-defined argv lists from ``--commands-file``; no
shell, no caller-supplied arguments, bounded time and output).

The shared secret is read from ``--secret-file`` (must be owner-only) or the
``HAIPRO_NODE_SECRET`` environment variable. It is never logged, never sent and
never written by this program.
"""
import argparse
import hashlib
import hmac
import http.server
import json
import os
import pathlib
import platform
import re
import secrets
import shlex
import shutil
import stat
import subprocess
import sys
import threading
import time
import uuid

VERSION = 1
SKEW_SECONDS = 300
SEEN_RETAIN_SECONDS = 2 * SKEW_SECONDS + 60
MIN_SECRET_CHARS = 32
MAX_BODY_BYTES = 65536
MAX_RESULT_CHARS = 4000
DISPATCH_PATH = "/v1/tasks/dispatch"
INGEST_PATH = "/v1/ingest"
OPEN_ACCESS_URI = "content://org.agentos.assistant.open-access"
NODE_ID = re.compile(r"[a-z0-9][a-z0-9_-]{0,31}\Z")
TASK_NAME = re.compile(r"[a-z][a-z0-9_.-]{0,63}\Z")
TASK_ID = re.compile(r"rt_[0-9a-f]{24}\Z")
EVENT_ID = re.compile(r"[A-Za-z0-9_.:-]{8,128}\Z")
TOPIC = re.compile(r"[a-z][a-z0-9_.-]{0,63}\Z")
BUILTIN_TASKS = ("echo", "system.status", "notes.search", "command.run")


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


TASKS = {"echo": task_echo, "system.status": task_system_status, "notes.search": task_notes_search, "command.run": task_command_run}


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


# ---------------------------------------------------------------- receipts and delivery

def ingest_request(node_id, secret, event, now=None):
    """The `remote/ingest` argument for one event: the exact signed body plus its headers."""
    body = json.dumps(event, separators=(",", ":"), ensure_ascii=False)
    timestamp = str(int(time.time() if now is None else now))
    return {"nodeId": node_id, "timestamp": timestamp, "body": body,
            "signature": signature(secret, timestamp, "POST", INGEST_PATH, body.encode("utf-8"))}


def adb_command(request, serial=None, adb="adb"):
    """argv that relays one ingest request to the phone through the open-access provider."""
    remote = "content call --uri {} --method remote/ingest --arg {}".format(
        OPEN_ACCESS_URI, shlex.quote(json.dumps(request, separators=(",", ":"), ensure_ascii=False)))
    argv = [adb]
    if serial:
        argv += ["-s", serial]
    return argv + ["shell", remote]


class Deliverer:
    def __init__(self, mode="outbox", outbox=None, serial=None, runner=subprocess.run):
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


# ---------------------------------------------------------------- node

class Node:
    def __init__(self, node_id, secret, tasks, deliverer, notes_dir=None, commands=None, clock=time.time):
        if not NODE_ID.match(node_id or ""):
            raise BridgeError("NODE_ID_INVALID")
        unknown = [t for t in tasks if t not in TASKS]
        if unknown:
            raise BridgeError("TASK_UNKNOWN:" + ",".join(unknown))
        if "command.run" in tasks and not commands:
            raise BridgeError("COMMANDS_REQUIRED")
        self.node_id = node_id
        self.secret = secret
        self.tasks = tuple(tasks)
        self.deliverer = deliverer
        self.config = {"notes_dir": notes_dir, "commands": commands or {}}
        self.clock = clock
        self.guard = ReplayGuard(clock)
        self.results = {}
        self.lock = threading.Lock()

    def health(self):
        return {"ok": True, "node": self.node_id, "tasks": list(self.tasks), "version": VERSION}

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
        if not self.guard.accept(event_id):
            return 200, {"accepted": True, "duplicate": True, "taskId": task_id}
        with self.lock:
            self.results[task_id] = {"taskId": task_id, "task": task, "status": "running", "acceptedAt": int(self.clock())}
        if background:
            threading.Thread(target=self.run, args=(task_id, task, task_input), daemon=True).start()
        else:
            self.run(task_id, task, task_input)
        return 202, {"accepted": True, "taskId": task_id}

    def run(self, task_id, task, task_input):
        try:
            outcome = TASKS[task](self.config, task_input)
            status = outcome.get("status", "completed")
            summary, data = outcome.get("summary", ""), outcome.get("data", {})
        except BridgeError as error:
            status, summary, data = "failed", error.code, {"error": error.code}
        except Exception as error:  # A task bug must still produce a receipt.
            status, summary, data = "failed", "TASK_ERROR", {"error": type(error).__name__}
        receipt = {"eventId": "rcpt-{}-{}".format(task_id, status), "kind": "receipt", "node": self.node_id,
                   "taskId": task_id, "status": status, "summary": clip(summary, 1000), "data": data}
        with self.lock:
            self.results[task_id].update({"status": status, "summary": receipt["summary"], "data": data, "finishedAt": int(self.clock())})
        try:
            where = self.deliverer.deliver(ingest_request(self.node_id, self.secret, receipt, self.clock()))
            with self.lock:
                self.results[task_id]["delivery"] = where if where != "none" else "none"
        except BridgeError as error:
            with self.lock:
                self.results[task_id]["delivery"] = "failed:" + error.code
        return receipt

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

        def do_GET(self):
            try:
                if self.path == "/health":
                    return self.reply(200, node.health())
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
                if self.path != DISPATCH_PATH:
                    return self.reply(404, {"error": "NOT_FOUND"})
                length = int(self.headers.get("Content-Length") or 0)
                if length <= 0 or length > MAX_BODY_BYTES:
                    raise BridgeError("BODY_TOO_LARGE", 413)
                status, payload = node.dispatch(self.headers, self.rfile.read(length))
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
    serve.add_argument("--bind", default="localhost", help="listen address (default localhost; front it with TLS or a private overlay network)")
    serve.add_argument("--port", type=int, default=8787)
    serve.add_argument("--tasks", default="echo,system.status", help="comma-separated allowlist from: " + ", ".join(BUILTIN_TASKS))
    serve.add_argument("--notes-dir", help="root folder for notes.search (read-only)")
    serve.add_argument("--commands-file", help="JSON {name: [absolute argv]} for command.run")
    serve.add_argument("--deliver", choices=("outbox", "adb", "none"), default="outbox")
    serve.add_argument("--outbox-dir", default=os.path.join(os.path.expanduser("~"), ".haipro-bridge", "outbox"))
    serve.add_argument("--adb-serial", help="adb device serial for --deliver adb")
    push = commands.add_parser("push", help="send one signed connector event to the phone")
    push.add_argument("--topic", required=True)
    push.add_argument("--summary", default="")
    push.add_argument("--data", default="{}", help="JSON object attached to the event")
    push.add_argument("--event-id", help="stable ID for idempotent retries (default: random)")
    push.add_argument("--adb-serial")
    push.add_argument("--print", action="store_true", help="print the adb command instead of running it")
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
        if args.command == "flush":
            outbox = pathlib.Path(args.outbox_dir)
            deliverer = Deliverer("adb", serial=args.adb_serial)
            for path in sorted(outbox.glob("*.json")):
                deliverer.deliver(json.loads(path.read_text(encoding="utf-8")))
                path.unlink()
                print("delivered " + path.stem)
            return 0
        tasks = [t.strip() for t in args.tasks.split(",") if t.strip()]
        node = Node(args.node_id, secret, tasks, Deliverer(args.deliver, args.outbox_dir, args.adb_serial),
                    notes_dir=args.notes_dir, commands=load_commands(args.commands_file))
        server = http.server.ThreadingHTTPServer((args.bind, args.port), make_handler(node))
        sys.stderr.write("HaiPro node bridge '{}' on {}:{} tasks={}\n".format(node.node_id, args.bind, args.port, ",".join(node.tasks)))
        server.serve_forever()
        return 0
    except BridgeError as error:
        sys.stderr.write("error: {}\n".format(error.code))
        return 2


if __name__ == "__main__":
    sys.exit(main())

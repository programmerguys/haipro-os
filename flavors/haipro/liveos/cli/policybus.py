# SPDX-License-Identifier: Apache-2.0
"""`haipro live policybus …`: drive the phone's Live Policy Bus (Live-OS PR A3) from the Mac.

    haipro live policybus put TABLE.json [--trial-mode auto|pin] [--trial-ms MS] [--note TEXT] [--via socket|inbox]
    haipro live policybus status [--id ID]
    haipro live policybus list
    haipro live policybus revert --id ID [--to SEQ]
    haipro live policybus reset --id ID
    haipro live policybus trace --id ID [--host HOST] [--limit N]
    haipro live policybus replay --id ID --table CANDIDATE.json [--host HOST]

Two ways in, both over adb and a root shell (direct when `adb shell` is uid 0, else `su 0`):

* ``--via socket`` (default): the broker's ``taku-agent-native`` socket, through
  ``app_process … org.agentos.lab.LivePolicyActions$Client <base64 request>`` with the broker's own jar (read from
  the running TaskBroker's ``CLASSPATH``, else ``/system_ext/framework/agentos-task-broker.jar``, or ``--broker-jar``).
  A shell-uid caller cannot use the ``haipro`` op, which is why this does not use ``adb forward``.
* ``--via inbox`` (``put`` only): the table is pushed atomically into ``<runtime>/haipro/policy/inbox/`` (same owner
  and label as the inbox, then one rename) and the answer is read back from ``inbox/.results/<name>.json``. Trial
  settings travel in the table's ``bus.trial`` section, which the bus honours when no override is given.

Output is the bus's JSON on stdout. Exit codes: 0 ok, 1 the bus refused (its stable ``POLICY_*`` code is printed on
stderr), 2 usage, adb or device trouble.
"""

from __future__ import annotations

import argparse
import base64
import json
import pathlib
import shlex
import subprocess
import sys
import tempfile
import time
import uuid
from typing import Callable, Optional, Sequence

from . import _adb

Runner = Callable[..., subprocess.CompletedProcess]

RUNTIME = "/data/local/agentos/runtime/haipro"
POLICY_DIR = RUNTIME + "/policy"
INBOX = POLICY_DIR + "/inbox"
DEFAULT_BROKER_JAR = "/system_ext/framework/agentos-task-broker.jar"
CLIENT_CLASS = "org.agentos.lab.LivePolicyActions$Client"
MAX_TABLE_BYTES = 64 * 1024
TRIAL_MODES = ("auto", "pin")


class BusRefused(RuntimeError):
    """The bus answered with a refusal; ``code`` is its stable POLICY_* code."""

    def __init__(self, code: str, message: str, answer: Optional[dict] = None) -> None:
        super().__init__(message)
        self.code = code
        self.answer = answer


def _code_of(message: str) -> str:
    head = (message or "").split(":", 1)[0].strip()
    return head if head and head.replace("_", "").isalnum() and head.upper() == head else "POLICY_BUS_FAILED"


def read_table(path: str) -> str:
    """The table file's text, checked to be one JSON object of at most 64 KB (the bus checks the rest)."""
    p = pathlib.Path(path)
    try:
        raw = p.read_bytes()
    except OSError as exc:
        raise _adb.AdbError("TABLE_UNREADABLE", f"{path}: {exc}") from exc
    if len(raw) > MAX_TABLE_BYTES:
        raise _adb.AdbError("POLICY_TOO_LARGE", f"{path}: {len(raw)} bytes > {MAX_TABLE_BYTES}")
    try:
        text = raw.decode("utf-8")
        data = json.loads(text)
    except (UnicodeDecodeError, ValueError) as exc:
        raise _adb.AdbError("POLICY_JSON_INVALID", f"{path}: {exc}") from exc
    if not isinstance(data, dict):
        raise _adb.AdbError("POLICY_JSON_INVALID", f"{path}: not a JSON object")
    return text


def broker_jar(serial: str, explicit: Optional[str], runner: Runner) -> str:
    """The jar the running broker was started with (its CLASSPATH), so the client matches the broker's classes."""
    if explicit:
        return explicit
    script = ("pid=$(pgrep -f org.agentos.lab.TaskBroker | head -n 1); "
              "[ -n \"$pid\" ] && tr '\\0' '\\n' < /proc/$pid/environ | sed -n 's/^CLASSPATH=//p' | head -n 1")
    proc = _adb.root_shell(serial, script, runner=runner, timeout=20, check=False)
    jar = (proc.stdout or "").strip().splitlines()
    candidate = jar[0].strip() if jar else ""
    return candidate.split(":")[0] if candidate.startswith("/") else DEFAULT_BROKER_JAR


def socket_call(serial: str, request: dict, *, jar: str, runner: Runner, timeout: float = 60) -> dict:
    """One `haipro` op call through the phone-side client; returns the result or raises BusRefused."""
    payload = base64.b64encode(json.dumps(request, separators=(",", ":")).encode("utf-8")).decode("ascii")
    script = f"CLASSPATH={shlex.quote(jar)} exec app_process /system/bin {shlex.quote(CLIENT_CLASS)} {payload}"
    proc = _adb.root_shell(serial, script, runner=runner, timeout=timeout, check=False)
    lines = [ln for ln in (proc.stdout or "").splitlines() if ln.strip().startswith("{")]
    if not lines:
        raise _adb.AdbError("POLICY_CLIENT_FAILED", ((proc.stderr or "") + (proc.stdout or "")).strip()[-400:])
    try:
        answer = json.loads(lines[-1])
    except ValueError as exc:
        raise _adb.AdbError("POLICY_CLIENT_FAILED", f"unreadable answer: {lines[-1][:200]}") from exc
    if not answer.get("ok"):
        message = str(answer.get("message", ""))
        raise BusRefused(_code_of(message), message, answer)
    return answer.get("result", {})


def inbox_put(serial: str, table_text: str, *, trial_mode: Optional[str], trial_ms: Optional[int],
              runner: Runner, wait: float = 15.0, poll: float = 0.25, sleep: Callable[[float], None] = time.sleep) -> dict:
    """`put` through inbox/: atomic push, then read inbox/.results/<name>.json (bounded wait)."""
    data = json.loads(table_text)
    if trial_mode or trial_ms:
        bus = data.get("bus") if isinstance(data.get("bus"), dict) else {}
        trial = dict(bus.get("trial") or {})
        if trial_mode:
            trial["mode"] = trial_mode
        if trial_ms:
            trial["ms"] = trial_ms
        data["bus"] = {"trial": trial}  # the bus replaces the rest of this section when it stamps
        table_text = json.dumps(data, ensure_ascii=False, indent=2)
    name = f"cli-{uuid.uuid4().hex[:16]}.json"
    with tempfile.TemporaryDirectory(prefix="haipro-policybus-") as folder:
        local = pathlib.Path(folder) / name
        local.write_text(table_text, encoding="utf-8")
        _adb.atomic_push(serial, str(local), f"{INBOX}/{name}", like=INBOX, mode="0600", runner=runner)
    result_path = f"{INBOX}/.results/{name}"
    deadline = time.monotonic() + wait
    while True:
        proc = _adb.root_shell(serial, f"cat {shlex.quote(result_path)} 2>/dev/null", runner=runner, timeout=20, check=False)
        text = (proc.stdout or "").strip()
        if proc.returncode == 0 and text.startswith("{"):
            try:
                answer = json.loads(text)
            except ValueError:
                answer = None  # being written: read again
            if answer is not None:
                if answer.get("ok"):
                    return answer
                raise BusRefused(str(answer.get("code", "POLICY_BUS_FAILED")), f"{answer.get('code')}: {answer.get('detail', '')}", answer)
        if time.monotonic() >= deadline:
            raise _adb.AdbError("POLICY_INBOX_TIMEOUT", f"no {result_path} after {wait:g}s (is the broker running A3?)")
        sleep(poll)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro live policybus", description="Drive the phone's Live Policy Bus (policy/*).")
    parser.add_argument("--serial", help="adb serial (default $HAIPRO_SERIAL / $ANDROID_SERIAL / the only device)")
    parser.add_argument("--broker-jar", help="broker jar on the phone for the socket client (default: the running broker's)")
    sub = parser.add_subparsers(dest="command", required=True)
    put = sub.add_parser("put", help="validate, stamp, deliver and record a table")
    put.add_argument("table")
    put.add_argument("--trial-mode", choices=TRIAL_MODES)
    put.add_argument("--trial-ms", type=int)
    put.add_argument("--note")
    put.add_argument("--via", choices=("socket", "inbox"), default="socket")
    status = sub.add_parser("status", help="truth and per-host receipts")
    status.add_argument("--id")
    sub.add_parser("list", help="one line per port")
    revert = sub.add_parser("revert", help="re-send an earlier version under a new seq")
    revert.add_argument("--id", required=True)
    revert.add_argument("--to", type=int)
    reset = sub.add_parser("reset", help="remove the table everywhere; hosts return to their built-in table")
    reset.add_argument("--id", required=True)
    trace = sub.add_parser("trace", help="decode a host's dispatch trace")
    trace.add_argument("--id", required=True)
    trace.add_argument("--host", default="agent")
    trace.add_argument("--limit", type=int, default=64)
    replay = sub.add_parser("replay", help="replay a host's trace through a candidate table, on the phone")
    replay.add_argument("--id", required=True)
    replay.add_argument("--table", required=True)
    replay.add_argument("--host", default="agent")
    replay.add_argument("--trace-id", help="only replay this decision trace record")
    return parser


def request_for(ns: argparse.Namespace) -> dict:
    """The `haipro` op request (without `op`) a parsed command line stands for."""
    if ns.command == "put":
        req = {"action": "policy/put", "table": read_table(ns.table)}
        if ns.trial_mode:
            req["trialMode"] = ns.trial_mode
        if ns.trial_ms is not None:
            req["trialMs"] = ns.trial_ms
        if ns.note:
            req["note"] = ns.note
        return req
    if ns.command == "status":
        return {"action": "policy/status", **({"id": ns.id} if ns.id else {})}
    if ns.command == "list":
        return {"action": "policy/list"}
    if ns.command == "revert":
        return {"action": "policy/revert", "id": ns.id, **({"to": ns.to} if ns.to is not None else {})}
    if ns.command == "reset":
        return {"action": "policy/reset", "id": ns.id}
    if ns.command == "trace":
        return {"action": "policy/trace", "id": ns.id, "host": ns.host, "limit": ns.limit}
    request = {"action": "policy/replay", "id": ns.id, "host": ns.host, "table": read_table(ns.table)}
    if ns.trace_id:
        request["traceId"] = ns.trace_id
    return request


def main(argv: Sequence[str], runner: Runner = subprocess.run, env: Optional[dict] = None,
         sleep: Callable[[float], None] = time.sleep) -> int:
    ns = build_parser().parse_args(list(argv))
    try:
        req = request_for(ns)
        serial = _adb.resolve_serial(ns.serial, env=env, runner=runner)
        if ns.command == "put" and ns.via == "inbox":
            if ns.note:
                print("note: --note is not carried through inbox/ (the bus notes the file name)", file=sys.stderr)
            result = inbox_put(serial, req["table"], trial_mode=ns.trial_mode, trial_ms=ns.trial_ms, runner=runner, sleep=sleep)
        else:
            result = socket_call(serial, req, jar=broker_jar(serial, ns.broker_jar, runner), runner=runner)
    except BusRefused as exc:
        if exc.answer is not None:
            print(json.dumps(exc.answer, ensure_ascii=False, indent=2))
        print(f"refused: {exc}", file=sys.stderr)
        return 1
    except _adb.AdbError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))

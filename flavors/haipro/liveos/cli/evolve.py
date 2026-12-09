# SPDX-License-Identifier: Apache-2.0
"""`haipro live evolve`: the evolve ledger from the Mac (spec §4.5, §4.6; PR B4).

Talks to the broker's adb inbox, no socket client and no JVM start on the phone: the request is written as
``/data/haipro/evolve/inbox/<id>.json`` (``{id, action, spec}``, renamed into place) and the answer read from
``/data/haipro/evolve/outbox/<id>.json``. The broker polls the inbox twice a second. Local files named in a commit
are pushed to ``/data/local/tmp`` first and passed by ``path``; they are removed afterwards.

    haipro live evolve status
    haipro live evolve log [--limit N]
    haipro live evolve show [COMMIT]
    haipro live evolve diff A [B]
    haipro live evolve undo [-n N]
    haipro live evolve checkout COMMIT
    haipro live evolve clean
    haipro live evolve commit -m MESSAGE [--policy FILE]... [--overlay KEY=FILE]... [--rules NAME=FILE]...
                                         [--shell UNIT=APK]... [--reset LANE:UNIT]...
    haipro live evolve call ACTION [JSON]          any evolve/* or shell/* action

Common flags: ``--serial S``, ``--json`` (print the raw answer), ``--timeout SECONDS`` (default 120; a shell cut
takes about 15 s). Exit codes: 0 done; 1 the broker answered an error (its code is printed); 2 usage;
3 no answer (broker not running, or an adb failure).
"""

from __future__ import annotations

import argparse
import json
import os
import shlex
import subprocess
import sys
import tempfile
import uuid
from typing import Callable, List, Optional, Sequence

from . import _adb

LEDGER = "/data/haipro/evolve"
STAGING = _adb.STAGING_DIR
LANES = ("policy", "overlay", "shell", "rules")
ACTIONS = ("status", "log", "show", "diff", "undo", "checkout", "clean", "commit")


class CliError(Exception):
    def __init__(self, code: str, exit_code: int = 1, detail: str = "") -> None:
        super().__init__(f"{code}: {detail}" if detail else code)
        self.code = code
        self.exit_code = exit_code


def _split(value: str, sep: str, what: str):
    if sep not in value:
        raise CliError("EVOLVE_ARGS_INVALID", 2, f"{what} wants A{sep}B, got {value!r}")
    left, right = value.split(sep, 1)
    if not left or not right:
        raise CliError("EVOLVE_ARGS_INVALID", 2, f"{what}: {value!r}")
    return left, right


def build_changes(args: argparse.Namespace) -> List[dict]:
    """Change list with local file paths still local (``localPath``); :func:`push_files` turns them into ``path``."""
    changes: List[dict] = []
    for path in args.policy or []:
        try:
            with open(path, "r", encoding="utf-8") as handle:
                table = json.load(handle)
        except (OSError, ValueError) as exc:
            raise CliError("EVOLVE_ARGS_INVALID", 2, f"--policy {path}: {exc}") from exc
        if not isinstance(table, dict) or not isinstance(table.get("id"), str):
            raise CliError("EVOLVE_ARGS_INVALID", 2, f"--policy {path}: a table object with an id")
        changes.append({"lane": "policy", "unit": table["id"], "content": table})
    for item in args.overlay or []:
        key, path = _split(item, "=", "--overlay")
        changes.append({"lane": "overlay", "unit": key, "localPath": path})
    for item in args.rules or []:
        name, path = _split(item, "=", "--rules")
        changes.append({"lane": "rules", "unit": name, "localPath": path})
    for item in args.shell or []:
        unit, path = _split(item, "=", "--shell")
        changes.append({"lane": "shell", "unit": unit, "localPath": path})
    for item in args.reset or []:
        lane, unit = _split(item, ":", "--reset")
        if lane not in LANES:
            raise CliError("EVOLVE_ARGS_INVALID", 2, f"--reset lane {lane!r}")
        changes.append({"lane": lane, "unit": unit, "content": None})
    for change in changes:
        local = change.get("localPath")
        if local is not None and not os.path.isfile(local):
            raise CliError("EVOLVE_ARGS_INVALID", 2, f"no such file: {local}")
    if not changes:
        raise CliError("EVOLVE_ARGS_INVALID", 2, "commit needs at least one change")
    return changes


def push_files(serial: str, request_id: str, changes: List[dict], runner) -> List[str]:
    """Pushes every ``localPath`` to /data/local/tmp; returns the remote paths to remove afterwards."""
    pushed: List[str] = []
    for index, change in enumerate(changes):
        local = change.pop("localPath", None)
        if local is None:
            continue
        remote = f"{STAGING}/haipro-evolve-{request_id}-{index}"
        proc = runner([*_adb.adb_base(serial), "push", local, remote], capture_output=True, text=True, timeout=600, check=False)
        if proc.returncode != 0:
            raise CliError("ADB_PUSH_FAILED", 3, ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
        pushed.append(remote)
        change["path"] = remote
    return pushed


def exchange(serial: str, action: str, spec: dict, *, runner=subprocess.run, timeout: float = 120,
             request_id: Optional[str] = None) -> dict:
    """One request through the broker's inbox; returns the outbox answer ``{id, ok, result | code, message}``."""
    rid = request_id or uuid.uuid4().hex[:16]
    body = json.dumps({"id": rid, "action": action, "spec": spec}, ensure_ascii=False, separators=(",", ":"))
    with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False, encoding="utf-8") as handle:
        handle.write(body)
        local = handle.name
    staged = f"{STAGING}/haipro-evolve-{rid}.json"
    try:
        proc = runner([*_adb.adb_base(serial), "push", local, staged], capture_output=True, text=True, timeout=60, check=False)
        if proc.returncode != 0:
            raise CliError("ADB_PUSH_FAILED", 3, ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
    finally:
        os.unlink(local)
    q = shlex.quote
    inbox, outbox = f"{LEDGER}/inbox", f"{LEDGER}/outbox"
    ticks = max(1, int(timeout / 0.2))
    script = "\n".join([
        f"mkdir -p {q(inbox)}",
        f"cp {q(staged)} {q(inbox + '/.' + rid + '.part')} && rm -f {q(staged)}",
        f"mv -f {q(inbox + '/.' + rid + '.part')} {q(inbox + '/' + rid + '.json')}",
        "i=0",
        f"while [ $i -lt {ticks} ]; do",
        f"  if [ -f {q(outbox + '/' + rid + '.json')} ]; then cat {q(outbox + '/' + rid + '.json')}; rm -f {q(outbox + '/' + rid + '.json')}; exit 0; fi",
        "  sleep 0.2; i=$((i+1))",
        "done",
        # Withdraw an unclaimed request so it cannot run after we gave up.
        f"rm -f {q(inbox + '/' + rid + '.json')}",
        "echo EVOLVE_NO_ANSWER >&2",
        "exit 7",
    ])
    proc = _adb.root_shell(serial, script, runner=runner, timeout=timeout + 30, check=False)
    if proc.returncode == 7 or "EVOLVE_NO_ANSWER" in (proc.stderr or ""):
        raise CliError("EVOLVE_NO_ANSWER", 3, "the broker did not answer; is taku_broker running with the evolve family?")
    if proc.returncode != 0:
        raise CliError("ADB_ROOT_SHELL_FAILED", 3, ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
    try:
        return json.loads((proc.stdout or "").strip().splitlines()[-1])
    except (ValueError, IndexError) as exc:
        raise CliError("EVOLVE_BAD_ANSWER", 3, (proc.stdout or "")[-300:]) from exc


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro live evolve", description="The evolve ledger on the phone.")
    parser.add_argument("--serial")
    parser.add_argument("--json", action="store_true", help="print the raw answer")
    parser.add_argument("--timeout", type=float, default=120.0)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("status")
    log = sub.add_parser("log")
    log.add_argument("--limit", type=int, default=20)
    show = sub.add_parser("show")
    show.add_argument("commit", nargs="?", default="HEAD")
    diff = sub.add_parser("diff")
    diff.add_argument("a")
    diff.add_argument("b", nargs="?", default="HEAD")
    undo = sub.add_parser("undo")
    undo.add_argument("-n", type=int, default=1)
    checkout = sub.add_parser("checkout")
    checkout.add_argument("commit")
    sub.add_parser("clean")
    commit = sub.add_parser("commit")
    commit.add_argument("-m", "--message", required=True)
    commit.add_argument("--policy", action="append", metavar="FILE")
    commit.add_argument("--overlay", action="append", metavar="KEY=FILE")
    commit.add_argument("--rules", action="append", metavar="NAME=FILE")
    commit.add_argument("--shell", action="append", metavar="UNIT=APK")
    commit.add_argument("--reset", action="append", metavar="LANE:UNIT")
    commit.add_argument("--wait-ms", type=int)
    call = sub.add_parser("call")
    call.add_argument("action")
    call.add_argument("spec", nargs="?", default="{}")
    return parser


def request_for(args: argparse.Namespace) -> tuple:
    """(action, spec) for parsed arguments; commit specs still carry ``localPath``."""
    c = args.command
    if c == "status":
        return "evolve/status", {}
    if c == "log":
        return "evolve/log", {"limit": args.limit}
    if c == "show":
        return "evolve/show", {"commit": args.commit}
    if c == "diff":
        return "evolve/diff", {"a": args.a, "b": args.b}
    if c == "undo":
        if args.n < 1:
            raise CliError("EVOLVE_ARGS_INVALID", 2, "-n must be 1 or more")
        return "evolve/undo", {"n": args.n}
    if c == "checkout":
        return "evolve/checkout", {"commit": args.commit}
    if c == "clean":
        return "evolve/clean", {}
    if c == "commit":
        spec = {"message": args.message, "changes": build_changes(args)}
        if args.wait_ms is not None:
            spec["waitMs"] = args.wait_ms
        return "evolve/commit", spec
    if c == "call":
        if not (args.action.startswith("evolve/") or args.action.startswith("shell/")):
            raise CliError("EVOLVE_ARGS_INVALID", 2, "call serves evolve/* and shell/* only")
        try:
            spec = json.loads(args.spec)
        except ValueError as exc:
            raise CliError("EVOLVE_ARGS_INVALID", 2, f"spec is not JSON: {exc}") from exc
        if not isinstance(spec, dict):
            raise CliError("EVOLVE_ARGS_INVALID", 2, "spec must be a JSON object")
        return args.action, spec
    raise CliError("EVOLVE_ARGS_INVALID", 2, c)


def render(command: str, result: dict) -> str:
    """A short human summary of an answer's ``result``."""
    if command == "log":
        lines = []
        for row in result.get("commits", []):
            if "truncated" in row:
                lines.append(f"  … history damaged at {row.get('id', '')[:12]} ({row['truncated']})")
                continue
            lanes = ",".join(row.get("lanes", [])) or "-"
            lines.append(f"{row.get('seq', ''):>4}  {row.get('id', '')[:12]}  {row.get('kind', ''):<8} {row.get('outcome', ''):<9} "
                         f"{row.get('actor', ''):<16} {lanes:<20} {row.get('message', '')}")
        return "\n".join(lines) or "(empty)"
    if command == "status":
        if result.get("readonly"):
            head = f"read-only: {result.get('readonlyReason')}"
        else:
            head = f"HEAD seq {result.get('seq')} {str(result.get('head', ''))[:12]}  {'in sync' if result.get('inSync') else 'DRIFT'}"
        lines = [head]
        for lane, row in (result.get("lanes") or {}).items():
            units = ", ".join((result.get("state") or {}).get(lane, [])) or "clean"
            avail = "available" if row.get("available") else "unavailable"
            drift = row.get("drift") or []
            lines.append(f"  {lane:<8} {avail:<12} {units}" + (f"  drift: {', '.join(drift)}" if drift else ""))
        return "\n".join(lines)
    if command in ("undo", "checkout", "clean", "commit"):
        if result.get("noop"):
            return "nothing to change"
        text = f"{result.get('outcome')}  seq {result.get('seq', '-')}  {str(result.get('commit', ''))[:12]}  {result.get('micros', 0) / 1000:.1f} ms"
        if result.get("code"):
            text += f"  ({result['code']})"
        if result.get("unavailable"):
            text += f"  unavailable: {', '.join(result['unavailable'])}"
        if result.get("readonly"):
            text += f"  [read-only ledger: {result.get('readonlyReason')}, not recorded]"
        return text
    return json.dumps(result, ensure_ascii=False, indent=2)


def main(argv: Sequence[str], *, runner: Callable[..., subprocess.CompletedProcess] = subprocess.run, out=None, err=None) -> int:
    out = out or sys.stdout
    err = err or sys.stderr
    try:
        args = _parser().parse_args(list(argv))
    except SystemExit as exc:
        return 0 if exc.code == 0 else 2
    pushed: List[str] = []
    serial = None
    try:
        action, spec = request_for(args)
        serial = _adb.resolve_serial(args.serial, runner=runner)
        rid = uuid.uuid4().hex[:16]
        if action == "evolve/commit":
            pushed = push_files(serial, rid, spec["changes"], runner)
        answer = exchange(serial, action, spec, runner=runner, timeout=args.timeout, request_id=rid)
    except CliError as exc:
        print(str(exc), file=err)
        return exc.exit_code
    except _adb.AdbError as exc:
        print(str(exc), file=err)
        return 3
    finally:
        if pushed and serial:
            _adb.root_shell(serial, "rm -f " + " ".join(shlex.quote(p) for p in pushed), runner=runner, check=False)
    if args.json:
        print(json.dumps(answer, ensure_ascii=False, indent=2), file=out)
    if not answer.get("ok"):
        if not args.json:
            print(f"{answer.get('code')}: {answer.get('message', '')}", file=err)
        return 1
    if not args.json:
        print(render(args.command, answer.get("result") or {}), file=out)
    return 0


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main(sys.argv[1:]))

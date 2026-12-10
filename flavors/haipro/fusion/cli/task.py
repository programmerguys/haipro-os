# SPDX-License-Identifier: Apache-2.0
"""`haipro fusion task …`: the notch's tasks on the phone (Fusion FM-1, broker group task / notch / ledger).

    haipro fusion task list [--serial S]
    haipro fusion task get TASK_ID
    haipro fusion task inject '{"state": "running", "title": "probe", "ageMs": 25000}'|TASK.json
    haipro fusion task answer TASK_ID ASK_ID OPTION_ID
    haipro fusion task hide|unhide|open|track TASK_ID
    haipro fusion task clear [TASK_ID]
    haipro fusion task ledger [--reset budget|hidden|all]
    haipro fusion task notch [--act '{"action": "hint", "text": "…"}']

* ``list`` prints one line per task (state, id, source, age, flags, title) and the counts; ``--json`` the raw answer.
* ``inject`` makes a probe task (``source: "probe"``, in the broker's memory only; ``clear`` removes probes). Fields:
  ``state`` (running needs done failed stopped), ``title``, ``id`` (``probe-…``: replaces that probe), ``ageMs``,
  ``threadId``, ``progress {done,total}``, ``needs {text, options: [label…]}``, ``result``, ``tracked``.
* ``answer`` answers a needs card the way its button does; an ask is answered once (``FUSION_ASK_CLOSED``).
* ``notch`` reads Home's ``fusion/state`` (what the notch draws now) or sends ``fusion/act`` with ``part: notch``,
  through ``content call`` on ``content://org.agentos.agent.home-assistant`` in a root shell.

Same transport as ``haipro fusion feed`` (a root shell runs the broker jar's LivePolicyActions$Client). Exit codes: 0
ok, 1 refused, 2 usage, adb or device trouble.
"""

from __future__ import annotations

import argparse
import json
import pathlib
import shlex
import subprocess
import sys
import time
from typing import Any, Dict, List, Optional, Sequence

_HAIPRO = pathlib.Path(__file__).resolve().parents[2]
if str(_HAIPRO) not in sys.path:
    sys.path.insert(0, str(_HAIPRO))
from fusion.cli import feed  # noqa: E402
from liveos.cli import _adb  # noqa: E402

HOME_PROVIDER = "content://org.agentos.agent.home-assistant"
FLAGS = ("ack", "tracked", "hidden")


def describe(task: Dict[str, Any], now_ms: Optional[int] = None) -> str:
    """One line for a task: state, id, source, age, flags, title (and the ask, for needs)."""
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    age = max(0, now_ms - int(task.get("startedAt") or 0)) // 1000
    flags = ",".join(f for f in FLAGS if task.get(f)) or "-"
    line = f"{task.get('state', '?'):<8} {task.get('id', '?'):<22} {task.get('source', '?'):<8} {age:>6}s {flags:<12} {task.get('title', '')}"
    needs = task.get("needs")
    if isinstance(needs, dict):
        options = " / ".join(f"{o.get('id')}={o.get('label')}" for o in needs.get("options") or [])
        line += f"\n         ask {needs.get('askId')}: {needs.get('text')} [{options or 'view only'}]"
    return line


def home_call(device: feed.Device, method: str, args: Optional[dict] = None) -> dict:
    """Home's provider (fusion/state, fusion/act) through `content call` as root."""
    script = f"content call --uri {HOME_PROVIDER} --method {shlex.quote(method)}"
    if args is not None:
        script += f" --arg {shlex.quote(json.dumps(args, separators=(',', ':')))}"
    proc = _adb.root_shell(device.serial, script, runner=device.runner, timeout=30, check=False)
    text = (proc.stdout or "") + (proc.stderr or "")
    start = text.find("{")
    if proc.returncode != 0 or start < 0:
        raise _adb.AdbError("FUSION_HOME_UNAVAILABLE", text.strip()[-300:])
    return {"raw": text.strip()}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro fusion task", description=__doc__.split("\n\n")[0])
    parser.add_argument("--serial")
    parser.add_argument("--broker-jar")
    parser.add_argument("--json", action="store_true", help="print the broker's raw answer")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("list")
    for name in ("get", "hide", "unhide", "open", "track"):
        sub.add_parser(name).add_argument("task_id")
    sub.add_parser("inject").add_argument("task", help="a task spec: a JSON file or inline JSON")
    answer = sub.add_parser("answer")
    answer.add_argument("task_id")
    answer.add_argument("ask_id")
    answer.add_argument("option_id")
    sub.add_parser("clear").add_argument("task_id", nargs="?")
    ledger = sub.add_parser("ledger")
    ledger.add_argument("--reset", choices=("budget", "hidden", "all"))
    notch = sub.add_parser("notch")
    notch.add_argument("--act", help="a fusion/act request for the notch part (JSON)")
    return parser


def request_for(ns: argparse.Namespace) -> dict:
    if ns.command == "list":
        return {"action": "fusion/task/list"}
    if ns.command in ("get", "hide", "unhide", "open", "track"):
        return {"action": f"fusion/task/{ns.command}", "taskId": ns.task_id}
    if ns.command == "inject":
        return dict(feed._task_spec(ns.task), action="fusion/task/inject")
    if ns.command == "answer":
        return {"action": "fusion/task/answer", "taskId": ns.task_id, "askId": ns.ask_id, "optionId": ns.option_id}
    if ns.command == "clear":
        return {"action": "fusion/task/clear", **({"taskId": ns.task_id} if ns.task_id else {})}
    if ns.command == "ledger":
        return {"action": "fusion/ledger/reset", "what": ns.reset} if ns.reset else {"action": "fusion/ledger/get"}
    raise ValueError(ns.command)


def main(argv: Sequence[str], runner=subprocess.run, env: Optional[dict] = None, device: Optional[feed.Device] = None,
         now_ms: Optional[int] = None) -> int:
    ns = build_parser().parse_args(list(argv))
    try:
        if device is None:
            device = feed.Device(_adb.resolve_serial(ns.serial, env=env, runner=runner), runner, ns.broker_jar)
        if ns.command == "notch":
            if ns.act:
                spec = json.loads(ns.act)
                if not isinstance(spec, dict):
                    raise _adb.AdbError("FUSION_ARG_INVALID", "--act must be a JSON object")
                answer = home_call(device, "fusion/act", dict(spec, part="notch"))
            else:
                answer = home_call(device, "fusion/state")
            print(answer["raw"])
            return 0
        result = device.call(request_for(ns))
    except feed.Refused as exc:
        if exc.code == feed.GROUP_UNAVAILABLE:
            print(f"refused: {feed.GROUP_UNAVAILABLE} (FM-1's task group is not in this broker jar)", file=sys.stderr)
        else:
            print(f"refused: {exc.code}: {exc}", file=sys.stderr)
        return 1
    except (_adb.AdbError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    if ns.json or ns.command not in ("list", "get", "inject"):
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return 0
    tasks: List[dict] = result.get("tasks") if ns.command == "list" else [result.get("task") or {}]
    for task in tasks or []:
        print(describe(task, now_ms))
    if ns.command == "list":
        counts = result.get("counts") or {}
        print(f"{len(tasks or [])} tasks: {counts.get('running', 0)} running, {counts.get('needs', 0)} needs, {counts.get('done', 0)} done")
    elif result.get("answer"):
        print("answered: " + json.dumps(result["answer"], ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))

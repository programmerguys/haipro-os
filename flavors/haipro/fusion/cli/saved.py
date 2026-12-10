# SPDX-License-Identifier: Apache-2.0
"""`haipro fusion saved …`: the phone's Fusion saved items (FM-4) and the two entries, from the Mac.

    haipro fusion saved list [--query Q] [--kind K] [--limit N] [--offset N] [--serial S]
    haipro fusion saved get ID [--serial S]
    haipro fusion saved read ID [--out FILE] [--serial S]
    haipro fusion saved add (--text T | --url U [--text T] | --file PATH [--kind file|image|screen]) [--title T] [--note N]
    haipro fusion saved delete ID [ID ...] [--serial S]
    haipro fusion saved translate TEXT [--explain] [--serial S]
    haipro fusion saved entry (state | apply | dismiss) [--serial S]

* ``list`` / ``get`` / ``read`` / ``add`` / ``delete`` call the broker's ``fusion/saved/*`` (the same calls the text
  menu and the share card make). ``list`` merges Notebook's screenshots (``kind: notebook``) and says whether
  Notebook answered (``notebook: ok | unavailable | timeout | skipped``).
* ``add --file`` stages the file where the broker accepts files from, TakuAgent's
  ``cache/fusion-share/cli-<n>/``, through a root shell, then asks the broker to take it in (it removes the staged
  copy). Text and links go straight in.
* ``read`` pulls a file item chunk by chunk (base64, 192 KiB each) into ``--out``; text items print their text.
* ``translate`` is ``fusion/entry/oneshot``: one model call that belongs to no conversation.
* ``entry`` talks to Home's Agent port (``content://org.agentos.agent.home-assistant`` ``fusion/state`` /
  ``fusion/act`` with ``part: entry``): whether the two entries are enabled, re-apply the policy, close an open bar
  or card.

Broker calls use the root ``app_process`` client of ``haipro fusion feed``. Exit codes: 0 ok, 1 refused, 2 usage,
adb or device trouble.
"""

from __future__ import annotations

import argparse
import base64
import json
import pathlib
import shlex
import subprocess
import sys
import time
from typing import Any, Callable, Dict, List, Optional, Sequence

_HAIPRO = pathlib.Path(__file__).resolve().parents[2]
if str(_HAIPRO) not in sys.path:
    sys.path.insert(0, str(_HAIPRO))
from liveos.cli import _adb  # noqa: E402
from fusion.cli import feed  # noqa: E402

Runner = Callable[..., subprocess.CompletedProcess]

STAGE_ROOT = "/data/user/0/org.agentos.agent/cache/fusion-share"
HOME_ASSISTANT = "content://org.agentos.agent.home-assistant"
KINDS = ("text", "link", "file", "image", "screen")
LIST_KINDS = KINDS + ("notebook",)
MAX_LIMIT = 50


def _check_id(value: str) -> str:
    import re
    if not re.fullmatch(r"s-[0-9a-f]{16}", value):
        raise _adb.AdbError("FUSION_ARG_INVALID", f"not a saved item id: {value!r} (s-<16 hex>)")
    return value


def list_items(device: feed.Device, query: Optional[str], kind: Optional[str], limit: int, offset: int) -> dict:
    request: Dict[str, Any] = {"action": "fusion/saved/list", "limit": limit, "offset": offset}
    if query:
        request["query"] = query
    if kind:
        request["kind"] = kind
    return device.call(request)


def read_item(device: feed.Device, item_id: str, out: Optional[pathlib.Path]) -> dict:
    """Text items: ``{text}``. File items: every chunk written to ``out``; returns ``{bytes, path}``."""
    first = device.call({"action": "fusion/saved/read", "id": item_id})
    if "base64" not in first:
        return first
    if out is None:
        raise _adb.AdbError("FUSION_ARG_INVALID", "a file item needs --out FILE")
    data = bytearray(base64.b64decode(first["base64"]))
    chunk = first
    while not chunk.get("eof"):
        chunk = device.call({"action": "fusion/saved/read", "id": item_id, "offset": len(data)})
        piece = base64.b64decode(chunk.get("base64", ""))
        if not piece:
            raise _adb.AdbError("FUSION_READ_SHORT", f"no bytes at offset {len(data)}")
        data.extend(piece)
    out.write_bytes(bytes(data))
    return {"id": item_id, "bytes": len(data), "path": str(out), "size": first.get("size")}


def stage_file(device: feed.Device, local: pathlib.Path, now: Optional[int] = None) -> str:
    """Pushes ``local`` to the phone and copies it into the staging root as root; returns the staged path."""
    if not local.is_file():
        raise _adb.AdbError("FUSION_ARG_INVALID", f"no such file: {local}")
    stamp = now if now is not None else int(time.time() * 1000)
    tmp = f"/data/local/tmp/fusion-saved-cli-{stamp}"
    directory = f"{STAGE_ROOT}/cli-{stamp}"
    target = f"{directory}/{local.name}"
    push = device.runner(_adb.adb_base(device.serial) + ["push", str(local), tmp], capture_output=True, text=True, timeout=120, check=False)
    if push.returncode != 0:
        raise _adb.AdbError("FUSION_STAGE_FAILED", ((push.stderr or "") + (push.stdout or "")).strip()[-300:])
    script = (f"mkdir -p {shlex.quote(directory)} && cp {shlex.quote(tmp)} {shlex.quote(target)} && "
              f"rm -f {shlex.quote(tmp)}")
    proc = _adb.root_shell(device.serial, script, runner=device.runner, timeout=60, check=False)
    if proc.returncode != 0:
        raise _adb.AdbError("FUSION_STAGE_FAILED", ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
    return target


def add_item(device: feed.Device, ns: argparse.Namespace) -> dict:
    request: Dict[str, Any] = {"action": "fusion/saved/add"}
    if ns.file:
        request.update(kind=ns.kind or "file", path=stage_file(device, pathlib.Path(ns.file)), name=pathlib.Path(ns.file).name)
    elif ns.url:
        request.update(kind="link", url=ns.url)
        if ns.text:
            request["text"] = ns.text
    elif ns.text:
        request.update(kind="text", text=ns.text)
    else:
        raise _adb.AdbError("FUSION_ARG_INVALID", "add needs --text, --url or --file")
    if ns.title:
        request["title"] = ns.title
    if ns.note:
        request["note"] = ns.note
    return device.call(request)


def entry(device: feed.Device, command: str) -> dict:
    """Home's Agent port for the entries, through `content call` as root (the provider answers the owner)."""
    if command == "state":
        method, arg = "fusion/state", "{}"
    else:
        method, arg = "fusion/act", json.dumps({"part": "entry", "action": command})
    script = f"content call --uri {HOME_ASSISTANT} --method {shlex.quote(method)} --arg {shlex.quote(arg)}"
    proc = _adb.root_shell(device.serial, script, runner=device.runner, timeout=30, check=False)
    text = (proc.stdout or "").strip()
    prefix, suffix = "Result: Bundle[{result=", "}]"
    if proc.returncode != 0 or not text.startswith(prefix) or not text.endswith(suffix):
        raise _adb.AdbError("FUSION_PROVIDER_FAILED", ((proc.stderr or "") + text).strip()[-300:])
    try:
        answer = json.loads(text[len(prefix):-len(suffix)])
    except ValueError as exc:
        raise _adb.AdbError("FUSION_PROVIDER_FAILED", text[-300:]) from exc
    if not isinstance(answer, dict) or not answer.get("ok"):
        code = str(answer.get("code", "FUSION_REFUSED")) if isinstance(answer, dict) else "FUSION_REFUSED"
        raise feed.Refused(code, str(answer.get("message", code)) if isinstance(answer, dict) else code)
    result = answer.get("result", {})
    if command == "state" and isinstance(result, dict):
        if not isinstance(result.get("entry"), dict):
            raise feed.Refused("UNAVAILABLE", "FM-4's entry part is not installed in Home")
        return result["entry"]
    return result if isinstance(result, dict) else {"value": result}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro fusion saved", description=__doc__.split("\n\n")[0])
    sub = parser.add_subparsers(dest="command", required=True)

    def common(p: argparse.ArgumentParser) -> argparse.ArgumentParser:
        p.add_argument("--serial")
        p.add_argument("--broker-jar")
        return p

    p = common(sub.add_parser("list"))
    p.add_argument("--query")
    p.add_argument("--kind", choices=LIST_KINDS)
    p.add_argument("--limit", type=int, default=20)
    p.add_argument("--offset", type=int, default=0)
    common(sub.add_parser("get")).add_argument("id")
    p = common(sub.add_parser("read"))
    p.add_argument("id")
    p.add_argument("--out")
    p = common(sub.add_parser("add"))
    p.add_argument("--text")
    p.add_argument("--url")
    p.add_argument("--file")
    p.add_argument("--kind", choices=("file", "image", "screen"))
    p.add_argument("--title")
    p.add_argument("--note")
    common(sub.add_parser("delete")).add_argument("ids", nargs="+")
    p = common(sub.add_parser("translate"))
    p.add_argument("text")
    p.add_argument("--explain", action="store_true")
    common(sub.add_parser("entry")).add_argument("what", choices=("state", "apply", "dismiss"))
    return parser


def main(argv: Sequence[str], runner: Runner = subprocess.run, env: Optional[dict] = None,
         device: Optional[feed.Device] = None) -> int:
    ns = build_parser().parse_args(list(argv))
    try:
        if ns.command == "list" and not 1 <= ns.limit <= MAX_LIMIT:
            raise _adb.AdbError("FUSION_ARG_INVALID", f"--limit must be 1..{MAX_LIMIT}")
        if device is None:
            device = feed.Device(_adb.resolve_serial(ns.serial, env=env, runner=runner), runner, ns.broker_jar)
        result: Any
        if ns.command == "list":
            result = list_items(device, ns.query, ns.kind, ns.limit, ns.offset)
        elif ns.command == "get":
            result = device.call({"action": "fusion/saved/get", "id": _check_id(ns.id)})
        elif ns.command == "read":
            result = read_item(device, _check_id(ns.id), pathlib.Path(ns.out) if ns.out else None)
        elif ns.command == "add":
            result = add_item(device, ns)
        elif ns.command == "delete":
            result = [device.call({"action": "fusion/saved/delete", "id": _check_id(i)}) for i in ns.ids]
        elif ns.command == "translate":
            result = device.call({"action": "fusion/entry/oneshot", "kind": "explain" if ns.explain else "translate", "text": ns.text},
                                 timeout=90)
        else:
            result = entry(device, ns.what)
    except feed.Refused as exc:
        if exc.code == feed.GROUP_UNAVAILABLE:
            print(f"refused: {feed.GROUP_UNAVAILABLE} (FM-4's saved/entry group is not in this broker jar yet)", file=sys.stderr)
        else:
            print(f"refused: {exc.code}: {exc}", file=sys.stderr)
        return 1
    except _adb.AdbError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))

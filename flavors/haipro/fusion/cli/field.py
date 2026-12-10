# SPDX-License-Identifier: Apache-2.0
"""Fusion write-back drafts from the host (FM-3, contract §3.4): read, register, insert, park and clear drafts.

    haipro fusion field get [DRAFT_ID]
    haipro fusion field propose --pkg PKG --text TEXT [--app NAME] [--title TITLE] [--label LABEL] [--conversation ID]
    haipro fusion field insert DRAFT_ID [--mode paste|setText] [--wait-ms 14000]
    haipro fusion field discard DRAFT_ID [--park [--minutes 10]]
    haipro fusion field probe DRAFT_ID
    haipro fusion field clear            # discard every live or parked draft (demo restore hook)

Each call is one ``haipro`` op through the running broker's own jar as root (the same client as
``haipro fusion feed``), so it is the owner path: ``insert`` works here while an Agent turn is refused
(``FIELD_INSERT_USER_ONLY``). Nothing here ever sends a message: ``insert`` only puts the draft into the focused
field, as the card's 「插入」 does.
"""

from __future__ import annotations

import argparse
import json
import pathlib
import subprocess
import sys
from typing import Any, Optional, Sequence

_HAIPRO = pathlib.Path(__file__).resolve().parents[2]
if str(_HAIPRO) not in sys.path:
    sys.path.insert(0, str(_HAIPRO))
from fusion.cli import feed  # noqa: E402
from liveos.cli import _adb  # noqa: E402

MAX_WAIT_MS = 15_000


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro fusion field", description=__doc__.split("\n\n")[0])
    parser.add_argument("--serial")
    parser.add_argument("--broker-jar")
    sub = parser.add_subparsers(dest="command", required=True)
    get = sub.add_parser("get")
    get.add_argument("draft", nargs="?")
    propose = sub.add_parser("propose")
    propose.add_argument("--pkg", required=True)
    propose.add_argument("--text", required=True)
    propose.add_argument("--app", default="")
    propose.add_argument("--title", default="")
    propose.add_argument("--label", default="")
    propose.add_argument("--conversation", default="")
    insert = sub.add_parser("insert")
    insert.add_argument("draft")
    insert.add_argument("--mode", choices=("paste", "setText"), default="paste")
    insert.add_argument("--wait-ms", type=int, default=14_000)
    discard = sub.add_parser("discard")
    discard.add_argument("draft")
    discard.add_argument("--park", action="store_true")
    discard.add_argument("--minutes", type=int, default=10)
    probe = sub.add_parser("probe")
    probe.add_argument("draft")
    sub.add_parser("clear")
    return parser


def request(ns: argparse.Namespace) -> dict:
    """The ``haipro`` op request for one subcommand (``clear`` is several; see :func:`clear`)."""
    if ns.command == "get":
        return {"action": "fusion/field/get", **({"draftId": ns.draft} if ns.draft else {})}
    if ns.command == "propose":
        target = {"app": ns.app or ns.pkg, "pkg": ns.pkg, "title": ns.title, "label": ns.label}
        spec = {"action": "fusion/field/propose", "text": ns.text, "target": target}
        if ns.conversation:
            spec["conversationId"] = ns.conversation
        return spec
    if ns.command == "insert":
        if not 0 <= ns.wait_ms <= MAX_WAIT_MS:
            raise _adb.AdbError("FUSION_ARG_INVALID", f"--wait-ms must be 0..{MAX_WAIT_MS}")
        return {"action": "fusion/field/insert", "draftId": ns.draft, "mode": ns.mode, "waitMs": ns.wait_ms}
    if ns.command == "discard":
        spec = {"action": "fusion/field/discard", "draftId": ns.draft}
        if ns.park:
            spec.update(park=True, parkMinutes=ns.minutes)
        return spec
    if ns.command == "probe":
        return {"action": "fusion/field/probe", "draftId": ns.draft}
    raise _adb.AdbError("FUSION_ARG_INVALID", f"no single request for {ns.command}")


def clear(device: feed.Device) -> dict:
    """Discards every draft that is still live or parked; returns the ids it discarded."""
    listed = device.call({"action": "fusion/field/get"})
    gone = []
    for draft in listed.get("drafts", []):
        if isinstance(draft, dict) and draft.get("state") in ("proposed", "failed", "rewriting", "parked"):
            device.call({"action": "fusion/field/discard", "draftId": draft["draftId"]})
            gone.append(draft["draftId"])
    return {"discarded": gone}


def main(argv: Sequence[str], runner: Any = subprocess.run, env: Optional[dict] = None,
         device: Optional[feed.Device] = None) -> int:
    ns = build_parser().parse_args(list(argv))
    try:
        if device is None:
            device = feed.Device(_adb.resolve_serial(ns.serial, env=env, runner=runner), runner, ns.broker_jar)
        result = clear(device) if ns.command == "clear" else device.call(request(ns), timeout=60)
    except feed.Refused as exc:
        if exc.code == feed.GROUP_UNAVAILABLE:
            print(f"refused: {feed.GROUP_UNAVAILABLE} (the field group is not in this broker jar yet)", file=sys.stderr)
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

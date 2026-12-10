# SPDX-License-Identifier: Apache-2.0
"""`haipro fusion rules …`: what the -1 page's Settings tab reads and changes (FM-5), from the Mac.

    haipro fusion rules get [--serial S]
    haipro fusion rules set (--rule ID (--on | --off) | --rest silent|context|wake | --hour-limit N |
                             --long-tasks on|off) [--expected-revision N] [--serial S]
    haipro fusion rules recent [--kind released|silenced] [--limit N] [--serial S]
    haipro fusion rules apps [--serial S]

* ``get`` is ``fusion/rules/get``: the owner's rules with their switches, the preset for everything no rule names,
  today's counts (let through / kept quiet) and the notch's two settings. It is the same answer the tab draws.
* ``set`` is ``fusion/rules/set``, one change a call, exactly what a tap on the tab sends. ``--hour-limit`` (0 = no
  limit) and ``--long-tasks`` are the notch's; they answer ``FUSION_SETTING_UNAVAILABLE`` while no broker group keeps
  them as user settings (none does yet: ``get`` then shows what the notch uses, ``budget.source: "notch"``). Rules
  themselves are written through ``ambient/config``; this command never edits one.
* ``recent`` is ``fusion/rules/recent``: today's decisions, newest first, with the rule that made each and without
  any message text.
* ``apps`` is ``fusion/apps/list`` (no separately installed apps yet; what Taku made is in the Panel directory).

Broker calls use the root ``app_process`` client of ``haipro fusion feed``. Exit codes: 0 ok, 1 refused, 2 usage,
adb or device trouble.
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import subprocess
import sys
from typing import Any, Callable, Dict, Optional, Sequence

_HAIPRO = pathlib.Path(__file__).resolve().parents[2]
if str(_HAIPRO) not in sys.path:
    sys.path.insert(0, str(_HAIPRO))
from liveos.cli import _adb  # noqa: E402
from fusion.cli import feed  # noqa: E402

Runner = Callable[..., subprocess.CompletedProcess]

PRESETS = ("silent", "context", "wake")
MAX_HOUR_LIMIT = 12
MAX_RECENT = 50
RULE_ID = re.compile(r"[a-z0-9][a-z0-9_.-]{0,63}")


def set_request(ns: argparse.Namespace) -> Dict[str, Any]:
    """The one change `set` asks for, as `fusion/rules/set` takes it."""
    changes = [ns.rule is not None, ns.rest is not None, ns.hour_limit is not None, ns.long_tasks is not None]
    if sum(changes) != 1:
        raise _adb.AdbError("FUSION_ARG_INVALID", "give exactly one of --rule, --rest, --hour-limit, --long-tasks")
    request: Dict[str, Any] = {"action": "fusion/rules/set"}
    if ns.rule is not None:
        if not RULE_ID.fullmatch(ns.rule):
            raise _adb.AdbError("FUSION_ARG_INVALID", f"not a rule id: {ns.rule!r}")
        if ns.on == ns.off:
            raise _adb.AdbError("FUSION_ARG_INVALID", "--rule needs --on or --off")
        request.update(rule=ns.rule, enabled=bool(ns.on))
    elif ns.on or ns.off:
        raise _adb.AdbError("FUSION_ARG_INVALID", "--on / --off go with --rule")
    if ns.rest is not None:
        request["rest"] = ns.rest
    if ns.hour_limit is not None:
        if not 0 <= ns.hour_limit <= MAX_HOUR_LIMIT:
            raise _adb.AdbError("FUSION_ARG_INVALID", f"--hour-limit must be 0..{MAX_HOUR_LIMIT} (0 = no limit)")
        request["hourLimit"] = ns.hour_limit
    if ns.long_tasks is not None:
        request["longTasks"] = ns.long_tasks == "on"
    if ns.expected_revision is not None:
        if ns.expected_revision < 1 or not (ns.rule is not None or ns.rest is not None):
            raise _adb.AdbError("FUSION_ARG_INVALID", "--expected-revision (≥ 1) goes with --rule or --rest")
        request["expectedRevision"] = ns.expected_revision
    return request


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro fusion rules", description=__doc__.split("\n\n")[0])
    sub = parser.add_subparsers(dest="command", required=True)

    def common(p: argparse.ArgumentParser) -> argparse.ArgumentParser:
        p.add_argument("--serial")
        p.add_argument("--broker-jar")
        return p

    common(sub.add_parser("get"))
    p = common(sub.add_parser("set"))
    p.add_argument("--rule")
    p.add_argument("--on", action="store_true")
    p.add_argument("--off", action="store_true")
    p.add_argument("--rest", choices=PRESETS)
    p.add_argument("--hour-limit", type=int)
    p.add_argument("--long-tasks", choices=("on", "off"))
    p.add_argument("--expected-revision", type=int)
    p = common(sub.add_parser("recent"))
    p.add_argument("--kind", choices=("released", "silenced"))
    p.add_argument("--limit", type=int, default=20)
    common(sub.add_parser("apps"))
    return parser


def main(argv: Sequence[str], runner: Runner = subprocess.run, env: Optional[dict] = None,
         device: Optional[feed.Device] = None) -> int:
    ns = build_parser().parse_args(list(argv))
    try:
        request: Dict[str, Any]
        if ns.command == "get":
            request = {"action": "fusion/rules/get"}
        elif ns.command == "set":
            request = set_request(ns)
        elif ns.command == "recent":
            if not 1 <= ns.limit <= MAX_RECENT:
                raise _adb.AdbError("FUSION_ARG_INVALID", f"--limit must be 1..{MAX_RECENT}")
            request = {"action": "fusion/rules/recent", "limit": ns.limit}
            if ns.kind:
                request["kind"] = ns.kind
        else:
            request = {"action": "fusion/apps/list"}
        if device is None:
            device = feed.Device(_adb.resolve_serial(ns.serial, env=env, runner=runner), runner, ns.broker_jar)
        result = device.call(request)
    except feed.Refused as exc:
        if exc.code == feed.GROUP_UNAVAILABLE:
            print(f"refused: {feed.GROUP_UNAVAILABLE} (FM-5's rules/apps group is not in this broker jar yet)", file=sys.stderr)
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

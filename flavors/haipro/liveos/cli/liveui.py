# SPDX-License-Identifier: Apache-2.0
"""`haipro live liveui` — the Mac side of on-device self-evolve from source (broker `liveui/*`).

The phone edits, compiles (pinned esbuild), links, signs and hot-cuts its own UI from the TypeScript source of every
screen (the whole ``src/`` tree: live desktop, control center, system apps, the -1 page and chat, components, theme,
…), and keeps each version that went live on the owner's personal branch (history, undo, checkout, tag, export); the
Mac is needed once per base, to deploy the kits. Every command prints one JSON object.

    haipro live liveui deploy --serial S [--base BUILD_DIR --build-id ID] [--esbuild FILE] [--allow-usb]
    haipro live liveui kit build --base BUILD_DIR --build-id ID [--out DIR] [--zip FILE] [--esbuild FILE]
    haipro live liveui status --serial S
    haipro live liveui list [--prefix P] [--changed] --serial S
    haipro live liveui read PATH [--baseline] [--out FILE] --serial S
    haipro live liveui write PATH FILE --serial S          # FILE '-' reads stdin
    haipro live liveui apply [--summary T] [--wait-ms N] [--dry-run | --expected-plan-digest SHA] [--force] --serial S
    haipro live liveui revert [PATH ...] [--wait-ms N] --serial S
    haipro live liveui history [--limit N] --serial S
    haipro live liveui undo [--steps N] [--wait-ms N] --serial S
    haipro live liveui checkout REV_OR_TAG [--rebase] [--wait-ms N] --serial S   # 'factory': the original UI
    haipro live liveui tag NAME [--rev REV] [--delete] --serial S
    haipro live liveui export [REV_OR_TAG] [--no-content] [--out FILE] --serial S

``deploy`` is the one-shot setup for a phone: it checks the running broker has ``liveui/*``, builds the evolve kit
(link table, ``build-evolve-kit.cjs``) and the live-UI kit (sources + pinned ``@esbuild/android-arm64``,
``build-liveui-kit.cjs``) for the base the phone runs, pushes both, then ``hotpatch/kit/install``,
``hotpatch/enable`` (device key, created on the phone and trusted next to the keys already there) and
``liveui/kit/install``. Without ``--base``/``--build-id`` it uses the base ``npm run hotpush`` last put on that
phone (``~/.cache/haipro-hotpush/<serial>/``). No private key ever leaves the phone or enters the repository.

Device commands need an explicit ``--serial``: nothing here picks a device by itself. A serial that is not a network
one (``host:port`` or an mDNS ``…._adb-tls-connect._tcp`` name) is refused unless ``--allow-usb`` is given, so a
phone on a USB cable is never touched by default. Transport and exit codes are those of ``hotpatch.py``.
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import re
import subprocess
import sys
import uuid
from typing import Any, Callable, Dict, Mapping, Optional, Sequence

try:
    from . import _adb, hotpatch, policybus
except ImportError:  # run as a plain script
    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2]))
    from liveos.cli import _adb, hotpatch, policybus  # type: ignore

REPO_ROOT = pathlib.Path(__file__).resolve().parents[4]
LIVEUI_KIT_SCRIPT = REPO_ROOT / "system" / "agent-app" / "scripts" / "build-liveui-kit.cjs"
HOTPUSH_CACHE = pathlib.Path.home() / ".cache" / "haipro-hotpush"
DEFAULT_WAIT_MS = 5000
NETWORK_SERIAL = re.compile(r"^(\[[0-9A-Fa-f:]+\]|[A-Za-z0-9.-]+):\d{1,5}$|\._adb-tls-connect\._tcp\.?$")
UNAVAILABLE = ("HAIPRO_ACTION_INVALID", "LIVE_FAMILY_UNAVAILABLE")
Runner = Callable[..., subprocess.CompletedProcess]


class UsageError(ValueError):
    pass


def check_serial(serial: Optional[str], allow_usb: bool) -> str:
    """The serial, when it was given and names a network device (or USB was allowed explicitly)."""
    if not serial:
        raise UsageError("--serial is required (a wireless device such as 192.168.1.10:5555); this tool never picks a device")
    if not allow_usb and not NETWORK_SERIAL.search(serial):
        raise UsageError(f"{serial} looks like a USB device; pass the wireless serial, or --allow-usb to use it anyway")
    return serial


def hotpush_base(serial: str, cache: pathlib.Path = HOTPUSH_CACHE) -> Dict[str, str]:
    """The base `npm run hotpush` last built for this serial: {base, buildId}."""
    work = cache / re.sub(r"[^\w.-]", "_", serial)
    state_file = work / "state.json"
    base = work / "base-build"
    if not state_file.is_file() or not base.is_dir():
        raise UsageError(f"no hotpush base for {serial} in {work}; pass --base BUILD_DIR --build-id ID "
                         "(or run `npm run hotpush -- --serial … --full` in system/agent-app first)")
    state = json.loads(state_file.read_text(encoding="utf-8"))
    build_id = state.get("baseBuildId")
    if not build_id:
        raise UsageError(f"{state_file} names no baseBuildId")
    return {"base": str(base), "buildId": build_id}


def build_liveui_kit(base: str, build_id: str, out: Optional[str], zip_path: Optional[str], esbuild: Optional[str] = None, *,
                     runner: Runner = subprocess.run, node: str = "node") -> Dict[str, Any]:
    base_dir = pathlib.Path(base).resolve()
    out_dir = pathlib.Path(out).resolve() if out else base_dir / "liveui-kit"
    zip_file = pathlib.Path(zip_path).resolve() if zip_path else out_dir.with_name(out_dir.name + ".zip")
    command = [node, str(LIVEUI_KIT_SCRIPT), "--base", str(base_dir), "--build-id", build_id, "--out", str(out_dir), "--zip", str(zip_file)]
    if esbuild:
        command += ["--esbuild", str(pathlib.Path(esbuild).resolve())]
    proc = runner(command, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise hotpatch.BrokerError("LIVE_UI_KIT_BUILD_FAILED", (proc.stderr or proc.stdout or "").strip()[-800:])
    result = json.loads(proc.stdout.strip().splitlines()[-1])
    result.update({"out": str(out_dir), "zip": str(zip_file)})
    return result


def push_and_install(serial: str, zip_path: str, action: str, call: Callable[..., Dict[str, Any]], *,
                     runner: Runner = subprocess.run, name: str = "kit") -> Dict[str, Any]:
    """adb push to /data/local/tmp, the broker installs from there, the staged copy is removed either way."""
    if not os.path.isfile(zip_path):
        raise _adb.AdbError("ADB_LOCAL_MISSING", zip_path)
    remote = f"{_adb.STAGING_DIR}/haipro-{name}-{uuid.uuid4().hex}.zip"
    proc = runner([*_adb.adb_base(serial), "push", zip_path, remote], capture_output=True, text=True, check=False, timeout=600)
    if proc.returncode != 0:
        raise _adb.AdbError("ADB_PUSH_FAILED", ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
    try:
        result = call(action, {"path": remote}, timeout=120.0)
    finally:
        runner([*_adb.adb_base(serial), "shell", "rm", "-f", remote], capture_output=True, text=True, check=False)
    result["pushedBytes"] = os.path.getsize(zip_path)
    return result


def deploy(serial: str, call: Callable[..., Dict[str, Any]], *, base: Optional[str], build_id: Optional[str],
           esbuild: Optional[str], work: Optional[str], skip_enable: bool, runner: Runner = subprocess.run,
           cache: pathlib.Path = HOTPUSH_CACHE) -> Dict[str, Any]:
    steps: Dict[str, Any] = {}
    # 1. The running broker must carry liveui/* (the kits are useless otherwise).
    try:
        steps["before"] = call("liveui/status")
    except hotpatch.BrokerError as exc:
        if exc.code in UNAVAILABLE:
            raise hotpatch.BrokerError("LIVE_UI_BROKER_MISSING", "the phone's broker has no liveui/* yet: install a broker built from this "
                                       "branch first (flavors/haipro/hotpush-wifi.sh or OTA), then deploy again") from exc
        raise
    # 2. Kits for the base the phone runs.
    if bool(base) != bool(build_id):
        raise UsageError("--base and --build-id go together")
    chosen = {"base": base, "buildId": build_id} if base else hotpush_base(serial, cache)
    out_root = pathlib.Path(work).resolve() if work else pathlib.Path(chosen["base"]).resolve().parent / "liveui-deploy"
    out_root.mkdir(parents=True, exist_ok=True)
    steps["evolveKit"] = hotpatch.build_kit(chosen["base"], chosen["buildId"], str(out_root / "evolve-kit"), str(out_root / "evolve-kit.zip"),
                                            runner=runner)
    steps["liveuiKit"] = build_liveui_kit(chosen["base"], chosen["buildId"], str(out_root / "liveui-kit"), str(out_root / "liveui-kit.zip"),
                                          esbuild, runner=runner)
    # 3. Push and install: link table, device key + trust, sources + compiler.
    steps["hotpatchKit"] = push_and_install(serial, steps["evolveKit"]["zip"], "hotpatch/kit/install", call, runner=runner, name="evolve-kit")
    if not skip_enable:
        steps["enable"] = call("hotpatch/enable")
    steps["liveuiInstall"] = push_and_install(serial, steps["liveuiKit"]["zip"], "liveui/kit/install", call, runner=runner, name="liveui-kit")
    status = call("liveui/status")
    steps["status"] = status
    return {"serial": serial, "baseBuildId": chosen["buildId"], "ready": bool(status.get("ready")), "problems": status.get("problems", []),
            "appRestartNeeded": bool(steps.get("enable", {}).get("appRestartNeeded")), "steps": steps}


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro live liveui", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)

    def device(p: argparse.ArgumentParser) -> argparse.ArgumentParser:
        p.add_argument("--serial")
        p.add_argument("--allow-usb", action="store_true", help="allow a serial that is not a wireless one")
        p.add_argument("--via", choices=hotpatch.VIAS, default="app-process")
        p.add_argument("--broker-jar")
        return p

    kit = sub.add_parser("kit").add_subparsers(dest="kit_command", required=True)
    build = kit.add_parser("build")
    build.add_argument("--base", required=True)
    build.add_argument("--build-id", required=True)
    build.add_argument("--out")
    build.add_argument("--zip")
    build.add_argument("--esbuild", help="the @esbuild/android-arm64 0.25.10 binary (default: download and check it)")
    dep = device(sub.add_parser("deploy"))
    dep.add_argument("--base")
    dep.add_argument("--build-id")
    dep.add_argument("--esbuild")
    dep.add_argument("--work", help="where the kits are built (default: <base>/../liveui-deploy)")
    dep.add_argument("--skip-enable", action="store_true", help="do not run hotpatch/enable (the device key is already trusted)")
    device(sub.add_parser("status"))
    lst = device(sub.add_parser("list"))
    lst.add_argument("--prefix", default="")
    lst.add_argument("--changed", action="store_true")
    rd = device(sub.add_parser("read"))
    rd.add_argument("path")
    rd.add_argument("--baseline", action="store_true")
    rd.add_argument("--out")
    wr = device(sub.add_parser("write"))
    wr.add_argument("path")
    wr.add_argument("file", help="local file with the new content, or - for stdin")
    ap = device(sub.add_parser("apply"))
    ap.add_argument("--wait-ms", type=int, default=DEFAULT_WAIT_MS)
    ap.add_argument("--summary", "--note", dest="summary", default="", help="what this version changes (kept in liveui/history)")
    preview = ap.add_mutually_exclusive_group()
    preview.add_argument("--dry-run", action="store_true")
    preview.add_argument("--expected-plan-digest", help="require the exact workspace and build reviewed with --dry-run")
    ap.add_argument("--force", action="store_true")
    rv = device(sub.add_parser("revert"))
    rv.add_argument("paths", nargs="*")
    rv.add_argument("--wait-ms", type=int, default=DEFAULT_WAIT_MS)
    hs = device(sub.add_parser("history"))
    hs.add_argument("--limit", type=int, default=50)
    ud = device(sub.add_parser("undo"))
    ud.add_argument("--steps", type=int, default=1)
    ud.add_argument("--wait-ms", type=int, default=DEFAULT_WAIT_MS)
    co = device(sub.add_parser("checkout"))
    co.add_argument("ref", help="a version id (r12), a tag, or 'factory'")
    co.add_argument("--rebase", action="store_true", help="a version made on another base: write its files over this one")
    co.add_argument("--wait-ms", type=int, default=DEFAULT_WAIT_MS)
    tg = device(sub.add_parser("tag"))
    tg.add_argument("name")
    tg.add_argument("--rev", default="", help="default: the current version")
    tg.add_argument("--delete", action="store_true")
    ex = device(sub.add_parser("export"))
    ex.add_argument("ref", nargs="?", default="", help="default: the current version")
    ex.add_argument("--no-content", action="store_true")
    ex.add_argument("--out", help="write the fork manifest here instead of printing it")
    return parser


def run(argv: Sequence[str], *, runner: Runner = subprocess.run, connect: hotpatch.Connect = hotpatch._connect,
        env: Optional[Mapping[str, str]] = None, stdin: Any = None, cache: pathlib.Path = HOTPUSH_CACHE) -> Dict[str, Any]:
    args = _parser().parse_args(list(argv))
    if args.command == "kit":
        return build_liveui_kit(args.base, args.build_id, args.out, args.zip, args.esbuild, runner=runner)
    serial = check_serial(args.serial, args.allow_usb)
    jar = args.broker_jar
    if args.via == "app-process" and not jar:
        jar = policybus.broker_jar(serial, None, runner)

    def call(action: str, spec: Optional[Dict[str, Any]] = None, timeout: float = 60.0) -> Dict[str, Any]:
        return hotpatch.broker_call(serial, action, spec, timeout=timeout, runner=runner, connect=connect, via=args.via, jar=jar)

    if args.command == "deploy":
        return deploy(serial, call, base=args.base, build_id=args.build_id, esbuild=args.esbuild, work=args.work,
                      skip_enable=args.skip_enable, runner=runner, cache=cache)
    if args.command == "status":
        return call("liveui/status")
    if args.command == "list":
        return call("liveui/list", {"prefix": args.prefix, "changed": args.changed})
    if args.command == "read":
        result = call("liveui/read", {"path": args.path, "baseline": args.baseline})
        if args.out:
            pathlib.Path(args.out).write_text(result.pop("content", ""), encoding="utf-8")
            result["out"] = args.out
        return result
    if args.command == "write":
        content = (stdin or sys.stdin).read() if args.file == "-" else pathlib.Path(args.file).read_text(encoding="utf-8")
        return call("liveui/write", {"path": args.path, "content": content})
    if args.command == "apply":
        spec = {"waitMs": args.wait_ms, "summary": args.summary, "note": args.summary, "dryRun": args.dry_run, "force": args.force}
        if args.expected_plan_digest is not None:
            if not re.fullmatch(r"[0-9a-f]{64}", args.expected_plan_digest):
                raise ValueError("--expected-plan-digest requires 64 lowercase hex digits from --dry-run")
            # Legacy brokers silently ignore unknown fields. Never let a guarded request turn into an ordinary apply.
            if call("liveui/status").get("applyPlanSchema") != "haipro.liveui-plan/1":
                raise ValueError("LIVE_UI_PLAN_UNSUPPORTED: this broker cannot verify the preview")
            spec["expectedPlanDigest"] = args.expected_plan_digest
        return call("liveui/apply", spec, timeout=args.wait_ms / 1000.0 + 60)
    if args.command == "revert":
        spec: Dict[str, Any] = {"waitMs": args.wait_ms}
        if args.paths:
            spec["paths"] = list(args.paths)
        return call("liveui/revert", spec, timeout=args.wait_ms / 1000.0 + 60)
    if args.command == "history":
        return call("liveui/history", {"limit": args.limit})
    if args.command == "undo":
        return call("liveui/undo", {"steps": args.steps, "waitMs": args.wait_ms}, timeout=args.wait_ms / 1000.0 + 60)
    if args.command == "checkout":
        return call("liveui/checkout", {"revId": args.ref, "rebase": args.rebase, "waitMs": args.wait_ms}, timeout=args.wait_ms / 1000.0 + 60)
    if args.command == "tag":
        spec = {"name": args.name, "delete": args.delete}
        if args.rev:
            spec["revId"] = args.rev
        return call("liveui/tag", spec)
    if args.command == "export":
        result = call("liveui/export", {"revId": args.ref, "content": not args.no_content}, timeout=120.0)
        if args.out:
            pathlib.Path(args.out).write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            return {"out": args.out, "revId": result.get("revId"), "files": len(result.get("files", []))}
        return result
    raise UsageError(f"unknown command {args.command}")


def main(argv: Sequence[str]) -> int:
    try:
        result = run(argv)
    except SystemExit as exc:  # argparse
        return int(exc.code or 0) if isinstance(exc.code, int) else 2
    except hotpatch.BrokerError as exc:
        print(json.dumps({"ok": False, "code": exc.code, "message": exc.message}, ensure_ascii=False))
        return 1
    except _adb.AdbError as exc:
        print(json.dumps({"ok": False, "code": exc.code, "message": exc.detail}, ensure_ascii=False))
        return 2
    except (ValueError, OSError) as exc:
        print(json.dumps({"ok": False, "code": "USAGE", "message": str(exc)}, ensure_ascii=False))
        return 2
    print(json.dumps(dict(result, ok=True), ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

# SPDX-License-Identifier: Apache-2.0
"""`haipro live hotpatch` — the Mac side of the on-phone hot patcher (Live-OS spec §4.2–§4.4, PR B3).

The Mac only builds the evolve kit once per base and pokes the broker; linking, signing and delivery happen on the
phone (`hotpatch/*` actions of the broker's `haipro` op). Every command prints one JSON object.

    haipro live hotpatch kit build --base BUILD_DIR --build-id BASE_BUILD_ID [--out KIT_DIR] [--zip FILE]
    haipro live hotpatch kit push --zip FILE [--serial S]         # adb push + hotpatch/kit/install
    haipro live hotpatch enable [--serial S]                      # device key, trust entry, auto_cut (once)
    haipro live hotpatch status [--serial S]
    haipro live hotpatch get KEY [--out FILE] | get --query TEXT  # a module's source (overlay first, then kit)
    haipro live hotpatch apply FILE.module.js ... [--remove KEY ...] [--note TEXT] [--wait-ms N] [--serial S]
    haipro live hotpatch reset [--wait-ms N] [--serial S]

Every device command also takes ``--via app-process|forward`` and ``--broker-jar JAR``.

Broker transport (default ``--via app-process``): a root shell over adb (direct when ``adb shell`` is uid 0, else
``su 0``) runs ``app_process … org.agentos.lab.LivePolicyActions$Client <base64 request>`` with the running broker's
own jar, the same client `haipro live policybus` uses. The broker's ``haipro`` op only admits root / system callers;
``adb forward`` arrives as the shell uid (2000) and is refused by NativeBridge, which the Pixel 9 round showed.
Requests above 16 KB of base64 travel as a pushed file read by the root shell; the client's argv still caps a request
at 120 KB of base64. ``--via forward`` keeps the old ``adb forward tcp:0 localabstract:taku-agent-native`` path for a
broker that admits the shell uid.
Exit codes: 0 ok, 1 the broker refused (``code`` is its error code, e.g. HOTPATCH_DEP_UNKNOWN), 2 usage or transport.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import pathlib
import shlex
import socket
import subprocess
import sys
import tempfile
import uuid
from typing import Any, Callable, Dict, List, Optional, Sequence

try:
    from . import _adb, policybus
except ImportError:  # run as a plain script
    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2]))
    from liveos.cli import _adb, policybus  # type: ignore

REPO_ROOT = pathlib.Path(__file__).resolve().parents[4]
KIT_SCRIPT = REPO_ROOT / "system" / "agent-app" / "scripts" / "build-evolve-kit.cjs"
BROKER_SOCKET = "taku-agent-native"
MAX_RESPONSE = 16 * 1024 * 1024
DEFAULT_WAIT_MS = 5000
VIAS = ("app-process", "forward")
INLINE_PAYLOAD_MAX = 16 * 1024  # base64 bytes passed on the adb shell command line; larger requests go as a file
CLIENT_ARG_MAX = 120 * 1024  # one argv string on Linux is capped at 128 KiB (MAX_ARG_STRLEN)
Runner = Callable[..., subprocess.CompletedProcess]
Connect = Callable[[int, float], socket.socket]


class BrokerError(RuntimeError):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


def _connect(port: int, timeout: float) -> socket.socket:
    return socket.create_connection(("127.0.0.1", port), timeout=timeout)


def _answer(raw: bytes) -> Dict[str, Any]:
    """The broker's answer object -> ``result``, or BrokerError with the broker's own code."""
    try:
        answer = json.loads(raw.decode("utf-8"))
    except ValueError as exc:
        raise _adb.AdbError("BROKER_ANSWER_INVALID", raw[:200].decode("utf-8", "replace")) from exc
    if not isinstance(answer, dict):
        raise _adb.AdbError("BROKER_ANSWER_INVALID", "not an object")
    if answer.get("ok") is True:
        return answer.get("result") or {}
    message = str(answer.get("message") or "broker refused the call")
    head = message.split(":", 1)[0].strip()
    code = head if head.replace("_", "").isalnum() and head.upper() == head and head else "BROKER_REFUSED"
    raise BrokerError(code, message)


def broker_call(serial: Optional[str], action: str, spec: Optional[Dict[str, Any]] = None, *, timeout: float = 60.0,
                runner: Runner = subprocess.run, connect: Connect = _connect, via: str = "app-process",
                jar: Optional[str] = None) -> Dict[str, Any]:
    """One `haipro` op call; returns ``result`` or raises BrokerError (refused) / _adb.AdbError (transport)."""
    request = dict(spec or {})
    request.update({"op": "haipro", "action": action})
    if via == "forward":
        return _forward_call(serial, request, timeout=timeout, runner=runner, connect=connect)
    if via != "app-process":
        raise ValueError(f"--via {via}: one of {', '.join(VIAS)}")
    return _client_call(serial, request, timeout=timeout, runner=runner, jar=jar)


def _client_call(serial: Optional[str], request: Dict[str, Any], *, timeout: float, runner: Runner,
                 jar: Optional[str]) -> Dict[str, Any]:
    """The request through the phone-side root client (``app_process`` with the broker's jar)."""
    payload = base64.b64encode(json.dumps(request, separators=(",", ":")).encode("utf-8")).decode("ascii")
    if len(payload) > CLIENT_ARG_MAX:
        raise _adb.AdbError("BROKER_REQUEST_TOO_LARGE", f"{len(payload)} bytes of base64 > {CLIENT_ARG_MAX}; split the apply")
    jar_path = jar or policybus.broker_jar(serial, None, runner)
    q = shlex.quote
    staged = None
    if len(payload) > INLINE_PAYLOAD_MAX:
        staged = f"{_adb.STAGING_DIR}/haipro-hotpatch-{uuid.uuid4().hex}.b64"
        with tempfile.NamedTemporaryFile("w", suffix=".b64", delete=False, encoding="ascii") as handle:
            handle.write(payload)
            local = handle.name
        try:
            push = runner([*_adb.adb_base(serial), "push", local, staged], capture_output=True, text=True, timeout=60, check=False)
        finally:
            os.unlink(local)
        if push.returncode != 0:
            raise _adb.AdbError("ADB_PUSH_FAILED", ((push.stderr or "") + (push.stdout or "")).strip()[-300:])
        argument = f'"$(cat {q(staged)})"'
        script = (f"trap 'rm -f {q(staged)}' EXIT; "
                  f"CLASSPATH={q(jar_path)} app_process /system/bin {q(policybus.CLIENT_CLASS)} {argument}")
    else:
        script = f"CLASSPATH={q(jar_path)} exec app_process /system/bin {q(policybus.CLIENT_CLASS)} {payload}"
    proc = _adb.root_shell(serial, script, runner=runner, timeout=timeout + 15, check=False)
    lines = [ln.strip() for ln in (proc.stdout or "").splitlines() if ln.strip().startswith("{")]
    if not lines:
        raise _adb.AdbError("BROKER_CLIENT_FAILED", ((proc.stderr or "") + (proc.stdout or "")).strip()[-400:])
    return _answer(lines[-1].encode("utf-8"))


def _forward_call(serial: Optional[str], request: Dict[str, Any], *, timeout: float, runner: Runner,
                  connect: Connect) -> Dict[str, Any]:
    """The request over ``adb forward`` (shell uid; only for a broker that admits it)."""
    forward = runner([*_adb.adb_base(serial), "forward", "tcp:0", "localabstract:" + BROKER_SOCKET],
                     capture_output=True, text=True, check=False)
    port_text = (forward.stdout or "").strip()
    if forward.returncode != 0 or not port_text.isdigit():
        raise _adb.AdbError("ADB_FORWARD_FAILED", ((forward.stderr or "") + port_text).strip()[-300:])
    port = int(port_text)
    try:
        chunks: List[bytes] = []
        size = 0
        try:
            with connect(port, timeout) as sock:
                sock.settimeout(timeout)
                sock.sendall(json.dumps(request, separators=(",", ":")).encode("utf-8"))
                sock.shutdown(socket.SHUT_WR)
                while True:
                    chunk = sock.recv(65536)
                    if not chunk:
                        break
                    size += len(chunk)
                    if size > MAX_RESPONSE:
                        raise _adb.AdbError("BROKER_RESPONSE_TOO_LARGE", str(size))
                    chunks.append(chunk)
        except socket.timeout as exc:
            raise _adb.AdbError("BROKER_TIMEOUT", f"{timeout}s") from exc
        except OSError as exc:
            raise _adb.AdbError("BROKER_UNAVAILABLE", exc.__class__.__name__) from exc
    finally:
        runner([*_adb.adb_base(serial), "forward", "--remove", f"tcp:{port}"], capture_output=True, text=True, check=False)
    return _answer(b"".join(chunks))


def module_key(source: str) -> str:
    first = source.lstrip("\ufeff").splitlines()[0] if source.strip() else ""
    if not first.startswith("// @module "):
        raise ValueError("a module file starts with '// @module <path key>'")
    return first[len("// @module "):].rstrip()


def build_kit(base: str, build_id: str, out: Optional[str], zip_path: Optional[str], *, runner: Runner = subprocess.run,
              node: str = "node") -> Dict[str, Any]:
    base_dir = pathlib.Path(base).resolve()
    out_dir = pathlib.Path(out).resolve() if out else base_dir / "evolve-kit"
    zip_file = pathlib.Path(zip_path).resolve() if zip_path else out_dir.with_name(out_dir.name + ".zip")
    proc = runner([node, str(KIT_SCRIPT), "--base", str(base_dir), "--build-id", build_id, "--out", str(out_dir), "--zip", str(zip_file)],
                  capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise BrokerError("KIT_BUILD_FAILED", (proc.stderr or proc.stdout or "").strip()[-600:])
    result = json.loads(proc.stdout.strip().splitlines()[-1])
    result.update({"out": str(out_dir), "zip": str(zip_file)})
    return result


def push_kit(serial: Optional[str], zip_path: str, *, runner: Runner = subprocess.run, connect: Connect = _connect,
             via: str = "app-process", jar: Optional[str] = None) -> Dict[str, Any]:
    if not os.path.isfile(zip_path):
        raise _adb.AdbError("ADB_LOCAL_MISSING", zip_path)
    remote = f"{_adb.STAGING_DIR}/haipro-evolve-kit-{uuid.uuid4().hex}.zip"
    proc = runner([*_adb.adb_base(serial), "push", zip_path, remote], capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise _adb.AdbError("ADB_PUSH_FAILED", ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
    try:
        result = broker_call(serial, "hotpatch/kit/install", {"path": remote}, runner=runner, connect=connect, via=via, jar=jar)
    finally:
        runner([*_adb.adb_base(serial), "shell", "rm", "-f", remote], capture_output=True, text=True, check=False)
    result["pushedBytes"] = os.path.getsize(zip_path)
    return result


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro live hotpatch", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial")
    parser.add_argument("--via", choices=VIAS, default=None, help="broker transport (default app-process)")
    parser.add_argument("--broker-jar", help="broker jar on the phone for the root client (default: the running broker's)")
    sub = parser.add_subparsers(dest="command", required=True)
    kit = sub.add_parser("kit")
    kit_sub = kit.add_subparsers(dest="kit_command", required=True)
    build = kit_sub.add_parser("build")
    build.add_argument("--base", required=True, help="a build-split-hbc.cjs --out directory (app.js, *.modules.json, *.hbc)")
    build.add_argument("--build-id", required=True, help="the build id that base was signed with")
    build.add_argument("--out")
    build.add_argument("--zip")
    push = kit_sub.add_parser("push")
    push.add_argument("--zip", required=True)
    push.add_argument("--serial", dest="serial_sub")
    for name in ("enable", "status"):
        sub.add_parser(name).add_argument("--serial", dest="serial_sub")
    get = sub.add_parser("get")
    get.add_argument("key", nargs="?")
    get.add_argument("--query")
    get.add_argument("--limit", type=int)
    get.add_argument("--out")
    get.add_argument("--serial", dest="serial_sub")
    apply = sub.add_parser("apply")
    apply.add_argument("files", nargs="*")
    apply.add_argument("--remove", action="append", default=[])
    apply.add_argument("--note", default="")
    apply.add_argument("--wait-ms", type=int, default=DEFAULT_WAIT_MS)
    apply.add_argument("--serial", dest="serial_sub")
    reset = sub.add_parser("reset")
    reset.add_argument("--wait-ms", type=int, default=DEFAULT_WAIT_MS)
    reset.add_argument("--serial", dest="serial_sub")
    for device_cmd in (push, get, apply, reset, *(sub.choices[n] for n in ("enable", "status"))):
        device_cmd.add_argument("--via", dest="via_sub", choices=VIAS)
        device_cmd.add_argument("--broker-jar", dest="broker_jar_sub")
    return parser


def run(argv: Sequence[str], *, runner: Runner = subprocess.run, connect: Connect = _connect,
        env: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
    args = _parser().parse_args(list(argv))
    if args.command == "kit" and args.kit_command == "build":
        return build_kit(args.base, args.build_id, args.out, args.zip, runner=runner)
    serial = _adb.resolve_serial(getattr(args, "serial_sub", None) or args.serial, env=env, runner=runner)
    via = getattr(args, "via_sub", None) or args.via or "app-process"
    jar = getattr(args, "broker_jar_sub", None) or args.broker_jar
    if via == "app-process" and not jar:
        jar = policybus.broker_jar(serial, None, runner)  # once per command, not per call
    call = lambda action, spec=None, timeout=60.0: broker_call(serial, action, spec, timeout=timeout, runner=runner,  # noqa: E731
                                                               connect=connect, via=via, jar=jar)
    if args.command == "kit":
        return push_kit(serial, args.zip, runner=runner, connect=connect, via=via, jar=jar)
    if args.command == "enable":
        return call("hotpatch/enable")
    if args.command == "status":
        return call("hotpatch/status")
    if args.command == "get":
        if not args.key and args.out:
            raise ValueError("--out needs a KEY")
        spec: Dict[str, Any] = {"key": args.key} if args.key else {}
        if args.query is not None:
            spec["query"] = args.query
        if args.limit is not None:
            spec["limit"] = args.limit
        result = call("hotpatch/module/get", spec)
        if args.out and "source" in result:
            pathlib.Path(args.out).write_text(result["source"], encoding="utf-8")
            result = {k: v for k, v in result.items() if k != "source"}
            result["out"] = args.out
        return result
    if args.command == "apply":
        if not args.files and not args.remove:
            raise ValueError("apply needs module files or --remove KEY")
        modules = []
        for name in args.files:
            source = pathlib.Path(name).read_text(encoding="utf-8")
            modules.append({"key": module_key(source), "source": source})
        spec = {"waitMs": args.wait_ms, "note": args.note}
        if modules:
            spec["modules"] = modules
        if args.remove:
            spec["remove"] = list(args.remove)
        return call("hotpatch/apply", spec, timeout=args.wait_ms / 1000.0 + 30)
    if args.command == "reset":
        return call("hotpatch/reset", {"waitMs": args.wait_ms}, timeout=args.wait_ms / 1000.0 + 30)
    raise ValueError(f"unknown command {args.command}")


def main(argv: Sequence[str]) -> int:
    try:
        result = run(argv)
    except SystemExit as exc:  # argparse
        return int(exc.code or 0) if isinstance(exc.code, int) else 2
    except BrokerError as exc:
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

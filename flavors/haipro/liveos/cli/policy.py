# SPDX-License-Identifier: Apache-2.0
"""`haipro live policy …`: host tools for `haipro.policy/1` tables (Live-OS PR A1).

    haipro live policy lint TABLE_OR_PORT... [--port PORT.json]
    haipro live policy replay --trace T --recorded R --candidate C [--port P]
    haipro live policy diff A.json B.json [--port P]
    haipro live policy gen-builtins [--check]

Every command runs the same pure-Java kernel the phone runs (`system/live-kernel/java`, `PolicyCli`), compiled
once per source digest into `out/live-kernel-cli/<digest>/`, so a table that lints here parses on the phone.
Output is the kernel's JSON on stdout. Exit codes: 0 ok, 1 the check failed (lint refused a file, diff found a
difference, gen-builtins --check found drift), 2 usage or toolchain error.

Without `--port`, a table's port spec is `spec/live-policy/ports/<port.id>.json`.
"""

from __future__ import annotations

import argparse
import hashlib
import os
import pathlib
import shutil
import subprocess
import sys
from typing import Callable, List, Optional, Sequence

REPO_ROOT = pathlib.Path(__file__).resolve().parents[4]
KERNEL_SOURCES = "system/live-kernel/java"
SPEC_DIR = "spec/live-policy"
BUILTINS_JAVA = "system/live-kernel/java/com/haipro/live/policy/Builtins.java"
CACHE_DIR = "out/live-kernel-cli"
MAIN_CLASS = "com.haipro.live.policy.PolicyCli"
JDK_CANDIDATES = ("/opt/homebrew/opt/openjdk@17", "/usr/local/opt/openjdk@17", "/usr/lib/jvm/java-17-openjdk")

Runner = Callable[..., subprocess.CompletedProcess]


class ToolchainError(RuntimeError):
    """No usable JDK, or the kernel did not compile."""


def find_jdk(env: Optional[dict] = None) -> tuple[str, str]:
    """(javac, java): `$JAVA_HOME`, then a Homebrew / distro JDK 17, then PATH. Never the macOS /usr/bin stubs
    without a JDK behind them (they print "Unable to locate a Java Runtime")."""
    env = os.environ if env is None else env
    homes = [env.get("JAVA_HOME", "")] + list(JDK_CANDIDATES)
    for home in homes:
        if home and os.access(os.path.join(home, "bin", "javac"), os.X_OK):
            return os.path.join(home, "bin", "javac"), os.path.join(home, "bin", "java")
    javac, java = shutil.which("javac"), shutil.which("java")
    if javac and java and not javac.startswith("/usr/bin/"):
        return javac, java
    raise ToolchainError("no JDK 17 found: set JAVA_HOME (e.g. /opt/homebrew/opt/openjdk@17)")


def kernel_sources(root: pathlib.Path) -> List[pathlib.Path]:
    return sorted((root / KERNEL_SOURCES).rglob("*.java"))


def compile_kernel(root: pathlib.Path, javac: str, runner: Runner = subprocess.run) -> pathlib.Path:
    """Compiles the kernel into a cache directory keyed by the sources' digest; reuses it when present."""
    sources = kernel_sources(root)
    if not sources:
        raise ToolchainError(f"no kernel sources under {root / KERNEL_SOURCES}")
    digest = hashlib.sha256()
    for src in sources:
        digest.update(str(src.relative_to(root)).encode())
        digest.update(b"\0")
        digest.update(src.read_bytes())
    classes = root / CACHE_DIR / digest.hexdigest()[:16]
    marker = classes / ".complete"
    if marker.is_file():
        return classes
    staging = classes.with_name(classes.name + f".tmp{os.getpid()}")
    shutil.rmtree(staging, ignore_errors=True)
    staging.mkdir(parents=True)
    proc = runner([javac, "--release", "17", "-encoding", "UTF-8", "-d", str(staging), *map(str, sources)],
                  capture_output=True, text=True)
    if proc.returncode != 0:
        shutil.rmtree(staging, ignore_errors=True)
        raise ToolchainError("kernel did not compile:\n" + (proc.stderr or proc.stdout))
    (staging / ".complete").write_text("ok\n")
    shutil.rmtree(classes, ignore_errors=True)
    os.replace(staging, classes)
    return classes


def run_kernel(args: Sequence[str], root: pathlib.Path = REPO_ROOT, runner: Runner = subprocess.run) -> int:
    """Runs `PolicyCli args…`, passing its stdout / stderr through; returns its exit code."""
    javac, java = find_jdk()
    classes = compile_kernel(root, javac, runner)
    proc = runner([java, "-cp", str(classes), MAIN_CLASS, *args], capture_output=True, text=True)
    if proc.stdout:
        sys.stdout.write(proc.stdout)
    if proc.stderr:
        sys.stderr.write(proc.stderr)
    return proc.returncode


def _abs(path: str) -> str:
    return str(pathlib.Path(path).expanduser().resolve())


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro live policy", description="Lint, replay, diff and embed haipro.policy/1 tables.")
    sub = parser.add_subparsers(dest="command", required=True)
    lint = sub.add_parser("lint", help="validate tables (or port specs) exactly as a host would")
    lint.add_argument("files", nargs="+")
    lint.add_argument("--port", help="port spec; default spec/live-policy/ports/<port.id>.json")
    replay = sub.add_parser("replay", help="replay a trace through the recorded table and a candidate")
    replay.add_argument("--trace", required=True, help="haipro.decision-trace/1 JSON, haipro.policy-trace/1 JSON or a .ring file")
    replay.add_argument("--trace-id", help="only replay this decision trace record")
    replay.add_argument("--recorded", required=True, help="the table active when the trace was recorded")
    replay.add_argument("--candidate", required=True)
    replay.add_argument("--port", help="port spec; default from the recorded table's port.id")
    diff = sub.add_parser("diff", help="rule-level difference of two tables")
    diff.add_argument("a")
    diff.add_argument("b")
    diff.add_argument("--port")
    gen = sub.add_parser("gen-builtins", help="regenerate Builtins.java from spec/live-policy (or --check it)")
    gen.add_argument("--check", action="store_true", help="exit 1 if Builtins.java differs from what spec/ generates")
    return parser


def _port_for(table: str, port: Optional[str], root: pathlib.Path) -> str:
    if port:
        return _abs(port)
    import json

    try:
        data = json.loads(pathlib.Path(table).read_text(encoding="utf-8"))
        port_id = data["port"]["id"]
    except (OSError, ValueError, KeyError, TypeError) as exc:
        raise ToolchainError(f"cannot read port.id from {table}: {exc}; pass --port") from exc
    candidate = root / SPEC_DIR / "ports" / f"{port_id}.json"
    if not isinstance(port_id, str) or "/" in port_id or not candidate.is_file():
        raise ToolchainError(f"no port spec {candidate}; pass --port")
    return str(candidate)


def kernel_args(ns: argparse.Namespace, root: pathlib.Path) -> List[str]:
    spec = str(root / SPEC_DIR)
    if ns.command == "lint":
        return ["lint", *(["--port", _abs(ns.port)] if ns.port else ["--spec", spec]), *map(_abs, ns.files)]
    if ns.command == "replay":
        return ["replay", "--port", _port_for(ns.recorded, ns.port, root), "--trace", _abs(ns.trace),
                "--recorded", _abs(ns.recorded), "--candidate", _abs(ns.candidate),
                *(["--trace-id", ns.trace_id] if ns.trace_id else [])]
    if ns.command == "diff":
        return ["diff", *(["--port", _abs(ns.port)] if ns.port else ["--spec", spec]), _abs(ns.a), _abs(ns.b)]
    return ["gen-builtins", "--spec", spec, "--out", str(root / BUILTINS_JAVA), *(["--check"] if ns.check else [])]


def main(argv: Sequence[str], root: pathlib.Path = REPO_ROOT, runner: Runner = subprocess.run) -> int:
    ns = build_parser().parse_args(list(argv))
    try:
        return run_kernel(kernel_args(ns, root), root, runner)
    except ToolchainError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))

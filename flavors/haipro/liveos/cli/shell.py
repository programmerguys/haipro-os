# SPDX-License-Identifier: Apache-2.0
"""`haipro live shell …`: the host side of the SystemUI / Launcher3 warm-cut lane (spec §2.7, docs/live-os/shell-lane.md).

    units                                                   the registered shell units (shell/units.json)
    golden   --unit U [--serial S] [--pull DIR]             capture the golden copy on the device (idempotent)
    build    --unit U --backend tree|prebuilt [--apk PATH] [--out DIR] [--builder CFG] [--dry-run]
    diff     --unit U --apk PATH [--golden PATH]            code-only | res-drift | manifest, with the evidence
    cut      --unit U --apk PATH [--allow-soft-restart] [--no-cert-check] [--timeout S]
    status   [--unit U]
    rollback --unit U [--to prev|golden]
    drill    --unit U --poison no-start|pusher-dies|reboot-mid-trial

Every command takes ``--json`` (one JSON object on stdout) and ``--serial``. Exit codes follow the guard: 0 done /
committed, 10 rolled back to prev, 11 rolled back to golden, 12 rolled back with stop && start, 20 refused (nothing
changed), 1 other error; ``drill`` exits 0 when the drill passed.

The device side is ``/system_ext/bin/haipro-shell-guard`` (``shell/guard.sh``), installed or refreshed by ``golden``
and ``cut`` when its sha256 differs from this checkout. The trial runs detached on the device, so the guard finishes
commit or rollback even when adb or this process goes away; this command only polls ``status --id``.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import pathlib
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
import zipfile
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence, Tuple

from . import _adb
from ..shell import apkdiff, build_tree

SHELL_DIR = pathlib.Path(__file__).resolve().parents[1] / "shell"
UNITS_FILE = SHELL_DIR / "units.json"
GUARD_LOCAL = SHELL_DIR / "guard.sh"
RC_LOCAL = SHELL_DIR / "haipro-shell-guard.rc"
GUARD_REMOTE = "/system_ext/bin/haipro-shell-guard"
RC_REMOTE = "/system_ext/etc/init/haipro-shell-guard.rc"
DEVICE_ROOT = "/data/haipro/shell"
STAGING = "/data/local/tmp"
UNITS_SCHEMA = "haipro.shell-units/1"
CUT_SCHEMA = "haipro.shell-cut/1"
EXIT_BY_OUTCOME = {"committed": 0, "rolled_back_prev": 10, "rolled_back_golden": 11, "rejected": 20, "error": 1,
                   "aborted": 1, "noop": 0}
POISONS = ("no-start", "pusher-dies", "reboot-mid-trial")

Runner = Callable[..., subprocess.CompletedProcess]
Spawner = Callable[..., Any]


class ShellError(RuntimeError):
    """A refusal or failure with an upper-case ``code`` and the exit code to return."""

    def __init__(self, code: str, detail: str = "", exit_code: int = 1, **extra: Any) -> None:
        super().__init__(f"{code}: {detail}" if detail else code)
        self.code = code
        self.detail = detail
        self.exit_code = exit_code
        self.extra = extra


# ---------------------------------------------------------------- units


def load_units(path: pathlib.Path = UNITS_FILE) -> Dict[str, Dict[str, Any]]:
    data = json.loads(path.read_text(encoding="utf-8"))
    if data.get("schema") != UNITS_SCHEMA or not isinstance(data.get("units"), dict):
        raise ShellError("UNITS_INVALID", str(path))
    for name, unit in data["units"].items():
        for key in ("package", "process", "soongModule", "sources", "restart", "probe", "probeDeadlineMs",
                    "commitWindowMs"):
            if key not in unit:
                raise ShellError("UNITS_INVALID", f"{name}.{key} missing")
        if unit["restart"] not in ("kill", "force-stop"):
            raise ShellError("UNITS_INVALID", f"{name}.restart")
    return data["units"]


def ship_backend(repo_root: pathlib.Path) -> Optional[str]:
    """Contract with `haipro ship --hot` (flavors/haipro/ota/haipro_hot.py): "tree" when a source-tree builder is
    configured ($HAIPRO_SHELL_BUILDER), else None so the plan keeps blocking with exit code 3. `prebuilt` never
    answers here: it needs an APK that a source change alone cannot provide."""
    return "tree" if build_tree.ship_ready() else None


# ---------------------------------------------------------------- device


def _last_json(text: str) -> Optional[Dict[str, Any]]:
    for line in reversed((text or "").splitlines()):
        line = line.strip()
        if line.startswith("{"):
            try:
                value = json.loads(line)
            except ValueError:
                continue
            if isinstance(value, dict):
                return value
    return None


def _sha(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class Device:
    """One phone over adb: the guard, file transfer, and a few properties. ``runner`` / ``spawner`` stand in for
    subprocess.run / subprocess.Popen in tests."""

    def __init__(self, serial: str, runner: Runner = subprocess.run, spawner: Spawner = subprocess.Popen,
                 sleep: Callable[[float], None] = time.sleep, clock: Callable[[], float] = time.monotonic) -> None:
        self.serial = serial
        self.runner = runner
        self.spawner = spawner
        self.sleep = sleep
        self.clock = clock

    def sh(self, script: str, *, timeout: float = 60) -> subprocess.CompletedProcess:
        return _adb.root_shell(self.serial, script, runner=self.runner, timeout=timeout, check=False)

    def guard_cmd(self, *args: str) -> str:
        return "sh " + GUARD_REMOTE + " " + " ".join(shlex.quote(a) for a in args)

    def guard(self, *args: str, timeout: float = 240) -> Tuple[int, Dict[str, Any]]:
        proc = self.sh(self.guard_cmd(*args), timeout=timeout)
        out = _last_json(proc.stdout or "")
        if out is None:
            raise ShellError("GUARD_NO_ANSWER", ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
        return proc.returncode, out

    def adb(self, *args: str, timeout: float = 600) -> subprocess.CompletedProcess:
        return self.runner([*_adb.adb_base(self.serial), *args], capture_output=True, text=True, timeout=timeout,
                           check=False)

    def ensure_guard(self) -> Dict[str, Any]:
        """Installs / refreshes the guard and its boot rc when their sha256 differs from this checkout."""
        want = {GUARD_REMOTE: _sha(GUARD_LOCAL), RC_REMOTE: _sha(RC_LOCAL)}
        proc = self.sh(f"sha256sum {GUARD_REMOTE} {RC_REMOTE} 2>/dev/null; true")
        have = {}
        for line in (proc.stdout or "").splitlines():
            parts = line.split()
            if len(parts) >= 2:
                for remote in want:  # keyed by file name: sha256sum may print the path it was given differently
                    if parts[-1].endswith("/" + remote.rsplit("/", 1)[1]):
                        have[remote] = parts[0]
        installed = []
        for remote, local, mode in ((GUARD_REMOTE, GUARD_LOCAL, "0755"), (RC_REMOTE, RC_LOCAL, "0644")):
            if have.get(remote) != want[remote]:
                _adb.atomic_push(self.serial, str(local), remote, mode=mode, runner=self.runner)
                installed.append(remote)
        return {"guardSha256": want[GUARD_REMOTE], "installed": installed}

    def push_tmp(self, local: pathlib.Path, sha: str) -> str:
        remote = f"{STAGING}/haipro-shell-{sha[:16]}.apk"
        proc = self.adb("push", str(local), remote)
        if proc.returncode != 0:
            raise ShellError("ADB_PUSH_FAILED", ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
        return remote

    def pull_golden(self, unit: str, golden: Mapping[str, Any], dest: pathlib.Path) -> pathlib.Path:
        """Copies the device's golden APK to ``dest`` (via a world-readable temp copy; /data needs root)."""
        sha = str(golden["sha256"])
        if dest.is_file() and _sha(dest) == sha:
            return dest
        src = f"{DEVICE_ROOT}/{unit}/golden/{golden['apk']}"
        tmp = f"{STAGING}/haipro-golden-{sha[:16]}.apk"
        self.sh(f"cp {shlex.quote(src)} {tmp} && chmod 0644 {tmp}")
        dest.parent.mkdir(parents=True, exist_ok=True)
        part = dest.with_suffix(".part")
        proc = self.adb("pull", tmp, str(part))
        self.sh(f"rm -f {tmp}")
        if proc.returncode != 0 or not part.is_file() or _sha(part) != sha:
            part.unlink(missing_ok=True)
            raise ShellError("GOLDEN_PULL_FAILED", ((proc.stderr or "") + (proc.stdout or "")).strip()[-300:])
        os.replace(part, dest)
        return dest


def _cache_dir(serial: str, unit: str) -> pathlib.Path:
    base = os.environ.get("HAIPRO_SHELL_CACHE") or os.path.join(
        os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache"), "haipro", "live-shell")
    safe = "".join(c if c.isalnum() or c in "._-" else "_" for c in serial)
    return pathlib.Path(base) / safe / unit


def _golden(dev: Device, unit: str) -> Dict[str, Any]:
    rc, out = dev.guard("golden", unit, timeout=180)
    if rc != 0 or not out.get("ok"):
        raise ShellError(str(out.get("code") or "GOLDEN_FAILED"), str(out.get("detail") or ""), rc or 1)
    return out["golden"]


def _local_golden(dev: Device, unit: str, golden: Mapping[str, Any]) -> pathlib.Path:
    return dev.pull_golden(unit, golden, _cache_dir(dev.serial, unit) / f"{golden['sha256']}.apk")


# ---------------------------------------------------------------- certificates


def _apksigner() -> Optional[str]:
    found = shutil.which("apksigner")
    if found:
        return found
    for root in (os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
                 os.path.expanduser("~/Library/Android/sdk")):
        tools = pathlib.Path(root or "") / "build-tools"
        if root and tools.is_dir():
            for version in sorted(tools.iterdir(), reverse=True):
                if (version / "apksigner").is_file():
                    return str(version / "apksigner")
    return None


def certs_of(path: pathlib.Path, runner: Runner = subprocess.run) -> List[str]:
    info = apkdiff.signer_certs(str(path))
    if info["certs"]:
        return list(info["certs"])  # type: ignore[arg-type]
    signer = _apksigner()
    if not signer:
        return []
    proc = runner([signer, "verify", "--print-certs", str(path)], capture_output=True, text=True, check=False)
    return [line.split(":", 1)[1].strip().lower() for line in (proc.stdout or "").splitlines()
            if "certificate SHA-256 digest:" in line]


def check_certs(candidate: pathlib.Path, golden: pathlib.Path, runner: Runner = subprocess.run) -> Dict[str, Any]:
    cand, gold = certs_of(candidate, runner), certs_of(golden, runner)
    if not cand or not gold:
        raise ShellError("CERT_CHECK_UNAVAILABLE",
                         "no v2/v3 signature block and no apksigner; pass --no-cert-check only for a test build", 20)
    if sorted(cand) != sorted(gold):
        raise ShellError("CERT_MISMATCH", "candidate certificate differs from the APK in service; the package "
                         "manager would drop the package at the next boot", 20, candidate=cand, golden=gold)
    return {"certs": cand}


# ---------------------------------------------------------------- the cut


def _stage(dev: Device, unit: str, apk: pathlib.Path) -> Tuple[str, int]:
    """Pushes ``apk`` to the staging dir and has the guard copy it into stage/ -> (sha256, push ms)."""
    sha = _sha(apk)
    t0 = time.monotonic()
    remote = dev.push_tmp(apk, sha)
    pushed_ms = int((time.monotonic() - t0) * 1000)
    rc, out = dev.guard("stage", unit, remote, sha, timeout=120)
    dev.sh(f"rm -f {shlex.quote(remote)}")
    if rc != 0 or not out.get("ok"):
        raise ShellError(str(out.get("code") or "STAGE_FAILED"), str(out.get("detail") or ""), rc or 1)
    return sha, pushed_ms


def _new_id(prefix: str = "h") -> str:
    return f"{prefix}{int(time.time() * 1000)}-{uuid.uuid4().hex[:6]}"


def _poll(dev: Device, unit: str, cut_id: str, timeout: float) -> Dict[str, Any]:
    """Polls the detached trial until results/<id>.json exists; finishes an orphaned trial with `recover`."""
    deadline = dev.clock() + timeout
    last_error = ""
    while dev.clock() < deadline:
        try:
            rc, out = dev.guard("status", unit, "--id", cut_id, timeout=30)
        except (ShellError, _adb.AdbError) as exc:
            last_error = str(exc)  # adb dropped: the guard carries on, keep asking
            dev.sleep(1.0)
            continue
        if out.get("done"):
            return out["result"]
        if out.get("orphan") and out.get("pendingId") == cut_id:
            dev.guard("recover", unit, timeout=240)
            continue
        dev.sleep(0.5)
    raise ShellError("CUT_TIMEOUT", f"no result for {cut_id} after {timeout:.0f}s {last_error}".strip())


def cut(dev: Device, unit: str, apk: pathlib.Path, *, allow_soft_restart: bool = False, cert_check: bool = True,
        timeout: float = 240, pusher: Optional[str] = None, units: Optional[Mapping[str, Any]] = None,
        detach: bool = True, cut_id: Optional[str] = None, on_detached: Optional[Callable[[str], None]] = None,
        guard_info: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    """diff → stage → guard cut --detach → poll. Returns the `cut --json` object (spec §2.7)."""
    units = units or load_units()
    if unit not in units:
        raise ShellError("UNKNOWN_UNIT", unit, 20)
    if not apk.is_file():
        raise ShellError("APK_MISSING", str(apk), 20)
    guard_info = guard_info or dev.ensure_guard()
    golden = _golden(dev, unit)
    golden_local = _local_golden(dev, unit, golden)
    try:
        diff = apkdiff.classify(str(golden_local), str(apk))
    except apkdiff.ApkDiffError as exc:
        raise ShellError(exc.code, exc.detail, 20) from exc
    cls = str(diff["class"])
    if cls == "manifest" and not allow_soft_restart:
        raise ShellError("SOFT_RESTART_NOT_ALLOWED", "the manifest changed: the package manager only sees it after "
                         "stop && start (kills every app); pass --allow-soft-restart", 20, diff=diff)
    certs = check_certs(apk, golden_local, dev.runner) if cert_check else {"certs": None, "skipped": True}
    sha, pushed_ms = _stage(dev, unit, apk)
    cut_id = cut_id or _new_id()
    who = pusher or f"host-{os.getpid()}"
    args = ["cut", unit, "--class", cls, "--id", cut_id, "--pusher", who]
    if detach:
        rc, started = dev.guard(*args, "--detach", timeout=60)
        if rc != 0 or not started.get("ok"):
            raise ShellError(str(started.get("code") or "CUT_FAILED"), str(started.get("detail") or ""), rc or 1)
        if on_detached:
            on_detached(cut_id)
        result = _poll(dev, unit, cut_id, timeout)
    else:
        _rc, result = dev.guard(*args, timeout=timeout)
    outcome = str(result.get("outcome") or "error")
    exit_code = int(result.get("exit", EXIT_BY_OUTCOME.get(outcome, 1)))
    warnings: List[str] = []
    if outcome == "committed" and not cert_check and not apkdiff.signer_certs(str(apk))["certs"]:
        warnings.append("UNSIGNED_ACTIVE: the active APK has no v2/v3 signature; the package manager may drop the "
                        "package at the next boot. Roll back (`--to golden`) before any reboot.")
    return {
        "schema": CUT_SCHEMA,
        "unit": unit,
        "id": cut_id,
        "sha256": sha,
        "class": cls,
        "pushedMs": pushed_ms,
        "swapMs": result.get("swapMs"),
        "restartMs": result.get("restartMs"),
        "probeMs": result.get("probeMs"),
        "recoverMs": result.get("recoverMs"),
        "totalMs": result.get("totalMs"),
        "outcome": outcome,
        "reason": result.get("reason"),
        "code": result.get("code"),
        "exit": exit_code,
        "pidBefore": result.get("pidBefore") or None,
        "pidAfter": result.get("pidAfter") or None,
        "goldenSha256": golden["sha256"],
        "guard": guard_info,
        "certCheck": certs,
        "warnings": warnings,
        "diff": {"class": cls, "reasons": diff["reasons"], "resources": {k: diff["resources"][k]  # type: ignore[index]
                                                                          for k in ("moved", "removed", "added")}},
    }


# ---------------------------------------------------------------- drills


def poison_no_start(golden: pathlib.Path, out: pathlib.Path) -> pathlib.Path:
    """The golden APK with classes.dex truncated to its first 112 bytes (a dex header): the process cannot start."""
    with zipfile.ZipFile(golden) as src, zipfile.ZipFile(out, "w") as dst:
        for info in src.infolist():
            data = src.read(info)
            if info.filename == "classes.dex":
                data = data[:112]
            dst.writestr(info, data)
    return out


def benign_variant(golden: pathlib.Path, out: pathlib.Path, tag: str) -> pathlib.Path:
    """The golden APK with a different zip comment: the same code and resources under a new sha256."""
    with zipfile.ZipFile(golden) as src, zipfile.ZipFile(out, "w") as dst:
        for info in src.infolist():
            dst.writestr(info, src.read(info))
        dst.comment = f"haipro-shell-drill {tag}".encode()
    return out


def _rescue_lines(dev: Device, since: str) -> List[str]:
    proc = dev.adb("logcat", "-d", "-b", "all", "-T", since, "-s", "RescueParty:V", "PackageWatchdog:V", timeout=60)
    return [line for line in (proc.stdout or "").splitlines()
            if line.strip() and not line.startswith("-----") and ("RescueParty" in line or "PackageWatchdog" in line)]


def _device_epoch(dev: Device) -> str:
    proc = dev.adb("shell", "date", "+%s", timeout=30)
    value = (proc.stdout or "").strip()
    return f"{value}.000" if value.isdigit() else "0.000"


def _requarantine_refused(dev: Device, unit: str, apk: pathlib.Path) -> bool:
    try:
        _stage(dev, unit, apk)
    except ShellError as exc:
        return exc.exit_code == 20 and exc.code == "QUARANTINED"
    return False


def _wait_phase(dev: Device, unit: str, cut_id: str, phases: Sequence[str], timeout: float) -> str:
    deadline = dev.clock() + timeout
    while dev.clock() < deadline:
        try:
            _rc, out = dev.guard("status", unit, "--id", cut_id, timeout=30)
        except (ShellError, _adb.AdbError):
            dev.sleep(0.2)
            continue
        if out.get("done"):
            return "done"
        if out.get("phase") in phases:
            return str(out["phase"])
        dev.sleep(0.1)
    raise ShellError("DRILL_TIMEOUT", f"trial {cut_id} never reached {'/'.join(phases)}")


def drill(dev: Device, unit: str, poison: str, *, timeout: float = 240, workdir: Optional[pathlib.Path] = None,
          boot_timeout: float = 300) -> Dict[str, Any]:
    """Runs one poison drill (spec §5.5 device DoD 3–5) and says whether the guard did its job."""
    if poison not in POISONS:
        raise ShellError("BAD_ARGS", f"poison {poison}", 20)
    dev.ensure_guard()
    golden = _golden(dev, unit)
    golden_local = _local_golden(dev, unit, golden)
    tmp = pathlib.Path(tempfile.mkdtemp(prefix="haipro-shell-drill-", dir=str(workdir) if workdir else None))
    since = _device_epoch(dev)
    report: Dict[str, Any] = {"schema": "haipro.shell-drill/1", "unit": unit, "poison": poison}
    if poison == "no-start":
        bad = poison_no_start(golden_local, tmp / f"{unit}-no-start.apk")
        res = cut(dev, unit, bad, cert_check=False, timeout=timeout, pusher="drill-no-start")
        refused = _requarantine_refused(dev, unit, bad)
        rescue = _rescue_lines(dev, since)
        report.update(cut=res, quarantineRefusesRepush=refused, rescueLines=rescue[:20],
                      passed=res["outcome"].startswith("rolled_back") and refused and not rescue
                      and (res.get("recoverMs") is None or res["recoverMs"] <= 5000))
    elif poison == "pusher-dies":
        bad = poison_no_start(golden_local, tmp / f"{unit}-pusher-dies.apk")
        cut_id = _new_id("d")
        holder: Dict[str, Any] = {}

        def foreground(cid: str) -> None:
            # A foreground `cut` held by an adb client that we kill once the candidate is in place.
            cmd = [*_adb.adb_base(dev.serial), "shell", "su 0 sh -c " + shlex.quote(dev.guard_cmd(
                "cut", unit, "--class", "code-only", "--id", cid, "--pusher", "drill-pusher-dies"))]
            holder["proc"] = dev.spawner(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            phase = _wait_phase(dev, unit, cid, ("swapped", "restarted"), 60)
            holder["phase"] = phase
            holder["proc"].kill()

        res = _cut_with(dev, unit, bad, cut_id, foreground, timeout)
        report.update(cut=res, killedAtPhase=holder.get("phase"),
                      passed=res["outcome"].startswith("rolled_back"))
    else:
        variant = benign_variant(golden_local, tmp / f"{unit}-reboot.apk", _new_id("r"))
        cut_id = _new_id("b")

        def reboot_mid_trial(cid: str) -> None:
            _wait_phase(dev, unit, cid, ("restarted",), 60)
            dev.adb("reboot", timeout=60)

        stage_and_start(dev, unit, variant, cut_id, reboot_mid_trial)
        dev.adb("wait-for-device", timeout=boot_timeout)
        deadline = dev.clock() + boot_timeout
        booted = False
        while dev.clock() < deadline:
            proc = dev.adb("shell", "getprop", "sys.boot_completed", timeout=30)
            if (proc.stdout or "").strip() == "1":
                booted = True
                break
            dev.sleep(2)
        rc, status = dev.guard("status", unit, timeout=60)
        rc_id, by_id = dev.guard("status", unit, "--id", cut_id, timeout=60)
        result = by_id.get("result") or {}
        report.update(booted=booted, status=status, result=result,
                      passed=booted and status.get("pending") is None and result.get("op") == "boot"
                      and str(result.get("outcome", "")).startswith("rolled_back"))
    shutil.rmtree(tmp, ignore_errors=True)
    return report


def stage_and_start(dev: Device, unit: str, apk: pathlib.Path, cut_id: str,
                    after_start: Callable[[str], None]) -> None:
    """Stages ``apk`` and starts a detached trial, then hands control to ``after_start`` (drills)."""
    _stage(dev, unit, apk)
    rc, started = dev.guard("cut", unit, "--class", "code-only", "--id", cut_id, "--pusher", "drill", "--detach")
    if rc != 0:
        raise ShellError(str(started.get("code") or "CUT_FAILED"), str(started.get("detail") or ""), rc)
    after_start(cut_id)


def _cut_with(dev: Device, unit: str, apk: pathlib.Path, cut_id: str, start: Callable[[str], None],
              timeout: float) -> Dict[str, Any]:
    sha, _pushed = _stage(dev, unit, apk)
    start(cut_id)
    result = _poll(dev, unit, cut_id, timeout)
    return {"id": cut_id, "sha256": sha, "outcome": result.get("outcome"), "reason": result.get("reason"),
            "recoverMs": result.get("recoverMs"), "exit": result.get("exit"), "result": result}


# ---------------------------------------------------------------- main


def _emit(args: argparse.Namespace, obj: Mapping[str, Any], human: str) -> None:
    if args.json:
        print(json.dumps(obj, sort_keys=True))
    else:
        print(human)


def _device(args: argparse.Namespace, runner: Runner, spawner: Spawner) -> Device:
    return Device(_adb.resolve_serial(args.serial, runner=runner), runner=runner, spawner=spawner)


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="haipro live shell", description=__doc__.split("\n\n")[0])
    sub = parser.add_subparsers(dest="command", required=True)

    def add(name: str, unit: str = "required") -> argparse.ArgumentParser:
        p = sub.add_parser(name)
        p.add_argument("--json", action="store_true")
        p.add_argument("--serial")
        if unit == "required":
            p.add_argument("--unit", required=True)
        elif unit == "optional":
            p.add_argument("--unit")
        return p

    add("units", unit="none")
    p = add("golden")
    p.add_argument("--pull", metavar="DIR")
    p = add("build")
    p.add_argument("--backend", required=True, choices=("tree", "prebuilt"))
    p.add_argument("--apk")
    p.add_argument("--out", default=None)
    p.add_argument("--builder")
    p.add_argument("--dry-run", action="store_true")
    p = add("diff")
    p.add_argument("--apk", required=True)
    p.add_argument("--golden")
    p = add("cut")
    p.add_argument("--apk", required=True)
    p.add_argument("--allow-soft-restart", action="store_true")
    p.add_argument("--no-cert-check", action="store_true")
    p.add_argument("--timeout", type=float, default=240)
    add("status", unit="optional")
    p = add("rollback")
    p.add_argument("--to", choices=("prev", "golden"), default="prev")
    p = add("drill")
    p.add_argument("--poison", required=True, choices=POISONS)
    p.add_argument("--timeout", type=float, default=240)
    return parser


def main(argv: Sequence[str], *, runner: Runner = subprocess.run, spawner: Spawner = subprocess.Popen,
         repo_root: Optional[pathlib.Path] = None) -> int:
    args = _parser().parse_args(list(argv))
    root = repo_root or SHELL_DIR.parents[3]
    try:
        return _dispatch(args, runner, spawner, root)
    except (ShellError, _adb.AdbError, build_tree.BuildError, apkdiff.ApkDiffError) as exc:
        exit_code = getattr(exc, "exit_code", None) or (20 if isinstance(exc, build_tree.BuildError)
                                                         and exc.code.startswith("BUILDER_") else 1)
        obj = {"ok": False, "code": exc.code, "detail": exc.detail, "exit": exit_code,
               **getattr(exc, "extra", {})}
        if args.json:
            print(json.dumps(obj, sort_keys=True))
        else:
            print(f"error: {exc}", file=sys.stderr)
        return exit_code


def _dispatch(args: argparse.Namespace, runner: Runner, spawner: Spawner, root: pathlib.Path) -> int:
    units = load_units()
    if args.command == "units":
        _emit(args, {"ok": True, "schema": UNITS_SCHEMA, "units": units},
              "\n".join(f"{n}\t{u['package']}\t{u['soongModule']}\trestart={u['restart']}" for n, u in units.items()))
        return 0
    unit = getattr(args, "unit", None)
    if unit is not None and unit not in units:
        raise ShellError("UNKNOWN_UNIT", f"{unit} (known: {', '.join(units)})", 20)

    if args.command == "build":
        out = pathlib.Path(args.out) if args.out else root / ".tmp-verify" / "live-shell" / unit
        if args.backend == "prebuilt":
            if not args.apk:
                raise ShellError("BAD_ARGS", "--backend prebuilt needs --apk", 20)
            record = build_tree.copy_prebuilt(unit, pathlib.Path(args.apk), out)
        else:
            record = build_tree.build(root, unit, units[unit], out, builder=args.builder, runner=runner,
                                      dry_run=args.dry_run)
        _emit(args, {"ok": True, **record}, f"{unit}: {record.get('apk') or 'dry run'}"
              + (f" sha256={record['sha256']}" if record.get("sha256") else ""))
        return 0

    if args.command == "diff" and args.golden:
        report = apkdiff.classify(args.golden, args.apk)
        _emit(args, {"ok": True, "unit": unit, **report}, f"{report['class']}: " + "; ".join(report["reasons"]))
        return 0

    dev = _device(args, runner, spawner)
    info = dev.ensure_guard()  # every device command talks to the guard; install / refresh it first
    if args.command == "golden":
        golden = _golden(dev, unit)
        pulled = None
        if args.pull:
            pulled = str(dev.pull_golden(unit, golden, pathlib.Path(args.pull) / str(golden["apk"])))
        _emit(args, {"ok": True, "unit": unit, "golden": golden, "guard": info, "pulled": pulled},
              f"{unit}: {golden['path']} sha256={golden['sha256']}" + (f" → {pulled}" if pulled else ""))
        return 0
    if args.command == "diff":
        golden = _golden(dev, unit)
        report = apkdiff.classify(str(_local_golden(dev, unit, golden)), args.apk)
        _emit(args, {"ok": True, "unit": unit, **report}, f"{report['class']}: " + "; ".join(report["reasons"]))
        return 0
    if args.command == "cut":
        res = cut(dev, unit, pathlib.Path(args.apk), allow_soft_restart=args.allow_soft_restart,
                  cert_check=not args.no_cert_check, timeout=args.timeout, units=units, guard_info=info)
        _emit(args, res, f"{unit}: {res['outcome']} ({res['class']}) swap={res['swapMs']}ms "
              f"restart={res['restartMs']}ms probe={res['probeMs']}ms pid {res['pidBefore']}→{res['pidAfter']}"
              + "".join(f"\nwarning: {w}" for w in res["warnings"]))
        return int(res["exit"])
    if args.command == "status":
        rc, out = dev.guard("status", *([unit] if unit else []), timeout=60)
        _emit(args, out, json.dumps(out, indent=2, sort_keys=True))
        return 0 if rc == 0 else rc
    if args.command == "rollback":
        rc, out = dev.guard("rollback", unit, args.to, timeout=240)
        _emit(args, out, f"{unit}: {out.get('outcome') or out.get('code')}")
        return rc
    if args.command == "drill":
        report = drill(dev, unit, args.poison, timeout=args.timeout)
        _emit(args, report, f"{unit} drill {args.poison}: {'PASS' if report['passed'] else 'FAIL'}")
        return 0 if report["passed"] else 1
    raise ShellError("BAD_ARGS", args.command, 20)


__all__ = ("load_units", "ship_backend", "Device", "cut", "drill", "check_certs", "poison_no_start",
           "benign_variant", "main")

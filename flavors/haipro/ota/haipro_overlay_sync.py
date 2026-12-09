#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Wireless incremental OverlayFS hot-sync tool for userdebug beta devices.

Inspired by AOSP `adevice` and Android OverlayFS (`adb remount`), this tool
performs file-level SHA-256 + mode incremental syncing from local AOSP product
output directories (system, system_ext, product) to a userdebug device over
USB or wireless ADB, restoring SELinux labels via device-native `restorecon`.

Safety guarantees:
- Strictly separates pure app/priv-app/framework JAR changes (targeted or
  userspace soft-restart `stop && start`) from high-risk system changes
  (sepolicy, init.rc, kernel/boot images, fstab, linker, APEX) which require
  a full reboot and are BLOCKED by default unless --allow-reboot is passed.
- Strict partition boundary enforcement: device manifest entries must match
  `/{partition}/{rel_path}` within allowed partitions; diff/delete only operate
  on scanned partitions, and untouched partitions are preserved when persisting
  the manifest.
- --dry-run performs ZERO ADB write operations.
- --reset-overlay restores clean partitions (clears manifest, re-enables
  dm-verity, reboots).
- Never uses shell=True; every remote path is validated against control
  characters / traversal and quoted via shlex.quote(); every local path is
  resolved to an absolute path before passing to adb push.
- Pure Python standard library. Complies with HaiPro v2.0 red-line rules
  (no io_uring, no mlock, no memfd_create, no eBPF).
"""

from __future__ import annotations

import argparse
import dataclasses
import hashlib
import json
import os
import pathlib
import posixpath
import re
import shlex
import subprocess
import sys
import tempfile
import time
from typing import Any, Callable, Sequence

SCHEMA_VERSION = 1
DEFAULT_PARTITIONS: tuple[str, ...] = ("system", "system_ext", "product")
ALLOWED_PARTITIONS: frozenset[str] = frozenset(DEFAULT_PARTITIONS)
DEFAULT_DEVICE_MANIFEST = "/data/local/tmp/haipro_overlay_manifest.json"
HASH_CHUNK_BYTES = 65536

# Exit codes
EXIT_OK = 0
EXIT_ERROR = 1
EXIT_BLOCKED_HIGH_RISK = 2


class SyncError(RuntimeError):
    """Raised when overlay sync cannot proceed safely."""


@dataclasses.dataclass(frozen=True)
class FileRecord:
    device_path: str
    partition: str
    rel_path: str
    sha256: str
    size: int
    mode: str

    def to_manifest_entry(self) -> dict[str, Any]:
        return {
            "partition": self.partition,
            "rel_path": self.rel_path,
            "sha256": self.sha256,
            "size": self.size,
            "mode": self.mode,
        }

    @classmethod
    def from_manifest_entry(cls, device_path: str, entry: dict[str, Any]) -> "FileRecord":
        partition = entry.get("partition")
        rel_path = entry.get("rel_path")
        if not isinstance(partition, str) or partition not in ALLOWED_PARTITIONS:
            raise SyncError(
                f"Manifest entry for {device_path!r} has disallowed partition {partition!r}; "
                f"allowed: {sorted(ALLOWED_PARTITIONS)}"
            )
        if not isinstance(rel_path, str) or not rel_path or rel_path.startswith("/"):
            raise SyncError(f"Manifest entry for {device_path!r} has invalid rel_path {rel_path!r}")
        validate_safe_path(rel_path)
        validate_safe_path(device_path)
        expected_device_path = f"/{partition}/{posixpath.normpath(rel_path)}"
        if device_path != expected_device_path or posixpath.normpath(rel_path) != rel_path:
            raise SyncError(
                f"Manifest path boundary violation: {device_path!r} does not match "
                f"expected /{partition}/{rel_path}"
            )
        sha256_val = entry.get("sha256")
        mode_val = entry.get("mode")
        if not isinstance(sha256_val, str) or not sha256_val:
            raise SyncError(f"Manifest entry for {device_path!r} missing valid sha256")
        if not isinstance(mode_val, str) or not re.match(r"^[0-7]{3,4}$", mode_val):
            raise SyncError(f"Manifest entry for {device_path!r} has invalid mode {mode_val!r}")
        return cls(
            device_path=device_path,
            partition=partition,
            rel_path=rel_path,
            sha256=sha256_val,
            size=int(entry.get("size", 0)),
            mode=mode_val,
        )


@dataclasses.dataclass
class SyncDiff:
    added: list[FileRecord] = dataclasses.field(default_factory=list)
    modified: list[FileRecord] = dataclasses.field(default_factory=list)
    deleted: list[str] = dataclasses.field(default_factory=list)
    unchanged: list[str] = dataclasses.field(default_factory=list)

    @property
    def changed_paths(self) -> list[str]:
        return sorted(
            [r.device_path for r in self.added]
            + [r.device_path for r in self.modified]
            + list(self.deleted)
        )

    @property
    def has_changes(self) -> bool:
        return bool(self.added or self.modified or self.deleted)


@dataclasses.dataclass
class RiskAssessment:
    restart_action: str  # "none" | "targeted_restart" | "soft_restart" | "reboot_required"
    high_risk_paths: list[dict[str, str]] = dataclasses.field(default_factory=list)
    targeted_components: list[str] = dataclasses.field(default_factory=list)
    blocked: bool = False
    reason: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "restart_action": self.restart_action,
            "high_risk_paths": self.high_risk_paths,
            "targeted_components": self.targeted_components,
            "blocked": self.blocked,
            "reason": self.reason,
        }


# High-risk rules requiring a full device reboot.
HIGH_RISK_PATTERNS: tuple[tuple[re.Pattern[str], str], ...] = (
    (re.compile(r"(^|/)etc/selinux(/|$)"), "SELinux policy directory change requires full reboot"),
    (re.compile(r"(^|/)(plat_|system_ext_|product_|vendor_)?sepolicy(\.[^/]+)?$"), "SELinux policy file change requires full reboot"),
    (re.compile(r"(^|/)(plat_|system_ext_|product_|vendor_)?(file|property|seapp|service)_contexts(\.[^/]+)?$"), "SELinux contexts change requires full reboot"),
    (re.compile(r"\.(cil|te)$"), "SELinux policy source/CIL change requires full reboot"),
    (re.compile(r"(^|/)etc/init(/|$)"), "init.rc service definition change requires full reboot"),
    (re.compile(r"\.rc$"), "init rc script change requires full reboot"),
    (re.compile(r"(^|/)(boot|init_boot|vendor_boot|dtbo|vbmeta)\.img$"), "Kernel/boot partition image requires full reboot"),
    (re.compile(r"\.ko$"), "Kernel module (.ko) change requires full reboot"),
    (re.compile(r"(^|/)fstab\.[^/]+$"), "fstab mount layout change requires full reboot"),
    (re.compile(r"(^|/)apex/[^/]+\.apex$"), "APEX package change requires APEX install/reboot flow"),
    (re.compile(r"(^|/)bin/linker(64)?$"), "Dynamic linker change requires full reboot"),
    (re.compile(r"(^|/)lib(64)?/libc\.so$"), "Bionic libc change requires full reboot"),
)

# Pure app APK / dexopt paths eligible for targeted restart when no system/framework
# files are touched.
APP_DIR_RE = re.compile(r"^/(?:system|system_ext|product)/app/([^/]+)/")
PRIV_APP_DIR_RE = re.compile(r"^/(?:system|system_ext|product)/priv-app/([^/]+)/")


def validate_safe_path(path_str: str) -> None:
    """Reject control characters, NUL bytes, and parent traversal in paths."""
    if not path_str:
        raise SyncError("Empty path is not allowed")
    if "\x00" in path_str or "\n" in path_str or "\r" in path_str:
        raise SyncError(f"Unsafe control character in path: {path_str!r}")
    parts = pathlib.PurePosixPath(path_str).parts
    if ".." in parts:
        raise SyncError(f"Parent directory traversal is not allowed: {path_str!r}")


def sha256_file(path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(HASH_CHUNK_BYTES)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def infer_mode(local_path: pathlib.Path, rel_posix: str) -> str:
    st_mode = local_path.stat().st_mode
    parts = pathlib.PurePosixPath(rel_posix).parts
    if (st_mode & 0o111) or (parts and parts[0] in ("bin", "xbin")):
        return "0755"
    return "0644"


def scan_local_partitions(
    product_out: pathlib.Path,
    partitions: Sequence[str] = DEFAULT_PARTITIONS,
) -> tuple[dict[str, FileRecord], dict[str, pathlib.Path], tuple[str, ...]]:
    """Scan local build output directories and return (records, local_paths, scanned_partitions)."""
    root = product_out.resolve()
    if not root.is_dir():
        raise SyncError(f"Local product output directory does not exist: {root}")

    records: dict[str, FileRecord] = {}
    local_paths: dict[str, pathlib.Path] = {}
    scanned_partitions: list[str] = []

    for partition in partitions:
        if partition not in ALLOWED_PARTITIONS:
            raise SyncError(f"Unsupported partition {partition!r}; allowed: {DEFAULT_PARTITIONS}")
        part_dir = root / partition
        if not part_dir.is_dir():
            continue
        if partition not in scanned_partitions:
            scanned_partitions.append(partition)
        for dirpath, dirnames, filenames in os.walk(part_dir, followlinks=False):
            dirnames.sort()
            filenames.sort()
            base = pathlib.Path(dirpath)
            for fname in filenames:
                fpath = base / fname
                if fpath.is_symlink() or not fpath.is_file():
                    continue
                rel_posix = fpath.relative_to(part_dir).as_posix()
                validate_safe_path(rel_posix)
                device_path = f"/{partition}/{rel_posix}"
                validate_safe_path(device_path)
                rec = FileRecord(
                    device_path=device_path,
                    partition=partition,
                    rel_path=rel_posix,
                    sha256=sha256_file(fpath),
                    size=fpath.stat().st_size,
                    mode=infer_mode(fpath, rel_posix),
                )
                records[device_path] = rec
                local_paths[device_path] = fpath.resolve()

    if not scanned_partitions:
        raise SyncError(
            f"None of the requested partitions {list(partitions)} exist under {root}"
        )

    return records, local_paths, tuple(scanned_partitions)


def compute_diff(
    local_records: dict[str, FileRecord],
    device_records: dict[str, FileRecord],
    *,
    scoped_partitions: Sequence[str] | None = None,
) -> SyncDiff:
    """Compute incremental diff restricted strictly to scoped_partitions."""
    scope = frozenset(scoped_partitions) if scoped_partitions is not None else None
    diff = SyncDiff()

    for path in sorted(local_records):
        local = local_records[path]
        if scope is not None and local.partition not in scope:
            continue
        remote = device_records.get(path)
        if remote is None:
            diff.added.append(local)
        elif local.sha256 != remote.sha256 or local.mode != remote.mode:
            diff.modified.append(local)
        else:
            diff.unchanged.append(path)

    for path in sorted(device_records):
        remote = device_records[path]
        if scope is not None and remote.partition not in scope:
            continue
        if path not in local_records:
            diff.deleted.append(path)

    return diff


def classify_high_risk(device_path: str) -> str | None:
    for pattern, reason in HIGH_RISK_PATTERNS:
        if pattern.search(device_path):
            return reason
    return None


def assess_risk(diff: SyncDiff, *, allow_reboot: bool = False) -> RiskAssessment:
    if not diff.has_changes:
        return RiskAssessment(
            restart_action="none",
            blocked=False,
            reason="No file changes detected; device is already up to date.",
        )

    high_risk: list[dict[str, str]] = []
    app_components: set[str] = set()
    all_pure_apps = True

    for path in diff.changed_paths:
        reason = classify_high_risk(path)
        if reason is not None:
            high_risk.append({"path": path, "reason": reason})
            all_pure_apps = False
            continue
        m_app = APP_DIR_RE.match(path)
        if m_app:
            app_components.add(m_app.group(1))
        else:
            all_pure_apps = False
            m_priv = PRIV_APP_DIR_RE.match(path)
            if m_priv:
                app_components.add(m_priv.group(1))

    if high_risk:
        blocked = not allow_reboot
        reason = (
            f"Blocked {len(high_risk)} high-risk path(s) requiring full reboot; "
            "re-run with --allow-reboot to permit."
            if blocked
            else f"High-risk path(s) detected ({len(high_risk)}); full device reboot authorized via --allow-reboot."
        )
        return RiskAssessment(
            restart_action="reboot_required",
            high_risk_paths=high_risk,
            targeted_components=sorted(app_components),
            blocked=blocked,
            reason=reason,
        )

    if all_pure_apps and app_components:
        return RiskAssessment(
            restart_action="targeted_restart",
            targeted_components=sorted(app_components),
            blocked=False,
            reason=f"Pure app-layer changes ({', '.join(sorted(app_components))}); eligible for targeted/soft restart.",
        )

    return RiskAssessment(
        restart_action="soft_restart",
        targeted_components=sorted(app_components),
        blocked=False,
        reason="Framework/priv-app/runtime changes require userspace soft restart (stop && start).",
    )


def parse_device_manifest(raw_text: str) -> tuple[dict[str, FileRecord], dict[str, Any]]:
    if not raw_text.strip():
        return {}, {}
    data = json.loads(raw_text)
    if not isinstance(data, dict):
        raise SyncError("Device manifest JSON root must be an object")
    files_obj = data.get("files", {})
    if not isinstance(files_obj, dict):
        raise SyncError("Device manifest 'files' field must be an object")
    records: dict[str, FileRecord] = {}
    for device_path, entry in files_obj.items():
        if not isinstance(device_path, str):
            raise SyncError(f"Malformed manifest key: {device_path!r}")
        if not isinstance(entry, dict):
            raise SyncError(f"Malformed manifest entry for {device_path!r}")
        records[device_path] = FileRecord.from_manifest_entry(device_path, entry)
    return records, data


def merge_manifest_records(
    device_records: dict[str, FileRecord],
    local_records: dict[str, FileRecord],
    scanned_partitions: Sequence[str],
) -> tuple[dict[str, FileRecord], tuple[str, ...]]:
    """Preserve records for untouched partitions while replacing scanned partitions."""
    scanned_set = frozenset(scanned_partitions)
    merged: dict[str, FileRecord] = {
        path: rec
        for path, rec in device_records.items()
        if rec.partition not in scanned_set
    }
    for path, rec in local_records.items():
        if rec.partition in scanned_set:
            merged[path] = rec
    all_partitions = tuple(
        p for p in DEFAULT_PARTITIONS if p in scanned_set or any(r.partition == p for r in merged.values())
    )
    return merged, all_partitions


def serialize_device_manifest(
    records: dict[str, FileRecord],
    *,
    partitions: Sequence[str],
    timestamp: int | None = None,
) -> str:
    payload = {
        "schema_version": SCHEMA_VERSION,
        "updated_at": int(time.time()) if timestamp is None else timestamp,
        "partitions": list(partitions),
        "files": {path: records[path].to_manifest_entry() for path in sorted(records)},
    }
    return json.dumps(payload, indent=2, ensure_ascii=False, sort_keys=True) + "\n"


RunnerFn = Callable[[list[str]], subprocess.CompletedProcess[str]]


def _default_runner(cmd: list[str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, shell=False, check=False, text=True, capture_output=True)


class AdbClient:
    """Safe ADB command wrapper. Never uses shell=True; enforces dry-run write guard."""

    def __init__(
        self,
        *,
        adb_bin: str = "adb",
        serial: str | None = None,
        dry_run: bool = False,
        runner: RunnerFn | None = None,
    ) -> None:
        self.adb_bin = adb_bin
        self.serial = serial
        self.dry_run = dry_run
        self._runner = runner or _default_runner
        self.recorded_commands: list[list[str]] = []

    def base_cmd(self) -> list[str]:
        cmd = [self.adb_bin]
        if self.serial:
            cmd.extend(["-s", self.serial])
        return cmd

    def _exec(self, args: list[str], *, write: bool) -> subprocess.CompletedProcess[str]:
        if write and self.dry_run:
            raise SyncError(f"Refused to execute ADB write command in --dry-run mode: {args}")
        full_cmd = self.base_cmd() + args
        self.recorded_commands.append(full_cmd)
        proc = self._runner(full_cmd)
        if proc.returncode != 0:
            detail = (proc.stderr or proc.stdout or "").strip()
            raise SyncError(f"ADB command failed ({proc.returncode}): {full_cmd}: {detail}")
        return proc

    def read_device_manifest(self, manifest_path: str) -> str:
        validate_safe_path(manifest_path)
        q_path = shlex.quote(manifest_path)
        full_cmd = self.base_cmd() + [
            "shell",
            f"if [ -f {q_path} ]; then cat {q_path}; fi",
        ]
        self.recorded_commands.append(full_cmd)
        proc = self._runner(full_cmd)
        if proc.returncode != 0:
            detail = (proc.stderr or proc.stdout or "").strip()
            raise SyncError(f"Failed to read device manifest {manifest_path}: {detail}")
        return proc.stdout

    def read_overlay_mounts(self) -> list[str]:
        full_cmd = self.base_cmd() + ["shell", "mount"]
        self.recorded_commands.append(full_cmd)
        proc = self._runner(full_cmd)
        if proc.returncode != 0:
            return []
        return [
            line.strip()
            for line in proc.stdout.splitlines()
            if "overlay" in line.lower()
        ]

    def read_build_type(self) -> str:
        proc = self._exec(["shell", "getprop", "ro.build.type"], write=False)
        return proc.stdout.strip()

    def root(self) -> None:
        self._exec(["root"], write=True)

    def wait_for_device(self) -> None:
        self._exec(["wait-for-device"], write=True)

    def remount(self) -> None:
        self._exec(["remount"], write=True)

    def push_file(self, local_path: pathlib.Path, record: FileRecord) -> None:
        validate_safe_path(record.device_path)
        abs_local = str(local_path.resolve())
        parent_dir = posixpath.dirname(record.device_path)
        self._exec(["shell", f"mkdir -p {shlex.quote(parent_dir)}"], write=True)
        self._exec(["push", abs_local, record.device_path], write=True)
        q_remote = shlex.quote(record.device_path)
        self._exec(["shell", f"chmod {shlex.quote(record.mode)} {q_remote}"], write=True)
        self._exec(["shell", f"restorecon {q_remote}"], write=True)

    def delete_file(self, device_path: str) -> None:
        validate_safe_path(device_path)
        self._exec(["shell", f"rm -f {shlex.quote(device_path)}"], write=True)

    def write_device_manifest(self, manifest_path: str, content: str) -> None:
        validate_safe_path(manifest_path)
        tmp_remote = f"{manifest_path}.tmp"
        parent_dir = posixpath.dirname(manifest_path)
        self._exec(["shell", f"mkdir -p {shlex.quote(parent_dir)}"], write=True)
        with tempfile.NamedTemporaryFile("w", encoding="utf-8", delete=False, suffix=".json") as tf:
            tf.write(content)
            local_tmp = pathlib.Path(tf.name)
        try:
            self._exec(["push", str(local_tmp.resolve()), tmp_remote], write=True)
            self._exec(
                ["shell", f"mv -f {shlex.quote(tmp_remote)} {shlex.quote(manifest_path)}"],
                write=True,
            )
        finally:
            local_tmp.unlink(missing_ok=True)

    def soft_restart(self) -> None:
        self._exec(["shell", "stop"], write=True)
        self._exec(["shell", "start"], write=True)

    def enable_verity(self) -> None:
        self._exec(["enable-verity"], write=True)

    def reboot(self) -> None:
        self._exec(["reboot"], write=True)


def build_sync_plan(
    diff: SyncDiff,
    local_paths: dict[str, pathlib.Path],
    risk: RiskAssessment,
    *,
    adb_base: list[str],
    device_manifest: str,
) -> list[list[str]]:
    """Build the exact argv command list that would execute this sync."""
    if not diff.has_changes or risk.blocked:
        return []

    cmds: list[list[str]] = [
        adb_base + ["root"],
        adb_base + ["wait-for-device"],
        adb_base + ["remount"],
    ]
    for rec in diff.added + diff.modified:
        parent_dir = posixpath.dirname(rec.device_path)
        q_remote = shlex.quote(rec.device_path)
        cmds.append(adb_base + ["shell", f"mkdir -p {shlex.quote(parent_dir)}"])
        cmds.append(adb_base + ["push", str(local_paths[rec.device_path]), rec.device_path])
        cmds.append(adb_base + ["shell", f"chmod {shlex.quote(rec.mode)} {q_remote}"])
        cmds.append(adb_base + ["shell", f"restorecon {q_remote}"])
    for path in diff.deleted:
        cmds.append(adb_base + ["shell", f"rm -f {shlex.quote(path)}"])
    cmds.append(adb_base + ["push", "<manifest.tmp>", f"{device_manifest}.tmp"])
    cmds.append(
        adb_base + ["shell", f"mv -f {shlex.quote(device_manifest + '.tmp')} {shlex.quote(device_manifest)}"]
    )
    if risk.restart_action == "reboot_required":
        cmds.append(adb_base + ["reboot"])
    elif risk.restart_action in ("soft_restart", "targeted_restart"):
        cmds.append(adb_base + ["shell", "stop"])
        cmds.append(adb_base + ["shell", "start"])
    return cmds


def build_reset_overlay_plan(adb_base: list[str], device_manifest: str) -> list[list[str]]:
    validate_safe_path(device_manifest)
    return [
        adb_base + ["root"],
        adb_base + ["wait-for-device"],
        adb_base + ["shell", f"rm -f {shlex.quote(device_manifest)}"],
        adb_base + ["enable-verity"],
        adb_base + ["reboot"],
    ]


def run_status(client: AdbClient, device_manifest: str) -> dict[str, Any]:
    raw = client.read_device_manifest(device_manifest)
    records, meta = parse_device_manifest(raw)
    mounts = client.read_overlay_mounts()
    return {
        "ok": True,
        "mode": "status",
        "device_manifest": device_manifest,
        "tracked_files": len(records),
        "partitions": meta.get("partitions", []),
        "updated_at": meta.get("updated_at"),
        "overlay_mounts": mounts,
    }


def run_reset_overlay(client: AdbClient, device_manifest: str) -> dict[str, Any]:
    plan = build_reset_overlay_plan(client.base_cmd(), device_manifest)
    executed = False
    if not client.dry_run:
        client.root()
        client.wait_for_device()
        client.delete_file(device_manifest)
        client.enable_verity()
        client.reboot()
        executed = True
    return {
        "ok": True,
        "mode": "reset-overlay",
        "dry_run": client.dry_run,
        "executed": executed,
        "device_manifest": device_manifest,
        "plan": plan,
    }


def run_sync(
    client: AdbClient,
    *,
    product_out: pathlib.Path,
    partitions: Sequence[str],
    device_manifest: str,
    allow_reboot: bool = False,
    local_manifest_file: pathlib.Path | None = None,
) -> tuple[int, dict[str, Any]]:
    local_records, local_paths, scanned_partitions = scan_local_partitions(
        product_out, partitions=partitions
    )

    if local_manifest_file is not None:
        raw_manifest = (
            local_manifest_file.read_text(encoding="utf-8")
            if local_manifest_file.is_file()
            else ""
        )
    else:
        raw_manifest = client.read_device_manifest(device_manifest)

    device_records, _ = parse_device_manifest(raw_manifest)
    diff = compute_diff(
        local_records,
        device_records,
        scoped_partitions=scanned_partitions,
    )
    risk = assess_risk(diff, allow_reboot=allow_reboot)
    plan = build_sync_plan(
        diff,
        local_paths,
        risk,
        adb_base=client.base_cmd(),
        device_manifest=device_manifest,
    )

    report: dict[str, Any] = {
        "ok": not risk.blocked,
        "mode": "sync",
        "dry_run": client.dry_run,
        "executed": False,
        "product_out": str(product_out.resolve()),
        "partitions": list(scanned_partitions),
        "device_manifest": device_manifest,
        "summary": {
            "added": len(diff.added),
            "modified": len(diff.modified),
            "deleted": len(diff.deleted),
            "unchanged": len(diff.unchanged),
        },
        "added": [r.device_path for r in diff.added],
        "modified": [r.device_path for r in diff.modified],
        "deleted": list(diff.deleted),
        "risk": risk.to_dict(),
        "plan": plan,
    }

    if risk.blocked:
        return EXIT_BLOCKED_HIGH_RISK, report

    if not diff.has_changes or client.dry_run:
        return EXIT_OK, report

    build_type = client.read_build_type()
    if build_type and build_type not in ("userdebug", "eng"):
        raise SyncError(
            f"Overlay sync only supports userdebug/eng devices; got ro.build.type={build_type!r}"
        )

    client.root()
    client.wait_for_device()
    client.remount()
    for rec in diff.added + diff.modified:
        client.push_file(local_paths[rec.device_path], rec)
    for path in diff.deleted:
        client.delete_file(path)

    merged_records, merged_partitions = merge_manifest_records(
        device_records, local_records, scanned_partitions
    )
    manifest_text = serialize_device_manifest(merged_records, partitions=merged_partitions)
    client.write_device_manifest(device_manifest, manifest_text)

    if risk.restart_action == "reboot_required":
        client.reboot()
    elif risk.restart_action in ("soft_restart", "targeted_restart"):
        client.soft_restart()

    report["executed"] = True
    return EXIT_OK, report


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="HaiPro OS wireless incremental OverlayFS hot-sync tool (userdebug)."
    )
    parser.add_argument(
        "--product-out",
        type=pathlib.Path,
        default=None,
        help="Local AOSP product output directory containing system/, system_ext/, product/.",
    )
    parser.add_argument(
        "--partitions",
        default=",".join(DEFAULT_PARTITIONS),
        help="Comma-separated partitions to sync (default: system,system_ext,product).",
    )
    parser.add_argument(
        "--serial",
        "--target",
        dest="serial",
        default=None,
        help="ADB device serial or wireless HOST:PORT.",
    )
    parser.add_argument(
        "--adb",
        default="adb",
        help="Path to adb binary (default: adb).",
    )
    parser.add_argument(
        "--device-manifest",
        default=DEFAULT_DEVICE_MANIFEST,
        help=f"Remote persistent manifest path (default: {DEFAULT_DEVICE_MANIFEST}).",
    )
    parser.add_argument(
        "--local-manifest",
        type=pathlib.Path,
        default=None,
        help="Optional local snapshot of device manifest (useful for offline --dry-run).",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Compute diff and print planned commands with ZERO ADB write calls.",
    )
    parser.add_argument(
        "--status",
        action="store_true",
        help="Inspect device overlay sync manifest and active overlay mounts.",
    )
    parser.add_argument(
        "--reset-overlay",
        action="store_true",
        help="Restore clean partitions (clear manifest, enable-verity, reboot).",
    )
    parser.add_argument(
        "--allow-reboot",
        action="store_true",
        help="Allow pushing high-risk paths (sepolicy, init.rc, boot/kernel) that require full reboot.",
    )
    parser.add_argument(
        "--json",
        action="store_true",
        help="Emit structured JSON output.",
    )
    return parser.parse_args(argv)


def _print_human(report: dict[str, Any], *, err: bool = False) -> None:
    stream = sys.stderr if err else sys.stdout
    mode = report.get("mode")
    if mode == "status":
        print(
            f"Overlay status: tracked_files={report['tracked_files']} "
            f"partitions={report['partitions']} mounts={len(report['overlay_mounts'])}",
            file=stream,
        )
        return
    if mode == "reset-overlay":
        tag = "DRY-RUN reset-overlay plan" if report.get("dry_run") else "Reset-overlay executed"
        print(f"{tag} ({len(report['plan'])} step(s)):", file=stream)
        for cmd in report["plan"]:
            print("  " + " ".join(cmd), file=stream)
        return
    summary = report.get("summary", {})
    risk = report.get("risk", {})
    print(
        f"Overlay sync ({'dry-run' if report.get('dry_run') else 'live'}): "
        f"+{summary.get('added', 0)} ~{summary.get('modified', 0)} "
        f"-{summary.get('deleted', 0)} ={summary.get('unchanged', 0)} | "
        f"restart={risk.get('restart_action')}",
        file=stream,
    )
    if risk.get("reason"):
        print(f"  {risk['reason']}", file=stream)
    if risk.get("blocked"):
        for item in risk.get("high_risk_paths", []):
            print(f"  BLOCKED: {item['path']} ({item['reason']})", file=stream)


def main(argv: list[str] | None = None, *, client: AdbClient | None = None) -> int:
    args = parse_args(argv)
    adb = client or AdbClient(adb_bin=args.adb, serial=args.serial, dry_run=args.dry_run)

    try:
        if args.status and args.reset_overlay:
            raise SyncError("Cannot combine --status and --reset-overlay")

        if args.status:
            report = run_status(adb, args.device_manifest)
            code = EXIT_OK
        elif args.reset_overlay:
            report = run_reset_overlay(adb, args.device_manifest)
            code = EXIT_OK
        else:
            if args.product_out is None:
                raise SyncError("--product-out is required for sync mode")
            partitions = tuple(p.strip() for p in args.partitions.split(",") if p.strip())
            code, report = run_sync(
                adb,
                product_out=args.product_out,
                partitions=partitions,
                device_manifest=args.device_manifest,
                allow_reboot=args.allow_reboot,
                local_manifest_file=args.local_manifest,
            )
    except (SyncError, OSError, json.JSONDecodeError) as exc:
        err_report = {"ok": False, "error": str(exc)}
        if args.json:
            print(json.dumps(err_report, indent=2, ensure_ascii=False))
        else:
            print(f"ERROR: {exc}", file=sys.stderr)
        return EXIT_ERROR

    if args.json:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        _print_human(report, err=(code != EXIT_OK))
    return code


if __name__ == "__main__":
    raise SystemExit(main())

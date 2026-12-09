#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Validate and plan builds for the HaiPro private framework Custom APEX.

Checks:
- apex_manifest.json schema, reverse-DNS namespace isolation, monotonic version,
  and mandatory supportsRebootlessUpdate == true.
- provideNativeLibs / requireNativeLibs .so naming and uniqueness.
- Android.bp required module declarations (apex, apex_key, android_app_certificate,
  and isolated java_library / classpath fragment).
- file_contexts format and root fallback entry.
- sepolicy/*.te static guard against AOSP neverallow & HaiPro v2.0 red-line
  prohibitions (bpfloader/bpf, io_uring, ipc_lock/mlock, memfd_create/execmem,
  unconfined/permissive/wildcard rules).

Pure Python standard library; supports --validate, --dry-run, --prev-version,
--prev-manifest, and --json. Never invokes shell=True.
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import sys
from dataclasses import dataclass, field
from typing import Any

DEFAULT_APEX_DIR = pathlib.Path(__file__).resolve().parent

APEX_NAME_RE = re.compile(r"^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$")
NATIVE_LIB_RE = re.compile(r"^[A-Za-z0-9._-]+\.so$")
RESERVED_APEX_PREFIXES = ("com.android.", "com.google.", "android.")
FILE_CONTEXT_LINE_RE = re.compile(r"^\S+\s+u:object_r:[a-zA-Z0-9_]+:s0(?::c\d+(?:,c\d+)*)?$")

# Red-line & AOSP neverallow static patterns checked against active (non-comment)
# lines of sepolicy/*.te and file_contexts.
FORBIDDEN_SEPOLICY_RULES: tuple[tuple[re.Pattern[str], str], ...] = (
    (re.compile(r"\bbpfloader\b", re.IGNORECASE), "Red-line #6 violation: bpfloader is forbidden"),
    (re.compile(r":\s*bpf\b|\bbpf\s*:", re.IGNORECASE), "Red-line #6 violation: eBPF SELinux class/permission is forbidden"),
    (re.compile(r"\bio_uring\b", re.IGNORECASE), "Red-line #7 violation: io_uring is forbidden on Android"),
    (re.compile(r"\bipc_lock\b|\bmlock\b", re.IGNORECASE), "Red-line #7 violation: ipc_lock/mlock is forbidden"),
    (re.compile(r"\bmemfd_create\b|\bexecmem\b", re.IGNORECASE), "Red-line #4 violation: memfd_create/execmem is forbidden"),
    (re.compile(r"\b(sys_module|sys_rawio|mac_admin|mac_override)\b"), "AOSP neverallow violation: privileged kernel/MAC capability"),
    (re.compile(r"\bunconfined\b"), "AOSP neverallow violation: unconfined domain reference"),
    (re.compile(r"^\s*permissive\s+\S+\s*;"), "AOSP neverallow violation: permissive domain in release sepolicy"),
    (re.compile(r"^\s*allow\s+[^;]*:\s*\*\s+"), "AOSP neverallow violation: wildcard object class in allow rule"),
    (re.compile(r"^\s*allow\s+[^;]*\*\s*;"), "AOSP neverallow violation: wildcard permission in allow rule"),
)

PRIVATE_KEY_MARKERS = (
    "BEGIN RSA PRIVATE KEY",
    "BEGIN EC PRIVATE KEY",
    "BEGIN PRIVATE KEY",
    "BEGIN OPENSSH PRIVATE KEY",
)

FORBIDDEN_KEY_EXTENSIONS = frozenset({".pem", ".pk8", ".key", ".jks", ".keystore"})


@dataclass
class ValidationResult:
    apex_dir: str
    apex_name: str | None = None
    version: int | None = None
    supports_rebootless_update: bool = False
    errors: list[str] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)
    checked_files: list[str] = field(default_factory=list)

    @property
    def ok(self) -> bool:
        return not self.errors

    def to_dict(self, plan: dict[str, Any] | None = None) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "ok": self.ok,
            "apex_dir": self.apex_dir,
            "apex_name": self.apex_name,
            "version": self.version,
            "supports_rebootless_update": self.supports_rebootless_update,
            "checked_files": self.checked_files,
            "errors": self.errors,
            "warnings": self.warnings,
        }
        if plan is not None:
            payload["plan"] = plan
        return payload


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def validate_manifest(
    manifest_path: pathlib.Path,
    result: ValidationResult,
    *,
    prev_version: int | None = None,
) -> dict[str, Any] | None:
    if not manifest_path.is_file():
        result.errors.append(f"Missing apex_manifest.json: {manifest_path}")
        return None
    result.checked_files.append(manifest_path.name)

    try:
        data = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        result.errors.append(f"Invalid JSON in apex_manifest.json: {exc}")
        return None

    if not isinstance(data, dict):
        result.errors.append("apex_manifest.json root must be a JSON object")
        return None

    name = data.get("name")
    if not isinstance(name, str) or not APEX_NAME_RE.match(name):
        result.errors.append(
            f"Invalid APEX name {name!r}: must be reverse-DNS lowercase (e.g. com.haipro.runtime)"
        )
    elif name.startswith(RESERVED_APEX_PREFIXES):
        result.errors.append(
            f"Forbidden APEX namespace {name!r}: cannot use reserved upstream prefix {RESERVED_APEX_PREFIXES}"
        )
    else:
        result.apex_name = name

    version = data.get("version")
    if not _is_strict_int(version) or version < 1:
        result.errors.append(f"Invalid APEX version {version!r}: must be an integer >= 1")
    else:
        result.version = version
        if prev_version is not None and version <= prev_version:
            result.errors.append(
                f"APEX version must strictly increase: current={version} <= previous={prev_version}"
            )

    rebootless = data.get("supportsRebootlessUpdate")
    if rebootless is not True:
        result.errors.append(
            "apex_manifest.json must set \"supportsRebootlessUpdate\": true"
        )
    else:
        result.supports_rebootless_update = True

    for field_name in ("provideNativeLibs", "requireNativeLibs"):
        if field_name not in data:
            result.errors.append(f"apex_manifest.json missing required field {field_name!r}")
            continue
        libs = data[field_name]
        if not isinstance(libs, list):
            result.errors.append(f"{field_name} must be a JSON array of .so filenames")
            continue
        seen: set[str] = set()
        for entry in libs:
            if not isinstance(entry, str) or not NATIVE_LIB_RE.match(entry):
                result.errors.append(
                    f"Invalid native library entry {entry!r} in {field_name}: must match *.so filename"
                )
            elif entry in seen:
                result.errors.append(f"Duplicate native library {entry!r} in {field_name}")
            else:
                seen.add(entry)

    return data


def validate_android_bp(bp_path: pathlib.Path, apex_name: str | None, result: ValidationResult) -> None:
    if not bp_path.is_file():
        result.errors.append(f"Missing Android.bp: {bp_path}")
        return
    result.checked_files.append(bp_path.name)
    text = bp_path.read_text(encoding="utf-8")

    for marker in PRIVATE_KEY_MARKERS:
        if marker in text:
            result.errors.append(f"Android.bp must not contain private key material ({marker})")

    code_lines = [line.split("//", 1)[0] for line in text.splitlines()]
    code_text = "\n".join(code_lines)

    for block in ("apex", "apex_key", "android_app_certificate"):
        if not re.search(rf"^\s*{block}\s*\{{", code_text, flags=re.M):
            result.errors.append(f"Android.bp missing required {block} module declaration")

    has_standalone_module = bool(
        re.search(r"^\s*(java_library|cc_library|cc_binary)\s*\{", code_text, flags=re.M)
    )
    if not has_standalone_module:
        result.errors.append(
            "Android.bp must declare a standalone java_library / cc_library / cc_binary module"
        )

    for conflicting_fragment in ("bootclasspath_fragment", "systemserverclasspath_fragment"):
        if re.search(rf"\b{conflicting_fragment}\b", code_text):
            result.errors.append(
                f"Android.bp must not declare {conflicting_fragment} when supportsRebootlessUpdate is true"
            )

    if apex_name and f'name: "{apex_name}"' not in code_text:
        result.errors.append(f'Android.bp must declare name: "{apex_name}" matching apex_manifest.json')


def validate_file_contexts(fc_path: pathlib.Path, result: ValidationResult) -> None:
    if not fc_path.is_file():
        result.errors.append(f"Missing file_contexts: {fc_path}")
        return
    result.checked_files.append(fc_path.name)
    lines = fc_path.read_text(encoding="utf-8").splitlines()
    has_root = False
    for lineno, raw in enumerate(lines, start=1):
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if not FILE_CONTEXT_LINE_RE.match(stripped):
            result.errors.append(f"file_contexts:{lineno}: invalid context entry: {stripped!r}")
            continue
        if stripped.startswith("(/.*)?"):
            has_root = True
    if not has_root:
        result.errors.append("file_contexts must define root fallback entry '(/.*)?'")


def validate_sepolicy(apex_dir: pathlib.Path, result: ValidationResult) -> None:
    sepolicy_dir = apex_dir / "sepolicy"
    if not sepolicy_dir.is_dir():
        result.errors.append(f"Missing sepolicy directory: {sepolicy_dir}")
        return

    te_files = sorted(sepolicy_dir.rglob("*.te"))
    if not te_files:
        result.errors.append(f"sepolicy directory contains no .te policy files: {sepolicy_dir}")
        return

    scan_files = list(te_files)
    fc_path = apex_dir / "file_contexts"
    if fc_path.is_file():
        scan_files.append(fc_path)

    for path in scan_files:
        rel = str(path.relative_to(apex_dir))
        if rel not in result.checked_files:
            result.checked_files.append(rel)
        text = path.read_text(encoding="utf-8")
        for lineno, raw in enumerate(text.splitlines(), start=1):
            code = raw.split("#", 1)[0].strip()
            if not code:
                continue
            for pattern, message in FORBIDDEN_SEPOLICY_RULES:
                if pattern.search(code):
                    result.errors.append(f"{rel}:{lineno}: {message} ({code})")


def validate_no_private_key_files(apex_dir: pathlib.Path, result: ValidationResult) -> None:
    for path in sorted(apex_dir.rglob("*")):
        if path.is_file() and path.suffix.lower() in FORBIDDEN_KEY_EXTENSIONS:
            rel = str(path.relative_to(apex_dir))
            result.errors.append(
                f"Forbidden signing/private key file in APEX directory: {rel}"
            )


def validate_apex_dir(
    apex_dir: pathlib.Path,
    *,
    prev_version: int | None = None,
) -> ValidationResult:
    resolved = apex_dir.resolve()
    result = ValidationResult(apex_dir=str(resolved))
    if not resolved.is_dir():
        result.errors.append(f"APEX directory does not exist: {resolved}")
        return result

    validate_no_private_key_files(resolved, result)
    validate_manifest(resolved / "apex_manifest.json", result, prev_version=prev_version)
    validate_android_bp(resolved / "Android.bp", result.apex_name, result)
    validate_file_contexts(resolved / "file_contexts", result)
    validate_sepolicy(resolved, result)
    return result


def build_plan(result: ValidationResult, out_dir: pathlib.Path) -> dict[str, Any]:
    apex_name = result.apex_name or "unknown.apex"
    version = result.version or 0
    artifact_path = str(out_dir / f"{apex_name}-v{version}.apex")
    return {
        "mode": "dry-run",
        "apex_name": apex_name,
        "version": version,
        "supports_rebootless_update": result.supports_rebootless_update,
        "artifact": artifact_path,
        "soong_target": apex_name,
        "install_command_template": ["adb", "install", "--force-non-staged", artifact_path],
        "steps": [
            f"validate {result.apex_dir}/apex_manifest.json (version={version}, rebootless={result.supports_rebootless_update})",
            f"verify sepolicy & neverallow guardrails under {result.apex_dir}/sepolicy",
            f"build Soong target {apex_name} with out-of-tree release keys",
            f"emit rebootless APEX artifact to {artifact_path}",
        ],
    }


def _load_prev_version(prev_version: int | None, prev_manifest: pathlib.Path | None) -> int | None:
    if prev_version is not None:
        return prev_version
    if prev_manifest is None:
        return None
    data = json.loads(prev_manifest.read_text(encoding="utf-8"))
    ver = data.get("version")
    if not _is_strict_int(ver) or ver < 1:
        raise ValueError(f"Invalid version in previous manifest {prev_manifest}: {ver!r}")
    return ver


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Validate and plan builds for the HaiPro Custom APEX skeleton."
    )
    parser.add_argument(
        "--apex-dir",
        type=pathlib.Path,
        default=DEFAULT_APEX_DIR,
        help="Path to the APEX module directory (default: script directory).",
    )
    parser.add_argument(
        "--validate",
        action="store_true",
        help="Run manifest, Android.bp, file_contexts, and sepolicy validation checks.",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Validate and print the planned APEX build steps without writing artifacts.",
    )
    parser.add_argument(
        "--prev-version",
        type=int,
        default=None,
        help="Previous APEX version; current version must be strictly greater.",
    )
    parser.add_argument(
        "--prev-manifest",
        type=pathlib.Path,
        default=None,
        help="Path to previous apex_manifest.json for monotonic version check.",
    )
    parser.add_argument(
        "--out-dir",
        type=pathlib.Path,
        default=pathlib.Path("out/apex"),
        help="Planned output directory for --dry-run (not created in dry-run mode).",
    )
    parser.add_argument(
        "--json",
        action="store_true",
        help="Emit structured JSON output.",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    try:
        prev_ver = _load_prev_version(args.prev_version, args.prev_manifest)
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        if args.json:
            print(json.dumps({"ok": False, "errors": [str(exc)]}, indent=2, ensure_ascii=False))
        else:
            print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    result = validate_apex_dir(args.apex_dir, prev_version=prev_ver)
    plan = build_plan(result, args.out_dir) if (args.dry_run and result.ok) else None

    if args.json:
        print(json.dumps(result.to_dict(plan=plan), indent=2, ensure_ascii=False))
    else:
        if result.ok:
            print(
                f"APEX validation passed: {result.apex_name} v{result.version} "
                f"(supportsRebootlessUpdate={result.supports_rebootless_update})"
            )
            if plan is not None:
                print(f"Dry-run artifact: {plan['artifact']}")
                for step in plan["steps"]:
                    print(f"  - {step}")
        else:
            print(f"APEX validation FAILED ({len(result.errors)} error(s)):", file=sys.stderr)
            for err in result.errors:
                print(f"  - {err}", file=sys.stderr)

    return 0 if result.ok else 1


if __name__ == "__main__":
    raise SystemExit(main())

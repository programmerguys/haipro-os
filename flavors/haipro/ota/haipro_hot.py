#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""HaiPro OS hot-reload smart Git router & dev fast-path CLI (M2.3).

Subcommands:
    haipro ship --hot [--dry-run] [--base REF] [--json]
                      [--signing-key KEY] [--out-dir DIR] [--build-id ID]
                      [--rollback-index N] [--device SERIAL] [--adb]
    haipro dev --hot  [--dry-run] [--device SERIAL] [--json]
                      [--port PORT] [--debounce-ms MS]
                      [--lan-host HOST] [--tailscale-host HOST]

Aligned with HaiPro OS Hot Reload v2.0 execution contract:
  - L1 GenUI AST track (~10-12 ms)
  - L2 .hbc diff hot-bundle track (~200-300 ms)
  - Backend RCU rule-bundle track (~0.1 s)
  - Backend daemon dual-slot hot-cut track (30-50 ms)
  - Priv-App diff overlay track (5-15 s)
  - Low-level APEX / ROM staged track (blocks blind hot push; requires reboot)
"""

from __future__ import annotations

import argparse
import dataclasses
import ipaddress
import json
import os
import pathlib
import re
import shlex
import subprocess
import sys
import time
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Tuple

ROOT = pathlib.Path(__file__).resolve().parents[3]
AGENT_APP_DIR = ROOT / "system" / "agent-app"

# Track identifiers (ordered by dependency-safe execution order for hot tracks)
TRACK_BG_DAEMON = "bg_daemon_hotcut"
TRACK_BG_RCU = "bg_rcu_rules"
TRACK_PRIV_APP = "priv_app_overlay"
TRACK_L2_HBC = "l2_hbc_hot"
TRACK_L1_GENUI = "l1_genui_ast"
TRACK_APEX_ROM = "apex_rom_staged"
TRACK_NON_RUNTIME = "non_runtime"

EXECUTION_ORDER: Tuple[str, ...] = (
    TRACK_BG_DAEMON,
    TRACK_BG_RCU,
    TRACK_PRIV_APP,
    TRACK_L2_HBC,
    TRACK_L1_GENUI,
)

TRACK_METADATA: Dict[str, Dict[str, Any]] = {
    TRACK_L1_GENUI: {
        "id": TRACK_L1_GENUI,
        "name": "L1 GenUI AST",
        "estimated_ms": (10, 12),
        "estimated_label": "~10-12ms",
        "requires_reboot": False,
        "blocks_hot_push": False,
    },
    TRACK_L2_HBC: {
        "id": TRACK_L2_HBC,
        "name": "L2 .hbc Diff Hot Bundle",
        "estimated_ms": (200, 300),
        "estimated_label": "~200-300ms",
        "requires_reboot": False,
        "blocks_hot_push": False,
    },
    TRACK_BG_RCU: {
        "id": TRACK_BG_RCU,
        "name": "Backend RCU Rule Bundle",
        "estimated_ms": (80, 120),
        "estimated_label": "~0.1s",
        "requires_reboot": False,
        "blocks_hot_push": False,
    },
    TRACK_BG_DAEMON: {
        "id": TRACK_BG_DAEMON,
        "name": "Backend Daemon Dual-Slot Hot Cut",
        "estimated_ms": (30, 50),
        "estimated_label": "30-50ms",
        "requires_reboot": False,
        "blocks_hot_push": False,
    },
    TRACK_PRIV_APP: {
        "id": TRACK_PRIV_APP,
        "name": "Priv-App Diff Overlay",
        "estimated_ms": (5000, 15000),
        "estimated_label": "5-15s",
        "requires_reboot": False,
        "blocks_hot_push": False,
    },
    TRACK_APEX_ROM: {
        "id": TRACK_APEX_ROM,
        "name": "Low-Level APEX / ROM Staged",
        "estimated_ms": (60000, 300000),
        "estimated_label": "Staged APEX / ROM (reboot required)",
        "requires_reboot": True,
        "blocks_hot_push": True,
    },
}

DEFAULT_METRO_PORT = 8081
DEFAULT_HMR_DEBOUNCE_MS = 8
DEFAULT_FAST_TRANSFORM = "1"

# Path classification patterns
APEX_ROM_PREFIXES = (
    "framework/",
    "frameworks/",
    "services/",
    "sepolicy/",
    "system/sepolicy/",
    "apex/",
    "image/",
    "device/",
    "kernel/",
    "init/",
)
APEX_ROM_BASENAMES = {
    "file_contexts",
    "seapp_contexts",
    "property_contexts",
    "service_contexts",
    "hwservice_contexts",
    "vndservice_contexts",
    "apex_manifest.json",
    "apex_manifest.pb",
}

NON_RUNTIME_PREFIXES = (
    "docs/",
    ".github/",
    "evidence/",
    "screenshots/",
    "site/",
    "LICENSES/",
    "tests/",
    "flavors/haipro/tests/",
    "examples/",
)
NON_RUNTIME_ROOT_FILES = {
    "README.md",
    "README.zh-CN.md",
    "README.ja.md",
    "CHANGELOG.md",
    "AGENTS.md",
    "ARCHITECTURE.md",
    "PHILOSOPHY.md",
    "CONTRIBUTING.md",
    "CODE_OF_CONDUCT.md",
    "SECURITY.md",
    "SUPPORT.md",
    "GOVERNANCE.md",
    "LICENSE",
    "NOTICE",
    "REUSE.toml",
    ".gitignore",
    ".gitattributes",
    ".gitleaks.toml",
    ".gitleaksignore",
}
TEST_FILE_RE = re.compile(
    r"(^|/)("
    r"tests/|__tests__/|src/test/|src/androidTest/"
    r"|[^/]+\.(test|spec)\.(ts|tsx|js|jsx|mjs|cjs|py)$"
    r"|[^/]+_test\.go$"
    r"|[^/]+Test\.(kt|java)$"
    r")"
)

DAEMON_HOTCUT_PREFIXES = (
    "flavors/haipro/hotcut/",
    "flavors/haipro/connect/",
    "system/assistant/broker/",
)

L2_JS_PREFIXES = (
    "system/agent-app/src/",
    "system/agent-app/app/",
    "app/",
    "system/agent-app/public/",
    "system/agent-app/assets/",
)
L2_JS_EXTENSIONS = {".js", ".jsx", ".ts", ".tsx", ".mjs", ".cjs", ".css", ".json"}
NATIVE_EXTENSIONS = {
    ".kt",
    ".java",
    ".aidl",
    ".cpp",
    ".cc",
    ".c",
    ".h",
    ".hpp",
    ".gradle",
    ".kts",
    ".pro",
}

PIXEL9_HINTS = ("pixel 9", "pixel_9", "tokay", "caiman", "komodo", "tegu", "pixel9")
TRANSPORT_PRIORITY = ("usb", "lan", "tailscale")


@dataclasses.dataclass(frozen=True)
class GitChange:
    status: str  # A, M, D, R, C, T, U, ?
    path: str
    old_path: Optional[str] = None
    score: Optional[int] = None

    def all_paths(self) -> List[str]:
        if self.old_path and self.old_path != self.path:
            return [self.old_path, self.path]
        return [self.path]

    def to_dict(self) -> Dict[str, Any]:
        data: Dict[str, Any] = {"status": self.status, "path": self.path}
        if self.old_path:
            data["old_path"] = self.old_path
        if self.score is not None:
            data["score"] = self.score
        return data


@dataclasses.dataclass(frozen=True)
class DeviceCandidate:
    transport: str  # "usb" | "lan" | "tailscale"
    target: str     # serial or host:port or tailscale ip
    source: str     # "explicit" | "adb-devices" | "adb-mdns" | "tailscale-status" | "env"
    model: str = ""
    is_pixel9: bool = False

    def to_dict(self) -> Dict[str, Any]:
        return {
            "transport": self.transport,
            "target": self.target,
            "source": self.source,
            "model": self.model,
            "is_pixel9": self.is_pixel9,
        }


def normalize_repo_path(path: str) -> str:
    cleaned = path.strip().replace("\\", "/")
    while cleaned.startswith("./"):
        cleaned = cleaned[2:]
    return cleaned


def parse_git_name_status(output: str) -> List[GitChange]:
    """Parse `git diff --name-status` lines including renames (R###) and copies (C###)."""
    changes: List[GitChange] = []
    for raw_line in output.splitlines():
        line = raw_line.strip("\r\n")
        if not line:
            continue
        parts = line.split("\t")
        if len(parts) < 2:
            continue
        code = parts[0].strip()
        if not code:
            continue
        kind = code[0]
        score: Optional[int] = None
        if len(code) > 1 and code[1:].isdigit():
            score = int(code[1:])
        if kind in ("R", "C") and len(parts) >= 3:
            old_p = normalize_repo_path(parts[1])
            new_p = normalize_repo_path(parts[2])
            changes.append(GitChange(status=kind, path=new_p, old_path=old_p, score=score))
        else:
            changes.append(GitChange(status=kind, path=normalize_repo_path(parts[1]), score=score))
    return changes


def collect_git_changes(
    repo_root: pathlib.Path = ROOT,
    base_ref: Optional[str] = None,
    include_untracked: bool = True,
    runner: Optional[Callable[..., subprocess.CompletedProcess]] = None,
) -> List[GitChange]:
    """Collect changed files from git (working tree + staged, or against `--base REF`)."""
    exec_run = runner or subprocess.run
    seen: Dict[Tuple[str, str, Optional[str]], GitChange] = {}

    def _run_git(args: Sequence[str]) -> str:
        proc = exec_run(
            ["git", "-C", str(repo_root), *args],
            capture_output=True,
            text=True,
            check=True,
        )
        return proc.stdout

    if base_ref:
        for ch in parse_git_name_status(_run_git(["diff", "--name-status", "-M", base_ref])):
            seen[(ch.status, ch.path, ch.old_path)] = ch
    else:
        for diff_args in (
            ["diff", "--cached", "--name-status", "-M"],
            ["diff", "--name-status", "-M"],
        ):
            for ch in parse_git_name_status(_run_git(diff_args)):
                seen[(ch.status, ch.path, ch.old_path)] = ch

    if include_untracked:
        untracked_out = _run_git(["ls-files", "--others", "--exclude-standard"])
        for raw in untracked_out.splitlines():
            p = normalize_repo_path(raw)
            if p:
                key = ("A", p, None)
                if not any(k[1] == p for k in seen):
                    seen[key] = GitChange(status="A", path=p)

    return sorted(seen.values(), key=lambda c: (c.path, c.status, c.old_path or ""))


def classify_path(path: str) -> str:
    """Classify a single repository-relative path into one of the 6 hot-reload tracks or non_runtime."""
    p = normalize_repo_path(path)
    if not p:
        return TRACK_NON_RUNTIME

    pure = pathlib.PurePosixPath(p)
    name = pure.name
    suffix = pure.suffix.lower()

    # 1. Low-level APEX / ROM / sepolicy / framework / services (highest priority gate)
    if p == "Android.bp":
        return TRACK_APEX_ROM
    if any(p.startswith(prefix) for prefix in APEX_ROM_PREFIXES):
        return TRACK_APEX_ROM
    if suffix == ".te" or name in APEX_ROM_BASENAMES:
        return TRACK_APEX_ROM
    if "/sepolicy/" in f"/{p}" or "/apex/" in f"/{p}":
        return TRACK_APEX_ROM

    # 2. Non-runtime docs, tests, metadata
    if p in NON_RUNTIME_ROOT_FILES or suffix == ".md":
        return TRACK_NON_RUNTIME
    if any(p.startswith(prefix) for prefix in NON_RUNTIME_PREFIXES):
        return TRACK_NON_RUNTIME
    if TEST_FILE_RE.search(p):
        return TRACK_NON_RUNTIME

    # 3. L1 GenUI AST / Schema / template JSON or FlatBuffers (.fbs)
    if suffix == ".fbs":
        return TRACK_L1_GENUI
    if name.endswith(".genui.json") or name.endswith(".ast.json"):
        return TRACK_L1_GENUI
    if suffix == ".json" and any(
        token in f"/{p}" for token in ("/genui/", "/gen-ui/", "/ast/", "/schemas/genui/")
    ):
        return TRACK_L1_GENUI

    # 4. Backend RCU rule bundles (bundles/**/*.json)
    if suffix == ".json" and (p.startswith("bundles/") or "/bundles/" in p):
        return TRACK_BG_RCU

    # 5. Backend daemon dual-slot hot cut
    if any(p.startswith(prefix) for prefix in DAEMON_HOTCUT_PREFIXES):
        return TRACK_BG_DAEMON

    # 6. Priv-App diff overlay (native Kotlin/Java/Manifest/permissions/plugins)
    if p.startswith("system/agent-app/modules/") and (
        "/android/" in p or suffix in NATIVE_EXTENSIONS or name == "AndroidManifest.xml"
    ):
        return TRACK_PRIV_APP
    if p.startswith(("system/agent-app/android/", "system/agent-app/plugins/", "system/assistant/src/")):
        return TRACK_PRIV_APP
    if p in ("system/agent-app/Android.bp", "system/assistant/Android.bp"):
        return TRACK_PRIV_APP
    if p.startswith("system/") and (
        suffix in NATIVE_EXTENSIONS
        or name == "AndroidManifest.xml"
        or name.startswith("privapp-permissions")
        or "/res/" in p
    ):
        return TRACK_PRIV_APP

    # 7. L2 .hbc diff hot bundle (pure JS/TS/TSX/JSX/CSS/JSON business code)
    if p == "system/agent-app/index.ts" or (
        any(p.startswith(prefix) for prefix in L2_JS_PREFIXES) and suffix in L2_JS_EXTENSIONS
    ):
        return TRACK_L2_HBC

    # 8. Host tooling / repo infra vs unknown system runtime fallback
    if p.startswith(("flavors/haipro/ota/", "scripts/", "tooling/", "sdk/", "adapters/", "core/", "spec/")):
        return TRACK_NON_RUNTIME
    if p.startswith("system/"):
        return TRACK_PRIV_APP

    return TRACK_NON_RUNTIME


def _build_track_commands(
    track: str,
    files: List[str],
    *,
    signing_key: str,
    out_dir: str,
    build_id: str,
    rollback_index: int,
    device: Optional[str],
    use_adb: bool,
) -> List[Dict[str, Any]]:
    """Build concrete CLI commands for a given track, integrating repo scripts."""
    adb_flag = ["--adb"] + (["--adb-serial", device] if device else []) if use_adb else []
    device_flag = ["--serial", device] if device else []

    if track == TRACK_L1_GENUI:
        return [
            {
                "track": track,
                "step": "push_genui_ast",
                "description": "Sign and hot-push L1 GenUI AST / Schema bundle (~10-12ms)",
                "cmd": [
                    "python3",
                    "flavors/haipro/ota/hot-bundle-publish.py",
                    "sign",
                    "--signing-key",
                    signing_key,
                    "--bundle",
                    files[0] if files else "genui/schema.json",
                    "--build-id",
                    build_id,
                    "--rollback-index",
                    str(rollback_index),
                    "--out-dir",
                    f"{out_dir}/l1-genui",
                ],
            },
            {
                "track": track,
                "step": "deliver_genui_ast",
                "description": "Deliver signed L1 GenUI AST manifest via OTA push",
                "cmd": [
                    "python3",
                    "flavors/haipro/ota/ota-push.py",
                    "--manifest-file",
                    f"{out_dir}/l1-genui/manifest.json",
                    *adb_flag,
                ],
            },
        ]

    if track == TRACK_L2_HBC:
        bundle_out = f"{out_dir}/l2-hbc/index.android.bundle"
        cmds: List[Dict[str, Any]] = [
            {
                "track": track,
                "step": "bundle_hbc",
                "description": "Compile JS/TSX into Hermes bytecode (.hbc) bundle",
                "cwd": "system/agent-app",
                "cmd": [
                    "npx",
                    "expo",
                    "export:embed",
                    "--platform",
                    "android",
                    "--dev",
                    "false",
                    "--entry-file",
                    "index.ts",
                    "--bundle-output",
                    bundle_out,
                ],
            },
            {
                "track": track,
                "step": "sign_hbc",
                "description": "Sign L2 .hbc hot bundle with Ed25519 + rollback_index (M1.1 safety belt)",
                "cmd": [
                    "python3",
                    "flavors/haipro/ota/hot-bundle-publish.py",
                    "sign",
                    "--signing-key",
                    signing_key,
                    "--bundle",
                    bundle_out,
                    "--build-id",
                    build_id,
                    "--rollback-index",
                    str(rollback_index),
                    "--out-dir",
                    f"{out_dir}/l2-hbc",
                ],
            },
        ]
        if use_adb:
            cmds.append(
                {
                    "track": track,
                    "step": "adb_stage_hbc",
                    "description": "Generate ADB inbox stage commands for signed L2 .hbc bundle",
                    "cmd": [
                        "python3",
                        "flavors/haipro/ota/hot-bundle-publish.py",
                        "drill-commands",
                        "--out-dir",
                        f"{out_dir}/l2-hbc",
                        *device_flag,
                    ],
                }
            )
        else:
            cmds.append(
                {
                    "track": track,
                    "step": "ota_push_hbc",
                    "description": "Push signed L2 .hbc bundle via ota-push.py",
                    "cmd": [
                        "python3",
                        "flavors/haipro/ota/ota-push.py",
                        "--manifest-file",
                        f"{out_dir}/l2-hbc/manifest.json",
                    ],
                }
            )
        return cmds

    if track == TRACK_BG_RCU:
        return [
            {
                "track": track,
                "step": "publish_rcu_rules",
                "description": "Publish RCU rule bundle for Broker RuleBundleRegistry (~0.1s reload)",
                "cmd": [
                    "python3",
                    "flavors/haipro/ota/ota-publish.py",
                    "publish",
                    "--signing-key",
                    signing_key,
                    "--out-dir",
                    f"{out_dir}/rcu-rules",
                ],
            },
            {
                "track": track,
                "step": "push_rcu_rules",
                "description": "Push RCU rule bundle update to broker",
                "cmd": [
                    "python3",
                    "flavors/haipro/ota/ota-push.py",
                    "--manifest-file",
                    f"{out_dir}/rcu-rules/manifest.json",
                    "--components",
                    "broker",
                    *adb_flag,
                ],
            },
        ]

    if track == TRACK_BG_DAEMON:
        return [
            {
                "track": track,
                "step": "publish_daemon_slot",
                "description": "Sign and package backend daemon / broker artifact for dual-slot hot cut (30-50ms)",
                "cmd": [
                    "python3",
                    "flavors/haipro/ota/ota-publish.py",
                    "publish",
                    "--signing-key",
                    signing_key,
                    "--out-dir",
                    f"{out_dir}/daemon-hotcut",
                ],
            },
            {
                "track": track,
                "step": "push_daemon_slot",
                "description": "Trigger dual-slot warm-standby cutover via ota-push.py (broker-mux zero-drop)",
                "cmd": [
                    "python3",
                    "flavors/haipro/ota/ota-push.py",
                    "--manifest-file",
                    f"{out_dir}/daemon-hotcut/manifest.json",
                    "--components",
                    "broker",
                    *adb_flag,
                ],
            },
        ]

    if track == TRACK_PRIV_APP:
        touches_assistant = any(f.startswith("system/assistant/") for f in files)
        touches_agent = any(f.startswith(("system/agent-app/", "app/")) for f in files) or not touches_assistant
        components: List[str] = []
        cmds = []
        if touches_agent:
            components.append("agent")
            cmds.append(
                {
                    "track": track,
                    "step": "push_priv_app_agent",
                    "description": "Build and diff-overlay TakuAgent Priv-App APK (5-15s)",
                    "cmd": [
                        "python3",
                        "scripts/push-l3-apk.py",
                        "--component",
                        "agent-app",
                        *device_flag,
                    ],
                }
            )
        if touches_assistant:
            components.append("assistant")
            cmds.append(
                {
                    "track": track,
                    "step": "push_priv_app_assistant",
                    "description": "Build and diff-overlay AgentOSAssistant Priv-App APK (5-15s)",
                    "cmd": [
                        "python3",
                        "scripts/push-l3-apk.py",
                        "--component",
                        "assistant",
                        *device_flag,
                    ],
                }
            )
        if not use_adb:
            cmds.append(
                {
                    "track": track,
                    "step": "ota_publish_priv_app",
                    "description": "Publish signed Priv-App OTA manifest",
                    "cmd": [
                        "python3",
                        "flavors/haipro/ota/ota-publish.py",
                        "publish",
                        "--signing-key",
                        signing_key,
                        "--out-dir",
                        f"{out_dir}/priv-app",
                    ],
                }
            )
            cmds.append(
                {
                    "track": track,
                    "step": "ota_push_priv_app",
                    "description": "Push signed Priv-App update via ota-push.py",
                    "cmd": [
                        "python3",
                        "flavors/haipro/ota/ota-push.py",
                        "--manifest-file",
                        f"{out_dir}/priv-app/manifest.json",
                        "--components",
                        ",".join(components),
                    ],
                }
            )
        return cmds

    if track == TRACK_APEX_ROM:
        return [
            {
                "track": track,
                "step": "staged_apex_rom_flow",
                "description": "Route high-risk framework/sepolicy/APEX changes to Staged APEX / full ROM OTA (reboot required)",
                "cmd": [
                    "python3",
                    "scripts/pixel9-ota.py",
                    "--help",
                ],
                "advisory": True,
            }
        ]

    return []


def plan_hot_ship(
    changes: Sequence[GitChange],
    *,
    base_ref: Optional[str] = None,
    signing_key: str = "~/.haipro-ota/signing.pem",
    out_dir: str = "out/hot-ship",
    build_id: Optional[str] = None,
    rollback_index: int = 1,
    device: Optional[str] = None,
    use_adb: bool = False,
) -> Dict[str, Any]:
    """Analyze Git changes and produce a safety-merged multi-track hot-ship plan."""
    effective_build_id = build_id or f"hot-{int(time.time())}"
    track_files: Dict[str, List[str]] = {}
    non_runtime_files: List[str] = []
    classified_changes: List[Dict[str, Any]] = []

    for ch in changes:
        matched_tracks: List[str] = []
        for p in ch.all_paths():
            t = classify_path(p)
            if t not in matched_tracks:
                matched_tracks.append(t)
            if t == TRACK_NON_RUNTIME:
                if p not in non_runtime_files:
                    non_runtime_files.append(p)
            else:
                bucket = track_files.setdefault(t, [])
                if p not in bucket:
                    bucket.append(p)
        classified_changes.append({**ch.to_dict(), "tracks": matched_tracks})

    raw_tracks = sorted(track_files.keys())
    upgrades: List[Dict[str, str]] = []
    warnings: List[str] = []
    blocked = False
    requires_reboot = False

    if not raw_tracks:
        return {
            "schema": "haipro.hot-ship-plan/1",
            "mode": "ship",
            "base_ref": base_ref,
            "decision": "noop",
            "blocked": False,
            "requires_reboot": False,
            "raw_tracks": [],
            "execution_tracks": [],
            "upgrades": [],
            "warnings": [],
            "estimated_ms": {"min": 0, "max": 0, "label": "0ms"},
            "track_files": {},
            "non_runtime_files": non_runtime_files,
            "changes": classified_changes,
            "commands": [],
        }

    # Safety Gate 1: APEX / ROM / sepolicy / framework blocks blind hot push
    if TRACK_APEX_ROM in track_files:
        blocked = True
        requires_reboot = True
        apex_paths = track_files[TRACK_APEX_ROM]
        warnings.append(
            "BLOCKED: High-risk low-level paths touched ("
            + ", ".join(apex_paths[:5])
            + (" ..." if len(apex_paths) > 5 else "")
            + "). Hot push aborted; route to Staged APEX / full ROM OTA with reboot."
        )
        other_tracks = [t for t in raw_tracks if t != TRACK_APEX_ROM]
        for other in other_tracks:
            upgrades.append(
                {
                    "from": other,
                    "to": TRACK_APEX_ROM,
                    "reason": "Blocked and routed to Staged APEX / ROM because low-level framework/sepolicy/APEX files changed.",
                }
            )
        execution_tracks = [TRACK_APEX_ROM]
    else:
        # Safety Gate 2: Native (Priv-App) + L2 JS (.hbc) -> upgrade L2 into Priv-App
        active_tracks = set(raw_tracks)
        if TRACK_PRIV_APP in active_tracks and TRACK_L2_HBC in active_tracks:
            active_tracks.remove(TRACK_L2_HBC)
            upgrades.append(
                {
                    "from": TRACK_L2_HBC,
                    "to": TRACK_PRIV_APP,
                    "reason": (
                        "Native Android/Kotlin and JS/TSX modified together; "
                        "upgraded to Priv-App overlay to avoid ABI mismatch with standalone .hbc."
                    ),
                }
            )
            # Merge JS files into priv-app context for traceability without losing raw track_files
        execution_tracks = [t for t in EXECUTION_ORDER if t in active_tracks]

    commands: List[Dict[str, Any]] = []
    min_ms = 0
    max_ms = 0
    for track in execution_tracks:
        meta = TRACK_METADATA[track]
        lo, hi = meta["estimated_ms"]
        min_ms += lo
        max_ms += hi
        files_for_track = list(track_files.get(track, []))
        if track == TRACK_PRIV_APP and TRACK_L2_HBC in track_files:
            files_for_track.extend(track_files[TRACK_L2_HBC])
        commands.extend(
            _build_track_commands(
                track,
                files_for_track,
                signing_key=signing_key,
                out_dir=out_dir,
                build_id=effective_build_id,
                rollback_index=rollback_index,
                device=device,
                use_adb=use_adb,
            )
        )

    if blocked:
        decision = "block_route_to_apex_rom"
        est_label = TRACK_METADATA[TRACK_APEX_ROM]["estimated_label"]
    elif len(execution_tracks) == 1:
        decision = f"route_{execution_tracks[0]}"
        est_label = TRACK_METADATA[execution_tracks[0]]["estimated_label"]
    else:
        decision = "route_multi_track"
        est_label = f"~{min_ms}-{max_ms}ms"

    return {
        "schema": "haipro.hot-ship-plan/1",
        "mode": "ship",
        "base_ref": base_ref,
        "decision": decision,
        "blocked": blocked,
        "requires_reboot": requires_reboot,
        "raw_tracks": raw_tracks,
        "execution_tracks": execution_tracks,
        "tracks_detail": [TRACK_METADATA[t] for t in execution_tracks],
        "upgrades": upgrades,
        "warnings": warnings,
        "estimated_ms": {"min": min_ms, "max": max_ms, "label": est_label},
        "track_files": track_files,
        "non_runtime_files": non_runtime_files,
        "changes": classified_changes,
        "commands": commands,
    }


def _classify_endpoint_transport(target: str) -> str:
    """Classify an ADB serial or host:port into 'usb', 'lan', or 'tailscale'."""
    host = target
    if ":" in target and not target.startswith("["):
        host = target.rsplit(":", 1)[0]
    elif target.startswith("[") and "]:" in target:
        host = target[1 : target.index("]:")]
    else:
        # Pure serial (no port) -> USB
        return "usb"

    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        if host.endswith(".ts.net"):
            return "tailscale"
        return "lan"

    if ip.version == 4:
        cgnat = ipaddress.ip_network("100.64.0.0/10")
        if ip in cgnat:
            return "tailscale"
    return "lan"


def _looks_like_pixel9(text: str) -> bool:
    low = text.lower()
    return any(hint in low for hint in PIXEL9_HINTS)


def parse_adb_devices(output: str) -> List[DeviceCandidate]:
    """Parse `adb devices -l` into typed DeviceCandidate entries."""
    candidates: List[DeviceCandidate] = []
    for line in output.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("List of devices"):
            continue
        parts = stripped.split()
        if len(parts) < 2 or parts[1] != "device":
            continue
        serial = parts[0]
        if serial.startswith("emulator-"):
            continue
        details = " ".join(parts[2:])
        model_match = re.search(r"model:(\S+)", details)
        model = model_match.group(1) if model_match else ""
        transport = _classify_endpoint_transport(serial)
        candidates.append(
            DeviceCandidate(
                transport=transport,
                target=serial,
                source="adb-devices",
                model=model,
                is_pixel9=_looks_like_pixel9(details + " " + serial),
            )
        )
    return candidates


def parse_adb_mdns(output: str) -> List[DeviceCandidate]:
    """Parse `adb mdns services` for wireless TLS debugging endpoints."""
    candidates: List[DeviceCandidate] = []
    for line in output.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("List of"):
            continue
        parts = stripped.split()
        if len(parts) >= 3 and parts[1] == "_adb-tls-connect._tcp":
            endpoint = parts[2]
            transport = _classify_endpoint_transport(endpoint)
            candidates.append(
                DeviceCandidate(
                    transport=transport,
                    target=endpoint,
                    source="adb-mdns",
                    model="",
                    is_pixel9=_looks_like_pixel9(stripped),
                )
            )
    return candidates


def parse_tailscale_status(output: str) -> List[DeviceCandidate]:
    """Parse `tailscale status --json` for online Android / Pixel 9 peers."""
    try:
        data = json.loads(output)
    except ValueError:
        return []
    peers = data.get("Peer") or {}
    candidates: List[DeviceCandidate] = []
    for peer in peers.values():
        if not isinstance(peer, dict) or not peer.get("Online"):
            continue
        os_name = str(peer.get("OS", "")).lower()
        host_name = str(peer.get("HostName", ""))
        dns_name = str(peer.get("DNSName", ""))
        ips = peer.get("TailscaleIPs") or []
        if os_name != "android" and not _looks_like_pixel9(host_name + " " + dns_name):
            continue
        ipv4 = next((ip for ip in ips if ":" not in str(ip)), None)
        if not ipv4:
            continue
        candidates.append(
            DeviceCandidate(
                transport="tailscale",
                target=f"{ipv4}:5555",
                source="tailscale-status",
                model=host_name or dns_name.rstrip("."),
                is_pixel9=_looks_like_pixel9(host_name + " " + dns_name),
            )
        )
    return candidates


def discover_dev_links(
    *,
    explicit_device: Optional[str] = None,
    lan_host: Optional[str] = None,
    tailscale_host: Optional[str] = None,
    env: Optional[Dict[str, str]] = None,
    runner: Optional[Callable[..., subprocess.CompletedProcess]] = None,
) -> Tuple[Optional[DeviceCandidate], List[DeviceCandidate], List[str]]:
    """Discover Pixel 9 dev link following strict priority: USB -> LAN -> Tailscale."""
    environ = os.environ if env is None else env
    exec_run = runner or subprocess.run
    notes: List[str] = []

    if explicit_device:
        candidate = DeviceCandidate(
            transport=_classify_endpoint_transport(explicit_device),
            target=explicit_device,
            source="explicit",
            model="",
            is_pixel9=_looks_like_pixel9(explicit_device),
        )
        return candidate, [candidate], notes

    candidates: List[DeviceCandidate] = []

    def _safe_run(cmd: Sequence[str]) -> Optional[str]:
        try:
            proc = exec_run(list(cmd), capture_output=True, text=True, check=False, timeout=3)
            if proc.returncode == 0:
                return proc.stdout
        except (OSError, subprocess.SubprocessError):
            return None
        return None

    adb_bin = environ.get("ADB", "adb")
    adb_out = _safe_run([adb_bin, "devices", "-l"])
    if adb_out is not None:
        candidates.extend(parse_adb_devices(adb_out))
    else:
        notes.append("adb not available or failed during USB/ADB probe")

    mdns_out = _safe_run([adb_bin, "mdns", "services"])
    if mdns_out:
        existing_targets = {c.target for c in candidates}
        for cand in parse_adb_mdns(mdns_out):
            if cand.target not in existing_targets:
                candidates.append(cand)

    effective_lan = lan_host or environ.get("HAIPRO_DEVICE_LAN_IP")
    if effective_lan:
        target = effective_lan if ":" in effective_lan else f"{effective_lan}:5555"
        candidates.append(DeviceCandidate(transport="lan", target=target, source="env"))

    ts_out = _safe_run(["tailscale", "status", "--json"])
    if ts_out:
        existing_targets = {c.target for c in candidates}
        for cand in parse_tailscale_status(ts_out):
            if cand.target not in existing_targets:
                candidates.append(cand)

    effective_ts = tailscale_host or environ.get("HAIPRO_TAILSCALE_HOST")
    if effective_ts:
        target = effective_ts if ":" in effective_ts else f"{effective_ts}:5555"
        candidates.append(DeviceCandidate(transport="tailscale", target=target, source="env"))

    if not candidates:
        return None, [], notes

    priority_rank = {t: i for i, t in enumerate(TRANSPORT_PRIORITY)}
    candidates.sort(key=lambda c: (priority_rank.get(c.transport, 99), 0 if c.is_pixel9 else 1, c.target))
    return candidates[0], candidates, notes


def plan_hot_dev(
    *,
    explicit_device: Optional[str] = None,
    port: int = DEFAULT_METRO_PORT,
    debounce_ms: int = DEFAULT_HMR_DEBOUNCE_MS,
    fast_transform: bool = True,
    lan_host: Optional[str] = None,
    tailscale_host: Optional[str] = None,
    env: Optional[Dict[str, str]] = None,
    runner: Optional[Callable[..., subprocess.CompletedProcess]] = None,
) -> Dict[str, Any]:
    """Build the `haipro dev --hot` execution plan with link discovery and M1.2 env injection."""
    selected, candidates, notes = discover_dev_links(
        explicit_device=explicit_device,
        lan_host=lan_host,
        tailscale_host=tailscale_host,
        env=env,
        runner=runner,
    )

    injected_env = {
        "HAIPRO_FAST_TRANSFORM": "1" if fast_transform else "0",
        "HAIPRO_HMR_DEBOUNCE_MS": str(debounce_ms),
    }

    commands: List[Dict[str, Any]] = []
    if selected is not None:
        if selected.transport == "usb":
            commands.append(
                {
                    "step": "adb_reverse",
                    "description": f"Bind USB adb reverse tunnel tcp:{port} -> tcp:{port}",
                    "cmd": ["adb", "-s", selected.target, "reverse", f"tcp:{port}", f"tcp:{port}"],
                }
            )
            metro_host_args = ["--localhost"]
        elif selected.transport == "lan":
            if selected.source != "adb-devices":
                commands.append(
                    {
                        "step": "adb_connect_lan",
                        "description": f"Connect to Pixel 9 over direct LAN ({selected.target})",
                        "cmd": ["adb", "connect", selected.target],
                    }
                )
            metro_host_args = ["--lan"]
        else:
            if selected.source != "adb-devices":
                commands.append(
                    {
                        "step": "adb_connect_tailscale",
                        "description": f"Connect to Pixel 9 over Tailscale ({selected.target})",
                        "cmd": ["adb", "connect", selected.target],
                    }
                )
            metro_host_args = ["--lan"]
    else:
        notes.append("No USB/LAN/Tailscale Pixel 9 link discovered; defaulting Metro to --lan")
        metro_host_args = ["--lan"]

    commands.append(
        {
            "step": "start_metro_hot",
            "description": "Start Expo/Metro dev server with M1.2 SWC fast-transform + 8ms HMR debounce",
            "cwd": "system/agent-app",
            "env": injected_env,
            "cmd": ["npx", "expo", "start", "--dev-client", "--port", str(port), *metro_host_args],
        }
    )

    return {
        "schema": "haipro.hot-dev-plan/1",
        "mode": "dev",
        "link_priority": list(TRANSPORT_PRIORITY),
        "selected_link": selected.to_dict() if selected else None,
        "discovered_links": [c.to_dict() for c in candidates],
        "env": injected_env,
        "port": port,
        "notes": notes,
        "commands": commands,
    }


def _format_cmd(entry: Dict[str, Any]) -> str:
    prefix = ""
    if entry.get("env"):
        prefix = " ".join(f"{k}={shlex.quote(str(v))}" for k, v in entry["env"].items()) + " "
    cmd_str = " ".join(shlex.quote(str(x)) for x in entry["cmd"])
    if entry.get("cwd"):
        return f"(cd {shlex.quote(str(entry['cwd']))} && {prefix}{cmd_str})"
    return prefix + cmd_str


def render_ship_human(plan: Dict[str, Any], dry_run: bool) -> str:
    lines = [
        f"HaiPro Hot Ship Router ({'DRY-RUN' if dry_run else 'EXEC'}): decision={plan['decision']}",
        f"Estimated latency: {plan['estimated_ms']['label']}",
    ]
    if plan["base_ref"]:
        lines.append(f"Git base: {plan['base_ref']}")
    if plan["warnings"]:
        for w in plan["warnings"]:
            lines.append(f"[WARN] {w}")
    if plan["upgrades"]:
        lines.append("Safety upgrades:")
        for u in plan["upgrades"]:
            lines.append(f"  - {u['from']} -> {u['to']}: {u['reason']}")
    if plan["execution_tracks"]:
        lines.append("Execution tracks (dependency-safe order):")
        for idx, track in enumerate(plan["execution_tracks"], 1):
            meta = TRACK_METADATA[track]
            files = plan["track_files"].get(track, [])
            lines.append(f"  {idx}. {meta['name']} [{track}] ({meta['estimated_label']}) - {len(files)} file(s)")
    else:
        lines.append("No runtime changes to ship.")
    if plan["commands"]:
        lines.append("Commands:")
        for entry in plan["commands"]:
            lines.append(f"  $ {_format_cmd(entry)}")
    return "\n".join(lines)


def render_dev_human(plan: Dict[str, Any], dry_run: bool) -> str:
    sel = plan["selected_link"]
    link_desc = f"{sel['transport'].upper()} ({sel['target']}, source={sel['source']})" if sel else "NONE (fallback --lan)"
    lines = [
        f"HaiPro Hot Dev ({'DRY-RUN' if dry_run else 'EXEC'})",
        f"Link priority: {' -> '.join(plan['link_priority'])}",
        f"Selected link: {link_desc}",
        "Injected M1.2 env: " + " ".join(f"{k}={v}" for k, v in plan["env"].items()),
    ]
    for note in plan["notes"]:
        lines.append(f"[NOTE] {note}")
    lines.append("Startup commands:")
    for entry in plan["commands"]:
        lines.append(f"  $ {_format_cmd(entry)}")
    return "\n".join(lines)


def _execute_commands(
    commands: Sequence[Dict[str, Any]],
    repo_root: pathlib.Path = ROOT,
    runner: Optional[Callable[..., subprocess.CompletedProcess]] = None,
) -> int:
    exec_run = runner or subprocess.run
    for entry in commands:
        if entry.get("advisory"):
            continue
        cwd = repo_root / entry["cwd"] if entry.get("cwd") else repo_root
        cmd_env = os.environ.copy()
        if entry.get("env"):
            cmd_env.update({k: str(v) for k, v in entry["env"].items()})
        proc = exec_run(entry["cmd"], cwd=str(cwd), env=cmd_env, check=False)
        if proc.returncode != 0:
            return proc.returncode
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="haipro",
        description="HaiPro OS hot-reload smart Git router & dev fast-path CLI (M2.3)",
    )
    sub = parser.add_subparsers(dest="subcommand", required=True)

    ship = sub.add_parser("ship", help="Analyze git diff and route changes to the optimal hot-reload track")
    ship.add_argument("--hot", action="store_true", help="Enable v2.0 multi-track hot-reload router")
    ship.add_argument("--dry-run", action="store_true", help="Print routing plan without executing commands")
    ship.add_argument("--base", dest="base_ref", help="Compare against git ref (e.g. origin/main)")
    ship.add_argument("--json", action="store_true", dest="as_json", help="Emit structured JSON plan")
    ship.add_argument("--signing-key", default=os.environ.get("HAIPRO_OTA_SIGNING_KEY", "~/.haipro-ota/signing.pem"))
    ship.add_argument("--out-dir", default="out/hot-ship")
    ship.add_argument("--build-id")
    ship.add_argument("--rollback-index", type=int, default=1)
    ship.add_argument("--device", help="Target ADB device serial/endpoint")
    ship.add_argument("--adb", action="store_true", help="Deliver via ADB instead of bridge OTA queue")
    ship.add_argument("--no-untracked", action="store_true", help="Ignore untracked files in git status")

    dev = sub.add_parser("dev", help="Start M1.2 ultra-fast dev HMR loop with automatic Pixel 9 link discovery")
    dev.add_argument("--hot", action="store_true", help="Enable M1.2 hot dev mode (SWC + 8ms debounce)")
    dev.add_argument("--dry-run", action="store_true", help="Print discovered link and startup commands only")
    dev.add_argument("--device", help="Explicit Pixel 9 ADB serial or host:port")
    dev.add_argument("--json", action="store_true", dest="as_json", help="Emit structured JSON plan")
    dev.add_argument("--port", type=int, default=DEFAULT_METRO_PORT)
    dev.add_argument("--debounce-ms", type=int, default=DEFAULT_HMR_DEBOUNCE_MS)
    dev.add_argument("--no-fast-transform", action="store_true", help="Set HAIPRO_FAST_TRANSFORM=0")
    dev.add_argument("--lan-host", help="Optional direct LAN IP/host for Pixel 9")
    dev.add_argument("--tailscale-host", help="Optional Tailscale IP/host for Pixel 9")
    return parser


def main(
    argv: Optional[Sequence[str]] = None,
    *,
    repo_root: pathlib.Path = ROOT,
    runner: Optional[Callable[..., subprocess.CompletedProcess]] = None,
    env: Optional[Dict[str, str]] = None,
) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.subcommand == "ship":
        try:
            changes = collect_git_changes(
                repo_root=repo_root,
                base_ref=args.base_ref,
                include_untracked=not args.no_untracked,
                runner=runner,
            )
        except (OSError, subprocess.CalledProcessError) as exc:
            err = {"error": "GIT_DIFF_FAILED", "detail": str(exc)}
            if args.as_json:
                print(json.dumps(err, indent=2, ensure_ascii=False))
            else:
                print(f"error: git diff failed: {exc}", file=sys.stderr)
            return 2

        plan = plan_hot_ship(
            changes,
            base_ref=args.base_ref,
            signing_key=args.signing_key,
            out_dir=args.out_dir,
            build_id=args.build_id,
            rollback_index=args.rollback_index,
            device=args.device,
            use_adb=args.adb,
        )
        if args.as_json:
            print(json.dumps(plan, indent=2, ensure_ascii=False))
        else:
            print(render_ship_human(plan, dry_run=args.dry_run))

        if args.dry_run:
            return 0
        if plan["blocked"]:
            return 3
        return _execute_commands(plan["commands"], repo_root=repo_root, runner=runner)

    if args.subcommand == "dev":
        plan = plan_hot_dev(
            explicit_device=args.device,
            port=args.port,
            debounce_ms=args.debounce_ms,
            fast_transform=not args.no_fast_transform,
            lan_host=args.lan_host,
            tailscale_host=args.tailscale_host,
            env=env,
            runner=runner,
        )
        if args.as_json:
            print(json.dumps(plan, indent=2, ensure_ascii=False))
        else:
            print(render_dev_human(plan, dry_run=args.dry_run))

        if args.dry_run:
            return 0
        return _execute_commands(plan["commands"], repo_root=repo_root, runner=runner)

    return 2


if __name__ == "__main__":
    sys.exit(main())

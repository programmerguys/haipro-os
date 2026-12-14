#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""HaiPro OS hot-reload smart Git router & dev fast-path CLI (M2.3).

Subcommands:
    haipro ship --hot [--dry-run] [--base REF] [--json]
                      [--signing-key KEY] [--slot-key JSON_KEY] [--out-dir DIR]
                      [--prev-build-dir DIR] [--prev-signed-dir DIR]
                      [--build-id ID] [--rollback-index N] [--device SERIAL] [--adb]
    haipro dev --hot  [--dry-run] [--device SERIAL] [--json]
                      [--port PORT] [--debounce-ms MS]
                      [--lan-host HOST] [--tailscale-host HOST]
    haipro live TOOL [ARGS...]   (Live-OS host tools: flavors/haipro/liveos/cli/TOOL.py, see docs/live-os/)
    haipro fusion TOOL [ARGS...] (Fusion Mode host tools: flavors/haipro/fusion/cli/TOOL.py, see docs/fusion/)

Aligned with HaiPro OS Hot Reload v2.0 execution contract:
  - L1 GenUI AST track (~10-12 ms; dedicated L1 AST schema/template channel)
  - L2 .hbc diff hot-bundle track (~200-300 ms; M1.3 split-hbc + hot-bundle-publish.py sign-split)
  - Backend RCU rule-bundle track (~0.1 s; JSON validation + atomic push to broker bundles/)
  - Backend daemon dual-slot hot-cut track (30-50 ms; Go hotcut/connect + haipro-supervisor / broker OTA)
  - Priv-App diff overlay track (5-15 s; scripts/push-l3-apk.py or ota-publish.py + ota-push.py)
  - Shell warm-cut track (seconds; SystemUI / Launcher3 single-process swap via `haipro live shell`, Live-OS A4).
    Without a shell build backend it blocks exactly like the ROM track (exit code 3) and prints the commands.
  - Low-level APEX / ROM / native C++ / build-system track (blocks blind hot push; exit code 3)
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
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

ROOT = pathlib.Path(__file__).resolve().parents[3]
# scripts/haipro launches this file directly from ota/, outside the liveos
# package. Keep the dependency local to this checkout, even from another cwd.
sys.path.insert(0, str(ROOT / "flavors" / "haipro"))
try:
    from liveos.shell import verify_consumers
finally:
    sys.path.pop(0)

AGENT_APP_DIR = ROOT / "system" / "agent-app"
AGENT_PACKAGE = "org.agentos.agent"
HOT_INBOX_DIR = f"/data/user/0/{AGENT_PACKAGE}/files/hot_inbox"
GENUI_AST_DIR = f"/data/user/0/{AGENT_PACKAGE}/files/genui_ast"
RCU_BUNDLES_DIR = "/data/local/agentos/runtime/haipro/bundles"

# Track identifiers (ordered by dependency-safe execution order for hot tracks)
TRACK_BG_DAEMON = "bg_daemon_hotcut"
TRACK_BG_RCU = "bg_rcu_rules"
TRACK_PRIV_APP = "priv_app_overlay"
TRACK_SHELL_WARM = "shell_warm_cut"
TRACK_L2_HBC = "l2_hbc_hot"
TRACK_L1_GENUI = "l1_genui_ast"
TRACK_APEX_ROM = "apex_rom_staged"
TRACK_MANUAL = "manual_release_required"
TRACK_NON_RUNTIME = "non_runtime"

EXECUTION_ORDER: Tuple[str, ...] = (
    TRACK_BG_DAEMON,
    TRACK_BG_RCU,
    TRACK_PRIV_APP,
    TRACK_SHELL_WARM,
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
        "name": "L2 .hbc Diff Hot Bundle (split-hbc)",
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
    TRACK_SHELL_WARM: {
        "id": TRACK_SHELL_WARM,
        "name": "Shell Warm Cut (SystemUI / Launcher3, one process)",
        "estimated_ms": (2000, 10000),
        "estimated_label": "seconds (one-process warm cut, A4 budget)",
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
    TRACK_MANUAL: {
        "id": TRACK_MANUAL,
        "name": "No complete deployment route",
        "estimated_ms": None,
        "estimated_label": "Manual release required",
        "requires_reboot": False,
        "blocks_hot_push": True,
    },
}

# Live-OS shell warm-cut lane (spec §2.2 units.json, §2.7): source prefix -> shell unit. The lane's own
# flavors/haipro/liveos/shell/units.json (PR A4) is authoritative when present; this is the fallback.
SHELL_UNIT_SOURCES: Tuple[Tuple[str, str], ...] = tuple(
    (prefix, unit) for unit, sources in verify_consumers.SHELLS.items() for prefix in sources
)
SHELL_UNITS_FILE = "flavors/haipro/liveos/shell/units.json"
LIVEOS_CLI_DIR = "flavors/haipro/liveos/cli"
FUSION_CLI_DIR = "flavors/haipro/fusion/cli"
# The Live-OS Java sources may be compiled into multiple independent processes.
LIVE_KERNEL_SOURCES = verify_consumers.KERNEL
LIVE_KERNEL_DIR = "system/live-kernel/"
LIVE_TOOL_RE = re.compile(r"[a-z][a-z0-9_]{0,63}")

DEFAULT_METRO_PORT = 8081
DEFAULT_HMR_DEBOUNCE_MS = 8

# Match the Android and gs-6.1 checkouts as well as the exported partition
# trees. A file can be an extensionless executable, a config, or a blob.
PLATFORM_ROOTS = frozenset({
    "android", "apex", "arch", "art", "bionic", "boot", "bootable", "bootloader", "build",
    "dalvik", "device", "drivers", "external", "firmware", "framework", "frameworks", "hal",
    "hardware", "images", "init", "init_boot", "install", "kernel", "libcore", "libnativehelper",
    "lineage", "lineage-sdk", "manifest", "meta", "odm", "odm_dlkm", "ota", "packages",
    "prebuilts", "prebuilt_images", "product", "pvmfw", "radio", "recovery", "root",
    "sepolicy", "services", "system_dlkm", "system_ext", "system_other", "toolchain", "tools",
    "trusty", "vendor", "vendor_boot", "vendor_dlkm", "vendor_kernel_boot",
})
APEX_ROM_PREFIXES = (
    "common/gki/",
    "private/devices/",
    "private/google-modules/",
    "system/core/",
    "system/hardware/",
    "system/update_engine/",
    "system/sepolicy/",
    "image/",
    # Non-hot-reloadable system/ ROM & HAL modules (anything in system/ other than agent-app & assistant)
    "system/camera-pipeline/",
    "system/audio-engine/",
    "system/display/",
    "system/island/",
    "system/lockscreen/",
    "system/memory/",
    "system/overlay/",
    "system/proactivity/",
    "system/surfaces/",
    "system/taku-surf/",
    "system/tryon/",
    "system/desktop-widgets/",
    "system/environment-signals/",
    "system/notebook/",
    "system/plugins/",
    "system/ai/",
)
APEX_ROM_EXTENSIONS = {
    ".c", ".cpp", ".cc", ".cxx", ".h", ".hpp", ".s", ".bp", ".mk", ".te", ".cil",
    ".rc", ".dtb", ".dtbo", ".dts", ".dtsi", ".efi", ".img", ".ko", ".hal",
    ".apex", ".capex", ".apk", ".so", ".elf", ".art", ".oat", ".odex", ".vdex",
    ".jar", ".dex",
}
PACKAGED_NATIVE = re.compile(r"\.(?:ko|img)\.(?:gz|lz4|xz|zst)$|\.so(?:\.\d+)+$", re.IGNORECASE)
APEX_ROM_BASENAMES = {
    "Android.bp",
    "Android.mk",
    "file_contexts",
    "seapp_contexts",
    "property_contexts",
    "service_contexts",
    "hwservice_contexts",
    "vndservice_contexts",
    "apex_manifest.json",
    "apex_manifest.pb",
    "fstab", "vmlinux", "vmlinuz", "Image", "Image.gz", "Image.lz4", "payload.bin",
    "Kconfig", "Kbuild", "defconfig", "modules.load", "modules.dep", "modules.alias",
}
APEX_ROM_BUILD_SCRIPTS = {
    "flavors/haipro/apply-flavor.py",
    "flavors/haipro/flavor.json",
    "flavors/haipro/ota-manifest.template.json",
    "scripts/android-env.sh",
    "scripts/kotlin-env.sh",
    "scripts/compile-jvm.sh",
    "scripts/prepare-image-assets.py",
    "scripts/publish-rom-release.py",
    "scripts/release-inventory.py",
    "scripts/make-release-keys.py",
    "scripts/aosp-test-keys.py",
}
ROM_SCRIPT_PREFIXES = ("scripts/build-", "scripts/pixel9-", "scripts/image_", "scripts/ota_")
# Directories where native/build/runtime code must be blocked rather than silently ignored
HIGH_RISK_INFRA_PREFIXES = (
    "adapters/",
    "tooling/",
    "core/",
    "flavors/haipro/apps/",
)
HIGH_RISK_INFRA_EXTENSIONS = {".java", ".kt", ".sh", ".aidl", ".rs"}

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
    r")"
)

DAEMON_HOTCUT_PREFIXES = (
    "flavors/haipro/hotcut/",
    "flavors/haipro/connect/",
    "system/assistant/broker/",
)
# Also compiled into the standalone Assistant APK by system/assistant/build.sh.
# The coverage command independently compares this list with the compile_jvm inputs.
ASSISTANT_BROKER_SOURCES = frozenset(
    "system/assistant/broker/org/agentos/lab/" + name
    for name in ("UiCardRequest.kt", "ComposerInput.java", "ErrorCodes.java",
                 "SensitiveAppPolicy.java", "OneTimeCodeFilter.java")
)

L2_JS_PREFIXES = (
    "system/agent-app/src/",
    "system/agent-app/app/",
    "app/",
    "system/agent-app/public/",
    "system/agent-app/assets/",
)
L2_JS_EXTENSIONS = {".js", ".jsx", ".ts", ".tsx", ".mjs", ".cjs", ".css", ".json"}
PRIV_APP_NATIVE_EXTENSIONS = {".kt", ".java", ".aidl", ".gradle", ".kts", ".pro"}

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
    cleaned = path.replace("\\", "/")
    while cleaned.startswith("./"):
        cleaned = cleaned[2:]
    return cleaned


def parse_git_name_status_z(output: str) -> List[GitChange]:
    """Parse NUL-delimited `git diff --name-status -z` output safely (handles UTF-8, tabs, quotes, spaces)."""
    tokens = output.split("\0")
    changes: List[GitChange] = []
    i = 0
    while i < len(tokens):
        code = tokens[i]
        i += 1
        if not code:
            continue
        kind = code[0]
        score: Optional[int] = None
        if len(code) > 1 and code[1:].isdigit():
            score = int(code[1:])
        if kind in ("R", "C"):
            if i + 1 >= len(tokens):
                break
            old_p = normalize_repo_path(tokens[i])
            new_p = normalize_repo_path(tokens[i + 1])
            i += 2
            changes.append(GitChange(status=kind, path=new_p, old_path=old_p, score=score))
        else:
            if i >= len(tokens):
                break
            p = normalize_repo_path(tokens[i])
            i += 1
            changes.append(GitChange(status=kind, path=p, score=score))
    return changes


def parse_git_name_status(output: str) -> List[GitChange]:
    """Parse either NUL-delimited (`-z`) or newline/tab `git diff --name-status` output."""
    if "\0" in output:
        return parse_git_name_status_z(output)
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
    """Collect changed files from git using `-z` (NUL-delimited) to prevent filename quoting/tab bypasses."""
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
        for ch in parse_git_name_status(_run_git(["diff", "--name-status", "-M", "-z", base_ref])):
            seen[(ch.status, ch.path, ch.old_path)] = ch
    else:
        for diff_args in (
            ["diff", "--cached", "--name-status", "-M", "-z"],
            ["diff", "--name-status", "-M", "-z"],
        ):
            for ch in parse_git_name_status(_run_git(diff_args)):
                seen[(ch.status, ch.path, ch.old_path)] = ch

    if include_untracked:
        untracked_out = _run_git(["ls-files", "--others", "--exclude-standard", "-z"])
        raw_items = untracked_out.split("\0") if "\0" in untracked_out else untracked_out.splitlines()
        for raw in raw_items:
            p = normalize_repo_path(raw)
            if p:
                key = ("A", p, None)
                if not any(k[1] == p for k in seen):
                    seen[key] = GitChange(status="A", path=p)

    return sorted(seen.values(), key=lambda c: (c.path, c.status, c.old_path or ""))


def classify_path(path: str) -> str:
    """Classify a repository-relative path, including blocked and non-runtime changes."""
    p = normalize_repo_path(path)
    if not p or p == ".":
        return TRACK_NON_RUNTIME

    pure = pathlib.PurePosixPath(p)
    name = pure.name
    suffix = pure.suffix.lower()

    # 1. High-risk low-level APEX / ROM / sepolicy / C/C++ / AOSP build files (ALWAYS highest priority!)
    if (suffix in APEX_ROM_EXTENSIONS or name in APEX_ROM_BASENAMES
            or PACKAGED_NATIVE.search(name) or name.startswith("fstab.")
            or name.endswith("_defconfig") or ".modules.load" in name):
        return TRACK_APEX_ROM
    if (p in APEX_ROM_BUILD_SCRIPTS or p.startswith(ROM_SCRIPT_PREFIXES)
            or (p.startswith("flavors/haipro/liveos/shell/") and suffix == ".sh")):
        return TRACK_APEX_ROM
    if (pure.is_absolute() or ".." in pure.parts
            or pure.parts[0].lower() in PLATFORM_ROOTS or p.startswith("SYSTEM/")
            or {"sepolicy", "apex", "firmware"} & set(pure.parts[:-1])):
        return TRACK_APEX_ROM
    # These are independent products, even when paths sit below a shell or APK root.
    if verify_consumers.image_consumers(p):
        return TRACK_APEX_ROM
    if verify_consumers.manual_consumers(p):
        return TRACK_MANUAL
    # 1b. Live-OS shell warm-cut lane (SystemUI / Launcher3 sources and patches). Whether it can run is decided
    # per plan (a shell build backend must exist); without one the plan blocks exactly like the ROM track.
    if p.startswith(LIVE_KERNEL_SOURCES) and suffix in (".java", ".kt"):
        return TRACK_PRIV_APP
    if shell_unit_for(p) is not None:
        return TRACK_SHELL_WARM
    if p.startswith(APEX_ROM_PREFIXES):
        return TRACK_APEX_ROM
    if any(p.startswith(prefix) for prefix in HIGH_RISK_INFRA_PREFIXES) and (
        suffix in HIGH_RISK_INFRA_EXTENSIONS or name in ("AndroidManifest.xml", "build.sh")
    ):
        return TRACK_APEX_ROM

    # aapt2 links the whole Assistant assets tree, including Markdown skills.
    # The Kotlin notices are also bundled into the separately signed broker.
    if p.startswith("system/assistant/assets/licenses/"):
        return TRACK_APEX_ROM
    if p.startswith("system/assistant/assets/"):
        return TRACK_PRIV_APP
    # Gradle packages the main source set even when a resource's path contains
    # "tests", a fixture-like basename or a Markdown file.
    if p.startswith("system/agent-app/modules/") and "/android/src/main/" in p:
        return TRACK_PRIV_APP
    # 2. Non-runtime docs, tests, metadata
    if p in NON_RUNTIME_ROOT_FILES or suffix == ".md":
        return TRACK_NON_RUNTIME
    if any(p.startswith(prefix) for prefix in NON_RUNTIME_PREFIXES):
        return TRACK_NON_RUNTIME
    # Java/Kotlin source sets define test membership. A production class such
    # as the broker's OtaSelfTest is invoked on the device during upgrades.
    if TEST_FILE_RE.search(p):
        return TRACK_NON_RUNTIME
    # Android.bp packages native executables, licenses and prebuilt inputs from
    # these adapters. Their entry points can have no extension (e.g. codex).
    if p.startswith(("adapters/codex-runtime/", "adapters/network-client/")):
        return TRACK_APEX_ROM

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

    # 6. Priv-App diff overlay (ONLY agent-app & assistant Kotlin/Java/Manifest/plugins/resources)
    if p.startswith("system/agent-app/modules/") and (
        "/android/" in p or suffix in PRIV_APP_NATIVE_EXTENSIONS or name == "AndroidManifest.xml"
    ):
        return TRACK_PRIV_APP
    if p.startswith(("system/agent-app/android/", "system/agent-app/plugins/", "system/assistant/src/")):
        return TRACK_PRIV_APP
    if p.startswith(("system/agent-app/", "system/assistant/")) and (
        suffix in PRIV_APP_NATIVE_EXTENSIONS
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

    # 7b. Live-OS kernel host test scripts and fixtures are not runtime.
    if p.startswith(LIVE_KERNEL_DIR):
        return TRACK_NON_RUNTIME

    # 8. Host tooling / repo infra vs conservative block for unrecognized system/ runtime files
    if p.startswith(("flavors/haipro/ota/", "scripts/", "sdk/", "spec/")):
        return TRACK_NON_RUNTIME
    if p.startswith("system/"):
        return TRACK_APEX_ROM

    return TRACK_NON_RUNTIME


def shell_unit_for(path: str) -> Optional[str]:
    """First shell for primary classification only. Planning must include all consumers."""
    return next(iter(verify_consumers.shell_units_for(normalize_repo_path(path))), None)


def _shell_units(repo_root: pathlib.Path) -> List[Tuple[str, str]]:
    """(prefix, unit) pairs: the lane's units.json when present and valid, else SHELL_UNIT_SOURCES."""
    try:
        data = json.loads((repo_root / SHELL_UNITS_FILE).read_text(encoding="utf-8"))
        pairs = [
            (normalize_repo_path(src).rstrip("/") + "/", str(unit))
            for unit, spec in data["units"].items()
            for src in spec.get("sources", [])
        ]
        if pairs:
            return pairs
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        pass
    return list(SHELL_UNIT_SOURCES)


def classify_path_tracks(path: str) -> List[str]:
    """Every track a path needs: classify_path's track plus the ones sharing its sources."""
    primary = classify_path(path)
    p = normalize_repo_path(path)
    tracks = [primary]
    if primary == TRACK_BG_DAEMON and p in ASSISTANT_BROKER_SOURCES:
        tracks.append(TRACK_PRIV_APP)
    if primary in (TRACK_PRIV_APP, TRACK_SHELL_WARM):
        hosts = verify_consumers.consumers_for(p)
        if "agent" in hosts and TRACK_PRIV_APP not in tracks:
            tracks.append(TRACK_PRIV_APP)
        if "broker" in hosts:
            tracks.append(TRACK_BG_DAEMON)
        if verify_consumers.shell_units_for(p) and TRACK_SHELL_WARM not in tracks:
            tracks.append(TRACK_SHELL_WARM)
    return tracks


def _load_liveos_tool(repo_root: pathlib.Path, tool: str) -> Any:
    """Imports flavors/haipro/liveos/cli/<tool>.py as package module liveos.cli.<tool> from this repo root."""
    import importlib

    if not LIVE_TOOL_RE.fullmatch(tool):
        raise ImportError(f"invalid live tool name: {tool!r}")
    flavor_dir = (repo_root / "flavors" / "haipro").resolve()
    if not (flavor_dir / "liveos" / "cli" / f"{tool}.py").is_file():
        raise ImportError(f"unknown live tool: {tool}")
    # Another repo root (tests, a second worktree) may have imported its own liveos package: drop it.
    for name in [n for n in sys.modules if n == "liveos" or n.startswith("liveos.")]:
        origin = getattr(sys.modules[name], "__file__", None) or ""
        if not origin or not pathlib.Path(origin).resolve().is_relative_to(flavor_dir):
            del sys.modules[name]
    if str(flavor_dir) not in sys.path:
        sys.path.insert(0, str(flavor_dir))
    return importlib.import_module(f"liveos.cli.{tool}")


def detect_shell_backend(repo_root: pathlib.Path) -> Optional[str]:
    """The shell lane's build backend for `haipro ship --hot`, or None.

    Contract with PR A4: flavors/haipro/liveos/cli/shell.py may define ``ship_backend(repo_root) -> Optional[str]``
    returning "tree" or "prebuilt" when it can build a unit APK from this checkout. Absent module, absent function,
    a falsy answer or any error means no backend, and the plan blocks with exit code 3 as before.
    """
    try:
        module = _load_liveos_tool(repo_root, "shell")
        backend = getattr(module, "ship_backend", None)
        answer = backend(repo_root) if callable(backend) else None
    except Exception:  # noqa: BLE001 - any failure means "no backend"
        return None
    return answer if isinstance(answer, str) and answer else None


def live_tools(repo_root: pathlib.Path) -> List[str]:
    cli = repo_root / LIVEOS_CLI_DIR
    if not cli.is_dir():
        return []
    return sorted(f.stem for f in cli.glob("*.py") if LIVE_TOOL_RE.fullmatch(f.stem))


def run_live(argv: Sequence[str], repo_root: pathlib.Path = ROOT) -> int:
    """`haipro live TOOL ARGS...` -> flavors/haipro/liveos/cli/TOOL.py main(ARGS)."""
    tools = live_tools(repo_root)
    usage = "usage: haipro live TOOL [ARGS...]\ntools: " + (", ".join(tools) if tools else "(none yet)")
    if not argv or argv[0] in ("-h", "--help"):
        print(usage, file=sys.stdout if argv else sys.stderr)
        return 0 if argv else 2
    tool, rest = argv[0], list(argv[1:])
    if tool not in tools:
        print(f"error: unknown live tool {tool!r}\n{usage}", file=sys.stderr)
        return 2
    try:
        module = _load_liveos_tool(repo_root, tool)
    except ImportError as exc:
        print(f"error: cannot load live tool {tool!r}: {exc}", file=sys.stderr)
        return 2
    entry = getattr(module, "main", None)
    if not callable(entry):
        print(f"error: live tool {tool!r} has no main(argv)", file=sys.stderr)
        return 2
    try:
        code = entry(rest)
    except SystemExit as exc:  # argparse inside the tool
        code = exc.code
    if code is None:
        return 0
    return code if isinstance(code, int) else 1


def _adb_prefix(device: Optional[str]) -> List[str]:
    return ["adb", "-s", device] if device else ["adb"]


def _resolve_out_dir(repo_root: pathlib.Path, out_dir: str) -> pathlib.Path:
    p = pathlib.Path(out_dir)
    return p.resolve() if p.is_absolute() else (repo_root / p).resolve()


def _affected_shells(files: Sequence[str], repo_root: pathlib.Path) -> List[str]:
    pairs = _shell_units(repo_root)
    units = set()
    for path in files:
        p = normalize_repo_path(path)
        declared = {unit for prefix, unit in pairs if p.startswith(prefix)}
        compiled = verify_consumers.shell_units_for(p)
        # units.json may remap a single shell. A shared source also enters
        # generated patches outside the directory containing that source.
        units.update(declared or compiled)
        if len(compiled) > 1:
            units.update(compiled)
    return sorted(units)


def _shell_warm_commands(
    files: List[str],
    *,
    repo_root: pathlib.Path,
    backend: Optional[str],
    out_dir: str,
    device: Optional[str],
    advisory: bool,
) -> List[Dict[str, Any]]:
    """`haipro live shell build` + `cut` per touched unit (spec §2.7). Advisory when no backend can build."""
    units = _affected_shells(files, repo_root)
    abs_out = _resolve_out_dir(repo_root, out_dir) / "shell"
    serial = ["--serial", device] if device else []
    cmds: List[Dict[str, Any]] = []
    for unit in units:
        unit_out = abs_out / unit
        build = {
            "track": TRACK_SHELL_WARM,
            "step": f"shell_build_{unit}",
            "channel": TRACK_SHELL_WARM,
            "description": f"Build the {unit} APK ({backend or 'no backend: tree needs a pinned source tree'})",
            "cmd": [
                "scripts/haipro", "live", "shell", "build", "--unit", unit,
                "--backend", backend or "tree", "--out", str(unit_out),
            ],
        }
        cut = {
            "track": TRACK_SHELL_WARM,
            "step": f"shell_cut_{unit}",
            "channel": TRACK_SHELL_WARM,
            "description": f"Warm-cut {unit} (one process; on-device guard rolls back to prev / golden)",
            "cmd": [
                "scripts/haipro", "live", "shell", "cut", "--unit", unit,
                "--apk", str(unit_out / f"{unit}.apk"), "--json", *serial,
            ],
        }
        if advisory:
            build["advisory"] = True
            cut["advisory"] = True
        cmds.extend([build, cut])
    return cmds


def _build_track_commands(
    track: str,
    files: List[str],
    *,
    repo_root: pathlib.Path,
    signing_key: str,
    slot_key: Optional[str],
    out_dir: str,
    prev_build_dir: Optional[str],
    prev_signed_dir: Optional[str],
    build_id: str,
    rollback_index: int,
    device: Optional[str],
    use_adb: bool,
    deleted_files: Optional[set] = None,
) -> List[Dict[str, Any]]:
    """Build concrete CLI commands for a given track, 100% aligned with real downstream script CLIs."""
    abs_out = _resolve_out_dir(repo_root, out_dir)
    expanded_key = os.path.expanduser(signing_key)
    expanded_slot_key = os.path.expanduser(slot_key) if slot_key else None
    adb = _adb_prefix(device)
    deleted = deleted_files or set()

    if track == TRACK_L1_GENUI:
        json_files = [str((repo_root / f).resolve()) for f in files if f.endswith(".json") and f not in deleted]
        cmds: List[Dict[str, Any]] = []
        if json_files:
            cmds.append(
                {
                    "track": track,
                    "step": "validate_genui_ast",
                    "channel": "l1_genui_ast",
                    "description": "Validate L1 GenUI AST JSON schema/template files (never signed as index.android.bundle)",
                    "cmd": [
                        "python3",
                        "-c",
                        "import json, pathlib, sys; [json.loads(pathlib.Path(p).read_text(encoding='utf-8')) for p in sys.argv[1:]]",
                        *json_files,
                    ],
                }
            )
        cmds.append(
            {
                "track": track,
                "step": "stage_genui_ast_advisory",
                "channel": "l1_genui_ast",
                "advisory": True,
                "description": (
                    f"L1 GenUI AST target channel ({GENUI_AST_DIR}, ~10-12ms); "
                    "M2.1 L1 GenUI AST runtime receiver pending merge (not disguised as Hermes index.android.bundle)"
                ),
                "cmd": [
                    *adb,
                    "shell",
                    f"mkdir -p {GENUI_AST_DIR}",
                ],
            }
        )
        return cmds

    if track == TRACK_L2_HBC:
        abs_split_build = abs_out / "l2-split-build"
        abs_signed_dir = abs_out / "l2-hbc"
        build_cmd = [
            "node",
            "scripts/build-split-hbc.cjs",
            "--out",
            str(abs_split_build),
        ]
        sign_cmd = [
            "python3",
            "flavors/haipro/ota/hot-bundle-publish.py",
            "sign-split",
            "--signing-key",
            expanded_key,
            "--vendor",
            str(abs_split_build / "vendor.hbc"),
            "--app",
            str(abs_split_build / "app.hbc"),
            "--build-id",
            build_id,
            "--rollback-index",
            str(rollback_index),
            "--out-dir",
            str(abs_signed_dir),
        ]
        if prev_build_dir:
            abs_prev_build = _resolve_out_dir(repo_root, prev_build_dir)
            build_cmd.extend(["--base", str(abs_prev_build)])
            sign_cmd.extend(["--app-alt", str(abs_split_build / "app.base.hbc")])
        effective_signed_base = prev_signed_dir or prev_build_dir
        if effective_signed_base:
            abs_prev_signed = _resolve_out_dir(repo_root, effective_signed_base)
            sign_cmd.extend(["--base-dir", str(abs_prev_signed)])

        # L2 hot-bundle-signed/1 is NOT accepted by ota-push.py (which only accepts haipro.ota-signed/1).
        # Deliver directly into the M1.1/M1.3 root-only hot_inbox over ADB (never drill-commands fake-exec).
        use_delta = bool(effective_signed_base)
        deliver_dir = abs_signed_dir / "delta" if use_delta else abs_signed_dir
        push_files = (
            [f"{deliver_dir}/."]
            if use_delta
            else [
                str(deliver_dir / "vendor.hbc"),
                str(deliver_dir / "app.hbc"),
                str(deliver_dir / "manifest.json"),
            ]
        )
        return [
            {
                "track": track,
                "step": "build_split_hbc",
                "description": "Build M1.3 two-layer split-hbc (vendor.hbc + app.hbc) using absolute output path",
                "cwd": "system/agent-app",
                "cmd": build_cmd,
            },
            {
                "track": track,
                "step": "sign_split_hbc",
                "description": "Sign haipro.hot-bundle/2 split-hbc with Ed25519 + rollback_index (M1.1/M1.3)",
                "cmd": sign_cmd,
            },
            {
                "track": track,
                "step": "adb_mkdir_hot_inbox",
                "description": f"Prepare root-only hot_inbox ({HOT_INBOX_DIR}) on device",
                "cmd": [*adb, "shell", f"mkdir -p {HOT_INBOX_DIR}"],
            },
            {
                "track": track,
                "step": "adb_push_hot_bundle",
                "description": "Push signed split-hbc layers and manifest.json to hot_inbox",
                "cmd": [*adb, "push", *push_files, f"{HOT_INBOX_DIR}/"],
            },
            {
                "track": track,
                "step": "adb_fixup_hot_inbox_selinux",
                "description": "Fix hot_inbox ownership and SELinux context so TakuAgent stages on next reload",
                "cmd": [
                    *adb,
                    "shell",
                    f"u=$(stat -c %u /data/user/0/{AGENT_PACKAGE}); chown -R $u:$u {HOT_INBOX_DIR}; restorecon -R {HOT_INBOX_DIR}",
                ],
            },
        ]

    if track == TRACK_BG_RCU:
        active_files = [f for f in files if f not in deleted]
        removed_files = [f for f in files if f in deleted]
        abs_active = [str((repo_root / f).resolve()) for f in active_files]
        cmds = []
        if abs_active:
            cmds.append(
                {
                    "track": track,
                    "step": "validate_rcu_bundles",
                    "description": "Validate non-deleted RCU rule bundle JSON files before pushing to broker bundles/",
                    "cmd": [
                        "python3",
                        "-c",
                        "import json, pathlib, sys; [json.loads(pathlib.Path(p).read_text(encoding='utf-8')) for p in sys.argv[1:]]",
                        *abs_active,
                    ],
                }
            )
        cmds.append(
            {
                "track": track,
                "step": "adb_mkdir_rcu_bundles",
                "description": f"Ensure broker RCU rule bundle directory exists ({RCU_BUNDLES_DIR})",
                "cmd": [*adb, "shell", f"mkdir -p {RCU_BUNDLES_DIR}"],
            }
        )
        for rel, abs_path in zip(active_files, abs_active):
            fname = pathlib.PurePosixPath(rel).name
            tmp_remote = f"{RCU_BUNDLES_DIR}/.{fname}.tmp"
            final_remote = f"{RCU_BUNDLES_DIR}/{fname}"
            cmds.append(
                {
                    "track": track,
                    "step": f"push_rcu_bundle_{fname}",
                    "description": f"Stage {fname} to hidden temp file for atomic RCU reload (~0.1s)",
                    "cmd": [*adb, "push", abs_path, tmp_remote],
                }
            )
            cmds.append(
                {
                    "track": track,
                    "step": f"commit_rcu_bundle_{fname}",
                    "description": f"Atomically rename {fname} into {RCU_BUNDLES_DIR} to trigger WatchService RCU swap",
                    "cmd": [*adb, "shell", "mv", tmp_remote, final_remote],
                }
            )
        for rel in removed_files:
            fname = pathlib.PurePosixPath(rel).name
            cmds.append(
                {
                    "track": track,
                    "step": f"remove_rcu_bundle_{fname}",
                    "description": f"Remove deleted rule bundle {fname} from {RCU_BUNDLES_DIR} to trigger WatchService RCU swap",
                    "cmd": [*adb, "shell", "rm", "-f", f"{RCU_BUNDLES_DIR}/{fname}"],
                }
            )
        return cmds

    if track == TRACK_BG_DAEMON:
        hotcut_files = [f for f in files if f.startswith("flavors/haipro/hotcut/")]
        touches_hotcut_worker = any(
            f.startswith(("flavors/haipro/hotcut/worker/", "flavors/haipro/hotcut/cmd/hotcut-echo-worker/"))
            for f in hotcut_files
        )
        touches_hotcut_resident = any(
            not f.startswith(("flavors/haipro/hotcut/worker/", "flavors/haipro/hotcut/cmd/hotcut-echo-worker/"))
            for f in hotcut_files
        )
        touches_connect = any(f.startswith("flavors/haipro/connect/") for f in files)
        touches_broker = any(f.startswith(("system/assistant/broker/", LIVE_KERNEL_SOURCES)) for f in files)
        abs_daemon_dir = abs_out / "daemon-hotcut"
        arm64_env = {"GOOS": "linux", "GOARCH": "arm64", "CGO_ENABLED": "0"}
        cmds = []
        if touches_hotcut_worker:
            abs_slot_b = abs_daemon_dir / "slot-b"
            slot_key_arg = expanded_slot_key or "<HAIPRO_SLOT_SIGNING_KEY_JSON>"
            slot_advisory = expanded_slot_key is None
            cmds.extend(
                [
                    {
                        "track": track,
                        "step": "build_hotcut_worker_arm64",
                        "description": "Cross-compile hotcut worker binary for Android arm64",
                        "cwd": "flavors/haipro/hotcut",
                        "env": arm64_env,
                        "cmd": ["go", "build", "-o", str(abs_slot_b / "worker"), "./cmd/hotcut-echo-worker"],
                    },
                    {
                        "track": track,
                        "step": "sign_hotcut_worker_slot",
                        "description": "Sign standby slot-b worker payload with haipro-supervisor sign (JSON slot key)",
                        "cwd": "flavors/haipro/hotcut",
                        **({"advisory": True} if slot_advisory else {}),
                        "cmd": [
                            "go",
                            "run",
                            "./cmd/haipro-supervisor",
                            "sign",
                            "-key",
                            slot_key_arg,
                            "-slot-dir",
                            str(abs_slot_b),
                            "-build",
                            build_id,
                            "-rollback-index",
                            str(rollback_index),
                            "-payload",
                            "worker",
                        ],
                    },
                    {
                        "track": track,
                        "step": "push_hotcut_worker_slot",
                        "description": "Push signed worker binary and manifest to /data/haipro/slots/b/",
                        **({"advisory": True} if slot_advisory else {}),
                        "cmd": [
                            *adb,
                            "push",
                            str(abs_slot_b / "worker"),
                            str(abs_slot_b / "manifest.json"),
                            str(abs_slot_b / "manifest.sig"),
                            "/data/haipro/slots/b/",
                        ],
                    },
                    {
                        "track": track,
                        "step": "supervisor_deploy_slot",
                        "description": "Trigger zero-drop dual-slot hot cut via haipro-supervisor deploy -slot b (30-50ms)",
                        **({"advisory": True} if slot_advisory else {}),
                        "cmd": [*adb, "shell", "haipro-supervisor", "deploy", "-slot", "b"],
                    },
                ]
            )
        if touches_hotcut_resident:
            cmds.extend(
                [
                    {
                        "track": track,
                        "step": "build_hotcut_resident_arm64",
                        "description": "Cross-compile resident broker-mux & haipro-supervisor for Android arm64",
                        "cwd": "flavors/haipro/hotcut",
                        "env": arm64_env,
                        "cmd": [
                            "go",
                            "build",
                            "-o",
                            str(abs_daemon_dir) + "/",
                            "./cmd/broker-mux",
                            "./cmd/haipro-supervisor",
                        ],
                    },
                    {
                        "track": track,
                        "step": "stage_hotcut_resident_restart",
                        "advisory": True,
                        "description": (
                            "Resident control-plane daemon (broker-mux / haipro-supervisor) cannot self-hot-cut "
                            "via `deploy -slot`; stage arm64 binaries and perform an explicit daemon restart"
                        ),
                        "cmd": [
                            *adb,
                            "push",
                            str(abs_daemon_dir / "broker-mux"),
                            str(abs_daemon_dir / "haipro-supervisor"),
                            "/data/haipro/staging/",
                        ],
                    },
                ]
            )
        if touches_connect:
            cmds.extend(
                [
                    {
                        "track": track,
                        "step": "build_haipro_connect",
                        "description": "Build Go haipro-connect desktop/relay daemon binary",
                        "cwd": "flavors/haipro/connect",
                        "cmd": ["go", "build", "-o", str(abs_daemon_dir / "haipro-connect"), "./cmd/haipro-connect"],
                    },
                    {
                        "track": track,
                        "step": "reload_haipro_connect_mbb",
                        "advisory": True,
                        "description": (
                            "haipro-connect is a desktop/server daemon (not a phone worker slot); "
                            "install the binary and restart or send SIGHUP for MBB tunnel_epoch switch"
                        ),
                        "cmd": ["pkill", "-HUP", "-x", "haipro-connect"],
                    },
                ]
            )
        if touches_broker:
            abs_broker_ota = abs_out / "broker-ota"
            adb_push_flags = ["--adb", *(["--adb-serial", device] if device else [])] if use_adb else []
            cmds.append(
                {
                    "track": track,
                    "step": "build_broker_jar",
                    "description": "Build task-broker.jar",
                    "cmd": ["bash", "system/assistant/build.sh"],
                }
            )
            cmds.append(
                {
                    "track": track,
                    "step": "publish_broker_ota",
                    "description": "Sign task-broker.jar OTA manifest via ota-publish.py",
                    "cmd": [
                        "python3",
                        "flavors/haipro/ota/ota-publish.py",
                        "publish",
                        "--signing-key",
                        expanded_key,
                        "--out-dir",
                        str(abs_broker_ota),
                        "--broker",
                        str((repo_root / "system/assistant/out/task-broker.jar").resolve()),
                    ],
                }
            )
            cmds.append(
                {
                    "track": track,
                    "step": "push_broker_ota",
                    "description": "Push signed broker update via ota-push.py --components broker",
                    "cmd": [
                        "python3",
                        "flavors/haipro/ota/ota-push.py",
                        "--manifest-file",
                        str(abs_broker_ota / "manifest.json"),
                        "--components",
                        "broker",
                        *adb_push_flags,
                    ],
                }
            )
        return cmds

    if track == TRACK_PRIV_APP:
        touches_assistant = any(f.startswith("system/assistant/") for f in files)
        touches_agent = any(
            f.startswith(("system/agent-app/", "app/")) or "agent" in verify_consumers.consumers_for(f)
            for f in files
        )
        components: List[str] = []
        cmds = []
        if use_adb or device:
            # Align 100% with real scripts/push-l3-apk.py: positional component + required --serial + required --backup-dir
            serial = device or "PIXEL9_SERIAL"
            if touches_agent:
                components.append("agent")
                cmds.append(
                    {
                        "track": track,
                        "step": "push_priv_app_agent",
                        "description": "Build and diff-overlay TakuAgent Priv-App APK via scripts/push-l3-apk.py (5-15s)",
                        "cmd": [
                            "python3",
                            "scripts/push-l3-apk.py",
                            "agent-app",
                            "--serial",
                            serial,
                            "--backup-dir",
                            str(abs_out / f"l3-backup-agent-app-{build_id}"),
                        ],
                    }
                )
            if touches_assistant:
                components.append("assistant")
                cmds.append(
                    {
                        "track": track,
                        "step": "push_priv_app_assistant",
                        "description": "Build and diff-overlay AgentOSAssistant Priv-App APK via scripts/push-l3-apk.py (5-15s)",
                        "cmd": [
                            "python3",
                            "scripts/push-l3-apk.py",
                            "assistant",
                            "--serial",
                            serial,
                            "--backup-dir",
                            str(abs_out / f"l3-backup-assistant-{build_id}"),
                        ],
                    }
                )
        else:
            abs_priv_ota = abs_out / "priv-app"
            publish_artifact_flags: List[str] = []
            if touches_agent:
                components.append("agent")
                cmds.append(
                    {
                        "track": track,
                        "step": "build_priv_app_agent_apk",
                        "description": "Build fresh TakuAgent.apk before OTA signing (avoids republishing stale APK)",
                        "cmd": ["bash", "system/agent-app/scripts/build-android.sh"],
                    }
                )
                publish_artifact_flags.extend(
                    ["--agent-apk", str((repo_root / "system/agent-app/out/TakuAgent.apk").resolve())]
                )
            if touches_assistant:
                components.append("assistant")
                cmds.append(
                    {
                        "track": track,
                        "step": "build_priv_app_assistant_apk",
                        "description": "Build fresh AgentOSAssistant.apk before OTA signing",
                        "cmd": ["bash", "system/assistant/build.sh", "--apk-only"],
                    }
                )
                publish_artifact_flags.extend(
                    ["--assistant-apk", str((repo_root / "system/assistant/out/AgentOSAssistant.apk").resolve())]
                )
            cmds.append(
                {
                    "track": track,
                    "step": "ota_publish_priv_app",
                    "description": "Publish signed Priv-App OTA manifest via ota-publish.py",
                    "cmd": [
                        "python3",
                        "flavors/haipro/ota/ota-publish.py",
                        "publish",
                        "--signing-key",
                        expanded_key,
                        "--out-dir",
                        str(abs_priv_ota),
                        *publish_artifact_flags,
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
                        str(abs_priv_ota / "manifest.json"),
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
                "description": "Route high-risk framework/sepolicy/APEX/native changes to Staged APEX / full ROM OTA (reboot required)",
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
    repo_root: pathlib.Path = ROOT,
    base_ref: Optional[str] = None,
    signing_key: str = "~/.haipro-ota/signing.pem",
    slot_key: Optional[str] = None,
    out_dir: str = "out/hot-ship",
    prev_build_dir: Optional[str] = None,
    prev_signed_dir: Optional[str] = None,
    build_id: Optional[str] = None,
    rollback_index: int = 1,
    device: Optional[str] = None,
    use_adb: bool = False,
    shell_backend: Optional[Callable[[pathlib.Path], Optional[str]]] = None,
) -> Dict[str, Any]:
    """Analyze Git changes and produce a safety-merged multi-track hot-ship plan.

    ``shell_backend`` answers which shell build backend can serve the shell warm-cut track (default:
    detect_shell_backend, which asks flavors/haipro/liveos/cli/shell.py); None blocks that track like the ROM one.
    """
    effective_build_id = build_id or f"hot-{int(time.time())}"
    track_files: Dict[str, List[str]] = {}
    non_runtime_files: List[str] = []
    classified_changes: List[Dict[str, Any]] = []
    deleted_files: set = set()

    for ch in changes:
        if ch.status == "D":
            deleted_files.add(ch.path)
        elif ch.status == "R" and ch.old_path:
            deleted_files.add(ch.old_path)
        matched_tracks: List[str] = []
        for p in ch.all_paths():
            for t in classify_path_tracks(p):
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

    # Staging only an APK would leave cached broker data stale. The standalone
    # Suite APKs and CapCut JAR also have no handler in this command. Never send
    # the other half of a mixed change, even if a shell backend is available.
    if TRACK_MANUAL in track_files:
        affected = {
            path: list(verify_consumers.manual_consumers(normalize_repo_path(path)))
            for path in track_files[TRACK_MANUAL]
        }
        owners = sorted({owner for group in affected.values() for owner in group})
        return {
            "schema": "haipro.hot-ship-plan/1", "mode": "ship", "base_ref": base_ref,
            "decision": "block_incomplete_release", "blocked": True,
            "requires_reboot": TRACK_APEX_ROM in raw_tracks, "raw_tracks": raw_tracks,
            "execution_tracks": [], "tracks_detail": [TRACK_METADATA[TRACK_MANUAL]],
            "upgrades": [], "blocked_consumers": affected,
            "warnings": ["BLOCKED: No coordinated deployment for " + ", ".join(owners)
                         + ". No part of this change will be pushed."],
            "estimated_ms": {"min": None, "max": None, "label": "Manual release required"},
            "shell_backend": None, "track_files": track_files, "non_runtime_files": non_runtime_files,
            "changes": classified_changes, "commands": [],
        }

    # The shell warm-cut lane needs a build backend; without one it blocks like the ROM track (exit code 3).
    shell_backend_name: Optional[str] = None
    shell_unavailable = False
    shell_errors: List[str] = []
    if TRACK_SHELL_WARM in track_files:
        shell_backend_name = (shell_backend or detect_shell_backend)(repo_root)
        # Check every required patch before the first broker or APK can ship.
        # A stale generated shell must never silently lose a shared update.
        if shell_backend_name == "tree" and TRACK_APEX_ROM not in track_files:
            units = _affected_shells(track_files[TRACK_SHELL_WARM], repo_root)
            shell_errors = verify_consumers.preflight(repo_root, units)
        shell_unavailable = not shell_backend_name or bool(shell_errors)

    # Safety Gate 1: APEX / ROM / sepolicy / framework / native C++ / build files block blind hot push
    if TRACK_APEX_ROM in track_files or shell_unavailable:
        blocked = True
        requires_reboot = True
        if TRACK_APEX_ROM in track_files:
            apex_paths = track_files[TRACK_APEX_ROM]
            warnings.append(
                "BLOCKED: High-risk low-level/native/build paths touched ("
                + ", ".join(apex_paths[:5])
                + (" ..." if len(apex_paths) > 5 else "")
                + "). Hot push aborted; route to Staged APEX / full ROM OTA with reboot."
            )
        if shell_errors:
            warnings.append("BLOCKED: SHELL_SOURCE_MISMATCH: " + " | ".join(shell_errors))
        elif shell_unavailable:
            shell_paths = track_files[TRACK_SHELL_WARM]
            warnings.append(
                "BLOCKED: SHELL_WARM_CUT_UNAVAILABLE: SystemUI / Launcher3 paths touched ("
                + ", ".join(shell_paths[:5])
                + (" ..." if len(shell_paths) > 5 else "")
                + ") but no shell build backend is available (flavors/haipro/liveos/cli/shell.py ship_backend). "
                "Build the unit APK elsewhere, then run the [advisory] `haipro live shell` commands below; "
                "otherwise route to a full ROM OTA."
            )
        other_tracks = [t for t in raw_tracks if t != TRACK_APEX_ROM]
        for other in other_tracks:
            upgrades.append(
                {
                    "from": other,
                    "to": TRACK_APEX_ROM,
                    "reason": (
                        "Blocked and routed to Staged APEX / ROM because low-level/native/build files changed."
                        if TRACK_APEX_ROM in track_files
                        else "Blocked because the shell sources and generated patches differ." if shell_errors
                        else "Blocked and routed to Staged APEX / ROM because no shell build backend is available."
                    ),
                }
            )
        execution_tracks = [TRACK_APEX_ROM]
        if shell_unavailable:
            # Print what the warm cut would run (advisory: never executed while blocked).
            execution_tracks.append(TRACK_SHELL_WARM)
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
        execution_tracks = [t for t in EXECUTION_ORDER if t in active_tracks]

    commands: List[Dict[str, Any]] = []
    min_ms = 0
    max_ms = 0
    for track in execution_tracks:
        files_for_track = list(track_files.get(track, []))
        if track == TRACK_SHELL_WARM:
            shell_cmds = _shell_warm_commands(
                files_for_track,
                repo_root=repo_root,
                backend=shell_backend_name,
                out_dir=out_dir,
                device=device,
                advisory=blocked,
            )
            commands.extend(shell_cmds)
            if blocked:
                continue  # listed for the operator; not part of the estimate or the execution
        meta = TRACK_METADATA[track]
        lo, hi = meta["estimated_ms"]
        min_ms += lo
        max_ms += hi
        if track == TRACK_SHELL_WARM:
            continue
        if track == TRACK_PRIV_APP and TRACK_L2_HBC in track_files:
            files_for_track.extend(track_files[TRACK_L2_HBC])
        commands.extend(
            _build_track_commands(
                track,
                files_for_track,
                repo_root=repo_root,
                signing_key=signing_key,
                slot_key=slot_key,
                out_dir=out_dir,
                prev_build_dir=prev_build_dir,
                prev_signed_dir=prev_signed_dir,
                build_id=effective_build_id,
                rollback_index=rollback_index,
                device=device,
                use_adb=use_adb,
                deleted_files=deleted_files,
            )
        )
    if not blocked and TRACK_SHELL_WARM in execution_tracks:
        # A late shell build failure must not leave an already-pushed broker,
        # APK or first shell on the new version. Preserve order within each set.
        commands.sort(key=lambda c: not c["step"].startswith("shell_build_"))
    if (
        not blocked
        and TRACK_BG_DAEMON in execution_tracks
        and any(
            f.startswith(("flavors/haipro/hotcut/worker/", "flavors/haipro/hotcut/cmd/hotcut-echo-worker/"))
            for f in track_files.get(TRACK_BG_DAEMON, [])
        )
        and not slot_key
    ):
        warnings.append(
            "MISSING_SLOT_KEY: hotcut worker slot signing requires --slot-key (or HAIPRO_SLOT_SIGNING_KEY) "
            "pointing to a haipro-supervisor keygen JSON key file (separate from --signing-key PEM)."
        )

    if blocked:
        decision = "block_route_to_apex_rom"
        est_label = TRACK_METADATA[TRACK_APEX_ROM]["estimated_label"]
        execution_tracks = [TRACK_APEX_ROM]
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
        "shell_backend": shell_backend_name,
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
    elif plan["blocked"]:
        lines.append("No commands will run for this change.")
    else:
        lines.append("No runtime changes to ship.")
    if plan["commands"]:
        lines.append("Commands:")
        for entry in plan["commands"]:
            tag = " [advisory]" if entry.get("advisory") else ""
            lines.append(f"  $ {_format_cmd(entry)}{tag}")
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


def _load_fusion_tool(repo_root: pathlib.Path, tool: str) -> Any:
    """Imports flavors/haipro/fusion/cli/<tool>.py as package module fusion.cli.<tool> from this repo root."""
    import importlib

    if not LIVE_TOOL_RE.fullmatch(tool):
        raise ImportError(f"invalid fusion tool name: {tool!r}")
    flavor_dir = (repo_root / "flavors" / "haipro").resolve()
    if not (flavor_dir / "fusion" / "cli" / f"{tool}.py").is_file():
        raise ImportError(f"unknown fusion tool: {tool}")
    # Another repo root (tests, a second worktree) may have imported its own fusion package: drop it.
    for name in [n for n in sys.modules if n == "fusion" or n.startswith("fusion.")]:
        origin = getattr(sys.modules[name], "__file__", None) or ""
        if not origin or not pathlib.Path(origin).resolve().is_relative_to(flavor_dir):
            del sys.modules[name]
    if str(flavor_dir) not in sys.path:
        sys.path.insert(0, str(flavor_dir))
    return importlib.import_module(f"fusion.cli.{tool}")


def fusion_tools(repo_root: pathlib.Path) -> List[str]:
    cli = repo_root / FUSION_CLI_DIR
    if not cli.is_dir():
        return []
    return sorted(f.stem for f in cli.glob("*.py") if LIVE_TOOL_RE.fullmatch(f.stem))


def run_fusion(argv: Sequence[str], repo_root: pathlib.Path = ROOT) -> int:
    """`haipro fusion TOOL ARGS...` -> flavors/haipro/fusion/cli/TOOL.py main(ARGS)."""
    tools = fusion_tools(repo_root)
    usage = "usage: haipro fusion TOOL [ARGS...]\ntools: " + (", ".join(tools) if tools else "(none yet)")
    if not argv or argv[0] in ("-h", "--help"):
        print(usage, file=sys.stdout if argv else sys.stderr)
        return 0 if argv else 2
    tool, rest = argv[0], list(argv[1:])
    if tool not in tools:
        print(f"error: unknown fusion tool {tool!r}\n{usage}", file=sys.stderr)
        return 2
    try:
        module = _load_fusion_tool(repo_root, tool)
    except ImportError as exc:
        print(f"error: cannot load fusion tool {tool!r}: {exc}", file=sys.stderr)
        return 2
    entry = getattr(module, "main", None)
    if not callable(entry):
        print(f"error: fusion tool {tool!r} has no main(argv)", file=sys.stderr)
        return 2
    try:
        code = entry(rest)
    except SystemExit as exc:  # argparse inside the tool
        code = exc.code
    if code is None:
        return 0
    return code if isinstance(code, int) else 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="haipro",
        description="HaiPro OS hot-reload smart Git router & dev fast-path CLI (M2.3)",
    )
    sub = parser.add_subparsers(dest="subcommand", required=True)

    ship = sub.add_parser("ship", help="Analyze git diff and route changes to the optimal hot-reload track")
    ship.add_argument("--hot", action="store_true", required=True, help="Required: enable v2.0 multi-track hot-reload router")
    ship.add_argument("--dry-run", action="store_true", help="Print routing plan without executing commands")
    ship.add_argument("--base", dest="base_ref", help="Compare against git ref (e.g. origin/main)")
    ship.add_argument("--json", action="store_true", dest="as_json", help="Emit structured JSON plan")
    ship.add_argument(
        "--signing-key",
        default=os.path.expanduser(os.environ.get("HAIPRO_OTA_SIGNING_KEY", "~/.haipro-ota/signing.pem")),
        help="Ed25519 PEM / HMAC key for OTA & hot-bundle signing",
    )
    ship.add_argument(
        "--slot-key",
        default=os.path.expanduser(os.environ["HAIPRO_SLOT_SIGNING_KEY"])
        if os.environ.get("HAIPRO_SLOT_SIGNING_KEY")
        else None,
        help="haipro-supervisor keygen JSON key file for hotcut worker slot signing (env: HAIPRO_SLOT_SIGNING_KEY)",
    )
    ship.add_argument("--out-dir", default="out/hot-ship")
    ship.add_argument("--prev-build-dir", help="Previous build-split-hbc.cjs output dir (--base for hermesc -base-bytecode)")
    ship.add_argument("--prev-signed-dir", help="Previous hot-bundle-publish.py sign-split output dir (--base-dir for HPD1 patches)")
    ship.add_argument("--build-id")
    ship.add_argument("--rollback-index", type=int, default=1)
    ship.add_argument("--device", help="Target ADB device serial/endpoint")
    ship.add_argument("--adb", action="store_true", help="Deliver via ADB instead of bridge OTA queue")
    ship.add_argument("--no-untracked", action="store_true", help="Ignore untracked files in git status")

    sub.add_parser(
        "live",
        help="Live-OS host tools: haipro live TOOL [ARGS...] runs flavors/haipro/liveos/cli/TOOL.py (see docs/live-os/)",
        add_help=False,
    )

    sub.add_parser(
        "fusion",
        help="Fusion Mode host tools: haipro fusion TOOL [ARGS...] runs flavors/haipro/fusion/cli/TOOL.py (see docs/fusion/)",
        add_help=False,
    )

    dev = sub.add_parser("dev", help="Start M1.2 ultra-fast dev HMR loop with automatic Pixel 9 link discovery")
    dev.add_argument("--hot", action="store_true", required=True, help="Required: enable M1.2 hot dev mode (SWC + 8ms debounce)")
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
    raw = list(sys.argv[1:] if argv is None else argv)
    if raw and raw[0] == "live":
        return run_live(raw[1:], repo_root=repo_root)
    if raw and raw[0] == "fusion":
        return run_fusion(raw[1:], repo_root=repo_root)
    parser = build_parser()
    args = parser.parse_args(raw)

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
            repo_root=repo_root,
            base_ref=args.base_ref,
            signing_key=os.path.expanduser(args.signing_key),
            slot_key=os.path.expanduser(args.slot_key) if args.slot_key else None,
            out_dir=args.out_dir,
            prev_build_dir=args.prev_build_dir,
            prev_signed_dir=args.prev_signed_dir,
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
        if any(w.startswith("MISSING_SLOT_KEY:") for w in plan["warnings"]):
            print(
                "error: hotcut worker slot signing requires --slot-key (or HAIPRO_SLOT_SIGNING_KEY) JSON key",
                file=sys.stderr,
            )
            return 2
        if args.adb and not args.device and TRACK_PRIV_APP in plan["execution_tracks"]:
            print("error: Priv-App ADB overlay via scripts/push-l3-apk.py requires --device SERIAL", file=sys.stderr)
            return 2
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

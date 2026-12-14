#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Audit the source inputs of the shell APKs and their shared Agent/Broker code.

The path-only API also works for deleted files and never opens the checkout. The
separate audit derives the graph from the actual generators and build inputs.
Only the audit imports the router, and it only asks for plans.
"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import runpy
from typing import Iterable
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[4]
REGISTRY = "flavors/haipro/liveos/shell/units.json"
KERNEL = "system/live-kernel/java/"
EXCLUDED = frozenset(("PolicyCli.java", "PolicyReplay.java", "AgentCells.java"))
GLUE = "system/island/src/com/haipro/live/shell/"
HOME = "system/island/src/org/agentos/island/"
SHELLS = {
    "systemui": ("system/island/", "system/lockscreen/", "image/island/", "image/lockscreen/"),
    "launcher": ("image/recents/", "image/launcher/"),
}
SUITE = "flavors/haipro/apps/"
SUITE_APPS = ("daily", "memory", "inkboard", "pulse")
CAPCUT = "tooling/capcut-draft-tool/"
PROTOCOL = "system/assistant/assets/native/protocol.json"
LOCK_OVERLAYS = {
    "framework": "TakuLockscreenFrameworkOverlay",
    "systemui": "TakuLockscreenSystemUIOverlay",
}
LOCK_ROOT = "system/lockscreen/overlay/"
PRODUCT_FONTS = frozenset(
    f"system/assistant/res/font/{font}.ttf"
    for font in ("space_grotesk_regular", "hanken_grotesk_regular", "hanken_grotesk_medium")
)


def manual_consumers(path: str) -> tuple[str, ...]:
    """Standalone artifacts or cached inputs with no complete automatic deployment."""
    if path == PROTOCOL:
        return ("assistant", "broker")
    if path.startswith(CAPCUT + "src/") or path == CAPCUT + "build.sh":
        return ("capcut-draft-tool.jar",)
    if path.startswith(SUITE):
        app, _, rel = path[len(SUITE):].partition("/")
        if app == "build-suite.sh" or app == "shared":
            return tuple(f"suite.{target}" for target in SUITE_APPS)
        if rel.startswith(("res/", "src/", "assets/")) or rel == "AndroidManifest.xml":
            return ("suite." + app,)
    return ()


def image_consumers(path: str) -> tuple[str, ...]:
    """Source roots stay protected on deletion, before reading any generated metadata."""
    if path.startswith(LOCK_ROOT):
        role = path[len(LOCK_ROOT):].split("/")[0]
        return (LOCK_OVERLAYS.get(role, "lockscreen-overlay"),)
    if path.startswith("system/lockscreen/media/"):
        return ("product",)
    if path in PRODUCT_FONTS:
        return ("assistant", "product")
    if path.startswith("tooling/app-kit/menu-app/") or path == "tooling/app-kit/build-native.sh":
        return ("system_ext", "menu-app")
    return ()


def consumers_for(path: str) -> tuple[str, ...]:
    """Consumers in the standalone update builds, excluding ROM-only static linkage."""
    source = PurePosixPath(path)
    if source.is_absolute() or ".." in source.parts:
        return ()
    path = source.as_posix()
    if image_consumers(path) or manual_consumers(path):
        return ()
    if path.startswith(KERNEL):
        if source.suffix != ".java":
            return ("agent",) if source.suffix == ".kt" else ()
        shells = () if source.name in EXCLUDED else tuple(SHELLS)
        return ("agent", "broker", *shells)
    if source.parent.as_posix() + "/" == GLUE and source.suffix == ".java":
        return tuple(SHELLS)
    hosts = ("agent",) if path.startswith(HOME) and source.suffix in (".java", ".kt") else ()
    return hosts + tuple(name for name, prefixes in SHELLS.items() if path.startswith(prefixes))


def shell_units_for(path: str) -> tuple[str, ...]:
    return tuple(name for name in consumers_for(path) if name in SHELLS)


def shell_sources(root: Path, unit: str) -> list[str]:
    """Read the same manifests/owned files the two pinned patch sets consume."""
    root = Path(root).resolve()
    if unit not in SHELLS:
        raise ValueError(f"unknown shell unit {unit!r}")
    registry = json.loads((root / REGISTRY).read_text())
    if (registry["schema"] != "haipro.shell-units/1"
            or tuple(registry["units"][unit]["sources"]) != SHELLS[unit]):
        raise ValueError(f"{REGISTRY}: {unit} source prefixes or patch order differ")
    image = root / "image"
    if unit == "systemui":
        sources = []
        for patch in ("island", "lockscreen"):
            contract = runpy.run_path(str(image / f"apply-{patch}-patches.py"))["load_contract"]()
            sources.extend(item["source"] for item in contract["files"] if "source" in item)
        return sources
    launcher = runpy.run_path(str(image / "apply-launcher-patches.py"))
    nav, _ = launcher["load_contract"](image / "launcher/manifest.json")
    nav_sources = []
    for item in nav["files"]:
        if item["beforeSha256"] is None:
            src = image / "launcher" / Path(item["path"]).name
            if hashlib.sha256(src.read_bytes()).hexdigest() != item["afterSha256"]:
                raise ValueError(f"{src.relative_to(root)} differs from the Launcher3 patch")
            nav_sources.append(src)
    # The Launcher3 apply script verifies pinned output bytes but doesn't track
    # which local files were copied into the recents patch. Use its generator.
    recents = runpy.run_path(str(image / "recents/update-patch.py"))
    owned = recents["owned_files"]()
    manifest = json.loads((image / "recents/manifest.json").read_text())
    apply = runpy.run_path(str(image / "apply-recents-patches.py"))
    patch = recents["PATCH"].read_bytes()
    pins = {entry.attrib.get("path"): entry.attrib.get("revision")
            for entry in ElementTree.parse(image / "manifests/platform.xml").iter("project")}
    if (manifest["schema"] != "taku.recents-patch/1" or manifest["upstreamCommit"] != apply["UPSTREAM"]
            or nav["upstreamCommit"] != apply["UPSTREAM"] or pins.get(apply["REPOSITORY"]) != apply["UPSTREAM"]
            or hashlib.sha256(patch).hexdigest() != manifest["patchSha256"]):
        raise ValueError("Recents patch contract differs")
    entries = {e["path"]: e for e in manifest["files"]}
    touched = {line[6:] for line in patch.decode().splitlines() if line.startswith(("--- a/", "+++ b/"))}
    if len(entries) != len(manifest["files"]) or touched != set(entries):
        raise ValueError("Recents patch target coverage differs")
    for target, src in owned.items():
        if entries.get(target, {}).get("afterSha256") != hashlib.sha256(src.read_bytes()).hexdigest():
            raise ValueError(f"{src.relative_to(root)} differs from image/recents. Run image/recents/update-patch.py")
    # Patch-only hooks such as TakuRecentsProvider.java are not copied sources.
    for target in entries.keys() - owned.keys():
        if (entries[target]["beforeSha256"] is None
                and target.startswith(("quickstep/src/com/haipro/live/", "quickstep/src/com/android/quickstep/util/"))):
            raise ValueError(f"orphaned shared source in recents patch: {target}")
    return [src.relative_to(root).as_posix() for src in (*owned.values(), *nav_sources)]


INPUT_ERRORS = (OSError, ValueError, KeyError, TypeError, SyntaxError, AttributeError, ImportError, SystemExit)


def preflight(repo_root: Path, units: Iterable[str]) -> list[str]:
    """Local, read-only checks before building or deploying any member of a group."""
    root = Path(repo_root).resolve()
    errors = []
    for unit in sorted(set(units)):
        try:
            shell_sources(root, unit)
        except INPUT_ERRORS as exc:
            errors.append(f"{unit}: {exc}")
    return errors


def _build_inputs(root: Path, errors: list[str]) -> dict[str, set[str]]:
    """Trace the literal sourceSets, javac and Soong declarations in this product."""
    kernel = {p.relative_to(root).as_posix() for p in (root / KERNEL).rglob("*.java")}
    if not kernel:
        errors.append("No live-kernel Java sources")
    agent: set[str] = set()
    for module, expected in (("taku-agent", KERNEL), ("taku-home", HOME)):
        gradle = root / "system/agent-app/modules" / module / "android/build.gradle"
        directories = re.findall(r'"\$\{projectDir\}/([^"]+)"', "\n".join(
            line for line in gradle.read_text().splitlines() if line.strip().startswith("java.srcDirs +=")))
        folder = root / expected
        if folder not in [(gradle.parent / d).resolve() for d in directories]:
            errors.append(f"{module}: missing {expected} from Gradle java.srcDirs")
            continue
        agent.update(p.relative_to(root).as_posix() for p in folder.rglob("*")
                     if p.is_file() and p.suffix in (".java", ".kt"))
    standalone = (root / "system/assistant/build.sh").read_text().replace("\\\n", " ")
    broker = set()
    if re.search(r"(?m)^compile_jvm out/broker-classes .*find \.\./live-kernel/java -name '\*\.java'", standalone):
        broker = kernel
    else:
        errors.append("system/assistant/build.sh: standalone broker missing live-kernel")
    bp = re.sub(r"(?m)^\s*//.*$", "", (root / "Android.bp").read_text())
    modules = {m[1]: m[0] for m in re.finditer(
        r'(?ms)^(?:java_library|android_app)\s*\{\s*name:\s*"([^"]+)".*?^\}', bp)}
    soong = set()
    if re.search(r'srcs:\s*\[[^]]*"system/live-kernel/java/\*\*/\*\.java"', modules.get("agentos-task-broker", "")):
        soong = kernel
    else:
        errors.append("Android.bp: agentos-task-broker missing live-kernel")
    linked = re.search(r'static_libs:\s*\[[^]]*"agentos-task-broker"', modules.get("TakuAssistant", ""))
    if not linked:
        errors.append("Android.bp: TakuAssistant static linkage changed")
    return {"agent": agent, "broker": broker, "rom_broker": soong, "rom_assistant": soong if linked else set()}


def _routed_hosts(router: dict, root: Path, path: str) -> set[str]:
    tracks = router["classify_path_tracks"](path)
    hosts = {host for track, host in (("TRACK_PRIV_APP", "agent"), ("TRACK_BG_DAEMON", "broker"))
             if router[track] in tracks}
    if router["TRACK_SHELL_WARM"] in tracks:
        steps = router["_shell_warm_commands"](
            [path], repo_root=root, backend="tree", out_dir="out", device=None, advisory=True)
        for host in SHELLS:
            if all(any(s["step"] == f"shell_{verb}_{host}" for s in steps) for verb in ("build", "cut")):
                hosts.add(host)
    return hosts


def audit(repo_root: Path = ROOT) -> dict:
    """Compare compiled source ownership to the router, separating ROM-only static links."""
    root = Path(repo_root).resolve()
    errors: list[str] = []
    inputs = {}
    try:
        inputs.update(_build_inputs(root, errors))
    except INPUT_ERRORS as exc:
        errors.append(f"Agent/Broker inputs: {exc}")
    for unit in SHELLS:
        try:
            inputs[unit] = set(shell_sources(root, unit))
        except INPUT_ERRORS as exc:
            errors.append(f"{unit}: {exc}")
    consumers = {}
    for host in ("agent", "broker", *SHELLS):
        for path in sorted(inputs.get(host, ())):
            consumers.setdefault(path, []).append(host)
    missing, extra = {}, {}
    try:
        router = runpy.run_path(str(root / "flavors/haipro/ota/haipro_hot.py"))
        for path, hosts in consumers.items():
            planned = _routed_hosts(router, root, path)
            if set(hosts) - planned:
                missing[path] = sorted(set(hosts) - planned)
            if planned - set(hosts):
                extra[path] = sorted(planned - set(hosts))
    except INPUT_ERRORS as exc:
        errors.append(f"router: {exc}")
    return {
        "schema": "haipro.shell-consumers/1", "ok": not (errors or missing or extra),
        "consumers": consumers, "missing_routes": missing, "extra_routes": extra, "errors": errors,
        "build_inputs": {name: sorted(paths) for name, paths in inputs.items()},
    }


if __name__ == "__main__":
    report = audit()
    print(json.dumps(report, indent=2, sort_keys=True))
    raise SystemExit(0 if report["ok"] else 1)

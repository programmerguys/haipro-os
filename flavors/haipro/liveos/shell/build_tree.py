#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The `tree` build backend of the shell warm-cut lane (spec §2.3): build one shell unit's APK in a pinned AOSP /
LineageOS source tree, the way `scripts/pixel9-image.py updater-preview` builds Updater alone.

The source tree lives on a builder, never on this Mac (spec F6). A builder is described by one JSON file, found at
``--builder PATH`` or ``$HAIPRO_SHELL_BUILDER``:

    {"schema": "haipro.shell-builder/1",
     "transport": "docker",                       # a local container engine with the source volume
     "image": "taku-os-builder:…", "volume": "taku-os-src", "platform": "linux/amd64",
     "lunch": "lineage_tokay-bp4a-userdebug", "jobs": 4, "cpus": 4, "memoryGiB": 24}

    {"schema": "haipro.shell-builder/1",
     "transport": "ssh",                          # a cloud / LAN build machine with a checked-out tree
     "host": "builder", "tree": "/srv/lineage", "workdir": "/srv/haipro-shell",
     "lunch": "lineage_tokay-bp4a-userdebug", "jobs": 4}

Steps on the builder: stage the unit's pinned patches and their validation inputs next to the tree, run the unit's
``image/apply-<name>-patches.py`` for every ``image/<name>/`` source (they are idempotent: already-applied files are
accepted by their after-hash), ``lunch``, ``m -j<jobs> <soongModule>`` under ``nice -n 10``, and copy the installed
APK out. Output: ``OUT/<unit>.apk`` and ``OUT/build.json``.

`ship_ready()` answers whether a builder is configured (no network access), which is what `haipro ship --hot` asks
through ``cli/shell.py ship_backend``.
"""

from __future__ import annotations

import hashlib
import json
import os
import pathlib
import re
import shlex
import shutil
import subprocess
import time
import uuid
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence

from . import verify_consumers

SCHEMA = "haipro.shell-builder/1"
BUILD_SCHEMA = "haipro.shell-build/1"
BUILDER_ENV = "HAIPRO_SHELL_BUILDER"
TRANSPORTS = ("docker", "ssh")
_LUNCH = re.compile(r"[a-z0-9_]+-[a-z0-9_.]+-(user|userdebug|eng)")
_HOST = re.compile(r"[A-Za-z0-9._@:-]+")
_ABS = re.compile(r"/[A-Za-z0-9._/@+-]+")
_IMAGE_SOURCE = re.compile(r"image/([a-z0-9-]+)/")
_MODULE = re.compile(r"[A-Za-z0-9_]+")

Runner = Callable[..., subprocess.CompletedProcess]


class BuildError(RuntimeError):
    """``code``: BUILDER_UNCONFIGURED, BUILDER_INVALID, BUILD_FAILED, BUILD_OUTPUT_MISSING."""

    def __init__(self, code: str, detail: str = "") -> None:
        super().__init__(f"{code}: {detail}" if detail else code)
        self.code = code
        self.detail = detail


def builder_path(explicit: Optional[str] = None, env: Optional[Mapping[str, str]] = None) -> Optional[pathlib.Path]:
    environment = os.environ if env is None else env
    raw = explicit or environment.get(BUILDER_ENV) or ""
    return pathlib.Path(raw).expanduser() if raw else None


def load_builder(explicit: Optional[str] = None, env: Optional[Mapping[str, str]] = None) -> Dict[str, Any]:
    """The builder config, validated. Raises BuildError(BUILDER_UNCONFIGURED | BUILDER_INVALID)."""
    path = builder_path(explicit, env)
    if path is None:
        raise BuildError("BUILDER_UNCONFIGURED", f"pass --builder or set ${BUILDER_ENV}")
    try:
        cfg = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise BuildError("BUILDER_INVALID", f"{path}: {exc}") from exc
    return validate_builder(cfg)


def validate_builder(cfg: Any) -> Dict[str, Any]:
    def bad(why: str) -> BuildError:
        return BuildError("BUILDER_INVALID", why)

    if not isinstance(cfg, dict) or cfg.get("schema") != SCHEMA:
        raise bad(f"schema must be {SCHEMA}")
    transport = cfg.get("transport")
    if transport not in TRANSPORTS:
        raise bad(f"transport must be one of {TRANSPORTS}")
    if not isinstance(cfg.get("lunch"), str) or not _LUNCH.fullmatch(cfg["lunch"]):
        raise bad("lunch must look like <product>-<release>-<variant>")
    jobs = cfg.get("jobs", 4)
    if type(jobs) is not int or not 1 <= jobs <= 64:
        raise bad("jobs must be an integer 1..64")
    out = dict(cfg, jobs=jobs)
    if transport == "docker":
        for key in ("image", "volume"):
            if not isinstance(cfg.get(key), str) or not cfg[key] or any(c.isspace() for c in cfg[key]):
                raise bad(f"docker builder needs {key}")
        out.setdefault("platform", "linux/amd64")
    else:
        if not isinstance(cfg.get("host"), str) or not _HOST.fullmatch(cfg["host"]) or cfg["host"].startswith("-"):
            raise bad("ssh builder needs host")
        for key in ("tree", "workdir"):
            if not isinstance(cfg.get(key), str) or not _ABS.fullmatch(cfg[key]) or "/../" in cfg[key] + "/":
                raise bad(f"ssh builder needs an absolute {key}")
    return out


def ship_ready(env: Optional[Mapping[str, str]] = None) -> bool:
    try:
        load_builder(None, env)
    except BuildError:
        return False
    return True


def patch_scripts(repo_root: pathlib.Path, unit: Mapping[str, Any]) -> List[str]:
    """``image/apply-<name>-patches.py`` for every ``image/<name>/`` source that has one (repo-relative)."""
    out: List[str] = []
    for src in unit.get("sources", []):
        m = _IMAGE_SOURCE.fullmatch(src)
        if m:
            rel = f"image/apply-{m.group(1)}-patches.py"
            if (repo_root / rel).is_file() and rel not in out:
                out.append(rel)
    return out


def build_script(unit_name: str, unit: Mapping[str, Any], cfg: Mapping[str, Any], scripts: Sequence[str], *,
                 src: str, taku: str, results: str) -> str:
    """The bash the builder runs inside the tree: patch, lunch, m one module, copy the installed APK out."""
    module = unit["soongModule"]
    if not _MODULE.fullmatch(module):
        raise BuildError("BUILDER_INVALID", f"soongModule {module!r}")
    q = shlex.quote
    lines = [
        "set -eo pipefail",
        f"cd {q(src)}",
        *[f"python3 {q(taku + '/' + s)} --source-root {q(src)} --results-dir {q(results)}" for s in scripts],
        "set +u",
        "source build/envsetup.sh",
        f"lunch {q(cfg['lunch'])}",
        f"nice -n 10 m -j{int(cfg['jobs'])} {q(module)}",
        # system_ext/priv-app/SystemUI/SystemUI.apk, system_ext/priv-app/Launcher3QuickStep/…, product/app/…
        f"apk=$(find out/target/product -path '*app/{module}/{module}.apk' | head -n 1)",
        "[ -n \"$apk\" ] || { echo 'BUILD_OUTPUT_MISSING' >&2; exit 4; }",
        f"cp \"$apk\" {q(results + '/' + unit_name + '.apk')}",
        f"echo \"$apk\" > {q(results + '/installed-path.txt')}",
    ]
    return "\n".join(lines) + "\n"


def _sha(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _git_head(repo_root: pathlib.Path, runner: Runner) -> Optional[str]:
    proc = runner(["git", "-C", str(repo_root), "rev-parse", "HEAD"], capture_output=True, text=True, check=False)
    return proc.stdout.strip() if proc.returncode == 0 else None


def plan(repo_root: pathlib.Path, unit_name: str, unit: Mapping[str, Any], cfg: Mapping[str, Any],
         out_dir: pathlib.Path) -> List[List[str]]:
    """The host commands, in order (what --dry-run prints)."""
    try:
        sources = verify_consumers.shell_sources(repo_root, unit_name)
        if tuple(unit["sources"]) != verify_consumers.SHELLS[unit_name]:
            raise ValueError("unexpected shell source paths or patch order")
    except verify_consumers.INPUT_ERRORS as exc:
        raise BuildError("SHELL_INPUT_MISMATCH", str(exc)) from exc
    scripts = patch_scripts(repo_root, unit)
    out_dir = out_dir.resolve()
    if cfg["transport"] == "docker":
        script = build_script(unit_name, unit, cfg, scripts, src="/src", taku="/taku", results="/results")
        cmd = ["docker", "run", "--rm", "--platform", cfg["platform"], "--network=none",
               f"--cpus={cfg.get('cpus', cfg['jobs'])}"]
        if cfg.get("memoryGiB"):
            cmd.append(f"--memory={int(cfg['memoryGiB'])}g")
        cmd += ["--mount", f"type=volume,source={cfg['volume']},target=/src",
                "--mount", f"type=bind,source={repo_root.resolve()},target=/taku,readonly",
                "--mount", f"type=bind,source={out_dir},target=/results",
                cfg["image"], "bash", "-c", script]
        return [["nice", "-n", "10", *cmd]]
    host, tree, work = cfg["host"], cfg["tree"], cfg["workdir"]
    results = f"{work}/results/{unit_name}"
    # Keep validation independent of leftovers in another build. No rsync
    # deletion across the shared workdir or the pinned source checkout.
    staging = f"{work}/taku/{unit_name}-{uuid.uuid4().hex}"
    script = build_script(unit_name, unit, cfg, scripts, src=tree, taku=staging, results=results)
    sync_paths = set(scripts)
    sync_paths.update(src for src in unit["sources"] if _IMAGE_SOURCE.fullmatch(src))
    if unit_name == "systemui":
        # Both SystemUI apply scripts hash their local inputs. Launcher3
        # installs self-contained patches verified against source in preflight.
        sync_paths.add("image/manifests/platform.xml")
        sync_paths.update(sources)
    rsync = ["rsync", "-a", "--relative", *[f"./{p}" for p in sorted(sync_paths)], f"{host}:{staging}/"]
    remote = (f"mkdir -p {shlex.quote(results)} && bash -c {shlex.quote(script)}"
              f" && rm -rf -- {shlex.quote(staging)}")
    return [
        ["ssh", host, f"mkdir -p {shlex.quote(work + '/taku')} && mkdir {shlex.quote(staging)}"],
        rsync,
        ["ssh", host, remote],
        ["scp", f"{host}:{results}/{unit_name}.apk", str(out_dir / f"{unit_name}.apk")],
        ["scp", f"{host}:{results}/installed-path.txt", str(out_dir / "installed-path.txt")],
    ]


def build(repo_root: pathlib.Path, unit_name: str, unit: Mapping[str, Any], out_dir: pathlib.Path, *,
          builder: Optional[str] = None, env: Optional[Mapping[str, str]] = None, runner: Runner = subprocess.run,
          dry_run: bool = False, log: Optional[pathlib.Path] = None) -> Dict[str, Any]:
    """Builds ``OUT/<unit>.apk`` + ``OUT/build.json``. ``dry_run`` returns the plan without running anything."""
    cfg = load_builder(builder, env)
    out_dir.mkdir(parents=True, exist_ok=True)
    steps = plan(repo_root, unit_name, unit, cfg, out_dir)
    if dry_run:
        return {"schema": BUILD_SCHEMA, "unit": unit_name, "backend": "tree", "dryRun": True,
                "transport": cfg["transport"], "commands": steps}
    log_path = log or out_dir / "build.log"
    started = time.monotonic()
    with log_path.open("w", encoding="utf-8") as fh:
        for step in steps:
            fh.write("$ " + " ".join(shlex.quote(s) for s in step[:12]) + (" …" if len(step) > 12 else "") + "\n")
            fh.flush()
            cwd = str(repo_root) if step and step[0] == "rsync" else None
            proc = runner(step, stdout=fh, stderr=subprocess.STDOUT, text=True, check=False, cwd=cwd)
            if proc.returncode != 0:
                raise BuildError("BUILD_FAILED", f"{step[0]} exited {proc.returncode}; log: {log_path}")
    apk = out_dir / f"{unit_name}.apk"
    if not apk.is_file():
        raise BuildError("BUILD_OUTPUT_MISSING", str(apk))
    installed = out_dir / "installed-path.txt"
    record = {
        "schema": BUILD_SCHEMA,
        "unit": unit_name,
        "backend": "tree",
        "transport": cfg["transport"],
        "module": unit["soongModule"],
        "lunch": cfg["lunch"],
        "jobs": cfg["jobs"],
        "apk": str(apk),
        "sha256": _sha(apk),
        "size": apk.stat().st_size,
        "installedPath": installed.read_text().strip() if installed.is_file() else None,
        "sourceCommit": _git_head(repo_root, runner),
        "durationMs": int((time.monotonic() - started) * 1000),
        "log": str(log_path),
    }
    (out_dir / "build.json").write_text(json.dumps(record, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return record


def copy_prebuilt(unit_name: str, apk: pathlib.Path, out_dir: pathlib.Path) -> Dict[str, Any]:
    """The `prebuilt` backend: any APK, from anywhere, becomes ``OUT/<unit>.apk`` + ``OUT/build.json``."""
    if not apk.is_file():
        raise BuildError("BUILD_OUTPUT_MISSING", str(apk))
    out_dir.mkdir(parents=True, exist_ok=True)
    target = out_dir / f"{unit_name}.apk"
    if apk.resolve() != target.resolve():
        tmp = target.with_suffix(".apk.part")
        shutil.copyfile(apk, tmp)
        os.replace(tmp, target)
    record = {"schema": BUILD_SCHEMA, "unit": unit_name, "backend": "prebuilt", "source": str(apk),
              "apk": str(target), "sha256": _sha(target), "size": target.stat().st_size, "durationMs": 0}
    (out_dir / "build.json").write_text(json.dumps(record, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return record

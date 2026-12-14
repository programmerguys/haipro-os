# SPDX-License-Identifier: Apache-2.0
"""Trace the source tree's ARM64 product, init and hotcut worker consumers.

Read only. This follows literal declarations used in this repository, not arbitrary
Soong/Make/shell expressions. A candidate chain still needs a bootable initial
slot, trust, real client traffic and a cutover drill. Static evidence never
certifies those checks. No build file or inspected Python is executed.
"""
from __future__ import annotations

import argparse
import ast
import json
from pathlib import Path
import re

HOTCUT = "flavors/haipro/hotcut"
SHIP = "flavors/haipro/ota/haipro_hot.py"
BROKER = "system/assistant/broker/org/agentos/lab"
MUX = "broker-mux"
SUPERVISOR = "haipro-supervisor"


def _source(root, name):
    path = (root / name).resolve()
    if root not in path.parents or not path.is_file():
        return ""
    return path.read_text(encoding="utf-8", errors="replace")


def _ref(path, source, match):
    return f"{path}:{source.count(chr(10), 0, match.start()) + 1}"


def _code(source):
    """Discard Go/Blueprint comments but keep quoted paths and line numbers."""
    return re.sub(r'"(?:\\.|[^"\\])*"|//[^\n]*|/\*.*?\*/',
                  lambda m: m[0] if m[0].startswith('"') else "\n" * m[0].count("\n"),
                  source, flags=re.S)


def _image(root, evidence):
    # Only modules on the product path count. An unreferenced init_rc is inert.
    selected = {}
    for mk in ("image/taku.mk", "image/taku-core.mk"):
        src = re.sub(r"#[^\n]*", "", _source(root, mk))
        for m in re.finditer(r"(?m)^\s*(PRODUCT_PACKAGES|_taku_core_packages)\s*[:+]?="
                             r"((?:[^\n\\]|\\\n)*)", src):
            if m[1] != "PRODUCT_PACKAGES" and not re.search(
                    r"(?m)^PRODUCT_PACKAGES\s*[:+]?=\s*\$\(_taku_core_packages\)", src):
                continue
            for item in re.finditer(r"[\w.-]+", m[2]):
                line = src.count("\n", 0, m.start(2) + item.start()) + 1
                selected[item[0]] = f"{mk}:{line}"

    installed, init_files = {}, set()
    for bp in ("Android.bp", f"{HOTCUT}/Android.bp", "image/runtime/Android.bp"):
        src = _code(_source(root, bp))
        for module in re.finditer(r"(?m)^\w+\s*\{((?:[^{}]|\{[^{}]*\})*)\}", src):
            name = re.search(r'\bname:\s*"([^"]+)"', module[1])
            if not name or name[1] not in selected:
                continue
            filename = re.search(r'\b(?:filename|stem):\s*"([^"]+)"', module[1])
            binary = filename[1] if filename else name[1]
            init = re.search(r"\binit_rc:\s*\[([^]]*)]", module[1])
            if init:
                for rc in re.findall(r'"([^"]+)"', init[1]):
                    init_files.add(str(Path(bp).parent / rc))
            if init or binary in (MUX, SUPERVISOR, "agentos-task-broker"):
                evidence.extend([selected[name[1]], _ref(bp, src, module)])
            script = re.search(r'\bsrc:\s*"([^"]+)"', module[1])
            installed[binary] = str(Path(bp).parent / script[1]) if script else ""

    services, starts = [], {}
    for path in sorted(init_files):
        src = re.sub(r"#[^\n]*", "", _source(root, path))
        for m in re.finditer(r"(?m)^[ \t]+start\s+(\S+)", src):
            starts[m[1]] = _ref(path, src, m)
        for m in re.finditer(r"(?m)^service[ \t]+(\S+)[ \t]+([^\n]+)((?:\n[ \t]+[^\n]*)*)", src):
            argv = m[2].split()
            binary = Path(argv[0]).name
            if binary not in (MUX, SUPERVISOR) and m[1] != "taku_broker":
                continue
            ref = _ref(path, src, m)
            evidence.append(ref)
            services.append(dict(name=m[1], binary=binary, argv=argv, source=ref,
                                 disabled=bool(re.search(r"(?m)^\s*disabled\s*$", m[3]))))
    for svc in services:
        start = starts.get(svc["name"])
        svc["started"] = bool(start or not svc["disabled"])
        if start:
            evidence.append(start)
    return installed, services


def _arg(node):
    """Canonicalize str(slot / "name") as SLOT/name without evaluating it."""
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id == "str" and len(node.args) == 1:
        return _arg(node.args[0])
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Div):
        return _arg(node.left) + "/" + _arg(node.right)
    return ast.unparse(node)


def _commands(root, evidence):
    """Read literal argv from the ship planner, ignoring comments, tests and help text."""
    try:
        tree = ast.parse(_source(root, SHIP))
    except SyntaxError:
        return {}
    commands = {}
    for node in ast.walk(tree):
        if not isinstance(node, ast.Dict):
            continue
        fields = {k.value: v for k, v in zip(node.keys, node.values) if isinstance(k, ast.Constant)}
        step = getattr(fields.get("step"), "value", "")
        if step not in ("build_hotcut_worker_arm64", "sign_hotcut_worker_slot",
                        "push_hotcut_worker_slot", "supervisor_deploy_slot"):
            continue
        cmd = fields.get("cmd")
        if not isinstance(cmd, ast.List):
            continue
        # An ambiguous or relocated build cannot establish the worker's origin.
        if step in commands or (step.startswith(("build_", "sign_")) and
                                getattr(fields.get("cwd"), "value", "") != HOTCUT):
            return {}
        commands[step] = [_arg(a) for a in cmd.elts]
        evidence.append(f"{SHIP}:{cmd.lineno}")
    return commands


def _flag(args, flag, default=""):
    for i, arg in enumerate(args):
        if arg == flag:
            return args[i + 1] if i + 1 < len(args) else ""
        if arg.startswith(flag + "="):
            return arg.split("=", 1)[1]
    return default


def _workers(root, slots, evidence):
    cmds = _commands(root, evidence)
    build = cmds.get("build_hotcut_worker_arm64", [])
    sign = cmds.get("sign_hotcut_worker_slot", [])
    push = cmds.get("push_hotcut_worker_slot", [])
    deploy = cmds.get("supervisor_deploy_slot", [])
    if build[:2] != ["go", "build"]:
        return []
    target = build[-1]
    kind = "unknown"
    if re.fullmatch(r"\./cmd/[\w-]+", target):
        path = f"{HOTCUT}/{target[2:]}/main.go"
        src = _code(_source(root, path))
        echo = re.search(r'"/?[^"]*/internal/echo"', src)
        sdk = re.search(r'"/?[^"]*/hotcut/worker"', src)
        if echo and re.search(r"\becho\.Start\(", src):
            kind = "echo"
        elif sdk and re.search(r"\bworker\.(?:Run|Start)\(", src) and re.search(r"\bOnData\s*:", src):
            kind = "sdk_candidate"
        if echo or sdk:
            evidence.append(_ref(path, src, echo or sdk))
    slot = _flag(deploy, "-slot")
    payload = _flag(sign, "-payload")
    output = _flag(build, "-o")
    # Compare the planner's actual expressions, not its step descriptions.
    slot_dir = _flag(sign, "-slot-dir")
    staged = (slot in ("a", "b") and payload and slot_dir and
              sign[:4] == ["go", "run", "./cmd/haipro-supervisor", "sign"] and
              output == f"{slot_dir}/{payload}" and
              "push" in push and output in push and push[-1].rstrip("/") == f"{slots}/{slot}" and
              [SUPERVISOR, "deploy"] == deploy[2:4] and
              all(f"{slot_dir}/{f}" in push for f in ("manifest.json", "manifest.sig")))
    return [dict(target=target, kind=kind, slot=slot, planned_slot_match=bool(staged))]


def _transport(root, evidence):
    """Follow the resident programs through the authenticated slot launch to the worker SDK."""
    missing = []
    for path, edges in (
        ("cmd/broker-mux/main.go", ("m.ServeControl(", "m.Handler()")),
        ("cmd/haipro-supervisor/main.go", ("mux.DialAdmin(", "sup.Boot()", "sup.ServeAdmin(")),
        ("supervisor/supervisor.go", ("Verify(filepath.Join(s.cfg.SlotsDir, slot)", "exec.Command(payload,",
                                      "worker.EnvControl+", "worker.EnvNotifyFD+")),
        ("worker/worker.go", ("os.Getenv(EnvControl)", "os.Getenv(EnvNotifyFD)", "wire.DialControl(")),
    ):
        path = f"{HOTCUT}/{path}"
        src = _code(_source(root, path))
        for edge in edges:
            m = re.search(re.escape(edge), src)
            if m:
                evidence.append(_ref(path, src, m))
            else:
                missing.append(f"{path}: {edge}")
    return missing


def inspect_daemon_consumers(repo_root: Path | str) -> dict:
    """Report source wiring separately from acceptance on a device."""
    root = Path(repo_root).resolve()
    evidence, blockers = [], []
    installed, services = _image(root, evidence)
    packaged = sorted({MUX, SUPERVISOR}.intersection(installed))
    direct = False
    active = {}
    for svc in services:
        binary, argv = svc["binary"], svc["argv"]
        if not svc["started"]:
            continue
        if binary in packaged and (binary != SUPERVISOR or argv[1:2] == ["run"]):
            active[binary] = argv
        if svc["name"] == "taku_broker":
            path = installed.get(binary, "")
            script = _source(root, path)
            launch = re.search(r"(?m)^[ \t]*exec [^\n#]*\borg\.agentos\.lab\.TaskBroker\b", script)
            if launch and "broker" in argv:
                evidence.append(_ref(path, script, launch))
            direct |= "org.agentos.lab.TaskBroker" in argv or bool(launch and "broker" in argv)

    for path, pattern in (
        (f"{BROKER}/TaskBroker.java", r"NativeBridge\.start\("),
        (f"{BROKER}/NativeBridge.java", r'LocalServerSocket\(SOCKET\)'),
        ("system/assistant/src/org/agentos/assistant/NativeClient.kt", r'"taku-agent-native"'),
    ):
        src = _code(_source(root, path))
        m = re.search(pattern, src)
        if m:
            evidence.append(_ref(path, src, m))

    sup = active.get(SUPERVISOR, [])
    slots = _flag(sup, "-slots", "/data/haipro/slots")
    missing = _transport(root, evidence)
    if missing:
        blockers.append("WORKER_TRANSPORT_UNPROVEN")
    workers = _workers(root, slots, evidence)
    if direct:
        blockers.append("BROKER_DIRECT_INIT")
    for binary in (MUX, SUPERVISOR):
        if binary not in active:
            blockers.append(binary.upper().replace("-", "_") +
                            ("_NOT_STARTED" if binary in packaged else "_NOT_PACKAGED"))
    default = "/data/haipro/run/broker-mux.sock"
    if len(active) == 2 and _flag(active[MUX], "-control", default) != _flag(sup, "-mux-control", default):
        blockers.append("MUX_CONTROL_MISMATCH")
    if not workers:
        blockers.append("WORKER_TARGET_UNRESOLVED")
    elif workers[0]["kind"] == "echo":
        blockers.append("REFERENCE_ECHO_WORKER")
    elif workers[0]["kind"] == "unknown":
        blockers.append("WORKER_IMPLEMENTATION_UNKNOWN")
    if workers and not workers[0]["planned_slot_match"]:
        blockers.append("WORKER_SLOT_UNPROVEN")

    if not packaged:
        status = "unwired" if direct else "unknown"
    elif len(active) != 2:
        status = "packaged_only"
    elif workers and workers[0]["kind"] == "echo":
        status = "echo_only"
    else:
        status = "unknown" if blockers else "wired_unverified"
    blockers.append("DEVICE_CUTOVER_UNVERIFIED")
    return dict(schema="haipro.daemon-consumers/1", status=status, hot=False, packaged=packaged,
                direct_broker=direct, services=services, workers=workers, missing_transport=missing,
                evidence=list(dict.fromkeys(evidence)), blockers=blockers)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[3])
    print(json.dumps(inspect_daemon_consumers(parser.parse_args().repo_root), indent=2))

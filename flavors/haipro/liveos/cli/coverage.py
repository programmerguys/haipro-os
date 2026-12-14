# SPDX-License-Identifier: Apache-2.0
"""Read-only W1 inventory. Static routing and packaging never certify a live cutover."""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys

from ..shell import verify_consumers
from ..verify_daemon import inspect_daemon_consumers
from ..verify_image import inspect_image

ROOT = Path(__file__).resolve().parents[4]
sys.path.insert(0, str(ROOT / "flavors/haipro/ota"))
try:
    import haipro_hot as router
finally:
    sys.path.pop(0)

CONTRACT = "docs/HOT_RELOAD_EXECUTION_CONTRACT.md"
BRIDGE = "system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/"
BROKER = "system/assistant/broker/org/agentos/lab/"
ASSISTANT = "system/assistant/src/org/agentos/assistant/"
ISLAND = "system/island/src/com/android/systemui/taku/island/"
CODE = BRIDGE + "systemcode/"
REGISTRY = CODE + "SystemPrograms.kt"
GUARD = "flavors/haipro/liveos/shell/"
HOME = "system/agent-app/modules/taku-home/android/src/main/"
PROVIDER = HOME + "java/org/agentos/agent/home/SystemCodeProvider.kt"
IMPACTS = {
    "data": "数据刷新", "configuration": "规则或参数更新", "hot_code": "独立程序换码候选",
    "shared_bundle": "共享宿主整包重载", "process": "进程切换或重启",
    "install": "安装或重装", "reboot": "重启或镜像发布", "unknown": "未识别",
}
TRACK_IMPACT = {
    router.TRACK_L1_GENUI: "configuration", router.TRACK_BG_RCU: "configuration",
    router.TRACK_L2_HBC: "shared_bundle", router.TRACK_BG_DAEMON: "process",
    router.TRACK_SHELL_WARM: "process", router.TRACK_PRIV_APP: "install",
    router.TRACK_APEX_ROM: "reboot", router.TRACK_NON_RUNTIME: "unknown",
    router.TRACK_MANUAL: "install",
}
# A runtime input and the code that accepts it have different update boundaries.
# Validate line anchors on the actual checkout and report their source locations.
INPUTS = (
    ("livedata/set", "data", BROKER + "LiveDataActions.java", 'case "livedata/set"'),
    ("policy/put", "configuration", BROKER + "LivePolicyActions.java", 'case "policy/put"'),
    ("region/apply", "hot_code", BRIDGE + "regions/RegionRuntime.kt", 'setOf("apply", "patch"'),
    ("ReactHost", "shared_bundle", BRIDGE + "hotbundle/HotBundleRuntime.kt", "host.reload(reason)"),
    ("SystemUI / Launcher", "process", GUARD + "guard.sh", "restart_unit()"),
    ("APK", "install", "scripts/push-l3-apk.py", 'run(*adb, "install"'),
    ("init", "reboot", "image/runtime/taku-runtime.rc", "on post-fs-data"),
)
# Scope is a superset of possible shipped sources. No hidden scratch worktrees,
# build outputs or ignored dependencies. New unrecognised products stay visible.
SKIP = (".tmp-verify", ".worktrees", "out", "output", ".github", "site", "screenshots",
        "evidence", "docs", "tests", "examples", "LICENSES")
TEST_DIRS = {"tests", "__tests__", "fixtures", "androidTest", "test"}


def _read(root, path):
    source = root / path
    if not source.is_file() or source.is_symlink() or not source.resolve().is_relative_to(root):
        return ""
    try:
        return source.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError):
        return ""


def _program_input(root, errors, name, binding, checks, *, linked=False, registered=True):
    # Keep missing programs visible. Source checks establish a candidate, never a device result.
    evidence, missing = [], set()
    for path, anchor in checks:
        lines = _read(root, path).splitlines()
        line = next((n for n, item in enumerate(lines, 1)
                     if anchor in item and not item.lstrip().startswith(("//", "/*", "*", "#"))), None)
        if line is None:
            missing.add(path)
        else:
            evidence.append(f"{path}:{line}")
    if not registered:
        missing.add(REGISTRY)
    errors.extend(f"SYSTEM_CODE_INPUT_MISSING {name} {path}" for path in sorted(missing))
    return dict(name=name, impact="unknown" if missing else "hot_code",
                evidence=binding, evidence_chain=list(dict.fromkeys(evidence)),
                linked_candidate=linked and not missing, verified_on_device=False)


# Each runtime input has a narrower boundary than its host APK or the broker process.
# The service wildcard identifies the input protocol, never the number of installed services.
PROVIDER_CHECKS = (
    (HOME + "AndroidManifest.xml", 'android:authorities="org.agentos.agent.systemcode"'),
    (PROVIDER, "SystemPrograms.call("),
    (PROVIDER, "TakuCallerAccess.isAllowed("),
)
SIGNED_CHECKS = (
    (CODE + "SystemProgram.kt", "slots.stageChecked(raw)"),
    (CODE + "SystemProgram.kt", "slot.commit()"),
    (BRIDGE + "regions/RegionSlots.kt", "val signature = Signature.getInstance(ALGORITHM)"),
    (BRIDGE + "regions/RegionSlots.kt", "manager.stageChecked(envelope.toByteArray()"),
    (BRIDGE + "regions/RegionSlots.kt", "verifier.verifyEnvelope("),
)


def _live_inputs(root, errors):
    binding, services, batch = (CODE + name for name in ("LiveBinding.kt", "LiveServices.kt", "LiveBatch.kt"))
    common = PROVIDER_CHECKS + SIGNED_CHECKS + (
        (REGISTRY, 'LiveBinding.handles(args.optString("target"))'),
        (REGISTRY, "runtime(context).call(method, args, publisher)"),
        (services, "SystemProgram(LiveBinding(id), checkedDirectory(id), evaluator::evaluate"),
        (services, "RegionPublisher.permitted(app, it)"),
        (services, "RegionEvaluator(app)"),
        (BRIDGE + "regions/RegionEvaluator.kt", "context.bindIsolatedService("),
        (CODE + "SystemProgram.kt", "run(lease.slot.program, frame)"),
        (CODE + "SystemProgram.kt", "slots.predecessor("),
    )
    service = common + (
        (REGISTRY, '"services", "state", "invoke" -> runtime(context).call('),
        (binding, 'private val SERVICE = Regex("service[.]'),
        (binding, 'output.opt("state") is JSONObject'),
        (services, "RegionSlots(slots).recoveredProgram()"),
        (services, 'if (method == "invoke") return invoke('),
        (services, "val snapshot = directory()"),
        (services, "check(unavailable.isEmpty())"),
        (services, "LiveBatch(snapshot, ::state,"),
        (services, "programs.getValue(key).invoke(facts)"),
        (services, 'rawQuery("SELECT body FROM facts WHERE service=?'),
        (services, "commit(it, checkLive)"),
        (services, "db.beginTransaction()"),
        (services, 'INSERT OR REPLACE INTO facts(service,body)'),
        (services, "db.setTransactionSuccessful()"),
        (services, "db.endTransaction()"),
        (batch, 'deliver(target, "command", name, data, 0)'),
        (batch, "pending[target] ?: read(target)"),
        (batch, 'pending[target] = output.getJSONObject("state")'),
        (batch, "commit(pending)"),
    )
    route = service + (
        (binding, 'const val ROUTER = "runtime.dispatch"'),
        (binding, 'accepted.containsAll(names(output, "targets", true))'),
        (services, "programs[LiveBinding.ROUTER]"),
        (services, "router?.let { it::invoke }"),
        (batch, "dispatch?.invoke(request)"),
        (batch, 'LiveBinding.names(it.getJSONObject("output"), "targets", true)'),
        (batch, "eligible.containsAll(chosen)"),
        (batch, 'for (next in chosen) deliver(next, "event"'),
    )
    context = common + (
        (binding, 'const val CONTEXT = "agy.context"'),
        (binding, 'style(output.opt("style"))'),
        (PROVIDER, 'method == "agyContext" ||'),
        (PROVIDER, 'callingPackage }.getOrNull() != "org.agentos.assistant"'),
        (PROVIDER, "SystemPrograms.agyContext(ctx, body)"),
        (REGISTRY, "runtime(context).context(facts)"),
        (services, "contextOwner().call(method, args, publisher)"),
        (services, "val receipt = owner.invoke(facts)"),
        (ASSISTANT + "LiveAgyContext.kt", 'provider.call("agyContext", payload, null)'),
        (ASSISTANT + "LiveAgyContext.kt", "options.put(STYLE, style).put(RECEIPT,"),
        (ASSISTANT + "PanelNativeServices.kt", "LiveAgyContext.prepare(context, preferences(), input)"),
        (ASSISTANT + "PanelNativeServices.kt", "decision?.apply(prefs, thread, options)"),
        (ASSISTANT + "TaskRequests.kt", 'request.put("responseStyle", style)'),
        (ASSISTANT + "TaskRequests.kt", "LiveAgyContext.receipt(options)"),
        (ASSISTANT + "TaskDetails.kt", "LiveAgyContext.receipt(request)"),
        (BROKER + "HarnessEnvironment.java", 'request.optString("responseStyle","concise")'),
        (BROKER + "HarnessContext.java", "HarnessEnvironment.collect(request)"),
        (BROKER + "HarnessContext.java", "server.inject(thread,message)"),
        (BROKER + "AgyAcpChat.java", "HarnessContext.prepare("),
        (BROKER + "AgyAcpChat.java", "AgyAcpPrompt.prompt(messages, input,"),
        (BROKER + "AgyAcpRuntime.java", 'c.request("session/prompt",'),
    )
    return [_program_input(root, errors, target, binding, chain)
            for target, chain in (("service.*", service), ("runtime.dispatch", route), ("agy.context", context))]


def _inputs(root, errors):
    result = []
    for name, impact, path, anchor in INPUTS:
        lines = _read(root, path).splitlines()
        line = next((n for n, s in enumerate(lines, 1) if anchor in s and
                     not s.lstrip().startswith(("#", "//", "*"))), None)
        if not line:
            errors.append(f"INPUT_EVIDENCE_MISSING {path}")
        result.append(dict(name=name, impact=impact if line else "unknown",
                           evidence=f"{path}:{line}" if line else None, verified_on_device=False))
    registry = REGISTRY
    source = _read(root, registry)
    registered = re.findall(r'(?m)^\s*"([\w.-]+)"\s+to\s+\{\s*(\w+)\(it\)', source)
    # Per-invocation targets use a single constant on both ends of the listener registration.
    # Verify the caller as well as the provider. The app may be newer than its broker JAR.
    assistant = ASSISTANT
    peer = (
        (PROVIDER, "SystemPrograms.invokeOwner("),
        (CODE + "OrderPeer.kt", "token.linkToDeath("),
        (CODE + "OrderPeer.kt", "owner.receive(peer, facts)"),
        (registry, "peer.receive(token, sequence,"),
        (registry, ".readForOwner("),
    )
    request_checks = {
        "systemui.islandOrder": peer + (
            (registry, "OrderPeer(islandOrder)"),
            (registry, '"invokeIsland", "withdrawIsland" -> island to islandOrder.name'),
            (PROVIDER, 'method == "invokeIsland"'),
            (ISLAND + "IslandOrder.java", 'TARGET = "systemui.islandOrder"'),
            (ISLAND + "IslandOrderClient.kt", 'IslandOrder.decode(exchange("invokeIsland"'),
            (ISLAND + "IslandEngine.kt", "ordering.update(frame)"),
            (ISLAND + "IslandEngine.kt", "IslandOrder.project(active, frame, ordering.decision(frame), now)"),
            (ISLAND + "IslandEngine.kt", "presentation?.render(ordered, orderOnly)"),
        ),
        "assistant.threadOrder": peer + (
            (registry, "OrderPeer(threadOrder)"),
            (registry, '"invokeOwner", "withdrawOwner" -> assistant to threadOrder.name'),
            (assistant + "AgentGatewayProvider.kt", "ThreadOrder.list("),
            (assistant + "AssistantManagement.kt", "ThreadOrder.list("),
            (assistant + "ThreadOrder.kt", 'TARGET = "assistant.threadOrder"'),
            (assistant + "ThreadOrder.kt", "LiveProgramClient.invoke("),
            (assistant + "LiveProgramClient.kt", '"invokeOwner"'),
            (BROKER + "NativeBridge.java", 'case "threadDirectory"'),
        ),
        "agy.skillHint": (
            (BROKER + "AgyAcpChat.java", "input(directory, request, thread, BrokerSkillHint.LIVE)"),
            (BROKER + "BrokerSkillHint.java", 'TARGET = "agy.skillHint"'),
            (BROKER + "BrokerSkillHint.java", "BrokerProgramClient::invoke"),
            (BROKER + "BrokerProgramClient.java", '"org.agentos.agent.systemcode.v1"'),
            (BRIDGE + "systemcode/BrokerInvocations.kt", '"org.agentos.agent.systemcode.v1"'),
            (registry, "BrokerInvocations.register(SkillHint.TARGET"),
            (BRIDGE + "systemcode/SystemProgram.kt", "run(lease.slot.program, frame)"),
        )
    }
    for owner in re.findall(r'(?m)^\s*(\w+)\.TARGET\s+to\s+\{', source):
        text = _read(root, BRIDGE + f"systemcode/{owner}.kt")
        match = re.search(r'(?m)^\s*const val TARGET = "([\w.-]+)"', text)
        if not match or match[1] not in request_checks:
            errors.append(f"SYSTEM_CODE_REQUEST_UNMAPPED {owner}")
        else:
            registered.append((match[1], owner))
    if not registered or len(dict(registered)) != len(registered):
        errors.append("SYSTEM_CODE_REGISTRY_INVALID")
    declared = re.search(r'\bval projections\s*=\s*setOf\(([^)]*)\)', source)
    linked = re.findall(r'"([\w.-]+)"', declared[1]) if declared else []
    if not linked or len(linked) != len(set(linked)) or not set(linked) <= set(dict(registered)):
        errors.append("SYSTEM_CODE_LINKED_REGISTRY_INVALID")
    for path in sorted((root / BRIDGE / "systemcode").glob("*.kt")):
        text = _read(root, path)
        names = re.findall(r'(?m)^\s*override val name = "([^"]+)"', text)
        if re.search(r'(?m)^\s*override val name = TARGET\b', text):
            names.extend(re.findall(r'(?m)^\s*const val TARGET = "([\w.-]+)"', text))
        for name in names:
            if (name, path.stem) not in registered:
                errors.append(f"SYSTEM_CODE_BINDING_UNMAPPED {name}")
    # Missing registry edges are unknown entries, not permission to shrink the inventory.
    known = {"assistant.threadOrder": "AssistantThreadOrder", "systemui.islandOrder": "IslandOrder",
             "agy.skillHint": "SkillHint", "notifications.order": "NotificationOrder",
             "livedata.resolve": "DataResolution"}
    for target, implementation in {**known, **dict(registered)}.items():
        binding = BRIDGE + f"systemcode/{implementation}.kt"
        checks = PROVIDER_CHECKS + SIGNED_CHECKS + (
            (registry, "RegionEvaluator(app)::evaluate"),
        ) + (request_checks[target] + ((binding, "override val name = TARGET"),)
             if target in request_checks else (
            (BRIDGE + "systemcode/SystemProgram.kt", "binding.publish("),
            (binding, f'override val name = "{target}"'),
        ))
        projection = binding
        if target in ("assistant.threadOrder", "systemui.islandOrder"):
            projection = CODE + "RemoteOrderBinding.kt"
            checks += ((binding, ": RemoteOrderBinding("),)
        if target in linked:
            checks += (
                (projection, ": AtomicBinding"),
                (projection, "override fun prepareReset("),
                (projection, "override fun prepare("),
                (registry, "ProjectionGroup("),
                (BRIDGE + "systemcode/ProgramClaims.kt", ".recoveredProgram()"),
                (BRIDGE + "systemcode/PreparedProjection.kt", "changes.all { it.validLocked() }"),
                (BRIDGE + "systemcode/SystemProgram.kt", '"STALE_ACTIVATION"'),
            )
        result.append(_program_input(root, errors, target, binding, checks, linked=target in linked,
                                     registered=(target, implementation) in registered))
    result.extend(_live_inputs(root, errors))
    return result


def _paths(root):
    # Read index and untracked sources without refreshing or mutating the index.
    data = subprocess.check_output(
        ["git", "-C", str(root), "ls-files", "--cached", "--others", "--exclude-standard", "-z",
         "--", ".", *(f":(exclude){folder}" for folder in SKIP)], stderr=subprocess.PIPE)
    return sorted({os.fsdecode(raw) for raw in data.split(b"\0") if raw})


def _soong_inputs(root, files, errors):
    """Literal local Soong declarations only. Dynamic defaults and generated inputs stay unresolved."""
    owners, unavailable = defaultdict(set), set()
    for path in files:
        if PurePosixPath(path).name != "Android.bp":
            continue
        bp = root / path
        text = re.sub(r"(?m)^\s*//.*$", "", bp.read_text(encoding="utf-8"))
        for block in re.findall(r"(?ms)^\w+\s*\{(.*?)^\}", text):
            module = re.search(r'\bname:\s*"([^"]+)"', block)
            if not module:
                continue
            include, exclude = set(), set()
            fields = re.findall(r'\b(srcs?|exclude_srcs|manifest|init_rc|asset_dirs|resource_dirs|apk|jars)'
                                r'\s*:\s*(\[[^]]*\]|"[^"]*")', block)
            for field, values in fields:
                for value in re.findall(r'"([^"]+)"', values):
                    if value.startswith(("/", ":")) or ".." in PurePosixPath(value).parts:
                        continue
                    pattern = (PurePosixPath(path).parent / value).as_posix()
                    if "*" not in pattern and not (root / pattern).exists():
                        parts = PurePosixPath(pattern).parts
                        if {"downloads", "prebuilt", "out"} & set(parts) or pattern.endswith(".pem"):
                            unavailable.add(pattern)
                        elif field != "exclude_srcs":
                            errors.append(f"SOONG_SOURCE_MISSING {pattern}")
                    if field.endswith("_dirs"):
                        pattern += "/**"
                    pattern = re.escape(pattern).replace(r"\*\*/", "(?:[^/]+/)*")
                    pattern = pattern.replace(r"\*\*", ".*").replace(r"\*", "[^/]*")
                    match = re.compile(pattern).fullmatch
                    target = exclude if field == "exclude_srcs" else include
                    target.update(p for p in files if match(p))
            for source in include - exclude:
                owners[source].add(module[1])
    return owners, sorted(unavailable)


def _package_inputs(root, candidates, image, errors):
    """Trace standalone build scripts and PRODUCT_COPY_FILES outside Soong's srcs lists."""
    expected = defaultdict(set)
    for path, target in image["product_copies"].items():
        expected[path].add(target.partition("/")[0].lower())
    for path in sorted(verify_consumers.PRODUCT_FONTS):
        if "product" not in expected[path]:
            errors.append(f"PRODUCT_FONT_COPY_MISSING {path}")
    wallpaper = re.search(r"ro.config.lock_wallpaper=/product/(\S+)", _read(root, "image/taku-core.mk"))
    if not wallpaper or "PRODUCT/" + wallpaper[1] not in image["product_copies"].values():
        errors.append("LOCK_WALLPAPER_COPY_MISSING")

    suite = verify_consumers.SUITE
    script = _read(root, suite + "build-suite.sh")
    apps = re.search(r"(?m)^APPS=\(([^)]+)\)", script)
    products = tuple(apps[1].split()) if apps else ()
    if (products != verify_consumers.SUITE_APPS or
            not all(token in script for token in ('compile --dir "$SHARED/res"', 'compile --dir "$src/res"',
                                                   'find "$SHARED/src" "$src/src"', 'build_one "$app"'))):
        errors.append("SUITE_BUILD_CONSUMERS_CHANGED")
    for app in products:
        manifest = suite + app + "/AndroidManifest.xml"
        if not _read(root, manifest):
            errors.append(f"SUITE_MANIFEST_MISSING {manifest}")
        for path in candidates:
            if path == manifest or path.startswith((suite + "shared/res/", suite + "shared/src/",
                                                    suite + app + "/res/", suite + app + "/src/")):
                expected[path].add("suite." + app)

    capcut = verify_consumers.CAPCUT
    template = re.findall(r'-C "\$tool_dir/src" ([\w.-]+\.json)', _read(root, capcut + "build.sh"))
    if not template:
        errors.append("CAPCUT_TEMPLATE_INPUT_MISSING")
    for file in template:
        expected[capcut + "src/" + file].add("capcut-draft-tool.jar")
    bridge = _read(root, BROKER + "NativeBridge.java")
    if ('apk.getEntry("assets/native/protocol.json")' not in bridge
            or not re.search(r"if\s*\(\s*protocol\s*==\s*null\s*\)", bridge)):
        errors.append("BROKER_PROTOCOL_SOURCE_CHANGED")
    expected[verify_consumers.PROTOCOL].update(("assistant", "broker"))
    for role, module in verify_consumers.LOCK_OVERLAYS.items():
        base = verify_consumers.LOCK_ROOT + role + "/"
        bp = _read(root, base + "Android.bp")
        if ("runtime_resource_overlay" not in bp or f'name: "{module}"' not in bp
                or not re.search(r"(?m)^PRODUCT_PACKAGES\s*\+=.*\b" + module + r"\b", _read(root, "image/taku-core.mk"))):
            errors.append(f"LOCK_OVERLAY_NOT_PACKAGED {module}")
        for path in candidates:
            if path.startswith(base):
                expected[path].add(module)
    for path, owners in sorted(expected.items()):
        required = router.TRACK_MANUAL if any(
            name.startswith("suite.") or name in ("capcut-draft-tool.jar", "broker") for name in owners
        ) else router.TRACK_APEX_ROM
        if path not in candidates or router.classify_path_tracks(path) != [required]:
            errors.append(f"PACKAGED_INPUT_ROUTE_MISMATCH {path}")
        if required == router.TRACK_MANUAL and set(verify_consumers.manual_consumers(path)) != owners:
            errors.append(f"INCOMPLETE_MANUAL_CONSUMERS {path}")
    return expected


def _row(path, shell, soong, packaged=()):
    tracks = router.classify_path_tracks(path)
    hosts = set(shell["consumers"].get(path, ()))
    if router.TRACK_SHELL_WARM in tracks:
        hosts.update(verify_consumers.shell_units_for(path))
    if router.TRACK_PRIV_APP in tracks:
        hosts.add("assistant" if path.startswith("system/assistant/") else "agent")
    if router.TRACK_L1_GENUI in tracks or router.TRACK_L2_HBC in tracks:
        hosts.add("agent")
    if router.TRACK_BG_RCU in tracks:
        hosts.add("broker")
    if router.TRACK_BG_DAEMON in tracks:
        if path.startswith("flavors/haipro/connect/"):
            hosts.add("haipro-connect")
        elif path.startswith("flavors/haipro/hotcut/"):
            hosts.add("hotcut")
        else:
            hosts.add("broker")
    if router.TRACK_APEX_ROM in tracks:
        if packaged or verify_consumers.image_consumers(path):
            hosts.update(verify_consumers.image_consumers(path))
        elif path.startswith(("image/home/framework-", "image/display-audio/", "image/display-power/")):
            hosts.add("system_server")
        elif path.startswith(GUARD) or path.endswith(".rc"):
            hosts.add("init")
        elif path.startswith(("image/", "scripts/", "flavors/haipro/", "adapters/", "core/", "tooling/")):
            hosts.add("image_build")
        elif path.startswith(router.APEX_ROM_PREFIXES):
            hosts.add(path.split("/")[1])
        elif path.startswith("system/agent-app/"):
            hosts.add("agent")
        elif path.startswith("system/assistant/"):
            hosts.add("assistant")
        elif path == "Android.bp" or path.split("/")[0].lower() in router.PLATFORM_ROOTS:
            hosts.add("platform")
    # A generic blocked fallback gives no evidence of the actual consumer.
    hosts.update(packaged)
    hosts.update(verify_consumers.manual_consumers(path))
    impacts = {t: TRACK_IMPACT.get(t, "unknown") for t in tracks}
    if not hosts and not soong:
        impacts = {t: "unknown" for t in tracks}
    impact = max(impacts.values(), key=list(IMPACTS).index)
    row = dict(path=path, tracks=tracks, owners=sorted(hosts), soong=sorted(soong),
               impact=impact, track_impacts=impacts)
    if router.TRACK_MANUAL in tracks:
        row["blocked"] = True
        row["owner_impacts"] = {name: "process" if name == "broker" else "install" for name in sorted(hosts)}
    elif router.TRACK_APEX_ROM in tracks:
        row["blocked"] = True
        if path in verify_consumers.PRODUCT_FONTS:
            row["owner_impacts"] = {"assistant": "install", "product": "reboot"}
    return row


def _source(root, shell, paths, errors, image=None):
    candidates, absent, skipped = [], [], Counter()
    for path in _paths(root):
        item = root / path
        if item.is_symlink() or not item.is_file():
            absent.append(path)
            continue
        candidates.append(path)
    declared, unavailable = _soong_inputs(root, candidates, errors)
    packaged = _package_inputs(root, candidates, image or inspect_image(root), errors)
    compile_line = re.search(r"(?m)^compile_jvm out/classes (.+)$",
                             _read(root, "system/assistant/build.sh").replace("\\\n", " "))
    common = {"system/assistant/" + token for token in compile_line[1].split()
              if token.startswith("broker/") and "*" not in token} if compile_line else set()
    if not common or common != router.ASSISTANT_BROKER_SOURCES:
        errors.append("ASSISTANT_BROKER_INPUT_MISMATCH")
    for path in sorted(common):
        required = {router.TRACK_PRIV_APP, router.TRACK_BG_DAEMON}
        if path not in candidates or not required.issubset(router.classify_path_tracks(path)):
            errors.append(f"SHARED_BROKER_ROUTE_MISSING {path}")
    counts, tracks, rows, unknown, shared, unmapped = Counter(), Counter(), [], [], [], []
    for path in candidates:
        p = PurePosixPath(path)
        if (path not in declared and path not in shell["consumers"] and path not in packaged
                and not (path.startswith("system/agent-app/modules/") and "/android/src/main/" in path)):
            if (TEST_DIRS.intersection(p.parts[:-1]) or router.TEST_FILE_RE.search(path)
                    or p.name.startswith(("test-", "test_")) or p.name == "test.sh"):
                skipped["test_or_fixture"] += 1
                continue
            if p.suffix == ".md" or p.name.startswith(".") or path in router.NON_RUNTIME_ROOT_FILES:
                skipped["repository_metadata"] += 1
                continue
        row = _row(path, shell, declared.get(path, ()), packaged.get(path, ()))
        counts[row["impact"]] += 1
        tracks.update(row["tracks"])
        if row["impact"] == "unknown":
            unknown.append(path)
            if row["soong"]:
                unmapped.append(path)
        if len(row["owners"]) > 1:
            shared.append(path)
        if paths:
            rows.append(row)
    if not candidates:
        errors.append("SOURCE_LIST_EMPTY")
    if unmapped:
        errors.append("UNROUTED_SOONG_INPUTS")
    result = dict(entries=sum(counts.values()), scope="git cached + nonignored untracked, existing files",
                  excluded_roots=list(SKIP), omitted=dict(skipped), deleted_or_linked=absent,
                  unavailable_build_artifacts=unavailable,
                  checked_packaged_inputs=len(packaged),
                  by_impact={key: counts[key] for key in IMPACTS}, by_track=dict(sorted(tracks.items())),
                  unrecognized={"count": len(unknown), "examples": unknown[:8]},
                  unrouted_build_inputs={"count": len(unmapped), "examples": unmapped[:8]},
                  shared={"count": len(shared), "examples": shared[:8]})
    if paths:
        result["paths"] = rows
    return result


def inspect_coverage(repo_root: Path, target_files: Path | None = None, *, paths: bool = False) -> dict:
    """Join independent evidence without interpreting source counts as acceptance."""
    root = Path(repo_root).resolve()
    errors = []
    image = inspect_image(root, target_files)
    daemon = inspect_daemon_consumers(root)
    shell = verify_consumers.audit(root)
    if not shell["ok"]:
        errors.append("SHELL_CONSUMER_MISMATCH")
    for issue in image["blockers"]:
        if issue.endswith("_SOURCE_UNVERIFIED") or issue in {
            "INVALID_TARGET_FILES", "MISSING_PARTITION_IMAGES", "AB_METADATA_MISSING",
            "AB_PARTITION_MISMATCH", "RADIO_PARTITION_OVERLAP", "INVALID_LIVEPATCH_CONFIG",
            "MISSING_PRODUCT_ENTRIES", "MISSING_LOCK_OVERLAYS",
        }:
            errors.append(issue)
    if target_files is not None and image["status"] != "inventory_only":
        errors.append("REQUESTED_IMAGE_UNAVAILABLE")
    for issue in daemon["blockers"]:
        if issue in {"MUX_CONTROL_MISMATCH", "WORKER_SLOT_UNPROVEN", "WORKER_TARGET_UNRESOLVED",
                     "WORKER_TRANSPORT_UNPROVEN"}:
            errors.append(issue)
    if not daemon["services"] or not daemon["evidence"]:
        errors.append("DAEMON_STARTUP_EVIDENCE_MISSING")
    if "## 8." not in _read(root, CONTRACT):
        errors.append("CONTRACT_SECTION_MISSING")
    runtime_inputs = _inputs(root, errors)
    try:
        source = _source(root, shell, paths, errors, image)
    except (OSError, subprocess.CalledProcessError, ValueError) as exc:
        errors.append("SOURCE_SCAN_FAILED " + str(exc))
        source = None
    shell["consumer_count"] = len(shell["consumers"])
    shell["builder_configured"] = bool(router.detect_shell_backend(root))
    if not paths:
        shell["build_input_counts"] = {k: len(v) for k, v in shell.pop("build_inputs").items()}
        shell.pop("consumers")
    blockers = [*image["blockers"], *daemon["blockers"], *errors,
                "FIRMWARE_AND_VENDOR_CODE_UNVERIFIED", "THIRD_PARTY_CODE_UNVERIFIED",
                "RECOVERY_SELF_REPLACEMENT_UNVERIFIED", "RUNTIME_CONSUMERS_UNVERIFIED"]
    if source and source["unrecognized"]["count"]:
        blockers.append("UNKNOWN_SOURCE_ROUTES")
    if source and source["unavailable_build_artifacts"]:
        blockers.append("LOCAL_BUILD_ARTIFACTS_UNAVAILABLE")
    if source and source["by_track"].get(router.TRACK_MANUAL):
        blockers.append("MANUAL_RELEASE_REQUIRED")
    if not shell["builder_configured"]:
        blockers.append("SHELL_BUILDER_UNAVAILABLE")
    return dict(schema="haipro.live-coverage/1", contract=CONTRACT + "#8", status=image["status"],
                accepted=False, check_errors=errors, blockers=list(dict.fromkeys(blockers)),
                check_scope="Local source consistency and supplied evidence only. No device or ROM acceptance.",
                impact_labels=IMPACTS, runtime_inputs=runtime_inputs,
                source=source, image=image, daemon=daemon, shell=shell)


def _human(report):
    print("W1 全系统静态盘点 · 尚未通过热替换验收")
    image, daemon, shell = report["image"], report["daemon"], report["shell"]
    print(f"镜像 {image['status']}  ·  守护进程 {daemon['status']}  ·  壳构建配置 {shell['builder_configured']}")
    print("仅检查本地源码一致性和显式提供的证据。文件数不代表覆盖率。")
    for entry in report["runtime_inputs"]:
        print(f"  {entry['name']}  {IMPACTS[entry['impact']]}  {entry['evidence'] or '缺失证据'}")
    source = report["source"]
    if source:
        print(f"源路径 {source['entries']} 条，按路由影响最大的方式分组")
        for key, count in source["by_impact"].items():
            print(f"  {IMPACTS[key]}  {count}")
        for path in source["unrecognized"]["examples"]:
            print(f"  未识别  {json.dumps(path, ensure_ascii=False)}")
        if source.get("paths"):
            print("路径\t发布轨道\t使用方\tSoong 模块\t影响级别")
        for row in source.get("paths", []):
            print("\t".join((json.dumps(row["path"], ensure_ascii=False), ",".join(row["tracks"]),
                             ",".join(row["owners"]) or "-", ",".join(row["soong"]) or "-", row["impact"])))
    for layer, group in image["inventory"].items():
        print(f"  镜像条目  {layer}  {group['count']}")
    for item in report["blockers"]:
        print(f"  缺口  {item}")
    for item in report["check_errors"]:
        print(f"  核查错误  {item}")


def main(argv=None):
    parser = argparse.ArgumentParser(prog="haipro live coverage", description=__doc__)
    parser.add_argument("--json", action="store_true", help="Emit one machine-readable report")
    parser.add_argument("--paths", action="store_true", help="Include per-file tracks, owners, Soong modules and impacts")
    parser.add_argument("--target-files", type=Path, metavar="ZIP", help="Inspect this local target-files ZIP")
    parser.add_argument("--check", action="store_true", help="Exit 1 for inconsistent local sources or invalid supplied "
                        "evidence. Omitting the ZIP keeps source_only. Exit 0 does not certify live replacement.")
    args = parser.parse_args(argv)
    report = inspect_coverage(ROOT, args.target_files, paths=args.paths)
    if args.json:
        print(json.dumps(report, ensure_ascii=True, sort_keys=True))
    else:
        _human(report)
    return int(args.check and bool(report["check_errors"]))


if __name__ == "__main__":
    raise SystemExit(main())

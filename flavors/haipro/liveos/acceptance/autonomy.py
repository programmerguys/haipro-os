#!/usr/bin/env python3
"""Read-only readiness checks for a named owner AVD. Never opens a task or reads a model account."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import subprocess


def assess(patch, ui, host, engine_installed, engine):
    problems = []

    def require(ok, code):
        if not ok:
            problems.append(code)

    if engine == "agy":
        require(engine_installed, "MODEL_RUNTIME_MISSING")
    else:
        # An executable on disk cannot attest a different backend or an active model.
        problems.append("SELECTED_ENGINE_UNVERIFIED")
    require(patch and not patch.get("busy"), "BROKER_STATUS_UNAVAILABLE")
    require(patch.get("signerPresent") is True, "SIGNER_UNCONFIRMED")
    require(patch.get("trustInstalled") is True, "SIGNER_TRUST_UNCONFIRMED")
    require(patch.get("autoCut") is True, "BROKER_AUTO_CUT_OFF")
    require(patch.get("enabled") is True and not patch.get("activationProblem"), "HOTPATCH_INACTIVE")
    require(not patch.get("pendingBuildId"), "HOTPATCH_PENDING")
    require(ui.get("ready") is True and not ui.get("problems"), "SOURCE_WORKSPACE_NOT_READY")
    require(ui.get("applyPlanSchema") == "haipro.liveui-plan/1", "PLAN_BINDING_UNAVAILABLE")
    require((ui.get("workspace") or {}).get("clean") is True, "WORKSPACE_NOT_CLEAN_OR_UNKNOWN")
    require(host.get("schema") == "haipro.live-runtime/1" and host.get("state") == "loaded", "HOST_STATUS_UNAVAILABLE")
    key = (patch.get("key") or {}).get("keyId")
    keys = host.get("trustedKeys")
    require(isinstance(keys, list) and isinstance(key, str) and bool(key) and key in keys, "HOST_SIGNER_UNCONFIRMED")
    require(host.get("enabled") is True and host.get("autoCut") is True
            and host.get("autoCutReady") is True, "HOST_AUTO_CUT_UNCONFIRMED")
    effective = patch.get("effective") or {}
    plan = host.get("plan") or {}
    base = (patch.get("kit") or {}).get("baseBuildId")
    build = plan.get("buildId")
    require(isinstance(base, str) and bool(base) and base == (ui.get("kit") or {}).get("baseBuildId") == effective.get("baseBuildId"),
            "KIT_BASE_UNCONFIRMED")
    require(effective.get("available") is True and isinstance(build, str) and bool(build) and build == effective.get("buildId"),
            "ACTIVE_BUILD_UNCONFIRMED")
    require(plan.get("layout") in ("split-hbc", "split-hbc-overlay"), "SPLIT_BASE_UNCONFIRMED")
    require(plan.get("delivered") is True and plan.get("committed") is True, "HOST_COMMIT_UNCONFIRMED")
    return {"preflightOnly": True, "accountChecked": False, "promptSubmitted": False,
            "activeBrokerVerified": False, "splitAndKitsPinned": False, "eligibleForBlindTrial": False,
            "configurationChecksSatisfied": not problems, "problems": problems}


def verify_freeze(manifest, expected, artifacts):
    """Check commitments only. Do not deserialize or print a QA prompt."""
    def digest(data):
        return hashlib.sha256(data).hexdigest()

    def utc(value):
        stamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
        if stamp.tzinfo is None:
            raise ValueError("QA timestamp requires an offset")
        return stamp.astimezone(timezone.utc)

    raw = manifest.read_bytes()
    if digest(raw) != expected:
        raise ValueError("unexpected QA manifest")
    data = json.loads(raw)
    if digest(artifacts.read_bytes()) != data["baseline"]["artifactsSha256"]:
        raise ValueError("different artifact set")
    if utc(data["createdAt"]) <= utc(data["baseline"]["frozenAt"]):
        raise ValueError("QA must follow the freeze")
    seen = set()
    for case in data["cases"]:
        name = case["id"]
        if not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", name) or name in seen:
            raise ValueError("invalid or duplicate case")
        seen.add(name)
        for suffix in (".prompt.txt", ".followup.txt", ".check.md"):
            filename = name + suffix
            f = manifest.parent / filename
            if f.is_symlink() or digest(f.read_bytes()) != case["sha256"][filename]:
                raise ValueError("QA input changed")
    if len(seen) < 2:
        raise ValueError("multiple cases required")
    return len(seen)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    parser.add_argument("--broker-jar", required=True, help="absolute path to the test broker on this AVD")
    parser.add_argument("--artifacts", type=Path, required=True)
    parser.add_argument("--manifest", type=Path)
    parser.add_argument("--manifest-sha256")
    opts = parser.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", opts.serial):
        parser.error("only an explicitly named emulator is supported")
    if not re.fullmatch(r"/data/local/tmp/[A-Za-z0-9_.-]+\.jar", opts.broker_jar):
        parser.error("expected a staged test broker jar")
    if bool(opts.manifest) != bool(opts.manifest_sha256):
        parser.error("supply both manifest and its previously recorded SHA-256")

    def adb(*args):
        return subprocess.check_output(["adb", "-s", opts.serial, *args], text=True, timeout=45).strip()

    if (adb("emu", "avd", "name").splitlines()[0] != opts.avd or adb("shell", "am get-current-user") != "0"
            or adb("shell", "id -u") != "0"):
        parser.error("requires the specified test AVD, owner foreground and adbd root")

    paths = {"task-broker.jar": opts.broker_jar}
    for apk, name in [("TakuAgent", "agent"), ("TakuNotebook", "notebook"), ("AgentOSAssistant", "assistant")]:
        path = adb("shell", "pm path org.agentos." + name).removeprefix("package:")
        if not re.fullmatch(r"/[a-zA-Z0-9/._=+~-]+\.apk", path):
            raise RuntimeError("unexpected package path for " + apk)
        paths[apk + ".apk"] = path
    actual = {name: adb("shell", "sha256sum " + path).split()[0] for name, path in paths.items()}
    pins = {}
    for line in opts.artifacts.read_text().splitlines():
        sha, path = line.split()
        name = Path(path).name
        if name in pins:
            raise ValueError("duplicate artifact")
        pins[name] = sha
    if pins != actual:
        raise RuntimeError("installed APK or staged broker differs from pinned artifact set")

    def status(authority, method):
        payload = '{"refresh":false}' if method == "engine/status" else "{}"
        raw = adb("shell", "content call --uri content://org.agentos." + authority +
                  " --method " + method + " --arg '" + payload + "'")
        if "result=" not in raw:
            return {}
        envelope = json.loads(raw.split("result=", 1)[1].removesuffix("}]"))
        result = envelope.get("result")
        return (result if envelope.get("ok") is True and isinstance(result, dict)
                and result.get("ok", True) is True else {})

    def hot():
        return status("assistant.open-access", "hotpatch/status")

    installed = adb("shell", "if test -x /system_ext/bin/agy || test -x /data/local/agentos/acp/bin/agy; "
                             "then echo yes; else echo no; fi") == "yes"
    before = hot()
    ui = status("assistant.open-access", "liveui/status")
    runtime = status("agent.home-assistant", "livecap/runtime")
    after = hot()
    engine = status("assistant.open-access", "engine/status").get("engine")
    report = assess(after, ui, runtime, installed, engine)
    report["engine"] = engine if engine in ("agy", "t3") else "unknown"
    if before != after:
        report["configurationChecksSatisfied"] = False
        report["problems"].append("BROKER_CHANGED_DURING_READ")
    report["artifactsSha256"] = hashlib.sha256(opts.artifacts.read_bytes()).hexdigest()
    if opts.manifest:
        report["sealedCases"] = verify_freeze(opts.manifest, opts.manifest_sha256, opts.artifacts)
    print(json.dumps(report, indent=2))
    return 0 if report["configurationChecksSatisfied"] else 2


if __name__ == "__main__":
    raise SystemExit(main())

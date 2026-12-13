#!/usr/bin/env python3
"""Read-only readiness checks for a named owner AVD. Never opens a task or reads a model account."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import subprocess


MODEL = "Qwen3-4B-Instruct-2507-Q4_K_M"
MODEL_SHA = "3605803b982cb64aead44f6c1b2ae36e3acdb41d8e46c8a94c6533bc4c67e597"
RUNNER_SHAS = {"7218bb9ce3f46110f192286c08e44a6d07ee973b46d6c47e52cd99b61cb80aa7",
               "201e35b09531db38aa2bcfeb876037f7691c366433201e761d514ce4642740b3"}


def broker_identity(adb, jar):
    """Read only the selected TaskBroker's PID and the staged JAR mapping, never its environment."""
    if not re.fullmatch(r"/data/local/tmp/[A-Za-z0-9_.-]+\.jar", jar):
        raise ValueError("invalid test broker")
    # Mirror RuntimeQueueRoot.select. A filename alone also matches a replaced/deleted JAR.
    raw = adb("shell", f"""
root=/data/local/agentos/runtime
lab=/data/user/0/org.agentos.assistant/files/live-author-avd
if [ "$(getprop ro.hardware)" = ranchu ] && [ ! -e /system_ext/bin/taku-runtime-start ] &&
   [ -f "$lab/use-private-queue" ] && [ ! -L "$lab" ] && [ ! -L "$lab/use-private-queue" ]; then
    root=$lab/runtime
fi
[ -f "$root/broker.pid" ] && [ ! -L "$root/broker.pid" ] && [ ! -L {jar} ] || exit 0
pid=$(cat "$root/broker.pid")
case "$pid" in ''|*[!0-9]*) exit 0;; esac
echo "$pid $(stat -c '%d %i' {jar})"
grep -F ' {jar}' "/proc/$pid/maps" 2>/dev/null || true
""")
    rows = raw.splitlines()
    if not rows or not re.fullmatch(r"[1-9]\d* \d+ [1-9]\d*", rows[0]):
        return None
    pid, dev, ino = map(int, rows[0].split())
    # Decode Linux dev_t on the host, which may use a different dev_t layout.
    major = (dev >> 8 & 0xfff) | (dev >> 32 & 0xfffff000)
    minor = (dev & 0xff) | (dev >> 12 & 0xffffff00)
    matched = None
    for row in rows[1:]:
        parts = row.split(maxsplit=5)
        if len(parts) != 6:
            continue
        # ART can decompress DEX into anonymous memory while leaving a separate archive
        # mapping for resources. The anonymous VMA label alone cannot attest the loaded bytes.
        if parts[4] == "0" and parts[5].startswith("[anon:dalvik-classes") and parts[5].endswith(" from " + jar + "]"):
            return "anonymous-dex"
        if parts[5] == jar and parts[4] == str(ino) and re.fullmatch(r"[\da-f]+:[\da-f]+", parts[3]):
            if tuple(int(x, 16) for x in parts[3].split(":")) == (major, minor):
                matched = pid, dev, ino
    return matched


def broker_evidence(before, after):
    if "anonymous-dex" in (before, after):
        return "anonymous-dex"
    if before is None or after is None:
        return "unknown"
    return "matched" if before == after else "changed"


def author_files(adb):
    """Hash both protected files independently of the hashes reported by the broker."""
    raw = adb("shell", """
[ "$(getprop ro.kernel.qemu)" = 1 ] && [ ! -L /data/liveos-author ] && cd /data/liveos-author || exit 0
case "$(stat -c '%u:%a' .)" in 0:[0-7]00) ;; *) exit 0;; esac
[ -x runner ] && [ "$(stat -c %s model.gguf)" = 2497281120 ] || exit 0
for item in runner model.gguf; do
    [ -f "$item" ] && [ ! -L "$item" ] || exit 0
    case "$(stat -c '%u:%h:%a' "$item")" in 0:1:[0145][0145][0145]) ;; *) exit 0;; esac
done
before=$(stat -c '%d:%i:%s:%Y:%Z' runner model.gguf) || exit 0
digests=$(sha256sum runner model.gguf) || exit 0
[ "$before" = "$(stat -c '%d:%i:%s:%Y:%Z' runner model.gguf)" ] && echo "$digests" || true
""", timeout=240)
    return {name: value for value, name in re.findall(r"^([a-f0-9]{64})\s+(runner|model\.gguf)$", raw, re.M)}


def assess(patch, ui, host, engine_installed, engine, *, local_files=None, history=None, broker=None):
    problems = []

    def require(ok, code):
        if not ok:
            problems.append(code)

    extra = {}
    if local_files is not None:
        author = ui.get("localAuthor") or {}
        runner = local_files.get("runner")
        model_ok = local_files.get("model.gguf") == author.get("modelSha256") == MODEL_SHA
        runner_ok = runner in RUNNER_SHAS and author.get("runnerSha256") == runner
        require(engine == "agy" and engine_installed is False, "LOCAL_AUTHOR_ROUTE_UNCONFIRMED")
        require(author.get("enabled") is True and author.get("model") == MODEL, "LOCAL_AUTHOR_UNAVAILABLE")
        require(author.get("busy") is False, "LOCAL_AUTHOR_NOT_IDLE")
        require(model_ok and runner_ok, "LOCAL_AUTHOR_FILES_UNCONFIRMED")
        require(broker == "matched", "ACTIVE_BROKER_UNCONFIRMED")
        require(broker != "anonymous-dex", "BROKER_DEX_NOT_FILE_BACKED")
        # verified changes on model construction. A cold process has not had a first turn yet.
        extra.update(localAuthorFilesVerified=model_ok and runner_ok,
                     runtimeReportedVerified=author.get("verified") is True, activeBrokerEvidence=broker or "unknown")
    elif engine == "agy":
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
    clean = (ui.get("workspace") or {}).get("clean")
    if local_files is None:
        require(clean is True, "WORKSPACE_NOT_CLEAN_OR_UNKNOWN")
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
    same_base = (isinstance(base, str) and bool(base)
                 and base == (ui.get("kit") or {}).get("baseBuildId") == effective.get("baseBuildId"))
    same_build = (effective.get("available") is True and isinstance(build, str) and bool(build)
                  and build == effective.get("buildId"))
    committed = plan.get("delivered") is True and plan.get("committed") is True
    require(same_base, "KIT_BASE_UNCONFIRMED")
    require(same_build, "ACTIVE_BUILD_UNCONFIRMED")
    require(plan.get("layout") in ("split-hbc", "split-hbc-overlay"), "SPLIT_BASE_UNCONFIRMED")
    require(committed, "HOST_COMMIT_UNCONFIRMED")
    if local_files is not None:
        history = history or {}
        head = history.get("head")
        ws = history.get("workspace") or {}
        brief = ui.get("history") or {}
        confirmed = (same_base and same_build and committed and host.get("state") == "loaded"
                     and isinstance(head, str) and bool(re.fullmatch(r"factory|r[1-9]\d*", head))
                     and (history.get("factory") or {}).get("baseBuildId") == base
                     and all(h.get("head") == h.get("effectiveRev") == head and h.get("effectiveBuildId") == build
                             and not h.get("pendingRev") and not h.get("pendingBuildId") for h in (brief, history)))
        require(confirmed, "WORKSPACE_REVISION_UNCONFIRMED")
        draft = None
        if isinstance(ws.get("matchesHead"), bool) and isinstance(ws.get("unapplied"), list):
            draft = not ws["matchesHead"] or bool(ws["unapplied"])
        require(isinstance(clean, bool) and draft is False and (clean or head != "factory"),
                "WORKSPACE_DRAFT_OR_UNKNOWN")
        extra.update(workspaceModified=not clean if isinstance(clean, bool) else None,
                     workspaceRevision=head if confirmed else None,
                     workspaceDraft=draft)
    return {"preflightOnly": True, "accountChecked": False, "promptSubmitted": False,
            "activeBrokerVerified": broker == "matched", "splitAndKitsPinned": False, "eligibleForBlindTrial": False,
            "configurationChecksSatisfied": not problems, "problems": problems, **extra}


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
    parser.add_argument("--local-author", action="store_true",
                        help="verify the isolated on-device model fallback and running broker, without sending a turn")
    parser.add_argument("--manifest", type=Path)
    parser.add_argument("--manifest-sha256")
    opts = parser.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", opts.serial):
        parser.error("only an explicitly named emulator is supported")
    if not re.fullmatch(r"/data/local/tmp/[A-Za-z0-9_.-]+\.jar", opts.broker_jar):
        parser.error("expected a staged test broker jar")
    if bool(opts.manifest) != bool(opts.manifest_sha256):
        parser.error("supply both manifest and its previously recorded SHA-256")

    def adb(*args, timeout=45):
        return subprocess.check_output(["adb", "-s", opts.serial, *args], text=True, timeout=timeout).strip()

    if (adb("emu", "avd", "name").splitlines()[0] != opts.avd or adb("shell", "am get-current-user") != "0"
            or adb("shell", "id -u") != "0"):
        parser.error("requires the specified test AVD, owner foreground and adbd root")

    paths = {"task-broker.jar": opts.broker_jar}
    local = {}
    if opts.local_author:
        local["local_files"] = author_files(adb)
        running = broker_identity(adb, opts.broker_jar)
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
        payload = {"engine/status": '{"refresh":false}', "liveui/history": '{"limit":1}'}.get(method, "{}")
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

    installed = {"yes": True, "no": False}.get(adb(
        "shell", "if test -x /system_ext/bin/agy || test -x /data/local/agentos/acp/bin/agy; "
                 "then echo yes; else echo no; fi"))
    before = hot()
    ui = status("assistant.open-access", "liveui/status")
    if opts.local_author:
        local["history"] = status("assistant.open-access", "liveui/history")
    runtime = status("agent.home-assistant", "livecap/runtime")
    after = hot()
    engine = status("assistant.open-access", "engine/status").get("engine")
    if opts.local_author:
        current = broker_identity(adb, opts.broker_jar)
        local["broker"] = broker_evidence(running, current)
    report = assess(after, ui, runtime, installed, engine, **local)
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

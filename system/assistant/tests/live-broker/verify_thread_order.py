#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Link Assistant's actual thread list to TakuAgent's data resolution on a fresh test AVD.

Run after starting TaskBroker from /data/local/tmp/task-broker.jar, before other
session tests. No prompt or model is used. All four empty threads live only on
the disposable AVD. Never clear a user's conversation store to make this pass.
"""
import argparse
import base64
import importlib.util
import json
from pathlib import Path
import re
import secrets
import shlex


# Both test directories contain verify.py. Load the shared emulator/ownership
# guards by path so Python cannot pick the local ACP runner by mistake.
SHARED = Path(__file__).resolve().parents[3] / "agent-app/modules/taku-agent/tests/systemcode/verify.py"
spec = importlib.util.spec_from_file_location("liveos_service_verifier", SHARED)
service = importlib.util.module_from_spec(spec)
spec.loader.exec_module(service)
require = service.require
ORDER = "assistant.threadOrder"
DATA = service.DATA
TARGETS = [ORDER, DATA]
ASSISTANT = "org.agentos.assistant"
RUNTIME = "/data/local/agentos/runtime"
JAR = "/data/local/tmp/task-broker.jar"
UUID = re.compile(r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
SHA = re.compile("[a-f0-9]{64}")


def provider(device, authority, method, body, reject=None):
    command = f"content call --user 0 --uri content://{authority} --method {method} --arg "
    if "threadId" in body:
        raw = device.shell(command + '"$(cat)"', data=service.encode(body))
    else:
        raw = device.shell(command + shlex.quote(service.encode(body).decode()))
    require("result=" in raw, "provider unavailable " + method)
    reply = json.JSONDecoder().raw_decode(raw.split("result=", 1)[1])[0]
    if reject:
        require(reply.get("ok") is False and reply.get("code") == reject, "expected " + reject)
        return
    code = reply.get("code")
    require(reply.get("ok") is True and isinstance(reply.get("result"), dict), method + " failed " +
            (code if isinstance(code, str) and re.fullmatch("[A-Z_]{2,48}", code) else "unknown"))
    return reply["result"]


def broker_pid(device):
    pid = device.shell("cat " + RUNTIME + "/broker.pid").strip()
    require(pid.isdigit() and int(pid) > 1, "no broker")
    require(device.shell(f"tr '\\000' ' ' </proc/{pid}/cmdline").strip() ==
            "app_process /system/bin org.agentos.lab.TaskBroker", "unexpected broker")
    require(device.shell(f"tr '\\000' '\\n' </proc/{pid}/environ | grep '^CLASSPATH='").strip() ==
            "CLASSPATH=" + JAR, "disposable broker required")
    return int(pid)


def artifacts(device):
    def digest(path):
        value = device.shell("sha256sum " + shlex.quote(path)).split()[0]
        require(SHA.fullmatch(value), "invalid artifact digest")
        return value

    result = {"broker": digest(JAR)}
    for package in (ASSISTANT, service.APP):
        paths = device.shell("pm path --user 0 " + package).strip().splitlines()
        require(len(paths) == 1 and paths[0].startswith("package:/") and paths[0].endswith(".apk"),
                "expected one APK per package")
        result[package] = digest(paths[0][8:])
    return result


class Directory:
    def __init__(self, device, report):
        self.device, self.report = device, report
        self.ids = set()
        self.primary = None
        self.pid = broker_pid(device)
        # Verify a fresh store before any work. A compatible older JAR may create
        # an agent_control task on the first read.
        device.shell(f'cd {RUNTIME}/tasks && entries="$(ls -A)" && [ -z "$entries" ]')
        require("state" in self.control("ota/status"), "missing broker health")
        report["brokerPid"] = self.pid
        self.report["artifacts"] = artifacts(device)
        self.require_uninitialized()
        result = self.read()
        require(result["data"] == [] and not result.get("liveOrder"), "fresh empty conversation store required")
        self.assistant = device.shell("pidof " + ASSISTANT).strip()
        require(self.assistant.isdigit(), "assistant process not found")
        report["assistantPid"] = int(self.assistant)

    def control(self, action, **args):
        body = base64.b64encode(service.encode(dict(action=action, **args))).decode()
        raw = self.device.shell(f"CLASSPATH={JAR} app_process /system/bin "
                                "'org.agentos.lab.LivePolicyActions$Client' " + body)
        reply = json.loads(raw)
        require(reply.get("ok") is True, action + " failed")
        return reply["result"]

    def check(self):
        require(broker_pid(self.device) == self.pid and
                self.device.shell("pidof " + ASSISTANT).strip() == self.assistant,
                "broker or assistant changed process")
        if self.primary is not None:
            require(self.management("mainThread/get")["threadId"] == self.primary, "primary was changed")

    def management(self, operation, **args):
        return provider(self.device, ASSISTANT + ".open-access", "manageAssistant", dict(operation=operation, **args))

    def require_uninitialized(self):
        # mainThread/get also returns null for a stale archived selection. Reject
        # that case without reading preferences or session IDs into the report.
        prefs = f"/data/user/0/{ASSISTANT}/shared_prefs/agent-settings.xml"
        self.device.shell(f"""if [ -e {prefs} ]; then
  [ ! -L {prefs} ] && [ -f {prefs} ] || exit 83
  grep -qE 'name="main-thread">[^<]+' {prefs}
  [ "$?" = 1 ] || exit 83
fi""")
        require(self.management("mainThread/get")["threadId"] in (None, ""), "main conversation already set")

    def establish_main(self):
        native, visible, proof = self.observe()
        require(len(self.ids) == 3 and visible == [0, 1, 2] and proof is None, "unexpected initial order")
        self.device.guard()
        self.require_uninitialized()
        # Take the last baseline row so promotion to first position is observable.
        selected = native[-1]
        require(selected in self.ids and self.primary is None, "foreign or repeated main selection")
        require(self.management("mainThread/set", threadId=selected)["threadId"] == selected,
                "test main selection failed")
        self.primary = selected
        self.check()
        self.report["testMainConfirmed"] = True

    def create(self):
        title = "LiveOS order " + str(len(self.ids) + 1)
        row = self.control("sessions/create", title=title)
        require(row["created"] is True and row["queued"] is False and row.get("titleLocked") is True
                and row["title"] == title and UUID.fullmatch(row["sessionId"]) and row["sessionId"] not in self.ids,
                "expected distinct empty local conversation")
        self.ids.add(row["sessionId"])
        self.report["emptySessionsCreated"] = len(self.ids)

    def read(self):
        return self.management("threads/list")

    def observe(self):
        # Independently re-read the broker's native order after the real Assistant read.
        # Thread IDs, names and content are never copied into the report or shell arguments.
        visible = self.read()
        raw = json.loads(self.device.shell(f"cat {RUNTIME}/agent-view/threads.json"))
        base = [row["id"] for row in raw["data"]]
        actual = [row["id"] for row in visible["data"]]
        require(len(base) == len(actual) == len(self.ids) and set(base) == set(actual) == self.ids,
                "lost, duplicated or foreign conversation")
        require(visible["source"] == raw["source"] == "app-server", "different thread list source")
        originals = {row["id"]: row for row in raw["data"]}
        require(all(row == originals[row["id"]] for row in visible["data"]), "thread content was changed")
        self.check()
        return base, [base.index(t) for t in actual], visible.get("liveOrder")


class Linked:
    def __init__(self, device, pid, report, topic):
        self.device, self.pid, self.report, self.topic = device, pid, report, topic
        self.owned = set()

    def call(self, op, base=None, source=None, reject=None):
        body = dict(targets=TARGETS)
        if base is not None:
            body.update(base=base["revision"], activation=base["activation"])
        if source is not None:
            body["source"] = source
            if op == "apply":
                self.owned.add(service.sha(source.encode()))
        row = provider(self.device, service.APP + ".systemcode", op, body, reject)
        if reject:
            self.report["steps"].append(dict(operation=op, rejected=reject))
            return
        require(row["process"] == self.pid, "TakuAgent process changed")
        if op not in ("probe", "snapshot"):
            require(set(row["targets"]) == set(TARGETS) and len(row["targets"]) == 2 and
                    re.fullmatch("builtin|[0-9a-f]{64}", row["revision"]) and UUID.fullmatch(row["activation"]),
                    "invalid group receipt")
        return row

    def cleanup(self):
        if self.owned:
            row = self.call("read")
            if row["active"]:
                require(service.sha(row["source"].encode()) in self.owned, "refusing foreign reset")
                require(not self.call("reset", row)["active"], "group cleanup failed")
                self.report["cleanupReset"] = True

    def verify(self, stage, directory, receipt, native, indices, writer):
        base, actual, used = directory.observe()
        require(base == native and actual == indices, stage + " actual Assistant order")
        current = self.call("read")
        require(all(current[k] == receipt[k] for k in ("revision", "activation", "active", "rollbacks")),
                stage + " unexpected revision")
        if current["active"]:
            require(used == {k: current[k] for k in ("revision", "activation")}, stage + " wrong Assistant receipt")
            require(current["verified"] and current["commit"] > 0 and current["output"] == current["effective"],
                    stage + " unverified combined decision")
        else:
            require(used is None and not current["source"], stage + " custom code remains")
        require(current["effective"] == {DATA: {"choices": {self.topic: writer}}, ORDER: {"order": indices}},
                stage + " inconsistent decisions")
        fields = ("revision", "activation", "active", "rollbacks", "commit")
        self.report["steps"].append(dict(stage=stage, **{k: current[k] for k in fields},
                                         actualOrder=actual, actualWriter=writer, liveOrder=used))
        print(stage, actual, writer, flush=True)
        return current


def program(nonce, trial):
    # A reverses the actual list. B rotates it, but fails only after a fourth
    # session appears. That invalid result must also retire B's valid data choice.
    order = "ids.length>3?[-1]:ids.slice(-1).concat(ids.slice(0,-1))" if trial else "ids.reverse()"
    writer = "app" if trial else "broker"
    return (f"/*cross-{nonce}*/" + 'facts=>{const ids=facts["assistant.threadOrder"].items.map(x=>x.id);'
            'const topics=Object.keys(facts["livedata.resolve"].conflicts);'
            f'const choices=Object.fromEntries(topics.map(k=>[k,"{writer}"]));'
            'return {"assistant.threadOrder":{order:' + order + '},"livedata.resolve":{choices}}}')


def exercise(group, directory):
    for _ in range(3):
        directory.create()
    directory.establish_main()
    native, visible, proof = directory.observe()
    require(visible == [0, 1, 2] and proof is None, "baseline must match native order")
    facts = group.call("snapshot")["facts"]
    require(set(facts) == set(TARGETS) and set(facts[DATA]["conflicts"]) == {group.topic} and
            [item["id"] for item in facts[ORDER]["items"]] == visible, "inconsistent owner snapshot")
    require([item["main"] for item in facts[ORDER]["items"]] == [t == directory.primary for t in native],
            "thread owner saw a different primary")
    initial = group.verify("builtin", directory, group.call("read"), native, visible, "app")
    nonce = secrets.token_hex(9)
    a, b = program(nonce, False), program(nonce, True)
    probe = group.call("probe", initial, a)
    require(probe["trialOnly"] and probe["output"][ORDER]["order"] == [2, 1, 0], "incorrect preview")
    group.verify("preview-only", directory, initial, native, visible, "app")
    first = group.call("apply", initial, a)
    first = group.verify("A", directory, first, native, [2, 1, 0], "broker")
    second = group.call("apply", first, b)
    require(first["revision"] != second["revision"] and first["activation"] != second["activation"],
            "B did not replace A")
    second = group.verify("B", directory, second, native, [2, 0, 1], "app")
    # Reject a third candidate before it can consume A's rollback slot. Its data half
    # is valid and would otherwise change the currently effective choice.
    invalid = a.replace("order:ids.reverse()", "order:[-1]")
    require(invalid != a, "invalid fixture unchanged")
    group.call("apply", second, invalid, reject="INVALID_THREAD_ORDER")
    group.verify("bad-candidate-rejected", directory, second, native, [2, 0, 1], "app")
    directory.create()
    extended, effect, used = directory.observe()
    require([key for key in extended if key in native] == native, "fourth thread replaced an existing order")
    require((used is None and effect == [0, 1, 2, 3]) or
            (used and used["revision"] == first["revision"] and effect == [3, 2, 1, 0]),
            "invalid generation was used after failure")
    group.report["faultOrder"] = effect

    def recovered():
        row = group.call("read")
        if row["verified"] and row["revision"] == first["revision"]:
            return row

    current = service.wait_for(recovered, "joint rollback")
    require(current["rollbacks"] == second["rollbacks"] + 1 and current["source"] == a and
            current["activation"] not in (first["activation"], second["activation"]), "wrong recovered generation")
    if used is not None:
        require(used["activation"] == current["activation"], "old activation answered new input")
    current = group.verify("recovered-A", directory, current, extended, [3, 2, 1, 0], "broker")
    group.call("reset", first, reject="STALE_ACTIVATION")
    group.verify("stale-rejected", directory, current, extended, [3, 2, 1, 0], "broker")
    restored = group.call("undo", current)
    require(not restored["active"] and restored["activation"] != current["activation"], "undo did not restore native")
    group.verify("undo", directory, restored, extended, [0, 1, 2, 3], "app")


def restart_consumer(group, directory):
    """A separate maintenance drill. Only the disposable Assistant may be stopped."""
    device = directory.device
    baseline, order, proof = directory.observe()
    require(order == list(range(4)) and proof is None, "expected clean pre-restart directory")
    current = group.call("apply", group.call("read"), program(secrets.token_hex(9), False))
    group.verify("before-consumer-loss", directory, current, baseline, [3, 2, 1, 0], "broker")
    directory.check()
    device.guard()
    device.shell("am force-stop --user 0 " + ASSISTANT)

    def unavailable():
        state = group.call("read")
        return state if not state["verified"] and not state["available"] else None

    lost = service.wait_for(unavailable, "provider disconnect")
    require(lost["error"] == "ASSISTANT_NOT_READY" and not lost.get("effective") and
            not lost.get("output") and lost["revision"] == current["revision"], "stale decision")
    require(directory.management("mainThread/get")["threadId"] == directory.primary, "lost main thread")
    new_pid = device.shell("pidof " + ASSISTANT).strip()
    require(new_pid.isdigit() and new_pid != directory.assistant, "consumer did not restart")
    directory.assistant = new_pid
    group.report["restartedAssistantPid"] = int(new_pid)
    group.verify("consumer-reconnected", directory, current, baseline, [3, 2, 1, 0], "broker")
    restored = group.call("undo", current)
    group.verify("undo-after-consumer-restart", directory, restored, baseline, order, "app")


def run(args, report):
    device = service.Device(args.serial, args.avd_name, args.disposable, 0)
    require(device.shell("getprop ro.build.version.sdk").strip() == "37", "Android 17 AVD required")
    directory = Directory(device, report)
    trial = service.Trial(device, DATA, report.setdefault("data", {}))
    require(len({trial.pid, directory.pid, int(directory.assistant)}) == 3, "three independent processes required")
    report["agentPid"] = trial.pid
    report["steps"] = []
    group = Linked(device, trial.pid, report, args.topic)
    require(not group.call("status")["active"], "linked program already active")
    fixture = service.BrokerFixture(trial, args.topic)
    require(trial.call("read")["effective"] == {"choices": {}}, "unrelated conflict at entry")
    try:
        fixture.conflict(fixture.entry["at"] - 1, 0)
        exercise(group, directory)
        if args.consumer_restart:
            restart_consumer(group, directory)
    finally:
        try:
            group.cleanup()
        finally:
            fixture.cleanup()
    trial.check_pid()
    directory.check()
    report["mainPreserved"] = True
    require("state" in directory.control("ota/status"), "lost broker health")
    device.guard()
    require(report["artifacts"] == artifacts(device), "host changed during verification")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd-name", required=True)
    parser.add_argument("--disposable", action="store_true", required=True)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--topic", default="feed.cards")
    parser.add_argument("--consumer-restart", action="store_true",
                        help="also force-stop Assistant on this disposable emulator to test isolation")
    args = parser.parse_args()
    result = dict(passed=False, scope="AVD, real Assistant list and linked data, no model or UI")
    with args.output.open("x") as file:
        try:
            run(args, result)
            result["passed"] = True
        except Exception as error:
            result["failure"] = str(error) if isinstance(error, service.Failure) else type(error).__name__
            raise SystemExit(result["failure"]) from None
        finally:
            json.dump(result, file, indent=2)
            file.write("\n")
    print("PASS", args.output)


if __name__ == "__main__":
    main()

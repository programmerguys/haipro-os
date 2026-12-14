#!/usr/bin/env python3
"""Exercise real ACP preparation and isolated system code on one explicitly disposable emulator."""
import argparse
import base64
import json
from pathlib import Path
import re
import secrets
import select
import shlex
import subprocess
import time


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def subscription(adb, get, call, initial, report, args):
    """Exercise the actual NativeBridge stream and an advisory client on one unchanged device."""
    report["scope"] = "production TaskBroker subscription alongside independent test calls, no model"
    report["events"] = []
    pid = get("shell", "cat /data/local/agentos/runtime/broker.pid")
    require(pid.isdigit() and int(pid) > 1, "BROKER_UNAVAILABLE")
    require(get("shell", f"tr '\\000' ' ' </proc/{pid}/cmdline") ==
            "app_process /system/bin org.agentos.lab.TaskBroker", "UNEXPECTED_BROKER")
    require(get("shell", f"tr '\\000' '\\n' </proc/{pid}/environ | grep '^CLASSPATH='") ==
            "CLASSPATH=/data/local/tmp/task-broker.jar", "EXPECTED_DISPOSABLE_JAR")

    def control(action, **values):
        body = base64.b64encode(json.dumps(dict(action=action, **values)).encode()).decode()
        result = json.loads(get("shell", "CLASSPATH=/data/local/tmp/task-broker.jar app_process /system/bin "
                               "'org.agentos.lab.LivePolicyActions$Client' " + body))
        require(result.get("ok"), "BROKER_CONTROL_FAILED " + action)
        return result["result"]

    require("state" in control("ota/status"), "BROKER_HEALTH")
    created = control("sessions/create", title="LiveOS Test")
    session = created["sessionId"]
    require(created["created"] and not created["queued"] and created.get("titleLocked")
            and re.fullmatch("[a-f0-9-]{36}", session), "EMPTY_SESSION_REQUIRED")
    command = ("CLASSPATH=/data/local/tmp/session-dex.jar:/data/local/tmp/task-broker.jar app_process "
               f"/system/bin org.agentos.lab.BrokerSessionProbe --disposable-avd {pid} {session}")
    worker = subprocess.Popen(adb + ["shell", "-T", command], stdout=subprocess.PIPE, text=True)

    def step(i, revision=None, skill=None):
        name = f"LiveOS Turn {i}" if i else "LiveOS Test"
        if i:
            response = control("sessions/rename", title=name, sessionId=session)
            require(response["title"] == name and response["sessionId"] == session, "RENAME_FAILED")
        require(select.select([worker.stdout], [], [], 20)[0], "SUBSCRIPTION_TIMEOUT")
        line = worker.stdout.readline()
        require(line.startswith("{"), "SUBSCRIPTION_CLOSED")
        event = json.loads(line)
        report["events"].append(event)
        start = report["events"][0]
        require(event["epoch"] == start["epoch"] and event["seq"] == start["seq"] + i and
                event["connectionPid"] == start["connectionPid"] and event["brokerPid"] == int(pid)
                and event["title"] == name, "SUBSCRIPTION_CHANGED")
        expected = {"revision": revision, "output": {"skill": skill}} if revision else None
        require(event["answer"] == expected, "UNEXPECTED_DECISION")

    suffix = " /*" + secrets.token_hex(7) + "*/"
    first = '({skills})=>({skill:skills[0]||null})' + suffix
    second = '({prompt,skills})=>({skill:prompt.endsWith("3")?"invalid":skills[skills.length-1]||null})' + suffix
    try:
        step(0)
        a = call("apply", base=initial["revision"], source=first)["revision"]
        step(1, a, "haipro-live-os")
        b = call("apply", base=a, source=second)["revision"]
        step(2, b, "haipro-fusion")
        step(3)
        deadline = time.monotonic() + 8
        while True:
            state = call("status")
            if state["revision"] == a and state["ready"]:
                break
            require(time.monotonic() < deadline, "NO_RECOVERY")
            time.sleep(.15)
        require(state["rollbacks"] == initial["rollbacks"] + 1, "WRONG_ROLLBACK_COUNT")
        step(4, a, "haipro-live-os")
        require(not call("undo", base=a)["active"], "UNDO_FAILED")
        step(5)
        step(6)
        require(worker.wait(timeout=6) == 0 and get("shell", "cat /data/local/agentos/runtime/broker.pid") == pid
                and "state" in control("ota/status"), "LOST_BROKER")
        report["passed"] = True
    finally:
        if worker.poll() is None:
            worker.terminate()
        with args.output.open("x") as file:
            json.dump(report, file, ensure_ascii=False, indent=2)
    print("PASS", len(report["events"]), "subscription events", args.output)


def run(args):
    require(args.disposable and re.fullmatch(r"emulator-[0-9]+", args.serial), "EMULATOR_ONLY")
    adb = ["adb", "-s", args.serial]

    def get(*cmd):
        return subprocess.check_output(adb + list(cmd), timeout=25, text=True).strip()

    require(get("emu", "avd", "name").splitlines()[0] == args.avd_name, "WRONG_AVD")
    require(get("shell", "getprop ro.kernel.qemu;getprop ro.hardware;am get-current-user;getenforce;id -u") ==
            "1\nranchu\n0\nEnforcing\n0", "WRONG_ENV")
    require(not args.output.exists(), "OUTPUT_EXISTS")
    report = {"passed": False, "scope": "emulator ACP input, temporary skill catalog, test subscription",
              "provider": [], "turns": []}
    files = ("session-dex.jar",) if args.subscription else ("probe-dex.jar", "liveos-broker-skills.apk")
    for name in ("task-broker.jar", *files):
        report[name] = get("shell", "sha256sum /data/local/tmp/" + name).split()[0]
    target = "agy.skillHint"
    app = "org.agentos.agent"
    info = get("shell", "pm path " + app).splitlines()[0]
    require(info.startswith("package:") and info.endswith("/base.apk"), "UNKNOWN_PACKAGE")
    report["apk"] = get("shell", "sha256sum " + shlex.quote(info[8:])).split()[0]

    def call(op, **params):
        body = json.dumps(dict(target=target, **params), ensure_ascii=False, separators=(",", ":"))
        raw = get("shell", f"content call --uri content://{app}.systemcode --method {op} --arg " + shlex.quote(body))
        require("result=" in raw, "NO_PROVIDER")
        reply = json.JSONDecoder().raw_decode(raw.split("result=", 1)[1])[0]
        require(reply.get("ok") is True, op + " " + str(reply.get("code", "UNKNOWN")))
        result = reply["result"]
        require(result["process"] == report.setdefault("owner", result["process"]), "OWNER_CHANGED")
        require(result["target"] == target and result["verified"] is False and result["mode"] == "perRequest",
                "FALSE_RECEIPT")
        report["provider"].append(dict(op=op, **{k: result[k] for k in
                                    ("ready", "revision", "evaluations", "rollbacks", "rollbackReason")}))
        return result

    initial = call("status")
    require(not initial["active"] and not initial["ready"], "ACTIVE_PROGRAM")
    if args.subscription:
        return subscription(adb, get, call, initial, report, args)
    token = secrets.token_hex(7)
    a, b = "haipro-live-os", "haipro-fusion"
    text = "请修改系统交互"
    fail = "验收受控恢复"
    code_a = f'({{prompt,skills,builtin}})=>({{skill:prompt.includes("系统")&&skills.includes("{a}")?"{a}":builtin}}) /*{token}*/'
    code_b = f'({{prompt,skills,builtin}})=>({{skill:prompt==="{fail}"?"missing":skills.includes("{b}")?"{b}":builtin}}) /*{token}*/'
    cmd = ("CLASSPATH=/data/local/tmp/probe-dex.jar:/data/local/tmp/task-broker.jar "
           "app_process /system/bin org.agentos.lab.BrokerTurnProbe --disposable-avd")
    worker = subprocess.Popen(adb + ["shell", "-T", cmd], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)

    def turn(label, expected, rev=None, prompt=text, selected=None, **options):
        worker.stdin.write(json.dumps(dict(prompt=prompt, selected=selected, **options), ensure_ascii=False) + "\n")
        worker.stdin.flush()
        require(select.select([worker.stdout], [], [], 15)[0], "PROBE_TIMEOUT")
        line = worker.stdout.readline()
        require(line.startswith("{"), "NO_PROBE_RESULT")
        result = json.loads(line)
        report["turns"].append(dict(stage=label, **result))
        require(result["ok"] and result["pid"] == report.setdefault("probePid", result["pid"]) and
                result["epoch"] == report.setdefault("epoch", result["epoch"]) and
                result["seq"] == len(report["turns"]), "STREAM_CHANGED")
        require(result["promptSkill"] == expected and result["revision"] == rev and
                result["origin"] == ("selected" if selected else "program" if rev else "builtin"), label)
        return result["blocksSha256"]

    try:
        baseline = turn("builtin", None)
        turn("builtin-app", "taku-app-development", prompt="开发一个打卡 App")
        first = call("apply", base=initial["revision"], source=code_a)
        require(first["ready"] and not first["evaluations"], "NOT_READY")
        ra = first["revision"]
        old = turn("A", a, ra)
        require(old != baseline, "UNCHANGED")
        turn("A-other", None, ra, prompt="打开天气")
        turn("explicit", b, selected=b)
        turn("other-conversation", None, other=True)
        turn("background-wake", None, wake=True)
        require(call("status")["evaluations"] == 2, "UNRELATED_TURN_WAS_ROUTED")
        second = call("apply", base=ra, source=code_b)
        rb = second["revision"]
        require(ra != rb and second["ready"], "NO_SWITCH")
        require(turn("B", b, rb) != old, "SAME_BLOCK")
        turn("invalid-result", None, prompt=fail)
        deadline = time.monotonic() + 8
        while True:
            state = call("status")
            if state["revision"] == ra and state["ready"]:
                break
            require(time.monotonic() < deadline, "NO_ROLLBACK")
            time.sleep(.2)
        require(state["rollbacks"] == initial["rollbacks"] + 1, "WRONG_ROLLBACK_COUNT")
        require(turn("automatic-A", a, ra) == old, "OLD_OUTPUT_CHANGED")
        restored = call("undo", base=ra)
        require(not restored["ready"] and not restored["active"], "UNDO_FAILED")
        require(turn("restored", None) == baseline, "WRONG_BUILTIN")
        again = call("apply", base=restored["revision"], source=code_a)
        require(turn("rebound", a, again["revision"]) == old, "REBIND_FAILED")
        call("reset", base=again["revision"])
        require(turn("reset", None) == baseline, "RESET_FAILED")
        report["passed"] = True
    finally:
        worker.stdin.close()
        try:
            require(worker.wait(timeout=8) == 0, "PROBE_FAILED")
        finally:
            if worker.poll() is None:
                worker.terminate()
            with args.output.open("x") as file:
                json.dump(report, file, ensure_ascii=False, indent=2)
    print("PASS", len(report["turns"]), "turns", args.output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--subscription", action="store_true")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd-name", required=True)
    parser.add_argument("--disposable", action="store_true")
    parser.add_argument("--output", required=True, type=Path)
    run(parser.parse_args())

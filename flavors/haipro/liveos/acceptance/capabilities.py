#!/usr/bin/env python3
"""Verify the Android-facing capability lifecycle against a dedicated owner AVD only."""
import argparse
import json
import re
import shlex
import subprocess
import uuid


def check(value, why):
    if not value:
        raise AssertionError(why)


def device(serial, avd):
    check(re.fullmatch('emulator-[0-9]+', serial), "only a named lab emulator is supported")

    def adb(*argv):
        return subprocess.check_output(["adb", "-s", serial, *argv], text=True, timeout=45).strip()

    check(adb("emu", "avd", "name").splitlines()[0] == avd and adb("shell", "am get-current-user") == "0", "wrong AVD or user")

    def call(method, *, expect=None, **args):
        request = json.dumps(args, separators=(",", ":"))
        output = adb("shell", "content call --uri content://org.agentos.assistant.open-access --method livecap/" +
                     shlex.quote(method) + " --arg " + shlex.quote(request))
        check("result=" in output, "Open Access returned no result. Check package installation and broker readiness.")
        status = json.loads(output.split("result=", 1)[1].removesuffix("}]"))
        if status.get("ok") and "resultUri" in status:
            uri = status["resultUri"]
            check(re.fullmatch(r"content://org\.agentos\.assistant\.open-access/result/[0-9a-f-]{36}", uri),
                  "unexpected result provider")
            status = json.loads(adb("shell", "content read --uri " + shlex.quote(uri)))
        check(status.get("ok") and "result" in status, status.get("code", "provider call failed"))
        result = status["result"]
        if expect:
            check(not result["ok"] and result["code"] == expect, "expected " + expect)
        else:
            check(result["ok"], result.get("code", "failed"))
        return result

    return call


def run(call):
    start = call("status")
    name = "verify." + uuid.uuid4().hex[:10]
    definition = {"schema":"haipro.live-capability/1","abi":1,"capId":name,"targets":{"type":"task","arity":1},
                  "steps":[{"id":"view","kind":"project","show":"elapsed"}]}
    plan = call("plan", scope="type", requestId=name+"-plan", expectedRootRev=start["rootRev"], definition=definition)
    proposal = dict(planId=plan["planId"], planDigest=plan["planDigest"])
    check(call("preview", **proposal)["effectCount"] == 0, "preview")
    check(start == call("status"), "preview mutated graph")
    req = dict(requestId=name+"-apply", expectedRootRev=start["rootRev"], **proposal)
    receipt = call("apply", **req)
    check(call("apply", **req)["operationId"] == receipt["operationId"], "duplicate")
    check(call("receipt", requestId=req["requestId"])["operationId"] == receipt["operationId"], "receipt")
    call("disable", requestId=name+"-stale", expectedRootRev=start["rootRev"], capId=name, expect="REV_CONFLICT")
    call("enable", requestId=req["requestId"], expectedRootRev=start["rootRev"], capId=name, expect="IDEMPOTENCY_CONFLICT")
    check(call("state",capId=name)["enabled"], "state")
    current = call("disable",requestId=name+"-off",expectedRootRev=receipt["rootRev"],capId=name)
    check(not call("inspect",capId=name)["enabled"], "disabled")
    root=call("undo",requestId=name+"-restore",expectedRootRev=current["rootRev"],capId=name)
    check(call("state",capId=name)["enabled"], "undo did not restore")
    check(call("export",capId=name)["definition"] == definition,"export")
    call("undo",requestId=name+"-cleanup",expectedRootRev=root["rootRev"],capId=name,targetRev="absent")
    end=call("status")
    check(end["active"] == start["active"], "unrelated state changed")
    print(json.dumps(dict(before=start["seq"],after=end["seq"],activeRestored=True,duplicateExecution=False)))


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    args=parser.parse_args()
    run(device(args.serial,args.avd))

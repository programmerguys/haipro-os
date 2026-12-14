#!/usr/bin/env python3
"""Exercise real signed modules on an explicitly selected, isolated emulator.

No APK installation, slot resets or test access on physical hardware. Use a disposable clone.
This reports the app's frame acknowledgement, not the panel scanout or a language-model latency.
"""
import argparse
import json
import math
import pathlib
import re
import shlex
import subprocess
import time


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


class TestDevice:
    def __init__(self, serial):
        require(re.fullmatch("emulator-[0-9]+", serial), "supply a disposable emulator serial")
        self.serial = serial
        self.guard()

    def guard(self):
        state = self.shell("getprop ro.kernel.qemu; am get-current-user; getenforce")
        require(state.splitlines() == ["1", "0", "Enforcing"], "isolated emulator required")
        routes = self.shell("ip route show table all")
        require(not any(r.startswith("default") and "dev dummy0 " not in r
                        for r in routes.splitlines()), "remove the test clone's network routes")

    def shell(self, command):
        return subprocess.check_output(["adb", "-s", self.serial, "shell", command],
                                       text=True, timeout=35).strip()

    def call(self, op, provider="regions", expect_error=None, **arguments):
        body = json.dumps(arguments, ensure_ascii=False, separators=(",", ":"))
        raw = self.shell("content call --uri content://org.agentos.agent." + provider +
                         " --method " + shlex.quote(op) + " --arg " + shlex.quote(body))
        require("result=" in raw, "provider unavailable")
        message, _ = json.JSONDecoder().raw_decode(raw.split("result=", 1)[1])
        if expect_error:
            require(not message["ok"] and message["code"] == expect_error, "expected " + expect_error)
            return
        require(message["ok"], op + " failed (" + message.get("code", "UNKNOWN") + ")")
        return message["result"]

    def await_mount(self, target):
        stop = time.monotonic() + 12
        while time.monotonic() < stop:
            result = self.call("status", target=target)
            if result["visible"] and result["width"] > 0:
                return result
            time.sleep(.1)
        raise RuntimeError("unlock the disposable emulator and leave Home unobscured")


def test(device, count, output):
    home = device.call("status", "home")
    require(home["mode"] == "single" and home["foreground"] and not home["sheet"] and
            not home["current"] and not home["reserved"], "start from idle single Home")
    target = device.call("allocate")["target"]
    require(re.fullmatch(r"cap\.[a-z][a-z0-9_-]{0,47}", target), "unsafe allocation")
    device.call("open", target=target)
    slot = device.await_mount(target)
    require(not slot["active"] and slot["revision"] == "builtin", "target already in use")
    print("Temporary capability", target, flush=True)
    # Visible fixture and exported module share the same computation. Only the fixture is edited.
    render = """i=>({height:96,nodes:[
      {id:'surface',kind:'rect',x:0,y:0,w:i.width,h:96,color:'#F9FBFF',r:18},
      {id:'metric',kind:'text',x:28,y:56,text:String(i.modules.transform({n:6})),size:28,color:'#102055'}
    ],hits:[{id:'test',label:'Preview',x:0,y:0,w:110,h:90}],
    state:{v:(i.state.v||0)+(i.event?1:0)}})"""
    source = "a=>a.n*2"
    current = device.call("apply", target=target, base="builtin", title="Isolated update test",
                          source=render, modules={"transform": source}, tools={"transform": "fixture"},
                          tests=["test"])
    require(current["verified"] and current["state"] == {"v": 0}, "trial changed live data")
    rows = []
    version = current["revision"]
    try:
        current = device.call("verify", target=target)
        for index in range(count):
            fn = "a=>a.n*3" if index % 2 == 0 else source
            changed = device.call("patch", target=target, base=version, modules={"transform": fn})
            version = changed["revision"]
            require(changed["verified"] and changed["texts"] == [str(18 if index % 2 == 0 else 12)],
                    "unverified or stale program")
            for key in ("instance", "process", "events", "state"):
                require(changed[key] == current[key], "unexpected " + key)
            stamp = changed["lastChange"]
            require(stamp["revision"] == version and stamp["frameAckNs"] == changed["frameNs"],
                    "missing matching frame acknowledgement")
            require(stamp["requestNs"] <= stamp["preparedNs"] <= stamp["frameAckNs"]
                    <= stamp["acceptedNs"], "inconsistent timing data")
            rows.append(dict(stamp, recorded=changed["nodeRecords"] - current["nodeRecords"],
                             replayed=changed["nodeReplays"] - current["nodeReplays"]))
            current = changed
        device.call("patch", target=target, base="builtin", modules={"transform": source},
                    expect_error="STALE_REVISION")
        device.call("collapse", "home", id="region:" + target)
        require(not device.call("status", target=target)["visible"], "expected detached view")
        detached = device.call("invoke", target=target, base=version, tool="transform", args={"n": 9})
        require(detached["value"] == 18, "tool did not reuse the signed module")
        device.call("open", target=target)
        device.await_mount(target)
        require(device.call("verify", target=target)["verified"], "reopen failed")
        times = sorted((r["frameAckNs"] - r["requestNs"]) / 1e6 for r in rows)
        output.write_text(json.dumps({"scope": "emulator request to settled frame ack",
            "samples": rows, "p50ms": times[math.ceil(count * .50)-1],
            "p95ms": times[math.ceil(count * .95)-1]}, indent=2))
    finally:
        # The probe has multiple revisions. Undo can only select the previous version.
        # Never rewrite or erase the slot journal, which belongs to the disposable clone.
        status = device.call("status", "home")
        if status["current"] == "region:" + target:
            device.call("collapse", "home", id=status["current"], revision=status["revision"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial")
    parser.add_argument("output", type=pathlib.Path)
    parser.add_argument("--count", type=int, default=20)
    opt = parser.parse_args()
    require(2 <= opt.count <= 200 and opt.count % 2 == 0, "supply an even count in [2,200]")
    require(not opt.output.exists(), "choose an unused output path")
    test(TestDevice(opt.serial), opt.count, opt.output)

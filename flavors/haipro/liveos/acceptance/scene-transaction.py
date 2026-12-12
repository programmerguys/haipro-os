#!/usr/bin/env python3
"""Run only on a disposable, empty Android emulator. No production device or account."""
import argparse
import json
import re
import shlex
import subprocess
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", args.serial):
        parser.error("an explicit isolated emulator is required")

    def adb(*argv):
        return subprocess.check_output(["adb", "-s", args.serial, *argv], text=True, timeout=30).strip()

    if adb("emu", "avd", "name").splitlines()[0] != args.avd or adb("shell", "am get-current-user") != "0":
        parser.error("unexpected AVD or user")

    def call(method, **body):
        request = json.dumps(body, separators=(",", ":"))
        text = adb("shell", "content call --uri content://org.agentos.assistant.open-access --method " +
                   method + " --arg " + shlex.quote(request))
        envelope = json.loads(text.split("result=", 1)[1].removesuffix("}]"))
        if not envelope["ok"]:
            raise RuntimeError(envelope.get("code", "provider failed"))
        return envelope["result"]

    def expect(ok, condition):
        if not ok:
            raise RuntimeError(condition)

    expect(call("livedata/status")["topics"] == 0 and not call("livemorph/status").get("active"), "AVD must start empty")
    prefix = "test." + uuid.uuid4().hex[:10] + "."
    topics = []
    owned = None
    try:
        for n in range(63):
            key = prefix + str(n)
            topics.append(key)
            expect(call("livedata/set", topic=key, value=n, ttlMs=3600000)["ok"], "prepare")
        before = call("livedata/status")
        rejected = call("livemorph/trigger", scene="custom", title=prefix, context={"part": 1}, island=False)
        after = call("livedata/status")
        expect(not rejected["ok"] and rejected["livedata"]["code"] == "TOO_MANY_TOPICS", "failure reason")
        expect(before["seq"] == after["seq"] and after["topics"] == 63, "rejected scene advanced")
        expect(not call("livemorph/status").get("active"), "ghost active scene")
        expect(set(call("livedata/list")["topics"]) == set(topics), "orphaned topic")
        expect(call("livedata/clear", topic=topics[-1])["ok"], "free slot")
        topics.pop()
        revision = call("livedata/status")["seq"]
        accepted = call("livemorph/trigger", scene="custom", title=prefix, context={"part": 2}, island=False)
        owned = {k: accepted["active"][k] for k in ("sceneId", "generation")}
        expect(call("livedata/status")["seq"] == revision + 1, "multi-write scene")
        values = call("livedata/list")["topics"]
        expect(len(values) == 64 and values["morph.context"]["value"]["part"] == 2, "incomplete scene")
        expect(values["morph.scene"]["value"]["sceneId"] == owned["sceneId"], "different generation")
        print(json.dumps({"before": before["seq"], "afterRejected": after["seq"], "reason": rejected["livedata"]["code"],
                          "acceptedTopics": len(values), "generation": owned["generation"]}), flush=True)
    finally:
        if owned:
            call("livemorph/clear", **owned)
        for key in topics:
            call("livedata/clear", topic=key)
    expect(call("livedata/status")["topics"] == 0, "cleanup")
    print("scene-transaction passed, AVD bus empty")


if __name__ == "__main__":
    main()

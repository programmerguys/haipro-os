#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Check joint notification and live-data code updates on a fresh, disposable userdebug AVD.

Keep adbd running as root. Only cmd notification runs as shell (su 2000).
The installed app must already have a persistent local topic and no broker file.
"""
import argparse
import json
from pathlib import Path
import re
import shlex
import time
import uuid

from verify import (APP, COMPONENT, DATA, NOTIFICATIONS, BrokerFixture, Device, Failure,
                    Trial, encode, granted, listener, require, sha, wait_for)


TARGETS = [NOTIFICATIONS, DATA]


class GroupDevice(Device):
    """Retain the emulator, user, SELinux and root guards for every operation."""

    def shell(self, command, data=b""):
        if command.startswith("cmd notification "):
            # Android assigns shell's posting package and channel to UID 2000.
            command = "su 2000 /system/bin/" + command
        return super().shell(command, data)


def expected(topic, count, changed):
    # Swapping within the first two preserves membership on the shade's first page.
    require(2 <= count <= 200, "unexpected notification count")
    ids = list(range(count))
    if changed:
        ids[0], ids[1] = ids[1], ids[0]
    return {NOTIFICATIONS: {"order": ids}, DATA: {"choices": {topic: "broker" if changed else "app"}}}


def function(nonce, changed, fail_after=None):
    # The B failure requires a new, real notification. Its notification permutation is
    # valid, but the data decision is invalid. Neither member may keep the bad generation.
    swap = "if(ids.length>=2){[ids[0],ids[1]]=[ids[1],ids[0]];}" if changed else ""
    writer = '"broker"' if changed else '"app"'
    if fail_after is not None:
        writer = f'ids.length>{fail_after}?"invalid":{writer}'
    return (f"/*group-{nonce}*/" + 'facts=>{const ids=facts["notifications.order"].items.map(x=>x.id);'
            + swap + 'const keys=Object.keys(facts["livedata.resolve"].conflicts);'
            + 'const choices=Object.fromEntries(keys.map(k=>[k,' + writer + ']));'
            + 'return {"notifications.order":{order:ids},"livedata.resolve":{choices}}}')


class Group:
    def __init__(self, device, report, pid):
        self.device, self.report, self.pid = device, report, pid
        self.owned = set()

    def call(self, method, base=None, source=None, reject=None):
        body = {"targets": TARGETS}
        if method in ("probe", "apply", "undo", "reset"):
            body.update(base=base["revision"], activation=base["activation"])
        if source is not None:
            body["source"] = source
            if method == "apply":
                self.owned.add(sha(source.encode()))
        raw = self.device.shell(f"content call --user 0 --uri content://{APP}.systemcode --method {method} "
                                "--arg " + shlex.quote(encode(body).decode()))
        require("result=" in raw, "group provider unavailable")
        reply = json.JSONDecoder().raw_decode(raw.split("result=", 1)[1])[0]
        if reject:
            require(reply.get("ok") is False and reply.get("code") == reject, "expected " + reject)
            self.report["steps"].append(dict(operation=method, rejected=reject))
            return
        code = reply.get("code")
        require(reply.get("ok") is True, method + " failed: " +
                (code if isinstance(code, str) and re.fullmatch(r"[A-Z_0-9]{1,64}", code) else "unknown"))
        row = reply["result"]
        require(row.get("process") == self.pid, "group process changed")
        if method not in ("probe", "snapshot"):
            require(sorted(row["targets"]) == sorted(TARGETS), "wrong owner group")
            require(re.fullmatch(r"builtin|[0-9a-f]{64}", row["revision"]), "malformed revision")
            require(isinstance(row["activation"], str) and row["activation"], "missing activation")
        return row

    def log(self, operation, row):
        fields = ("revision", "activation", "active", "available", "verified", "commit", "rollbacks")
        values = row["effective"]
        self.report["steps"].append(dict(operation=operation, **{k: row[k] for k in fields},
                                         actualOrder=values[NOTIFICATIONS]["order"],
                                         actualWriters=sorted(values[DATA]["choices"].values())))
        print(operation, row["revision"][:12], "commit", row["commit"], flush=True)

    def unchanged(self, prior, decision):
        row = self.call("read")
        require(all(row[key] == prior[key] for key in ("activation", "revision", "active", "rollbacks")),
                "rejected request changed the group")
        require(row["effective"] == decision, "rejected request changed an actual decision")
        if row["active"]:
            self.verify(row, decision)
        return row

    @staticmethod
    def verify(row, decision):
        require(row["active"] and row["available"] and row["verified"] and row["commit"] > 0
                and row["output"] == row["effective"] == decision, "joint decision not observed")

    def cleanup(self):
        if not self.owned:
            return
        current = self.call("read")
        if current["active"]:
            require(sha(current["source"].encode()) in self.owned, "foreign program, refusing cleanup")
            reset = self.call("reset", current)
            require(not reset["active"] and not self.call("read")["active"], "group cleanup failed")
            self.report["cleanupReset"] = True


def exercise(group, post, topic, members):
    snapshot = group.call("snapshot")["facts"]
    require(set(snapshot) == set(TARGETS) and set(snapshot[DATA]["conflicts"]) == {topic},
            "missing input or unexpected additional conflict")
    n = len(snapshot[NOTIFICATIONS]["items"])
    native, changed = expected(topic, n, False), expected(topic, n, True)
    before = group.call("read")
    require(before["available"] and not before["active"] and not before["source"] and
            before["effective"] == native, "built-in service decisions not established")
    group.log("initial", before)
    nonce = uuid.uuid4().hex
    healthy = function(nonce, True)
    poison = function(nonce, False, n)
    probe = group.call("probe", before, healthy)
    require(probe["trialOnly"] and probe["output"] == changed, "unexpected probe")
    group.unchanged(before, native)

    first = group.call("apply", before, healthy)
    group.verify(first, changed)
    require(first["revision"] != before["revision"] and first["activation"] != before["activation"],
            "missing first activation")
    group.log("A", first)
    for member in members:
        member.call("status", expect="OWNER_IN_USE")
        member.call("read", expect="OWNER_IN_USE")
    group.call("apply", before, poison, reject="STALE_REVISION")
    group.unchanged(first, changed)

    second = group.call("apply", first, poison)
    group.verify(second, native)
    require(second["revision"] != first["revision"] and second["activation"] != first["activation"]
            and second["commit"] > first["commit"], "missing second activation")
    group.log("B", second)
    # C would change one owner, but its other result is invalid. Neither A's fallback
    # nor B's active implementation may be displaced, even by a failed signed preflight.
    invalid = function(nonce, True, 0)
    for method in ("probe", "apply"):
        group.call(method, second, invalid, reject="LIVEDATA_RESOLUTION_INVALID")
        group.unchanged(second, native)
    group.call("apply", second, healthy.replace("{order:ids}", "{order:[-1]}"), reject="NOTIF_ORDER_INVALID")
    group.unchanged(second, native)

    post()

    def restored():
        row = group.call("read")
        if row["revision"] == first["revision"] and row["verified"]:
            return row

    recovered = wait_for(restored, "both services to return to A")
    count = len(recovered["effective"][NOTIFICATIONS]["order"])
    require(count > n and recovered["rollbacks"] == second["rollbacks"] + 1 and
            recovered["activation"] not in (first["activation"], second["activation"]) and
            recovered["source"] == healthy, "incorrect recovery generation")
    active = expected(topic, count, True)
    group.verify(recovered, active)
    group.log("recovered-A", recovered)
    for member in members:
        member.call("read", expect="OWNER_IN_USE")
    # A -> B -> A has the same digest. An old write must fail on activation alone.
    group.call("reset", first, reject="STALE_ACTIVATION")
    group.unchanged(recovered, active)
    current = group.call("verify")
    group.verify(current, active)
    require(current["revision"] == recovered["revision"] and current["activation"] == recovered["activation"],
            "verification replaced the generation")
    undo = group.call("undo", current)
    require(not undo["active"] and undo["activation"] != current["activation"] and
            undo["effective"] == expected(topic, count, False), "undo left a custom decision")
    built_in = group.unchanged(undo, expected(topic, count, False))
    require(not built_in["source"], "undo left program text")
    group.log("undo", built_in)


def recovery(group, topic, members):
    """Separate maintenance trial. Never count the explicit cold launch as in-process replacement."""
    device = group.device
    notif, data = members
    before = group.call("read")
    require(before["available"] and not before["active"], "group not idle")
    first = group.call("apply", before, function(uuid.uuid4().hex, True))

    def confirm(row, stage):
        size = len(row["effective"][NOTIFICATIONS]["order"])
        group.verify(row, expected(topic, size, True))
        require(row["revision"] == first["revision"], "different signed program")
        group.log(stage, row)

    def ready():
        row = group.call("read")
        return row if row["verified"] else None

    confirm(first, "before-permission-loss")
    device.shell("cmd notification disallow_listener " + COMPONENT)
    wait_for(lambda: not granted(device), "grant removal")
    denied = group.call("read")
    require(not denied["verified"] and not denied.get("effective") and not denied.get("output") and
            not denied["available"] and denied["revision"] == first["revision"], "revoked decision visible")
    group.report["revoked"] = denied["error"]
    device.shell("cmd notification allow_listener " + COMPONENT)
    wait_for(lambda: granted(device), "grant restoration")
    observed = wait_for(ready, "listener recovery")
    confirm(observed, "after-permission-restored")
    require(observed["activation"] == first["activation"], "permission changed program identity")

    device.guard()
    notif.check_pid()
    device.shell("am force-stop --user 0 " + APP)
    device.shell("am start -W --user 0 -n " + APP + "/.home.HomeActivity >/dev/null")
    time.sleep(2)
    pid = int(device.shell("pidof " + APP).strip())
    require(pid != group.pid, "cold launch not established")
    group.report["newPid"] = pid
    notif.pid = data.pid = group.pid = pid
    notif.check_pid()
    loaded = wait_for(ready, "group recovery after cold launch")
    confirm(loaded, "cold")
    require(loaded["activation"] != first["activation"], "old activation survived process change")
    group.call("reset", first, reject="STALE_ACTIVATION")
    for member in members:
        member.call("read", expect="OWNER_IN_USE")
    restored = group.call("undo", loaded)
    require(not restored["active"] and restored["effective"] == expected(
        topic, len(restored["effective"][NOTIFICATIONS]["order"]), False), "both decisions must return to native")
    group.log("undo", restored)


def run(args, report):
    device = GroupDevice(args.serial, args.avd_name, args.disposable, 0)
    require(device.shell("su 2000 /system/bin/id -u").strip() == "2000", "userdebug shell switch required")
    # Keep fixture subjects separate. No single-target write is ever issued.
    notif = Trial(device, NOTIFICATIONS, report.setdefault("notifications", {}))
    data = Trial(device, DATA, report.setdefault("data", {}))
    require(notif.pid == data.pid, "owners do not share one process")
    report.update(process=notif.pid, targets=TARGETS, steps=[])
    group = Group(device, report, notif.pid)
    require(not group.call("status")["active"], "active group at entry")
    fixture = BrokerFixture(data, args.topic)
    require(data.call("read")["effective"] == {"choices": {}}, "an existing broker conflict is present")
    with listener(notif) as post:
        try:
            # Avoid counting a previous, unrelated drill against this host's crash fuse.
            time.sleep(10.2)
            existing = len(notif.call("snapshot")["facts"]["items"])
            require(existing <= 196, "insufficient notification headroom")
            post()
            post()
            wait_for(lambda: len(notif.call("snapshot")["facts"]["items"]) >= existing + 2,
                     "two new notifications")
            fixture.conflict(fixture.entry["at"] - 1, 0)
            if args.cold:
                recovery(group, args.topic, (notif, data))
            else:
                exercise(group, post, args.topic, (notif, data))
            for member in (notif, data):
                state = member.call("status")
                require(state["available"] and not state["active"] and state["revision"] == member.base,
                        "undo did not release the original single owner")
            data_after, notif_after = data.call("read"), notif.call("read")
            require(data_after["effective"] == {"choices": {args.topic: "app"}},
                    "single data owner did not restore its original behaviour")
            order = notif_after["effective"]["order"]
            required = 2 if args.cold else existing + 3
            require(len(order) >= required and order == list(range(len(order))), "native order after undo")
            data.log("released", data_after)
            notif.log("released", notif_after)
        finally:
            try:
                group.cleanup()
            finally:
                fixture.cleanup()
    notif.check_pid()
    device.guard()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd-name", required=True)
    parser.add_argument("--disposable", action="store_true", required=True,
                        help="this is a fresh, dedicated AVD with no other writers")
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--topic", default="feed.cards", help="persistent topic already populated by the app")
    parser.add_argument("--cold", action="store_true", help="separate grant loss and forced app restart trial")
    args = parser.parse_args()
    report = dict(scenario="group-cold" if args.cold else "group", passed=False)
    with args.output.open("x", encoding="utf-8") as output:
        try:
            run(args, report)
            report["passed"] = True
        except Exception as error:
            report["failure"] = str(error) if isinstance(error, Failure) else type(error).__name__
            raise SystemExit(report["failure"]) from None
        finally:
            json.dump(report, output, indent=2)
            output.write("\n")
    print("group PASS")


if __name__ == "__main__":
    main()

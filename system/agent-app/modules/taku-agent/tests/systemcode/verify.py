#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise installed systemcode consumers on a named disposable Android emulator."""
import argparse
from contextlib import contextmanager
import hashlib
import json
from pathlib import Path
import re
import shlex
import subprocess
import time
import uuid

APP = "org.agentos.agent"
COMPONENT = APP + "/org.agentos.agent.bridge.liveshell.notif.LiveNotificationListenerService"
NOTIFICATIONS = "notifications.order"
DATA = "livedata.resolve"
DIRECTORY = "/data/user/0/" + APP + "/files/live_data"
SCHEMA = "haipro.live-data/1"


class Failure(RuntimeError):
    pass


def require(condition, reason):
    # These guards must work under python -O.
    if not condition:
        raise Failure(reason)


def wait_for(check, label, timeout=20):
    until = time.monotonic() + timeout
    while True:
        value = check()
        if value:
            return value
        require(time.monotonic() < until, "timeout waiting for " + label)
        time.sleep(.2)


def encode(value):
    return json.dumps(value, separators=(",", ":"), allow_nan=False).encode()


class Device:
    def __init__(self, serial, name, disposable, uid):
        require(disposable and re.fullmatch(r"emulator-[0-9]{4,5}", serial), "explicit disposable emulator required")
        require(re.fullmatch(r"[A-Za-z0-9_.-]+", name), "supply the exact AVD name")
        self.serial = serial
        self.name = name
        self.uid = uid
        self.guard()

    def adb(self, *args, data=b""):
        # Never include private file contents, provider output or command arguments in errors.
        try:
            result = subprocess.run(["adb", "-s", self.serial, *args], input=data, capture_output=True, timeout=30)
        except (OSError, subprocess.TimeoutExpired):
            raise Failure("target unavailable or adb timed out") from None
        require(result.returncode == 0, "adb request failed, exit " + str(result.returncode))
        return result.stdout.decode("utf-8")

    def guard(self):
        identity = self.adb("emu", "avd", "name").splitlines()
        require(identity and identity[0] == self.name, "AVD name mismatch")
        self.shell(":")

    def shell(self, command, data=b""):
        # Re-check the selected transport in the same shell as each operation.
        guard = ('[ "$(getprop ro.kernel.qemu)" = 1 ] && [ "$(getprop ro.hardware)" = ranchu ] && '
                 '[ "$(am get-current-user)" = 0 ] && [ "$(getenforce)" = Enforcing ] && '
                 f'[ "$(id -u)" = {self.uid} ] || exit 81\n')
        return self.adb("shell", "-T", guard + command, data=data)


class Trial:
    def __init__(self, device, target, report):
        self.device, self.target, self.report = device, target, report
        self.nonce = uuid.uuid4().hex
        self.pid = None
        self.sources = set()
        catalog = self.call("list")
        require(catalog.get("enabled") is True and target in catalog["targets"], "missing or disabled owner")
        self.pid = catalog["process"]
        self.check_pid()
        self.report.update(target=target, process=self.pid, run=self.nonce, steps=[])
        first = self.call("read")
        require(first["active"] is False and first["source"] == "", "owner already has an installed program")
        self.base = first["revision"]
        self.log("initial", first)

    def check_pid(self):
        require(self.device.shell("pidof " + APP).strip() == str(self.pid), "app process mismatch")

    def call(self, op, expect=None, **args):
        if op != "list":
            args["target"] = self.target
        raw = self.device.shell(f"content call --user 0 --uri content://{APP}.systemcode --method {op} --arg "
                                + shlex.quote(encode(args).decode()))
        require("result=" in raw, op + " provider unavailable")
        reply, _ = json.JSONDecoder().raw_decode(raw.split("result=", 1)[1])
        if expect:
            require(reply.get("ok") is False and reply.get("code") == expect, "expected " + expect)
            self.report["steps"].append(dict(operation=op, rejected=expect))
            return
        require(reply.get("ok") is True, op + " failed: " + str(reply.get("code", "unknown"))[:64])
        row = reply["result"]
        require(type(row["process"]) is int and (self.pid is None or row["process"] == self.pid),
                "owner process changed")
        if op in ("apply", "status", "read", "undo", "reset"):
            require(row["target"] == self.target, "response target mismatch")
            require(re.fullmatch(r"builtin|[0-9a-f]{64}", row["revision"]), "bad revision")
        return row

    def log(self, operation, row):
        fields = ("revision", "active", "verified", "available", "epoch", "commit", "rollbacks", "error")
        step = dict(operation=operation, **{k: row[k] for k in fields})
        actual = row.get("effective") or {}
        # Epoch-local ordinals and the selected side are sufficient. Never archive notification
        # bodies, stable keys, topic names, source values or program text.
        if self.target == NOTIFICATIONS and "order" in actual:
            step["actualOrder"] = [int(i) for i in actual["order"]]
        if self.target == DATA and "choices" in actual:
            step["actualWriters"] = sorted(actual["choices"].values())
        self.report["steps"].append(step)
        print(operation, row["revision"][:12], "epoch", row["epoch"], flush=True)

    def source(self, js):
        # Quarantine uses a content digest. Never clear the ledger to repeat a test.
        value = "/*avd-" + self.nonce + "*/" + js
        self.sources.add(value)
        return value

    def verified(self, row, expected, revision):
        require(row["revision"] == revision and row["active"] and row["available"] and row["verified"]
                and row["commit"] > 0 and row["effective"] == expected and row["output"] == expected,
                "expected service-side decision was not observed")

    def undo(self, revision):
        row = self.call("undo", base=revision)
        require(not row["active"] and not row["source"], "undo did not restore built-in behaviour")
        self.log("undo", row)
        return row

    def cleanup(self):
        # A failed apply may already have committed. Never reset a different author's work.
        if not self.sources:
            return
        row = self.call("read")
        if row["active"]:
            require(row["source"] in self.sources, "foreign program detected, refusing reset")
            require(not self.call("reset", base=row["revision"])["active"], "cleanup failed")
        self.check_pid()


def granted(device):
    raw = device.shell("settings --user 0 get secure enabled_notification_listeners").strip()
    require(raw == "null" or all("/" in part for part in raw.split(":") if part), "cannot inspect listener grant")
    return any(part in (COMPONENT, COMPONENT.replace("/" + APP + ".", "/.")) for part in raw.split(":"))


def permission(trial, allow):
    device = trial.device
    if granted(device) != allow:
        device.shell("cmd notification " + ("allow_listener " if allow else "disallow_listener ") + COMPONENT)
    def settled():
        row = trial.call("status")
        return (row["available"] is allow and granted(device) is allow and
                (allow or row["error"] == "NOTIF_PERMISSION" and not row["verified"]))
    wait_for(settled, "notification listener state")


@contextmanager
def listener(trial):
    device = trial.device
    original = granted(device)
    trial.report["originalGrant"] = original
    tags = []

    def post():
        tag = "taku-sc-" + trial.nonce[:16] + "-" + str(len(tags))
        tags.append(tag)
        result = device.shell("cmd notification post -t 'System code test' " + tag + " 'QA event'")
        require("posting for user 0" in result, "notification was not posted for user 0")

    try:
        permission(trial, True)
        yield post
    finally:
        try:
            trial.cleanup()
        finally:
            try:
                # Android builds differ. Only address the unique tags created here.
                for tag in tags:
                    device.shell("cmd notification cancel " + tag + " >/dev/null 2>&1 || :")
                pending = device.shell("cmd notification list")
                trial.report["remainingTestTags"] = [tag for tag in tags if tag in pending]
            finally:
                permission(trial, original)
                trial.report["grantRestored"] = True


def notifications(trial):
    with listener(trial) as post:
        # Slot manager escalates two faults inside ten seconds. Separate consecutive drills.
        time.sleep(10.2)
        initial = len(trial.call("snapshot")["facts"]["items"])
        require(initial <= 196, "insufficient notification headroom")
        post()
        post()
        wait_for(lambda: len(trial.call("snapshot")["facts"]["items"]) >= initial + 2, "two new notifications")
        before = trial.call("read")
        n = len(before["effective"]["order"])
        require(before["revision"] == trial.base and not before["active"] and n >= initial + 2
                and before["effective"] == {"order": list(range(n))}, "default order not established")
        # On a busy clone swap only the first two, preserving the shade's 20-row membership.
        source = trial.source("({items})=>{const a=items.map(x=>x.id);"
                              "if(a.length<=20)a.reverse();else [a[0],a[1]]=[a[1],a[0]];return {order:a}}")
        def expected(count):
            return {"order": list(reversed(range(count))) if count <= 20 else [1, 0] + list(range(2, count))}
        probe = trial.call("probe", base=trial.base, source=source)
        unchanged = trial.call("read")
        require(probe["trialOnly"] and probe["output"] == expected(n) and
                unchanged["revision"] == trial.base and unchanged["effective"] == before["effective"],
                "probe mutated live order or produced the wrong permutation")
        a = trial.call("apply", base=trial.base, source=source)
        revision = a["revision"]
        require(revision != trial.base, "missing activation")
        trial.verified(a, expected(n), revision)
        trial.log("first", a)
        trial.call("apply", expect="STALE_REVISION", base=trial.base, source=source)
        trial.call("apply", expect="NOTIF_ORDER_INVALID", base=revision,
                   source=trial.source("x=>({order:[-1]})"))
        trial.verified(trial.call("read"), expected(n), revision)
        poison = trial.source("({items})=>{if(items.length>" + str(n) +
                              ")throw new Error();return {order:items.map(x=>x.id)}}")
        b = trial.call("apply", base=revision, source=poison)
        require(b["revision"] != revision and b["commit"] > a["commit"], "missing second activation")
        trial.verified(b, before["effective"], b["revision"])
        trial.log("second", b)
        # Failed preflight of C must not overwrite A. B is valid until the next actual post.
        trial.call("apply", expect="NOTIF_ORDER_INVALID", base=b["revision"],
                   source=trial.source("facts=>({order:[-2]})"))
        trial.verified(trial.call("read"), before["effective"], b["revision"])
        post()

        def rolled_back():
            row = trial.call("read")
            if row["revision"] == revision and row["verified"] and row["rollbacks"] > b["rollbacks"]:
                return row
        recovered = wait_for(rolled_back, "automatic rollback")
        count = len(recovered["effective"]["order"])
        require(count > n and recovered["epoch"] > b["epoch"], "no new notification epoch")
        trial.verified(recovered, expected(count), revision)
        trial.log("recovered", recovered)
        trial.call("apply", expect="QUARANTINED", source=poison, base=revision)
        trial.verified(trial.call("read"), expected(count), revision)
        permission(trial, False)
        denied = trial.call("read")
        require(not denied.get("effective") and not denied.get("output"), "revoked order exposed")
        trial.log("denied", denied)
        permission(trial, True)
        wait_for(lambda: trial.call("status")["verified"], "reconnected listener")
        current = trial.call("read")
        trial.verified(current, expected(len(current["effective"]["order"])), revision)
        trial.log("reconnected", current)
        restored = trial.undo(revision)
        size = len(restored["effective"]["order"])
        require(restored["effective"] == {"order": list(range(size))}, "undo left a custom order")


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


class BrokerFixture:
    """Deliver a synthetic broker conflict without writing or replacing any app-owned data."""

    def __init__(self, trial, topic):
        self.trial, self.topic = trial, topic
        self.seq = 0
        self.own = set()
        self.device = trial.device
        packages = self.device.shell(f"pm list packages -U --user 0 {APP}")
        match = re.search(r"(?m)^package:" + re.escape(APP) + r" uid:(\d+)\s*$", packages)
        require(match and 10000 <= int(match[1]) < 100000, "cannot verify app UID")
        self.uid = int(match[1])
        self.prefix = f"""set -eu
umask 077
cd -P {DIRECTORY}
case "$(pwd -P)" in {DIRECTORY}|/data/data/{APP}/files/live_data) ;; *) exit 82 ;; esac
[ "$(stat -c %u .)" = {self.uid} ]
digest() {{ sha256sum "$1" | cut -d ' ' -f 1; }}
"""
        self.local_guard = f"""[ -f local.json ] && [ ! -L local.json ] && [ "$(stat -c %u local.json)" = {self.uid} ] &&
[ "$(stat -c %s local.json)" -le 1048576 ] || exit 83
"""
        raw = self.device.shell(self.prefix + self.local_guard +
                                "[ ! -e bus.json ] && [ ! -L bus.json ] || exit 84\ncat local.json").encode()
        self.local_sha = sha(raw)
        doc = json.loads(raw)
        require(doc.get("schema") == SCHEMA and re.fullmatch(r"[a-z][a-z0-9_.-]{0,63}", topic),
                "invalid app source or topic")
        self.entry = doc["topics"].get(topic)
        require(isinstance(self.entry, dict) and self.entry.get("value") is not None and
                type(self.entry.get("at")) is int and self.entry["at"] > 1 and self.entry.get("ttlMs") == 0,
                "choose a persistent topic already populated by the app")
        self.unchanged()

    def unchanged(self):
        digest = self.device.shell(self.prefix + self.local_guard + "digest local.json").strip()
        require(digest == self.local_sha, "app source changed during trial")

    def remove_owned(self):
        if not self.own:
            return
        # Move the expected file aside, compare again, and never unlink a competing producer's data.
        allowed = "|".join(sorted(self.own))
        saved = ".retired-" + self.trial.nonce + "-" + str(self.seq)
        script = self.prefix + f"""
owned() {{
    [ -f "$1" ] && [ ! -L "$1" ] && [ "$(stat -c %u "$1")" = {self.uid} ] || return 1
    case "$(digest "$1")" in {allowed}) return 0 ;; *) return 1 ;; esac
}}
if [ ! -e bus.json ] && [ ! -L bus.json ]; then exit 0; fi
owned bus.json || exit 85
[ ! -e {saved} ] && [ ! -L {saved} ] || exit 86
mv -n bus.json {saved}
if ! owned {saved}; then mv -n {saved} bus.json; exit 87; fi
rm {saved}
"""
        self.device.shell(script)

    def send(self, topics):
        self.remove_owned()
        self.seq += 1
        temp = ".systemcode-" + self.trial.nonce + "-" + str(self.seq)
        data = encode(dict(schema=SCHEMA, boot="avd-" + self.trial.nonce, seq=self.seq, topics=topics))
        require(len(data) <= 1048576, "broker fixture too large")
        expected = sha(data)
        self.own.add(expected)
        script = self.prefix + f"""
[ ! -e bus.json ] && [ ! -L bus.json ] || exit 84
[ ! -e {temp} ] && [ ! -L {temp} ] || exit 86
(set -C; cat > {temp})
trap 'rm -f {temp}' EXIT
[ "$(digest {temp})" = {expected} ]
chown {self.uid}:{self.uid} {temp}
restorecon {temp}
mv -n {temp} bus.json
[ ! -e {temp} ] && [ ! -L bus.json ] && [ "$(digest bus.json)" = {expected} ] || exit 88
"""
        # Never put the local value on a command line, in a report or in a log.
        self.device.shell(script, data=data)

    def conflict(self, timestamp, ttl):
        self.unchanged()
        # Source is a display label. It must not decide which writer owns this entry.
        self.send({self.topic: dict(value=self.entry["value"], at=timestamp, ttlMs=ttl, source="app")})
        expected = {"app": {"at": self.entry["at"], "ttlMs": 0}, "broker": {"at": timestamp, "ttlMs": ttl}}
        wait_for(lambda: self.trial.call("snapshot")["facts"]["conflicts"] == {self.topic: expected},
                 "matching app and broker metadata")

    def cleanup(self):
        if self.own:
            # Deleting a file alone does not retract an already accepted in-memory broker map.
            try:
                previous = self.trial.call("snapshot")["epoch"]
                self.send({})
                def cleared():
                    current = self.trial.call("snapshot")
                    return current["epoch"] > previous and not current["facts"]["conflicts"]
                wait_for(cleared, "broker map retraction")
            finally:
                self.remove_owned()
        self.unchanged()
        self.trial.report["appFileUnchanged"] = True


def data(trial, topic):
    fixture = BrokerFixture(trial, topic)
    empty = {"choices": {}}
    broker = {"choices": {topic: "broker"}}
    require(trial.call("read")["effective"] == empty, "owner already has a live conflict")
    try:
        fixture.conflict(fixture.entry["at"] - 1, 0)
        before = trial.call("read")
        require(before["effective"] == {"choices": {topic: "app"}} and before["revision"] == trial.base,
                "older broker did not lose by default")
        trial.log("app", before)
        source = trial.source('x=>({choices:Object.fromEntries(Object.keys(x.conflicts).map(k=>[k,"broker"]))})')
        installed = trial.call("apply", base=trial.base, source=source)
        revision = installed["revision"]
        require(revision != trial.base, "missing activation")
        trial.verified(installed, broker, revision)
        trial.log("broker", installed)
        now = int(trial.device.shell("date +%s%3N"))
        require(now > fixture.entry["at"], "app timestamp is ahead of device time")
        fixture.conflict(now, 6500)

        def decision(expected, prior):
            row = trial.call("read")
            if row["epoch"] > prior["epoch"] and row["commit"] > prior["commit"] and row.get("effective") == expected:
                trial.verified(row, expected, revision)
                return row
        refreshed = wait_for(lambda: decision(broker, installed), "second broker generation")
        trial.log("refreshed", refreshed)
        expired = wait_for(lambda: decision(empty, refreshed), "TTL expiry")
        trial.log("expired", expired)
        require(trial.undo(revision)["effective"] == empty, "unexpected conflict after undo")
    finally:
        try:
            trial.cleanup()
        finally:
            fixture.cleanup()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scenario", choices=("notifications", "data"))
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd-name", required=True)
    parser.add_argument("--disposable", action="store_true", required=True,
                        help="confirm this is a dedicated, disposable AVD with no other writers")
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--topic", default="feed.cards", help="existing persistent app topic for the data scenario")
    args = parser.parse_args()
    report = dict(scenario=args.scenario, serial=args.serial, avd=args.avd_name, passed=False)
    with args.output.open("x", encoding="utf-8") as output:
        try:
            notice = args.scenario == "notifications"
            device = Device(args.serial, args.avd_name, args.disposable, 2000 if notice else 0)
            trial = Trial(device, NOTIFICATIONS if notice else DATA, report)
            if notice:
                notifications(trial)
            else:
                data(trial, args.topic)
            trial.check_pid()
            device.guard()
            report["passed"] = True
        except Exception as error:
            report["failure"] = str(error) if isinstance(error, Failure) else type(error).__name__
            raise SystemExit(report["failure"]) from None
        finally:
            json.dump(report, output, indent=2)
            output.write("\n")
    print(args.scenario, "PASS")


if __name__ == "__main__":
    main()

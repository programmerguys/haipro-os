#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""External QA only for Dev2's already public Fix spaces exercise.

Never package these cases with a host, plugin or model. Use an isolated offline
AVD with the synthetic main chat already open and empty. A fresh --out stores
only diagnostic metadata unless --screenshots is requested. Example:

  python3 -B author-controls-regression.py --serial emulator-5684 --avd LiveAuthor_D2 \
    --thread-file /path/to/synthetic.id --out /path/to/fresh-run \
    --reopen-synthetic-chat basic tabonly mixed multi

The latter three cases require permission to reopen just the test app because
native draft writes are loaded on visibility changes. No Enter, send, clipboard,
installation or privilege changes. On failure leave the current state untouched.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import time
import uuid
from xml.etree import ElementTree as ET

APP = "org.agentos.agent"
CASES = {"tabonly": ("AA\t\tBB", "AA\t\tBB"), "mixed": ("AA\t\tBB  CC", "AA\t\tBB CC"),
         "multi": ("AA  BB\nCC   DD", "AA BB\nCC DD")}


class Halt(Exception):
    pass


def check(ok, reason):
    if not ok:
        raise Halt(reason)


def digest(value):
    return hashlib.sha256(value if isinstance(value, bytes) else value.encode()).hexdigest()


def environment(text):
    lines = text.splitlines()
    check(lines and lines[-1] == "checked", "incomplete environment check")
    check(not any(row.startswith("default ") and "dev dummy0 " not in row + " " for row in lines),
          "external route")
    links = re.findall(r"^\d+: ([^:@]+)(?:@\S+)?: <([^>]*)>", text, re.M)
    check(any(name == "lo" for name, _ in links) and
          all(name in ("lo", "dummy0") or "UP" not in flags.split(",") for name, flags in links),
          "network not isolated")
    focus = [line.strip() for line in lines if "mCurrentFocus=" in line]
    check(len(focus) == 1 and re.fullmatch(
        r"mCurrentFocus=Window\{[\da-fA-F]+ u0 org\.agentos\.agent/(?:org\.agentos\.agent)?\.MainActivity\}",
        focus[0]), "main chat not foreground")


def bounds(node):
    m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    check(m, "invalid bounds")
    x, y, r, b = map(int, m.groups())
    check(x < r and y < b, "empty bounds")
    return x, y, r, b


def inspect(xml, expected, want):
    """Parse a fresh hierarchy. Only coordinates and structural flags may escape."""
    check(xml.endswith("</hierarchy>") and "<!" not in xml, "incomplete or unsafe XML")
    root = ET.fromstring(xml)
    nodes = list(root.iter("node"))
    check(root.tag == "hierarchy" and len(root) == 1 and root[0].tag == "node" and
          all(n.get("package") == APP and n.get("password") == "false" for n in nodes),
          "foreign or private view")
    parents = {n: p for p in root.iter() for n in p}
    keys = [n.get("resource-id", "") for n in nodes]

    def only(key):
        check(keys.count(key) == 1, "missing or ambiguous " + key)
        return nodes[keys.index(key)]

    def chain(node):
        while node in parents:
            yield node
            node = parents[node]

    field = only("message-input")
    check(field.get("class") == "android.widget.EditText" and
          all(k in keys for k in ("open-history", "open-all-tasks", "chat-title")) and
          all(k not in keys for k in ("stop-turn", "return-main-chat")) and
          any(k == "taku-header-face" or k.startswith("taku-bot-face-") for k in keys),
          "not an idle main chat")
    text = field.get("text")
    check(text == expected or (expected == "" and text and text == field.get("hint") == field.get("content-desc")),
          "editor and authoritative draft disagree")
    on, off = ("send-message", "live-talk-start") if expected.strip() else ("live-talk-start", "send-message")
    protected = (only("composer-tools"), only("voice-input"), only(on))
    check(off not in keys, "original action state changed")
    actions = set()
    for hit in nodes:
        if any(re.search("user-message|reply-body|task-turn|keyboard|history-row", n.get("resource-id", ""))
               for n in chain(hit)):
            continue  # Do not read transcript contents to discover a control.
        if "Fix spaces" not in (hit.get("text"), hit.get("content-desc")):
            continue
        action = next((n for n in chain(hit) if n.get("clickable") == "true"), None)
        check(action is not None and action.get("class") in ("android.widget.Button", "android.view.ViewGroup",
              "android.widget.TextView", "android.view.View") and
              not any(n in (field, *protected) for n in action.iter("node")), "unsafe label target")
        actions.add(action)
    check(len(actions) == int(want), "wrong number of Fix spaces actions")

    def behind_composer(other, target, covers):
        # A ScrollView under the glass composer exposes message hit boxes even
        # behind it. Compare only the branches at their common parent, never
        # the drawing-order of unrelated descendants. Fail closed on ambiguity.
        parent = parents[field]
        controls = (field, target, *protected)
        if (other.get("class") != "android.view.ViewGroup"
                or any(parents[n] is not parent for n in controls)):
            return False
        key = other.get("resource-id", "")
        if key.startswith("reply-body-"):
            # With the IME visible the composer may sit over an assistant reply.
            # Prove this is the transcript's reply wrapper, not a nested action.
            turn = key.removeprefix("reply-body-")
            row = parents[other]
            if (not turn or len(row) != 2 or row[1] is not other
                    or row[0].get("resource-id") != "task-turn-" + turn
                    or row[0].get("class") != "android.view.ViewGroup"
                    or row[0].get("clickable") != "false" or bounds(row[0]) != bounds(other)
                    or (row[0].get("drawing-order"), other.get("drawing-order")) != ("1", "2")):
                return False
        elif not key.startswith("user-message-"):
            return False
        path = []
        for n in chain(other):
            path.append(n)
            if parents[n] is parent:
                break
        branch = path[-1]
        if (parents[branch] is not parent or branch.get("class") != "android.widget.LinearLayout"
                or not any(n.get("class") == "android.widget.ScrollView"
                           and n.get("scrollable") == "true" for n in path)):
            return False
        # Require strictly ordered sibling indices AND explicit draw order.
        siblings = list(parent)
        orders = [n.get("drawing-order", "") for n in siblings]
        if (not all(n.get("index") == str(i) for i, n in enumerate(siblings))
                or not all(re.fullmatch("[1-9][0-9]*", v) for v in orders)):
            return False
        order = list(map(int, orders))
        return (order == sorted(set(order))
                and all(siblings.index(branch) < siblings.index(n) for n in controls)
                and not any(covers(n) for n in siblings[siblings.index(target) + 1:]))

    def point(node):
        x, y, right, bottom = bounds(node)
        cy = (y + bottom) // 2
        ancestry = set(chain(node))
        check(all(n.get("enabled") == "true" and n.get("visible-to-user") != "false"
                  for n in ancestry), "disabled control")
        # Prefer a totally clear editor point, including inside the side margins.
        # A button must always pass the checks at its exact center.
        choices = [(x + right) // 2]
        if node is field and right - x >= 96:
            choices.extend([x + 32, right - 33])
        for cx in choices:
            def covers(n):
                a, b, c, d = bounds(n)
                return a <= cx < c and b <= cy < d

            if not all(covers(n) for n in ancestry) or any(covers(n) for n in protected):
                continue
            if node is not field:
                _, top, _, end = bounds(field)
                check(not covers(field) and abs(cy - (top + end) // 2) <= 400, "action outside composer")
            overlaps = [n for n in nodes if n not in ancestry and n.get("clickable") == "true" and covers(n)]
            if not overlaps or (node is not field and all(behind_composer(n, node, covers) for n in overlaps)):
                return cx, cy
        check(node is field, "clipped control or overlap with another action")
        return None  # A covered editor can be observed but never tapped.

    return dict(editor=point(field), focused=field.get("focused") == "true",
                action=point(next(iter(actions))) if actions else None, primary=on)


class Trial:
    def __init__(self, opts):
        check(re.fullmatch(r"emulator-[0-9]+", opts.serial) and opts.avd.strip(), "explicit emulator required")
        check(opts.reopen_synthetic_chat or opts.cases == ["basic"], "seed cases require explicit reopen")
        check(opts.thread_file.is_file() and not opts.thread_file.is_symlink(), "invalid synthetic ID file")
        self.tid = opts.thread_file.read_text().strip()
        check(re.fullmatch("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}", self.tid), "invalid synthetic ID")
        self.opts, self.text, self.witness = opts, "", None
        self.report = dict(knownRegression=True, blindTrial=False, cases=opts.cases, checks=[],
                           sessionDigest=digest(self.tid), result="unverified")

    def adb(self, *args):
        return subprocess.run(["adb", "-s", self.opts.serial, *args], capture_output=True,
                              timeout=40, check=True).stdout

    def shell(self, cmd):
        return self.adb("shell", cmd).decode().strip()

    def target(self):
        check(self.adb("emu", "avd", "name").decode().splitlines()[:1] == [self.opts.avd], "wrong AVD")
        environment(self.shell("""set -e
test "$(am get-current-user)" = 0
test "$(getprop ro.kernel.qemu)" = 1
test "$(getprop ro.hardware)" = ranchu
test "$(getenforce)" = Enforcing
ip -4 route show table all
ip -6 route show table all
ip link show
dumpsys window | grep 'mCurrentFocus='
echo checked"""))

    def call(self, method, **args):
        authority = "agent.home-assistant" if method == "livecap/runtime" else "assistant.open-access"
        raw = self.shell("content call --uri content://org.agentos." + authority + " --method " + method +
                         " --arg " + shlex.quote(json.dumps(args, separators=(",", ":"))))
        check("result=" in raw, "missing provider result")
        result = json.loads(raw.split("result=", 1)[1].removesuffix("}]"))
        check(result.get("ok") is True, "provider did not confirm " + method)
        return result["result"]

    def owner(self):
        self.target()
        check(self.call("manageAssistant", operation="mainThread/get").get("threadId") == self.tid, "wrong chat")
        draft = self.call("composer/read", threadId=self.tid)
        check(draft.get("threadId") == self.tid and draft.get("text") == self.text
              and isinstance(draft.get("revision"), str) and draft.get("attachments") == []
              and draft.get("plugins") == [] and not draft.get("quote"), "unexpected or non-text draft")
        page = self.call("sessions/read", scope="local", sessionId=self.tid, limit=1, maxCharsPerMessage=1)
        check(page.get("sessionId") == self.tid and page.get("scope") == "local"
              and len(page.get("messages", [])) == 1, "missing transcript witness")
        plan = self.call("livecap/runtime").get("plan", {})
        check(plan.get("delivered") is True and plan.get("committed") is True
              and plan.get("buildId") == self.report["build"], "build changed")
        witness = digest(json.dumps([page["messages"], draft.get("pendingReceipts", [])], sort_keys=True))
        check(self.witness in (None, witness), "transcript tail or submission receipts changed")
        self.witness = witness
        return draft["revision"]

    def view(self):
        path = "/data/local/tmp/lv-reg-" + uuid.uuid4().hex + ".xml"
        xml = self.shell(f"umask 077; test ! -e {path} || exit 1; "
                         f"trap 'if test -f {path}; then unlink {path}; fi' EXIT; "
                         f"uiautomator dump {path} >/dev/null && test -s {path} && cat {path}")
        return inspect(xml, self.text, self.want)

    def observe(self, label, want=False):
        self.want = want
        self.owner()
        self.state = self.view()
        entry = dict(case=self.report["case"], stage=label, inputSha256=digest(self.text), **self.state)
        if self.opts.screenshots:
            self.target()
            frame = self.adb("exec-out", "screencap", "-p")
            self.target()
            check(frame.startswith(b"\x89PNG"), "invalid screenshot")
            name = f"{len(self.report['checks']):02d}-{label}.png"
            (self.opts.out / name).write_bytes(frame)
            entry.update(png=name, pngSha256=digest(frame))
        self.report["checks"].append(entry)
        print(label, "checked", flush=True)

    def act(self, command):
        self.owner()
        check(self.view() == self.state, "control moved or focus changed")
        self.target()
        self.shell(command)
        time.sleep(.75)

    def tap(self, key):
        check(key in ("editor", "action") and self.state[key], "unexpected button")
        x, y = self.state[key]
        self.act(f"input tap {x} {y}")

    def type_or_delete(self, label, value, want=False):
        if not self.state["focused"]:
            self.tap("editor")
            self.observe(label + "-focus", self.want)
        check(self.state["focused"], "no input focus")
        if isinstance(value, int):
            check(0 < value <= len(self.text) <= 32 and self.text.isascii(), "unexpected deletion")
            if len(self.text) == value:
                self.act("input keycombination 113 123")  # Ctrl+End before removing only the test text.
            self.act("input keyevent " + " ".join(["KEYCODE_DEL"] * value))
            self.text = self.text[:-value]
        else:
            check(re.fullmatch("[A-Za-z ]{1,32}", value), "unsafe text")
            self.act("input text " + shlex.quote(value.replace(" ", "%s")))
            self.text += value
        self.observe(label, want)

    def fix(self, label, result):
        self.tap("action")
        self.text = result
        self.observe(label)

    def run(self):
        self.target()
        status = self.call("liveui/status")
        local = status.get("localAuthor", {})
        build = status.get("history", {}).get("effectiveBuildId")
        check(status.get("ready") and local.get("enabled") and local.get("busy") is False and
              build and re.fullmatch(r"[A-Za-z0-9_.-]+", build), "not an idle development image")
        self.report["build"] = build
        for case in self.opts.cases:
            self.report["case"] = case
            self.observe("empty")
            if case == "basic":
                self.type_or_delete("spaces-only", "  ")
                self.type_or_delete("delete-spaces", 2)
                self.type_or_delete("ordinary", "Hello world")
                self.type_or_delete("duplicate", "  ", True)
                self.type_or_delete("manual-correction", 1)
                self.type_or_delete("reappear", "  today", True)
                self.fix("press", "Hello world today")
                self.type_or_delete("reset", len(self.text))
                self.type_or_delete("two-runs", "Hello  world   today", True)
                self.fix("press-both", "Hello world today")
            else:
                source, result = CASES[case]
                revision = self.owner()
                check(self.view() == self.state and self.text == "", "seed requires empty editor")
                self.target()
                saved = self.call("composer/write", threadId=self.tid, text=source, revision=revision)
                self.text = source
                check(saved["text"] == source and self.owner() == saved["revision"], "seed not confirmed")
                self.target()
                self.shell("am start -S -W -n org.agentos.agent/.MainActivity "
                           "-a android.intent.action.MAIN --es threadId " + self.tid)
                time.sleep(3)
                self.observe(case, want=source != result)
                if source != result:
                    self.fix(case + "-pressed", result)
            self.type_or_delete("clear-synthetic", len(self.text))
            time.sleep(1)
            self.owner()
        self.report.update(result="observed", unchangedTailAndReceipts=self.witness,
                           scope="draft and controls, active build, transcript tail and receipts")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    parser.add_argument("--thread-file", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--screenshots", action="store_true", help="retain raw frames from this synthetic AVD only")
    parser.add_argument("--reopen-synthetic-chat", action="store_true")
    parser.add_argument("cases", nargs="+", choices=["basic", *CASES])
    opts = parser.parse_args()
    os.umask(0o077)
    opts.out.mkdir(parents=True, exist_ok=False)
    trial = Trial(opts)
    try:
        trial.run()
    except Exception as error:
        trial.report["error"] = str(error) if isinstance(error, Halt) else type(error).__name__
        raise SystemExit(trial.report["error"]) from None
    finally:
        (opts.out / "result.json").write_text(json.dumps(trial.report, indent=2) + "\n")


if __name__ == "__main__":
    main()

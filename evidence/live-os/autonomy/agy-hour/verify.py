#!/usr/bin/env python3
"""Offline consistency check for the archived lab run. Does not exercise Android."""
import hashlib
import json
import re
from pathlib import Path

root = Path(__file__).resolve().parent
repo = root.parents[3]
screens = repo / "screenshots/agy-hour"


def read(name):
    return json.loads((root / (name + ".json")).read_text())


def digest(data):
    return hashlib.sha256(data).hexdigest()


def check(condition, label):
    if not condition:
        raise ValueError(label)


def single(items):
    item, = items
    return item


def check_diff(data):
    file = single(data["files"])
    path = file["path"]
    check(path == "src/components/AgentChatScreen.tsx", "unexpected source")
    raw = (repo / "system/agent-app" / path).read_bytes()
    check(file["baseline"] == digest(raw), "baseline mismatch, use the recorded host checkout")
    _, _, header, old, new = file["againstFactory"]
    line = int(re.fullmatch(r"@@ -(\d+) \+\1 @@\n", header)[1]) - 1
    lines = raw.decode().splitlines(True)
    check(old == "-" + lines[line] and new.startswith("+"), "diff mismatch")
    lines[line] = new[1:]
    check(file["effective"] == digest("".join(lines).encode()), "active source mismatch")
    return file["baseline"]


def main():
    events, messages, pins = read("receipts"), read("all-messages"), read("build")
    check(events[0]["jar"] == pins["task-broker.jar"] and events[0]["auxiliary"] == pins["test.jar"], "different driver")
    check(events[1]["engine"] == "agy-acp" and events[2].get("model"), "no model receipt")
    check(events[-1]["event"] == "closed" and events[-1]["prompts"] == 5, "relay not closed")
    check([m["role"] for m in messages] == ["user", "assistant"] * 5, "transcript")
    turns = []
    for event in events:
        if event["event"] == "request":
            check(event["digest"] == digest(messages[2 * len(turns)]["text"].encode()), "request hash")
            turns.append([])
        if event["event"] == "device_tool":
            turns[-1].append(event)
    failed, mask, undo_mask, sort, undo_sort = turns
    check(any(x.get("reason") == "LIVE_UI_TEST_CHANGED" for x in failed), "missing rejection")
    check(all(x["action"] != "publish" for x in failed), "failed proposal published")
    logs = (root / "hot-cuts.txt").read_text()
    for edits, undo, name in [(mask, undo_mask, "published"), (sort, undo_sort, "sorted")]:
        data = read(name + "-diff")
        baseline = check_diff(data)
        check(baseline == read("restore")["restored"] == read("undo-result")["baseline"], "restoration")
        preview = single(x for x in edits if x.get("outcome") == "checked")
        publish = single(x for x in edits if x["action"] == "publish")
        tests = preview["checks"]["tests"]
        check(preview["checks"]["outcome"] == "verified" and tests and all(
            test["status"] == test["fixtureState"] == "passed" for test in tests), "unchecked tests")
        check(edits.index(preview) < edits.index(publish) and
              preview["planDigest"] == publish["checkedPlanDigest"], "unverified edit")
        check([x["action"] for x in undo] == ["history", "undo", "history"], "undo sequence")
        before, result, after = undo
        check(before["effectiveBuildId"] == publish["buildId"] == data["plan"]["buildId"], "different build")
        check(before["effectiveRev"] == publish["revId"] == result["from"] == data["effectiveRev"], "revision drift")
        check(result["outcome"] == "committed" and result["to"] == after["effectiveRev"] == "factory"
              and after["effectiveBuildId"] == result["buildId"] and after["pendingBuildId"] is None, "undo")
        for write in (publish, result):
            build = write["buildId"]
            check("first-frame commit of " + build + ":" in logs, "frame commit missing")
            sample = single(line for line in logs.splitlines() if "hot-cut build=" + build + " " in line)
            print(build, write["outcome"], re.search(r"frameMs=\d+", sample)[0])
    first, restored = read("interact"), read("restore")
    check(first["before"] == restored["before"] == restored["after"] and first["after"] != first["before"]
          and first["actualGuiMatchesProvider"] and first["threadUnchanged"] and restored["attachMenuVisible"], "first interaction")
    for name, previous in [("sort", read("a3-undone-state")["plan"]), ("undo-sort", read("sort-result")["plan"])]:
        pre = read(name + "-sentinel")
        post = read("sort-result" if name == "sort" else "undo-result")
        check(pre["pid"] == post["pid"] == read("sort-result")["pid"], "process restart")
        check(pre["observedMs"] < post["plan"]["launchAt"] and pre["before"] == pre["plan"] == previous, "sentinel timing")
        check(pre["text"] == post["before"] == post["afterHotCut"] and post["threadUnchanged"], "draft lost")
    result, final, cleanup = read("sort-result"), read("undo-result"), read("cleanup")
    expected = ", ".join(sorted(set(word.strip() for word in result["before"].split(","))))
    check(result["noAttachMenu"] and expected == result["afterPress"], "real interaction")
    check(final["afterPress"] == final["before"] and len(final["menu"]) == 4 and not final["changed"], "restored action")
    check(final["plan"] == cleanup["finalPlan"] and cleanup["restoredPreviousMain"] and not cleanup["localAuthor"]
          and cleanup["brokerStopped"] and not cleanup["activeLabForward"], "cleanup")
    if screens.is_dir():
        for name, value in read("screens").items():
            check(digest((screens / name).read_bytes()) == value, name)
        print("Screenshot hashes match")
    else:
        print("Local screenshots absent, skipped")
    print("5 prompts, 2 checked publications, 2 verified undos. Offline record consistency only.")


if __name__ == "__main__":
    main()

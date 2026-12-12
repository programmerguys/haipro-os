#!/usr/bin/env python3
"""Verify existing real task pairs and/or a Notebook draft in an owner AVD. No task creation or sending."""
import argparse
import hashlib
import json

from capabilities import check, device


def verify_member(call, group, index):
    member = group["members"][index]
    expected = group[("leftDigest", "rightDigest")[index]]
    digest = hashlib.sha256()
    offset = 0
    while True:
        source = call("group/get", groupId=group["groupId"], member=index, offset=offset)["source"]
        check(source["runRef"] == member["runRef"] and source["sha256"] == expected, "run or digest changed")
        check(source["offset"] == offset and source["text"], "missing or misordered page")
        digest.update(source["text"].encode())
        offset += len(source["text"].encode("utf-16-le")) // 2
        check(offset <= 512 * 1024, "oversize source")
        if source["nextOffset"] is None:
            break
        check(source["nextOffset"] == offset, "offset does not follow UTF-16 text")
    check(digest.hexdigest() == expected, "full source digest mismatch")


def verify_group(call, group_id):
    detail = call("group/get", groupId=group_id)["group"]
    check(detail["phase"] == "finished" and detail.get("coverage") == "full", "group has no full comparison")
    left, right = detail["members"]
    for key in ("objectRef", "runRef", "carrierTaskId"):
        check(left[key] and right[key] and left[key] != right[key], "one execution used twice")
    check((left["threadId"], left["turnId"]) != (right["threadId"], right["turnId"]), "one turn used twice")
    for index in (0, 1):
        verify_member(call, detail, index)
    check(call("group/get", groupId=group_id)["group"] == detail, "group changed during verification")
    return {"independentRuns": 2, "originalsMatch": True, "decision": detail["decision"]}


def verify_screenshot(call, start, reference):
    capability = start["active"].get("screenshot.cite")
    check(capability and capability["enabled"], "enable screenshot.cite in this AVD first")
    item = call("get", type="screenshot", objectRef=reference)
    check(item["sourceResolution"] == "linked" and item["citable"], "no verified source")
    result = call("invoke", capId="screenshot.cite", revId=capability["revId"],
                  targets=[{"objectRef": reference, "sourceRev": item["sourceRev"]}])
    check(result["objectRef"] == reference and result["sourceRev"] == item["sourceRev"], "wrong draft source")
    check(result["sent"] is False and result["inserted"] is False, "unexpected draft effect")
    draft = result["draft"]
    check(draft["sourceUrl"] == item["sourceUrl"] and draft["title"] == item["title"], "wrong attribution")
    check(draft["text"] == "\n".join(filter(None, [item["title"], item["sourceUrl"]])), "wrong draft text")
    check(call("get", type="screenshot", objectRef=reference) == item, "source changed during verification")
    return {"verified": True, "sent": False, "inserted": False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    parser.add_argument("--group", help="existing groupId")
    parser.add_argument("--screenshot", help="selected Notebook objectRef")
    args = parser.parse_args()
    call = device(args.serial, args.avd)
    start = call("status")
    check(not start.get("readOnly"), "recovery root")
    if not args.group and not args.screenshot:
        groups = call("group/get")["groups"]
        shots = call("list", type="screenshot", limit=20)
        print(json.dumps({"preflightOnly": True, "groups": len(groups),
                          "citableInFirstPage": sum(bool(item["citable"]) for item in shots["items"]),
                          "hasMoreScreenshots": shots["hasMore"]}))
        return
    report = {}
    if args.group:
        report["group"] = verify_group(call, args.group)
    if args.screenshot:
        report["screenshot"] = verify_screenshot(call, start, args.screenshot)
    check(call("status") == start, "capability graph changed during verification")
    print(json.dumps(report))


if __name__ == "__main__":
    main()

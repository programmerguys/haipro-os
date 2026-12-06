#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Push a signed HaiPro OS hot update to the paired phone, and optionally wait for its result.

    ota-push.py --node-id mac-mini --secret-file ~/.haipro-bridge/mac-mini.key
                (--manifest-url URL | --manifest-file DIR/manifest.json)
                [--bridge-url http://127.0.0.1:8787 | --adb [--adb-serial SERIAL]]
                [--dry-run] [--components broker,assistant,agent] [--request-id ID]
                [--wait SECONDS] [--reports-dir ~/.haipro-bridge/ota-reports]

The command is an ``ota.apply`` connector event, signed with the node's bridge secret: by default it
is queued on the running ``haipro-node-bridge.py`` (``POST /v1/events/emit``) and reaches the phone with
its next ``remote/events/poll`` (Taku Connect relay or direct); ``--adb`` hands it to the phone's
``remote/ingest`` over adb instead. The phone accepts it only from a node listed in its OTA
``pushNodes`` with ``allowRemotePush`` on, and still verifies the manifest's own signature and every
artifact's SHA-256 before it touches anything (two independent signatures).

The phone answers with an ``ota.report`` task on this node's bridge, which writes
``<reports-dir>/<requestId>.json``; ``--wait`` polls that file. Exit codes: 0 succeeded / up to date /
verified, 1 failed / rolled back / rejected, 2 usage or signing error, 3 no answer in time.
"""
import argparse
import json
import os
import pathlib
import sys
import time
import uuid

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import otalib  # noqa: E402

DEFAULT_REPORTS = os.path.join(os.path.expanduser("~"), ".haipro-bridge", "ota-reports")
MAX_INLINE_MANIFEST = 8000  # Leaves room in the bridge's 12 KB queued event.
OK_STATES = ("succeeded", "up_to_date", "verified")


def event_data(request_id, manifest_url=None, manifest=None, dry_run=False, components=None):
    if bool(manifest_url) == (manifest is not None):
        raise otalib.OtaError("SOURCE_REQUIRED")
    if not otalib.REQUEST_ID.match(request_id):
        raise otalib.OtaError("REQUEST_ID_INVALID")
    data = {"requestId": request_id}
    if manifest is None:
        otalib.validate_base_url(manifest_url.rsplit("/", 1)[0])
        if not manifest_url.endswith(".json"):
            raise otalib.OtaError("MANIFEST_URL_INVALID")
        data["manifestUrl"] = manifest_url
    else:
        if not isinstance(manifest, dict) or manifest.get("schema") != otalib.ENVELOPE_SCHEMA:
            raise otalib.OtaError("MANIFEST_INVALID")
        if len(json.dumps(manifest, separators=(",", ":"))) > MAX_INLINE_MANIFEST:
            raise otalib.OtaError("MANIFEST_TOO_LARGE_FOR_EVENT")
        data["manifest"] = manifest
    if dry_run:
        data["dryRun"] = True
    if components:
        unknown = [c for c in components if c not in otalib.COMPONENTS]
        if unknown:
            raise otalib.OtaError("COMPONENTS_INVALID")
        data["components"] = list(components)
    return data


def push(bridge, node_id, secret, data, bridge_url=None, adb=False, adb_serial=None, runner=None):
    """Queue (or adb-deliver) one signed ota.apply event; returns a short description."""
    event_id = "evt-ota-" + data["requestId"]
    summary = "HaiPro OS update " + ("dry run" if data.get("dryRun") else "apply")
    if adb:
        request = bridge.ingest_request(node_id, secret, bridge.connector_event(node_id, otalib.TOPIC, summary, data, event_id))
        deliverer = bridge.Deliverer("adb", serial=adb_serial) if runner is None else bridge.Deliverer("adb", serial=adb_serial, runner=runner)
        deliverer.deliver(request)
        return "delivered {} over adb".format(event_id)
    body, headers = bridge.emit_request(node_id, secret, otalib.TOPIC, summary, data, event_id)
    result = bridge.post_emit((bridge_url or "http://127.0.0.1:8787").rstrip("/"), body, headers)
    return "queued {} as seq {}{}".format(result.get("eventId"), result.get("seq"), " (duplicate)" if result.get("duplicate") else "")


def wait_for_report(reports_dir, request_id, timeout, interval=2.0, clock=time.monotonic, sleep=time.sleep):
    """The phone's ota.report for this request, or None after ``timeout`` seconds."""
    path = pathlib.Path(reports_dir, request_id + ".json")
    deadline = clock() + timeout
    while True:
        if path.is_file():
            try:
                return json.loads(path.read_text(encoding="utf-8"))
            except ValueError:
                pass  # Being written; the bridge renames atomically, so this is rare.
        if clock() >= deadline:
            return None
        sleep(interval)


def main(argv=None):
    parser = argparse.ArgumentParser(description="Push a signed HaiPro OS hot update to the phone")
    parser.add_argument("--node-id", default=os.environ.get("HAIPRO_NODE_ID", ""))
    parser.add_argument("--secret-file", default=os.environ.get("HAIPRO_NODE_SECRET_FILE"), help="the bridge's owner-only node secret")
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--manifest-url", help="URL the phone fetches (https, or http to a host in its trustedHosts)")
    source.add_argument("--manifest-file", help="send this signed manifest inline in the event")
    parser.add_argument("--bridge-url", default="http://127.0.0.1:8787")
    parser.add_argument("--adb", action="store_true", help="deliver through adb remote/ingest instead of the bridge queue")
    parser.add_argument("--adb-serial")
    parser.add_argument("--dry-run", action="store_true", help="phone verifies, downloads and self-tests only")
    parser.add_argument("--components", help="comma-separated subset of broker,assistant,agent")
    parser.add_argument("--request-id", help="default: random")
    parser.add_argument("--wait", type=int, default=0, help="seconds to wait for the phone's report (0: do not wait)")
    parser.add_argument("--reports-dir", default=DEFAULT_REPORTS, help="where the bridge's ota.report task writes results")
    args = parser.parse_args(argv)
    try:
        bridge = otalib.load_bridge()
        if not bridge.NODE_ID.match(args.node_id or ""):
            raise otalib.OtaError("NODE_ID_INVALID")
        secret = bridge.load_secret(args.secret_file)
        manifest = json.loads(pathlib.Path(args.manifest_file).read_text(encoding="utf-8")) if args.manifest_file else None
        request_id = args.request_id or "ota-" + uuid.uuid4().hex[:16]
        components = [c.strip() for c in args.components.split(",") if c.strip()] if args.components else None
        data = event_data(request_id, args.manifest_url, manifest, args.dry_run, components)
        print(push(bridge, args.node_id, secret, data, args.bridge_url, args.adb, args.adb_serial))
        print("request " + request_id)
    except otalib.OtaError as error:
        sys.stderr.write("error: {}\n".format(error.code))
        return 2
    except Exception as error:  # BridgeError from the bridge module (signing, unreachable bridge).
        sys.stderr.write("error: {}\n".format(getattr(error, "code", type(error).__name__)))
        return 2
    if args.wait <= 0:
        return 0
    report = wait_for_report(args.reports_dir, request_id, args.wait)
    if report is None:
        sys.stderr.write("no report from the phone within {} s (check ota/status on the phone)\n".format(args.wait))
        return 3
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0 if report.get("state") in OK_STATES else 1


if __name__ == "__main__":
    sys.exit(main())

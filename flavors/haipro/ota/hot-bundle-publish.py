#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Sign a Taku Agent hot JS bundle for the A/B hot-slot safety belt (M1.1).

    hot-bundle-publish.py sign --signing-key KEY --bundle FILE --build-id ID --rollback-index N
                               --out-dir DIR [--min-abi 1] [--drill withhold-commit|crash-early]
    hot-bundle-publish.py trust --signing-key KEY            # trust.json (public key only) on stdout
    hot-bundle-publish.py drill-commands --out-dir DIR [--serial SERIAL]

``sign`` writes ``DIR/index.android.bundle`` and ``DIR/manifest.json``: the ``haipro.hot-bundle/1``
payload, signed with the same Ed25519 key format and envelope rules as the system OTA (otalib), so
the phone's HotBundleVerifier checks it exactly like ``ota/apply`` checks an OTA manifest.

The phone only trusts keys from read-only locations (APK asset ``hot-bundle/trust.json`` or
``/system_ext/etc/haipro/hot-bundle-trust.json``); ``trust`` prints that file. ``drill-commands`` prints
the adb root commands that drop a signed bundle into the app's root-only inbox for a poison drill.
Keys stay outside the repository; nothing here reads or prints a private key.
"""
import argparse
import base64
import hashlib
import json
import pathlib
import re
import shutil
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import otalib  # noqa: E402

ENVELOPE_SCHEMA = "haipro.hot-bundle-signed/1"
PAYLOAD_SCHEMA = "haipro.hot-bundle/1"
TRUST_SCHEMA = "haipro.hot-bundle-trust/1"
BUNDLE_FILE = "index.android.bundle"
MAX_BUNDLE_BYTES = 64 * 1024 * 1024
BUILD_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}\Z")
DRILLS = ("withhold-commit", "crash-early")
PACKAGE = "org.agentos.agent"


def build_payload(build_id, rollback_index, min_abi, bundle, drill=None, created_at=None):
    if not BUILD_ID.match(build_id or ""):
        raise otalib.OtaError("BUILD_ID_INVALID")
    if rollback_index < 0 or min_abi < 0:
        raise otalib.OtaError("INDEX_INVALID")
    if drill is not None and drill not in DRILLS:
        raise otalib.OtaError("DRILL_INVALID")
    size = pathlib.Path(bundle).stat().st_size
    if size <= 0 or size > MAX_BUNDLE_BYTES:
        raise otalib.OtaError("BUNDLE_SIZE_INVALID")
    payload = {"schema": PAYLOAD_SCHEMA, "buildId": build_id, "rollbackIndex": rollback_index, "minAbi": min_abi,
               "createdAt": int(created_at if created_at is not None else time.time()),
               "bundle": {"file": BUNDLE_FILE, "sha256": otalib.sha256_file(bundle), "size": size}}
    if drill:
        payload["drill"] = drill
    return json.dumps(payload, sort_keys=True, separators=(",", ":"))


def sign(args):
    payload = build_payload(args.build_id, args.rollback_index, args.min_abi, args.bundle, args.drill)
    envelope = otalib.sign(payload, otalib.ALG_ED25519, args.signing_key)
    envelope["schema"] = ENVELOPE_SCHEMA  # the signature covers only the payload bytes
    out = pathlib.Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(args.bundle, out / BUNDLE_FILE)
    temp = out / "manifest.json.tmp"
    temp.write_text(json.dumps(envelope, indent=2) + "\n", encoding="utf-8")
    temp.replace(out / "manifest.json")
    print(json.dumps({"buildId": args.build_id, "rollbackIndex": args.rollback_index, "keyId": envelope["signature"]["keyId"],
                      "out": str(out)}))


def trust_document(spki_der):
    key_id = "ed25519:" + hashlib.sha256(spki_der).hexdigest()[:16]
    return {"schema": TRUST_SCHEMA, "keys": [{"keyId": key_id, "spki": base64.b64encode(spki_der).decode("ascii")}]}


def trust(args):
    print(json.dumps(trust_document(otalib.ed25519_public_der(args.signing_key)), indent=2))


def drill_commands(args):
    adb = "adb" + (f" -s {args.serial}" if args.serial else "")
    inbox = f"/data/user/0/{PACKAGE}/files/hot_inbox"
    out = pathlib.Path(args.out_dir)
    lines = [
        f"{adb} shell 'mkdir -p {inbox}'",
        f"{adb} push {out / BUNDLE_FILE} {inbox}/{BUNDLE_FILE}",
        f"{adb} push {out / 'manifest.json'} {inbox}/manifest.json",
        f"{adb} shell 'u=$(stat -c %u /data/user/0/{PACKAGE}); chown -R $u:$u {inbox}; restorecon -R {inbox}'",
        f"{adb} shell am force-stop {PACKAGE}   # cold start 1 stages the inbox into the inactive slot",
        f"{adb} shell monkey -p {PACKAGE} -c android.intent.category.LAUNCHER 1",
        f"{adb} shell cat {inbox}/last_result.json",
        f"{adb} shell am force-stop {PACKAGE}   # cold start 2 runs the staged build on TRIAL",
        f"{adb} shell monkey -p {PACKAGE} -c android.intent.category.LAUNCHER 1",
        f"{adb} logcat -d -s HotBundle",
        f"{adb} shell cat /data/user/0/{PACKAGE}/files/hot_slots/active_slot.json /data/user/0/{PACKAGE}/files/hot_slots/quarantine.list",
    ]
    print("\n".join(lines))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    s = sub.add_parser("sign")
    s.add_argument("--signing-key", required=True)
    s.add_argument("--bundle", required=True)
    s.add_argument("--build-id", required=True)
    s.add_argument("--rollback-index", type=int, required=True)
    s.add_argument("--min-abi", type=int, default=1)
    s.add_argument("--drill", choices=DRILLS)
    s.add_argument("--out-dir", required=True)
    t = sub.add_parser("trust")
    t.add_argument("--signing-key", required=True)
    d = sub.add_parser("drill-commands")
    d.add_argument("--out-dir", required=True)
    d.add_argument("--serial")
    args = parser.parse_args(argv)
    try:
        {"sign": sign, "trust": trust, "drill-commands": drill_commands}[args.command](args)
    except otalib.OtaError as error:
        print(json.dumps({"error": error.code}), file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())

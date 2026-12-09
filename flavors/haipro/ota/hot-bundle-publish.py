#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Sign a Taku Agent hot JS bundle for the A/B hot-slot safety belt (M1.1) and the L2 split hot cut (M1.3).

    hot-bundle-publish.py sign --signing-key KEY --bundle FILE --build-id ID --rollback-index N
                               --out-dir DIR [--min-abi 1] [--drill withhold-commit|crash-early]
    hot-bundle-publish.py sign-split --signing-key KEY --vendor vendor.hbc --app app.hbc [--app-alt app.base.hbc]
                               [--base-dir PREVIOUS_OUT_DIR] --build-id ID --rollback-index N --out-dir DIR
    hot-bundle-publish.py verify-split --trust trust.json --dir DIR [--base-dir PREVIOUS_OUT_DIR]
    hot-bundle-publish.py trust --signing-key KEY            # trust.json (public key only) on stdout
    hot-bundle-publish.py drill-commands --out-dir DIR [--serial SERIAL]

``sign-split`` writes a ``haipro.hot-bundle/2`` (layout ``split-hbc``) build: ``DIR/{manifest.json,vendor.hbc,
app.hbc}`` plus, when ``--base-dir`` names the previous signed split build, ``DIR/delta/`` holding the same
manifest and only the KB-sized HPD1 patches (``hpdiff.py``) — what actually travels to the phone. An unchanged
vendor layer is signed as ``reuse`` (the phone hard-links its own copy). With ``--app-alt`` (the same app layer
compiled with ``hermesc -base-bytecode=<base app.hbc>``) both candidates are diffed and the smaller patch's
compile becomes the canonical ``app.hbc``: both are valid compiles of the same source, and which one diffs
smaller depends on the edit (numeric edits favour the plain compile, new strings the pinned string table).
``verify-split`` re-checks the signature, rebuilds every patched layer from the base exactly as the phone
does, and compares SHA-256s.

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
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import hpdiff  # noqa: E402
import otalib  # noqa: E402

ENVELOPE_SCHEMA = "haipro.hot-bundle-signed/1"
PAYLOAD_SCHEMA = "haipro.hot-bundle/1"
PAYLOAD_SCHEMA_V2 = "haipro.hot-bundle/2"
LAYOUT_SPLIT = "split-hbc"
SPLIT_FILES = ("vendor.hbc", "app.hbc")
PATCH_SUFFIX = ".hpd1"
DELTA_DIR = "delta"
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


def _check_common(build_id, rollback_index, min_abi, drill):
    if not BUILD_ID.match(build_id or ""):
        raise otalib.OtaError("BUILD_ID_INVALID")
    if rollback_index < 0 or min_abi < 0:
        raise otalib.OtaError("INDEX_INVALID")
    if drill is not None and drill not in DRILLS:
        raise otalib.OtaError("DRILL_INVALID")


def layer_entry(name, data):
    if not 0 < len(data) <= MAX_BUNDLE_BYTES:
        raise otalib.OtaError("BUNDLE_SIZE_INVALID")
    return {"file": name, "sha256": hashlib.sha256(data).hexdigest(), "size": len(data)}


def build_split_payload(build_id, rollback_index, min_abi, layers, patches=(), drill=None, created_at=None):
    """``layers``: {"vendor.hbc": bytes, "app.hbc": bytes}; ``patches``: manifest patch entries."""
    _check_common(build_id, rollback_index, min_abi, drill)
    entries = [layer_entry(name, layers[name]) for name in SPLIT_FILES]
    if sum(e["size"] for e in entries) > MAX_BUNDLE_BYTES:
        raise otalib.OtaError("BUNDLE_SIZE_INVALID")
    payload = {"schema": PAYLOAD_SCHEMA_V2, "buildId": build_id, "rollbackIndex": rollback_index, "minAbi": min_abi,
               "createdAt": int(created_at if created_at is not None else time.time()), "layout": LAYOUT_SPLIT,
               "layers": entries}
    if patches:
        payload["patches"] = list(patches)
    if drill:
        payload["drill"] = drill
    return json.dumps(payload, sort_keys=True, separators=(",", ":"))


def read_payload(directory):
    envelope = json.loads((pathlib.Path(directory) / "manifest.json").read_text(encoding="utf-8"))
    return envelope, json.loads(envelope["payload"])


def plan_split(vendor, app_candidates, base_dir):
    """Chooses the canonical app compile and the per-layer deliveries against ``base_dir``.

    Returns (layers, patches, patch_bytes, report). Without a base every layer ships in full.
    """
    report = {"candidates": {}}
    if base_dir is None:
        return {"vendor.hbc": vendor, "app.hbc": app_candidates[0][1]}, [], {}, report
    _, base = read_payload(base_dir)
    if base.get("schema") != PAYLOAD_SCHEMA_V2:
        raise otalib.OtaError("BASE_NOT_SPLIT")
    base_files = {name: (pathlib.Path(base_dir) / name).read_bytes() for name in SPLIT_FILES}
    for entry in base["layers"]:
        if hashlib.sha256(base_files[entry["file"]]).hexdigest() != entry["sha256"]:
            raise otalib.OtaError("BASE_CORRUPT")
    patches, patch_bytes = [], {}
    base_ref = {"baseBuildId": base["buildId"]}
    best = None
    for label, data in app_candidates:
        t0 = time.perf_counter()
        delta = hpdiff.diff(base_files["app.hbc"], data)
        report["candidates"][label] = {"size": len(data), "patch": len(delta), "diffMs": round((time.perf_counter() - t0) * 1000, 1)}
        if best is None or len(delta) < len(best[2]):
            best = (label, data, delta)
    label, app, app_patch = best
    report["chosen"] = label
    layers = {"vendor.hbc": vendor, "app.hbc": app}
    for name, data, delta in (("vendor.hbc", vendor, None), ("app.hbc", app, app_patch)):
        base_sha = hashlib.sha256(base_files[name]).hexdigest()
        if data == base_files[name]:
            patches.append(dict(base_ref, file=name, codec="reuse", baseSha256=base_sha))
            continue
        delta = delta if delta is not None else hpdiff.diff(base_files[name], data)
        if len(delta) >= len(data):
            continue  # a patch that is not smaller than the file is pointless: ship the file
        patch_bytes[name + PATCH_SUFFIX] = delta
        patches.append(dict(base_ref, file=name, codec="hpd1", baseSha256=base_sha, patchFile=name + PATCH_SUFFIX,
                            patchSha256=hashlib.sha256(delta).hexdigest(), patchSize=len(delta)))
    return layers, patches, patch_bytes, report


def _write_atomic(path, data):
    temp = path.with_name(path.name + ".tmp")
    temp.write_bytes(data)
    temp.replace(path)


def sign_split(args):
    vendor = pathlib.Path(args.vendor).read_bytes()
    candidates = [("plain", pathlib.Path(args.app).read_bytes())]
    if args.app_alt:
        candidates.append(("base-bytecode", pathlib.Path(args.app_alt).read_bytes()))
    _check_common(args.build_id, args.rollback_index, args.min_abi, args.drill)
    layers, patches, patch_bytes, report = plan_split(vendor, candidates, args.base_dir)
    payload = build_split_payload(args.build_id, args.rollback_index, args.min_abi, layers, patches, args.drill)
    envelope = otalib.sign(payload, otalib.ALG_ED25519, args.signing_key)
    envelope["schema"] = ENVELOPE_SCHEMA  # the signature covers only the payload bytes
    manifest = (json.dumps(envelope, indent=2) + "\n").encode("utf-8")
    out = pathlib.Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    for name, data in layers.items():
        _write_atomic(out / name, data)
    delivery = {name: len(data) for name, data in layers.items()}
    if patches:
        delta = out / DELTA_DIR
        delta.mkdir(exist_ok=True)
        for stale in delta.iterdir():
            stale.unlink()
        for name, data in patch_bytes.items():
            _write_atomic(delta / name, data)
        # Layers with neither reuse nor a patch must travel in full even in the delta delivery.
        covered = {p["file"] for p in patches}
        for name in SPLIT_FILES:
            if name not in covered:
                _write_atomic(delta / name, layers[name])
        _write_atomic(delta / "manifest.json", manifest)
        delivery = {p.name: p.stat().st_size for p in sorted(delta.iterdir()) if p.name != "manifest.json"}
    _write_atomic(out / "manifest.json", manifest)
    print(json.dumps({"buildId": args.build_id, "rollbackIndex": args.rollback_index, "keyId": envelope["signature"]["keyId"],
                      "out": str(out), "layers": {k: len(v) for k, v in layers.items()},
                      "patches": [{k: p[k] for k in ("file", "codec") if k in p} | ({"size": p["patchSize"]} if "patchSize" in p else {})
                                  for p in patches],
                      "delivery": delivery, "deliveryBytes": sum(delivery.values()), **report}))


def _verify_signature(envelope, spki_der):
    if envelope.get("schema") != ENVELOPE_SCHEMA or envelope.get("signature", {}).get("alg") != otalib.ALG_ED25519:
        raise otalib.OtaError("MANIFEST_INVALID")
    if envelope["signature"].get("keyId") != "ed25519:" + hashlib.sha256(spki_der).hexdigest()[:16]:
        raise otalib.OtaError("KEY_MISMATCH")
    with tempfile.TemporaryDirectory() as scratch:
        pub, src, sig = (pathlib.Path(scratch, n) for n in ("pub.der", "payload", "sig"))
        pub.write_bytes(spki_der)
        src.write_bytes(envelope["payload"].encode("utf-8"))
        sig.write_bytes(base64.b64decode(envelope["signature"]["value"], validate=True))
        result = subprocess.run([otalib._openssl(), "pkeyutl", "-verify", "-pubin", "-keyform", "DER", "-inkey", str(pub), "-rawin",
                                 "-in", str(src), "-sigfile", str(sig)], capture_output=True)
    if result.returncode != 0:
        raise otalib.OtaError("SIGNATURE_INVALID")


def verify_split_dir(directory, spki_der, base_dir=None):
    """Rebuilds every layer from ``directory`` (+ ``base_dir`` for patches) the way the phone does."""
    directory = pathlib.Path(directory)
    envelope, payload = read_payload(directory)
    _verify_signature(envelope, spki_der)
    if payload.get("schema") != PAYLOAD_SCHEMA_V2 or payload.get("layout") != LAYOUT_SPLIT:
        raise otalib.OtaError("MANIFEST_INVALID")
    patches = {p["file"]: p for p in payload.get("patches", [])}
    rebuilt = {}
    for entry in payload["layers"]:
        name = entry["file"]
        full = directory / name
        if full.is_file():
            data = full.read_bytes()
        else:
            patch = patches.get(name)
            if patch is None or base_dir is None:
                raise otalib.OtaError("LAYER_MISSING")
            base = (pathlib.Path(base_dir) / name).read_bytes()
            if hashlib.sha256(base).hexdigest() != patch["baseSha256"]:
                raise otalib.OtaError("BASE_MISMATCH")
            if patch["codec"] == "reuse":
                data = base
            else:
                blob = (directory / patch["patchFile"]).read_bytes()
                if len(blob) != patch["patchSize"] or hashlib.sha256(blob).hexdigest() != patch["patchSha256"]:
                    raise otalib.OtaError("PATCH_SHA_MISMATCH")
                try:
                    data = hpdiff.apply(base, blob)
                except hpdiff.PatchError as error:
                    raise otalib.OtaError(error.code) from None
        if len(data) != entry["size"] or hashlib.sha256(data).hexdigest() != entry["sha256"]:
            raise otalib.OtaError("SHA_MISMATCH")
        rebuilt[name] = data
    return payload, rebuilt


def verify_split(args):
    trust = json.loads(pathlib.Path(args.trust).read_text(encoding="utf-8"))
    errors = []
    for key in trust["keys"]:
        try:
            payload, rebuilt = verify_split_dir(args.dir, base64.b64decode(key["spki"]), args.base_dir)
        except otalib.OtaError as error:
            errors.append(error.code)
            continue
        print(json.dumps({"buildId": payload["buildId"], "verified": sorted(rebuilt), "keyId": key["keyId"]}))
        return
    raise otalib.OtaError(errors[-1] if errors else "NO_TRUST")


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
    # Single bundle (v1) or a split delivery (v2: whatever layers / *.hpd1 patches the directory holds).
    names = [BUNDLE_FILE] if (out / BUNDLE_FILE).is_file() else \
        [n for n in (*SPLIT_FILES, *(f + PATCH_SUFFIX for f in SPLIT_FILES)) if (out / n).is_file()] or [BUNDLE_FILE]
    lines = [
        f"{adb} shell 'mkdir -p {inbox}'",
        *(f"{adb} push {out / name} {inbox}/{name}" for name in names),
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
    ss = sub.add_parser("sign-split")
    ss.add_argument("--signing-key", required=True)
    ss.add_argument("--vendor", required=True)
    ss.add_argument("--app", required=True)
    ss.add_argument("--app-alt", help="the app layer compiled with hermesc -base-bytecode=<base app.hbc>")
    ss.add_argument("--base-dir", help="the previous signed split build (its out dir)")
    ss.add_argument("--build-id", required=True)
    ss.add_argument("--rollback-index", type=int, required=True)
    ss.add_argument("--min-abi", type=int, default=1)
    ss.add_argument("--drill", choices=DRILLS)
    ss.add_argument("--out-dir", required=True)
    vs = sub.add_parser("verify-split")
    vs.add_argument("--trust", required=True)
    vs.add_argument("--dir", required=True)
    vs.add_argument("--base-dir")
    t = sub.add_parser("trust")
    t.add_argument("--signing-key", required=True)
    d = sub.add_parser("drill-commands")
    d.add_argument("--out-dir", required=True)
    d.add_argument("--serial")
    args = parser.parse_args(argv)
    try:
        {"sign": sign, "sign-split": sign_split, "verify-split": verify_split, "trust": trust,
         "drill-commands": drill_commands}[args.command](args)
    except otalib.OtaError as error:
        print(json.dumps({"error": error.code}), file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Sign and publish a HaiPro OS hot update (Broker jar, Assistant APK, Agent APK).

    ota-publish.py [publish] --signing-key KEY --out-dir DIR [--base-url URL]
                   [--broker JAR] [--assistant-apk APK] [--agent-apk APK]
                   [--git-sha SHA] [--version TEXT] [--created-at UNIX]
    ota-publish.py gen-key --alg hmac-sha256|ed25519 --out KEY
    ota-publish.py public-key --signing-key KEY
    ota-publish.py verify --manifest DIR/manifest.json (--signing-key KEY | --public-key B64) [--dir DIR]

Without artifact flags, ``publish`` takes whichever standard build outputs exist (like
hotpush-wifi.sh). It copies each artifact into ``--out-dir`` under its standard name, computes size
and SHA-256, and writes the signed ``manifest.json`` last (atomic rename), so a server never offers
a manifest whose files are not all there. Keys live outside the repository; see README.md.
"""
import argparse
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import otalib  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parents[3]
COMMANDS = ("publish", "gen-key", "public-key", "verify")


def git_sha(root):
    try:
        return subprocess.run(["git", "-C", str(root), "rev-parse", "HEAD"], capture_output=True, text=True, check=True).stdout.strip()
    except (OSError, subprocess.CalledProcessError):
        raise otalib.OtaError("GIT_SHA_REQUIRED")


def artifacts_from(args):
    chosen = {"broker": args.broker, "assistant": args.assistant_apk, "agent": args.agent_apk}
    if not any(chosen.values()):
        chosen = {name: str(ROOT / rel) for name, rel in otalib.STANDARD_OUTPUTS.items() if (ROOT / rel).is_file()}
    chosen = {name: pathlib.Path(path) for name, path in chosen.items() if path}
    if not chosen:
        raise otalib.OtaError("NO_ARTIFACTS")
    for name, path in chosen.items():
        if not path.is_file() or path.stat().st_size == 0:
            raise otalib.OtaError("ARTIFACT_MISSING:" + name)
    return chosen


def publish(args):
    alg = args.alg or otalib.detect_alg(args.signing_key)
    key_id = otalib.key_id(alg, args.signing_key)  # Fails early on a weak or group-readable key.
    sources = artifacts_from(args)
    out = pathlib.Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    artifacts = {}
    for name, source in sources.items():
        file_name = otalib.COMPONENTS[name][0]
        target = out / file_name
        with tempfile.NamedTemporaryFile(dir=str(out), prefix="." + file_name, delete=False) as temp:
            with open(source, "rb") as handle:
                shutil.copyfileobj(handle, temp)
            temp.flush()
            os.fsync(temp.fileno())
        os.chmod(temp.name, 0o644)
        os.replace(temp.name, target)
        entry = {"file": file_name, "sha256": otalib.sha256_file(target), "size": target.stat().st_size}
        if otalib.COMPONENTS[name][1]:
            entry["package"] = otalib.COMPONENTS[name][1]
        artifacts[name] = entry
    sha = args.git_sha or git_sha(ROOT)
    payload = otalib.build_payload(sha, args.version or "HaiPro OS " + sha[:12], args.created_at or int(time.time()),
                                   args.base_url, artifacts)
    envelope = otalib.sign(payload, alg, args.signing_key)
    otalib.check_artifacts(otalib.verify(envelope, alg, args.signing_key), out)
    manifest = out / "manifest.json"
    with tempfile.NamedTemporaryFile("w", dir=str(out), prefix=".manifest", delete=False, encoding="utf-8") as temp:
        json.dump(envelope, temp, separators=(",", ":"), ensure_ascii=False)
        temp.write("\n")
        temp.flush()
        os.fsync(temp.fileno())
    os.chmod(temp.name, 0o644)
    os.replace(temp.name, manifest)
    print("manifest {} (gitSha {}, key {})".format(manifest, sha[:12], key_id))
    for name, entry in artifacts.items():
        print("  {:<9} {:<26} {:>11} bytes  sha256 {}".format(name, entry["file"], entry["size"], entry["sha256"]))
    return 0


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    if not argv or argv[0] not in COMMANDS + ("-h", "--help"):
        argv.insert(0, "publish")
    parser = argparse.ArgumentParser(description="Sign and publish a HaiPro OS hot update")
    commands = parser.add_subparsers(dest="command", required=True)
    pub = commands.add_parser("publish", help="copy artifacts and write the signed manifest.json (default)")
    pub.add_argument("--signing-key", required=True, help="owner-only HMAC secret file or Ed25519 PEM (outside the repository)")
    pub.add_argument("--alg", choices=(otalib.ALG_HMAC, otalib.ALG_ED25519), help="default: detected from the key file")
    pub.add_argument("--out-dir", required=True, help="directory ota-serve.py serves")
    pub.add_argument("--base-url", help="where the phone downloads the artifacts (default: next to manifest.json)")
    pub.add_argument("--broker", help="Broker jar (default " + otalib.STANDARD_OUTPUTS["broker"] + ")")
    pub.add_argument("--assistant-apk", help="Assistant APK (default " + otalib.STANDARD_OUTPUTS["assistant"] + ")")
    pub.add_argument("--agent-apk", help="Agent APK (default " + otalib.STANDARD_OUTPUTS["agent"] + ")")
    pub.add_argument("--git-sha", help="default: git rev-parse HEAD of this checkout")
    pub.add_argument("--version", help="display version (default 'HaiPro OS <sha>')")
    pub.add_argument("--created-at", type=int, help="Unix seconds (default now); the phone refuses manifests older than the last applied one")
    gen = commands.add_parser("gen-key", help="create a new owner-only signing key (never overwrites)")
    gen.add_argument("--alg", choices=(otalib.ALG_HMAC, otalib.ALG_ED25519), default=otalib.ALG_ED25519)
    gen.add_argument("--out", required=True)
    pk = commands.add_parser("public-key", help="print what the phone's ota/config needs (never the secret)")
    pk.add_argument("--signing-key", required=True)
    ver = commands.add_parser("verify", help="verify a manifest (and optionally the artifacts next to it)")
    ver.add_argument("--manifest", required=True)
    ver.add_argument("--signing-key")
    ver.add_argument("--public-key", help="base64 Ed25519 SubjectPublicKeyInfo")
    ver.add_argument("--dir", help="check every artifact's size and SHA-256 in this directory")
    args = parser.parse_args(argv)
    try:
        if args.command == "publish":
            return publish(args)
        if args.command == "gen-key":
            path = otalib.generate_key(args.alg, args.out)
            print("wrote {} ({}, mode 0600); keep it out of any repository".format(path, args.alg))
            print("key id: " + otalib.key_id(args.alg, path))
            return 0
        if args.command == "public-key":
            alg = otalib.detect_alg(args.signing_key)
            config = {"alg": alg}
            if alg == otalib.ALG_ED25519:
                import base64
                config["publicKey"] = base64.b64encode(otalib.ed25519_public_der(args.signing_key)).decode("ascii")
            else:
                config["hmacSecretFile"] = "/data/local/agentos/runtime/haipro/secrets/ota.key"
            print(json.dumps({"keyId": otalib.key_id(alg, args.signing_key), "otaConfig": config}, indent=2))
            return 0
        if not args.signing_key and not args.public_key:
            sys.stderr.write("error: verify needs the key the manifest was signed with: --signing-key KEY (HMAC secret or Ed25519 PEM) "
                             "or --public-key B64 (Ed25519 only)\n")
            return 2
        try:
            envelope = json.loads(pathlib.Path(args.manifest).read_text(encoding="utf-8"))
        except OSError as error:
            sys.stderr.write("error: cannot read manifest {}: {}\n".format(args.manifest, error.strerror or error))
            return 2
        except ValueError:
            sys.stderr.write("error: manifest {} is not JSON\n".format(args.manifest))
            return 2
        alg = (envelope.get("signature") or {}).get("alg", "") if isinstance(envelope, dict) else ""
        if alg == otalib.ALG_HMAC and not args.signing_key:
            sys.stderr.write("error: this manifest is HMAC-signed; verify it with --signing-key KEY (a public key cannot check HMAC)\n")
            return 2
        payload = otalib.verify(envelope, alg, args.signing_key, args.public_key)
        if args.dir:
            otalib.check_artifacts(payload, args.dir)
        print("valid: gitSha {} createdAt {} components {}".format(payload["gitSha"], payload["createdAt"], ",".join(sorted(payload["artifacts"]))))
        return 0
    except otalib.OtaError as error:
        sys.stderr.write("error: {}\n".format(error.code))
        return 2


if __name__ == "__main__":
    sys.exit(main())

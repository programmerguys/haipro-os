#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Regenerates the B3 golden vectors (Live-OS spec §5.8): a tiny synthetic split build, its evolve kit, Agent-style
module edits with their linked definitions, and manifests signed by the Python publisher.

    python3 flavors/haipro/tests/fixtures/liveos-hotpatch/generate.py [--check]

Needs node (build-evolve-kit.cjs) and an Ed25519-capable openssl (otalib). ``--check`` regenerates into a temporary
directory and fails when anything differs from the committed files.

The signing key is the TEST key derived from a public seed (SHA-256 of ``TEST_SEED_LABEL``): it signs nothing a
phone trusts, and deriving it keeps a private key file out of the repository while signatures stay deterministic
(Ed25519 is). MicroLinker / HotPatchSigner (Java, test-liveos-hotpatch-host.sh), build-evolve-kit.test.cjs and
HotPatchGoldenVerifyTest.kt (TakuAgent's HotBundleVerifier + slot manager) all read these files.
"""
import argparse
import base64
import filecmp
import hashlib
import importlib.util
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile

HERE = pathlib.Path(__file__).resolve().parent
REPO = HERE.parents[4]
OTA = REPO / "flavors" / "haipro" / "ota"
KIT_SCRIPT = REPO / "system" / "agent-app" / "scripts" / "build-evolve-kit.cjs"
sys.path.insert(0, str(OTA))
import otalib  # noqa: E402

_spec = importlib.util.spec_from_file_location("hot_bundle_publish", OTA / "hot-bundle-publish.py")
publish = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(publish)

TEST_SEED_LABEL = b"haipro.liveos-hotpatch.test-key/1"
PKCS8_PREFIX = bytes.fromhex("302e020100300506032b657004220420")
BASE_BUILD_ID = "hp-fixture-base"
CREATED_AT = 1796840000
GENERATED_AT_MS = 1796840000000
SEGMENT_MASK = (1 << 30) - 1
APP_BASE = 1 << 30


def fnv1a32(text):
    h = 0x811C9DC5
    for byte in text.encode("utf-8"):
        h ^= byte
        h = (h * 0x01000193) & 0xFFFFFFFF
    return h


def module_id(key):
    vendor = key.startswith("node_modules/") or key.startswith("\0")
    return (0 if vendor else APP_BASE) + (fnv1a32(key) & SEGMENT_MASK)


VENDOR = ["node_modules/react/index.js", "node_modules/react-native/index.js", "node_modules/metro-runtime/src/modules/asyncRequire.js"]

# (key, factory params, body with {N} placeholders → d[N] written by hand, dependency keys)
APP = [
    ("index.ts", "g,r,i,a,m,e,d", 'r(d[0]);', ["src/App.tsx"]),
    ("src/App.tsx", "g,r,i,a,m,e,d",
     "\"use strict\";Object.defineProperty(e,'__esModule',{value:!0});var t=r(d[0]),n=r(d[1]),o='r(d[0]) is text',"
     "s=`tpl ${r(d[2]).label} r(d[1]) ${`in ${n.x}`}`,c=/[\"'\\/]r\\(d\\[0\\]\\)/g,l=t.a/2/1,p=/r(d[0])x/.source,u=c.test(o)?1:0;"
     "/*r(d[1]) in a comment*/e.default=function(){return n.Feed(t,l,s,u,p)}",
     ["node_modules/react/index.js", "src/minusone/Feed.tsx", "../assistant/design-system/tokens.json"]),
    ("src/minusone/Feed.tsx", "g,_r,i,a,m,_e,d",
     "\"use strict\";var e=_r(d[0]),t=_r(d[1]);_e.Feed=function(n){return e.createElement(t.View,{style:{color:'#1B1B1B'}},n)};"
     "_e.x=1",
     ["node_modules/react/index.js", "node_modules/react-native/index.js"]),
    ("src/lazy.ts", "g,r,i,a,m,e,d",
     "async function c(){var{Panel:n}=await r(d[1])(d[0],d.paths);return n}e.load=c",
     ["src/minusone/Feed.tsx", "node_modules/metro-runtime/src/modules/asyncRequire.js"]),
    ("src/unused.ts", "g,r,_i,a,m,e,d", "var t=r(d[1]);e.v=t.version", ["node_modules/react/index.js", "node_modules/react-native/index.js"]),
    ("src/nodeps.ts", "g,r,i,a,m,e,_d", "e.n=function(a,b){var x=a++/2,y=(b)/2/1;return x+y}", []),
    ("../assistant/design-system/tokens.json", "g,r,i,a,m,e,d", "m.exports={label:\"tokens\",accent:\"#FF5A1F\"}", []),
]
NEW_MODULE = "src/minusone/Badge.tsx"


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data if isinstance(data, bytes) else data.encode("utf-8"))


def build_base(out):
    base = out / "base"
    rows = []
    for key in VENDOR:
        rows.append({"key": key, "id": module_id(key), "layer": "vendor", "deps": [], "hash": hashlib.sha256(key.encode()).hexdigest()[:32]})
    vendor_rows = [{"key": "__prelude__", "id": None, "layer": "vendor", "deps": [], "hash": "0" * 32}] + rows
    lines, app_rows = [], []
    for key, params, body, deps in APP:
        ids = [module_id(d) for d in deps]
        mid = module_id(key)
        lines.append("__d(function(%s){%s},%d,[%s]);" % (params, body, mid, ",".join(str(i) for i in ids)))
        app_rows.append({"key": key, "id": mid, "layer": "app", "deps": ids, "hash": hashlib.sha256(body.encode()).hexdigest()[:32]})
    lines.append("__r(%d);" % module_id("index.ts"))
    write(base / "app.js", "\n".join(lines) + "\n")
    write(base / "vendor.modules.json", json.dumps({"layer": "vendor", "collisions": [], "run": [], "vendorDigest": "f" * 64, "modules": vendor_rows}) + "\n")
    write(base / "app.modules.json", json.dumps({"layer": "app", "collisions": [], "run": [module_id("index.ts")], "vendorDigest": "f" * 64,
                                                 "modules": app_rows}) + "\n")
    # Stand-in layer bytes: the phone only compares digests and sizes; nothing here is evaluated.
    write(base / "vendor.hbc", b"HBC-FIXTURE-VENDOR\n" + b"v" * 61)
    write(base / "app.hbc", b"HBC-FIXTURE-APP\n" + b"a" * 48)
    return base


def node(*args):
    proc = subprocess.run(["node", str(KIT_SCRIPT), *args], capture_output=True, text=True)
    if proc.returncode != 0:
        raise SystemExit("build-evolve-kit.cjs failed: " + proc.stderr)
    return json.loads(proc.stdout)


def edits(out, kit):
    """Agent-style edits written next to the kit, plus the cases both linkers must refuse."""
    modules = kit / "modules"
    feed = (modules / "src%2Fminusone%2FFeed.tsx.module.js").read_text(encoding="utf-8")
    assert "'#1B1B1B'" in feed
    write(out / "edits" / "feed-color.module.js", feed.replace("'#1B1B1B'", "'#FF5A1F'"))
    write(out / "edits" / "app-multiline.module.js", "\r\n".join([
        "// @module src/App.tsx",
        '// @deps ["node_modules/react/index.js","src/minusone/Feed.tsx","../assistant/design-system/tokens.json"]',
        "\"use strict\";",
        "Object.defineProperty(e, '__esModule', {value: !0});",
        "var t = r( 'node_modules/react/index.js' ), n = r(\"src/minusone/Feed.tsx\"), b = r(\"src/minusone/Badge.tsx\");",
        "var o = 'r(\"src/never-linked.ts\") stays text';  // r(\"src/comment.ts\") too",
        "var s = `line one",
        "line two ${r(\"../assistant/design-system/tokens.json\").label}`;",
        "/* a block",
        "   comment */",
        "e.default = function () {",
        "  return n.Feed(t, b.Badge(s), o)",
        "}",
        "",
    ]))
    write(out / "edits" / "badge-new.module.js", "\n".join([
        "// @module " + NEW_MODULE,
        "var t=r(\"node_modules/react/index.js\");e.Badge=function(n){return t.createElement('Text',null,n)}",
        "",
    ]))
    rejects = [
        {"name": "unknown-dependency", "code": "HOTPATCH_DEP_UNKNOWN", "source": "// @module src/nodeps.ts\nr(\"src/missing.ts\")\n"},
        {"name": "unbalanced", "code": "HOTPATCH_MODULE_UNBALANCED", "source": "// @module src/nodeps.ts\nfunction x(){return [1,2}\n"},
        {"name": "unterminated-template", "code": "HOTPATCH_MODULE_UNBALANCED", "source": "// @module src/nodeps.ts\nvar s=`open ${1}\n"},
        {"name": "no-header", "code": "HOTPATCH_MODULE_HEADER", "source": "e.x=1\n"},
        {"name": "new-vendor-module", "code": "HOTPATCH_NEW_VENDOR_MODULE", "source": "// @module node_modules/leftpad/index.js\nm.exports=1\n"},
        {"name": "index-out-of-range", "code": "HOTPATCH_DEP_INDEX",
         "source": "// @module src/unused.ts\n// @deps [\"node_modules/react/index.js\"]\nvar t=r(d[3])\n"},
        {"name": "escaped-key", "code": "HOTPATCH_DEP_KEY_INVALID", "source": "// @module src/nodeps.ts\nr(\"src\\\\x.ts\")\n"},
        {"name": "bad-factory", "code": "HOTPATCH_MODULE_HEADER", "source": "// @module src/nodeps.ts\n// @factory function(g,r,r,a,m,e,d)\ne.x=1\n"},
    ]
    collide_id = module_id(NEW_MODULE)
    salted = APP_BASE + (fnv1a32(NEW_MODULE + "#1") & SEGMENT_MASK)
    vectors = {
        "schema": "haipro.liveos-hotpatch-vectors/1",
        "baseBuildId": BASE_BUILD_ID,
        "edits": ["feed-color.module.js", "badge-new.module.js", "app-multiline.module.js"],
        "rejects": rejects,
        "pathHash": [{"key": k, "id": module_id(k)} for k in ["src/App.tsx", NEW_MODULE, "node_modules/react/index.js", "src/路径/模块.tsx"]],
        "collision": {"key": NEW_MODULE, "taken": {"src/zz-squatter.ts": collide_id}, "expectId": salted},
        "createdAt": CREATED_AT,
        "overlay": {"buildId": "hp-2-fixture", "rollbackIndex": 2},
        "reset": {"buildId": "hp-3-base", "rollbackIndex": 3},
    }
    write(out / "vectors.json", json.dumps(vectors, indent=2, ensure_ascii=False) + "\n")
    return [out / "edits" / name for name in vectors["edits"]], vectors


def sign_all(out, base, overlay, vectors, key_path):
    vendor = (base / "vendor.hbc").read_bytes()
    app = (base / "app.hbc").read_bytes()

    def envelope(payload):
        env = otalib.sign(payload, otalib.ALG_ED25519, key_path)
        env["schema"] = publish.ENVELOPE_SCHEMA
        return (json.dumps(env, indent=2) + "\n").encode("utf-8")

    base_payload = publish.build_split_payload(BASE_BUILD_ID, 1, 1, {"vendor.hbc": vendor, "app.hbc": app}, created_at=CREATED_AT)
    write(out / "signed" / "base" / "manifest.json", envelope(base_payload))
    write(out / "signed" / "base" / "vendor.hbc", vendor)
    write(out / "signed" / "base" / "app.hbc", app)
    patches = [{"file": n, "codec": "reuse", "baseBuildId": BASE_BUILD_ID, "baseSha256": hashlib.sha256(d).hexdigest()}
               for n, d in (("vendor.hbc", vendor), ("app.hbc", app))]
    ov = vectors["overlay"]
    overlay_payload = publish.build_overlay_payload(ov["buildId"], ov["rollbackIndex"], 1, {"vendor.hbc": vendor, "overlay.hbc": overlay, "app.hbc": app},
                                                    BASE_BUILD_ID, patches, created_at=CREATED_AT)
    write(out / "signed" / "overlay" / "payload.json", overlay_payload)
    write(out / "signed" / "overlay" / "manifest.json", envelope(overlay_payload))
    write(out / "signed" / "overlay" / "overlay.hbc", overlay)
    rs = vectors["reset"]
    reset_payload = publish.build_split_payload(rs["buildId"], rs["rollbackIndex"], 1, {"vendor.hbc": vendor, "app.hbc": app}, patches, created_at=CREATED_AT)
    write(out / "signed" / "reset" / "payload.json", reset_payload)
    write(out / "signed" / "reset" / "manifest.json", envelope(reset_payload))
    spki = otalib.ed25519_public_der(key_path)
    write(out / "trust.json", json.dumps(publish.trust_document(spki), indent=2) + "\n")


def test_key(directory):
    seed = hashlib.sha256(TEST_SEED_LABEL).digest()
    pem = "-----BEGIN PRIVATE KEY-----\n" + base64.b64encode(PKCS8_PREFIX + seed).decode("ascii") + "\n-----END PRIVATE KEY-----\n"
    path = pathlib.Path(directory) / "test-ed25519.pem"
    fd = os.open(str(path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as handle:
        handle.write(pem)
    return path


def generate(out):
    for name in ("base", "kit", "edits", "expected", "signed"):
        shutil.rmtree(out / name, ignore_errors=True)
    base = build_base(out)
    kit = out / "kit"
    node("--base", str(base), "--build-id", BASE_BUILD_ID, "--out", str(kit), "--zip", str(out / "kit.zip"), "--generated-at-ms", str(GENERATED_AT_MS))
    files, vectors = edits(out, kit)
    linked = node("link", "--kit", str(kit), *[str(f) for f in files])
    write(out / "expected" / "linked.json", json.dumps(linked, indent=2, ensure_ascii=False) + "\n")
    overlay = "".join(m["definition"] + "\n" for m in sorted(linked, key=lambda m: m["key"])).encode("utf-8")
    write(out / "expected" / "overlay.hbc", overlay)
    with tempfile.TemporaryDirectory() as scratch:
        sign_all(out, base, overlay, vectors, test_key(scratch))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args(argv)
    if not args.check:
        generate(HERE)
        print(json.dumps({"ok": True, "out": str(HERE)}))
        return 0
    with tempfile.TemporaryDirectory() as scratch:
        out = pathlib.Path(scratch)
        generate(out)
        diffs = []
        for path in sorted(p for p in out.rglob("*") if p.is_file()):
            rel = path.relative_to(out)
            mine = HERE / rel
            if not mine.is_file() or not filecmp.cmp(str(path), str(mine), shallow=False):
                diffs.append(str(rel))
        print(json.dumps({"ok": not diffs, "differs": diffs}))
        return 0 if not diffs else 1


if __name__ == "__main__":
    sys.exit(main())

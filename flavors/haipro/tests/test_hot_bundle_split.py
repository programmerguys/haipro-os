# SPDX-License-Identifier: Apache-2.0
"""M1.3 split hot update: HPD1 delta (hpdiff.py) round trips and refusals, sign-split / verify-split
(vendor reuse + app patch, dual-compile choice, tamper and corruption refusals), single-line-edit patch
size, and the committed Kotlin cross-check fixture (python-split)."""
import base64
import contextlib
import hashlib
import importlib.util
import io
import json
import pathlib
import random
import sys
import tempfile
import time
import unittest
import zlib

OTA = pathlib.Path(__file__).resolve().parents[1] / "ota"
sys.path.insert(0, str(OTA))
import hpdiff  # noqa: E402
import otalib  # noqa: E402

spec = importlib.util.spec_from_file_location("hot_bundle_publish", OTA / "hot-bundle-publish.py")
hot = importlib.util.module_from_spec(spec)
spec.loader.exec_module(hot)

FIXTURE = pathlib.Path(__file__).resolve().parents[3] / \
    "system/agent-app/modules/taku-agent/android/src/test/resources/hotbundle/python-split"


def bytecode_like(size, seed):
    """Deterministic stand-in for a Hermes .hbc: repeated identifiers, small ints, offsets."""
    rnd = random.Random(seed)
    words = [bytes(rnd.randrange(97, 123) for _ in range(rnd.randrange(3, 14))) for _ in range(400)]
    out = bytearray(b"\xc6\x1f\xbc\x03\xc1\x03\x19\x48")
    while len(out) < size:
        out += rnd.choice(words) + bytes([0, rnd.randrange(64), rnd.randrange(256)]) + len(out).to_bytes(4, "little")
    return bytes(out[:size])


class HpdiffTest(unittest.TestCase):
    def roundtrip(self, old, new):
        patch = hpdiff.diff(old, new)
        self.assertEqual(hpdiff.apply(old, patch), new)
        self.assertEqual(hpdiff.diff(old, new), patch, "deterministic: same inputs, same patch bytes")
        return patch

    def test_round_trips(self):
        old = bytecode_like(200_000, 1)
        cases = {
            "identical": old,
            "insert": old[:90_000] + b"newIdentifier" + old[90_000:],
            "delete": old[:50_000] + old[50_100:],
            "operand flips": bytes(b ^ 1 if i % 4096 == 7 else b for i, b in enumerate(old)),
            "unrelated": bytecode_like(30_000, 99),
            "from empty": b"abc" * 100,
            "tiny": b"x",
        }
        for name, new in cases.items():
            with self.subTest(name):
                self.roundtrip(old, new)
        self.roundtrip(b"", b"from nothing")

    def test_single_line_edit_patch_is_kilobytes(self):
        old = bytecode_like(1_000_000, 2)
        # A one-line source edit after recompiling: a few bytes inserted and later offsets shifted by them.
        new = old[:400_000] + b"dismissMenuNow" + old[400_000:]
        patch = self.roundtrip(old, new)
        self.assertLess(len(patch), 4096, f"{len(patch)} bytes for a 1 MB layer")

    def test_corrupted_or_misapplied_patches_are_refused(self):
        old = bytecode_like(50_000, 3)
        new = old[:1000] + b"edit" + old[1000:]
        patch = hpdiff.diff(old, new)
        for index in (hpdiff.HEADER.size + 1, len(patch) // 2, len(patch) - 2):
            bad = bytearray(patch)
            bad[index] ^= 0x41
            with self.subTest(index=index), self.assertRaises(hpdiff.PatchError) as raised:
                hpdiff.apply(old, bytes(bad))
            self.assertIn(raised.exception.code, ("PATCH_CORRUPT", "RESULT_MISMATCH"))
        with self.assertRaises(hpdiff.PatchError) as raised:
            hpdiff.apply(old[:-1] + b"?", patch)
        self.assertEqual(raised.exception.code, "BASE_MISMATCH")
        with self.assertRaises(hpdiff.PatchError) as raised:
            hpdiff.apply(old, patch[:-3])
        self.assertEqual(raised.exception.code, "PATCH_CORRUPT")
        with self.assertRaises(hpdiff.PatchError):
            hpdiff.apply(old, b"HPD2" + patch[4:])
        info = hpdiff.header(patch)
        self.assertEqual((info["oldSize"], info["newSize"]), (len(old), len(new)))
        self.assertEqual(info["newSha256"], hashlib.sha256(new).hexdigest())

    @staticmethod
    def raw_patch(old, new, ctrl, diff=b"", extra=b"", old_size=None, tail=(b"", b"", b"")):
        """An HPD1 patch from hand-written (uncompressed) streams, optionally with junk after a trailer."""
        streams = [zlib.compress(bytes(s), 9) + t for s, t in zip((ctrl, diff, extra), tail)]
        head = hpdiff.HEADER.pack(hpdiff.MAGIC, len(old) if old_size is None else old_size, len(new),
                                  hashlib.sha256(old).digest(), hashlib.sha256(new).digest(), *(len(s) for s in streams))
        return head + b"".join(streams)

    @staticmethod
    def varints(*values):
        out = bytearray()
        for value in values:
            hpdiff._varint(value, out)
        return bytes(out)

    def test_zero_progress_triples_are_refused_fast(self):
        old, new = b"a" * 64, b"b" * 8
        # One leading zero-progress triple (a seek to the first match) is what the differ itself emits.
        ok = self.raw_patch(old, new, self.varints(0, 0, hpdiff._zigzag(10)) + self.varints(0, 8, 0), extra=new)
        self.assertEqual(hpdiff.apply(old, ok), new)
        # A second one is a work-amplification bomb: 4 bytes of output budget, millions of no-op triples.
        bomb_ctrl = self.varints(0, 0, 0) * 3 + self.varints(0, 8, 0)
        with self.assertRaises(hpdiff.PatchError) as raised:
            hpdiff.apply(old, self.raw_patch(old, new, bomb_ctrl, extra=new))
        self.assertIn("zero-progress", str(raised.exception))
        # And the ctrl cap (4 * new + 64) stops a long stream of them before it is even parsed.
        started = time.monotonic()
        with self.assertRaises(hpdiff.PatchError) as raised:
            hpdiff.apply(old, self.raw_patch(old, new, self.varints(0, 0, 0) * 2_000_000, extra=new))
        self.assertIn("ctrl stream size", str(raised.exception))
        self.assertLess(time.monotonic() - started, 5)
        self.assertEqual(hpdiff.ctrl_cap(10), 104)
        self.assertEqual(hpdiff.ctrl_cap(hpdiff.MAX_BUNDLE_BYTES), hpdiff.MAX_CTRL_BYTES)

    def test_bytes_after_a_zlib_trailer_and_oversized_bases_are_refused(self):
        old = bytecode_like(5_000, 4)
        new = old[:100] + b"edit" + old[100:]
        ctrl = self.varints(100, 4, 0, len(old) - 100, 0, 0)
        diff = bytes(len(old))
        good = self.raw_patch(old, new, ctrl, diff, b"edit")
        self.assertEqual(hpdiff.apply(old, good), new)
        for which in range(3):
            tail = [b"", b"", b""]
            tail[which] = b"\x00junk"
            with self.subTest(stream=which), self.assertRaises(hpdiff.PatchError) as raised:
                hpdiff.apply(old, self.raw_patch(old, new, ctrl, diff, b"edit", tail=tuple(tail)))
            self.assertEqual(raised.exception.code, "PATCH_CORRUPT")
        with self.assertRaises(hpdiff.PatchError) as raised:
            hpdiff.header(self.raw_patch(old, new, ctrl, diff, b"edit", old_size=hpdiff.MAX_BUNDLE_BYTES + 1))
        self.assertIn("sizes", str(raised.exception))


@unittest.skipUnless(otalib.openssl_binary(), "openssl with Ed25519 not available")
class SignSplitTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dir = pathlib.Path(temp.name)
        self.key = self.dir / "k.pem"
        otalib.generate_key(otalib.ALG_ED25519, self.key)
        self.trust = self.dir / "trust.json"
        self.trust.write_text(json.dumps(hot.trust_document(otalib.ed25519_public_der(self.key))))
        self.spki = otalib.ed25519_public_der(self.key)
        self.vendor = bytecode_like(120_000, 10)
        self.app1 = bytecode_like(60_000, 11)
        for name, data in (("vendor.hbc", self.vendor), ("app1.hbc", self.app1)):
            (self.dir / name).write_bytes(data)
        self.base = self.dir / "s1"
        self.run_cli("sign-split", "--vendor", self.dir / "vendor.hbc", "--app", self.dir / "app1.hbc", "--build-id", "s-1",
                     "--rollback-index", "1", "--out-dir", self.base)

    def run_cli(self, *args):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = hot.main([args[0], *(["--signing-key", str(self.key)] if args[0] == "sign-split" else []), *map(str, args[1:])])
        self.assertEqual(code, 0)
        return json.loads(out.getvalue().strip().splitlines()[-1])

    def sign_next(self, app_plain, app_alt=None, build_id="s-2"):
        (self.dir / "plain.hbc").write_bytes(app_plain)
        args = ["sign-split", "--vendor", self.dir / "vendor.hbc", "--app", self.dir / "plain.hbc", "--base-dir", self.base,
                "--build-id", build_id, "--rollback-index", "2", "--out-dir", self.dir / build_id]
        if app_alt is not None:
            (self.dir / "alt.hbc").write_bytes(app_alt)
            args[5:5] = ["--app-alt", self.dir / "alt.hbc"]
        return self.run_cli(*args)

    def test_full_build_payload_and_signature(self):
        envelope, payload = hot.read_payload(self.base)
        self.assertEqual(envelope["schema"], "haipro.hot-bundle-signed/1")
        self.assertEqual((payload["schema"], payload["layout"]), ("haipro.hot-bundle/2", "split-hbc"))
        self.assertEqual([layer["file"] for layer in payload["layers"]], ["vendor.hbc", "app.hbc"])
        self.assertEqual(payload["layers"][1]["sha256"], hashlib.sha256(self.app1).hexdigest())
        self.assertNotIn("patches", payload)
        self.assertFalse((self.base / "delta").exists())
        hot.verify_split_dir(self.base, self.spki)

    def test_delta_delivery_reuses_vendor_patches_app_and_round_trips(self):
        app2 = self.app1[:30_000] + b"dismiss" + self.app1[30_000:]
        report = self.sign_next(app2)
        self.assertEqual([p["codec"] for p in report["patches"]], ["reuse", "hpd1"])
        delta = self.dir / "s-2" / "delta"
        self.assertEqual(sorted(p.name for p in delta.iterdir()), ["app.hbc.hpd1", "manifest.json"])
        self.assertLess(report["deliveryBytes"], 2048)
        payload, rebuilt = hot.verify_split_dir(delta, self.spki, self.base)
        self.assertEqual(rebuilt["app.hbc"], app2)
        self.assertEqual(rebuilt["vendor.hbc"], self.vendor)
        self.assertEqual(payload["patches"][1]["baseBuildId"], "s-1")
        verified = self.run_cli("verify-split", "--trust", self.trust, "--dir", delta, "--base-dir", self.base)
        self.assertEqual(verified["verified"], ["app.hbc", "vendor.hbc"])

    def test_the_smaller_patch_decides_which_compile_ships(self):
        app_small = self.app1[:100] + b"!" + self.app1[100:]
        app_big = bytecode_like(60_000, 77)  # same source, a compile that diffs badly
        report = self.sign_next(app_big, app_alt=app_small)
        self.assertEqual(report["chosen"], "base-bytecode")
        self.assertLess(report["candidates"]["base-bytecode"]["patch"], report["candidates"]["plain"]["patch"])
        _, payload = hot.read_payload(self.dir / "s-2")
        self.assertEqual(payload["layers"][1]["sha256"], hashlib.sha256(app_small).hexdigest())
        self.assertEqual((self.dir / "s-2" / "app.hbc").read_bytes(), app_small)

    def test_a_patch_no_smaller_than_the_file_ships_the_file(self):
        report = self.sign_next(bytecode_like(500, 5))
        self.assertEqual([p["codec"] for p in report["patches"]], ["reuse"])
        self.assertIn("app.hbc", report["delivery"])
        hot.verify_split_dir(self.dir / "s-2" / "delta", self.spki, self.base)

    def test_corruption_tamper_and_wrong_base_are_refused(self):
        self.sign_next(self.app1[:10] + b"x" + self.app1[10:])
        delta = self.dir / "s-2" / "delta"
        patch = delta / "app.hbc.hpd1"
        good = patch.read_bytes()
        patch.write_bytes(good[:-1] + bytes([good[-1] ^ 1]))
        with self.assertRaises(otalib.OtaError) as raised:
            hot.verify_split_dir(delta, self.spki, self.base)
        self.assertEqual(raised.exception.code, "PATCH_SHA_MISMATCH")
        patch.write_bytes(good)
        envelope = json.loads((delta / "manifest.json").read_text())
        forged = dict(envelope, payload=envelope["payload"].replace('"rollbackIndex":2', '"rollbackIndex":9'))
        (self.dir / "forged").mkdir()
        (self.dir / "forged" / "manifest.json").write_text(json.dumps(forged))
        (self.dir / "forged" / "app.hbc.hpd1").write_bytes(good)
        with self.assertRaises(otalib.OtaError) as raised:
            hot.verify_split_dir(self.dir / "forged", self.spki, self.base)
        self.assertEqual(raised.exception.code, "SIGNATURE_INVALID")
        wrong_base = self.dir / "wrong"
        wrong_base.mkdir()
        (wrong_base / "vendor.hbc").write_bytes(self.vendor)
        (wrong_base / "app.hbc").write_bytes(self.app1[::-1])
        with self.assertRaises(otalib.OtaError) as raised:
            hot.verify_split_dir(delta, self.spki, wrong_base)
        self.assertEqual(raised.exception.code, "BASE_MISMATCH")

    def test_drill_commands_push_the_delta_files(self):
        self.sign_next(self.app1 + b"tail")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            hot.main(["drill-commands", "--out-dir", str(self.dir / "s-2" / "delta")])
        text = out.getvalue()
        self.assertIn("hot_inbox/app.hbc.hpd1", text)
        self.assertIn("hot_inbox/manifest.json", text)
        self.assertNotIn("index.android.bundle", text)


class SplitPayloadTest(unittest.TestCase):
    def test_validation(self):
        layers = {"vendor.hbc": b"v" * 10, "app.hbc": b"a" * 5}
        payload = json.loads(hot.build_split_payload("b", 1, 1, layers, created_at=3))
        self.assertEqual(payload["layers"][0], {"file": "vendor.hbc", "sha256": hashlib.sha256(b"v" * 10).hexdigest(), "size": 10})
        for bad in (dict(build_id="../x"), dict(rollback_index=-1), dict(drill="nope")):
            args = dict(build_id="b", rollback_index=1, min_abi=1, layers=layers)
            args.update(bad)
            with self.assertRaises(otalib.OtaError):
                hot.build_split_payload(**args)
        with self.assertRaises(otalib.OtaError):
            hot.build_split_payload("b", 1, 1, {"vendor.hbc": b"", "app.hbc": b"a"})


class KotlinSplitFixtureTest(unittest.TestCase):
    @unittest.skipUnless(otalib.openssl_binary(), "openssl with Ed25519 not available")
    def test_fixture_verifies_and_rebuilds(self):
        import base64
        trust = json.loads((FIXTURE / "trust.json").read_text())
        spki = base64.b64decode(trust["keys"][0]["spki"])
        hot.verify_split_dir(FIXTURE / "base", spki)
        payload, rebuilt = hot.verify_split_dir(FIXTURE / "delta", spki, FIXTURE / "base")
        self.assertEqual([p["codec"] for p in payload["patches"]], ["reuse", "hpd1"])
        self.assertEqual(hashlib.sha256(rebuilt["app.hbc"]).hexdigest(), (FIXTURE / "app2.sha256").read_text().strip())


if __name__ == "__main__":
    unittest.main()


OVERLAY_FIXTURE = FIXTURE.parent / "python-overlay"


@unittest.skipUnless(otalib.openssl_binary(), "openssl with Ed25519 not available")
class SignOverlayTest(unittest.TestCase):
    """W2 PR-1: manifest v3 (vendor -> overlay -> app), vendor/app reused from the base, overlay shipped whole."""

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dir = pathlib.Path(temp.name)
        self.key = self.dir / "k.pem"
        otalib.generate_key(otalib.ALG_ED25519, self.key)
        self.spki = otalib.ed25519_public_der(self.key)
        self.trust = self.dir / "trust.json"
        self.trust.write_text(json.dumps(hot.trust_document(self.spki)))
        self.vendor, self.app = bytecode_like(80_000, 30), bytecode_like(40_000, 31)
        (self.dir / "vendor.hbc").write_bytes(self.vendor)
        (self.dir / "app.hbc").write_bytes(self.app)
        self.base = self.dir / "base"
        self.cli("sign-split", "--vendor", self.dir / "vendor.hbc", "--app", self.dir / "app.hbc", "--build-id", "b-1",
                 "--rollback-index", "1", "--out-dir", self.base)

    def cli(self, *args, expect=0):
        out, err = io.StringIO(), io.StringIO()
        signing = ["--signing-key", str(self.key)] if args[0] in ("sign-split", "sign-overlay") else []
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = hot.main([args[0], *signing, *map(str, args[1:])])
        self.assertEqual(code, expect, err.getvalue())
        self.stderr = err.getvalue()
        text = (out.getvalue() if expect == 0 else err.getvalue()).strip().splitlines()
        return json.loads(text[-1]) if text else None

    def overlay(self, data, build_id="o-1", base=None, index=2, extra=()):
        (self.dir / f"{build_id}.hbc").write_bytes(data)
        return self.cli("sign-overlay", "--overlay", self.dir / f"{build_id}.hbc", "--base-dir", base or self.base,
                        "--build-id", build_id, "--rollback-index", str(index), "--out-dir", self.dir / build_id, *extra)

    def test_v3_payload_reuses_vendor_and_app_and_ships_only_the_overlay(self):
        overlay = bytecode_like(6_000, 32)
        report = self.overlay(overlay)
        self.assertEqual((report["baseBuildId"], report["deliveryBytes"], report["compactSuggested"]), ("b-1", 6_000, False))
        envelope, payload = hot.read_payload(self.dir / "o-1")
        self.assertEqual((payload["schema"], payload["layout"], payload["baseBuildId"]), ("haipro.hot-bundle/3", "split-hbc-overlay", "b-1"))
        self.assertEqual([e["file"] for e in payload["layers"]], ["vendor.hbc", "overlay.hbc", "app.hbc"], "load order")
        self.assertEqual([(p["file"], p["codec"], p["baseBuildId"]) for p in payload["patches"]],
                         [("vendor.hbc", "reuse", "b-1"), ("app.hbc", "reuse", "b-1")])
        self.assertNotIn("overlay.hbc", {p["file"] for p in payload["patches"]}, "the overlay ships whole, never as a patch")
        self.assertEqual(sorted(p.name for p in (self.dir / "o-1" / "delta").iterdir()), ["manifest.json", "overlay.hbc"])
        for name in ("vendor.hbc", "app.hbc"):
            self.assertEqual((self.dir / "o-1" / name).stat().st_ino, (self.base / name).stat().st_ino, f"{name} is a hard link")
        _, rebuilt = hot.verify_split_dir(self.dir / "o-1" / "delta", self.spki, self.base)
        self.assertEqual(rebuilt, {"vendor.hbc": self.vendor, "overlay.hbc": overlay, "app.hbc": self.app})
        hot.verify_split_dir(self.dir / "o-1", self.spki)  # the full directory stands alone
        verified = self.cli("verify-split", "--trust", self.trust, "--dir", self.dir / "o-1" / "delta", "--base-dir", self.base)
        self.assertEqual(verified["verified"], ["app.hbc", "overlay.hbc", "vendor.hbc"])

    def test_overlays_stay_cumulative_on_one_base_and_compaction_is_prompted(self):
        self.overlay(bytecode_like(5_000, 33))
        second = self.overlay(bytecode_like(7_000, 34), build_id="o-2", base=self.dir / "o-1", index=3)
        self.assertEqual(second["baseBuildId"], "b-1", "an overlay build as --base-dir resolves to its base")
        hot.verify_split_dir(self.dir / "o-2" / "delta", self.spki, self.dir / "o-1")
        big = self.overlay(bytecode_like(9_000, 35), build_id="o-3", index=4, extra=("--compact-threshold", "8192"))
        self.assertTrue(big["compactSuggested"])
        self.assertIn("compact it", self.stderr)
        # Compaction: a full build diffed against the overlay slot the phone runs.
        (self.dir / "app2.hbc").write_bytes(self.app[:20_000] + b"compacted" + self.app[20_000:])
        full = self.cli("sign-split", "--vendor", self.dir / "vendor.hbc", "--app", self.dir / "app2.hbc", "--base-dir", self.dir / "o-3",
                        "--build-id", "b-2", "--rollback-index", "5", "--out-dir", self.dir / "b-2")
        self.assertEqual({p["file"]: p["codec"] for p in full["patches"]}, {"vendor.hbc": "reuse", "app.hbc": "hpd1"})
        hot.verify_split_dir(self.dir / "b-2" / "delta", self.spki, self.dir / "o-3")

    def test_another_lineage_tampering_and_bad_shapes_are_refused(self):
        self.overlay(bytecode_like(5_000, 36))
        # Same vendor/app bytes signed under another build id: not the overlay's base.
        stranger = self.dir / "stranger"
        self.cli("sign-split", "--vendor", self.dir / "vendor.hbc", "--app", self.dir / "app.hbc", "--build-id", "b-9",
                 "--rollback-index", "1", "--out-dir", stranger)
        with self.assertRaises(otalib.OtaError) as raised:
            hot.verify_split_dir(self.dir / "o-1" / "delta", self.spki, stranger)
        self.assertEqual(raised.exception.code, "BASE_MISMATCH")
        with self.assertRaises(otalib.OtaError) as raised:
            hot.verify_split_dir(self.dir / "o-1" / "delta", self.spki)
        self.assertEqual(raised.exception.code, "LAYER_MISSING")
        delta = self.dir / "o-1" / "delta"
        (delta / "overlay.hbc").write_bytes(b"x" + (delta / "overlay.hbc").read_bytes()[1:])
        with self.assertRaises(otalib.OtaError) as raised:
            hot.verify_split_dir(delta, self.spki, self.base)
        self.assertEqual(raised.exception.code, "SHA_MISMATCH")
        envelope = json.loads((delta / "manifest.json").read_text())
        envelope["payload"] = envelope["payload"].replace('"baseBuildId":"b-1"', '"baseBuildId":"b-9"')
        (delta / "manifest.json").write_text(json.dumps(envelope))
        with self.assertRaises(otalib.OtaError) as raised:
            hot.verify_split_dir(delta, self.spki, stranger)
        self.assertEqual(raised.exception.code, "SIGNATURE_INVALID")
        # Correctly signed but malformed v3 payloads.
        layers = {"vendor.hbc": self.vendor, "overlay.hbc": b"o" * 99, "app.hbc": self.app}
        good = [{"file": n, "codec": "reuse", "baseBuildId": "b-1", "baseSha256": hashlib.sha256(layers[n]).hexdigest()} for n in hot.SPLIT_FILES]
        bad_patches = {
            "hpd1 in v3": [dict(good[0]), dict(good[1], codec="hpd1")],
            "patch for the overlay": [*good, dict(good[0], file="overlay.hbc")],
            "patch of another base": [good[0], dict(good[1], baseBuildId="b-7")],
        }
        for label, patches in bad_patches.items():
            with self.subTest(label):
                out = self.dir / "bad"
                out.mkdir(exist_ok=True)
                payload = hot.build_overlay_payload("o-x", 2, 1, layers, "b-1", patches)
                env = otalib.sign(payload, otalib.ALG_ED25519, self.key)
                env["schema"] = hot.ENVELOPE_SCHEMA
                (out / "manifest.json").write_text(json.dumps(env))
                with self.assertRaises(otalib.OtaError) as raised:
                    hot.verify_split_dir(out, self.spki, self.base)
                self.assertEqual(raised.exception.code, "MANIFEST_INVALID")
        for bad in (dict(base_build_id="o-x"), dict(base_build_id="../b"), dict(build_id="bad id")):
            args = dict(build_id="o-x", rollback_index=2, min_abi=1, layers=layers, base_build_id="b-1", patches=good)
            args.update(bad)
            with self.subTest(bad=bad), self.assertRaises(otalib.OtaError):
                hot.build_overlay_payload(**args)

    def test_a_v1_base_is_refused(self):
        bundle = self.dir / "index.android.bundle"
        bundle.write_bytes(b"/* single */\n" * 20)
        with contextlib.redirect_stdout(io.StringIO()):
            hot.main(["sign", "--signing-key", str(self.key), "--bundle", str(bundle), "--build-id", "s-1", "--rollback-index", "1",
                      "--out-dir", str(self.dir / "v1")])
        error = self.overlay_error(self.dir / "v1")
        self.assertEqual(error, {"error": "BASE_NOT_SPLIT"})

    def overlay_error(self, base):
        (self.dir / "e.hbc").write_bytes(b"e" * 10)
        return self.cli("sign-overlay", "--overlay", self.dir / "e.hbc", "--base-dir", base, "--build-id", "o-e",
                        "--rollback-index", "2", "--out-dir", self.dir / "o-e", expect=2)

    def test_drill_commands_push_the_overlay(self):
        self.overlay(bytecode_like(3_000, 37))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            hot.main(["drill-commands", "--out-dir", str(self.dir / "o-1" / "delta")])
        pushes = [line for line in out.getvalue().splitlines() if " push " in line]
        self.assertEqual([line.split()[-1].rsplit("/", 1)[-1] for line in pushes], ["overlay.hbc", "manifest.json"])

    def test_overlay_fixture_verifies(self):
        trust = json.loads((OVERLAY_FIXTURE / "trust.json").read_text())
        spki = base64.b64decode(trust["keys"][0]["spki"])
        hot.verify_split_dir(OVERLAY_FIXTURE / "base", spki)
        payload, rebuilt = hot.verify_split_dir(OVERLAY_FIXTURE / "delta", spki, OVERLAY_FIXTURE / "base")
        self.assertEqual((payload["buildId"], payload["baseBuildId"]), ("py-ov1", "py-base"))
        self.assertEqual(list(rebuilt), ["vendor.hbc", "overlay.hbc", "app.hbc"])

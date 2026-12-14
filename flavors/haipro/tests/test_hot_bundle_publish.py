# SPDX-License-Identifier: Apache-2.0
"""hot-bundle-publish.py: payload validation, signed envelope shape (verified with otalib like the phone's
HotBundleVerifier), trust.json key ids, drill commands, and the committed Kotlin cross-check fixture."""
import base64
import contextlib
import hashlib
import importlib.util
import io
import json
import pathlib
import sys
import tempfile
import unittest

OTA = pathlib.Path(__file__).resolve().parents[1] / "ota"
sys.path.insert(0, str(OTA))
import otalib  # noqa: E402

spec = importlib.util.spec_from_file_location("hot_bundle_publish", OTA / "hot-bundle-publish.py")
hot = importlib.util.module_from_spec(spec)
spec.loader.exec_module(hot)

FIXTURE = pathlib.Path(__file__).resolve().parents[3] / \
    "system/agent-app/modules/taku-agent/android/src/test/resources/hotbundle/python-signed"


class HotBundlePublishTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dir = pathlib.Path(temp.name)
        self.bundle = self.dir / "index.android.bundle"
        self.bundle.write_bytes(b"/* bundle */\n" * 10)

    def test_payload_fields_and_validation(self):
        payload = json.loads(hot.build_payload("b-1", 3, 1, self.bundle, drill="withhold-commit", created_at=7))
        self.assertEqual(payload["schema"], "haipro.hot-bundle/1")
        self.assertEqual(payload["bundle"], {"file": "index.android.bundle", "size": 130,
                                             "sha256": hashlib.sha256(self.bundle.read_bytes()).hexdigest()})
        self.assertEqual((payload["rollbackIndex"], payload["minAbi"], payload["drill"]), (3, 1, "withhold-commit"))
        for bad in (dict(build_id="../x"), dict(build_id="."), dict(build_id=".."), dict(build_id="-x"), dict(rollback_index=-1), dict(drill="rm-rf")):
            args = dict(build_id="b", rollback_index=1, min_abi=1, bundle=self.bundle)
            args.update(bad)
            with self.assertRaises(otalib.OtaError):
                hot.build_payload(**args)

    def test_trust_document_key_id_matches_the_ota_rule(self):
        der = bytes(range(44))
        doc = hot.trust_document(der)
        self.assertEqual(doc["schema"], "haipro.hot-bundle-trust/1")
        self.assertEqual(doc["keys"][0]["keyId"], "ed25519:" + hashlib.sha256(der).hexdigest()[:16])
        self.assertEqual(base64.b64decode(doc["keys"][0]["spki"]), der)

    def test_drill_commands_target_the_root_only_inbox(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            hot.main(["drill-commands", "--out-dir", str(self.dir), "--serial", "SER"])
        text = out.getvalue()
        self.assertIn("/data/user/0/org.agentos.agent/files/hot_inbox/manifest.json", text)
        self.assertEqual(text.count("am start -W -a android.intent.action.MAIN -n org.agentos.agent/.MainActivity"), 2)
        self.assertNotIn("android.intent.category.LAUNCHER", text)
        self.assertIn("adb -s SER", text)
        self.assertIn("ctx=$(ls -dZ", text)
        self.assertIn("chcon -R \"$ctx\"", text)
        self.assertNotIn("restorecon /system_ext/etc/haipro", text)
        self.assertNotIn("restorecon -R /data/user/0", text)

    @unittest.skipUnless(otalib.openssl_binary(), "openssl with Ed25519 not available")
    def test_sign_produces_a_verifiable_envelope(self):
        key = self.dir / "k.pem"
        otalib.generate_key(otalib.ALG_ED25519, key)
        out = self.dir / "out"
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(hot.main(["sign", "--signing-key", str(key), "--bundle", str(self.bundle), "--build-id", "b-2",
                                       "--rollback-index", "5", "--out-dir", str(out)]), 0)
        envelope = json.loads((out / "manifest.json").read_text())
        self.assertEqual(envelope["schema"], "haipro.hot-bundle-signed/1")
        public = base64.b64encode(otalib.ed25519_public_der(key)).decode()
        envelope["schema"] = otalib.ENVELOPE_SCHEMA  # otalib.verify checks signature + key id over the payload
        # Signature and key id pass; only the OTA payload validator (a different schema) objects.
        with self.assertRaises(otalib.OtaError) as raised:
            otalib.verify(envelope, otalib.ALG_ED25519, public_key=public)
        self.assertNotIn(raised.exception.code, ("SIGNATURE_INVALID", "KEY_MISMATCH", "SIGNATURE_ALG_MISMATCH"))
        tampered = dict(envelope, payload=envelope["payload"].replace("b-2", "b-3"))
        with self.assertRaises(otalib.OtaError) as raised:
            otalib.verify(tampered, otalib.ALG_ED25519, public_key=public)
        self.assertEqual(raised.exception.code, "SIGNATURE_INVALID")
        payload = json.loads(envelope["payload"])
        self.assertEqual((payload["buildId"], payload["rollbackIndex"]), ("b-2", 5))
        self.assertEqual((out / "index.android.bundle").read_bytes(), self.bundle.read_bytes())

    def test_kotlin_cross_check_fixture_is_consistent(self):
        envelope = json.loads((FIXTURE / "manifest.json").read_text())
        trust = json.loads((FIXTURE / "trust.json").read_text())
        payload = json.loads(envelope["payload"])
        self.assertEqual(envelope["signature"]["keyId"], trust["keys"][0]["keyId"])
        self.assertEqual(payload["bundle"]["sha256"], hashlib.sha256((FIXTURE / "index.android.bundle").read_bytes()).hexdigest())


if __name__ == "__main__":
    unittest.main()

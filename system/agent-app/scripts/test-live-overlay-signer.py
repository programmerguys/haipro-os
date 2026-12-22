#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline QA. Set LIVEOS_QA_PUBLISHER to a snapshot hot-bundle-publish.py in a sparse checkout."""

import json
import os
from pathlib import Path
import runpy
import select
import shutil
import subprocess as sp
import sys
import tempfile
import unittest


HERE = Path(__file__).resolve().parent
WORKER = HERE / "live-overlay-signer.py"
CLI = Path(os.environ.get("LIVEOS_QA_PUBLISHER", HERE.parents[2] / "flavors/haipro/ota/hot-bundle-publish.py")).absolute()


class OverlaySigner(unittest.TestCase):
    def cli(self, *args):
        return sp.run([sys.executable, "-B", str(CLI), *map(str, args)], capture_output=True,
                      check=True, timeout=20).stdout

    @classmethod
    def setUpClass(cls):
        if not CLI.is_file():
            raise unittest.SkipTest("Set LIVEOS_QA_PUBLISHER to the QA snapshot publisher")
        cls.ota = runpy.run_path(str(CLI))["otalib"]

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.work = self.root / "work"
        self.work.mkdir()
        self.base = self.work / "base-signed"
        self.out = self.work / "overlay-signed"
        self.overlay = self.work / "overlay.hbc"
        vendor, app = self.root/"vendor.hbc", self.root/"app.hbc"
        vendor.write_bytes(b"vendor" * 4096)
        app.write_bytes(b"app" * 4096)
        self.overlay.write_bytes(b"first")
        self.key = self.root / "temporary.pem"
        self.ota.generate_key(self.ota.ALG_ED25519, self.key)
        self.cli("sign-split", "--signing-key", self.key, "--vendor", vendor, "--app", app,
                 "--build-id", "base", "--rollback-index", 1, "--out-dir", self.base)
        self.trust = self.root / "trust.json"
        self.trust.write_bytes(self.cli("trust", "--signing-key", self.key))
        self.child = sp.Popen([sys.executable, "-Bu", str(WORKER), str(CLI), str(self.work), str(self.key)],
                              stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.PIPE, bufsize=0)
        self.addCleanup(self.close)
        self.assertEqual(self.read(), {"ready": True})

    def close(self):
        self.child.stdin.close()
        try:
            self.child.wait(timeout=4)
        except sp.TimeoutExpired:
            self.child.kill()
            self.child.wait()
            self.fail("signer did not exit on EOF")
        finally:
            self.child.stdout.close()
            self.child.stderr.close()

    def read(self):
        self.assertTrue(select.select([self.child.stdout], [], [], 8)[0], "signer timed out")
        return json.loads(self.child.stdout.readline())

    def send(self, ident, ok=True, **extra):
        request = dict(id=ident, overlay=str(self.overlay), buildId=f"trial-{ident}", rollbackIndex=ident+1)
        request.update(extra)
        self.child.stdin.write((json.dumps(request) + "\n").encode())
        self.assertEqual(self.read(), {"id": ident, "ok": ok})
        if not ok:
            self.assertNotEqual(self.child.wait(timeout=5), 0)
            self.assertEqual(self.child.stdout.read(), b"")
            self.assertEqual(self.child.stderr.read(), b"")

    def clean(self):
        if self.out.exists():
            shutil.rmtree(self.out)

    def test_same_as_cli_across_updates(self):
        for ident in (1, 2):
            self.clean()
            self.overlay.write_bytes(f"overlay {ident}".encode() * 4000)
            clone = self.root / str(ident)
            self.cli("sign-overlay", "--signing-key", self.key, "--overlay", self.overlay,
                     "--base-dir", self.base, "--build-id", f"trial-{ident}", "--rollback-index",
                     ident+1, "--out-dir", clone)
            self.send(ident)
            for name in ("vendor.hbc", "app.hbc", "overlay.hbc", "delta/overlay.hbc"):
                self.assertEqual((self.out/name).read_bytes(), (clone/name).read_bytes())
            self.assertEqual((self.out/"manifest.json").read_bytes(), (self.out/"delta/manifest.json").read_bytes())
            self.assertEqual({p.name for p in (self.out/"delta").iterdir()}, {"manifest.json", "overlay.hbc"})
            left, right = [json.loads((root/"manifest.json").read_bytes()) for root in (self.out, clone)]
            a, b = [json.loads(doc["payload"]) for doc in (left, right)]
            if a.pop("createdAt") == b.pop("createdAt"):
                self.assertEqual(left, right)
            self.assertEqual(a, b)
            checked = self.cli("verify-split", "--trust", self.trust, "--dir", self.out/"delta",
                               "--base-dir", self.base)
            self.assertEqual(json.loads(checked)["buildId"], f"trial-{ident}")

    def test_permissions_checked_again(self):
        self.send(1)
        self.clean()
        self.key.chmod(0o640)
        self.send(2, ok=False)
        self.assertFalse((self.out/"manifest.json").exists())

    def test_base_corruption_rejected(self):
        self.send(1)
        self.clean()
        (self.base/"app.hbc").write_bytes(b"changed after warmup")
        self.send(2, ok=False)
        self.assertFalse((self.out/"delta/manifest.json").exists())

    def test_bad_build_id_rejected(self):
        self.send(1, ok=False, buildId="../../invalid")

    def test_untrusted_path_rejected(self):
        self.overlay.unlink()
        outside = self.root / "overlay.hbc"
        outside.write_bytes(b"outside")
        self.overlay.symlink_to(outside)
        self.send(1, ok=False)

    def test_redirected_output_rejected(self):
        self.out.symlink_to(self.root)
        self.send(1, ok=False)
        self.assertFalse((self.root/"manifest.json").exists())

    def test_extra_fields_do_not_override_cli(self):
        self.send(1, ok=False, signingKey="other")


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run with python3 -B scripts/build-liveos-base.test.py, optionally TAKU_LIVEOS_TEST_APK=..."""
import base64
import hashlib
from io import BytesIO
import json
import os
from pathlib import Path
import runpy
from tempfile import TemporaryDirectory
import unittest
import zipfile

BASE = runpy.run_path(str(Path(__file__).with_name('build-liveos-base.py')))
PREFIX = BASE['PREFIX']
TRUST = BASE['TRUST']


class LiveOSBaseTest(unittest.TestCase):
    def setUp(self):
        scratch = TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.work = Path(scratch.name)
        self.input = self.work / 'original.apk'
        self.output = self.work / 'factory.apk'
        self.certificate = self.work / 'public.pem'
        self.certificate.write_text('-----BEGIN CERTIFICATE-----\n'
                                    + base64.b64encode(b'test-certificate').decode()
                                    + '\n-----END CERTIFICATE-----\n')
        for name in BASE['FILES']:
            (self.work / name).write_bytes(name.encode())
        (self.work / 'private.pk8').write_bytes(b'excluded staging file')
        with zipfile.ZipFile(self.input, 'w') as apk:
            apk.writestr('assets/index.android.bundle', b'builtin')
        self.manifest = BASE['metadata']('factory-' + '5' * 48, BASE['describe'](self.work))

    def embed(self):
        BASE['embed'](self.input, self.work, self.manifest, self.certificate)

    def test_exact_files_pinned_to_certificate_and_preserve_golden_bundle(self):
        original = self.input.read_bytes()
        self.embed()
        BASE['verify'](self.output, self.certificate)
        self.assertEqual(self.input.read_bytes(), original)
        with zipfile.ZipFile(self.output) as apk:
            self.assertEqual(apk.read('assets/index.android.bundle'), b'builtin')
            self.assertNotIn('private.pk8', apk.namelist())
            self.assertEqual(len(apk.namelist()), 7)
            self.assertEqual(apk.read(PREFIX + 'base.json'), self.manifest)
            anchor = json.loads(apk.read(TRUST))
            self.assertEqual(anchor['keys'], [])
            self.assertEqual(anchor['deviceSigner']['baseBuildId'], json.loads(self.manifest)['baseBuildId'])
            self.assertEqual(anchor['deviceSigner']['certificateSha256'], hashlib.sha256(b'test-certificate').hexdigest())
            self.assertEqual(anchor['deviceSigner']['authority'], 'org.agentos.assistant.agent-gateway')
        first = self.output.read_bytes()
        self.embed()
        self.assertEqual(self.output.read_bytes(), first)

    def test_existing_anchor_or_base_is_not_replaced(self):
        for path in [TRUST, PREFIX + 'base.json']:
            with self.subTest(path=path):
                with zipfile.ZipFile(self.input, 'w') as apk:
                    apk.writestr(path, b'old')
                with self.assertRaises(ValueError):
                    self.embed()
                with zipfile.ZipFile(self.input) as apk:
                    self.assertEqual(apk.read(path), b'old')

    def test_reject_stale_manifest_and_wrong_signer(self):
        self.embed()
        self.certificate.write_text(self.certificate.read_text().replace(
            base64.b64encode(b'test-certificate').decode(), 'YWJj'))
        with self.assertRaisesRegex(ValueError, 'signer'):
            BASE['verify'](self.output, self.certificate)
        (self.work / 'app.hbc').write_bytes(b'different')
        self.embed()
        with self.assertRaisesRegex(ValueError, 'manifest'):
            BASE['verify'](self.output, self.certificate)

    def test_paired_output_swap_isolated_from_normal_build(self):
        ordinary = self.work / 'TakuAgent.apk'
        ordinary.write_bytes(b'normal')
        target = self.work / 'liveos'
        outputs = ('TakuAgent.apk', 'TakuAgent.apk.idsig', 'gradle.sha256')
        for version in ['initial', 'new']:
            candidate = self.work / version
            candidate.mkdir()
            for name in outputs:
                (candidate / name).write_text(version)
            BASE['publish'](candidate, target)
            self.assertEqual([version] * 3, [(target / name).read_text() for name in outputs])
            self.assertEqual(ordinary.read_bytes(), b'normal')
        self.assertEqual(['initial'] * 3, [(candidate / name).read_text() for name in outputs])

    def test_refuse_incomplete_pair_and_preserve_unrelated_outputs(self):
        candidate, target = self.work / 'next', self.work / 'liveos'
        candidate.mkdir()
        target.mkdir()
        (target / 'TakuAgent.apk').write_text('prior')
        (candidate / 'TakuAgent.apk').write_text('new')
        (candidate / 'gradle.sha256').write_text('new')
        with self.assertRaisesRegex(ValueError, 'Incomplete'):
            BASE['publish'](candidate, target)
        self.assertEqual('prior', (target / 'TakuAgent.apk').read_text())
        (candidate / 'TakuAgent.apk.idsig').write_text('new')
        (target / 'other').write_text('untouched')
        with self.assertRaisesRegex(ValueError, 'Unexpected'):
            BASE['publish'](candidate, target)
        self.assertEqual('prior', (target / 'TakuAgent.apk').read_text())
        self.assertEqual('untouched', (target / 'other').read_text())

    @unittest.skipUnless(os.environ.get('TAKU_LIVEOS_TEST_APK'), 'set TAKU_LIVEOS_TEST_APK to a signed build')
    def test_packaged_kits_and_real_split(self):
        apk = Path(os.environ['TAKU_LIVEOS_TEST_APK'])
        BASE['verify'](apk, BASE['ROOT'] / 'out/development-signing/platform.x509.pem')
        with zipfile.ZipFile(apk) as package:
            info = json.loads(package.read(PREFIX + 'base.json'))
            with zipfile.ZipFile(BytesIO(package.read(PREFIX + 'evolve.zip'))) as kit:
                self.assertIsNone(kit.testzip())
                evolve = json.loads(kit.read('kit.json'))
                self.assertEqual(evolve['base']['buildId'], info['baseBuildId'])
                self.assertEqual(evolve['base']['vendor'], info['files']['vendor.hbc'])
                self.assertEqual(evolve['base']['app'], info['files']['app.hbc'])
                ids = json.loads(kit.read('linktable.json'))['ids']
            with zipfile.ZipFile(BytesIO(package.read(PREFIX + 'liveui.zip'))) as kit:
                self.assertIsNone(kit.testzip())
                liveui = json.loads(kit.read('liveui-kit.json'))
                self.assertEqual(liveui['baseBuildId'], info['baseBuildId'])
                self.assertEqual(hashlib.sha256(kit.read('bin/esbuild')).hexdigest(), liveui['esbuild']['sha256'])
                self.assertTrue(liveui['files'])
                for source in liveui['files']:
                    self.assertIn(source['path'], ids)
                    self.assertEqual(hashlib.sha256(kit.read(source['path'])).hexdigest(), source['sha256'])


if __name__ == '__main__':
    unittest.main()

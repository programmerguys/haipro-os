#!/usr/bin/env python3
"""Image identity and AVD isolation checks; these never run adb or an emulator."""
import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import subprocess
import tarfile
import tempfile
import unittest
import zipfile

def tempdir(test):
    directory = tempfile.TemporaryDirectory()
    test.addCleanup(directory.cleanup)
    return directory.name


CODE = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'image/emulator/start.py'))
FILES = ('system-qemu.img', 'vendor-qemu.img', 'ramdisk-qemu.img', 'kernel-ranchu',
         'userdata.img', 'encryptionkey.img', 'advancedFeatures.ini', 'kernel_cmdline.txt', 'build.prop')


BOOT_PARAMS = 'VerifiedBootParams.textproto'
BOOT_PARAMS_BYTES = b'# verified boot parameters\r\n'


class EmulatorIsolation(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        (self.root / 'images').mkdir()
        records = []
        for name in FILES:
            raw = name.encode()
            (self.root / 'images' / name).write_bytes(raw)
            records.append({'path': name, 'bytes': len(raw), 'sha256': hashlib.sha256(raw).hexdigest()})
        (self.root / 'images.json').write_text(json.dumps({
            'schema': 'taku.emulator-images/1', 'abi': 'arm64-v8a', 'files': records}))

    def test_tampered_image_rejected(self):
        CODE['verify_images'](self.root)
        (self.root / 'images/system-qemu.img').write_text('another platform')
        with self.assertRaises(ValueError):
            CODE['verify_images'](self.root)

    def test_missing_image_rejected(self):
        (self.root / 'images/kernel-ranchu').unlink()
        with self.assertRaises(ValueError):
            CODE['verify_images'](self.root)

    def test_sdk_aliases_resolve_verified_images(self):
        CODE['sdk_names'](self.root / 'images')
        self.assertEqual((self.root / 'images/system.img').resolve(), (self.root / 'images/system-qemu.img').resolve())
        CODE['verify_images'](self.root)

    def test_foreign_sdk_alias_untouched(self):
        alias = self.root / 'images/system.img'
        alias.write_text('another image')
        with self.assertRaises(ValueError):
            CODE['sdk_names'](self.root / 'images')
        self.assertEqual(alias.read_text(), 'another image')

    def test_existing_foreign_avd_untouched(self):
        home = self.root / 'avds'
        home.mkdir()
        old = home / 'Existing.ini'
        old.write_text('foreign configuration')
        with self.assertRaises(ValueError):
            CODE['prepare_avd'](home, 'Existing', self.root, 'hash')
        self.assertEqual(old.read_text(), 'foreign configuration')
        self.assertFalse((home / 'Existing.avd').exists())

    def test_restart_keeps_data_but_image_change_rejected(self):
        home = self.root / 'avds'
        avd = CODE['prepare_avd'](home, 'New', self.root, 'hash')
        data = avd / 'userdata-qemu.img'
        data.write_text('user data')
        CODE['prepare_avd'](home, 'New', self.root, 'hash')
        with self.assertRaises(ValueError):
            CODE['prepare_avd'](home, 'New', self.root, 'new hash')
        self.assertEqual(data.read_text(), 'user data')
        self.assertIn('hw.gpu.mode=host', (avd / 'config.ini').read_text())
        self.assertIn('hw.cpu.arch=arm64', (avd / 'config.ini').read_text())

    def write_receipt(self, abi):
        receipt = json.loads((self.root / 'images.json').read_text())
        receipt['abi'] = abi
        if abi == 'x86_64':
            (self.root / 'images' / BOOT_PARAMS).write_bytes(BOOT_PARAMS_BYTES)
            receipt['files'].append({
                'path': BOOT_PARAMS, 'bytes': len(BOOT_PARAMS_BYTES),
                'sha256': hashlib.sha256(BOOT_PARAMS_BYTES).hexdigest(),
            })
        (self.root / 'images.json').write_text(json.dumps(receipt))

    def test_x86_64_receipt_creates_x86_64_avd(self):
        self.write_receipt('x86_64')
        digest, abi = CODE['verify_images'](self.root)
        self.assertEqual(abi, 'x86_64')
        avd = CODE['prepare_avd'](self.root / 'avds', 'X86', self.root, digest, abi)
        config = (avd / 'config.ini').read_text()
        self.assertIn('abi.type=x86_64\n', config)
        self.assertIn('hw.cpu.arch=x86_64\n', config)
        self.assertIn('hw.cpu.ncore=4\n', config)
        self.assertIn('hw.ramSize=4096\n', config)

    def test_avd_resources_and_gpu_recorded(self):
        digest, abi = CODE['verify_images'](self.root)
        avd = CODE['prepare_avd'](self.root / 'avds', 'Small', self.root, digest, abi, 2, 3072, 'swiftshader_indirect')
        config = (avd / 'config.ini').read_text()
        for line in ('hw.cpu.ncore=2\n', 'hw.ramSize=3072\n', 'hw.gpu.mode=swiftshader_indirect\n'):
            self.assertIn(line, config)

    def test_unknown_abi_rejected(self):
        self.write_receipt('riscv64')
        with self.assertRaises(ValueError):
            CODE['verify_images'](self.root)

    def test_hard_link_alias_accepted(self):
        images = self.root / 'images'
        for alias, original in (('system.img', 'system-qemu.img'), ('vendor.img', 'vendor-qemu.img'),
                                ('ramdisk.img', 'ramdisk-qemu.img')):
            os.link(images / original, images / alias)
        CODE['sdk_names'](images)
        CODE['verify_images'](self.root)


class EmulatorAbi(unittest.TestCase):
    ABI = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'image/emulator/verify-abi.py'))

    def product(self, libraries, installed=()):
        root = Path(tempdir(self))
        apk = root / self.ABI['AGENT']
        apk.parent.mkdir(parents=True)
        with zipfile.ZipFile(apk, 'w') as archive:
            for name, machine in libraries.items():
                archive.writestr(name, b'\x7fELF\x02\x01\x01' + bytes(11) + machine.to_bytes(2, 'little'))
        for name in installed:
            target = root / self.ABI['ARM64_ONLY'][name]
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(b'arm64')
        return root

    def test_x86_64_agent_and_omissions_accepted(self):
        root = self.product({'lib/x86_64/libhermes.so': 0x3E, 'lib/arm64-v8a/libhermes.so': 0xB7})
        result = self.ABI['verify'](root, 'x86_64', list(self.ABI['ARM64_ONLY']))
        self.assertEqual(result['agentLibraries'], 1)

    def test_arm64_only_agent_rejected_on_x86_64(self):
        root = self.product({'lib/arm64-v8a/libhermes.so': 0xB7})
        with self.assertRaisesRegex(ValueError, 'lacks x86_64'):
            self.ABI['verify'](root, 'x86_64', [])

    def test_mislabelled_library_rejected(self):
        root = self.product({'lib/x86_64/libhermes.so': 0xB7})
        with self.assertRaisesRegex(ValueError, 'wrong machine'):
            self.ABI['verify'](root, 'x86_64', [])

    def test_installed_arm64_module_rejected(self):
        root = self.product({'lib/x86_64/libhermes.so': 0x3E}, installed=('taku-codex-runtime',))
        with self.assertRaisesRegex(ValueError, 'taku-codex-runtime'):
            self.ABI['verify'](root, 'x86_64', ['taku-codex-runtime'])


class WindowsExport(unittest.TestCase):
    EXPORT = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'image/emulator/export-windows.py'))

    def setUp(self):
        self.root = Path(tempdir(self))

    def archive(self, abi='x86_64', extra=None, *, include_boot_params=True, record_boot_params=True):
        records = []
        with tarfile.open(self.root / 'images.tar.gz', 'w:gz') as tar:
            for name in FILES:
                raw = name.encode()
                records.append({'path': name, 'bytes': len(raw), 'sha256': hashlib.sha256(raw).hexdigest()})
                self.add(tar, 'images/' + name, raw)
            if abi == 'x86_64':
                if include_boot_params:
                    self.add(tar, 'images/' + BOOT_PARAMS, BOOT_PARAMS_BYTES)
                if record_boot_params:
                    records.append({
                        'path': BOOT_PARAMS, 'bytes': len(BOOT_PARAMS_BYTES),
                        'sha256': hashlib.sha256(BOOT_PARAMS_BYTES).hexdigest(),
                    })
            receipt = {'schema': 'taku.emulator-images/1', 'abi': abi, 'product': 'lineage_taku_emu_x86_64',
                       'omittedArm64OnlyModules': ['TakuAudioEngine'], 'files': records}
            self.add(tar, 'images.json', json.dumps(receipt).encode())
            self.add(tar, 'island-artifacts.json', b'{}')
            if extra:
                extra(tar)
        return self.root / 'images.tar.gz'

    @staticmethod
    def add(tar, name, raw):
        info = tarfile.TarInfo(name)
        info.size = len(raw)
        tar.addfile(info, io.BytesIO(raw))

    def test_x86_64_archive_becomes_windows_zip(self):
        result = self.EXPORT['export'](self.archive(), self.root / 'taku.zip')
        folder = result['folder']
        self.assertTrue(folder.startswith('Taku-Emulator-x86_64-'))
        self.assertEqual(result['omittedArm64OnlyModules'], ['TakuAudioEngine'])
        with zipfile.ZipFile(self.root / 'taku.zip') as archive:
            names = set(archive.namelist())
            for name in ('start.py', 'Start-Taku.ps1', 'Start-Taku.cmd', 'README.txt', 'SHA256SUMS',
                         'images.json', 'island-artifacts.json', 'images/system-qemu.img'):
                self.assertIn(f'{folder}/{name}', names)
            self.assertEqual(archive.read(f'{folder}/images/{BOOT_PARAMS}'), BOOT_PARAMS_BYTES)
            script = archive.read(f'{folder}/Start-Taku.ps1')
            self.assertIn(b'\r\n', script)
            self.assertNotIn(b'\r\r', script)
            self.assertIn(b'images/kernel-ranchu', archive.read(f'{folder}/SHA256SUMS'))
            archive.extractall(self.root / 'out')
        digest, abi = CODE['verify_images'](self.root / 'out' / folder)
        self.assertEqual((digest[:12], abi), (result['receiptSha256'][:12], 'x86_64'))
        self.assertFalse((self.root / 'taku.zip.partial').exists())

    def test_missing_boot_params_rejected(self):
        output = self.root / 'taku.zip'
        for options, error in (
            ({'include_boot_params': False}, 'archive member: images/VerifiedBootParams'),
            ({'record_boot_params': False}, 'in images.json: VerifiedBootParams'),
        ):
            with self.subTest(options=options):
                with self.assertRaisesRegex(ValueError, error):
                    self.EXPORT['export'](self.archive(**options), output)
                self.assertFalse(output.exists())
                self.assertFalse(output.with_suffix('.zip.partial').exists())

    def test_arm64_archive_refused(self):
        with self.assertRaisesRegex(ValueError, 'x86_64'):
            self.EXPORT['export'](self.archive('arm64-v8a'), self.root / 'taku.zip')
        self.assertFalse((self.root / 'taku.zip').exists())

    def test_link_and_unexpected_members_refused(self):
        def link(tar):
            info = tarfile.TarInfo('images/system.img')
            info.type, info.linkname = tarfile.SYMTYPE, '/etc/passwd'
            tar.addfile(info)
        with self.assertRaisesRegex(ValueError, 'regular file'):
            self.EXPORT['export'](self.archive(extra=link), self.root / 'a.zip')
        with self.assertRaisesRegex(ValueError, 'Unexpected'):
            self.EXPORT['export'](self.archive(extra=lambda tar: self.add(tar, 'secrets.txt', b'x')),
                                  self.root / 'b.zip')

    def test_existing_output_kept(self):
        (self.root / 'taku.zip').write_text('keep')
        with self.assertRaisesRegex(ValueError, 'exists'):
            self.EXPORT['export'](self.archive(), self.root / 'taku.zip')
        self.assertEqual((self.root / 'taku.zip').read_text(), 'keep')


class EmulatorScripts(unittest.TestCase):
    ROOT = Path(__file__).resolve().parents[1] / 'image/emulator'

    def test_shell_syntax(self):
        for name in ('build.sh', 'cloud-run.sh'):
            subprocess.run(['bash', '-n', str(self.ROOT / name)], check=True)

    def test_cloud_run_rejects_unknown_arch_before_touching_host(self):
        result = subprocess.run(['bash', str(self.ROOT / 'cloud-run.sh')], capture_output=True, text=True,
                                env={'PATH': os.environ['PATH'], 'TAKU_RUN': '/nonexistent/run',
                                     'TAKU_EMULATOR_ARCH': 'riscv64'})
        self.assertEqual(result.returncode, 2)
        self.assertIn('Invalid TAKU_EMULATOR_ARCH', result.stderr)

    def test_cloud_run_requires_google_inputs_for_arm64_default(self):
        result = subprocess.run(['bash', str(self.ROOT / 'cloud-run.sh')], capture_output=True, text=True,
                                env={'PATH': os.environ['PATH'], 'TAKU_RUN': '/nonexistent/run',
                                     'TAKU_EMULATOR_BUILD_NUMBER': '1'})
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('TAKU_GAPPS_DIR', result.stderr)

    def test_windows_launcher_defaults(self):
        script = (self.ROOT / 'windows/Start-Taku.ps1').read_text()
        for needle in ('[int]$Cores = 4', '[int]$RamMB = 4096', '-accel-check', 'HypervisorPlatform',
                       "'--cores'", "'--ram'", "'--gpu'"):
            self.assertIn(needle, script)
        self.assertTrue(script.isascii(), 'Windows PowerShell 5.1 reads BOM-less scripts as ANSI')


if __name__ == '__main__':
    unittest.main()

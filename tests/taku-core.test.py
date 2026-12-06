"""Host Make evaluation of the Taku product declarations."""
import hashlib
from itertools import product
import json
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
CORE = 'vendor/taku/image/taku-core.mk'
EMU = 'image/emulator/lineage_taku_emu_arm64.mk'
EMU_X86_64 = 'image/emulator/lineage_taku_emu_x86_64.mk'
ARM64_ONLY = ('TakuAudioEngine', 'taku-magpie-runtime',
              'taku-codex-runtime', 'taku-code-mode-host')
ARM64_ONLY_DEBUG = ('taku-codex-runtime-archive', 'taku-code-mode-runtime-archive')
FIELDS = (
    'PRODUCT_PACKAGES', 'PRODUCT_PACKAGES_DEBUG', 'PRODUCT_COPY_FILES',
    'PRODUCT_SYSTEM_EXT_PROPERTIES', 'PRODUCT_PRODUCT_PROPERTIES',
    'PRODUCT_ARTIFACT_PATH_REQUIREMENT_ALLOWED_LIST',
    'PRODUCT_PACKAGE_OVERLAYS', 'DEVICE_PACKAGE_OVERLAYS',
    'SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS', 'INHERITED_PRODUCTS',
)
PROFILES = tuple(product(('user', 'userdebug', 'eng'), ('', 'false', 'true'),
                         ('', 'false', 'true'), ('', 'true')))
# Ordered Make expansions of image/taku.mk at c861bc072346a0d9a6253f856701878d5c90ed1c.
PIXEL_BASELINE = '7d79739391f4b6e294325781ec0eec6a48c5d0063eaa4737dd529cadfda8e98a'


def expand(makefile, profiles, *, emulator=False):
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        vendor = root / 'vendor/taku'
        vendor.mkdir(parents=True)
        (vendor / 'image').symlink_to(ROOT / 'image', target_is_directory=True)
        audio = vendor / 'system/audio-engine/models'
        audio.mkdir(parents=True)
        (audio / 'rom-files.mk').write_text(
            'ifneq ($(filter userdebug eng,$(TARGET_BUILD_VARIANT)),)\n'
            'PRODUCT_COPY_FILES += audio-model:system_ext/etc/taku-audio/models/test\nendif\n')
        (root / 'product.mk').write_text(makefile)
        # Android records inheritance markers in each product field at the call site.
        markers = ''.join(f'$(eval {field} += @inherit:$(1))'
                          for field in FIELDS if field != 'INHERITED_PRODUCTS')
        inherited = '\t$(eval INHERITED_PRODUCTS += $(1))' + markers + '\n'
        if emulator:
            inherited = ('\t$(if $(filter ' + CORE + ',$(1)),$(eval include $(1)),'
                         '$(eval INHERITED_PRODUCTS += $(1))'
                         '$(if $(filter vendor/taku/%,$(1)),' + markers + '))\n')
        harness = (
            'define inherit-product\n' + inherited + 'endef\n'
            'find-copy-subdir-files = rea-fixture:$(3)/fixture\n'
            'TARGET_COPY_OUT_SYSTEM := system\nTARGET_COPY_OUT_SYSTEM_EXT := system_ext\n'
            'TARGET_COPY_OUT_PRODUCT := product\ninclude product.mk\n'
            'dump:\n' + ''.join(f"\t@printf '%s\\n' '{field}=$(strip $({field}))'\n"
                                 for field in FIELDS)
        )
        (root / 'Makefile').write_text(harness)
        results = []
        for values in profiles:
            settings = ('TARGET_BUILD_VARIANT=' + values[0],)
            settings += tuple(name + '=' + value for name, value in zip(
                ('TAKU_INCLUDE_GOOGLE_APPS', 'TAKU_ENABLE_PIXEL_OTA',
                 'TAKU_PREINSTALL_PERSONAL_PROXY', 'TAKU_RELEASE_HARDENED'), values[1:5]) if value)
            output = subprocess.check_output(['make', 'dump', *settings], cwd=root, text=True)
            results.append(dict(line.split('=', 1) for line in output.splitlines()))
        return results


class TakuCoreTest(unittest.TestCase):
    def test_device_boundary(self):
        core = (ROOT / 'image/taku-core.mk').read_text()
        self.assertNotRegex(core, re.compile(
            r'tokay|pixel[ -]?9|lineage\.updater\.uri|TAKU_ENABLE_PIXEL_OTA|'
            r'TAKU_PREINSTALL_PERSONAL_PROXY|^\s*(PRODUCT_(DEVICE|NAME|MODEL)|'
            r'TARGET_SCREEN_\w+|BOARD_\w+)\s*[:+?]?=', re.I | re.M))
        pixel = (ROOT / 'image/taku.mk').read_text()
        emulator = (ROOT / EMU).read_text()
        self.assertEqual(pixel.count('include ' + CORE), 1)
        self.assertEqual(emulator.count('$(call inherit-product, ' + CORE + ')'), 1)
        self.assertNotIn('vendor/taku/image/taku.mk', emulator)
        x86_64 = (ROOT / EMU_X86_64).read_text()
        self.assertEqual(x86_64.count('$(call inherit-product, ' + CORE + ')'), 1)
        self.assertNotIn('vendor/taku/image/taku.mk', x86_64)

    def test_pixel_hardened_default_and_dev_escape_hatch(self):
        pixel = expand((ROOT / 'image/taku.mk').read_text(), PROFILES)
        kit = ROOT / 'tooling/app-kit'
        runtime_files = {'build-native.sh', 'menu-app/build.sh', 'menu-app/AndroidManifest.xml'}
        for folder in ('src', 'template'):
            runtime_files.update(p.relative_to(kit).as_posix() for p in (kit / 'menu-app' / folder).rglob('*')
                                 if p.is_file() and not p.name.startswith('.'))
        copies = {f'vendor/taku/tooling/app-kit/{name}:system_ext/etc/taku/app-kit/{name}'
                  for name in runtime_files}
        required_packages = {
            'TakuSurfaces', 'TakuArrival', 'TakuNotebook', 'TakuSurf', 'TakuSurfBrowserOverlay',
            'TakuMemory', 'TakuAssistant', 'TakuAgent', 'TakuClock',
            'TakuWeather', 'TakuAudioEngine', 'taku-netguard', 'taku-codex-runtime',
            'taku-code-mode-host', 'taku-magpie-gate', 'taku-magpie-runtime',
        }
        forbidden_hardened_debug = {
            'taku-godmode-plugin-sdk', 'taku-godmode-host', 'taku-godmode-host-launcher',
            'taku-adb', 'taku-rea-pack', 'taku-rea-provision', 'taku-rea-mcp', 'taku-rea-pack-config',
            'TakuGodMode', 'taku-codex-runtime-archive', 'taku-code-mode-runtime-archive',
        }
        for config, profile in zip(pixel, PROFILES):
            entries = config['PRODUCT_COPY_FILES'].split()
            self.assertCountEqual([entry for entry in entries if '/etc/taku/app-kit/' in entry], copies)
            self.assertFalse(any('/etc/taku/rea-provider' in entry for entry in entries), profile)
            packages = set(config['PRODUCT_PACKAGES'].split())
            self.assertTrue(required_packages.issubset(packages), (profile, required_packages - packages))
            sepolicy_dirs = set(config['SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS'].split())
            self.assertIn('vendor/taku/image/home/sepolicy', sepolicy_dirs)
            self.assertIn('vendor/taku/image/sepolicy', sepolicy_dirs)
            debug_packages = set(config['PRODUCT_PACKAGES_DEBUG'].split())
            self.assertEqual(debug_packages & forbidden_hardened_debug, set(), profile)

        dev_profiles = [('userdebug', '', 'false', '', 'false')]
        dev = expand((ROOT / 'image/taku.mk').read_text(), dev_profiles)[0]
        dev_debug = set(dev['PRODUCT_PACKAGES_DEBUG'].split())
        self.assertTrue(forbidden_hardened_debug.issubset(dev_debug), forbidden_hardened_debug - dev_debug)
        self.assertTrue(any('/etc/taku/rea-provider' in entry for entry in dev['PRODUCT_COPY_FILES'].split()))

    def test_surf_browser_and_role_overlay_ship_together(self):
        for product_path, is_emulator in (('image/taku.mk', False), (EMU, True)):
            for variant in ('user', 'userdebug'):
                [config] = expand((ROOT / product_path).read_text(), [(variant, '', '', '')],
                                  emulator=is_emulator)
                packages = config['PRODUCT_PACKAGES'].split()
                self.assertIn('TakuSurf', packages, (product_path, variant))
                self.assertIn('TakuSurfBrowserOverlay', packages, (product_path, variant))

    def test_emulator_core_has_no_extra_entries(self):
        profiles = [('userdebug', google, 'false', '') for google in ('', 'false', 'true')]
        pixel = expand((ROOT / 'image/taku.mk').read_text(), profiles)
        emulator = expand((ROOT / EMU).read_text(), profiles, emulator=True)
        for expected, actual in zip(pixel, emulator):
            for field, suffix in (
                ('PRODUCT_PACKAGES', 'libaudiopreprocessing'),
                ('PRODUCT_SYSTEM_EXT_PROPERTIES',
                 'ro.taku.image.target=emulator lineage.updater.uri=http://127.0.0.1:9/emulator-no-ota'),
            ):
                self.assertEqual(actual[field], expected[field] + ' ' + suffix)
                actual[field] = expected[field]
            actual['INHERITED_PRODUCTS'] = actual['INHERITED_PRODUCTS'].removeprefix(
                'device/generic/goldfish/64bitonly/product/sdk_phone64_arm64.mk '
                'vendor/lineage/config/common_full_phone.mk ').strip()
            self.assertEqual(actual, expected)

    def test_x86_64_emulator_omits_only_arm64_native_modules(self):
        profiles = [('userdebug', google, 'false', '') for google in ('', 'false')]
        arm64 = expand((ROOT / EMU).read_text(), [('userdebug', 'false', 'false', '')] * 2, emulator=True)
        x86_64 = expand((ROOT / EMU_X86_64).read_text(), profiles, emulator=True)
        for expected, actual in zip(arm64, x86_64):
            packages = expected['PRODUCT_PACKAGES'].split()
            for name in ARM64_ONLY:
                self.assertEqual(packages.count(name), 1)
                packages.remove(name)
            self.assertEqual(actual['PRODUCT_PACKAGES'].split(), packages)
            self.assertNotIn('taku-audio/models', actual['PRODUCT_COPY_FILES'])
            self.assertIn('taku-audio/models', expected['PRODUCT_COPY_FILES'])
            self.assertNotIn('google-services.mk', actual['INHERITED_PRODUCTS'])
            self.assertIn('sdk_phone64_x86_64.mk', actual['INHERITED_PRODUCTS'])
            self.assertNotIn('arm64', actual['INHERITED_PRODUCTS'])
        # Unhardened dev builds also omit ARM64-only debug archives on x86_64.
        [dev_arm64] = expand((ROOT / EMU).read_text(), [('userdebug', 'false', 'false', '', 'false')], emulator=True)
        [dev_x86_64] = expand((ROOT / EMU_X86_64).read_text(), [('userdebug', 'false', 'false', '', 'false')], emulator=True)
        debug = dev_arm64['PRODUCT_PACKAGES_DEBUG'].split()
        for name in ARM64_ONLY_DEBUG:
            self.assertEqual(debug.count(name), 1)
            debug.remove(name)
        self.assertEqual(dev_x86_64['PRODUCT_PACKAGES_DEBUG'].split(), debug)

    def test_unknown_native_abi_rejected(self):
        with self.assertRaises(subprocess.CalledProcessError):
            expand('TAKU_NATIVE_ABI := riscv64\n$(call inherit-product, ' + CORE + ')\n',
                   [('userdebug', 'false', 'false', '')], emulator=True)


if __name__ == '__main__':
    unittest.main()

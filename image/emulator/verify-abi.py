#!/usr/bin/env python3
"""Check that an emulator product's native code matches its ABI before export.

A custom Goldfish x86_64 image has no ARM translation: the Agent must carry x86_64
native code, and the ARM64-only modules left out by image/taku-core.mk must stay out.
"""
import argparse
import json
from pathlib import Path
import sys
import zipfile

sys.dont_write_bytecode = True

AGENT = 'system_ext/app/TakuAgent/TakuAgent.apk'
# Installed locations of the modules listed in TAKU_ARM64_ONLY_PACKAGES.
ARM64_ONLY = {
    'TakuAudioEngine': 'system_ext/priv-app/TakuAudioEngine',
    'taku-magpie-runtime': 'system_ext/bin/magpie-runtime',
    'taku-codex-runtime': 'system_ext/bin/codex-aarch64-unknown-linux-musl',
    'taku-code-mode-host': 'system_ext/bin/codex-code-mode-host',
    'taku-codex-runtime-archive': 'system_ext/etc/codex/codex.tar.gz',
    'taku-code-mode-runtime-archive': 'system_ext/etc/codex/code-mode-host.tar.gz',
}
# ELF e_machine values.
MACHINES = {'arm64-v8a': 0xB7, 'x86_64': 0x3E}


def verify(product, abi, omitted):
    unknown = set(omitted) - ARM64_ONLY.keys()
    if unknown:
        raise ValueError('Unknown omitted modules: ' + ', '.join(sorted(unknown)))
    if abi not in MACHINES:
        raise ValueError('Unsupported ABI: ' + abi)
    with zipfile.ZipFile(product / AGENT) as apk:
        libraries = [n for n in apk.namelist() if n.startswith(f'lib/{abi}/') and n.endswith('.so')]
        if not libraries:
            raise ValueError(f'TakuAgent lacks {abi} native code; build it with that ABI')
        for name in libraries:
            header = apk.open(name).read(20)
            if header[:5] != b'\x7fELF\x02' or int.from_bytes(header[18:20], 'little') != MACHINES[abi]:
                raise ValueError('TakuAgent native library has the wrong machine: ' + name)
    for name in omitted:
        if (product / ARM64_ONLY[name]).exists():
            raise ValueError('ARM64-only module was installed: ' + name)
    return {'schema': 'taku.emulator-abi/1', 'abi': abi, 'agentLibraries': len(libraries),
            'omittedArm64OnlyModules': sorted(omitted)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--product', type=Path, required=True)
    parser.add_argument('--abi', required=True, choices=sorted(MACHINES))
    parser.add_argument('--omitted', nargs='*', default=[])
    args = parser.parse_args()
    print(json.dumps(verify(args.product, args.abi, args.omitted)))


if __name__ == '__main__':
    main()

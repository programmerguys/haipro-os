#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Assemble the optional APK-signed offline base. No hot-bundle signing material lives here."""
import ctypes
import hashlib
import json
from pathlib import Path
import os
import re
import runpy
import shutil
import ssl
import subprocess
import sys
import zipfile

APP = Path(__file__).resolve().parent.parent
ROOT = APP.parent.parent
TRUST = 'assets/hot-bundle/trust.json'
PREFIX = 'assets/liveos-base/'
SCHEMA = 'haipro.liveos-base/1'
FILES = ('vendor.hbc', 'app.hbc', 'evolve.zip', 'liveui.zip')


def sha(data):
    return hashlib.sha256(data).hexdigest()


def compact(data):
    return json.dumps(data, separators=(',', ':'), ensure_ascii=True).encode()


def fingerprint():
    # Same source closure as the ROM builder. Include untracked build inputs and exclude outputs.
    image = runpy.run_path(str(ROOT / 'image/agent_ui.py'))
    return sha(compact(image['source_inputs'](ROOT)))


def build_kits(work, build_id):
    for kind in ('evolve', 'liveui'):
        subprocess.run(['node', APP / 'scripts' / f'build-{kind}-kit.cjs',
                        '--base', work / 'split', '--build-id', build_id,
                        '--out', work / (kind + '-kit'), '--zip', work / (kind + '.zip'),
                        '--generated-at-ms', '0'], cwd=APP, check=True, stdout=subprocess.DEVNULL)


def describe(work):
    files = {}
    for name in FILES:
        data = (work / name).read_bytes()
        if not data:
            raise ValueError(f'empty offline asset {name}')
        files[name] = {'size': len(data), 'sha256': sha(data)}
    return files


def metadata(build_id, files):
    return compact(dict(schema=SCHEMA, baseBuildId=build_id, hostAbi=1, files=files)) + b'\n'


def prepare(work):
    # A full, fresh split and both kits come from the same source tree. No cached overlay input.
    subprocess.run(['node', APP / 'scripts/build-split-hbc.cjs', '--out', work / 'split'], cwd=APP, check=True)
    for name in ('vendor.hbc', 'app.hbc'):
        shutil.copyfile(work / 'split' / name, work / name)
    # Normalize self-references before hashing. The HBC, original editable source (including
    # changes elided by Metro), link table, compiler binary and resolver all enter the ID.
    build_kits(work, 'factory-unbound')
    build_id = 'factory-' + sha(metadata('factory-unbound', describe(work)))[:48]
    build_kits(work, build_id)
    files = describe(work)
    evolve = json.loads((work / 'evolve-kit/kit.json').read_bytes())
    liveui = json.loads((work / 'liveui-kit/liveui-kit.json').read_bytes())
    if evolve['base'] != dict(buildId=build_id, hostAbi=1, vendor=files['vendor.hbc'], app=files['app.hbc']):
        raise ValueError('evolve kit does not match the split base')
    if liveui['baseBuildId'] != build_id or liveui['esbuild']['platform'] != 'android-arm64':
        raise ValueError('live UI kit does not match the split base')
    print(f'LiveOS base {build_id}, {len(liveui["files"])} editable files')
    return metadata(build_id, files)


def authority(manifest, certificate):
    build_id = json.loads(manifest)['baseBuildId']
    if not re.fullmatch(r'factory-[0-9a-f]{48}', build_id):
        raise ValueError('Invalid LiveOS base ID')
    signer = dict(authority='org.agentos.assistant.agent-gateway',
                  certificateSha256=sha(ssl.PEM_cert_to_DER_cert(certificate.read_text('ascii'))),
                  baseBuildId=build_id)
    return compact(dict(schema='haipro.hot-bundle-trust/1', keys=[], deviceSigner=signer)) + b'\n'


def embed(apk, work, manifest, certificate):
    # Append only the fixed asset allowlist to a private copy; never copy a staging tree.
    dest = work / 'factory.apk'
    shutil.copyfile(apk, dest)
    with zipfile.ZipFile(dest, 'a') as out:
        if TRUST in out.namelist():
            raise ValueError('Refusing to replace an existing hot-bundle trust asset')
        if any(path.startswith(PREFIX) for path in out.namelist()):
            raise ValueError('Gradle APK already has a LiveOS base')
        out.writestr(zipfile.ZipInfo(TRUST), authority(manifest, certificate))
        for name in (*FILES, 'base.json'):
            entry = zipfile.ZipInfo(PREFIX + name)
            out.writestr(entry, manifest if name == 'base.json' else (work / name).read_bytes())


def verify(apk, certificate):
    with zipfile.ZipFile(apk) as package:
        paths = [name for name in package.namelist() if name.startswith(PREFIX)]
        if sorted(paths) != sorted(PREFIX + name for name in (*FILES, 'base.json')):
            raise ValueError('unexpected, duplicate or missing LiveOS assets')
        raw = package.read(PREFIX + 'base.json')
        if package.namelist().count(TRUST) != 1 or package.read(TRUST) != authority(raw, certificate):
            raise ValueError('Missing or inconsistent device signer trust asset')
        files = {}
        for name in FILES:
            data = package.read(PREFIX + name)
            files[name] = {'size': len(data), 'sha256': sha(data)}
        if raw != metadata(json.loads(raw)['baseBuildId'], files):
            raise ValueError('packaged LiveOS files do not match their manifest')


def publish(candidate, destination):
    """Swap the complete verified set in one operation; never rename the two files separately."""
    expected = {'TakuAgent.apk', 'TakuAgent.apk.idsig', 'gradle.sha256'}
    if candidate.is_symlink() or destination.is_symlink():
        raise ValueError('Refusing to swap a symlink')
    if {p.name for p in candidate.iterdir()} != expected or any(
            p.is_symlink() or not p.is_file() or not p.stat().st_size for p in candidate.iterdir()):
        raise ValueError('Incomplete LiveOS release set')
    if not destination.exists():
        candidate.rename(destination)
        return

    # A successful exchange moves the previous pair into our private temporary directory.
    # Never discard unrelated files from a directory someone else may be using.
    if any(p.name not in expected or not p.is_file() or p.is_symlink() for p in destination.iterdir()):
        raise ValueError('Unexpected contents in LiveOS output directory')
    libc = ctypes.CDLL(None, use_errno=True)
    src, dst = os.fsencode(candidate), os.fsencode(destination)
    if sys.platform == 'darwin':
        result = libc.renamex_np(src, dst, 2)  # RENAME_SWAP
    elif sys.platform.startswith('linux') and hasattr(libc, 'renameat2'):
        result = libc.renameat2(-100, src, -100, dst, 2)  # AT_FDCWD, RENAME_EXCHANGE
    else:
        raise OSError('Atomic directory exchange is unavailable on this host')
    if result:
        error = ctypes.get_errno()
        raise OSError(error, os.strerror(error))


if __name__ == '__main__':
    action, *args = sys.argv[1:]
    if action == 'fingerprint' and not args:
        print(fingerprint())
    elif action == 'embed' and len(args) == 4:
        apk, parent, expected, certificate = args
        work = Path(parent).resolve()
        manifest = prepare(work)
        if fingerprint() != expected:
            raise ValueError('Agent sources changed during build')
        embed(Path(apk), work, manifest, Path(certificate))
    elif action == 'publish' and len(args) == 2:
        publish(Path(args[0]), Path(args[1]))
    elif action == 'verify' and len(args) == 2:
        verify(Path(args[0]), Path(args[1]))
    else:
        raise SystemExit('Use TAKU_LIVEOS_BASE=1 npm run build:android')

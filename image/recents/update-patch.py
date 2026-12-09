#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Regenerate image/recents (taku-recents.patch and manifest.json) from the pinned Launcher3 bytes.

Upstream bytes come from tests/fixtures/recents (the pinned upstream files, the same ones
tests/recents-patches.test.py applies the patch to) or from --upstream-root (a packages/apps/Launcher3
checkout at the pinned commit). The current patch is applied to them first, so every hook it already
carries is kept byte for byte; then:

  * owned sources are installed: image/recents/src/** (Taku files that live only in this patch), the shell
    policy glue (system/island/src/com/haipro/live/shell/*.java) and the pure-Java Live-OS kernel subset
    (system/live-kernel/java, minus host tools), all under quickstep/src/;
  * EDITS are applied: anchored replacements in upstream files; each anchor must occur exactly once, and an
    edit already present is skipped, so running this twice changes nothing.

The patch is written with `git diff --cached` (the committed patch's own format), and the manifest records
each file's before / after hash. Nothing here builds Launcher3 or touches a device.
"""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / 'image/recents'
PATCH = OUTPUT / 'taku-recents.patch'
FIXTURES = ROOT / 'tests/fixtures/recents'
OWNED = OUTPUT / 'src'
SHELL = ROOT / 'system/island/src/com/haipro/live/shell'
KERNEL = ROOT / 'system/live-kernel/java'
KERNEL_EXCLUDED = {'PolicyCli.java', 'PolicyReplay.java', 'AgentCells.java'}
SRC = 'quickstep/src/'

# Live-OS (C1): the deck's corner radius reads launcher.recents.params (TakuRecentsLivePolicy).
EDITS = {
    'quickstep/src/com/android/quickstep/util/TaskCornerRadius.java': [
        ('            return 36f * resources.getDisplayMetrics().density;\n',
         '            TakuRecentsLivePolicy.install(context);\n'
         '            return TakuRecentsLivePolicy.values().cornerRadiusDp * resources.getDisplayMetrics().density;\n'),
    ],
}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def git(repo, *args, **kwargs):
    return subprocess.run(['git', '-C', str(repo), *args], check=True, **kwargs)


def owned_files():
    """{path in Launcher3: source file} for every file this patch installs whole."""
    files = {}
    for source in sorted(OWNED.rglob('*')):
        if source.is_file():
            files[str(source.relative_to(OWNED))] = source
    for source in sorted(SHELL.glob('*.java')):
        files[SRC + str(source.relative_to(ROOT / 'system/island/src'))] = source
    for source in sorted(KERNEL.rglob('*.java')):
        if source.name not in KERNEL_EXCLUDED:
            files[SRC + str(source.relative_to(KERNEL))] = source
    return files


def apply_edits(path, text):
    for anchor, replacement in EDITS.get(path, []):
        if replacement in text and anchor not in text:
            continue
        count = text.count(anchor)
        if count != 1:
            raise ValueError(f'{path}: anchor must occur once, found {count}: {anchor[:60]!r}')
        text = text.replace(anchor, replacement)
    return text


def generate(upstream=None):
    manifest = json.loads((OUTPUT / 'manifest.json').read_text())
    if digest(PATCH.read_bytes()) != manifest['patchSha256']:
        raise ValueError('Existing recents patch hash differs from its manifest; review hook changes explicitly')
    with tempfile.TemporaryDirectory(prefix='taku-recents-patch-') as temp:
        repo = Path(temp)
        source = Path(upstream) if upstream else FIXTURES
        befores = {entry['path']: entry['beforeSha256'] for entry in manifest['files'] if entry['beforeSha256']}
        for path in sorted(set(befores) | set(EDITS)):
            data = (source / path).read_bytes()
            if path in befores and digest(data) != befores[path]:
                raise ValueError('Upstream bytes differ: ' + path)
            target = repo / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        git(repo, 'init', '-q')
        git(repo, 'add', '-A')
        git(repo, '-c', 'user.name=taku', '-c', 'user.email=taku@example.invalid', '-c', 'commit.gpgsign=false',
            'commit', '-qm', 'pinned upstream')
        git(repo, 'apply', '--whitespace=error', str(PATCH))
        for path, src in owned_files().items():
            target = repo / path
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src, target)
        for path in EDITS:
            target = repo / path
            target.write_text(apply_edits(path, target.read_text()))
        git(repo, 'add', '-A')
        content = git(repo, 'diff', '--cached', capture_output=True).stdout
        names = git(repo, 'diff', '--cached', '--name-only', capture_output=True, text=True).stdout.split()
        files = []
        for name in sorted(names):
            before = befores.get(name)
            if before is None and (source / name).is_file():
                before = digest((source / name).read_bytes())
            files.append({'path': name, 'beforeSha256': before, 'afterSha256': digest((repo / name).read_bytes())})
    PATCH.write_bytes(content)
    manifest['patchSha256'] = digest(content)
    manifest['files'] = files
    (OUTPUT / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
    return manifest


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--upstream-root', type=Path, help='packages/apps/Launcher3 at the pinned commit '
                        '(default: tests/fixtures/recents)')
    result = generate(parser.parse_args().upstream_root)
    print(json.dumps({'files': len(result['files']), 'patchSha256': result['patchSha256']}))

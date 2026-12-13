#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Build a one-shot TypeScript diagnostic filter, with no npm or submodule checkout."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
REV = '89d5d5b2849a0db0957065889ca58536fa6d2e4a'
URL = 'https://codeload.github.com/microsoft/typescript-go/tar.gz/' + REV
SHA = '580bcd627ab04188180fc732d336c9d8c839b3607a54d9c55cb856cd3fae0098'
ELF_SHA = 'ca095e0da3ee13902099e8686b26d1601b0540537b9cfbebec2cf687b7e969bb'


def digest(file):
    return hashlib.sha256(file.read_bytes()).hexdigest()


def build():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--archive', type=Path, help='pinned typescript-go tar.gz, checked before use')
    parser.add_argument('--out', type=Path, required=True, help='new directory for the executable and notices')
    parser.add_argument('--host', action='store_true', help='build the local test version')
    parser.add_argument('--offline', action='store_true', help='use the archive and the local Go module cache only')
    args = parser.parse_args()
    if args.offline and not args.archive:
        parser.error('--offline needs --archive')
    out = args.out.resolve()
    if out.exists():
        parser.error('choose a new output directory')
    out.parent.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, GOENV='off', GOWORK='off', GOAUTH='off', GOTOOLCHAIN='local',
               GOPROXY='off' if args.offline else 'https://proxy.golang.org',
               GOSUMDB='sum.golang.org', GOFLAGS='', GOPRIVATE='', GONOSUMDB='', GONOPROXY='',
               CGO_ENABLED='0', GOARM64='v8.0')
    if args.host:
        env.pop('GOOS', None)
        env.pop('GOARCH', None)
    else:
        env.update(GOOS='android', GOARCH='arm64')
    with tempfile.TemporaryDirectory(dir=out.parent, prefix='.typecheck-') as name:
        work = Path(name)
        source = work / 'source'
        source.mkdir()
        packed = work / 'result'
        packed.mkdir()
        archive = args.archive
        if not archive:
            archive = work / 'upstream.tar.gz'
            subprocess.run(['curl', '-qfsSL', '--proto', '=https', '--max-time', '180',
                            '--output', archive, URL], check=True)
        if digest(archive) != SHA:
            raise SystemExit('upstream archive digest mismatch')
        subprocess.run(['tar', '-xzf', archive, '-C', source, '--strip-components=1'], check=True)
        cmd = source / 'cmd/liveos-check'
        cmd.mkdir()
        shutil.copyfile(HERE / 'main.go', cmd / 'main.go')

        def go(*argv):
            return subprocess.check_output(['go', *argv], cwd=source, env=env, text=True).strip()

        if go('env', 'GOVERSION') != 'go1.27.0':
            raise SystemExit('this build is pinned to go1.27.0')
        exe = packed / 'liveos-check'
        go('build', '-mod=readonly', '-trimpath', '-buildvcs=false',
           '-ldflags=-s -w -buildid=', '-o', exe, './cmd/liveos-check')
        if not args.host and digest(exe) != ELF_SHA:
            raise SystemExit('unrecognized Android binary digest')
        manifest = URL + '\nsha256 ' + SHA + '\n' + go('version', '-m', exe).replace(str(exe), exe.name) + '\n'
        (packed / 'BUILD.txt').write_text(manifest, encoding='utf-8')
        for notice in ('LICENSE', 'NOTICE.txt'):
            shutil.copyfile(source / notice, packed / notice)
        notices = packed / 'licenses'
        notices.mkdir()
        goroot = Path(go('env', 'GOROOT'))
        lic = goroot / 'LICENSE'
        shutil.copyfile(lic if lic.is_file() else goroot.parent / 'LICENSE', notices / 'Go-LICENSE')
        shutil.copyfile(goroot / 'src/vendor/golang.org/x/net/LICENSE', notices / 'Go-vendor-x-net-LICENSE')
        template = '{{with .Module}}{{if not .Main}}{{.Path}} {{.Dir}}{{end}}{{end}}'
        for row in sorted(set(go('list', '-mod=readonly', '-deps', '-f', template, './cmd/liveos-check').splitlines())):
            if not row:
                continue
            module, _, directory = row.partition(' ')
            files = [p for p in Path(directory).iterdir() if p.name.upper().startswith(
                ('LICENSE', 'NOTICE', 'COPYING', 'PATENTS', 'COPYRIGHT', 'AUTHORS')) and p.is_file()]
            if not any(f.name.upper().startswith('LICENSE') for f in files):
                raise SystemExit('missing license for ' + module)
            for file in files:
                shutil.copyfile(file, notices / (module.replace('/', '-') + '-' + file.name))
        hashes = ''.join(f'{digest(p)}  {p.relative_to(packed)}\n' for p in sorted(packed.rglob('*')) if p.is_file())
        (packed / 'SHA256SUMS').write_text(hashes, encoding='utf-8')
        packed.rename(out)
        print(digest(out / exe.name), out / exe.name)


if __name__ == '__main__':
    build()

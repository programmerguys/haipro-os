"""Physical Pixel 9 only. Exercise the identical approved modules in our independent RN test app.
No system package, settings, live user desktop, credentials or platform key is needed here.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import time

import device_checks as dc

HOST = 'org.haipro.liveos.stagehost'
ACTIVITY = HOST + '/' + HOST + '.MainActivity'
BASE = Path(__file__).resolve().parent
now = time.monotonic_ns


class Physical:
    package = HOST

    def __init__(self):
        targets = []
        for line in subprocess.check_output(["adb", "devices", "-l"], text=True).splitlines():
            fields = line.split()
            if (len(fields) > 2 and fields[1] == "device" and any(a.startswith('usb:') for a in fields) and
                    'device:tokay' in fields and 'model:Pixel_9' in fields):
                targets.append(fields[0])
        if len(targets) != 1:
            raise RuntimeError('Expected one connected USB Pixel 9')
        self.ADB = ['adb', '-s', targets[0]]
        self.verify()

    def _cmd(self, cmd, timeout=15, data=None):
        if cmd[:3] != self.ADB:
            raise RuntimeError("WRONG_DEVICE")
        try:
            result = subprocess.run(cmd,input=data,capture_output=True,timeout=timeout)
        except subprocess.TimeoutExpired:
            raise RuntimeError("DEVICE_TIMEOUT") from None
        if result.returncode:
            raise RuntimeError("DEVICE_OPERATION_FAILED")
        return result.stdout

    def shell(self, cmd, data=None, timeout=15):
        return self._cmd(self.ADB+['shell','-T',cmd],timeout,data).decode().strip()

    def verify(self):
        if self.shell('test "$(getprop ro.product.device)" = tokay && test "$(getprop ro.product.model)" = "Pixel 9" && '
                      'test "$(getprop ro.kernel.qemu)" != 1 && test "$(am get-current-user)" = 0 && echo ok') != "ok":
            raise RuntimeError("UNEXPECTED_PHONE")

    def private(self, script, data=None):
        return self.shell("run-as "+HOST+" sh -c "+shlex.quote("set -eu; "+script), data)

    def _target(self):
        self.verify()
        if self.shell('dumpsys window | grep mCurrentFocus | grep -Fq '+shlex.quote(ACTIVITY)+
                      ' && echo foreground') != 'foreground':
            raise RuntimeError("ISOLATED_APP_NOT_FOREGROUND")

    def _capture(self, path):
        self._target()
        raw = self._cmd(self.ADB + ["exec-out","screencap","-p"])
        self._target()
        if not raw.startswith(b'\x89PNG') or path.is_symlink():
            raise RuntimeError("UNEXPECTED_SCREENSHOT")
        path.write_bytes(raw)

    def stage(self, data, digest, launch=False, reset=False):
        self.verify()
        if hashlib.sha256(data).hexdigest()!=digest:
            raise RuntimeError("BUNDLE_DRIFT")
        if not launch:
            self._target()
        elif self.shell('dumpsys window |grep mCurrentFocus |grep -Fq '+shlex.quote(ACTIVITY)+' && echo active || true') == 'active':
            raise RuntimeError("ALREADY_ACTIVE")
        token = digest + (" reset" if reset else "")
        command = ('mkdir -p files; cd files; umask 077; cat > index.android.bundle.tmp; '
                   'test "$(sha256sum index.android.bundle.tmp | cut -d " " -f 1)" = '+digest+'; '
                   'mv index.android.bundle.tmp index.android.bundle; '
                   'printf "%s\\n" '+shlex.quote(token)+' > ready.tmp; mv ready.tmp ready; echo staged')
        prior = self.private('cat files/visible 2>/dev/null || true')
        if prior==digest:
            if reset and not launch and self.private('test ! -e files/state.json && echo empty || true') == "empty":
                self._target()
                return dict(ms=None, send_ms=None, sha256=digest, existing_blank=True)
            raise RuntimeError("NOT_A_NEW_BUILD")
        dispatch = now()
        if self.private(command,data) != "staged":
            raise RuntimeError("TRANSFER_FAILED")
        accepted=now()
        if launch:
            self.shell("am start -W -n "+ACTIVITY,timeout=30)
        for _ in range(120):
            reply=self.private('cat files/visible 2>/dev/null || true')
            if reply==digest:
                visible=now()
                self._target()
                return dict(ms=round((visible-dispatch)/1e6,2), send_ms=round((accepted-dispatch)/1e6,2),
                            dispatch_ns=dispatch, ack_ns=visible, sha256=digest)
            time.sleep(.055)
        raise RuntimeError("NO_RELOAD_ACK")


def materials(src, build):
    js=build.with_suffix('.js').read_bytes()
    desc=json.loads(build.with_suffix('.json').read_text())
    if (src.is_symlink() or desc['sourceSha256']!=hashlib.sha256(src.read_bytes()).hexdigest()
            or desc['sha256']!=hashlib.sha256(js).hexdigest()):
        raise RuntimeError('CHECKED_SOURCE_MISMATCH')
    return js,desc


def main():
    os.umask(0o077)
    ap=argparse.ArgumentParser()
    ap.add_argument('out',type=Path)
    ap.add_argument('--verified',type=Path,required=True)
    ap.add_argument('--bundles',type=Path,default=Path('pixel-qa/js-build'))
    ap.add_argument('--launch',action="store_true")
    ap.add_argument('--check',action="store_true")
    args=ap.parse_args()
    if not args.out.name or args.out.exists():
        raise RuntimeError("NEW_OUTPUT_DIR_REQUIRED")
    report=json.loads((args.verified/'summary.json').read_text())
    if not report["ok"] or not report.get("restored"):
        raise RuntimeError("UNVERIFIED_INPUT")
    sources={"blank":BASE/"empty.tsx.inc"}
    for r in report["versions"]:
        src=args.verified/r["dir"]/"ready.tsx"
        if hashlib.sha256(src.read_bytes()).hexdigest()!=r['sha256']:
            raise RuntimeError("TSX_DRIFT")
        sources[r['dir']]=src
    queue=[(key,*materials(src,args.bundles/key)) for key,src in sources.items()]
    phone=Physical()
    args.out.mkdir(mode=0o700,parents=True)
    result=dict(ok=False,device="Pixel 9",mode="checks" if args.check else "precompiled playback",stages=[])
    dest=args.out/'summary.json'
    try:
        pid=None
        for key,data,desc in queue:
            folder=args.out/key
            folder.mkdir()
            r=phone.stage(data,desc['sha256'],launch=key=='blank' and args.launch,reset=key=='blank')
            after=phone.shell("pidof "+HOST)
            if not after.isdigit() or (pid is not None and pid!=after):
                raise RuntimeError("HOST_CHANGED")
            pid=after
            r.update(dir=key,source=desc['sourceSha256'],pid=pid)
            result['stages'].append(r)
            phone._capture(folder/'screen.png')
            print(key, r['ms'],flush=True)
            dest.write_text(json.dumps(result,indent=2))
            if args.check:
                with dc.pixel9(phone):
                    if key=="01":
                        trace=dc.first(folder)
                    if key==queue[-1][0]:
                        result['interaction']=dc.continuity(folder,trace)
        result['ok']=True
    finally:
        dest.write_text(json.dumps(result,indent=2))


if __name__=='__main__':
    main()


#!/usr/bin/env python3
"""Exercise real factory install, original entry point, hot cut, process restart and undo.
Uses a scripted change on an empty owner AVD. This is never an autonomous or G4 trial.
"""
import argparse
import datetime
import hashlib
import json
from pathlib import Path
import re
import shlex
import subprocess
import time
import uuid
from xml.etree import ElementTree

from capabilities import check, device


APP = 'org.agentos.agent'
SOURCE = 'src/chat/ChatSurfaces.tsx'


def run(serial, avd, out, stop_for_boot=False, resume=False):
    livecap = device(serial, avd)  # requires explicit emulator id, name and foreground owner
    if not resume:
        out.mkdir(parents=True, exist_ok=False)

    def adb(*args, binary=False):
        raw = subprocess.check_output(['adb', '-s', serial, *args], timeout=60)
        return raw if binary else raw.decode().strip()

    def call(method, **args):
        authority = 'agent.home-assistant' if method == 'livecap/runtime' else 'assistant.open-access'
        raw = adb('shell', 'content call --uri content://org.agentos.' + authority + ' --method ' + method
                  + ' --arg ' + shlex.quote(json.dumps(args, separators=(',', ':'))))
        check('result=' in raw, 'missing provider reply')
        data = json.loads(raw.split('result=', 1)[1].removesuffix('}]'))
        check(data.get('ok') is True, data.get('code', 'transport failure'))
        return data['result']

    def pid():
        value = adb('shell', 'pidof ' + APP)
        check(value.isdigit(), 'expected a single host process')
        return value

    def screen(name, expect, control):
        # A new file per attempt prevents stale XML on idle timeouts. Only retain synthetic evidence.
        for _ in range(3):
            scratch = '/data/local/tmp/factory-ui-' + uuid.uuid4().hex + '.xml'
            xml = adb('shell', f'uiautomator dump {scratch} >/dev/null && test -s {scratch} && cat {scratch} && unlink {scratch} || true')
            if not xml.startswith('<?xml'):
                continue
            matches = [n for n in ElementTree.fromstring(xml).iter('node')
                       if n.get('package') == APP and n.get('resource-id') == control
                       and expect in (n.get('text'), n.get('content-desc'))]
            if len(matches) == 1:
                frame = adb('exec-out', 'screencap', '-p', binary=True)
                check(frame.startswith(b'\x89PNG'), 'no screenshot')
                (out / (name + '.png')).write_bytes(frame)
                return matches[0]
            time.sleep(.35)
        raise AssertionError('expected control did not settle: ' + control)

    def host(build, layout):
        view = call('livecap/runtime')
        plan = view.get('plan') or {}
        check(view.get('autoCutReady') is True and plan.get('delivered') is True
              and plan.get('committed') is True and plan.get('layout') == layout
              and plan.get('buildId') == build, 'host did not deliver the exact build')
        hp = call('hotpatch/status')
        check(hp['effective']['buildId'] == build and hp['key']['keyId'] in view['trustedKeys'],
              'host and broker disagree')
        return plan

    check(adb('shell', 'id -u') == '0', 'adbd root required on this isolated AVD')
    check(not livecap('list', type='task', limit=1)['items'], 'use an empty AVD')
    boot = hashlib.sha256(adb('shell', 'cat /proc/sys/kernel/random/boot_id').encode()).hexdigest()
    if resume:
        # Never restart or pin a host by force on this path. The same early app process must
        # attach to the late system service. The operator only restarts the AVD and its Broker.
        saved = json.loads((out / 'pending.json').read_text())
        check((serial, avd) == (saved['serial'], saved['avd']) and boot != saved['boot'],
              'must resume on the same AVD after a real cold start')
        check(not (out / 'cycle.json').exists(), 'already complete')
        title, prefix = saved['title'], saved['prefix']
        record, applied, plan = saved['record'], saved['applied'], saved['plan']
        check(title.startswith('UTC date ') and record['scripted'] and not record['blindTrial'], 'wrong exercise')
        build = applied['buildId']
        original_sha = saved['originalSourceSha']
        early = call('livecap/runtime')
        check(early.get('state') == 'uninitialized' and not early.get('plan'), 'not an early unsupported launch')
        same_process = pid()
        adb('shell', 'am start -W -n ' + APP + '/.MainActivity')
        time.sleep(2)
        new_pid = pid()
        check(new_pid == same_process, 'late activation replaced the early app')
        relaunched = host(build, 'split-hbc-overlay')
        check(relaunched['launchAt'] != plan['launchAt'], 'previous launch reused')
        retry = call('liveui/bootstrap')
        check(retry['outcome'] == 'existing' and retry['ready'] and retry['effectiveBuildId'] == build
              and retry['rollbackIndex'] == applied['rollbackIndex'], 'enrollment disturbed the recovered build')
        record.update({'coldBoot': True, 'earlyProcessKept': True, 'brokerManuallyStarted': True,
                       'earlyState': early['state'], 'resumedBuildId': build})
    else:
        hp = call('hotpatch/status')
        check(hp.get('kit') is None and hp.get('rollbackIndex') == 0 and not hp.get('pendingBuildId'),
              'requires an unprovisioned host')
        check(call('liveui/status')['kit'] is None, 'preexisting workspace')
        adb('shell', 'am start -W -n ' + APP + '/.MainActivity')
        time.sleep(2)
        old = call('livecap/runtime')
        check(old['plan']['buildId'] is None and old['plan']['layout'] == 'single'
              and old['plan']['delivered'] and old['trustedKeys'], 'no delegated key or not the built-in launch')
        original_pid = pid()
        screen('builtin', 'Find a ticket', 'quick-start-quickTicket')
        first = call('liveui/bootstrap')
        check(first['outcome'] == 'committed' and first['ready'], 'unexpected factory outcome')
        base = first['baseBuildId']
        initial = host(base, 'split-hbc')
        check(original_pid == pid(), 'factory restarted the host')
        ready = call('liveui/status')
        check(ready['ready'] and ready['applyPlanSchema'] == 'haipro.liveui-plan/1'
              and ready['workspace']['clean'] and ready['history']['head'] == 'factory', 'not an empty factory')
        record = {'scripted': True, 'blindTrial': False, 'factory': initial, 'files': ready['kit']['files']}
        (out / 'factory.json').write_text(json.dumps(record, indent=2) + '\n')

        src = call('liveui/read', path=SOURCE)
        nonce = uuid.uuid4().hex[:5]
        title, prefix = 'UTC date ' + nonce, 'Today ' + nonce + ' '
        hook = 'onPress={() => onStart(t(prompt))}'
        check(src['content'].count(hook) == 1 and src['content'].count('t(label)') == 2, 'source contract changed')
        code = src['content'].replace('t(label)', "label === 'quickTicket' ? '" + title + "' : t(label)")
        code = code.replace(hook, "onPress={() => onStart(label === 'quickTicket' ? '" + prefix
                            + "' + new Date().toISOString().slice(0, 10) : t(prompt))}")
        write = call('liveui/write', path=SOURCE, content=code, expectSha256=src['sha256'])
        check(not write['applied'] and write['sha256'] == hashlib.sha256(code.encode()).hexdigest(), 'draft mismatch')
        preview = call('liveui/apply', dryRun=True)
        check(preview['outcome'] == 'checked' and preview['plannedModules'] == [SOURCE] and not preview['removed'],
              'preview contains other edits')
        check(host(base, 'split-hbc') == initial, 'preview performed a cut')
        applied = call('liveui/apply', summary='Isolated AVD draft check', expectedPlanDigest=preview['planDigest'], waitMs=12000)
        check(applied['outcome'] == 'committed' and pid() == original_pid, 'hot cut failed or restarted host')
        build = applied['buildId']
        plan = host(build, 'split-hbc-overlay')
        screen('changed', title, 'quick-start-quickTicket')
        repeat = call('liveui/bootstrap')
        check(repeat['outcome'] == 'existing' and repeat['ready'] and repeat['effectiveBuildId'] == build
              and repeat['rollbackIndex'] == applied['rollbackIndex'], 'repeat changed a working overlay')
        original_sha = src['sha256']
        if stop_for_boot:
            # No source contents, account data or key material in the handoff.
            pending = dict(serial=serial, avd=avd, boot=boot, record=record, title=title, prefix=prefix, plan=plan,
                           applied={k: applied[k] for k in ('buildId', 'rollbackIndex', 'revId', 'overlayBytes')},
                           originalSourceSha=original_sha)
            (out / 'pending.json').write_text(json.dumps(pending, indent=2) + '\n')
            print('Overlay verified. Pending a fresh AVD boot and late Broker test.')
            return
        adb('shell', 'am start -S -W -n ' + APP + '/.MainActivity')
        time.sleep(2)
        new_pid = pid()
        relaunched = host(build, 'split-hbc-overlay')
        check(original_pid != new_pid and relaunched['launchAt'] != plan['launchAt'], 'did not relaunch')
    button = screen('relaunched', title, 'quick-start-quickTicket')
    check(button.get('clickable') == 'true', 'target is not interactive')
    x, y, r, b = map(int, re.findall(r'\d+', button.get('bounds')))
    date = adb('shell', 'date -u +%F')
    adb('shell', f'input tap {(x+r)//2} {(y+b)//2}')
    time.sleep(.8)
    screen('draft', prefix + date, 'message-input')
    status = call('liveui/status')
    check(status['history']['head'] == applied['revId'] and status['workspace']['modified'] == [SOURCE]
          and not status['workspace']['new'], 'source changed, refusing undo')
    undo = call('liveui/undo', waitMs=12000)
    check(undo['outcome'] == 'committed' and undo['head'] == 'factory' and new_pid == pid(), 'undo failed')
    restored = host(undo['buildId'], 'split-hbc')
    check(call('liveui/read', path=SOURCE)['sha256'] == original_sha, 'original bytes were not restored')
    screen('restored', prefix + date, 'message-input')
    check(not livecap('list', type='task', limit=1)['items'], 'unexpected task')
    record.update({'completedAt': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'hotCut': plan,
                   'overlayBytes': applied['overlayBytes'], 'pidStableAcrossCuts': True, 'processRestart': relaunched,
                   'undo': restored, 'draftPreserved': True, 'originalSourceRestored': True, 'tasks': 0})
    (out / 'cycle.json').write_text(json.dumps(record, indent=2) + '\n')
    print(json.dumps(record))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--avd', required=True)
    parser.add_argument('--out', type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--stop-for-boot', action='store_true', help='Save the active overlay and stop for a cold AVD boot')
    mode.add_argument('--resume', action='store_true', help='Resume the same unmodified AVD after starting its Broker late')
    options = parser.parse_args()
    run(options.serial, options.avd, options.out, options.stop_for_boot, options.resume)

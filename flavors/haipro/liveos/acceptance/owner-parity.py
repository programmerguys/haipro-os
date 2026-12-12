#!/usr/bin/env python3
"""Exercise both real caller paths on an isolated emulator. No model, screenshot contents or account required."""
import argparse
import re
import subprocess
from pathlib import Path
import time
import uuid
from xml.etree import ElementTree
from capabilities import check, device

LAB = 'org.agentos.agent/.bridge.livelab.LiveLabActivity'
CAP = 'screenshot.cite'


def run(serial, avd, output):
    call = device(serial, avd)
    output.mkdir(exist_ok=True, parents=True)

    def adb(*args):
        return subprocess.check_output(['adb', '-s', serial, *args], timeout=30)

    def page():
        remote = '/data/local/tmp/live-ui-' + uuid.uuid4().hex + '.xml'
        raw = adb('shell', f'uiautomator dump {remote} >/dev/null && cat {remote} && unlink {remote}')
        return {n.get('text'):n.get('bounds') for n in ElementTree.fromstring(raw).iter('node') if n.get('text')}

    def wait_for(label):
        for _ in range(4):
            current = page()
            for text, bounds in current.items():
                if label in text:
                    return current, bounds
            time.sleep(.3)
        raise RuntimeError(f'Expected {label!r} in Live Lab')

    def tap(text):
        screen, bounds = wait_for(text)
        check(text in screen and 'Live Lab' in screen, 'unexpected foreground or label')
        x, y, right, bottom = (int(i) for i in re.findall(r'\d+', bounds))
        adb('shell', f'input tap {(x + right) // 2} {(y + bottom) // 2}')
        time.sleep(1)

    def capture(name, root, label):
        screen, _ = wait_for(label)
        check(any(root in t for t in screen), 'GUI did not pick up broker root')
        # Never retain frames with Notebook content. Caller must supply a dedicated empty test AVD.
        check(any('没有可选截图' in t for t in screen), 'Notebook contains user material')
        (output / f'{name}.png').write_bytes(adb('exec-out', 'screencap', '-p'))

    check(not call('list', type='screenshot', limit=1)['items'], 'use an empty AVD')
    start = call('status')
    prior = start['active'].get(CAP)
    check(not prior or (prior.get('definition', {}).get('targets', {}).get('type') == 'screenshot'), 'unexpected definition')
    adb('shell', 'am start -W -n ' + LAB)
    tap('选择 Notebook 截图')
    change = '添加带来源引用' if prior is None else ('停用带来源引用' if prior['enabled'] else '启用带来源引用')
    tap(change)
    state = call('state', capId=CAP)
    enabled = not (prior and prior['enabled'])
    check(state['enabled'] == enabled and state['rootRev'] != start['rootRev'], 'UI did not change active revision')
    capture('gui-write', state['rootRev'], '截图引用 · 已启用' if enabled else '截图引用 · 已停用')
    undone = call('undo', capId=CAP, requestId=str(uuid.uuid4()), expectedRootRev=state['rootRev'])
    expected = '截图引用 · 未安装' if prior is None else ('截图引用 · 已启用' if prior['enabled'] else '截图引用 · 已停用')
    capture('agent-undo', undone['rootRev'], expected)
    check(call('status')['active'] == start['active'], 'other capability state changed')
    print('GUI → Agent → undo → GUI, versions matched. No image was cited or sent.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--avd', required=True)
    parser.add_argument('--out', type=Path, required=True)
    opts = parser.parse_args()
    run(opts.serial, opts.avd, opts.out)

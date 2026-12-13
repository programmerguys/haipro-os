#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run synthetic Hermes checks on one offline development AVD. Never install or reconfigure it."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import secrets
import subprocess
import sys

PROVIDER = 'content://org.agentos.liveprobe/'


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def callback(body, check):
    test = {'setup': 'globalThis.sample = {value: 7};', 'body': body, 'check': check}
    return b'LIVEOS-CALLBACK/1\n' + json.dumps(test, separators=(',', ':')).encode('utf-8')


def cases():
    yield 'strict true', b'1 + 1 === 2', 'passed'
    yield 'strict false', b'false', 'failed'
    yield 'truthy value', b'1', 'failed'
    yield 'thrown error', b'throw new Error("synthetic");', 'exception'
    yield 'UTF-8', '"雪🚲".length === 3'.encode('utf-8'), 'passed'
    yield 'invalid UTF-8', b'\xff\xfe', 'invalid'
    yield 'write global', b'globalThis.trialFlag = 42; globalThis.trialFlag === 42', 'passed'
    yield 'fresh global', b'typeof globalThis.trialFlag === "undefined"', 'passed'
    yield 'no host APIs', (
        b'typeof fetch === "undefined" && typeof XMLHttpRequest === "undefined" && '
        b'typeof WebSocket === "undefined" && typeof require === "undefined" && '
        b'typeof nativeCallSyncHook === "undefined" && typeof __turboModuleProxy === "undefined" && '
        b'typeof NativeModules === "undefined" && typeof process === "undefined"'
    ), 'passed'
    yield 'callback state', callback('{ globalThis.sample.value += 3; }', 'globalThis.sample.value === 10'), 'passed'
    yield 'callback mismatch', callback('{ globalThis.sample.value += 3; }', 'globalThis.sample.value === 11'), 'failed'
    yield 'callback exception', callback('{ throw new Error("synthetic"); }', 'globalThis.sample.value === 10'), 'exception'
    yield 'callback vacuous assertion', callback('{ globalThis.sample.value += 3; }', 'true'), 'failed'
    yield 'check changes state', callback('{}', '++globalThis.sample.value === 9'), 'failed'
    yield 'fresh control', callback('{ globalThis.bodyRan = true; }', 'globalThis.bodyRan === true'), 'passed'
    yield 'asynchronous result refused', callback(
        '{ globalThis.sample.value += 3; return {then() {}}; }', 'globalThis.sample.value === 10'
    ), 'failed'
    yield 'deadline', b'while (true) {}', 'timeout'
    yield 'recovery', b'true', 'passed'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--avd', required=True)
    parser.add_argument('--apk', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    require(re.fullmatch(r'emulator-[0-9]+', args.serial), 'emulator serial required')
    require(re.fullmatch(r'[A-Za-z0-9_.-]+', args.avd), 'invalid AVD name')
    require(not args.out.exists(), 'output already exists')
    digest = hashlib.sha256(args.apk.read_bytes()).hexdigest()

    def adb(*command, payload=b'', repeat=False):
        result = subprocess.run(['adb', '-s', args.serial, *command], input=payload,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15)
        if repeat:
            output = result.stdout + result.stderr
            require(b'FileNotFoundException' in output and b'unavailable' in output
                    and b'"sha256"' not in output, 'result consumption unconfirmed')
            return
        require(result.returncode == 0, 'ADB command failed')
        return result.stdout.decode('utf-8').strip()

    def shell(command, **kwargs):
        return adb('shell', '-T', command, **kwargs)

    def preflight():
        name = adb('emu', 'avd', 'name').splitlines()
        require(name and name[0] == args.avd, 'wrong AVD')
        require(shell('getprop ro.kernel.qemu') == '1', 'non-emulator target')
        require(shell('id -u') == '0', 'root adbd required')
        require(shell('getenforce') == 'Enforcing', 'SELinux must enforce')
        require(shell('am get-current-user') == '0', 'unexpected Android user')
        routes = shell('ip route show table all').splitlines()
        require(routes and all(re.search(r'\bdev dummy0\b', line) for line in routes
                               if re.search(r'\bdefault\b', line)), 'offline state unconfirmed')
        installed = shell('pm path org.agentos.liveprobe')
        match = re.fullmatch(r'package:(/data/app/[A-Za-z0-9_./~=+-]+/base\.apk)', installed)
        require(match, 'expected one installed development probe')
        require(shell('sha256sum ' + match.group(1)).startswith(digest + ' '), 'probe digest mismatch')

    preflight()
    rows = []
    pids = set()
    for case, payload, expected in cases():
        token = secrets.token_hex(16)
        require(not shell('content write --uri ' + PROVIDER + 'run/' + token, payload=payload),
                case + ' write failed')
        read = 'content read --uri ' + PROVIDER + 'result/' + token
        answer = json.loads(shell(read))
        require(type(answer) is dict and set(answer) == {'status', 'sha256', 'isolatedUid', 'pid'},
                case + ' unexpected response fields')
        require(answer['status'] == expected, case + ' unexpected status')
        uid, pid = answer['isolatedUid'], answer['pid']
        require(type(uid) is int and type(pid) is int, case + ' missing process identity')
        if expected == 'invalid':
            require(uid == pid == -1 and answer['sha256'] is None, case + ' input was executed')
        else:
            require(90000 <= uid < 100000 and pid > 0 and pid not in pids,
                    case + ' isolated process unconfirmed')
            require(answer['sha256'] == hashlib.sha256(payload).hexdigest(), case + ' digest mismatch')
            pids.add(pid)
        if not rows:
            shell(read, repeat=True)
        rows.append({'case': case, **answer})

    preflight()
    report = {'scope': 'offline AVD synthetic Hermes regression', 'apkSha256': digest,
              'secondReadRejected': True, 'cases': rows}
    with args.out.open('x', encoding='utf-8') as output:
        json.dump(report, output, indent=2)
        output.write('\n')
    print(f'{len(rows)} cases passed, one-shot read confirmed')


if __name__ == '__main__':
    try:
        main()
    except RuntimeError as failure:
        sys.exit(str(failure))
    except (OSError, ValueError, subprocess.SubprocessError) as failure:
        sys.exit('Probe verification failed (' + type(failure).__name__ + ')')

#!/usr/bin/env python3
"""Launch Live Mode floating incremental MDX widgets on a real arm64 Android device.

Runs independently of the emulator-5588 QA harnesses (no qemu / test-mode / ledger guards,
no changes to existing QA assertions). Never reads ~/.claude* or macOS Keychain credentials,
and never prints or logs API keys, tokens, or account emails.

Providers (--provider):
  auto      Prefers DeepSeek when DEEPSEEK_API_KEY (direct) or a local gateway key
            (DEEPSEEK_GATEWAY_KEY / MAGPIE_API_KEY for 127.0.0.1:<flash-port>) is ready.
            In --mode live, falls back to logged-in `codex app-server`; in --mode auto,
            falls back to replay so Codex quota is not consumed unexpectedly.
  deepseek  OpenAI-compatible SSE streaming (deepseek-flash non-thinking on api.deepseek.com,
            or deepseek/deepseek-flash on loopback --flash-port gateway).
  codex     Official `codex app-server --listen stdio://` reusing the local personal ChatGPT
            login state with an isolated dynamic `publish` tool.

Modes (--mode):
  live      Real model generation + incremental region patching on device.
  replay    Streams pre-compiled, verified multi-turn incremental MDX region sets recorded in
            float-qa/. Every slider drag stays 100% local in Hermes/Fabric and every Next tap
            hot-patches only changed regions without resetting the slider value.
  auto      Uses live when the selected provider is ready, otherwise replay.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import select
import signal
import socket
import struct
import subprocess as sp
import sys
from threading import Condition, Event, Thread
import time
from time import monotonic, sleep

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from card_cases import ACTION_FACTS, CASES, action_request  # noqa: E402
import short_lesson  # noqa: E402

HOST_PKG = 'org.haipro.liveos.floatqa'
MARK = b'\n;globalThis.__liveFloatRegister('
END = b'});\n'
MAX_SPLIT_BYTES = 256 * 1024
DEFAULT_QA_ROOT = Path.home() / 'haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/float-qa'
DEEPSEEK_HOST = 'api.deepseek.com'
DEEPSEEK_MODEL = 'deepseek-flash'
DEEPSEEK_GATEWAY_MODEL = 'deepseek/deepseek-flash'
DEFAULT_FLASH_PORT = 13445
DEEPSEEK_GATEWAY_ENV_NAMES = ('DEEPSEEK_GATEWAY_KEY', 'MAGPIE_API_KEY')
LINE_RE = re.compile(r'^[ \t]*([^\W\d_][\w-]{0,30})[ \t]*[:：][ \t]*', re.M)
OHLC = json.loads(re.search(r'\[\[.*?\]\]', short_lesson.REQUEST)[0])

CASE_SPECS = {
    'short': dict(
        label='K 线做空',
        start=100,
        caption='盈亏',
        action_views=False,
        replay_rel='short-delta/final2',
        guide_rel='float-js/short-delta.md',
        request=short_lesson.REQUEST,
        facts='',
    ),
    'coffee': dict(
        label='手冲咖啡',
        start=CASES['coffee'].start,
        caption=CASES['coffee'].result,
        action_views=True,
        replay_rel='action-scenes/coffee5',
        guide_rel='float-js/action-views.md',
        request=action_request(CASES['coffee']),
        facts=ACTION_FACTS['coffee'],
    ),
    'garden': dict(
        label='花园围栏',
        start=CASES['garden'].start,
        caption=CASES['garden'].result,
        action_views=True,
        replay_rel='action-scenes/garden3',
        guide_rel='float-js/action-views.md',
        request=action_request(CASES['garden']),
        facts=ACTION_FACTS['garden'],
    ),
    'show': dict(
        label='演出赶车',
        start=CASES['show'].start,
        caption=CASES['show'].result,
        action_views=True,
        replay_rel='action-scenes/show6',
        guide_rel='float-js/action-views.md',
        request=action_request(CASES['show']),
        facts=ACTION_FACTS['show'],
    ),
}


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


class DeviceAdb:
    def __init__(self, serial: str):
        if not re.fullmatch(r'[A-Za-z0-9._:-]+', serial):
            raise ValueError(f'Invalid ADB serial: {serial!r}')
        self.serial = serial
        self.base = ['adb', '-s', serial]

    def run(self, *args: str, data: bytes = b'', timeout: int = 15, check: bool = True) -> bytes:
        proc = sp.run([*self.base, *args], input=data, capture_output=True, timeout=timeout)
        if check and proc.returncode != 0:
            err = proc.stderr.decode('utf-8', 'replace').strip()
            out = proc.stdout.decode('utf-8', 'replace').strip()
            raise RuntimeError(f'adb {" ".join(args)} failed: {err or out or proc.returncode}')
        return proc.stdout

    def ensure_ready(self) -> None:
        state = self.run('get-state').decode().strip()
        if state != 'device':
            raise RuntimeError(f'Device {self.serial} not ready (state={state})')
        pkgs = self.run('shell', 'pm', 'list', 'packages', HOST_PKG).decode()
        if f'package:{HOST_PKG}' not in pkgs.splitlines():
            raise RuntimeError(f'{HOST_PKG} is not installed on {self.serial}. Install floatqa.apk first.')
        self.run('shell', 'cmd', 'appops', 'set', HOST_PKG, 'SYSTEM_ALERT_WINDOW', 'allow')
        power = self.run('shell', 'dumpsys', 'power').decode('utf-8', 'replace')
        if 'mWakefulness=Awake' not in power:
            self.run('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP')
            sleep(0.35)
        keyguard = self.run('shell', 'dumpsys', 'window', 'policy').decode('utf-8', 'replace')
        if 'isStatusBarKeyguard=true' in keyguard or 'mDreamingLockscreen=true' in keyguard:
            print('[warn] Device appears locked; unlock the screen so FloatService can draw.', flush=True)

    def read(self, name: str, *, raw: bool = False):
        if not re.fullmatch(r'[a-z0-9._-]+', name):
            raise ValueError(f'Bad private filename: {name}')
        text = self.run('exec-out', f'run-as {HOST_PKG} cat files/{name} 2>/dev/null || true').decode().strip()
        if raw or not text:
            return text
        return json.loads(text)

    def write(self, name: str, data: str | bytes) -> None:
        if not re.fullmatch(r'[a-z0-9._-]+', name):
            raise ValueError(f'Bad private filename: {name}')
        payload = data.encode('utf-8') if isinstance(data, str) else data
        self.run(
            'shell', '-T',
            f"run-as {HOST_PKG} sh -c 'mkdir -p files && cd files && umask 077 && cat > {name}.tmp && mv {name}.tmp {name}'",
            data=payload,
        )

    def stop_session(self) -> None:
        try:
            self.run('shell', 'run-as', HOST_PKG, 'touch', 'files/stop', check=False, timeout=5)
            for _ in range(25):
                if not self.read('armed', raw=True):
                    return
                sleep(0.08)
        except Exception:
            pass

    def launch_host(self) -> str:
        self.stop_session()
        self.write('fast-enable', '1')
        self.run('shell', 'am', 'start', '-W', '-n', f'{HOST_PKG}/.MainActivity', timeout=20)
        for _ in range(60):
            armed = self.read('armed', raw=True)
            sock_name = self.read('fast-socket', raw=True)
            if armed and re.fullmatch(r'livefloat_[0-9a-f]{32}', sock_name):
                return sock_name
            err = self.read('error', raw=True) or self.read('closed', raw=True)
            if err and not armed:
                raise RuntimeError(f'FloatService failed to arm: {err}')
            sleep(0.08)
        raise RuntimeError('Timed out waiting for FloatService fast-socket')

    def publish_shell(self, bundle: bytes) -> str:
        sha = sha256_hex(bundle)
        self.write('index.android.bundle', bundle)
        self.write('ready', sha)
        for n in range(180):
            if self.read('visible', raw=True) == sha:
                return sha
            if n % 10 == 9:
                err = self.read('error', raw=True) or self.read('closed', raw=True)
                if err:
                    raise RuntimeError(f'Initial bundle failed: {err}')
            sleep(0.03)
        raise RuntimeError('Timed out waiting for initial bundle receipt')

    def wait_buttons(self, timeout: float = 8.0) -> list[dict]:
        end = monotonic() + timeout
        while monotonic() < end:
            data = self.read('buttons.json')
            if isinstance(data, list) and data:
                return data
            sleep(0.04)
        raise RuntimeError('Timed out waiting for floating trigger pill receipt')

    def tap(self, x: float, y: float) -> None:
        ix, iy = round(x), round(y)
        self.run('shell', 'input', 'touchscreen', 'tap', str(ix), str(iy))

    def swipe(self, x1: float, y1: float, x2: float, y2: float, duration_ms: int = 450) -> None:
        self.run(
            'shell', 'input', 'touchscreen', 'swipe',
            str(round(x1)), str(round(y1)), str(round(x2)), str(round(y2)), str(duration_ms),
        )

    def screencap(self, dest: Path) -> None:
        dest.parent.mkdir(parents=True, exist_ok=True)
        png = self.run('exec-out', 'screencap', '-p', timeout=20)
        if not png.startswith(b'\x89PNG'):
            raise RuntimeError(f'Unexpected screencap output ({len(png)} bytes)')
        dest.write_bytes(png)


class DeviceLane:
    def __init__(self, adb: DeviceAdb, socket_name: str):
        self.adb = adb
        self.events: list[dict] = []
        self.cond = Condition()
        self.done = Event()
        self.closed = False
        self.failure = ''
        self.port: str | None = None
        self.conn: socket.socket | None = None
        self.reader: Thread | None = None
        try:
            port = adb.run('forward', 'tcp:0', f'localabstract:{socket_name}').decode().strip()
            if not port.isdigit():
                raise RuntimeError(f'Unexpected adb forward output: {port!r}')
            self.port = port
            self.conn = socket.create_connection(('127.0.0.1', int(port)), timeout=5)
            self.conn.settimeout(None)
            self.conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.reader = Thread(target=self._read_loop, daemon=True)
            self.reader.start()
            self.turn_signal = self.wait(lambda e: e['type'] == 'ready', timeout=4.0).get('turnSignal') is True
        except BaseException:
            self.close()
            raise

    def _fail(self, reason: str) -> None:
        with self.cond:
            if not self.failure:
                self.failure = reason
            self.done.set()
            self.cond.notify_all()

    def _read_loop(self) -> None:
        assert self.conn is not None
        try:
            with self.conn.makefile('rb') as stream:
                for line in stream:
                    if self.closed:
                        return
                    if len(line) > 262144:
                        raise ValueError('EVENT_LIMIT')
                    event = json.loads(line)
                    event['host_ns'] = time.monotonic_ns()
                    with self.cond:
                        self.events.append(event)
                        self.cond.notify_all()
                    if event['type'] == 'error':
                        self._fail(event.get('reason', 'FAST_ERROR'))
                        return
        except (OSError, ValueError, KeyError) as exc:
            if not self.closed:
                self._fail(f'{type(exc).__name__}: {exc}')
        finally:
            if not self.closed:
                self._fail(self.failure or 'LANE_DISCONNECTED')

    def alive(self) -> bool:
        return not self.closed and not self.failure

    def wait(self, predicate, start: int = 0, timeout: float = 5.0) -> dict:
        end = monotonic() + timeout
        with self.cond:
            while True:
                for i in range(start, len(self.events)):
                    if predicate(self.events[i]):
                        return self.events[i]
                start = len(self.events)
                if self.closed or self.failure:
                    raise RuntimeError(self.failure or 'LANE_CLOSED')
                remaining = end - monotonic()
                if remaining <= 0:
                    raise TimeoutError('LANE_EVENT_TIMEOUT')
                self.cond.wait(remaining)

    def model_started(self, slot: int, turn: int) -> None:
        if not self.turn_signal or not self.alive() or self.conn is None:
            return
        self.conn.sendall(struct.pack('>iii', -1, slot, turn))

    def push(self, code: bytes, revision: int, timeout: float = 8.0) -> tuple[str, dict, dict]:
        if len(code) > MAX_SPLIT_BYTES:
            raise RuntimeError(f'Split exceeds {MAX_SPLIT_BYTES} bytes ({len(code)})')
        if not self.alive() or self.conn is None:
            raise RuntimeError(self.failure or 'LANE_CLOSED')
        digest = hashlib.sha256(code).digest()
        with self.cond:
            pos = len(self.events)
        self.conn.sendall(struct.pack('>I', len(code)) + digest + code)
        event = self.wait(
            lambda e: e['type'] == 'tree'
            and e['tree'].get('revision') == revision
            and e.get('frame', {}).get('sha256') == digest.hex(),
            start=pos,
            timeout=timeout,
        )
        return digest.hex(), event['tree'], event['frame']

    def latest_tree(self) -> dict | None:
        with self.cond:
            for e in reversed(self.events):
                if e['type'] == 'tree':
                    return e
        return None

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        self.done.set()
        with self.cond:
            self.cond.notify_all()
        if self.conn is not None:
            try:
                self.conn.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            self.conn.close()
        if self.reader is not None:
            self.reader.join(timeout=2)
        if self.port is not None:
            try:
                self.adb.run('forward', '--remove', f'tcp:{self.port}', check=False, timeout=5)
            except Exception:
                pass


def parse_regions(text: str, complete: bool) -> dict[str, str]:
    text = re.sub(
        r'(?m)^([^\n]+?:[ \t]*<View\b[^\n]*?</Text>)[ \t]*\r?\n'
        r'[ \t]*[^\W\d_][\w-]{0,30}[ \t]*[:：][ \t]*(<Scrub\b[^\n]*?/>)[ \t]*'
        r'(?:\r?\n[ \t]*)?</View>[ \t]*$',
        r'\1\2</View>',
        text,
    )
    matches = list(LINE_RE.finditer(text))
    if not matches or text[:matches[0].start()].strip():
        if complete:
            raise ValueError('Each line needs a name: followed by JSX.')
        return {}
    result: dict[str, str] = {}
    for idx, match in enumerate(matches):
        last = idx == len(matches) - 1
        if last and not complete and not text.endswith('\n'):
            break
        part = text[match.end():matches[idx + 1].start() if not last else len(text)].strip()
        key = match[1]
        if not part.startswith('<') or not part.endswith('>'):
            if complete:
                raise ValueError(f'Incomplete JSX in {key}')
            break
        if key in result or key in ('constructor', 'prototype') or len(result) >= 10:
            raise ValueError('Use each distinct region name only once.')
        result[key] = part
    return result


def bind_region(source: str) -> str:
    def live_text(match):
        label = re.sub(r'(?<![A-Za-z0-9_$.])ui\.p(?![A-Za-z0-9_$.])', '{ui.p}', match[2])
        return match[1] + label + '</Text>'

    source = re.sub(r'(<Text(?:\s[^<>]*)?>)([^<>{}\n]*ui\.p[^<>{}\n]*)</Text>', live_text, source)
    source = re.sub(r'(?<=</Text>)[ \t]*\r?\n[ \t]*(?=<Next\b)', '', source)
    source = re.sub(
        r'<Next\s*>([^<>{}&\n]+)</Next>',
        lambda m: '<Next label={' + json.dumps(m[1].strip(), ensure_ascii=False) + '} />',
        source,
    )
    source = re.sub(r'(<Next\s+)question(\s*=\s*["\'])', r'\1label\2', source)
    return re.sub(
        r'(\bdata\s*=\s*\{)\s*ui\.ohlc\s*\}',
        lambda m: m[1] + json.dumps(OHLC, separators=(',', ':')) + '}',
        source,
    )


def build_patch(slot: int, turn: int, pending: bool, changes: dict[str, bytes], initial: int) -> bytes:
    members = [json.dumps(k).encode() + b':' + v for k, v in changes.items()]
    return (
        b'\n;globalThis.__liveFloatMount(' + str(slot).encode()
        + b',function(React,require,exports){exports.initial=' + str(int(initial)).encode()
        + b';exports.regions={' + b','.join(members) + b'};},'
        + (b'true' if pending else b'false') + b',' + str(turn).encode() + b',null,true);\n'
    )


@contextmanager
def open_compiler(prefix_path: Path):
    header = prefix_path.read_bytes()
    proc = sp.Popen(
        ['node', str(HERE / 'float-js/compile.mjs'), str(prefix_path), '--turns'],
        stdin=sp.PIPE,
        stdout=sp.PIPE,
        text=True,
        encoding='utf-8',
        bufsize=1,
    )
    try:
        assert proc.stdout is not None and proc.stdin is not None
        ready = proc.stdout.readline().strip()
        if ready != 'READY':
            raise RuntimeError(f'compile.mjs not ready: {ready!r}')
        cache: dict[tuple[int, str], bytes] = {}

        def compile_region(source: str, start: int) -> bytes:
            key = (start, source)
            if key in cache:
                return cache[key]
            if re.search(r'\b(?:usePage|useState|useEffect|useMemo|useRef)\b', source):
                raise ValueError('No local hook allowed inside a region; bind ui.p directly.')
            wrapped = (
                f'export function usePage(){{const [p,setP]=useState({int(start)});return {{p,setP}}}}\n\n'
                f'<View style={{{{paddingHorizontal:18}}}}>{bind_region(source)}</View>'
            )
            proc.stdin.write(json.dumps(dict(source=wrapped, stream='partial', state={}, region=True), ensure_ascii=False) + '\n')
            proc.stdin.flush()
            if not select.select([proc.stdout], [], [], 15)[0]:
                raise RuntimeError('compile.mjs timeout')
            result = json.loads(proc.stdout.readline())
            if result.get('issue'):
                raise ValueError(result['issue'])
            bundle = header + result['module'].encode('utf-8')
            if bundle.count(MARK) != 1 or not bundle.endswith(END):
                raise RuntimeError('Unexpected region module wrapper')
            body = bundle.split(MARK)[1][:-len(END)] + b'}'
            cache[key] = body
            return body

        compile_region.header = header  # type: ignore[attr-defined]
        yield compile_region
    finally:
        if proc.stdin:
            proc.stdin.close()
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except sp.TimeoutExpired:
            proc.kill()


def resolve_prefix(qa_root: Path, explicit: Path | None) -> Path:
    if explicit:
        if not explicit.is_file():
            raise FileNotFoundError(f'Prefix bundle not found: {explicit}')
        return explicit
    for rel in ('action-scenes/prefix.js', 'multi-fit/prefix.js', 'short-fit/prefix.js', 'short-delta/prefix.js', 'prefix.js'):
        candidate = qa_root / rel
        if candidate.is_file():
            return candidate
    raise FileNotFoundError(f'No prefix.js found under {qa_root}; run: node float-js/build.cjs <dir>')


def load_replay_turns(qa_root: Path, replay_rel: str) -> list[dict[str, str]]:
    run_dir = qa_root / replay_rel
    if not run_dir.is_dir():
        raise FileNotFoundError(f'Replay directory not found: {run_dir}')
    turns = []
    for turn_dir in sorted(run_dir.glob('turn-*')):
        reg_file = turn_dir / 'regions.json'
        if reg_file.is_file():
            turns.append(json.loads(reg_file.read_text(encoding='utf-8')))
    if not turns:
        raise FileNotFoundError(f'No turn-*/regions.json files found in {run_dir}')
    return turns


def probe_local_gateway(port: int, timeout: float = 0.5) -> bool:
    if not isinstance(port, int) or not 1 <= port <= 65535:
        return False
    try:
        with socket.create_connection(('127.0.0.1', port), timeout=timeout):
            return True
    except OSError:
        return False


def codex_account_status(timeout: float = 12.0) -> dict | None:
    """Query local `codex app-server` login status without returning email or credentials."""
    from threading import Timer

    try:
        proc = sp.Popen(
            ['codex', 'app-server', '--listen', 'stdio://'],
            text=True,
            stdin=sp.PIPE,
            stdout=sp.PIPE,
            stderr=sp.DEVNULL,
        )
    except OSError:
        return None
    timer = Timer(timeout, proc.kill)
    timer.start()
    try:
        assert proc.stdin is not None and proc.stdout is not None
        messages = [
            {'method': 'initialize', 'id': 1, 'params': {'clientInfo': {
                'name': 'liveos_pixel', 'title': 'LiveOS Pixel Check', 'version': '1.0'}}},
            {'method': 'initialized', 'params': {}},
            {'method': 'account/read', 'id': 2, 'params': {'refreshToken': False}},
        ]
        reply = None
        for msg in messages:
            proc.stdin.write(json.dumps(msg) + '\n')
            proc.stdin.flush()
            if 'id' not in msg:
                continue
            for line in proc.stdout:
                obj = json.loads(line)
                if obj.get('id') == msg['id']:
                    reply = obj
                    break
            else:
                return None
        acct = ((reply or {}).get('result') or {}).get('account') or {}
        ready = (
            acct.get('type') == 'chatgpt'
            and acct.get('workspaceName') in (None, '', 'Personal', '个人')
            and bool(acct.get('email'))
        )
        return dict(
            ready=ready,
            type=acct.get('type'),
            workspaceName=acct.get('workspaceName'),
            planType=acct.get('planType'),
        )
    except (OSError, ValueError):
        return None
    finally:
        timer.cancel()
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=3)
            except sp.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=3)
        if proc.stdin:
            proc.stdin.close()
        if proc.stdout:
            proc.stdout.close()


def _valid_secret(value: str | None) -> str | None:
    if not value:
        return None
    key = value.strip()
    if not key or any(c.isspace() for c in key):
        return None
    return key


def read_deepseek_config(
    from_stdin: bool,
    flash_port: int | None = None,
    flash_direct: bool = False,
    env: dict[str, str] | None = None,
    gateway_probe=probe_local_gateway,
) -> tuple[str | None, str | None, int | None, str]:
    """Resolve DeepSeek transport and credential without reading Keychain or ~/.claude*.

    Returns (transport, api_key, tunnel_port, detail) where transport is 'direct' | 'gateway' | None.
    """
    source = os.environ if env is None else env
    if from_stdin:
        if sys.stdin.isatty():
            raise ValueError('Pipe the API key on stdin when using --key-stdin')
        key = _valid_secret(sys.stdin.readline(4096))
        if not key:
            raise ValueError('Invalid API key on stdin')
        if flash_direct or flash_port is None:
            return 'direct', key, None, 'stdin -> https://api.deepseek.com'
        if not gateway_probe(flash_port):
            raise ValueError(f'Local DeepSeek gateway 127.0.0.1:{flash_port} is not reachable')
        return 'gateway', key, flash_port, f'stdin -> http://127.0.0.1:{flash_port}'

    if flash_direct:
        key = _valid_secret(source.get('DEEPSEEK_API_KEY'))
        if key:
            return 'direct', key, None, 'env:DEEPSEEK_API_KEY -> https://api.deepseek.com'
        return None, None, None, 'DEEPSEEK_API_KEY is not set'

    if flash_port is not None:
        for name in DEEPSEEK_GATEWAY_ENV_NAMES:
            key = _valid_secret(source.get(name))
            if key:
                if not gateway_probe(flash_port):
                    return None, None, flash_port, f'127.0.0.1:{flash_port} is not reachable'
                return 'gateway', key, flash_port, f'env:{name} -> http://127.0.0.1:{flash_port}'
        reachable = gateway_probe(flash_port)
        state = 'listening (requires key)' if reachable else 'not listening'
        return (
            None,
            None,
            flash_port,
            f'Gateway key ({" / ".join(DEEPSEEK_GATEWAY_ENV_NAMES)}) not set for 127.0.0.1:{flash_port} [{state}]',
        )

    direct_key = _valid_secret(source.get('DEEPSEEK_API_KEY'))
    if direct_key:
        return 'direct', direct_key, None, 'env:DEEPSEEK_API_KEY -> https://api.deepseek.com'

    for name in DEEPSEEK_GATEWAY_ENV_NAMES:
        gw_key = _valid_secret(source.get(name))
        if gw_key and gateway_probe(DEFAULT_FLASH_PORT):
            return 'gateway', gw_key, DEFAULT_FLASH_PORT, f'env:{name} -> http://127.0.0.1:{DEFAULT_FLASH_PORT}'

    gw_listening = gateway_probe(DEFAULT_FLASH_PORT)
    if gw_listening:
        return (
            None,
            None,
            DEFAULT_FLASH_PORT,
            f'DEEPSEEK_API_KEY not set; 127.0.0.1:{DEFAULT_FLASH_PORT} gateway is listening but '
            f'{" / ".join(DEEPSEEK_GATEWAY_ENV_NAMES)} is not set',
        )
    return None, None, None, 'DEEPSEEK_API_KEY not set and no local DeepSeek gateway listening on 127.0.0.1:13445'


def resolve_runtime(
    mode_arg: str,
    provider_arg: str,
    deepseek_cfg: tuple[str | None, str | None, int | None, str],
    codex_check=codex_account_status,
) -> tuple[str, str | None, str]:
    """Select (mode, provider, reason). Never silently consumes Codex quota in --mode auto."""
    ds_transport, ds_key, _ds_port, ds_detail = deepseek_cfg
    ds_ready = bool(ds_transport and ds_key)

    if mode_arg == 'replay':
        return 'replay', None, 'explicit replay mode'

    if provider_arg == 'deepseek':
        if ds_ready:
            return 'live', 'deepseek', ds_detail
        raise ValueError(f'DeepSeek provider unavailable: {ds_detail}')

    if provider_arg == 'codex':
        acct = codex_check()
        if acct and acct.get('ready'):
            plan = acct.get('planType') or 'personal'
            return 'live', 'codex', f'codex app-server (chatgpt/{plan})'
        raise ValueError('Codex app-server personal ChatGPT login is unavailable')

    # provider_arg == 'auto'
    if ds_ready:
        return 'live', 'deepseek', ds_detail
    if mode_arg == 'live':
        acct = codex_check()
        if acct and acct.get('ready'):
            plan = acct.get('planType') or 'personal'
            return 'live', 'codex', f'DeepSeek unavailable ({ds_detail}); falling back to codex app-server (chatgpt/{plan})'
        raise ValueError(f'No live provider ready. DeepSeek: {ds_detail}. Codex: personal ChatGPT login unavailable.')
    return (
        'replay',
        None,
        f'DeepSeek not ready ({ds_detail}); running replay. Pass --provider codex --mode live to use Codex app-server.',
    )


def stream_deepseek_chat(
    api_key: str,
    messages: list[dict[str, str]],
    on_line,
    max_tokens: int = 1800,
    timeout: float = 45.0,
    *,
    tunnel_port: int | None = None,
) -> str:
    model = DEEPSEEK_GATEWAY_MODEL if tunnel_port else DEEPSEEK_MODEL
    path = '/v1/chat/completions' if tunnel_port else '/chat/completions'
    body = json.dumps(
        dict(
            model=model,
            stream=True,
            thinking={'type': 'disabled'},
            temperature=0.12,
            max_tokens=max_tokens,
            messages=messages,
        ),
        ensure_ascii=False,
    ).encode('utf-8')
    conn = (
        http.client.HTTPConnection('127.0.0.1', tunnel_port, timeout=timeout)
        if tunnel_port
        else http.client.HTTPSConnection(DEEPSEEK_HOST, timeout=timeout)
    )
    full: list[str] = []
    buf = ''
    try:
        conn.request(
            'POST',
            path,
            body,
            headers={
                'Content-Type': 'application/json',
                'Authorization': f'Bearer {api_key}',
                'Accept': 'text/event-stream',
            },
        )
        res = conn.getresponse()
        if res.status != 200:
            detail = res.read(300).decode('utf-8', 'replace')
            raise RuntimeError(f'DeepSeek API HTTP {res.status}: {detail}')
        for raw_line in res:
            if not raw_line.startswith(b'data:'):
                continue
            chunk = raw_line[5:].strip()
            if not chunk or chunk == b'[DONE]':
                break
            payload = json.loads(chunk)
            reported = payload.get('model')
            if isinstance(reported, str) and reported and 'flash' not in reported.lower():
                raise RuntimeError(f'Unexpected provider response model: {reported}')
            choices = payload.get('choices') or []
            if not choices:
                continue
            delta = (choices[0].get('delta') or {}).get('content')
            if not isinstance(delta, str) or not delta:
                continue
            full.append(delta)
            buf += delta
            if '\n' in buf:
                complete_prefix = buf[:buf.rindex('\n') + 1]
                joined = ''.join(full)
                on_line(joined[:len(joined) - (len(buf) - len(complete_prefix))])
                buf = buf[len(complete_prefix):]
        return ''.join(full)
    finally:
        conn.close()


def strip_fences(text: str) -> str:
    text = text.strip()
    text = re.sub(r'^```(?:mdx|jsx|tsx)?\s*\n', '', text)
    text = re.sub(r'\n```\s*$', '', text)
    return text.strip()


def build_live_turn_prompt(
    next_turn: int,
    clicked_label: str | None,
    mounted_src: dict[str, str],
    history_labels: list[str],
    spec: dict,
) -> str:
    if next_turn == 1:
        user_msg = spec['request']
        if not spec['action_views'] and '[[ ' not in user_msg and '[[' in user_msg:
            user_msg = re.sub(r'\[\[.*?\]\]', 'ui.ohlc（已绑定）', user_msg)
        if spec['action_views']:
            user_msg += f'\n严格输出三行：input: 顶部 View 含「{spec["caption"]}」实时 Text 和 Scrub；work: 独立主视觉 View；q: 单个 Next 按钮。'
        return user_msg
    controls = [k for k, v in mounted_src.items() if '<Scrub' in v]
    payload = dict(
        click=clicked_label,
        value='ui.p',
        keep=controls,
        replace=[k for k in mounted_src if k not in controls],
        asked=history_labels[1:],
    )
    extra = spec['facts'] if spec['action_views'] else '只输出变动的区域，先回答，再给新问题。'
    return json.dumps(payload, ensure_ascii=False, separators=(',', ':')) + '\n' + extra


def compile_validated_regions(
    raw_text: str,
    next_turn: int,
    mounted_src: dict[str, str],
    start: int,
    compile_region,
    *,
    already_sent: bool = False,
) -> tuple[dict[str, str], dict[str, bytes]]:
    cleaned = strip_fences(raw_text)
    parsed = parse_regions(cleaned, complete=True)
    if not parsed:
        raise ValueError('No named regions produced.')
    controls = [k for k, v in mounted_src.items() if '<Scrub' in v]
    final_src: dict[str, str] = {}
    final_mod: dict[str, bytes] = {}
    for k, v in parsed.items():
        if next_turn > 1 and k in controls:
            continue
        if mounted_src.get(k) == v:
            continue
        final_mod[k] = compile_region(v, start)
        final_src[k] = v
    merged = {**mounted_src, **final_src}
    if not any('<Scrub' in v for v in merged.values()):
        raise ValueError('Missing Scrub region.')
    if not any('<Next' in v for v in merged.values()):
        raise ValueError('Missing Next region.')
    if not final_mod and not already_sent:
        raise ValueError('No updated regions produced.')
    return final_src, final_mod


def split_incremental_batches(src_map: dict[str, str]) -> tuple[list[str], list[str]]:
    """Keep <Next buttons locked/deferred until the final commit of a turn."""
    partials = [k for k, v in src_map.items() if '<Next' not in v]
    finals = [k for k, v in src_map.items() if '<Next' in v]
    if not finals and partials:
        finals = [partials.pop()]
    return partials, finals


def find_slider(tree_event: dict) -> dict | None:
    items = (tree_event.get('tree') or {}).get('items') or []
    return next((it for it in items if it.get('type') == 'slider' and it.get('w', 0) > 0), None)


def find_next_button(tree_event: dict) -> dict | None:
    items = (tree_event.get('tree') or {}).get('items') or []
    for it in items:
        if (
            it.get('type') == 'button'
            and not it.get('disabled')
            and it.get('label', '').strip()
            and it.get('label') not in ('关闭浮层', '收起浮层')
        ):
            return it
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description='Deploy & run interactive Live Mode MDX cards on a real Android phone.')
    parser.add_argument('--serial', default=os.environ.get('ANDROID_SERIAL'), help='ADB device serial (e.g. 46170DLAQ0006D)')
    parser.add_argument('--mode', choices=['auto', 'live', 'replay'], default='auto')
    parser.add_argument('--provider', choices=['auto', 'deepseek', 'codex'], default='auto')
    parser.add_argument('--flash-port', type=int, default=None, help=f'Loopback DeepSeek/magpie gateway port (auto probes {DEFAULT_FLASH_PORT})')
    parser.add_argument('--flash-direct', action='store_true', help='Use direct https://api.deepseek.com instead of local loopback gateway')
    parser.add_argument('--model', help='Optional model override for --provider codex')
    parser.add_argument('--tier', choices=['default', 'priority', 'ultrafast'], help='Optional service tier for --provider codex')
    parser.add_argument('--case', choices=list(CASE_SPECS), default='short')
    parser.add_argument('--qa-root', type=Path, default=DEFAULT_QA_ROOT)
    parser.add_argument('--prefix', type=Path, help='Explicit prefix.js bundle path')
    parser.add_argument('--key-stdin', action='store_true', help='Read DeepSeek / gateway API key from stdin (single line)')
    parser.add_argument('--prompt', help='Custom prompt for live mode')
    parser.add_argument('--label', help='Floating trigger pill label override')
    parser.add_argument('--start', type=int, help='Initial numeric value for custom prompt')
    parser.add_argument('--action-views', action='store_true', help='Enable actionViews fitting for custom prompt')
    parser.add_argument('--pill-x', type=float, default=0.5)
    parser.add_argument('--pill-y', type=float, default=0.19)
    parser.add_argument('--stream-gap-ms', type=int, default=110, help='Gap between partial region commits in replay mode')
    parser.add_argument('--auto-open', action='store_true', help='Automatically tap the floating pill after arming')
    parser.add_argument('--test-drag', action='store_true', help='Run one real touchscreen slider drag verification')
    parser.add_argument('--test-next', type=int, default=0, help='Tap Next N times to verify multi-turn hot-patching')
    parser.add_argument('--screenshot', type=Path, help='Save a PNG screencap after Turn 1 (and optional tests) settle')
    parser.add_argument('--hold-seconds', type=float, default=116.0, help='Max seconds to keep FastLane open (FloatService caps at 120s)')
    parser.add_argument('--exit-after-tests', action='store_true', help='Exit immediately after auto checks / screenshot')
    parser.add_argument('--dry-compile', action='store_true', help='Compile replay regions locally without touching ADB')
    args = parser.parse_args()

    spec = dict(CASE_SPECS[args.case])
    if args.label:
        spec['label'] = args.label
    if args.start is not None:
        spec['start'] = args.start
    if args.prompt:
        spec['request'] = args.prompt
        spec['action_views'] = args.action_views or spec['action_views']

    if args.flash_direct and args.flash_port is not None:
        parser.error('--flash-direct and --flash-port are mutually exclusive')

    if args.mode == 'replay':
        deepseek_cfg: tuple[str | None, str | None, int | None, str] = (None, None, None, 'replay')
    else:
        try:
            deepseek_cfg = read_deepseek_config(args.key_stdin, args.flash_port, args.flash_direct)
        except ValueError as err:
            parser.error(str(err))

    try:
        mode, provider, route_reason = resolve_runtime(args.mode, args.provider, deepseek_cfg)
    except ValueError as err:
        parser.error(str(err))

    ds_transport, api_key, tunnel_port, _ = deepseek_cfg
    print(f'[info] {route_reason}', flush=True)

    prefix_path = resolve_prefix(args.qa_root, args.prefix)
    print(
        f'[info] case={args.case} label={spec["label"]!r} mode={mode} '
        f'provider={provider or "replay"} prefix={prefix_path}',
        flush=True,
    )

    replay_turns: list[dict[str, str]] = []
    if mode == 'replay':
        replay_turns = load_replay_turns(args.qa_root, spec['replay_rel'])
        print(f'[info] loaded {len(replay_turns)} recorded turns from {args.qa_root / spec["replay_rel"]}', flush=True)

    with open_compiler(prefix_path) as compile_region:
        compiled_turns: list[dict[str, bytes]] = []
        if mode == 'replay':
            for idx, reg_map in enumerate(replay_turns, start=1):
                compiled_map = {k: compile_region(v, spec['start']) for k, v in reg_map.items()}
                compiled_turns.append(compiled_map)
                print(f'[ok] compiled replay turn {idx}: regions={list(compiled_map)}', flush=True)
            if args.dry_compile:
                return 0
        elif args.dry_compile:
            print('[ok] compiler ready (live mode dry-compile skipped model call)', flush=True)
            return 0

        if not args.serial:
            parser.error('Provide --serial <device-serial> (e.g. 46170DLAQ0006D) or set ANDROID_SERIAL')

        adb = DeviceAdb(args.serial)
        adb.ensure_ready()

        stop_flag = Event()

        def _handle_signal(_sig, _frame):
            stop_flag.set()

        signal.signal(signal.SIGINT, _handle_signal)
        signal.signal(signal.SIGTERM, _handle_signal)

        sock_name = adb.launch_host()
        print(f'[ok] FloatService armed on {args.serial} (socket={sock_name})', flush=True)
        lane = DeviceLane(adb, sock_name)
        codex_client = None
        codex_report: dict = {}
        deadline = monotonic() + args.hold_seconds
        try:
            guide_text = (HERE / spec['guide_rel']).read_text(encoding='utf-8') if mode == 'live' else ''
            if mode == 'live' and provider == 'codex':
                from codex_live_loop import LiveCodex

                codex_client = LiveCodex(
                    guide_text,
                    codex_report,
                    model=args.model,
                    tier=args.tier,
                    provider='openai',
                    regions=True,
                )
                print(
                    f'[ok] codex app-server ready: model={codex_report.get("model")} '
                    f'provider={codex_report.get("model_provider")} tier={codex_report.get("service_tier")}',
                    flush=True,
                )

            trigger = dict(
                widgets=[dict(
                    label=spec['label'],
                    x=args.pill_x,
                    y=args.pill_y,
                    bg='#171717',
                    fg='#FFFFFF',
                    shape='pill',
                )]
            )
            adb.write('trigger', json.dumps(trigger, ensure_ascii=False))
            buttons = adb.wait_buttons()
            pill = buttons[0]
            mode_flag = b'true' if spec['action_views'] else b'false'
            shell = (
                compile_region.header
                + b'\n;globalThis.__liveFloatStart('
                + json.dumps([spec['label']], ensure_ascii=False).encode('utf-8')
                + b',-1,null,false,true,' + mode_flag + b');\n'
            )
            adb.publish_shell(shell)
            lane.wait(lambda e: e['type'] == 'tree' and e['tree'].get('revision') == 0, timeout=10.0)
            print(f'[ok] empty RN shell mounted; pill at ({pill["x"]},{pill["y"]},{pill["w"]}x{pill["h"]})', flush=True)

            if args.auto_open:
                sleep(0.25)
                px = pill['x'] + pill['w'] / 2
                py = pill['y'] + pill['h'] / 2
                adb.tap(px, py)
                print(f'[ok] auto-tapped pill at ({round(px)}, {round(py)})', flush=True)

            # Wait for user tap (or auto-tap) selecting slot 0
            sel = lane.wait(lambda e: e['type'] == 'selection' and e.get('index') == 0, timeout=max(1.0, deadline - monotonic()))
            print(f'[ok] slot 0 opened (ms={sel.get("ms")})', flush=True)

            revision = 0
            turn = 0
            last_action_serial = 0
            mounted_src: dict[str, str] = {}
            history_labels: list[str] = []
            live_messages: list[dict[str, str]] = []
            if mode == 'live' and provider == 'deepseek':
                ds_guide = guide_text + '\n\n注意：不要调用 publish 工具，直接输出按行命名的 MDX 区域（每行 `区域名: <JSX>`），不要输出 markdown 代码块或额外解释。'
                live_messages = [dict(role='system', content=ds_guide)]

            def push_regions(next_turn: int, pending: bool, src_map: dict[str, str], mod_map: dict[str, bytes]) -> dict:
                nonlocal revision
                code = build_patch(0, next_turn, pending, mod_map, spec['start'])
                sha, tree_obj, frame = lane.push(code, revision + 1)
                revision += 1
                mounted_src.update(src_map)
                print(
                    f'[patch] turn={next_turn} rev={revision} pending={pending} '
                    f'regions={list(mod_map)} bytes={len(code)} sha={sha[:8]}',
                    flush=True,
                )
                return dict(tree=tree_obj, frame=frame)

            def run_replay_turn(next_turn: int) -> dict:
                idx = 0 if next_turn == 1 else 1 + ((next_turn - 2) % max(1, len(replay_turns) - 1))
                src_map = replay_turns[idx]
                mod_map = compiled_turns[idx]
                changed = {k: v for k, v in src_map.items() if mounted_src.get(k) != v}
                if not changed:
                    changed = dict(src_map)
                lane.model_started(0, next_turn)
                partials, finals = split_incremental_batches(changed)
                if next_turn == 1 and args.stream_gap_ms > 0 and partials:
                    for k in partials:
                        push_regions(next_turn, True, {k: changed[k]}, {k: mod_map[k]})
                        sleep(args.stream_gap_ms / 1000.0)
                    partials = []
                elif args.stream_gap_ms > 0 and len(partials) >= 1:
                    first_k = partials.pop(0)
                    push_regions(next_turn, True, {first_k: changed[first_k]}, {first_k: mod_map[first_k]})
                    sleep(args.stream_gap_ms / 1000.0)
                remain_keys = partials + finals
                return push_regions(
                    next_turn,
                    False,
                    {k: changed[k] for k in remain_keys},
                    {k: mod_map[k] for k in remain_keys},
                )

            def run_deepseek_turn(next_turn: int, clicked_label: str | None) -> dict:
                assert api_key is not None
                user_msg = build_live_turn_prompt(next_turn, clicked_label, mounted_src, history_labels, spec)
                live_messages.append(dict(role='user', content=user_msg))
                lane.model_started(0, next_turn)

                sent_src: dict[str, str] = {}
                last_event: dict | None = None

                def on_partial(prefix: str) -> None:
                    nonlocal last_event
                    cleaned = strip_fences(prefix)
                    try:
                        parsed = parse_regions(cleaned, complete=False)
                    except ValueError:
                        return
                    batch_src = {}
                    batch_mod = {}
                    for k, v in parsed.items():
                        if '<Next' in v or sent_src.get(k) == v or mounted_src.get(k) == v:
                            continue
                        if next_turn > 1 and k in mounted_src and '<Scrub' in mounted_src[k]:
                            continue
                        try:
                            batch_mod[k] = compile_region(v, spec['start'])
                            batch_src[k] = v
                        except ValueError:
                            continue
                    if batch_mod:
                        last_event = push_regions(next_turn, True, batch_src, batch_mod)
                        sent_src.update(batch_src)

                for attempt in range(3):
                    raw = stream_deepseek_chat(
                        api_key,
                        live_messages,
                        on_partial if attempt == 0 else (lambda _p: None),
                        tunnel_port=tunnel_port,
                    )
                    cleaned = strip_fences(raw)
                    try:
                        final_src, final_mod = compile_validated_regions(
                            cleaned,
                            next_turn,
                            mounted_src,
                            spec['start'],
                            compile_region,
                            already_sent=bool(sent_src),
                        )
                        last_event = push_regions(next_turn, False, final_src, final_mod)
                        live_messages.append(dict(role='assistant', content=cleaned))
                        return last_event
                    except ValueError as err:
                        print(f'[repair] attempt={attempt + 1} err={str(err)[:220]}', flush=True)
                        if attempt == 2:
                            lane.push(b'\n;globalThis.__liveFloatFail(0);\n', revision + 1)
                            raise
                        live_messages.append(dict(role='assistant', content=cleaned))
                        live_messages.append(dict(role='user', content=f'预检未通过，请仅输出修正后的 `区域名: <JSX>` 行：{str(err)[:420]}'))
                assert last_event is not None
                return last_event

            def run_codex_turn(next_turn: int, clicked_label: str | None) -> dict:
                assert codex_client is not None
                user_msg = build_live_turn_prompt(next_turn, clicked_label, mounted_src, history_labels, spec)
                turn_report: dict = {}
                last_event: dict | None = None
                sent_any = False

                def publish_cb(arg: dict, _stamp: int) -> dict:
                    nonlocal last_event, sent_any
                    source = arg.get('source', '') if isinstance(arg, dict) else ''
                    is_final = isinstance(arg, dict) and arg.get('final') is True
                    if not isinstance(source, str) or not source.strip():
                        return dict(ok=False, error='Missing MDX source string.', instruction='Send named regions in source.')
                    try:
                        final_src, final_mod = compile_validated_regions(
                            source,
                            next_turn,
                            mounted_src,
                            spec['start'],
                            compile_region,
                            already_sent=sent_any,
                        )
                    except ValueError as err:
                        print(f'[codex-repair] turn={next_turn} err={str(err)[:220]}', flush=True)
                        return dict(
                            ok=False,
                            error=str(err)[:360],
                            instruction='Fix only the reported error and retry publish with changed `name: <JSX>` lines.',
                        )
                    if not is_final:
                        if final_mod:
                            partials, _ = split_incremental_batches(final_src)
                            keys = partials if partials else list(final_mod)
                            last_event = push_regions(
                                next_turn,
                                True,
                                {k: final_src[k] for k in keys},
                                {k: final_mod[k] for k in keys},
                            )
                            sent_any = True
                        return dict(
                            ok=True,
                            finished=False,
                            revision=revision,
                            instruction='Draft mounted. Now call publish with final=true.',
                        )
                    partials, finals = split_incremental_batches(final_src)
                    if partials:
                        # Stream non-Next regions first so the device renders incrementally before unlocking Next.
                        for k in partials:
                            last_event = push_regions(next_turn, True, {k: final_src[k]}, {k: final_mod[k]})
                            sent_any = True
                    last_event = push_regions(
                        next_turn,
                        False,
                        {k: final_src[k] for k in finals},
                        {k: final_mod[k] for k in finals},
                    )
                    sent_any = True
                    turn_report['final_revision'] = revision
                    return dict(
                        ok=True,
                        finished=True,
                        revision=revision,
                        screen='Android draw committed',
                        instruction='Stop now and reply OK.',
                    )

                try:
                    codex_client.run(
                        user_msg,
                        publish_cb,
                        lambda: lane.model_started(0, next_turn),
                        timeout=65,
                        turn_report=turn_report,
                    )
                except Exception:
                    if last_event is None and lane.alive():
                        lane.push(b'\n;globalThis.__liveFloatFail(0);\n', revision + 1)
                    raise
                req_ns = turn_report.get('request_ns')
                fin_ns = turn_report.get('finished_ns')
                elapsed_ms = round((fin_ns - req_ns) / 1e6) if (req_ns and fin_ns) else None
                print(
                    f'[ok] codex turn {next_turn} completed (model={codex_report.get("model")} '
                    f'ms={elapsed_ms} rev={revision})',
                    flush=True,
                )
                assert last_event is not None
                return last_event

            def run_turn(next_turn: int, clicked_label: str | None = None) -> dict:
                nonlocal turn
                turn = next_turn
                if mode == 'replay':
                    return run_replay_turn(next_turn)
                if provider == 'codex':
                    return run_codex_turn(next_turn, clicked_label)
                return run_deepseek_turn(next_turn, clicked_label)

            # Turn 1
            ev1 = run_turn(1)
            print(f'[ok] turn 1 live on {args.serial}', flush=True)

            def verify_drag() -> None:
                latest = lane.latest_tree()
                assert latest is not None
                slider = find_slider(latest)
                if not slider:
                    print('[warn] no slider found for drag test', flush=True)
                    return
                fr = latest['frame']
                d = fr['density']
                pad = 11 * d
                left = fr['x'] + slider['x'] * d + pad
                width = max(10.0, slider['w'] * d - 2 * pad)
                cy = fr['y'] + (slider['y'] + slider['h'] / 2) * d
                before = (slider.get('value') or {}).get('text')
                pos = len(lane.events)
                adb.swipe(left + width * 0.5, cy, left + width * 0.25, cy, 450)
                sleep(0.35)
                updated = lane.wait(
                    lambda e: e['type'] == 'tree'
                    and (find_slider(e) or {}).get('value', {}).get('text') != before,
                    start=pos,
                    timeout=3.0,
                )
                after_slider = find_slider(updated)
                readout = next(
                    (it['label'] for it in updated['tree']['items'] if it['type'] == 'text' and spec['caption'] in it.get('label', '')),
                    '',
                )
                print(
                    f'[ok] drag verified: slider {before!r} -> {(after_slider.get("value") or {}).get("text")!r}, '
                    f'readout={readout!r}',
                    flush=True,
                )

            if args.test_drag:
                sleep(0.35)
                verify_drag()

            for step in range(args.test_next):
                sleep(0.3)
                latest = lane.latest_tree()
                assert latest is not None
                btn = find_next_button(latest)
                if not btn:
                    print('[warn] no Next button found to tap', flush=True)
                    break
                fr = latest['frame']
                d = fr['density']
                bx = fr['x'] + (btn['x'] + btn['w'] / 2) * d
                by = fr['y'] + (btn['y'] + btn['h'] / 2) * d
                print(f'[tap] Next[{step + 1}]: {btn["label"]!r} at ({round(bx)}, {round(by)})', flush=True)
                pos = len(lane.events)
                adb.tap(bx, by)
                ev = lane.wait(
                    lambda e: e['type'] == 'tree'
                    and (e['tree'].get('event') or {}).get('turn') == turn
                    and (e['tree'].get('event') or {}).get('serial', 0) > last_action_serial,
                    start=pos,
                    timeout=5.0,
                )
                act = ev['tree']['event']
                last_action_serial = act['serial']
                history_labels.append(act['label'])
                run_turn(turn + 1, act['label'])
                sleep(0.45)

            if args.screenshot:
                sleep(0.45)
                adb.screencap(args.screenshot)
                print(f'[ok] screenshot saved to {args.screenshot}', flush=True)

            if args.exit_after_tests:
                return 0

            print(f'[ready] Keep interacting on {args.serial} (drag slider / tap Next). Ctrl-C to stop.', flush=True)
            cursor = 0
            while lane.alive() and not stop_flag.is_set() and monotonic() < deadline:
                try:
                    ev = lane.wait(
                        lambda e: e['type'] == 'tree'
                        and (e['tree'].get('event') or {}).get('slot') == 0
                        and (e['tree'].get('event') or {}).get('turn') == turn
                        and (e['tree'].get('event') or {}).get('serial', 0) > last_action_serial,
                        start=cursor,
                        timeout=0.6,
                    )
                except TimeoutError:
                    cursor = len(lane.events)
                    continue
                cursor = lane.events.index(ev, cursor) + 1
                act = ev['tree']['event']
                last_action_serial = act['serial']
                history_labels.append(act['label'])
                print(f'[tap] user clicked Next: {act["label"]!r}', flush=True)
                run_turn(turn + 1, act['label'])
        finally:
            if codex_client is not None:
                try:
                    codex_client.close()
                except Exception:
                    pass
            lane.close()
            adb.stop_session()
            print('[ok] session closed cleanly (no background voice or leftover forward).', flush=True)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())

import assert from 'node:assert/strict';
import {readFileSync, readdirSync} from 'node:fs';
import {dirname, join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {
  CALC_MAX_DEPTH, CALC_MAX_LENGTH, REFERENCE_RATES, convertCurrency, convertUnit, evaluate, formatNumber, normalizeRates, pressKey,
} from './calcEngine.ts';
import {checkRelativePath, isSensitiveName, joinPath, parentPath} from './filePolicy.ts';
import {
  LOCK_THEMES, createLockCanvasBridge, createMockLockCanvasBridge, parseStatus, parseTheme, redactForLock,
} from './LockCanvasBridge.ts';
import {createMockSysAppsBridge, createSysAppsBridge, parseEntries, parseSlots} from './SysAppsBridge.ts';
import {
  elapsed, formatCountdown, formatDuration, initialCountdown, initialStopwatch, isCountdownDone, lapSplits, lapStopwatch, lockLines,
  isSwipeUp, msToNextMinute, pauseCountdown, pauseStopwatch, remaining, restoreClockState, setCountdown, startCountdown, startStopwatch, zoneTime,
} from './clockModel.ts';
import {LIVE_TOKENS, contrast, tokensFor} from './liveTokens.ts';
import {LIVE_COPY, fill} from './liveCopy.ts';
import {back, initialRoute, navigate, parseRoute} from './sysAppsRoute.ts';

const here = dirname(fileURLToPath(import.meta.url));
const read = file => readFileSync(join(here, file), 'utf8');
const sources = Object.fromEntries(readdirSync(here).filter(f => /\.(ts|tsx)$/.test(f)).map(f => [f, read(f)]));
const index = readFileSync(join(here, '..', '..', 'index.ts'), 'utf8');

// ---- Calculator ----------------------------------------------------------------------------

test('calculator: precedence, associativity, unary, implicit multiplication, percent', () => {
  const v = expr => { const r = evaluate(expr); assert.ok(r.ok, `${expr}: ${r.error}`); return r.value; };
  assert.equal(v('1+2*3'), 7);
  assert.equal(v('(1+2)*3'), 9);
  assert.equal(v('2^3^2'), 512);
  assert.equal(v('-2^2'), -4);
  assert.equal(v('--3'), 3);
  assert.equal(v('10−4÷2×3'), 4);
  assert.equal(v('7 % 3'), 1);
  assert.equal(v('50%'), 0.5);
  assert.equal(v('200*15%'), 30);
  assert.equal(v('2(3+4)'), 14);
  assert.ok(Math.abs(v('2π') - 2 * Math.PI) < 1e-12);
  assert.equal(v('sqrt(16)+√9'), 7);
  assert.equal(v('1,000 + 1_000'), 2000);
  assert.equal(v('1.5e3'), 1500);
  assert.equal(v('.5+.25'), 0.75);
  assert.equal(evaluate('0.1+0.2').display, '0.3');
  assert.equal(formatNumber(-0), '0');
  assert.equal(formatNumber(1e20), '1e+20');
});

test('calculator: errors instead of throws, and every limit holds', () => {
  const err = expr => { const r = evaluate(expr); assert.equal(r.ok, false, expr); return r.error; };
  assert.equal(err(''), 'EMPTY');
  assert.equal(err('   '), 'EMPTY');
  assert.equal(err('1/0'), 'DIV_ZERO');
  assert.equal(err('5 % 0'), 'DIV_ZERO');
  assert.equal(err('sqrt(-1)'), 'DOMAIN');
  assert.equal(err('ln(0)'), 'DOMAIN');
  assert.equal(err('(-8)^0.5'), 'DOMAIN');
  assert.equal(err('10^400'), 'OVERFLOW');
  for (const bad of ['1+', '*2', '(1+2', '1+2)', '2 3', '1..2', '1.2.3', 'sqrt 4', '()', '=1']) assert.equal(err(bad), 'SYNTAX', bad);
  assert.equal(err('1+'.repeat(CALC_MAX_LENGTH)), 'TOO_LONG');
  assert.equal(err('('.repeat(CALC_MAX_DEPTH + 1) + '1' + ')'.repeat(CALC_MAX_DEPTH + 1)), 'TOO_DEEP');
  assert.equal(err('-'.repeat(CALC_MAX_DEPTH + 5) + '1'), 'TOO_DEEP');
  assert.equal(err(null), 'EMPTY');
});

test('calculator never evaluates code: identifiers are a closed table, no eval/Function anywhere', () => {
  for (const attack of [
    'constructor', 'this', 'process.exit(1)', 'globalThis', 'alert(1)', '__proto__', 'Math.PI', 'require("fs")', '1;2', '`1`', '[1]', '{}',
    'x=1', 'e.constructor', 'toString()', 'valueOf()', 'pi.constructor("return 1")()',
  ]) {
    const r = evaluate(attack);
    assert.equal(r.ok, false, attack);
  }
  const engine = sources['calcEngine.ts'].replace(/\/\*\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');
  assert.doesNotMatch(engine, /\beval\s*\(|new\s+Function|Function\s*\(|\bimport\s*\(|\brequire\s*\(/);
  for (const [file, text] of Object.entries(sources)) {
    assert.doesNotMatch(text.replace(/\/\*\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, ''), /\beval\s*\(|new\s+Function\s*\(/, file);
  }
});

test('keypad: clear, delete, equals collapses only valid expressions, input is capped', () => {
  assert.equal(pressKey('12', '+'), '12+');
  assert.equal(pressKey('12+3', '='), '15');
  assert.equal(pressKey('12+', '='), '12+');
  assert.equal(pressKey('12', '⌫'), '1');
  assert.equal(pressKey('12', 'C'), '');
  assert.equal(pressKey('9'.repeat(100), '9').length, 64);
});

test('unit and currency conversion', () => {
  assert.equal(convertUnit(1, 'length', 'km', 'm'), 1000);
  assert.ok(Math.abs(convertUnit(1, 'length', 'mi', 'km') - 1.609344) < 1e-12);
  assert.equal(convertUnit(1, 'mass', 'kg', 'jin'), 2);
  assert.equal(convertUnit(100, 'temperature', 'C', 'F'), 212);
  assert.ok(Math.abs(convertUnit(32, 'temperature', 'F', 'C')) < 1e-12);
  assert.equal(convertUnit(0, 'temperature', 'K', 'C'), -273.15);
  assert.equal(convertUnit(-1, 'temperature', 'K', 'C'), null, 'below absolute zero');
  assert.equal(convertUnit(1, 'data', 'GB', 'MB'), 1024);
  assert.equal(convertUnit(1, 'length', 'km', 'kg'), null);
  assert.equal(convertUnit(1, 'length', '__proto__', 'm'), null);
  assert.equal(convertUnit(1, 'constructor', 'm', 'm'), null);
  assert.equal(convertUnit(NaN, 'length', 'm', 'm'), null);
  assert.equal(convertCurrency(100, 'USD', 'CNY'), 100 * REFERENCE_RATES.CNY);
  assert.ok(Math.abs(convertCurrency(REFERENCE_RATES.EUR, 'EUR', 'USD') - 1) < 1e-12);
  assert.equal(convertCurrency(1, 'USD', 'XXX'), null);
  assert.equal(convertCurrency(1, 'toString', 'USD'), null);
  const rates = normalizeRates({CNY: 7.2, usd: 3, BAD: -1, ZZZ: Infinity, KRW: 1380, USD: 99, __proto__: {x: 1}});
  assert.equal(rates.CNY, 7.2);
  assert.equal(rates.KRW, 1380);
  assert.equal(rates.USD, 1);
  assert.equal('usd' in rates || 'BAD' in rates || 'ZZZ' in rates, false);
  assert.deepEqual(normalizeRates('junk'), {...REFERENCE_RATES});
});

// ---- File policy ---------------------------------------------------------------------------

test('file paths: traversal, absolute, encoded and lookalike tricks are refused, never cleaned up', () => {
  const error = p => { const r = checkRelativePath(p); assert.equal(r.ok, false, String(p)); return r.error; };
  for (const p of ['..', '../x', 'a/../b', 'a/..', './a', 'a/./b', '...', 'a/．．/b', 'a/\u2024\u2024', ' .. ']) assert.equal(error(p), 'PATH_TRAVERSAL', p);
  for (const p of ['/etc/passwd', '/', '~/x', '~', 'C:/Windows', 'file:///data', 'content://x']) {
    if (p === '/') continue;
    assert.equal(error(p), 'PATH_TRAVERSAL', p);
  }
  for (const p of ['a\\..\\b', 'a\u0000b', 'a\nb', '%2e%2e/x', 'a%2fb', 'a//b']) assert.equal(error(p), 'PATH_INVALID', JSON.stringify(p));
  for (const p of ['.ssh', 'a/.ssh/id_rsa', '.env', '.env.local', 'keys/server.PEM', 'Credentials.json', 'app/shared_prefs', 'x/.git', 'a/b.keystore']) {
    assert.equal(error(p), 'PATH_SENSITIVE', p);
  }
  assert.equal(error('a/'.repeat(40)), 'PATH_TOO_LONG');
  assert.equal(error('x'.repeat(600)), 'PATH_TOO_LONG');
  assert.equal(error(42), 'PATH_INVALID');
  assert.deepEqual(checkRelativePath(''), {ok: true, segments: [], path: ''});
  assert.deepEqual(checkRelativePath('notes/week-50.md'), {ok: true, segments: ['notes', 'week-50.md'], path: 'notes/week-50.md'});
  assert.equal(checkRelativePath('notes/').path, 'notes');
  assert.equal(checkRelativePath('my..file.txt').ok, true, 'dots inside a name are fine');
  assert.equal(parentPath('a/b/c'), 'a/b');
  assert.equal(parentPath('a'), '');
  assert.equal(joinPath('a', '..').ok, false);
  assert.equal(joinPath('', 'b').path, 'b');
  assert.ok(isSensitiveName('ID_RSA') && !isSensitiveName('README.md'));
});

test('files bridge: bad roots and paths never reach native; hostile native answers are filtered', async () => {
  const calls = [];
  const native = {
    listDir: async (root, path) => {
      calls.push([root, path]);
      return JSON.stringify([
        {name: 'b.txt', kind: 'file', size: 10}, {name: 'A', kind: 'dir'}, {name: '../../etc', kind: 'dir'}, {name: '..', kind: 'dir'},
        {name: '.ssh', kind: 'dir'}, {name: 'server.pem', kind: 'file'}, {name: 'a\\b', kind: 'file'}, {name: 'b.txt', kind: 'file'},
        {name: 'neg', kind: 'file', size: -5}, null, {kind: 'file'},
      ]);
    },
    getSlots: async () => '[]', requestGoldenFallback: async () => '{"ok":true}', getRates: async () => null, reportReady() {},
  };
  const bridge = createSysAppsBridge(native);
  assert.deepEqual(await bridge.listDir('system', ''), {ok: false, error: 'ROOT_UNKNOWN'});
  assert.deepEqual(await bridge.listDir('workspace', '../..'), {ok: false, error: 'PATH_TRAVERSAL'});
  assert.deepEqual(await bridge.listDir('workspace', '.ssh'), {ok: false, error: 'PATH_SENSITIVE'});
  assert.equal(calls.length, 0, 'refusals never reach native');
  const listed = await bridge.listDir('workspace', 'notes/');
  assert.deepEqual(calls, [['workspace', 'notes']]);
  assert.ok(listed.ok);
  assert.deepEqual(listed.entries.map(e => e.name), ['A', 'b.txt', 'neg']);
  assert.equal(listed.entries.find(e => e.name === 'neg').size, 0);
  assert.deepEqual(await createSysAppsBridge({...native, listDir: async () => { throw new Error('x'); }}).listDir('workspace', ''), {ok: false, error: 'NATIVE_ERROR'});
  assert.deepEqual(await createSysAppsBridge({...native, listDir: async () => '{"ok":false,"error":"DENIED"}'}).listDir('workspace', ''), {ok: false, error: 'DENIED'});
  assert.deepEqual(parseEntries('nope'), []);
  assert.equal(parseEntries(Array.from({length: 900}, (_, i) => ({name: `f${i}`}))).length, 500);
});

test('files mock serves the same policy and hides secrets in its own sample tree', async () => {
  const mock = createMockSysAppsBridge();
  assert.equal(mock.native, false);
  const root = await mock.listDir('workspace', '');
  assert.ok(root.ok);
  assert.ok(!root.entries.some(e => e.name === '.env'));
  assert.deepEqual(root.entries.slice(0, 2).map(e => e.kind), ['dir', 'dir']);
  assert.ok(!(await mock.listDir('downloads', '')).entries.some(e => e.name.endsWith('.pem')));
  assert.deepEqual(await mock.listDir('workspace', 'notes/../..'), {ok: false, error: 'PATH_TRAVERSAL'});
  assert.deepEqual(await mock.listDir('workspace', 'missing'), {ok: false, error: 'NOT_FOUND'});
  assert.equal(createSysAppsBridge(undefined).native, false);
});

test('the system tools contract is read-only and the native bridge validates slot ids', async () => {
  const contract = sources['SysAppsBridge.ts'];
  const iface = contract.slice(contract.indexOf('export interface SysAppsNative'), contract.indexOf('export const LIST_MAX_ENTRIES'));
  // `openSettings` is the one allowed "open": a fixed table of Settings screens, never a path or an intent.
  const methods = iface.replace(/\bopenSettings\?\(screen: string\)/, '');
  assert.doesNotMatch(methods, /\b(write|delete|remove|rename|move|copy|open|share|exec|read(File)?)\w*\??\s*\(/i);
  const seen = [];
  const bridge = createSysAppsBridge({
    listDir: async () => '[]', getSlots: async () => JSON.stringify([{id: 'home', state: 'live', bundle: 'abc'}, {id: 'x', state: 'weird'}, {label: 'no id'}]),
    requestGoldenFallback: async (slot, reason) => { seen.push([slot, reason]); return '{"ok":true}'; },
    getRates: async () => '{"CNY":7.3}', reportReady() {},
  });
  assert.deepEqual(await bridge.getSlots(), [{id: 'home', label: 'home', state: 'live', bundle: 'abc'}, {id: 'x', label: 'x', state: 'off', bundle: null}]);
  assert.deepEqual(await bridge.requestGoldenFallback('../all', 'user'), {ok: false, error: 'SLOT_UNKNOWN'});
  assert.deepEqual(await bridge.requestGoldenFallback('all', ''), {ok: true});
  assert.deepEqual(seen, [['all', 'unspecified']]);
  assert.equal((await bridge.getRates()).CNY, 7.3);
  assert.deepEqual(parseSlots('junk'), []);
  const mock = createMockSysAppsBridge();
  await mock.requestGoldenFallback('all', 'user');
  assert.ok((await mock.getSlots()).every(s => s.state === 'native' && s.bundle === null));
  assert.deepEqual(await mock.requestGoldenFallback('nope', 'user'), {ok: false, error: 'SLOT_UNKNOWN'});
});

// ---- Lock canvas safety --------------------------------------------------------------------

test('lock red line: the contract has no unlock, credential, keyguard-dismiss, call or emergency surface', () => {
  const contract = sources['LockCanvasBridge.ts'];
  for (const name of ['export interface LockCanvasBridge', 'export interface LockCanvasNative']) {
    const start = contract.indexOf(name);
    const body = contract.slice(start, contract.indexOf('\n}\n', start));
    const methods = [...body.matchAll(/^\s+(?:readonly\s+)?(\w+)\s*[(<:]/gm)].map(m => m[1]);
    assert.ok(methods.includes('handBackToUnlock'), name);
    for (const method of methods) {
      assert.doesNotMatch(method, /pin|password|passcode|pattern|credential|biometric|fingerprint|face|dismiss|keyguard|^unlock|call|dial|emergency|telecom/i, `${name}.${method}`);
    }
  }
  const canvas = sources['LiveLockCanvasRoot.tsx'];
  const code = canvas.replace(/\/\*\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');
  // No input, no secure entry, no dialer, no system-unlock APIs in the canvas.
  assert.doesNotMatch(code, /TextInput|secureTextEntry|Linking|tel:|requestDismissKeyguard|KeyguardManager|BiometricPrompt|expo-local-authentication/);
  assert.match(code, /bridge\.handBackToUnlock\(reason\)/);
  assert.match(code, /onPress=\{\(\) => handBack\('tap'\)\}/, 'an accessible tap alternative to the swipe');
  assert.match(code, /this\.props\.bridge\.requestNativeFallback\('render-error'\)/);
  assert.match(code, /static getDerivedStateFromError\(\)/);
});

test('lock status is redacted before it can render: codes, phones, e-mails, amounts, links, lengths', () => {
  assert.equal(redactForLock('Your code is 482913'), 'Your code is •••');
  assert.equal(redactForLock('Call 138 0013 8000 now'), 'Call ••• now');
  assert.equal(redactForLock('Mail from alice@example.com'), 'Mail from •••');
  assert.equal(redactForLock('Paid ¥1,280.00 to Bob'), 'Paid ••• to Bob');
  assert.equal(redactForLock('Open https://x.io/reset?token=abc'), 'Open •••');
  assert.equal(redactForLock('Card 4111-1111-1111-1111'), 'Card •••');
  assert.equal(redactForLock('Meeting at 3pm'), 'Meeting at 3pm', 'short numbers stay');
  assert.ok(redactForLock('x'.repeat(200)).length <= 48);
  assert.equal(redactForLock(null), '');
  const status = parseStatus(JSON.stringify({
    agent: 'needs-you', headline: 'OTP 123456 for bank',
    todos: [{title: 'Pay 13800138000', due: '9:30'}, {title: 'B', due: 'tomorrow'}, {title: ''}, {title: 'C'}, {title: 'D'}, 'junk'],
  }));
  assert.equal(status.agent, 'needs-you');
  assert.equal(status.headline, 'OTP ••• for bank');
  assert.deepEqual(status.todos, [{title: 'Pay •••', due: '9:30'}, {title: 'B', due: null}, {title: 'C', due: null}]);
  assert.deepEqual(parseStatus('nope'), {agent: 'offline', headline: '', todos: []});
  assert.equal(parseStatus({agent: 'root'}).agent, 'offline');
});

test('lock themes switch through the bridge; unknown themes are refused; listeners and fallbacks never throw', async () => {
  assert.deepEqual([...LOCK_THEMES], ['swiss', 'eink', 'noir']);
  assert.equal(parseTheme('"noir"'), 'noir');
  assert.equal(parseTheme('{"theme":"eink"}'), 'eink');
  assert.equal(parseTheme('neon'), 'swiss');
  const mock = createMockLockCanvasBridge();
  const seen = [];
  const sub = mock.onThemeChanged(theme => seen.push(theme));
  assert.deepEqual(await mock.setTheme('noir'), {ok: true});
  assert.equal(await mock.getTheme(), 'noir');
  assert.deepEqual(await mock.setTheme('neon'), {ok: false, error: 'THEME_UNKNOWN'});
  sub.remove();
  await mock.setTheme('eink');
  assert.deepEqual(seen, ['noir']);
  const statuses = [];
  mock.onStatusChanged(s => statuses.push(s));
  mock.emitStatus({agent: 'working', headline: 'pin 9999 ok'});
  assert.equal(statuses[0].headline, 'pin ••• ok');
  mock.handBackToUnlock('');
  assert.equal(mock.calls.at(-1), 'handBackToUnlock:unspecified');

  const calls = [];
  const listeners = [];
  const native = {
    getTheme: async () => '"eink"', setTheme: async theme => { calls.push(['setTheme', theme]); return '{"ok":true}'; },
    getStatus: async () => '{"agent":"idle","headline":"call 10086"}',
    handBackToUnlock: r => calls.push(['handBackToUnlock', r]), requestNativeFallback: () => { throw new Error('gone'); }, reportReady: () => { throw new Error('gone'); },
    addListener: (event, listener) => { listeners.push([event, listener]); return {remove() {}}; },
  };
  const bridge = createLockCanvasBridge(native);
  assert.equal(bridge.native, true);
  assert.equal(await bridge.getTheme(), 'eink');
  assert.deepEqual(await bridge.setTheme('bogus'), {ok: false, error: 'THEME_UNKNOWN'});
  assert.equal(calls.length, 0, 'unknown theme never reaches native');
  assert.deepEqual(await bridge.setTheme('noir'), {ok: true});
  assert.equal((await bridge.getStatus()).headline, 'call •••');
  const got = [];
  bridge.onThemeChanged(t => got.push(t));
  bridge.onStatusChanged(s => got.push(s.agent));
  listeners[0][1]('"noir"'); listeners[1][1]('{"agent":"working"}');
  assert.deepEqual(got, ['noir', 'working']);
  assert.doesNotThrow(() => { bridge.requestNativeFallback('x'); bridge.reportReady(); bridge.handBackToUnlock('swipe'); });
  assert.deepEqual(calls.at(-1), ['handBackToUnlock', 'swipe']);
  const broken = createLockCanvasBridge({...native, getTheme: async () => { throw new Error('x'); }, getStatus: async () => { throw new Error('x'); }, addListener: () => { throw new Error('x'); }});
  assert.equal(await broken.getTheme(), 'swiss');
  assert.equal((await broken.getStatus()).agent, 'offline');
  assert.doesNotThrow(() => broken.onThemeChanged(() => {}).remove());
  assert.equal(createLockCanvasBridge(null).native, false);
});

test('theme tokens: complete, readable (WCAG AA for body text) and e-ink is motionless', () => {
  for (const [name, t] of Object.entries(LIVE_TOKENS)) {
    assert.equal(t.name, name);
    for (const key of ['page', 'surface', 'ink', 'secondary', 'hairline', 'accent', 'onAccent', 'danger']) assert.match(t[key], /^#[0-9A-F]{6}$/, `${name}.${key}`);
    assert.ok(contrast(t.ink, t.page) >= 7, `${name} ink/page`);
    assert.ok(contrast(t.secondary, t.page) >= 4.5, `${name} secondary/page`);
    assert.ok(contrast(t.onAccent, t.accent) >= 3, `${name} onAccent/accent`);
    assert.ok(contrast(t.ink, t.surface) >= 4.5, `${name} ink/surface`);
  }
  assert.equal(LIVE_TOKENS.eink.reduceMotion, true);
  assert.equal(tokensFor('nope').name, 'swiss');
  assert.equal(tokensFor('__proto__').name, 'swiss');
});

// ---- Clock ---------------------------------------------------------------------------------

test('stopwatch: start/pause/resume/laps against explicit time, never negative', () => {
  let s = startStopwatch(initialStopwatch(), 1000);
  assert.equal(elapsed(s, 3500), 2500);
  s = lapStopwatch(s, 2000);
  s = lapStopwatch(s, 3500);
  assert.deepEqual(s.laps, [2500, 1000]);
  assert.deepEqual(lapSplits(s.laps), [1500, 1000]);
  s = pauseStopwatch(s, 4000);
  assert.equal(elapsed(s, 99_999), 3000, 'paused stays put');
  assert.equal(lapStopwatch(s, 5000), s, 'no laps while paused');
  s = startStopwatch(s, 10_000);
  assert.equal(elapsed(s, 11_000), 4000);
  assert.equal(elapsed(s, 5_000), 3000, 'clock set back: no negative run');
  assert.equal(startStopwatch(s, 20_000), s, 'start while running is a no-op');
});

test('countdown: set/start/pause/done, running timers are not re-set, bounds hold', () => {
  let c = setCountdown(initialCountdown(), 90_400);
  assert.equal(c.durationMs, 90_000);
  c = startCountdown(c, 0);
  assert.equal(remaining(c, 30_000), 60_000);
  assert.equal(setCountdown(c, 5_000), c);
  c = pauseCountdown(c, 30_000);
  assert.equal(remaining(c, 1e9), 60_000);
  c = startCountdown(c, 100_000);
  assert.equal(isCountdownDone(c, 159_999), false);
  assert.equal(isCountdownDone(c, 160_000), true);
  assert.equal(remaining(c, 200_000), 0);
  assert.equal(setCountdown(initialCountdown(), 1e12).durationMs, 24 * 3600_000);
  assert.equal(setCountdown(initialCountdown(), -5).durationMs, 0);
  assert.equal(startCountdown(setCountdown(initialCountdown(), 0), 0).endsAt, null, 'zero timer does not start');
  assert.equal(formatCountdown(1), '00:01');
  assert.equal(formatCountdown(0), '00:00');
  assert.equal(formatDuration(3_723_450), '1:02:03.45');
  assert.equal(formatDuration(-5), '00:00.00');
});

test('clock state survives a hot swap as JSON; garbage restores to defaults', () => {
  const state = {version: 1, stopwatch: {running: true, startedAt: 5000, accumulated: 100, laps: [50, 'x', -1]}, countdown: {durationMs: 60_000, endsAt: 70_000, remainingMs: 60_000}, zones: ['Asia/Tokyo', '../../etc', 42]};
  const restored = restoreClockState(JSON.stringify(state));
  assert.equal(elapsed(restored.stopwatch, 6000), 1100);
  assert.deepEqual(restored.stopwatch.laps, [50]);
  assert.equal(restored.countdown.endsAt, 70_000);
  assert.deepEqual(restored.zones, ['Asia/Tokyo']);
  const junk = restoreClockState('{not json');
  assert.equal(junk.stopwatch.running, false);
  assert.ok(junk.zones.length > 0);
  assert.equal(restoreClockState({stopwatch: {running: true}}).stopwatch.running, false, 'running without an anchor is not running');
});

test('world clock and lock lines', () => {
  const now = Date.UTC(2026, 11, 11, 23, 30); // 23:30 UTC
  const tokyo = zoneTime(now, 'Asia/Tokyo', 0);
  assert.equal(tokyo.hhmm, '08:30');
  assert.equal(tokyo.dayOffset, 1);
  assert.equal(tokyo.city, 'Tokyo');
  const ny = zoneTime(now, 'America/New_York', 0);
  assert.equal(ny.hhmm, '18:30');
  assert.equal(ny.dayOffset, 0);
  assert.equal(zoneTime(now, 'Asia/Tokyo', 540).dayOffset, 0, 'relative to a Tokyo local zone');
  assert.equal(zoneTime(now, 'Not/AZone', 0).hhmm, '23:30', 'unknown zones fall back without throwing');
  const d = new Date(2026, 11, 11, 9, 5);
  assert.deepEqual(lockLines(d, 'en'), {time: '09:05', date: 'Fri, Dec 11'});
  assert.deepEqual(lockLines(d, 'zh'), {time: '09:05', date: '12月11日 周五'});
  assert.equal(lockLines(new Date(2026, 0, 1, 13, 0), 'en', true).time, '1:00');
  assert.equal(lockLines(new Date(2026, 0, 1, 0, 0), 'en', true).time, '12:00');
  assert.equal(msToNextMinute(60_000 * 5 + 59_990), 30);
  assert.equal(isSwipeUp(0, -80), true);
  assert.equal(isSwipeUp(0, -30), false, 'too short');
  assert.equal(isSwipeUp(0, 80), false, 'downward');
  assert.equal(isSwipeUp(90, -70), false, 'mostly sideways');
});

// ---- Routing, copy, registration -----------------------------------------------------------

test('router: aliases, history-backed Back, unknown routes open the clock', () => {
  assert.equal(parseRoute('Calculator'), 'calc');
  assert.equal(parseRoute('timer'), 'clock');
  assert.equal(parseRoute('__proto__'), 'clock');
  assert.equal(parseRoute(undefined), 'clock');
  let s = initialRoute('files');
  assert.deepEqual(back(s), {state: s, handled: false});
  s = navigate(s, 'calc');
  s = navigate(s, 'calc');
  s = navigate(s, 'settings');
  assert.deepEqual(s, {app: 'settings', history: ['files', 'calc']});
  assert.equal(navigate(s, 'bogus'), s);
  let r = back(s);
  assert.equal(r.state.app, 'calc');
  r = back(r.state);
  assert.equal(r.state.app, 'files');
  assert.equal(back(r.state).handled, false);
  for (let i = 0; i < 20; i++) s = navigate(s, i % 2 ? 'clock' : 'calc');
  assert.ok(s.history.length <= 8);
});

test('copy: en and zh have the same keys, and every key the pages use exists', () => {
  assert.deepEqual(Object.keys(LIVE_COPY.zh).sort(), Object.keys(LIVE_COPY.en).sort());
  for (const lang of ['en', 'zh']) for (const [key, value] of Object.entries(LIVE_COPY[lang])) {
    if (!key.startsWith('err_EMPTY')) assert.ok(value, `${lang}.${key}`);
  }
  for (const key of ['agent_idle', 'agent_working', 'agent_needs-you', 'agent_offline', 'tab_clock', 'tab_calc', 'tab_files', 'tab_settings',
    'theme_swiss', 'theme_eink', 'theme_noir', 'slot_live', 'slot_trial', 'slot_native', 'slot_off', 'root_workspace', 'root_documents',
    'root_downloads', 'root_pictures', 'err_SYNTAX', 'err_DIV_ZERO', 'err_DOMAIN', 'err_OVERFLOW', 'err_TOO_LONG', 'err_TOO_DEEP', 'cat_length',
    'cat_mass', 'cat_temperature', 'cat_data', 'stopwatch', 'timer', 'world', 'calculator', 'units', 'currency']) {
    assert.ok(key in LIVE_COPY.en, key);
  }
  assert.equal(fill('Lap {n} of {m}', {n: 2}), 'Lap 2 of {m}');
});

test('both roots are registered, report their first frame, and have a fallback boundary', () => {
  assert.match(index, /AppRegistry\.registerComponent\('LiveLockCanvasRoot', \(\) => LiveLockCanvasRoot\);/);
  assert.match(index, /AppRegistry\.registerComponent\('LiveSysAppsRoot', \(\) => LiveSysAppsRoot\);/);
  for (const [file, fallback] of [['LiveLockCanvasRoot.tsx', /requestNativeFallback\('render-error'\)/], ['LiveSysAppsRoot.tsx', /requestGoldenFallback\('sys-apps', 'render-error'\)/]]) {
    const text = sources[file];
    const name = file.replace('.tsx', '');
    assert.match(text, new RegExp(`export default function ${name}\\([^)]*\\) \\{\\n  useHotBundleFirstFrame\\(\\);`), file);
    assert.match(text, /static getDerivedStateFromError\(\)/, file);
    assert.match(text, fallback, file);
  }
  assert.match(sources['liveAppsNative.ts'], /requireOptionalNativeModule<LockCanvasNative>\('TakuLockCanvas'\)/);
  assert.match(sources['liveAppsNative.ts'], /requireOptionalNativeModule<SysAppsNative>\('TakuSysApps'\)/);
});

test('liveapps stays isolated: no expo-router, and no imports from livehome/, liveshell/ or hotbundle internals', () => {
  const presentations = {
    'LiveLockCanvasRoot.tsx': '../livemdx/Lock',
    'LiveSysAppsRoot.tsx': '../livemdx/SysApps',
  };
  for (const [file, destination] of Object.entries(presentations)) {
    assert.ok(sources[file].includes("from '" + destination + "'"));
    const program = read(destination + '.tsx');
    assert.doesNotMatch(program, /from ['"](?:expo-router|\.\.\/(?:livehome|liveshell|hotbundle)\/)/, file);
  }
  for (const [file, text] of Object.entries(sources)) {
    assert.doesNotMatch(text, /from 'expo-router'/, file);
    assert.doesNotMatch(text, /from '\.\.\/(livehome|liveshell|hotbundle)\//, file);
    for (const m of text.matchAll(/from '(\.\.\/[^']+)'/g)) {
      assert.ok(['../i18n', '../native/hotBundle'].includes(m[1]) || presentations[file] === m[1], `${file} imports ${m[1]}`);
    }
  }
});

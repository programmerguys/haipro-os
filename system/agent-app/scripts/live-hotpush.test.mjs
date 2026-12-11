import assert from 'node:assert/strict';
import path from 'node:path';
import test from 'node:test';

import {
  SerialQueue, debounce, isPushableChange, makeBuildId, nextRollbackIndex, parseArgs, parseHotCutLine, pickSigningKey,
  signingKeyCandidates,
} from './live-hotpush.mjs';

test('parseArgs: defaults, flags, = form and env serial', () => {
  assert.deepEqual(parseArgs(['--serial', '192.168.1.10:5555'], {}), {serial: '192.168.1.10:5555', watch: false, full: false,
    signingKey: null, work: null, timeoutMs: 20000, debounceMs: 500, help: false});
  const a = parseArgs(['--watch', '--full', '--debounce-ms=200', '--timeout-ms', '5000', '--signing-key', 'k.pem'], {ANDROID_SERIAL: 'emu'});
  assert.equal(a.serial, 'emu');
  assert.equal(a.watch, true);
  assert.equal(a.full, true);
  assert.equal(a.debounceMs, 200);
  assert.equal(a.timeoutMs, 5000);
  assert.equal(a.signingKey, 'k.pem');
});

test('parseArgs: refuses a missing serial, unknown flags and bad numbers', () => {
  assert.throws(() => parseArgs([], {}), /--serial/);
  assert.doesNotThrow(() => parseArgs(['--help'], {}));
  assert.throws(() => parseArgs(['--serial', 'x', '--nope'], {}), /unknown argument --nope/);
  assert.throws(() => parseArgs(['--serial'], {}), /--serial needs a value/);
  assert.throws(() => parseArgs(['--serial', '--watch'], {}), /--serial needs a value/);
  assert.throws(() => parseArgs(['--serial', 'x', '--debounce-ms', '-1'], {}), /debounce-ms/);
  assert.throws(() => parseArgs(['--serial', 'x', '--timeout-ms', '1.5'], {}), /timeout-ms/);
});

test('nextRollbackIndex: one above the floor and every slot, whichever is higher', () => {
  assert.equal(nextRollbackIndex(null), 1);
  assert.equal(nextRollbackIndex({rollbackFloor: 0, slots: {}}), 1);
  assert.equal(nextRollbackIndex({rollbackFloor: 15, slots: {a: {rollbackIndex: 15}}}), 16);
  // A staged-but-uncommitted slot already holds a higher index than the floor: going under it would be refused.
  assert.equal(nextRollbackIndex({rollbackFloor: 15, slots: {a: {rollbackIndex: 15}, b: {rollbackIndex: 17}}}), 18);
  // After an APK reinstall the floor resets to 0 but a slot may survive.
  assert.equal(nextRollbackIndex({rollbackFloor: 0, slots: {a: {rollbackIndex: 9}}}), 10);
  assert.equal(nextRollbackIndex({rollbackFloor: '4', slots: {a: null}}), 5);
});

test('makeBuildId: fits the publisher BUILD_ID rule', () => {
  const rule = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;
  const base = makeBuildId('dddf9d70abcdef', false, 1796972352864, 'base');
  const ov = makeBuildId('dddf9d70abcdef', true, 1796972352864, 'overlay');
  assert.match(base, /^live-dddf9d70-b/);
  assert.match(ov, /^live-dddf9d70-dirty-ov/);
  assert.match(base, rule);
  assert.match(ov, rule);
  assert.notEqual(makeBuildId('a', false, 1), makeBuildId('a', false, 2));
});

test('parseHotCutLine: reads HotCutCoordinator.logLine() for the right build only', () => {
  const line = '12-11 15:00:58.038  4949  4949 I HotBundle: hot-cut build=main-dddf9d70-base trigger=106067701 barrierMs=2 ' +
    'reloadMs=27 commitMs=480 frameMs=503 | quiesce=2 prepare=1 verify=19 state=5 issue=0 stop=- eval=168 render=78 frame=28';
  const t = parseHotCutLine(line, 'main-dddf9d70-base');
  assert.equal(t.frameMs, 503);
  assert.equal(t.commitMs, 480);
  assert.equal(t.stop, null);
  assert.equal(t.eval, 168);
  assert.equal(parseHotCutLine(line, 'main-dddf9d70'), null);
  assert.equal(parseHotCutLine('I HotBundle: hot-cut started build=main-dddf9d70-base barrier=x', 'main-dddf9d70-base'), null);
});

test('SerialQueue: never runs twice at once; a burst of triggers folds into one rerun', async () => {
  let running = 0;
  let maxRunning = 0;
  let runs = 0;
  const gates = [];
  const queue = new SerialQueue(async () => {
    running += 1;
    maxRunning = Math.max(maxRunning, running);
    runs += 1;
    await new Promise((resolve) => gates.push(resolve));
    running -= 1;
  });
  const first = queue.trigger();
  queue.trigger();
  queue.trigger();
  queue.trigger();
  assert.equal(runs, 1);
  gates.shift()();
  await new Promise((r) => setImmediate(r));
  assert.equal(runs, 2);
  gates.shift()();
  await first;
  assert.equal(runs, 2);
  assert.equal(maxRunning, 1);
  // Idle again: the next trigger starts a fresh run.
  const again = queue.trigger();
  gates.shift()();
  await again;
  assert.equal(runs, 3);
});

test('SerialQueue: a failing push does not wedge the queue', async () => {
  let runs = 0;
  const queue = new SerialQueue(async () => {
    runs += 1;
    if (runs === 1) throw new Error('boom');
  });
  const errors = [];
  const original = console.error;
  console.error = (m) => errors.push(m);
  try {
    await queue.trigger();
    await queue.trigger();
  } finally {
    console.error = original;
  }
  assert.equal(runs, 2);
  assert.match(errors[0], /boom/);
});

test('debounce: only the last call in a burst fires', () => {
  const pending = new Map();
  let id = 0;
  const timers = {setTimeout: (fn) => (pending.set(++id, fn), id), clearTimeout: (h) => pending.delete(h)};
  const calls = [];
  const fn = debounce((x) => calls.push(x), 500, timers);
  fn(1);
  fn(2);
  fn(3);
  assert.equal(pending.size, 1);
  [...pending.values()][0]();
  assert.deepEqual(calls, [3]);
});

test('isPushableChange: sources yes; tests, dotfiles and editor temps no', () => {
  assert.equal(isPushableChange('livehome/LiveHomeRoot.tsx'), true);
  assert.equal(isPushableChange('theme/tokens.ts'), true);
  assert.equal(isPushableChange('i18n/en.json'), true);
  assert.equal(isPushableChange(null), true);
  assert.equal(isPushableChange('livehome/livehome.test.mjs'), false);
  assert.equal(isPushableChange('livehome/.LiveHomeRoot.tsx.swp'), false);
  assert.equal(isPushableChange('livehome/LiveHomeRoot.tsx~'), false);
  assert.equal(isPushableChange('assets/icon.png'), false);
});

test('signing key: flag wins, then env, then the local dev keys', () => {
  assert.deepEqual(signingKeyCandidates({flag: '~/k.pem', env: {HAIPRO_HOT_SIGNING_KEY: '/e.pem'}, home: '/h'}), ['/h/k.pem']);
  assert.deepEqual(signingKeyCandidates({env: {HAIPRO_HOT_SIGNING_KEY: '/e.pem'}, home: '/h'}), ['/e.pem']);
  assert.deepEqual(signingKeyCandidates({env: {}, home: '/h', mainCheckout: '/repo'}), [
    '/h/.haipro-ota/hot-demo-signing.pem', path.join('/repo', '.tmp-verify/pr140-device/keys/demo-signing.pem'), '/h/.haipro-ota/signing.pem']);
});

test('pickSigningKey: prefers a key the phone trusts; clear errors otherwise', () => {
  const ids = {'/a.pem': 'ed25519:aaaa', '/b.pem': 'ed25519:bbbb'};
  const keyIdOf = (k) => ids[k];
  const exists = (k) => k in ids;
  assert.deepEqual(pickSigningKey(['/x.pem', '/a.pem', '/b.pem'], {exists, keyIdOf, trustedIds: new Set(['ed25519:bbbb'])}),
    {key: '/b.pem', keyId: 'ed25519:bbbb', trusted: true});
  assert.deepEqual(pickSigningKey(['/a.pem', '/b.pem'], {exists, keyIdOf, trustedIds: null}), {key: '/a.pem', keyId: 'ed25519:aaaa', trusted: null});
  assert.throws(() => pickSigningKey(['/x.pem'], {exists, keyIdOf, trustedIds: null}), /no hot-bundle signing key found[\s\S]*--signing-key/);
  assert.throws(() => pickSigningKey(['/a.pem'], {exists, keyIdOf, trustedIds: new Set(['ed25519:cccc'])}), /none of the signing keys is trusted/);
});

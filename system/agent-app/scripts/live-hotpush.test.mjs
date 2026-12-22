import assert from 'node:assert/strict';
import path from 'node:path';
import {Buffer} from 'node:buffer';
import {createHash} from 'node:crypto';
import {spawnSync} from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import test from 'node:test';

import {
  gitIdentity, Device, SerialQueue, debounce, isPushableChange, makeBuildId, nextRollbackIndex, parseArgs, parseHotCutLine, pickSigningKey,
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

test('a desktop receipt must match both the observed build and the still-running process', async () => {
  const {activeCommit} = await import('./live-hotpush.mjs');
  const good = {status:'COMMITTED', outcome:'cut', pidBefore:'10',pidAfter:'10',buildId:'b',activeBuildId:'b',firstFrameMs:80};
  assert.equal(activeCommit(good),true);
  for (const different of [{activeBuildId:'a'},{pidAfter:'11'},{outcome:'held'},{status:'TRIAL'},
    {firstFrameMs:null},{firstFrameMs:NaN},{pidAfter:null},{firstFrameMs:-1}]) {
    assert.equal(activeCommit({...good,...different}),false);
  }
});

test('only one publisher owns the work directory and exceptions release it', async t => {
  const {withWriterLock}=await import('./live-hotpush.mjs');
  const fs=await import('node:fs');
  const os=await import('node:os');
  const path=await import('node:path');
  const root=fs.mkdtempSync(path.join(os.tmpdir(),'hotpush-writer-'));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  await assert.rejects(withWriterLock(root,async()=>{
    assert.throws(()=>withWriterLock(root,()=>null),{code:'EEXIST'});
    throw new Error('abort');
  }), /abort/);
  assert.equal(await withWriterLock(root,()=>true),true);
});

test('a rollback or an unrelated committed slot is never credited to the pushed build', async () => {
  const {candidateStatus,rolledBack}=await import('./live-hotpush.mjs');
  const old={status:'COMMITTED',launch:{buildId:'older'}};
  const log='12-21 15:45:20.765 21206 21350 I HotBundle: rollback a(live-new) -> builtin: watchdog-timeout';
  assert.equal(rolledBack(log,'live-new'),true);
  assert.equal(rolledBack(log.replace('rollback','rolled back'),'live-new'),true);
  assert.equal(rolledBack(log,'live-ne'),false);
  assert.equal(candidateStatus(old,'live-new','held'),null);
  assert.equal(candidateStatus(old,'live-new','cut'),null);
  assert.equal(candidateStatus(old,'live-new','rollback'),'ROLLED_BACK');
  assert.equal(candidateStatus(old,'live-new','rejected'),'REJECTED');
  assert.equal(candidateStatus(old,'older','cut'),'COMMITTED');
});

// No adb or key access. Run the actual rename sequence on a disposable inbox,
// replacing Android's ownership and labelling tools with recording functions.
function deliveryFixture(t, serial = 'emulator-5588') {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hotpush-atomic-'));
  t.after(() => fs.rmSync(dir, {recursive: true, force: true}));
  const inbox = path.join(dir, 'app/files/hot_inbox');
  fs.mkdirSync(inbox, {recursive: true});
  fs.mkdirSync(path.join(dir, 'app/files/hot_slots'));
  fs.mkdirSync(path.join(dir, 'stage'));
  const files = ['manifest.json', 'overlay.hbc'].map(name => path.join(dir, 'stage', name));
  const envelope = Buffer.from('{"payload":"example","signature":"offline fixture"}\n');
  fs.writeFileSync(files[0], envelope);
  fs.writeFileSync(files[1], Buffer.from([1, 0, 255]));
  const device = new Device(serial);
  const calls = [];
  let input;
  device.rootShell = (cmd, opts) => {input=opts?.input;calls.push(cmd);};
  device.adb = args => calls.push(args);
  const deliver = desktopOverlay => {
    device.deliver(files, {desktopOverlay});
    if (desktopOverlay && serial === 'emulator-5588') {
      assert.equal(calls.length,1);
      assert.deepEqual(input,Buffer.concat([fs.readFileSync(files[1]),envelope]));
      return calls[0];
    }
    assert.equal(calls.length, 3);
    assert.deepEqual(calls[1].slice(0, -1), ['push', ...files]);
    return calls[2];
  };
  function run({failLabel = false, truncate = false} = {}) {
    const script = deliver(true)
      .replaceAll(/\/data\/local\/tmp\/hotpush-[0-9a-f]{24}/g, '"$d"/receive')
      .replaceAll('/data/data/org.agentos.agent', '"$d"/app');
    assert.ok(!script.includes('/data/'));
    return spawnSync('sh', ['-c', `
      d=$PWD
      sha256sum() { shasum -a 256 "$@"; }
      stat() { echo 10000; }
      chown() { echo "owner $*" >> "$d/ops"; }
      chcon() { echo "label $*" >> "$d/ops"; test "$fail" != yes; }
      mv() { echo "rename $2" >> "$d/ops"; command mv "$@"; }
      ${script}
    `], {cwd: dir, input:truncate?input.subarray(1):input, encoding: 'utf8', env: {PATH: '/bin:/usr/bin', fail: failLabel ? 'yes' : 'no'}});
  }
  return {dir, inbox, files, device, calls, envelope, deliver, run};
}

test('QA overlay publishes the exact envelope digest and renames the manifest last', t => {
  const {dir, inbox, envelope, run} = deliveryFixture(t);
  fs.writeFileSync(path.join(inbox, '.atomic'), 'old digest');
  const result = run();
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(fs.readFileSync(path.join(inbox, 'manifest.json')), envelope);
  assert.equal(fs.readFileSync(path.join(inbox, '.atomic'), 'ascii'), createHash('sha256').update(envelope).digest('hex'));
  assert.deepEqual(fs.readFileSync(path.join(inbox, 'overlay.hbc')), Buffer.from([1, 0, 255]));
  assert.deepEqual(fs.readFileSync(path.join(dir, 'ops'), 'utf8').trim().split('\n').slice(-5), [
    'owner 10000:10000 overlay.hbc.part .atomic.part manifest.json.part',
    'label 10000 overlay.hbc.part .atomic.part manifest.json.part',
    'rename overlay.hbc', 'rename .atomic', 'rename manifest.json',
  ]);
});

test('QA overlay refuses pending deliveries, dangling links and failed labelling', t => {
  for (const name of ['manifest.json', 'overlay.hbc', 'manifest.json.part', '.atomic']) {
    const {inbox, run} = deliveryFixture(t);
    const file = path.join(inbox, name);
    if (name === '.atomic') fs.symlinkSync('missing', file);
    else fs.writeFileSync(file, 'pending');
    assert.notEqual(run().status, 0);
    assert.deepEqual(fs.readdirSync(inbox), [name]);
    if (name === '.atomic') assert.equal(fs.readlinkSync(file), 'missing');
    else assert.equal(fs.readFileSync(file, 'utf8'), 'pending');
  }
  const {inbox, run} = deliveryFixture(t);
  fs.writeFileSync(path.join(inbox, '../hot_slots/auto_cut'), '');
  assert.notEqual(run({failLabel: true}).status, 0);
  assert.deepEqual(fs.readdirSync(inbox), []);
});

test('markers only apply to the isolated desktop overlay, never an ordinary push', t => {
  assert.doesNotMatch(deliveryFixture(t).deliver(false), /\.atomic/);
  assert.doesNotMatch(deliveryFixture(t, 'other-serial').deliver(true), /\.atomic/);
  const {device, files, calls} = deliveryFixture(t);
  assert.throws(() => device.deliver(files.slice(0, 1), {desktopOverlay: true}), /unexpected-desktop-delta/);
  assert.deepEqual(calls, []);
});


test('truncated desktop transmission never touches the inbox',t=>{
  const {run,inbox}=deliveryFixture(t);
  fs.writeFileSync(path.join(inbox,'last_result.json'),'prior');
  assert.notEqual(run({truncate:true}).status,0);
  assert.deepEqual(fs.readdirSync(inbox),['last_result.json']);
});

test('capture revision and source status in one Git read',()=>{
  const sha='c'.repeat(40);
  const status=`# branch.oid ${sha}\n# branch.head main\n# branch.ab +1 -0\n`;
  assert.deepEqual(gitIdentity(status),{sha,dirty:false});
  for (const line of ['1 .M changed','? untracked','2 R. rename','u UU conflict']) {
    assert.deepEqual(gitIdentity(status+line+'\n'),{sha,dirty:true});
  }
  assert.throws(()=>gitIdentity('# branch.oid (initial)\n'),/unknown-source-revision/);
});

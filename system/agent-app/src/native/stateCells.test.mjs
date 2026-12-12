// SPDX-License-Identifier: Apache-2.0
// StateCells from JS (src/native/stateCells.ts) and TakuAgent's restore contract (src/state/restoreContract.ts).
// Kept under src/native so the app's `npm test` globs pick it up.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {createStateCells, expired, specProblems, upgrade} from './stateCells.ts';
import {decodeDraft} from './hotCut.ts';
import {parsePosition} from '../chat/chatHotCutKeeper.ts';
import {CELLS, RESTORE_ORDER, createAgentStateKeeper, keys, routePath, routeStack, runRestore, streamRegressed} from '../state/restoreContract.ts';

const REPO = path.resolve(import.meta.dirname, '../../../..');
const SPEC = JSON.parse(fs.readFileSync(path.join(REPO, 'spec/live-state/cells.json'), 'utf8'));
const fixture = (type, version) => JSON.parse(fs.readFileSync(path.join(REPO, `spec/live-state/fixtures/${type}/v${version}.json`), 'utf8'));
const T0 = 1_733_800_000_000;

/**
 * The native store as JS sees it through liveOsCall: StateCells' semantics in miniature (park a newer version,
 * write the previous encoding in trial). The real one is tested by system/live-kernel/test-state.sh and Gradle.
 */
function fakeNative({now = () => T0} = {}) {
  const store = new Map();
  const calls = [];
  const state = {trial: false, broken: false, store, calls};
  const park = (key, maxVersion) => {
    const v = store.get(key);
    if (v && v.version > maxVersion) { store.set(`quarantine/${key}@${v.version}`, v); store.delete(key); }
  };
  state.liveOs = {
    available: () => true,
    call(name, args) {
      calls.push([name, args.key ?? args.prefix ?? '']);
      if (state.broken) throw new Error('boom');
      switch (name) {
        case 'state.put': {
          park(args.key, args.version);
          const down = state.trial && args.prev;
          store.set(args.key, {version: down ? args.prev.version : args.version, json: down ? args.prev.json : args.json, writtenAt: now()});
          return {ok: true, version: down ? args.prev.version : args.version, trial: !!down};
        }
        case 'state.get': {
          park(args.key, args.maxVersion);
          const v = store.get(args.key);
          if (!v) return {ok: true, found: false, reason: [...store.keys()].some(k => k.startsWith(`quarantine/${args.key}@`)) ? 'UNKNOWN_VERSION' : 'ABSENT'};
          return {ok: true, found: true, version: v.version, epoch: 1, writtenAt: v.writtenAt, json: v.json};
        }
        case 'state.remove': park(args.key, args.maxVersion); store.delete(args.key); return {ok: true};
        case 'state.keys': return {ok: true, keys: [...store.keys()].filter(k => k.startsWith(args.prefix) && !k.startsWith('quarantine/'))};
        default: return {ok: false, code: 'LIVEOS_UNKNOWN_CALL'};
      }
    },
    async callAsync(name) { return name === 'state.dump' ? {ok: true, cells: [...store.keys()]} : {ok: false, code: 'LIVEOS_UNKNOWN_CALL'}; },
  };
  return state;
}

/** The test-only `_test.counter` codec of spec/live-state/fixtures/_test.counter (same history as the Java one). */
const COUNTER = {
  type: '_test.counter', version: 3, minRead: 1, maxBytes: 512, ttlMs: 0,
  decode: p => (p && typeof p.count === 'object' && Number.isInteger(p.count.value) ? p : null),
  encode: v => v,
  migrate: {
    1: p => ({count: p.n, unit: typeof p.unit === 'string' ? p.unit : 'item'}),
    2: p => ({count: {value: p.count, unit: p.unit ?? 'item'}}),
  },
  downgrade: {
    3: p => ({count: p.count.value, unit: p.count.unit}),
    2: p => ({n: p.count, unit: p.unit}),
  },
};

test('read, write, clear and keys go through the Live-OS calls', () => {
  const native = fakeNative();
  const cells = createStateCells(native.liveOs, {now: () => T0});
  assert.deepEqual(cells.read(keys.session, CELLS.session), {outcome: 'absent', value: null});
  assert.equal(cells.write(keys.session, CELLS.session, {id: 'thr_1'}), true);
  assert.deepEqual(cells.read(keys.session, CELLS.session), {outcome: 'restored', value: {id: 'thr_1'}, version: 1, writtenAt: T0});
  assert.deepEqual(cells.keys('session/'), ['session/current']);
  assert.equal(cells.clear(keys.session, CELLS.session), true);
  assert.equal(cells.read(keys.session, CELLS.session).outcome, 'absent');
});

test('without the native store every call is inert, and a native failure is an outcome, never a throw', async () => {
  const none = createStateCells(null);
  assert.equal(none.available(), false);
  assert.equal(none.read(keys.session, CELLS.session).outcome, 'unavailable');
  assert.equal(none.write(keys.session, CELLS.session, {id: 'x'}), false);
  assert.deepEqual(none.keys(''), []);
  assert.equal((await none.dump()).ok, false);
  const native = fakeNative();
  native.broken = true;
  const cells = createStateCells(native.liveOs);
  assert.equal(cells.read(keys.session, CELLS.session).outcome, 'failed');
  assert.equal(cells.write(keys.session, CELLS.session, {id: 'x'}), false);
});

test('outcomes: expired either way past the TTL, too old, corrupt, unknown version', () => {
  let now = T0;
  const native = fakeNative({now: () => T0});
  const cells = createStateCells(native.liveOs, {now: () => now});
  cells.write(keys.panel('main'), CELLS.panel, {open: ['sidebar']});
  now = T0 + 10 * 60_000;
  assert.equal(cells.read(keys.panel('main'), CELLS.panel).outcome, 'restored', 'exactly at the TTL');
  now += 1;
  assert.equal(cells.read(keys.panel('main'), CELLS.panel).outcome, 'expired');
  now = T0 - 10 * 60_000 - 1;
  assert.equal(cells.read(keys.panel('main'), CELLS.panel).outcome, 'expired', 'the clock went back past the TTL');
  now = T0;
  native.store.set('session/current', {version: 0, json: '"bare"', writtenAt: 0});
  assert.equal(cells.read(keys.session, CELLS.session).outcome, 'too-old');
  native.store.set('session/current', {version: 1, json: '{"id":', writtenAt: T0});
  assert.equal(cells.read(keys.session, CELLS.session).outcome, 'corrupt');
  native.store.set('session/current', {version: 1, json: '{"id":""}', writtenAt: T0});
  assert.equal(cells.read(keys.session, CELLS.session).outcome, 'corrupt', 'a refused value');
  native.store.set('session/current', {version: 4, json: '{"id":"from the future"}', writtenAt: T0});
  assert.equal(cells.read(keys.session, CELLS.session).outcome, 'unknown-version');
  assert.ok(native.store.has('quarantine/session/current@4'), 'parked, not deleted');
  assert.equal(expired(T0, 0, T0 + 1e12), false, 'no TTL never expires');
});

test('a value over its bound is not written', () => {
  const native = fakeNative();
  const cells = createStateCells(native.liveOs);
  assert.equal(cells.write(keys.session, CELLS.session, {id: 'x'.repeat(600)}), false);
  assert.equal(native.calls.length, 0);
});

test('a cell with a history sends its previous-version encoding; native keeps it in trial (rule 2, rule 5)', () => {
  const native = fakeNative();
  const cells = createStateCells(native.liveOs);
  native.trial = true;
  cells.write('counter', COUNTER, {count: {value: 4, unit: 'km'}});
  assert.equal(native.store.get('counter').version, 2, 'trial-time write is v2');
  // The rolled-back generation (v2) reads it as its own.
  const OLD = {...COUNTER, version: 2, decode: p => (Number.isInteger(p?.count) ? p : null), downgrade: {2: COUNTER.downgrade[2]}};
  assert.deepEqual(cells.read('counter', OLD).value, {count: 4, unit: 'km'});
  assert.deepEqual(cells.read('counter', COUNTER).value, {count: {value: 4, unit: 'km'}}, 'and the new one migrates it back');
  native.trial = false;
  cells.write('counter', COUNTER, {count: {value: 5, unit: 'km'}});
  assert.equal(native.store.get('counter').version, 3);
});

test('_test.counter goldens: every version migrates to the latest; downgrades are lossless', () => {
  let cases = 0;
  for (const v of [1, 2, 3]) {
    for (const c of fixture('_test.counter', v).cases) {
      assert.deepEqual(COUNTER.decode(upgrade(COUNTER, c.payload, v)), c.latest, `v${v} ${c.name}`);
      if (c.down) {
        const down = COUNTER.downgrade[v](c.payload);
        assert.deepEqual(down, c.down, `v${v} ${c.name} downgrade`);
        assert.deepEqual(upgrade({...COUNTER, version: v}, down, v - 1), c.payload, `v${v} ${c.name} round trip`);
      }
      cases += 1;
    }
  }
  assert.ok(cases >= 7);
  assert.deepEqual(specProblems(COUNTER), []);
  assert.deepEqual(specProblems({...COUNTER, downgrade: {}}), ['_test.counter: v3 needs a downgrade']);
  assert.deepEqual(specProblems({...COUNTER, migrate: {1: COUNTER.migrate[1]}}), ['_test.counter: no migration v2->v3']);
});

test('the JS cells match spec/live-state/cells.json and their goldens', () => {
  const byType = new Map(SPEC.cells.map(c => [c.type, c]));
  for (const spec of Object.values(CELLS)) {
    const row = byType.get(spec.type);
    assert.ok(row, `${spec.type} in cells.json`);
    assert.equal(row.writer, 'js');
    assert.deepEqual([spec.version, spec.minRead, spec.maxBytes, spec.ttlMs], [row.version, row.minRead, row.maxBytes, row.ttlMs], spec.type);
    assert.deepEqual(specProblems(spec), []);
    for (const c of fixture(spec.type, spec.version).cases) {
      const value = spec.decode(upgrade(spec, c.payload, spec.version));
      assert.deepEqual(value === null ? null : JSON.parse(JSON.stringify(spec.encode(value))), c.latest, `${spec.type} ${c.name}`);
    }
  }
  const jsRows = SPEC.cells.filter(c => c.writer === 'js' && c.envelope).map(c => c.type).sort();
  assert.deepEqual(jsRows, Object.values(CELLS).map(s => s.type).sort(), 'every enveloped JS row has a codec');
  assert.deepEqual(SPEC.restoreOrder, [...RESTORE_ORDER]);
  const keyOf = {session: keys.session, route: keys.route, panel: keys.panel('<host>'), taskPanel: keys.taskPanel('<host>'), attachments: keys.attachments('<session>'),
    focus: keys.focus('<session>'), stream: keys.stream('<session>'), restore: keys.restore, fusionPage: keys.fusionPage};
  for (const [name, spec] of Object.entries(CELLS)) assert.equal(byType.get(spec.type).key, keyOf[name], `${spec.type} key`);
});

test('draft and scroll goldens (bare hot-cut values, version 0) decode as the existing readers do', () => {
  for (const c of fixture('draft', 0).cases) assert.deepEqual(decodeDraft(c.payload), c.latest, c.name);
  for (const c of fixture('scroll', 0).cases) {
    let value;
    try { value = parsePosition(JSON.parse(c.payload)); } catch { value = null; }
    assert.deepEqual(value, c.latest, c.name);
  }
});

function seeded(native, now = T0) {
  const cells = createStateCells(native.liveOs, {now: () => now});
  cells.write(keys.session, CELLS.session, {id: 'thr_1'});
  cells.write(keys.route, CELLS.route, {stack: [{name: 'index', params: {}}, {name: 'panel', params: {id: 'weather'}}]});
  cells.write(keys.panel('thr_1/chat'), CELLS.panel, {open: ['sidebar']});
  cells.write(keys.attachments('thr_1'), CELLS.attachments, {ids: ['att_1']});
  cells.write(keys.focus('thr_1'), CELLS.focus, {focused: true, selStart: 2, selEnd: 5, imeVisible: true});
  cells.write(keys.stream('thr_1'), CELLS.stream, {brokerEpoch: 'e1', seq: 40});
  return cells;
}

test('restore reads the cells in the contract order: session, route, panels, composer, focus, stream', () => {
  const native = fakeNative();
  seeded(native);
  native.calls.length = 0;
  let clock = 0;
  const plan = runRestore(createStateCells(native.liveOs, {now: () => T0}), {now: () => T0, perfNow: () => (clock += 0.5)});
  assert.deepEqual(native.calls.map(([name, key]) => `${name} ${key}`), [
    'state.get session/current', 'state.get nav/route', 'state.keys panel/', 'state.get panel/thr_1/chat',
    'state.get composer/thr_1/attachments', 'state.get composer/thr_1/focus', 'state.get stream/thr_1']);
  assert.equal(plan.session.value.id, 'thr_1');
  assert.equal(plan.route.value.stack[1].name, 'panel');
  assert.deepEqual(plan.panels.get('thr_1/chat').value, {open: ['sidebar']});
  assert.deepEqual(plan.focus.value, {focused: true, selStart: 2, selEnd: 5, imeVisible: true});
  assert.deepEqual(Object.keys(plan.report.stages), [...RESTORE_ORDER]);
  assert.ok(Object.values(plan.report.stages).every(s => s.outcome === 'restored'));
  assert.ok(plan.report.totalMs > 0);
});

test('one cell failing, expired or of an unknown version never blocks the cells after it', () => {
  const native = fakeNative();
  seeded(native);
  native.store.set('nav/route', {version: 9, json: '{}', writtenAt: T0});
  native.store.set('composer/thr_1/attachments', {version: 1, json: '{"ids":', writtenAt: T0});
  const plan = runRestore(createStateCells(native.liveOs, {now: () => T0 + 15 * 60_000}), {now: () => T0}, {
    panel: () => { throw new Error('a panel stage that crashes'); },
  });
  const outcomes = Object.fromEntries(Object.entries(plan.report.stages).map(([k, v]) => [k, v.outcome]));
  assert.deepEqual(outcomes, {session: 'restored', route: 'unknown-version', panel: 'failed', composer: 'corrupt', focus: 'expired', stream: 'restored'});
  assert.equal(plan.session.value.id, 'thr_1');
  assert.deepEqual(plan.stream.value, {brokerEpoch: 'e1', seq: 40});
});

test('without a restored session the per-session stages are skipped', () => {
  const native = fakeNative();
  const plan = runRestore(createStateCells(native.liveOs));
  assert.equal(plan.report.stages.composer.outcome, 'skipped');
  assert.equal(plan.report.stages.focus.outcome, 'skipped');
  assert.equal(plan.report.stages.stream.outcome, 'skipped');
});

function fakeTimers() {
  let now = T0;
  const timers = [];
  return {
    now: () => now,
    schedule: (cb, ms) => { const t = {at: now + ms, cb, done: false}; timers.push(t); return t; },
    cancel: (t) => { t.done = true; },
    advance(ms) {
      now += ms;
      for (const t of timers) if (!t.done && t.at <= now) { t.done = true; t.cb(); }
    },
  };
}

test('the keeper restores before its first write and hands each value out once', () => {
  const native = fakeNative();
  seeded(native);
  const timers = fakeTimers();
  const keeper = createAgentStateKeeper(createStateCells(native.liveOs, {now: timers.now}), timers);
  keeper.sessionSelected('thr_2'); // a write first: the restore still saw thr_1
  assert.equal(keeper.takeSession(), 'thr_1');
  assert.equal(keeper.takeSession(), null, 'once per runtime');
  assert.deepEqual(keeper.takeRoute().map(s => s.name), ['index', 'panel']);
  assert.deepEqual(keeper.takePanels('thr_1/chat'), ['sidebar']);
  assert.equal(keeper.takePanels('thr_1/chat'), null);
  assert.deepEqual(keeper.takeFocus('thr_2'), null, 'focus belongs to the restored session');
  assert.deepEqual(keeper.takeFocus('thr_1'), {focused: true, selStart: 2, selEnd: 5, imeVisible: true});
  assert.deepEqual(keeper.takeStream('thr_1'), {brokerEpoch: 'e1', seq: 40});
  assert.deepEqual(keeper.takeAttachments('thr_1'), ['att_1']);
  assert.ok(native.store.has('liveos/restore'), 'the restore report is written for the chaos script');
  assert.equal(JSON.parse(native.store.get('session/current').json).id, 'thr_2');
});

test('focus writes are throttled to 100 ms with a trailing write; flush lands what is pending', () => {
  const native = fakeNative();
  const timers = fakeTimers();
  const keeper = createAgentStateKeeper(createStateCells(native.liveOs, {now: timers.now}), timers);
  const focusPuts = () => native.calls.filter(([n, k]) => n === 'state.put' && k === 'composer/s/focus').length;
  keeper.focusChanged('s', {focused: true, selStart: 1, selEnd: 1, imeVisible: true});
  assert.equal(focusPuts(), 1, 'the first change writes at once');
  for (let i = 2; i <= 9; i += 1) { timers.advance(10); keeper.focusChanged('s', {focused: true, selStart: i, selEnd: i, imeVisible: true}); }
  assert.equal(focusPuts(), 1, 'changes inside the window wait');
  timers.advance(30);
  assert.equal(focusPuts(), 2, 'the trailing write lands');
  assert.equal(JSON.parse(native.store.get('composer/s/focus').json).selStart, 9, 'with the last value');
  keeper.focusChanged('s', {focused: false, selStart: 9, selEnd: 9, imeVisible: false});
  keeper.flush();
  assert.equal(JSON.parse(native.store.get('composer/s/focus').json).focused, false, 'flush writes the pending blur');
  timers.advance(1000);
  assert.equal(focusPuts(), 3, 'no duplicate write after a flush');
  keeper.streamApplied('s', 'e1', 1);
  keeper.streamApplied('s', 'e1', 2);
  timers.advance(500);
  assert.equal(JSON.parse(native.store.get('stream/s').json).seq, 2);
  keeper.streamApplied('s', '', 3);
  keeper.streamApplied('s', 'e1', -1);
  timers.advance(1000);
  assert.equal(JSON.parse(native.store.get('stream/s').json).seq, 2, 'malformed cursors are ignored');
});

test('panels and attachments: an empty list clears the cell; an unchanged value is not rewritten', () => {
  const native = fakeNative();
  const keeper = createAgentStateKeeper(createStateCells(native.liveOs));
  keeper.panelsChanged('h', ['sidebar']);
  keeper.panelsChanged('h', ['sidebar']);
  assert.equal(native.calls.filter(([n]) => n === 'state.put').length, 2, 'the restore report and one panel write');
  keeper.panelsChanged('h', []);
  assert.equal(native.store.has('panel/h'), false);
  keeper.attachmentsChanged('s', ['a', 'b']);
  assert.deepEqual(JSON.parse(native.store.get('composer/s/attachments').json), {ids: ['a', 'b']});
  keeper.attachmentsChanged('s', []);
  assert.equal(native.store.has('composer/s/attachments'), false);
  assert.equal(keeper.panelsChanged('', ['x']), false);
});

test('kill -9 equivalence: after any sequence of writes, every cell restores to its last successful write', () => {
  let seed = 7;
  const random = () => (seed = (seed * 1103515245 + 12345) % 2 ** 31) / 2 ** 31;
  const pick = (list) => list[Math.floor(random() * list.length)];
  for (let round = 0; round < 200; round += 1) {
    const native = fakeNative();
    const timers = fakeTimers();
    const keeper = createAgentStateKeeper(createStateCells(native.liveOs, {now: timers.now}), timers);
    const expected = new Map();
    const steps = 1 + Math.floor(random() * 40);
    for (let i = 0; i < steps; i += 1) {
      const session = pick(['s1', 's2']);
      switch (pick(['session', 'route', 'panel', 'focus', 'stream', 'attachments', 'tick'])) {
        case 'session': keeper.sessionSelected(session); expected.set('session', session); break;
        case 'route': {
          const stack = [{name: 'index', params: {}}, ...(random() < 0.5 ? [{name: pick(['panel', 'connect']), params: {id: String(i)}}] : [])];
          keeper.routeChanged(stack); expected.set('route', JSON.stringify(stack)); break;
        }
        case 'panel': {
          const open = random() < 0.5 ? ['sidebar'] : []; keeper.panelsChanged('h', open); expected.set('panel', open.length ? open : null); break;
        }
        case 'focus': {
          const f = {focused: random() < 0.5, selStart: i, selEnd: i + 1, imeVisible: false};
          keeper.focusChanged(session, f); expected.set(`focus/${session}`, f); break;
        }
        case 'stream': keeper.streamApplied(session, 'e', i); expected.set(`stream/${session}`, i); break;
        case 'attachments': keeper.attachmentsChanged(session, [`a${i}`]); expected.set(`att/${session}`, [`a${i}`]); break;
        default: timers.advance(Math.floor(random() * 300));
      }
    }
    // "Last successful write": throttled values still pending at the kill were never written. Flush half the time
    // (the app went to the background first) and compare against what is in the store either way.
    if (random() < 0.5) keeper.flush(); else for (const k of [...expected.keys()]) if (k.startsWith('focus/') || k.startsWith('stream/')) expected.delete(k);
    const after = createStateCells(native.liveOs, {now: timers.now});
    if (expected.has('session')) assert.equal(after.read(keys.session, CELLS.session).value.id, expected.get('session'), `round ${round} session`);
    if (expected.has('route')) assert.equal(JSON.stringify(after.read(keys.route, CELLS.route).value.stack), expected.get('route'), `round ${round} route`);
    if (expected.has('panel')) assert.deepEqual(after.read(keys.panel('h'), CELLS.panel).value?.open ?? null, expected.get('panel'), `round ${round} panel`);
    for (const s of ['s1', 's2']) {
      if (expected.has(`focus/${s}`)) assert.deepEqual(after.read(keys.focus(s), CELLS.focus).value, expected.get(`focus/${s}`), `round ${round} focus`);
      if (expected.has(`stream/${s}`)) assert.equal(after.read(keys.stream(s), CELLS.stream).value.seq, expected.get(`stream/${s}`), `round ${round} stream`);
      if (expected.has(`att/${s}`)) assert.deepEqual(after.read(keys.attachments(s), CELLS.attachments).value.ids, expected.get(`att/${s}`), `round ${round} attachments`);
    }
  }
});

test('helpers: stream regression, the navigation stack, route paths', () => {
  assert.equal(streamRegressed({brokerEpoch: 'e', seq: 10}, 'e', 9), true);
  assert.equal(streamRegressed({brokerEpoch: 'e', seq: 10}, 'e', 10), false);
  assert.equal(streamRegressed({brokerEpoch: 'e', seq: 10}, 'f', 1), false, 'a new broker epoch starts over');
  assert.equal(streamRegressed(null, 'e', 1), false);
  const state = {routes: [{name: '__root', state: {routes: [{name: 'index', params: {sidebar: '1'}}, {name: 'panel', params: {id: 'w', n: 3}}]}}]};
  assert.deepEqual(routeStack(state), [{name: 'index', params: {sidebar: '1'}}, {name: 'panel', params: {id: 'w'}}]);
  assert.deepEqual(routeStack({routes: [{name: 'index'}]}), [{name: 'index', params: {}}]);
  assert.deepEqual(routeStack(undefined), []);
  assert.equal(routePath('index'), '/');
  assert.equal(routePath('panel'), '/panel');
  assert.equal(routePath('settings/index'), '/settings');
});

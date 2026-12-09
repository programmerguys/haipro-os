import assert from 'node:assert/strict';
import test from 'node:test';
import {createHmrProbe} from './hmrProbe.ts';

function harness({prefix = ''} = {}) {
  let clock = 0;
  const frames = [];
  const defined = [];
  const refreshes = [];
  const lines = [];
  const g = {
    [`${prefix}__d`]: (...args) => { defined.push(args); },
    [`${prefix}__ReactRefresh`]: {performReactRefresh: () => { refreshes.push(clock); clock += 4; }},
  };
  if (prefix) g.__METRO_GLOBAL_PREFIX__ = prefix;
  const env = {
    global: g,
    now: () => clock,
    requestAnimationFrame: callback => frames.push(callback),
    log: line => lines.push(line),
  };
  return {
    g, env, frames, defined, refreshes, lines,
    advance: ms => { clock += ms; },
    flushFrame: ms => { clock += ms; frames.splice(0).forEach(callback => callback()); },
    hotModule: id => g[`${prefix}__d`](() => {}, id, [], `src/m${id}.tsx`, {[id]: []}),
    initialModule: id => g[`${prefix}__d`](() => {}, id, [], `src/m${id}.tsx`),
    refresh: () => g[`${prefix}__ReactRefresh`].performReactRefresh(),
  };
}

test('one HMR update yields one sample: received -> commit -> next frame', () => {
  const h = harness();
  const probe = createHmrProbe(h.env);
  h.hotModule(1);
  h.advance(2);
  h.hotModule(2);
  h.advance(30); // metro-runtime's fixed wait before performReactRefresh
  h.refresh(); // takes 4 ms
  assert.equal(probe.samples.length, 0, 'sample waits for the frame');
  h.flushFrame(9);
  assert.deepEqual(probe.samples, [{seq: 1, modules: 2, commitMs: 36, frameMs: 45, refreshMs: 4}]);
  assert.match(h.lines[0], /^\[haipro-hmr-probe\] seq=1 modules=2 commitMs=36 frameMs=45 refreshMs=4$/);
  // The wrapped functions still forward to Metro and React.
  assert.equal(h.defined.length, 2);
  assert.equal(h.refreshes.length, 1);
});

test('initial-bundle defines (no inverse dependencies) do not start a measurement', () => {
  const h = harness();
  const probe = createHmrProbe(h.env);
  h.initialModule(1);
  h.advance(100);
  h.hotModule(2);
  h.advance(10);
  h.refresh();
  h.flushFrame(1);
  assert.equal(probe.samples[0].commitMs, 14);
  assert.equal(probe.samples[0].modules, 1);
});

test('consecutive updates are measured independently and summarised', () => {
  const h = harness();
  const probe = createHmrProbe(h.env);
  for (const wait of [10, 20, 30, 40]) {
    h.hotModule(1);
    h.advance(wait);
    h.refresh();
    h.flushFrame(5);
  }
  assert.deepEqual(probe.samples.map(s => s.commitMs), [14, 24, 34, 44]);
  assert.deepEqual(probe.summary(), {n: 4, commit: {p50: 24, p95: 44}, frame: {p50: 29, p95: 49}});
});

test('Metro global prefixes are honoured', () => {
  const h = harness({prefix: 'haipro'});
  const probe = createHmrProbe(h.env);
  h.hotModule(1);
  h.refresh();
  h.flushFrame(1);
  assert.equal(probe.samples.length, 1);
});

test('without Fast Refresh (production, web, tests) the probe is a no-op', () => {
  assert.equal(createHmrProbe({global: {}, now: () => 0, requestAnimationFrame: () => {}}), null);
  assert.equal(createHmrProbe({global: {__d: () => {}}, now: () => 0, requestAnimationFrame: () => {}}), null);
});

test('installing twice keeps one wrapper; uninstall restores Metro and React', () => {
  const h = harness();
  const originalDefine = h.g.__d;
  const originalRefresh = h.g.__ReactRefresh.performReactRefresh;
  const probe = createHmrProbe(h.env);
  assert.equal(createHmrProbe(h.env), probe);
  probe.uninstall();
  assert.equal(h.g.__d, originalDefine);
  assert.equal(h.g.__ReactRefresh.performReactRefresh, originalRefresh);
  assert.equal(h.g.__HAIPRO_HMR_PROBE__, undefined);
});

test('a throwing refresh resets the measurement, rethrows and records no sample', () => {
  const h = harness();
  let fail = true;
  h.g.__ReactRefresh.performReactRefresh = () => { if (fail) throw new Error('render failed'); h.advance(4); };
  const probe = createHmrProbe(h.env);
  h.hotModule(1);
  h.advance(500);
  assert.throws(() => h.refresh(), /render failed/);
  h.flushFrame(1);
  assert.deepEqual(probe.samples, [], 'a failed refresh is not a (fast) success');
  assert.equal(h.frames.length, 0, 'no frame callback requested for it');
  // The next update is measured from its own arrival, not from the failed one.
  fail = false;
  h.hotModule(2);
  h.advance(5);
  h.refresh();
  h.flushFrame(1);
  assert.equal(probe.samples.length, 1);
  assert.equal(probe.samples[0].commitMs, 9);
  assert.equal(probe.samples[0].seq, 1);
});

test('a batch that never refreshed (full-reload fallback) does not leak into the next sample', () => {
  const h = harness();
  const probe = createHmrProbe(h.env);
  // Editing a never-initialised / new / throwing module: Metro defines it, then reloads instead of refreshing.
  h.hotModule(1);
  h.hotModule(2);
  h.advance(60_000);
  h.hotModule(3);
  h.advance(10);
  h.refresh();
  h.flushFrame(2);
  assert.deepEqual(probe.samples, [{seq: 1, modules: 1, commitMs: 14, frameMs: 16, refreshMs: 4}]);
});

test('modules of one batch within the window are still measured from the first one', () => {
  const h = harness();
  const probe = createHmrProbe({...h.env, staleBatchMs: 100});
  h.hotModule(1);
  h.advance(90);
  h.hotModule(2);
  h.advance(90);
  h.hotModule(3);
  h.advance(30);
  h.refresh();
  h.flushFrame(1);
  assert.equal(probe.samples[0].modules, 3);
  assert.equal(probe.samples[0].commitMs, 214);
  // Just past the window: the stale batch is dropped.
  h.hotModule(4);
  h.advance(101);
  h.hotModule(5);
  h.refresh();
  h.flushFrame(1);
  assert.equal(probe.samples[1].modules, 1);
  assert.equal(probe.samples[1].commitMs, 4);
});

test('frame callbacks pending at uninstall record nothing', () => {
  const h = harness();
  const probe = createHmrProbe(h.env);
  h.hotModule(1);
  h.refresh();
  assert.equal(h.frames.length, 1);
  probe.uninstall();
  h.flushFrame(1);
  assert.deepEqual(probe.samples, []);
  assert.deepEqual(h.lines, []);
});

test('the sample ring buffer is bounded', () => {
  const h = harness();
  const probe = createHmrProbe({...h.env, capacity: 3});
  for (let i = 0; i < 5; i++) {
    h.hotModule(i);
    h.refresh();
    h.flushFrame(1);
  }
  assert.deepEqual(probe.samples.map(s => s.seq), [3, 4, 5]);
});

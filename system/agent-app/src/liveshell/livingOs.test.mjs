import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {LIVE_DATA_SCHEMA, MAX_VALUE_CHARS, createLiveDataStore, decodeLiveSnapshot, refuseWrite} from './liveDataStore.ts';
import {contrast, isDark, island, safeArea, space, surface, text, themeFor} from './designTokens.ts';
import {AUTO_COLLAPSE_MS, decodeIslandContent, nextMode, regionsFor} from './islandModel.ts';
import {createHomeBridge, createMockHomeBridge} from '../livehome/homeBridgeContract.ts';

const doc = topics => ({schema: LIVE_DATA_SCHEMA, topics});

// ---- ① live data bus ------------------------------------------------------------------------------------------

test('a bus document keeps valid unexpired topics and drops everything else', () => {
  const now = 10_000;
  const out = decodeLiveSnapshot(JSON.stringify(doc({
    'trip.flight': {value: {gate: '112'}, at: 9000, ttlMs: 0, source: 'broker'},
    expired: {value: 1, at: 1000, ttlMs: 500},
    'Bad Topic': {value: 1},
    empty: {value: null},
  })), now);
  assert.deepEqual(Object.keys(out), ['trip.flight']);
  assert.deepEqual(decodeLiveSnapshot('{nope'), {});
  assert.deepEqual(decodeLiveSnapshot({schema: 'other/1', topics: {}}), {});
});

test('writes are refused for bad topics and oversized values, before reaching native', () => {
  assert.equal(refuseWrite('Has Space', 1), 'BAD_TOPIC');
  assert.equal(refuseWrite('ok', 'x'.repeat(MAX_VALUE_CHARS)), 'VALUE_TOO_LARGE');
  assert.equal(refuseWrite('ok', {gate: '112'}), null);
  assert.equal(refuseWrite('ok', null), null);
});

test('without native the store works in memory: set, get, subscribe, clear, expire', () => {
  let now = 1000;
  const store = createLiveDataStore(null, () => now);
  assert.equal(store.native(), false);
  const heard = [];
  const off = store.subscribe('focus', () => heard.push(store.get('focus')));
  const all = [];
  store.subscribe('*', () => all.push(Object.keys(store.snapshot())));
  assert.deepEqual(store.set('focus', {on: true}), {ok: true, code: null});
  assert.deepEqual(store.get('focus'), {on: true});
  store.set('other', 1);
  assert.equal(heard.length, 1, 'a topic listener hears only its topic');
  assert.equal(all.length, 2, '`*` hears every change');
  store.set('focus', null);
  assert.equal(store.get('focus'), undefined);
  off();
  store.set('countdown', {target: 5}, {ttlMs: 100});
  now += 101;
  assert.equal(store.get('countdown'), undefined, 'an expired topic reads as absent');
  assert.equal(store.set('Bad Topic', 1).code, 'BAD_TOPIC');
});

test('native snapshots and events drive the store; writes go to native as JSON', () => {
  const calls = [];
  let emit = null;
  const native = {
    snapshot: () => JSON.stringify(doc({weather: {value: '23°', at: 1}})),
    set: (topic, json, ttl) => { calls.push([topic, json, ttl]); return {ok: true, code: null}; },
    addListener: (event, fn) => { emit = fn; return {remove() { emit = null; }}; },
  };
  const store = createLiveDataStore(native, () => 2);
  assert.equal(store.get('weather'), '23°');
  let changes = 0;
  store.subscribe('weather', () => changes++);
  emit({json: JSON.stringify(doc({weather: {value: '25°', at: 2}}))});
  assert.equal(store.get('weather'), '25°');
  emit({json: JSON.stringify(doc({weather: {value: '25°', at: 2}}))});
  assert.equal(changes, 1, 'an unchanged snapshot notifies nobody');
  store.set('trip.flight', {gate: '9'}, {ttlMs: 60_000});
  assert.deepEqual(calls, [['trip.flight', '{"gate":"9"}', 60_000]]);
  const refusing = createLiveDataStore({...native, set: () => ({ok: false, code: 'TOO_MANY_TOPICS'})});
  assert.deepEqual(refusing.set('x', 1), {ok: false, code: 'TOO_MANY_TOPICS'});
  store.dispose();
  assert.equal(emit, null);
});

test('a throwing native module never breaks the store', () => {
  const store = createLiveDataStore({snapshot() { throw new Error('x'); }, set() { throw new Error('y'); }, addListener() { throw new Error('z'); }});
  assert.deepEqual(store.snapshot(), {});
  assert.equal(store.set('a', 1).code, 'SET_FAILED');
});

// ---- ② design tokens + status bar style -------------------------------------------------------------------------

test('every surface picks the status bar icons that stay readable on it', () => {
  assert.equal(themeFor('black').statusBar, 'light');
  assert.equal(themeFor('glass').statusBar, 'light');
  assert.equal(themeFor('warm').statusBar, 'dark');
  assert.equal(themeFor('#FFFFFF').statusBar, 'dark');
  assert.equal(themeFor('#101014').statusBar, 'light');
  assert.equal(isDark('rgba(255,255,255,0.1)'), true, 'translucent colours are judged over black');
});

test('the text tokens meet WCAG contrast on their surfaces', () => {
  assert.ok(contrast(text.onDark.primary, surface.black) >= 15);
  assert.ok(contrast('#B8B8B8', surface.black) >= 7, 'secondary on black (white at 72 % over black)');
  assert.ok(contrast('#1F1F1F', surface.warm) >= 7, 'primary on warm white');
});

test('the grid, the safe area and the island geometry are fixed numbers', () => {
  assert.equal(space(1), 8);
  assert.equal(space(2.5), 20);
  assert.ok(safeArea.top >= 24 && safeArea.side === 16);
  const launcher = readFileSync(new URL('../../modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/liveshell/island/LiveIslandLauncher.kt', import.meta.url), 'utf8');
  assert.match(launcher, new RegExp(`const val BAND_DP = ${island.band}\\b`), 'the band height matches the native window');
});

test('HomeBridge.setStatusBarStyle accepts only light/dark and degrades on old APKs', async () => {
  const mock = createMockHomeBridge();
  assert.deepEqual(await mock.setStatusBarStyle('light'), {ok: true});
  assert.deepEqual(await mock.setStatusBarStyle('auto'), {ok: false, error: 'STYLE_UNKNOWN'});
  assert.ok(mock.calls.includes('setStatusBarStyle:light'));
  const old = createHomeBridge({});
  assert.deepEqual(await old.setStatusBarStyle('dark'), {ok: false, error: 'UNSUPPORTED'});
  const seen = [];
  const current = createHomeBridge({setStatusBarStyle: style => { seen.push(style); return JSON.stringify({ok: true}); }});
  assert.equal((await current.setStatusBarStyle('light')).ok, true);
  assert.deepEqual(seen, ['light']);
});

// ---- ③ live island ---------------------------------------------------------------------------------------------

const flight = {title: 'NH968 · Gate 112', value: '42m', tone: 'live', progress: 1.4,
  rows: [{label: 'Boarding', value: '13:20'}, {label: 'Seat', value: '32A'}, {label: ''}, 7]};

test('island content is decoded defensively', () => {
  const content = decodeIslandContent(flight);
  assert.equal(content.title, 'NH968 · Gate 112');
  assert.equal(content.progress, 1, 'clamped');
  assert.deepEqual(content.rows.map(r => r.label), ['Boarding', 'Seat']);
  assert.equal(decodeIslandContent({title: '   '}), null);
  assert.equal(decodeIslandContent(null), null);
  assert.equal(decodeIslandContent({title: 'x', tone: 'neon'}).tone, 'neutral');
});

test('the island claims nothing without content, only its pill when compact, the band when expanded', () => {
  const content = decodeIslandContent(flight);
  assert.deepEqual(regionsFor('hidden', content, 412), []);
  assert.deepEqual(regionsFor('compact', null, 412), []);
  const [pill] = regionsFor('compact', content, 412);
  assert.equal(pill.id, 'capsule');
  assert.ok(pill.w <= island.compact.maxWidth && pill.h === island.compact.height);
  assert.equal(Math.round(pill.x + pill.w / 2), 206, 'centred under the cutout');
  assert.deepEqual(regionsFor('expanded', content, 412), [{id: 'band', x: 0, y: 0, w: 412, h: island.band}]);
});

test('every way out of the expanded card folds it; losing content hides everything', () => {
  assert.equal(nextMode('compact', 'tap', true), 'expanded');
  assert.equal(nextMode('expanded', 'tap', true), 'compact');
  for (const event of ['outside', 'released', 'timeout']) assert.equal(nextMode('expanded', event, true), 'compact');
  assert.equal(nextMode('expanded', 'content', false), 'hidden');
  assert.equal(nextMode('hidden', 'content', true), 'compact');
  assert.ok(AUTO_COLLAPSE_MS > 0 && AUTO_COLLAPSE_MS <= 10_000);
});

test('the island root reports its first frame and guards faults', () => {
  const root = readFileSync(new URL('./LiveIslandRoot.tsx', import.meta.url), 'utf8');
  assert.match(root, /useHotBundleFirstFrame\(\);/);
  assert.match(root, /window\.reportReady\(\)/);
  assert.match(root, /installOverlayFaultGuard\(window/);
  assert.match(root, /reportFault\(`render:/);
  const entry = readFileSync(new URL('../../index.ts', import.meta.url), 'utf8');
  assert.match(entry, /AppRegistry\.registerComponent\('LiveIsland', \(\) => LiveIslandRoot\)/);
  for (const gone of ['TakuFeedCard', 'TakuPanel', 'registerHeadlessTask']) assert.ok(!entry.includes(gone), `${gone} is gone`);
});

import assert from 'node:assert/strict';
import {existsSync, readFileSync} from 'node:fs';
import test from 'node:test';
import {LIVE_DATA_SCHEMA, MAX_VALUE_CHARS, createLiveDataStore, decodeLiveSnapshot, refuseWrite} from './liveDataStore.ts';
import {contrast, isDark, safeArea, space, surface, text, themeFor} from './designTokens.ts';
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

test('the grid and the safe area are fixed numbers', () => {
  assert.equal(space(1), 8);
  assert.equal(space(2.5), 20);
  assert.ok(safeArea.top >= 24 && safeArea.side === 16);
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

// ---- ③ the island is SystemUI's, not ours ----------------------------------------------------------------------

// The camera-cutout island is SystemUI's (system/island, `taku.island.v2` notifications). The RN band-window island
// that #192–#194 floated under the status bar is gone; nothing may bring a second island presenter back.
test('no React Native island: no root, no native module, no band window', () => {
  const entry = readFileSync(new URL('../../index.ts', import.meta.url), 'utf8');
  assert.doesNotMatch(entry, /LiveIsland/, 'index.ts registers no LiveIsland root');
  for (const gone of ['TakuFeedCard', 'TakuPanel', 'registerHeadlessTask']) assert.ok(!entry.includes(gone), `${gone} is gone`);
  for (const gone of ['./LiveIslandRoot.tsx', './islandModel.ts']) assert.ok(!existsSync(new URL(gone, import.meta.url)), `${gone} is gone`);
  const native = readFileSync(new URL('./liveShellNative.ts', import.meta.url), 'utf8');
  assert.doesNotMatch(native, /TakuLiveIsland/);
  const config = readFileSync(new URL('../../modules/taku-agent/expo-module.config.json', import.meta.url), 'utf8');
  assert.doesNotMatch(config, /LiveIsland/);
  const bridge = new URL('../../modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/liveshell/', import.meta.url);
  assert.ok(!existsSync(new URL('island/', bridge)), 'liveshell/island/ is gone');
  assert.ok(!existsSync(new URL('overlay/BandPlacement.kt', bridge)), 'BandPlacement.kt is gone');
  const host = readFileSync(new URL('overlay/OverlayWindowHost.kt', bridge), 'utf8');
  assert.doesNotMatch(host, /avoidStatusBar|heightDp|BandPlacement/, 'the overlay is the full-screen control center window only');
  const home = readFileSync(new URL('../../modules/taku-home/android/src/main/java/org/agentos/agent/home/HomeActivity.kt', import.meta.url), 'utf8');
  assert.doesNotMatch(home, /LiveIslandLauncher/, 'Home starts no resident island');
});

test('the native merge owns managed topics, generations and metadata changes', () => {
  let emit;
  const base = {value: 1, at: 0, source: 'broker'};
  const initial = {...doc({x: base, y: base}), viewSeq: 3};
  const store = createLiveDataStore({
    snapshot: () => initial,
    addListener: (_, fn) => { emit = fn; return {remove() {}}; },
  }, () => 10);
  assert.equal(store.set('morph.scene', {scene: 'fake'}).code, 'SCENE_TOPIC_MANAGED');
  const x = store.entry('x');
  let count = 0;
  store.subscribe('y', () => count++);
  emit({json: JSON.stringify({...doc({x: base, y: {...base, source: 'app'}}), viewSeq: 4})});
  assert.equal(count, 1);
  assert.equal(x, store.entry('x'));
  emit({json: JSON.stringify(initial)});
  emit({json: '{bad'});
  assert.equal(store.entry('y').source, 'app');
  store.dispose();
});

test('local memory store respects capacity and wakes a subscribed surface at TTL', async () => {
  const store = createLiveDataStore(null);
  try {
    assert.equal(store.set('expiring', 1, {ttlMs: 20}).ok, true);
    let expired = false;
    store.subscribe('expiring', () => { expired = true; });
    await new Promise(resolve => setTimeout(resolve, 50));
    assert.ok(expired);
    for (let i = 0; i < 64; i++) assert.ok(store.set('topic' + i, i).ok);
    assert.equal(store.set('overflow', 1).code, 'TOO_MANY_TOPICS');
    assert.ok(store.set('topic0', 1).ok);
  } finally { store.dispose(); }
});

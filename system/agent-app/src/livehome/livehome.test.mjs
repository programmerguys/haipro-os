import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {
  LAYOUT_MAX_BYTES, appKey, createHomeBridge, createMockHomeBridge, encodeLayout, parseApps, parsePackagesChanged, parseResult,
} from './homeBridgeContract.ts';
import {arrange, gridMetrics, monogram, normalizeLayout, withOrder} from './liveHomeGrid.ts';

const here = dirname(fileURLToPath(import.meta.url));
const root = readFileSync(join(here, 'LiveHomeRoot.tsx'), 'utf8');
const bridgeSource = readFileSync(join(here, 'HomeBridge.ts'), 'utf8');
const index = readFileSync(join(here, '..', '..', 'index.ts'), 'utf8');

const app = (packageName, label = packageName, activityName = `${packageName}.Main`) => ({packageName, activityName, label, iconUri: null, installTime: 0});

/** A fake TakuHomeBridge module answering JSON strings, recording calls. */
function fakeNative(overrides = {}) {
  const calls = [];
  const listeners = [];
  const native = {
    calls, listeners,
    listApps: async () => JSON.stringify([app('com.b', 'Beta'), {packageName: 'x'}, app('com.a', 'Alpha'), app('com.b', 'Beta')]),
    launchApp: async (pkg, activity) => { calls.push(['launchApp', pkg, activity]); return JSON.stringify({ok: true}); },
    openAppInfo: async pkg => { calls.push(['openAppInfo', pkg]); return JSON.stringify({ok: false, error: 'APP_NOT_FOUND'}); },
    requestUninstall: async () => { throw new Error('boom'); },
    getLayout: async () => null,
    saveLayout: async json => { calls.push(['saveLayout', json]); return JSON.stringify({ok: true}); },
    requestNativeFallback: reason => calls.push(['requestNativeFallback', reason]),
    reportReady: () => calls.push(['reportReady']),
    addListener: (event, listener) => { listeners.push([event, listener]); return {remove() {}}; },
    ...overrides,
  };
  return native;
}

test('the native bridge parses answers defensively: bad records dropped, duplicates collapsed', async () => {
  const bridge = createHomeBridge(fakeNative());
  assert.equal(bridge.native, true);
  const apps = await bridge.listApps();
  assert.deepEqual(apps.map(a => a.label), ['Beta', 'Alpha']);
  assert.deepEqual(apps[0], {packageName: 'com.b', activityName: 'com.b.Main', label: 'Beta', iconUri: null, installTime: 0});
  assert.deepEqual(await createHomeBridge(fakeNative({listApps: async () => 'not json'})).listApps(), []);
  assert.deepEqual(await createHomeBridge(fakeNative({listApps: async () => { throw new Error('x'); }})).listApps(), []);
});

test('actions pass the activity through and turn every failure into {ok:false, error}', async () => {
  const native = fakeNative();
  const bridge = createHomeBridge(native);
  assert.deepEqual(await bridge.launchApp('com.a'), {ok: true});
  assert.deepEqual(native.calls.at(-1), ['launchApp', 'com.a', null]);
  await bridge.launchApp('com.a', 'com.a.Other');
  assert.deepEqual(native.calls.at(-1), ['launchApp', 'com.a', 'com.a.Other']);
  assert.deepEqual(await bridge.openAppInfo('com.a'), {ok: false, error: 'APP_NOT_FOUND'});
  assert.deepEqual(await bridge.requestUninstall('com.a'), {ok: false, error: 'NATIVE_ERROR:boom'});
  assert.deepEqual(parseResult('{"ok":"yes"}'), {ok: false, error: 'BAD_RESPONSE'});
});

test('layouts are one JSON object, size-capped before they reach native', async () => {
  const native = fakeNative();
  const bridge = createHomeBridge(native);
  assert.deepEqual(await bridge.saveLayout({version: 1, order: ['a/b']}), {ok: true});
  assert.equal(native.calls.at(-1)[1], '{"version":1,"order":["a/b"]}');
  assert.deepEqual(await bridge.saveLayout([1, 2]), {ok: false, error: 'LAYOUT_INVALID'});
  assert.deepEqual(encodeLayout({big: 'x'.repeat(LAYOUT_MAX_BYTES)}), {ok: false, error: 'LAYOUT_TOO_LARGE'});
  // Multi-byte text counts as UTF-8 bytes, as native measures it.
  assert.equal(encodeLayout({t: '桌'.repeat(Math.floor(LAYOUT_MAX_BYTES / 3))}).ok, false);
  assert.equal(encodeLayout({t: '桌'.repeat(1000)}).ok, true);
  assert.equal(await bridge.getLayout(), null);
  assert.deepEqual(await createHomeBridge(fakeNative({getLayout: async () => '{"mode":"3d"}'})).getLayout(), {mode: '3d'});
  assert.equal(await createHomeBridge(fakeNative({getLayout: async () => '[1]'})).getLayout(), null);
});

test('packagesChanged events are parsed; fallback and ready reach native and never throw', () => {
  const native = fakeNative();
  const bridge = createHomeBridge(native);
  const seen = [];
  bridge.onPackagesChanged(event => seen.push(event));
  const [[event, listener]] = native.listeners;
  assert.equal(event, 'onPackagesChanged');
  listener({packageName: 'com.new', change: 'added'});
  listener({packageName: '', change: 'added'});
  listener({packageName: 'com.x', change: 'weird'});
  assert.deepEqual(seen, [{packageName: 'com.new', change: 'added'}, {packageName: 'com.x', change: 'changed'}]);
  assert.equal(parsePackagesChanged(null), null);
  bridge.requestNativeFallback('');
  bridge.reportReady();
  assert.deepEqual(native.calls.slice(-2), [['requestNativeFallback', 'unspecified'], ['reportReady']]);
  const throwing = createHomeBridge(fakeNative({requestNativeFallback: () => { throw new Error('gone'); }, reportReady: () => { throw new Error('gone'); }}));
  assert.doesNotThrow(() => { throwing.requestNativeFallback('user'); throwing.reportReady(); });
});

test('without the native module (older APK, web, tests) the mock serves the same contract', async () => {
  const bridge = createHomeBridge(null);
  assert.equal(bridge.native, false);
  assert.ok((await bridge.listApps()).length > 0);
  const mock = createMockHomeBridge([app('com.a', 'Alpha')]);
  assert.deepEqual(await mock.launchApp('com.a'), {ok: true});
  assert.deepEqual(await mock.launchApp('com.zz'), {ok: false, error: 'APP_NOT_FOUND'});
  await mock.saveLayout({version: 1, order: ['com.a/com.a.Main']});
  assert.deepEqual(await mock.getLayout(), {version: 1, order: ['com.a/com.a.Main']});
  const events = [];
  const sub = mock.onPackagesChanged(e => events.push(e));
  mock.emit({packageName: 'com.b', change: 'added'}, [app('com.a'), app('com.b')]);
  sub.remove();
  mock.emit({packageName: 'com.c', change: 'added'});
  assert.equal(events.length, 1);
  assert.equal((await mock.listApps()).length, 2);
  assert.deepEqual(parseApps([app('a')]).map(appKey), ['a/a.Main']);
});

test('the grid keeps the user order, drops uninstalled apps and appends new ones by label', () => {
  const apps = [app('com.c', 'Cam'), app('com.a', 'Alpha'), app('com.n', 'New'), app('com.b', 'Beta')];
  const saved = normalizeLayout({version: 1, mode: '2d', order: ['com.b/com.b.Main', 'gone/gone.Main', 'com.c/com.c.Main', 'com.b/com.b.Main'], extra: {keep: true}});
  assert.deepEqual(saved.order, ['com.b/com.b.Main', 'gone/gone.Main', 'com.c/com.c.Main']);
  const arranged = arrange(apps, saved);
  assert.deepEqual(arranged.map(a => a.label), ['Beta', 'Cam', 'Alpha', 'New']);
  const next = withOrder(saved, arranged);
  assert.deepEqual(next.extra, {keep: true}, 'fields a later desktop adds survive');
  assert.equal(next.order.length, 4);
  assert.deepEqual(normalizeLayout('junk'), {version: 1, mode: '2d', order: []});
  assert.equal(normalizeLayout({mode: '3d'}).mode, '3d');
});

test('grid metrics and monograms', () => {
  assert.equal(gridMetrics(411).columns, 4);
  assert.ok(gridMetrics(900).columns > 4);
  assert.equal(gridMetrics(NaN).columns, 4);
  const m = gridMetrics(411);
  assert.ok(m.icon >= 44 && m.icon <= 60 && m.cell * m.columns <= 411 - 2 * m.side);
  assert.equal(monogram('Google Maps'), 'GM');
  assert.equal(monogram('微信'), '微');
  assert.equal(monogram('  '), '?');
});

test('LiveHomeRoot: registered, reports both first frames, has the native button and a boundary that falls back', () => {
  assert.match(index, /AppRegistry\.registerComponent\('LiveHomeRoot', \(\) => LiveHomeRoot\);/);
  assert.match(bridgeSource, /requireOptionalNativeModule<HomeBridgeNative>\('TakuHomeBridge'\)/);
  const body = root.slice(root.indexOf('export default function LiveHomeRoot('));
  assert.match(body, /^export default function LiveHomeRoot\([^)]*\) \{\n  useHotBundleFirstFrame\(\);/);
  assert.match(root, /if \(!loaded\) return;\n    const frame = requestAnimationFrame\(\(\) => bridge\.reportReady\(\)\);/, 'ready only once the apps are on screen');
  assert.match(root, /onPress=\{\(\) => bridge\.requestNativeFallback\('user'\)\}/);
  assert.match(root, /static getDerivedStateFromError\(\)/);
  assert.match(root, /this\.props\.bridge\.requestNativeFallback\('render-error'\)/);
  // The root stays see-through: Home's wallpaper is behind the pager.
  assert.match(root, /root: \{flex: 1, backgroundColor: 'transparent'\}/);
});

test('the live desktop never imports expo-router (it runs as its own surface, like the -1 page)', () => {
  for (const file of ['LiveHomeRoot.tsx', 'HomeBridge.ts', 'homeBridgeContract.ts', 'liveHomeGrid.ts']) {
    assert.doesNotMatch(readFileSync(join(here, file), 'utf8'), /from 'expo-router'/, file);
  }
});

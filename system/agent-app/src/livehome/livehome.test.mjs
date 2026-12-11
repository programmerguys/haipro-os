import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {
  LAYOUT_MAX_BYTES, appKey, createHomeBridge, createMockHomeBridge, encodeLayout, parseApps, parsePackagesChanged, parseResult,
} from './homeBridgeContract.ts';
import {DOCK_MAX, MENU_WIDTH, arrange, defaultDock, dockApps, gridMetrics, menuHeight, monogram, normalizeLayout, placeMenu, toggleDock, withOrder} from './liveHomeGrid.ts';

const here = dirname(fileURLToPath(import.meta.url));
const read = file => readFileSync(join(here, file), 'utf8');
const root = read('LiveHomeRoot.tsx');
const orbit = read('LiveHomeOrbit3D.tsx');
const parts = read('LiveHomeParts.tsx');
const bridgeSource = read('HomeBridge.ts');
const index = readFileSync(join(here, '..', '..', 'index.ts'), 'utf8');
/** Everything the live desktop page is made of (the off-device shot under shots/ is not part of the app). */
const PAGE_FILES = ['LiveHomeRoot.tsx', 'LiveHomeGrid2D.tsx', 'LiveHomeOrbit3D.tsx', 'LiveHomeParts.tsx', 'liveHomeTheme.ts', 'liveHomeGrid.ts', 'liveHomeIndex.ts',
  'liveHomeOrbit.ts', 'liveHomeClock.ts', 'HomeBridge.ts', 'homeBridgeContract.ts'];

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

test('the layout document carries the mode, the dock and the deck focus, and drops what it cannot read', () => {
  const layout = normalizeLayout({version: 1, mode: '3d', order: ['a/a.Main'], dock: ['a/a.Main', 7, 'a/a.Main', '', 'b/b.Main', 'c/c.Main', 'd/d.Main', 'e/e.Main'], focus: 'b/b.Main', later: 1});
  assert.equal(layout.mode, '3d');
  assert.deepEqual(layout.dock, ['a/a.Main', 'b/b.Main', 'c/c.Main', 'd/d.Main'], 'strings only, no repeats, four at most');
  assert.equal(layout.focus, 'b/b.Main');
  assert.equal(layout.later, 1);
  const bare = normalizeLayout({mode: '3d', dock: 'nope', focus: 5});
  assert.ok(!('dock' in bare) && !('focus' in bare), 'a bad dock or focus is absent, not empty: the default dock applies');
  assert.deepEqual(normalizeLayout({dock: []}).dock, [], 'an emptied dock stays empty');
});

test('the dock: an everyday default, then exactly what the user pinned', () => {
  const apps = [app('com.alpha', 'Alpha'), app('com.google.android.GoogleCamera', 'Camera'), app('com.android.chrome', 'Chrome'), app('com.zeta', 'Zeta'),
    app('com.google.android.apps.messaging', 'Messages'), app('com.google.android.dialer', 'Phone'), app('com.beta', 'Beta')];
  const labels = list => list.map(a => a.label);
  assert.deepEqual(labels(defaultDock(apps)), ['Phone', 'Messages', 'Chrome', 'Camera'], 'phone, messages, browser, camera, in that order');
  assert.deepEqual(labels(defaultDock(apps.slice(0, 2))), ['Camera', 'Alpha'], 'roles first, then the desktop order');
  assert.deepEqual(labels(defaultDock([app('com.a', 'A'), app('com.b', 'B'), app('com.c', 'C'), app('com.d', 'D'), app('com.e', 'E')])), ['A', 'B', 'C', 'D']);
  assert.deepEqual(defaultDock([]), []);
  const fresh = normalizeLayout(null);
  assert.deepEqual(labels(dockApps(apps, fresh)), ['Phone', 'Messages', 'Chrome', 'Camera']);
  // Unpinning the first time writes out the dock the user was looking at, minus that app.
  const removed = toggleDock(fresh, apps, apps[2]);
  assert.deepEqual(removed.dock, ['com.google.android.dialer/com.google.android.dialer.Main', 'com.google.android.apps.messaging/com.google.android.apps.messaging.Main',
    'com.google.android.GoogleCamera/com.google.android.GoogleCamera.Main']);
  assert.equal(fresh.dock, undefined, 'the layout it was given is untouched');
  const added = toggleDock(removed, apps, apps[3]);
  assert.deepEqual(labels(dockApps(apps, added)), ['Phone', 'Messages', 'Camera', 'Zeta']);
  assert.equal(dockApps(apps, added).length, DOCK_MAX);
  assert.equal(toggleDock(added, apps, apps[0]), added, 'a full dock takes no more');
  // An uninstalled app leaves the dock; an emptied dock stays empty instead of falling back to the default.
  assert.deepEqual(labels(dockApps(apps.filter(a => a.label !== 'Zeta'), added)), ['Phone', 'Messages', 'Camera']);
  let layout = added;
  for (const pinned of dockApps(apps, added)) layout = toggleDock(layout, apps, pinned);
  assert.deepEqual(layout.dock, []);
  assert.deepEqual(dockApps(apps, layout), []);
});

test('the long-press menu stays wholly in the clear band: above, else below, else beside, else pinned', () => {
  // A Pixel 9 page: 412 × 917, the masthead down to 211, Home's AI entry strip from 743.
  const bounds = {width: 412, height: 917, top: 211, bottom: 743};
  const height = menuHeight(3);
  const inside = place => place.left >= 12 && place.left + MENU_WIDTH <= 400 && place.top >= 223 && place.top + height <= 731;
  const icon = (x, y) => ({x, y, width: 57, height: 57});
  const above = placeMenu(icon(240, 500), bounds);
  assert.deepEqual(above, {left: 240 + 28.5 - MENU_WIDTH / 2, top: 500 - 10 - height, from: 'bottom'});
  // The first grid row: no room above without covering the masthead, so it opens below.
  const below = placeMenu(icon(38, 233), bounds);
  assert.deepEqual(below, {left: 12, top: 233 + 57 + 10, from: 'top'});
  // A dock icon at the right edge: above, pushed in from the edge.
  const dock = placeMenu({x: 330, y: 671, width: 50, height: 50}, bounds);
  assert.equal(dock.from, 'bottom');
  assert.equal(dock.left, 400 - MENU_WIDTH);
  // The 3D deck's focused card is tall and in the middle: the menu goes beside it, level with it.
  const card = {x: 37, y: 395, width: 138, height: 179};
  const beside = placeMenu(card, bounds);
  assert.equal(beside.from, 'left');
  assert.equal(beside.left, card.x + card.width + 10);
  assert.equal(beside.top, card.y + card.height / 2 - height / 2);
  // The same card at the right: beside it on the left.
  assert.equal(placeMenu({...card, x: 250}, bounds).from, 'right');
  // No room anywhere (a card as wide as the page): pinned inside the band, over the card.
  const pinned = placeMenu({x: 20, y: 380, width: 372, height: 200}, bounds);
  assert.ok(inside(pinned));
  for (const place of [above, below, dock, beside]) assert.ok(inside(place), JSON.stringify(place));
  // A band shorter than the menu still gives a finite place at its top.
  assert.equal(placeMenu(icon(100, 100), {width: 412, height: 300, top: 60, bottom: 200}).top, 72);
});

test('LiveHomeRoot: registered, reports both first frames once the apps are drawn, and always has a way back to native', () => {
  assert.match(index, /AppRegistry\.registerComponent\('LiveHomeRoot', \(\) => LiveHomeRoot\);/);
  assert.match(bridgeSource, /requireOptionalNativeModule<HomeBridgeNative>\('TakuHomeBridge'\)/);
  const body = root.slice(root.indexOf('export default function LiveHomeRoot('));
  assert.match(body, /^export default function LiveHomeRoot\([^)]*\) \{\n  useHotBundleFirstFrame\(\);/);
  // Ready means the apps are in and the page is laid out: the desktop is drawn in that commit, not a pass later.
  assert.match(root, /const loaded = apps !== null && headHeight > 0;/);
  assert.match(root, /if \(!loaded\) return;\n    const frame = requestAnimationFrame\(\(\) => bridge\.reportReady\(\)\);/, 'ready only once the apps are on screen');
  assert.match(root, /\{loaded \? <>/);
  assert.equal(root.match(/bridge\.reportReady\(/g).length, 1, 'reported from one place');
  // The 3D deck gets its size from the page, so its ring is in that first frame too (no layout pass of its own).
  assert.match(root, /<OrbitDesktop [^>]*width=\{width\} height=\{height - contentTop - contentBottom - DECK_GAP\}/);
  assert.doesNotMatch(orbit, /onLayout=\{[^}]*setStage/);
  // The capsule's Native button, and the boundary: both hand the page back at once.
  assert.match(root, /onNative=\{\(\) => bridge\.requestNativeFallback\('user_button'\)\}/);
  assert.match(parts, /testID="live-home-native"[^>]*onPress=\{onNative\}/);
  assert.match(root, /static getDerivedStateFromError\(\)/);
  assert.match(root, /this\.props\.bridge\.requestNativeFallback\('render-error'\)/);
  assert.match(root, /return <LiveHomeBoundary bridge=\{home\}>\n    <LiveHomeDesktop /);
  // The root stays see-through: Home's wallpaper is behind the pager.
  assert.match(root, /root: \{flex: 1, backgroundColor: 'transparent'\}/);
});

test('the 2D / 3D choice, the dock and the deck focus are kept in the layout document', () => {
  assert.match(root, /if \(saved\.current\) save\(\{\.\.\.saved\.current, mode: next\}\);/, 'switching saves the mode');
  assert.match(root, /mix\.setValue\(at\);/, 'and the saved mode is on screen from the first frame');
  assert.match(root, /save\(toggleDock\(saved\.current, apps, app\)\)/);
  assert.match(root, /save\(\{\.\.\.current, focus: appKey\(app\)\}\)/);
  assert.match(root, /void bridge\.saveLayout\(next\);/);
  assert.match(parts, /testID=\{`live-home-mode-\$\{item\}`\}/);
});

test('the menu calls the bridge and explains a system app instead of failing silently', () => {
  assert.match(root, /await bridge\.openAppInfo\(app\.packageName\)/);
  assert.match(root, /await bridge\.requestUninstall\(app\.packageName\)/);
  assert.match(root, /if \(result\.error === 'SYSTEM_APP'\) \{\n      setSystemApps\(current => new Set\(current\)\.add\(app\.packageName\)\);\n      showToast\(text\.systemApp\(app\.label\)\);/);
  assert.match(root, /await bridge\.launchApp\(app\.packageName, app\.activityName\)/);
  assert.match(root, /else showToast\(text\.failed\(app\.label\)\);/);
  const theme = read('liveHomeTheme.ts');
  assert.match(theme, /info: '应用信息', uninstall: '卸载'/);
  assert.match(theme, /info: 'App info', uninstall: 'Uninstall'/);
});

test('the 3D deck is plain React Native on the native driver: nothing that needs a native rebuild, nothing animated from JavaScript', () => {
  for (const file of PAGE_FILES) {
    const source = read(file);
    assert.doesNotMatch(source, /react-native-reanimated|react-native-gesture-handler|react-native-worklets|react-native-svg|expo-blur|expo-gl|@shopify/, `${file}: no heavier engine`);
    assert.doesNotMatch(source, /useNativeDriver: false/, `${file}: every animation runs on the native driver`);
    assert.doesNotMatch(source, /renderToHardwareTextureAndroid/, `${file}: a hardware layer would clip the cards' shadows`);
  }
  const animations = [...root.matchAll(/Animated\.(spring|timing|decay)\(/g), ...orbit.matchAll(/Animated\.(spring|timing|decay)\(/g), ...parts.matchAll(/Animated\.(spring|timing|decay)\(/g)].length;
  const native = [...root.matchAll(/useNativeDriver: true/g), ...orbit.matchAll(/useNativeDriver: true/g), ...parts.matchAll(/useNativeDriver: true/g)].length;
  assert.ok(animations >= 10);
  assert.equal(native, animations, 'each one says so');
  // The ring: real perspective, both turns, and a coast that the native decay runs.
  assert.match(orbit, /\[\{perspective: g\.perspective\}, \.\.\.place, \.\.\.turn\]/, 'perspective first: the order Android reads back exactly');
  assert.match(orbit, /const turn = \[\{rotateX: move\.rotateX\}, \{rotateY: move\.rotateY\}, \{scale: move\.scale\}\];/);
  assert.match(orbit, /Animated\.decay\(travel, \{velocity: release\.velocity, deceleration: DECK_DECELERATION, useNativeDriver: true\}\)/);
  // It takes the gesture at touch-down and keeps native (Home's pager) out of it; a cancelled gesture coasts on like a release.
  assert.match(orbit, /onStartShouldSetPanResponder: \(\) => true,/);
  assert.match(orbit, /onShouldBlockNativeResponder: \(\) => true,/);
  assert.match(orbit, /onPanResponderTerminate: \(_event, gesture\) => finish\(gesture, true\),/);
  // A tap opens the app; a long press brings up its menu.
  assert.match(orbit, /if \(Math\.abs\(hit\.offset\) <= DECK_LAUNCH_REACH\) box\.current\.onLaunch\(hit\.app\);/);
  assert.match(orbit, /box\.current\.onMenu\(\{app: hit\.app,/);
});

test('nothing moving is re-rendered: the focused slot lives in a store, and drawing order sits on a plain wrapper', () => {
  assert.match(orbit, /const useCentre = \(store: CentreStore\): number => useSyncExternalStore\(store\.subscribe, store\.get, store\.get\);/);
  const desktop = orbit.slice(orbit.indexOf('export function OrbitDesktop('));
  assert.doesNotMatch(desktop, /useCentre\(|useState<number>|setCentre/, 'the deck itself does not re-render when the focus moves on');
  assert.match(orbit, /<View key=\{slot\} collapsable=\{false\} pointerEvents="none" style=\{\[StyleSheet\.absoluteFill, \{zIndex: deckZ\(slot, centre\)\}\]\}>\n      <OrbitCard /);
  const card = orbit.slice(orbit.indexOf('const OrbitCard = React.memo('), orbit.indexOf('/** The cards round the focused slot.'));
  assert.doesNotMatch(card, /zIndex|centre/, 'a card is given nothing that changes during a spin');
});

test('the live desktop never imports expo-router (it runs as its own surface, like the -1 page), and the app never imports the shot', () => {
  for (const file of PAGE_FILES) assert.doesNotMatch(read(file), /from 'expo-router'/, file);
  for (const file of PAGE_FILES) assert.doesNotMatch(read(file), /shots\//, `${file} does not reach the off-device shot`);
  assert.doesNotMatch(index, /livehome\/shots/);
});

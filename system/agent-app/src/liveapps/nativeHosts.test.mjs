// The native hosts for the live control center, lock canvas and system tools (modules/taku-agent bridge/livehosts/,
// liveshell/overlay/LiveControlCenterLauncher.kt) against their JS contracts: the new bridge calls, and the Kotlin
// mirrors of rules that must stay identical on both sides (path policy, sensitive names, routes, lock limits).
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {FILE_ROOTS, PATH_MAX_DEPTH, PATH_MAX_LENGTH} from './filePolicy.ts';
import {LOCK_HEADLINE_MAX, LOCK_THEMES, LOCK_TODO_MAX, LOCK_TODO_TITLE_MAX} from './LockCanvasBridge.ts';
import {SETTINGS_SCREENS, createMockSysAppsBridge, createSysAppsBridge, parseNextAlarm, parseSystemInfo} from './SysAppsBridge.ts';
import {SYS_APPS, parseRoute} from './sysAppsRoute.ts';
import {LIVE_APP_TOOLS, createHomeBridge, createMockHomeBridge, parseLiveAppTool} from '../livehome/homeBridgeContract.ts';
import {createMockOverlayWindow, createOverlayWindow} from '../liveshell/OverlayWindowBridge.ts';

const here = dirname(fileURLToPath(import.meta.url));
const app = join(here, '..', '..');
const agent = join(app, 'modules/taku-agent/android/src/main/java/org/agentos/agent/bridge');
const kt = file => readFileSync(join(agent, file), 'utf8');
const ts = file => readFileSync(join(here, file), 'utf8');
const stringsIn = text => [...text.matchAll(/"([^"]*)"/g)].map(m => m[1]);
const block = (text, start, end = '\n  )') => { const i = text.indexOf(start); assert.ok(i >= 0, start); return text.slice(i, text.indexOf(end, i)); };

const lockModule = kt('livehosts/lock/LockCanvasBridgeModule.kt');
const lockActivity = kt('livehosts/lock/LiveLockCanvasActivity.kt');
const lockStore = kt('livehosts/lock/LockCanvasStore.kt');
const sysModule = kt('livehosts/sysapps/SysAppsBridgeModule.kt');
const sysActivity = kt('livehosts/sysapps/LiveSysAppActivity.kt');
const filePolicyKt = kt('livehosts/sysapps/SysFilePolicy.kt');
const overlayModule = kt('liveshell/overlay/OverlayWindowBridgeModule.kt');
const manifest = readFileSync(join(app, 'modules/taku-agent/android/src/main/AndroidManifest.xml'), 'utf8');
const moduleConfig = JSON.parse(readFileSync(join(app, 'modules/taku-agent/expo-module.config.json'), 'utf8'));
const homeModule = readFileSync(join(app, 'modules/taku-home/android/src/main/java/org/agentos/agent/home/livehome/LiveHomeBridgeModule.kt'), 'utf8');

const jsFunctions = source => [...source.matchAll(/(?:Async)?Function\("(\w+)"\)/g)].map(m => m[1]).sort();
const nativeMethods = (source, name) => {
  const start = source.indexOf(`export interface ${name}`);
  const body = source.slice(start, source.indexOf('\n}\n', start));
  return [...body.matchAll(/^\s+(\w+)\??\s*\(/gm)].map(m => m[1]).filter(m => m !== 'addListener').sort();
};

// ---- Module names and function sets ---------------------------------------------------------

test('the two new Expo modules exist under the names liveAppsNative.ts requires, and are registered', () => {
  const binder = ts('liveAppsNative.ts');
  assert.match(binder, /requireOptionalNativeModule<LockCanvasNative>\('TakuLockCanvas'\)/);
  assert.match(binder, /requireOptionalNativeModule<SysAppsNative>\('TakuSysApps'\)/);
  assert.match(lockModule, /Name\("TakuLockCanvas"\)/);
  assert.match(sysModule, /Name\("TakuSysApps"\)/);
  const listed = moduleConfig.android.modules;
  assert.ok(listed.includes('org.agentos.agent.bridge.livehosts.lock.LockCanvasBridgeModule'));
  assert.ok(listed.includes('org.agentos.agent.bridge.livehosts.sysapps.SysAppsBridgeModule'));
});

test('TakuLockCanvas implements exactly LockCanvasNative, and LockCanvasSafety pins the same list', () => {
  const contract = nativeMethods(ts('LockCanvasBridge.ts'), 'LockCanvasNative');
  assert.deepEqual(jsFunctions(lockModule), contract);
  const pinned = stringsIn(block(lockActivity, 'val JS_FUNCTIONS', '\n')).sort();
  assert.deepEqual(pinned, contract);
  // Events the contract subscribes to.
  assert.match(lockModule, /EVENT_THEME = "onThemeChanged"/);
  assert.match(lockModule, /EVENT_STATUS = "onStatusChanged"/);
});

test('TakuSysApps implements every SysAppsNative call', () => {
  assert.deepEqual(jsFunctions(sysModule), nativeMethods(ts('SysAppsBridge.ts'), 'SysAppsNative'));
});

test('TakuOverlayWindow answers reportReady and routes JS faults to the on-demand launcher', () => {
  assert.ok(jsFunctions(overlayModule).includes('reportReady'));
  assert.match(overlayModule, /Function\("reportReady"\) \{ LiveControlCenterLauncher\.ready\(\); true \}/);
  assert.match(overlayModule, /LiveControlCenterLauncher\.onFault\(why\)/);
  assert.match(overlayModule, /LiveControlCenterLauncher\.onFault\("reactDestroyed"\)/);
  const root = readFileSync(join(here, '..', 'liveshell', 'LiveControlCenterRoot.tsx'), 'utf8');
  assert.match(root, /requestAnimationFrame\(\(\) => \{ bridges\.overlay\.reportReady\(\); \}\)/);
});

test('TakuHomeBridge exposes openLiveApp / openControlCenter as the JS contract names them', () => {
  for (const name of ['openLiveApp', 'openControlCenter']) assert.ok(jsFunctions(homeModule).includes(name), name);
  assert.match(homeModule, /SysAppRoute\.known\(tool\)/, 'unknown tools are refused natively too');
});

// ---- Lock canvas safety (native side) -------------------------------------------------------

test('lock red line, native: no credential, keyguard bypass, call or dial path; showWhenLocked never disables the keyguard', () => {
  const code = (lockModule + lockActivity).replace(/\/\*\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');
  assert.doesNotMatch(code, /disableKeyguard|newKeyguardLock|FLAG_DISMISS_KEYGUARD|FLAG_SHOW_WHEN_LOCKED|BiometricPrompt|TelecomManager|ACTION_CALL|ACTION_DIAL|acceptRingingCall|endCall/);
  // The one keyguard call is asking the system for its own bouncer.
  assert.deepEqual([...code.matchAll(/keyguard\.(\w+)/g)].map(m => m[1]).filter(m => m !== 'isKeyguardLocked'), ['requestDismissKeyguard']);
  // It leaves when anything else comes on top, and refuses to open during a call.
  assert.match(lockActivity, /override fun onStop\(\) \{\s+super\.onStop\(\)\s+if \(!isChangingConfigurations\) finish\(\)/);
  assert.match(lockActivity, /MODE_RINGTONE -> "ringing"/);
  // Only adb / DUMP holders (and the app itself) can start it.
  const entry = block(manifest, 'livehosts.lock.LiveLockCanvasActivity', '</activity>');
  assert.match(entry, /android:permission="android\.permission\.DUMP"/);
  assert.match(entry, /android:showWhenLocked="true"/);
  assert.match(entry, /android:excludeFromRecents="true"/);
});

test('lock limits and redaction rules are the same on both sides', () => {
  assert.match(lockStore, new RegExp(`HEADLINE_MAX = ${LOCK_HEADLINE_MAX}\\b`));
  assert.match(lockStore, new RegExp(`TODO_MAX = ${LOCK_TODO_MAX}\\b`));
  assert.match(lockStore, new RegExp(`TODO_TITLE_MAX = ${LOCK_TODO_TITLE_MAX}\\b`));
  assert.deepEqual(stringsIn(block(lockStore, 'val THEMES = setOf(', '\n')).sort(), [...LOCK_THEMES].sort());
  assert.deepEqual(stringsIn(block(lockStore, 'val AGENT_STATES = setOf(', '\n')).sort(), ['idle', 'needs-you', 'offline', 'working']);
});

// ---- Files: the native boundary mirrors filePolicy.ts --------------------------------------

test('native file policy mirrors filePolicy.ts: roots, limits, sensitive names and suffixes', () => {
  const policy = ts('filePolicy.ts');
  assert.deepEqual(stringsIn(block(filePolicyKt, 'val ROOTS = listOf(', '\n')), [...FILE_ROOTS]);
  assert.match(filePolicyKt, new RegExp(`PATH_MAX_LENGTH = ${PATH_MAX_LENGTH}\\b`));
  assert.match(filePolicyKt, new RegExp(`PATH_MAX_DEPTH = ${PATH_MAX_DEPTH}\\b`));
  const tsNames = stringsIn(block(policy, 'const SENSITIVE_NAMES = new Set([', ']);').replaceAll("'", '"')).sort();
  const ktNames = stringsIn(block(filePolicyKt, 'SENSITIVE_NAMES = setOf(', '\n  )')).sort();
  assert.deepEqual(ktNames, tsNames);
  const tsSuffixes = stringsIn(block(policy, 'const SENSITIVE_SUFFIXES = [', '];').replaceAll("'", '"')).sort();
  const ktSuffixes = stringsIn(block(filePolicyKt, 'SENSITIVE_SUFFIXES = listOf(', '\n')).sort();
  assert.deepEqual(ktSuffixes, tsSuffixes);
  // Every root maps to a directory natively.
  for (const root of FILE_ROOTS) assert.match(sysModule, new RegExp(`"${root}" -> `), root);
});

// ---- System tools routing -------------------------------------------------------------------

test('native routes mirror sysAppsRoute.ts aliases, and liveapp:// is declared for exactly the host Activity', () => {
  const route = ts('sysAppsRoute.ts');
  const tsAliases = Object.fromEntries([...block(route, 'const aliases', '};').matchAll(/(\w+): '(\w+)'/g)].map(m => [m[1], m[2]]));
  const ktAliases = Object.fromEntries([...block(sysActivity, 'ALIASES = mapOf(', '\n  )').matchAll(/"(\w+)" to "(\w+)"/g)].map(m => [m[1], m[2]]));
  assert.deepEqual(ktAliases, tsAliases);
  for (const [alias, tool] of Object.entries(tsAliases)) assert.equal(parseRoute(alias), tool);
  assert.deepEqual(stringsIn(block(sysActivity, 'val TOOLS = listOf(', '\n')), [...SYS_APPS]);
  assert.deepEqual([...LIVE_APP_TOOLS], [...SYS_APPS]);
  const entry = block(manifest, 'livehosts.sysapps.LiveSysAppActivity', '</activity>');
  assert.match(entry, /<data android:scheme="liveapp" \/>/);
  assert.doesNotMatch(entry, /BROWSABLE/, 'web pages cannot open it');
});

test('openLiveApp: tool names and liveapp:// URIs; unknown tools and older APKs answer, never throw', async () => {
  assert.equal(parseLiveAppTool('calc'), 'calc');
  assert.equal(parseLiveAppTool('liveapp://files'), 'files');
  assert.equal(parseLiveAppTool(' liveapp:settings/ '), 'settings');
  for (const bad of ['', 'calculator', 'liveapp://../files', 'liveapp://clock/x', 'http://clock', 42, null]) assert.equal(parseLiveAppTool(bad), null, String(bad));

  const calls = [];
  const base = {listApps: async () => '[]', launchApp: async () => '{}', openAppInfo: async () => '{}', requestUninstall: async () => '{}',
    getLayout: async () => null, saveLayout: async () => '{}', requestNativeFallback() {}, reportReady() {}, addListener: () => ({remove() {}})};
  const bridge = createHomeBridge({...base,
    openLiveApp: tool => { calls.push(tool); return '{"ok":true}'; },
    openControlCenter: () => { calls.push('cc'); return '{"ok":true}'; }});
  assert.deepEqual(await bridge.openLiveApp('liveapp://calc'), {ok: true});
  assert.deepEqual(await bridge.openLiveApp('rm -rf'), {ok: false, error: 'TOOL_UNKNOWN'});
  assert.deepEqual(await bridge.openControlCenter(), {ok: true});
  assert.deepEqual(calls, ['calc', 'cc']);

  const old = createHomeBridge(base);
  assert.deepEqual(await old.openLiveApp('clock'), {ok: false, error: 'UNSUPPORTED'});
  assert.deepEqual(await old.openControlCenter(), {ok: false, error: 'UNSUPPORTED'});
  const throwing = createHomeBridge({...base, openLiveApp: () => { throw new Error('boom'); }});
  assert.deepEqual(await throwing.openLiveApp('clock'), {ok: false, error: 'NATIVE_ERROR:boom'});

  const mock = createMockHomeBridge();
  await mock.openLiveApp('liveapp://clock');
  await mock.openControlCenter();
  assert.deepEqual(mock.calls, ['openLiveApp:clock', 'openControlCenter']);
});

test('system info, next alarm and settings screens: parsed defensively, fixed screen table, older APKs answer', async () => {
  assert.deepEqual(parseSystemInfo('{"model":"Pixel 9","manufacturer":"Google","android":"16","sdk":36,"battery":81,"charging":true,"storageFree":5,"storageTotal":10}'),
    {model: 'Pixel 9', manufacturer: 'Google', android: '16', sdk: 36, battery: 81, charging: true, storageFree: 5, storageTotal: 10});
  assert.deepEqual(parseSystemInfo({battery: 400, sdk: -1, storageFree: 'x'}),
    {model: '', manufacturer: '', android: '', sdk: 0, battery: null, charging: false, storageFree: null, storageTotal: null});
  assert.equal(parseSystemInfo('junk'), null);
  assert.equal(parseNextAlarm('{"at":1765500000000}'), 1765500000000);
  assert.equal(parseNextAlarm('{"at":null}'), null);
  assert.deepEqual([...SETTINGS_SCREENS].sort(), Object.keys(Object.fromEntries([...block(sysModule, 'SETTINGS_SCREENS = mapOf(', '\n    )').matchAll(/"(\w+)" to /g)].map(m => [m[1], 1]))).sort());

  const opened = [];
  const native = {listDir: async () => '[]', getSlots: async () => '[]', requestGoldenFallback: async () => '{"ok":true}', getRates: async () => null, reportReady() {},
    getSystemInfo: async () => '{"model":"P"}', getNextAlarm: async () => '{"at":5}', openSettings: screen => { opened.push(screen); return '{"ok":true}'; }};
  const bridge = createSysAppsBridge(native);
  assert.equal((await bridge.getSystemInfo()).model, 'P');
  assert.equal(await bridge.getNextAlarm(), 5);
  assert.deepEqual(await bridge.openSettings('wifi'), {ok: true});
  assert.deepEqual(await bridge.openSettings('com.evil/.Activity'), {ok: false, error: 'SCREEN_UNKNOWN'});
  assert.deepEqual(opened, ['wifi']);
  const old = createSysAppsBridge({listDir: native.listDir, getSlots: native.getSlots, requestGoldenFallback: native.requestGoldenFallback, getRates: native.getRates, reportReady() {}});
  assert.equal(await old.getSystemInfo(), null);
  assert.equal(await old.getNextAlarm(), null);
  assert.deepEqual(await old.openSettings('wifi'), {ok: false, error: 'UNSUPPORTED'});
  assert.deepEqual(await createMockSysAppsBridge().openSettings('about'), {ok: true});
});

test('overlay reportReady passes through and is false (never a throw) without the native call', () => {
  let readies = 0;
  assert.equal(createOverlayWindow({setTouchableRegions: () => ({ok: true}), reportReady: () => { readies++; return true; }}).reportReady(), true);
  assert.equal(readies, 1);
  assert.equal(createOverlayWindow({setTouchableRegions: () => ({ok: true})}).reportReady(), false);
  assert.equal(createOverlayWindow({reportReady: () => { throw new Error('x'); }}).reportReady(), false);
  assert.equal(createOverlayWindow(null).reportReady(), false);
  const mock = createMockOverlayWindow();
  assert.equal(mock.reportReady(), true);
  assert.equal(mock.readies.length, 1);
});

// ---- Manifest / R8 ---------------------------------------------------------------------------

test('automation receiver is DUMP-guarded and handles every documented action', () => {
  const entry = block(manifest, 'liveshell.overlay.LiveHostsReceiver', '</receiver>');
  assert.match(entry, /android:permission="android\.permission\.DUMP"/);
  for (const action of ['OPEN_LIVE_CONTROL_CENTER', 'CLOSE_LIVE_CONTROL_CENTER', 'TOGGLE_LIVE_CONTROL_CENTER', 'SHOW_LIVE_LOCK_CANVAS', 'SET_LIVE_LOCK_STATUS', 'OPEN_LIVE_SYS_APP']) {
    assert.match(entry, new RegExp(`org\\.agentos\\.agent\\.action\\.${action}"`), action);
  }
});

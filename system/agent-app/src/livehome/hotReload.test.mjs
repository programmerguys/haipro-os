import assert from 'node:assert/strict';
import {existsSync, readFileSync} from 'node:fs';
import {dirname, join, resolve} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {
  CUT_MARKER, HOT_CUT_LAYOUT, HOT_RELOAD_TOPIC, IDLE, MARKER_FRESH_MS, SETTLE_MS, cameFromCut, cutMarker, parseHotReload, pillCopy, showsPill,
} from './hotReloadModel.ts';

const here = dirname(fileURLToPath(import.meta.url));
const app = resolve(here, '..', '..');
const lab = join(app, '..', 'assistant', 'broker', 'org', 'agentos', 'lab');
const read = file => readFileSync(join(here, file), 'utf8');
const root = read('LiveHomeRoot.tsx');
const hot = read('HotReload.tsx');
const kit = read('liveKit.ts');
const model = read('hotReloadModel.ts');
const install = readFileSync(join(app, 'src', 'native', 'hotCutInstall.ts'), 'utf8');

// ---- No card board, no reply protocol ------------------------------------------------------------------------------

test('the streaming card board and its reply-marker protocol are gone, app and broker', () => {
  assert.equal(existsSync(join(here, 'streamBlocks')), false, 'no streamBlocks/ folder');
  assert.doesNotMatch(root, /streamBlocks|StreamingBlocksHost|StreamingPrelude|STREAM_TOPIC|withStreamBoard/);
  assert.equal(existsSync(join(lab, 'LiveUiStreamParser.java')), false, 'no reply-text parser in the broker');
  assert.equal(existsSync(join(lab, 'LiveUiStreamQueue.java')), false);
  const runtime = readFileSync(join(lab, 'AgyAcpRuntime.java'), 'utf8');
  assert.doesNotMatch(runtime, /LIVEUI_BLOCK|LiveUiStreamParser/, 'agent_message_chunk reaches the chat untouched');
  const actions = readFileSync(join(lab, 'LiveUiActions.java'), 'utf8');
  assert.doesNotMatch(actions, /liveui\/stream\/|STREAM_DIR|streamBlocks/);
});

test('LiveHomeRoot wraps nothing: the desktop (or the pager) as it was, plus the pill beside it', () => {
  assert.match(root, /return <LiveHomeBoundary bridge=\{home\}>\n {4}\{desktopOnly\(SUBPAGES\) \? desktop : <LiveSubpagePager order=\{SUBPAGES\} desktop=\{desktop\} \{\.\.\.props\} language=\{language\}\/>\}\n {4}<HotReloadPill topInset=\{props\.topInset \?\? 65\} language=\{language\}\/>\n {2}<\/LiveHomeBoundary>;/);
  assert.match(root, /useHotBundleFirstFrame\(\);\n {2}useHotCutTransition\(\);/);
  // The pill is an absolutely placed overlay that lets every touch through: no container, no fixed layout.
  assert.match(hot, /<View pointerEvents="none" style=\{\[styles\.wrap/);
  assert.match(hot, /wrap: \{position: 'absolute', left: 0, right: 0, alignItems: 'center'\}/);
  assert.doesNotMatch(hot, /ScrollView|FlatList|registry|ErrorBoundary|getDerivedStateFromError/, 'no board, no block frame');
});

// ---- Base bundle: what a hot-cut file can import -------------------------------------------------------------------

test('useLiveData, openApp and the design tokens stay in the base bundle (LiveHomeRoot imports liveKit)', () => {
  assert.match(root, /^import '\.\/liveKit';$/m);
  assert.match(kit, /^export \{useLiveData, liveData\} from '\.\.\/liveshell\/useLiveData';$/m);
  assert.match(kit, /^import \* as tokens from '\.\.\/liveshell\/designTokens';$/m);
  assert.match(kit, /export function openApp\(packageName: string, activityName\?: string\): Promise<HomeResult> \{\n {2}return home\.launchApp\(packageName, activityName\);/);
  assert.match(kit, /^export \{armLayoutTransition\} from '\.\/HotReload';$/m);
  // Full screen: a hot-cut file hides Home's bottom arc and page dots through liveKit (native: LiveChrome.kt).
  assert.match(kit, /export function setChromeHidden\(hidden: boolean\): Promise<HomeResult> \{\n {2}return home\.setChromeHidden\(hidden\);/);
  // The pill itself reads the bus through useLiveData: the module is bundled even if liveKit's imports changed.
  assert.match(hot, /^import \{useLiveData\} from '\.\.\/liveshell\/useLiveData';$/m);
});

// ---- The broker's progress -----------------------------------------------------------------------------------------

test('the pill listens where the broker publishes, and only while a cut is on its way', () => {
  const queue = readFileSync(join(lab, 'LiveUiAutoApplyQueue.java'), 'utf8');
  assert.ok(queue.includes(`static final String TOPIC = "${HOT_RELOAD_TOPIC}";`));
  assert.equal(HOT_RELOAD_TOPIC, 'liveui.applying');
  assert.deepEqual(parseHotReload({state: 'applying', turn: 't1', path: 'src/livehome/LiveHomeRoot.tsx', cuts: 0}),
    {state: 'applying', turn: 't1', path: 'src/livehome/LiveHomeRoot.tsx'});
  assert.equal(showsPill(parseHotReload({state: 'applying'})), true);
  for (const state of ['live', 'done']) assert.equal(showsPill(parseHotReload({state})), false, state);
  for (const odd of [null, undefined, 'applying', 3, [], {}, {state: 'streaming'}, {state: 'APPLYING'}]) assert.deepEqual(parseHotReload(odd), IDLE, String(odd));
  assert.equal(parseHotReload({state: 'live', path: 'x'.repeat(241)}).path, null, 'an odd path is dropped');
  assert.equal(pillCopy.zh.updating, '正在热更新');
  assert.equal(pillCopy.en.updating, 'Updating…');
});

// ---- The transition across a hot cut -------------------------------------------------------------------------------

test('a cut leaves a marker; the next runtime animates layout changes only when it is fresh', () => {
  assert.match(install, /prepare: \(\) => \{ voiceHotCut\.arm\(\); hotCutState\.savePosition\(CUT_MARKER, cutMarker\(Date\.now\(\)\)\); \}/);
  assert.match(install, /abort: \(\) => \{ voiceHotCut\.disarm\(\); hotCutState\.savePosition\(CUT_MARKER, null\); \}/);
  assert.equal(CUT_MARKER, 'livehome-hotcut');
  const now = 1_800_000_000_000;
  assert.equal(cameFromCut(cutMarker(now - 400), now), true, 'a cut a moment ago');
  assert.equal(cameFromCut(cutMarker(now - MARKER_FRESH_MS - 1), now), false, 'a leftover marker (cold start later)');
  assert.equal(cameFromCut(cutMarker(now + 60_000), now), false, 'a marker from the future');
  for (const odd of [null, undefined, 1, 'x', {}, {at: 'now'}, {at: Number.NaN}]) assert.equal(cameFromCut(odd, now), false);
  assert.ok(SETTLE_MS >= 600 && SETTLE_MS <= 2000, 'a short settle window');
});

test('the transition is LayoutAnimation, generic, guarded for Android and never wraps the first frame', () => {
  assert.deepEqual(HOT_CUT_LAYOUT, {
    duration: 300,
    create: {type: 'easeInEaseOut', property: 'opacity'},
    update: {type: 'spring', springDamping: 0.85},
    delete: {type: 'easeInEaseOut', property: 'opacity'},
  });
  assert.match(hot, /LayoutAnimation\.configureNext\(HOT_CUT_LAYOUT/);
  // Old architecture only, where the switch exists; Fabric has it on and warns when it is called.
  assert.match(hot, /if \(Platform\.OS !== 'android' \|\| fabric \|\| typeof UIManager\.setLayoutAnimationEnabledExperimental !== 'function'\) return false;/);
  // Armed from the frame after the first one, until the settle window ends; the marker is used once.
  assert.match(hot, /if \(!cameFromCut\(marker, Date\.now\(\)\)\) return;\n {4}hotCutState\.savePosition\(CUT_MARKER, null\);/);
  assert.match(hot, /frame = requestAnimationFrame\(tick\);\n {4}return \(\) => cancelAnimationFrame\(frame\);/);
  assert.doesNotMatch(model, /from 'react|from "react/, 'the model stays pure');
});

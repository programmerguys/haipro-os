import assert from 'node:assert/strict';
import {existsSync, readFileSync, readdirSync} from 'node:fs';
import {dirname, join, relative, resolve} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import ts from 'typescript';
import {
  BREATH, ENTRANCE, IDLE, MAX_STREAM_BLOCKS, STREAM_PAGE_ID, STREAM_SNAPSHOT_SURFACE, STREAM_TOPIC, arrangeStreamBlocks, blockKey, hasUnseen,
  openingPage, parseStatus, placeholder, readMemory, rememberSeen, revealPlan, withStreamBoard, writeMemory,
} from './streamBlocks/streamModel.ts';
import {streamBlocks} from './streamBlocks/registry.ts';
import {arrangeSubpages, pageKey} from './subpages/subpageModel.ts';

const here = dirname(fileURLToPath(import.meta.url));
const app = resolve(here, '..', '..');
const read = file => readFileSync(join(here, file), 'utf8');
const root = read('LiveHomeRoot.tsx');
const host = read('streamBlocks/StreamingBlocksHost.tsx');
const kit = read('streamBlocks/kit.ts');
const registry = read('streamBlocks/registry.ts');
const model = read('streamBlocks/streamModel.ts');

const Card = () => null;
const block = (id, target = 'home', component = Card) => ({id, target, component});
const ids = list => list.map(b => b.id);

/** A hot-cut snapshot stand-in (src/native/hotCut.ts keeps it across reloads). */
function snapshot() {
  const saved = new Map();
  return {saved, savePosition: (id, value) => { saved.set(id, JSON.parse(JSON.stringify(value))); return true; }, restorePosition: id => saved.get(id) ?? null};
}

// ---- Factory: an empty board is no board ---------------------------------------------------------------------------

test('the registry ships empty, with the order line the broker reads back, and imports only a type', () => {
  assert.deepEqual(streamBlocks, []);
  assert.match(registry, /^\/\/ @stream-order:\nexport const streamBlocks: readonly StreamBlock\[\] = \[\];\n$/m);
  assert.deepEqual([...registry.matchAll(/^import .*$/gm)].map(m => m[0]), ["import type {StreamBlock} from './streamModel';"]);
  assert.deepEqual(arrangeStreamBlocks(streamBlocks), {blocks: [], skipped: []});
  // LiveHomeRoot adds the board page only while there are blocks: with none, the desktop is the stock one.
  assert.match(root, /const STREAM = arrangeStreamBlocks\(streamBlocks\);/);
  assert.match(root, /withStreamBoard\(liveSubpages, STREAM\.blocks\.length > 0\n {2}\? \{id: STREAM_PAGE_ID, title: streamBoardTitle\('zh'\), placement: 'after', component: StreamBoard\} : null\)\)/);
  assert.match(root, /\{STREAM\.blocks\.length === 0 \? <StreamingPrelude /);
});

test('the registry the broker writes is what LiveUiActions.renderStreamRegistry renders (shape kept in step)', () => {
  const java = readFileSync(join(app, '..', 'assistant', 'broker', 'org', 'agentos', 'lab', 'LiveUiActions.java'), 'utf8');
  assert.match(java, /static final String STREAM_DIR = "src\/livehome\/streamBlocks\/";/);
  assert.match(java, /static final String STREAM_ORDER = "\/\/ @stream-order:";/);
  assert.match(java, /\.append\("import type \{StreamBlock\} from '\.\/streamModel';\\n"\)/);
  assert.match(java, /append\("export const streamBlocks: readonly StreamBlock\[\] = \["\)/);
  const parser = readFileSync(join(app, '..', 'assistant', 'broker', 'org', 'agentos', 'lab', 'LiveUiStreamParser.java'), 'utf8');
  assert.match(parser, new RegExp(`MAX_BLOCKS_PER_TURN = ${MAX_STREAM_BLOCKS};`));
  const queue = readFileSync(join(app, '..', 'assistant', 'broker', 'org', 'agentos', 'lab', 'LiveUiStreamQueue.java'), 'utf8');
  assert.ok(queue.includes(`static final String TOPIC = "${STREAM_TOPIC}";`), 'the board listens where the lane publishes');
  // A registry with blocks, in the broker's exact format, is valid TypeScript.
  const rendered = "/**\n * x\n */\nimport type {StreamBlock} from './streamModel';\nimport Block0 from './blocks/hero';\nimport Block1 from './blocks/stats-card';\n\n"
    + "// @stream-order: hero@home stats-card@home\nexport const streamBlocks: readonly StreamBlock[] = [\n"
    + "  {id: 'hero', target: 'home', component: Block0},\n  {id: 'stats-card', target: 'home', component: Block1},\n];\n";
  const out = ts.transpileModule(rendered, {reportDiagnostics: true, compilerOptions: {jsx: ts.JsxEmit.Preserve, module: ts.ModuleKind.ESNext}});
  assert.deepEqual(out.diagnostics, []);
});

// ---- Registry order and stable keys -------------------------------------------------------------------------------

test('blocks keep registry order; a bad entry is skipped, never thrown', () => {
  const arranged = arrangeStreamBlocks([
    block('hero'), block('Bad'), block('stats'), block('hero'), block('lock', 'lock'), {id: 'nocomp', target: 'home'}, null,
    block('memo-card'), {id: 'obj', target: 'home', component: {$$typeof: Symbol.for('react.memo')}},
  ]);
  assert.deepEqual(ids(arranged.blocks), ['hero', 'stats', 'memo-card', 'obj']);
  assert.deepEqual(arranged.skipped.map(s => `${s.id}: ${s.reason}`), [
    'Bad: bad id', 'hero: duplicate id', 'lock: unknown target lock', 'nocomp: no component', 'null: not an entry',
  ]);
  assert.deepEqual(arrangeStreamBlocks(undefined), {blocks: [], skipped: []});
  const many = arrangeStreamBlocks(Array.from({length: MAX_STREAM_BLOCKS + 2}, (_, n) => block(`b${n}`)));
  assert.equal(many.blocks.length, MAX_STREAM_BLOCKS);
  assert.equal(many.skipped.length, 2);
});

test('a block is keyed by its id alone: replaced in place it keeps its key, so React keeps its slot', () => {
  const before = arrangeStreamBlocks([block('hero'), block('stats')]).blocks;
  const after = arrangeStreamBlocks([block('hero', 'home', () => 'v2'), block('stats'), block('list')]).blocks;
  assert.deepEqual(before.map(blockKey), ['stream:hero', 'stream:stats']);
  assert.deepEqual(after.map(blockKey).slice(0, 2), before.map(blockKey));
  // The host renders every block under that key, each in its own frame and error boundary.
  assert.match(host, /<StreamBlockFrame key=\{blockKey\(block\)\} enter=\{entering\.current\.has\(block\.id\)\}>\n {8}<StreamBlockBoundary id=\{block\.id\} language=\{language\}>/);
  assert.doesNotMatch(host, /key=\{(index|n|i)\}/);
});

// ---- Across hot cuts: seen blocks stay, new ones enter --------------------------------------------------------------

test('after each hot cut seen blocks are drawn at once in place; only new ones enter', () => {
  const snap = snapshot();
  // Cut 1: the first block of a stream enters like every later one.
  let memory = readMemory(snap);
  assert.deepEqual(revealPlan([block('hero')], memory), {settled: [], incoming: ['hero']});
  assert.ok(hasUnseen([block('hero')], memory));
  writeMemory(snap, rememberSeen(memory, ['hero']));
  // Cut 2: hero is settled (no entrance, no blank), stats enters.
  memory = readMemory(snap);
  assert.deepEqual(revealPlan([block('hero'), block('stats')], memory), {settled: ['hero'], incoming: ['stats']});
  writeMemory(snap, rememberSeen(memory, ['hero', 'stats']));
  // Cut 3: hero replaced in place, stats removed, list new.
  memory = readMemory(snap);
  assert.deepEqual(revealPlan([block('hero'), block('list')], memory), {settled: ['hero'], incoming: ['list']});
  writeMemory(snap, rememberSeen(memory, ['hero', 'list']));
  // stats was forgotten when it left: used again, it enters again.
  assert.deepEqual(revealPlan([block('hero'), block('list'), block('stats')], readMemory(snap)).incoming, ['stats']);
  assert.ok(!hasUnseen([block('hero'), block('list')], readMemory(snap)));
  assert.ok(snap.saved.has(STREAM_SNAPSHOT_SURFACE));
});

test('the snapshot is read defensively: garbage, a throwing port or no port is an empty memory', () => {
  const garbage = {savePosition: () => true, restorePosition: () => ({seen: ['ok', 7, 'BAD', 'ok'], page: 'x'.repeat(65)})};
  assert.deepEqual(readMemory(garbage), {seen: ['ok'], page: null});
  const throwing = {savePosition: () => { throw new Error('x'); }, restorePosition: () => { throw new Error('x'); }};
  assert.deepEqual(readMemory(throwing), {seen: [], page: null});
  assert.equal(writeMemory(throwing, {seen: ['a'], page: null}), false);
  assert.deepEqual(readMemory(null), {seen: [], page: null});
});

// ---- The broker's progress and the placeholder ------------------------------------------------------------------------

test('progress on liveui.stream is checked; a breathing placeholder holds a block that is still being written', () => {
  assert.deepEqual(parseStatus(null), IDLE);
  assert.deepEqual(parseStatus('streaming'), IDLE);
  assert.deepEqual(parseStatus({state: 'weird', pending: 'hero'}), {state: 'idle', pending: null, turn: null});
  assert.deepEqual(parseStatus({state: 'streaming', pending: 'BAD ID', turn: 't'}), {state: 'streaming', pending: null, turn: 't'});
  const streaming = parseStatus({state: 'streaming', pending: 'stats', turn: 't1'});
  // Before the first block: one placeholder; while a new block streams: one for it; a known id replaced: none.
  assert.deepEqual(placeholder(parseStatus({state: 'streaming', pending: null}), []), {id: 'first'});
  assert.deepEqual(placeholder(streaming, [block('hero')]), {id: 'stats'});
  assert.equal(placeholder(streaming, [block('hero'), block('stats')]), null);
  assert.equal(placeholder(parseStatus({state: 'done', pending: 'stats'}), []), null);
  assert.equal(placeholder(IDLE, []), null);
  assert.deepEqual(BREATH, {low: 0.35, high: 0.7, periodMs: 1600});
});

// ---- The board among the desktop's pages ------------------------------------------------------------------------------

test('the board is the first page right of the icons; the desktop reopens on it while a reply builds it', () => {
  const board = {id: STREAM_PAGE_ID, title: '实时界面', placement: 'after', component: Card};
  const flight = {id: 'flight', title: '航班', placement: 'after', component: Card};
  const brief = {id: 'brief', title: '简报', placement: 'before', component: Card};
  const order = arrangeSubpages(withStreamBoard([flight, brief], board));
  assert.deepEqual(order.pages.map(pageKey), ['subpage:brief', 'desktop', `subpage:${STREAM_PAGE_ID}`, 'subpage:flight']);
  assert.deepEqual(withStreamBoard([flight], null), [flight]);
  const at = order.pages.findIndex(p => pageKey(p) === `subpage:${STREAM_PAGE_ID}`);
  const empty = {seen: [], page: null};
  const streaming = parseStatus({state: 'streaming', pending: null});
  assert.equal(openingPage(order, [block('hero')], empty, IDLE), order.desktopIndex, 'stock: the icons');
  assert.equal(openingPage(order, [block('hero')], empty, streaming), at, 'a stream brought an unseen block: the board');
  assert.equal(openingPage(order, [block('hero')], {seen: ['hero'], page: null}, streaming), order.desktopIndex, 'nothing new: stay');
  assert.equal(openingPage(order, [block('hero')], {seen: ['hero'], page: `subpage:${STREAM_PAGE_ID}`}, IDLE), at, 'the user was on the board');
  assert.equal(openingPage(arrangeSubpages([flight]), [], empty, streaming), 0, 'no board: the icons');
});

// ---- Motion -------------------------------------------------------------------------------------------------------------

test('new blocks spring in (opacity 0→1, 14 dp up) on the native driver; the rest glide with LayoutAnimation', () => {
  assert.deepEqual(ENTRANCE, {fromY: 14, fromOpacity: 0, spring: {stiffness: 260, damping: 26, mass: 1}});
  assert.match(host, /Animated\.spring\(progress, \{toValue: 1, \.\.\.ENTRANCE\.spring, useNativeDriver: true\}\)/);
  assert.match(host, /outputRange: \[ENTRANCE\.fromOpacity, 1\]/);
  assert.match(host, /outputRange: \[ENTRANCE\.fromY, 0\]/);
  assert.match(host, /if \(Platform\.OS === 'android' && typeof UIManager\.setLayoutAnimationEnabledExperimental === 'function'\) \{\n {2}UIManager\.setLayoutAnimationEnabledExperimental\(true\);/);
  assert.match(host, /LayoutAnimation\.configureNext\(\{\n {8}duration: 320,/);
  assert.match(host, /update: \{type: LayoutAnimation\.Types\.spring, springDamping: 0\.82\}/);
  // Settled blocks are drawn in the first frame: the new ones join one frame later.
  assert.match(host, /useState<ReadonlySet<string>>\(\(\) => new Set\(plan\.settled\)\)/);
  assert.match(host, /const frame = requestAnimationFrame\(\(\) => \{/);
  assert.doesNotMatch(host, /useNativeDriver: false/);
});

// ---- Full reach for blocks, all of it in the base bundle -------------------------------------------------------------

/** Static value imports (not `import type`) reachable from the app's entry, resolved like Metro for relative paths. */
function reachable(entry) {
  const seen = new Set();
  const stack = [entry];
  const exts = ['.ts', '.tsx', '.js', '.jsx', '/index.ts', '/index.tsx', '/index.js'];
  while (stack.length > 0) {
    const file = stack.pop();
    if (seen.has(file)) continue;
    seen.add(file);
    const source = readFileSync(file, 'utf8');
    const specs = [
      ...[...source.matchAll(/^\s*import\s+(?!type\b)[^;]*?from\s+'(\.[^']+)'/gm)].map(m => m[1]),
      ...[...source.matchAll(/^\s*import\s+'(\.[^']+)'/gm)].map(m => m[1]),
      ...[...source.matchAll(/^\s*export\s+(?!type\b)[^;]*?from\s+'(\.[^']+)'/gm)].map(m => m[1]),
    ];
    for (const spec of specs) {
      const base = resolve(dirname(file), spec);
      const hit = [base, ...exts.map(e => base + e)].find(p => existsSync(p) && !p.endsWith('/') && readdirSafe(p));
      if (hit) stack.push(hit);
    }
  }
  return new Set([...seen].map(f => relative(app, f)));
}
function readdirSafe(p) { try { readdirSync(p); return false; } catch { return true; } }

test('useLiveData, the kit and the board are in the base bundle (reachable from index.ts), so a block never hits LIVE_UI_IMPORT_UNRESOLVED', () => {
  const base = reachable(join(app, 'index.ts'));
  for (const file of ['src/livehome/LiveHomeRoot.tsx', 'src/liveshell/useLiveData.ts', 'src/livehome/streamBlocks/kit.ts',
    'src/livehome/streamBlocks/StreamingBlocksHost.tsx', 'src/livehome/streamBlocks/registry.ts', 'src/livehome/streamBlocks/streamModel.ts',
    'src/livehome/HomeBridge.ts', 'src/liveshell/designTokens.ts', 'src/livehome/liveHomeTheme.ts']) {
    assert.ok(base.has(file), `${file} is in the base bundle`);
  }
  assert.match(root, /^import \{liveData\} from '\.\.\/liveshell\/useLiveData';$/m);
  assert.match(host, /^import \{useLiveData\} from '\.\.\/\.\.\/liveshell\/useLiveData';$/m);
  assert.match(host, /^import '\.\/kit';$/m);
});

test('the kit gives a block live data, real installed apps, the network and the design tokens', () => {
  assert.match(kit, /^export \{useLiveData, liveData\} from '\.\.\/\.\.\/liveshell\/useLiveData';$/m);
  assert.match(kit, /^export \{tokens\};$/m);
  assert.match(kit, /export function openApp\(packageName: string, activityName\?: string\): Promise<HomeResult> \{\n {2}return home\.launchApp\(packageName, activityName\);/);
  assert.match(read('HomeBridge.ts'), /launchApp/);
  // No sandbox: nothing in the board strips fetch or the bridge from a block.
  assert.doesNotMatch(host + kit, /fetch\s*=|delete globalThis|sandbox/i);
});

test('the streaming board is plain React Native: no new dependency, no native rebuild, no expo-router', () => {
  const dependencies = Object.keys(JSON.parse(readFileSync(join(app, 'package.json'), 'utf8')).dependencies);
  for (const [name, source] of [['StreamingBlocksHost.tsx', host], ['kit.ts', kit], ['registry.ts', registry], ['streamModel.ts', model]]) {
    for (const [, from] of source.matchAll(/from '([^'.][^']*)'/g)) assert.ok(dependencies.includes(from), `${name}: ${from}`);
    assert.doesNotMatch(source, /expo-router|shots\//, name);
  }
  // The pure model loads in node: type imports only.
  assert.ok([...model.matchAll(/^import .*$/gm)].every(m => m[0].startsWith('import type ')));
  // Every file of the folder is syntactically valid TS/TSX.
  for (const file of readdirSync(join(here, 'streamBlocks'))) {
    const out = ts.transpileModule(read(`streamBlocks/${file}`), {fileName: file, reportDiagnostics: true, compilerOptions: {jsx: ts.JsxEmit.Preserve}});
    assert.deepEqual(out.diagnostics, [], file);
  }
});

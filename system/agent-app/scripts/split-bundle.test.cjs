'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');
const {
  LAYER_BASE, SEGMENT_MASK, applySplitBundle, createStableModuleIdFactory, fnv1a32, layerOfModule, layerOfPath, linkCheck, moduleKey,
  wrapSerializer,
} = require('./split-bundle.cjs');
const {HERMES_FLAGS, hermescPath, parseArgs} = require('./build-split-hbc.cjs');
const {EDITS, applyEdit} = require('./bench-split-hbc.cjs');

const ROOT = '/work/agent-app';

test('module keys do not depend on the checkout, worktree or a symlinked node_modules', () => {
  assert.equal(moduleKey('/work/agent-app/node_modules/react/index.js', ROOT), 'node_modules/react/index.js');
  assert.equal(moduleKey('/elsewhere/haipro-os/system/agent-app/node_modules/react/index.js', ROOT), 'node_modules/react/index.js');
  assert.equal(moduleKey('/work/agent-app/node_modules/a/node_modules/b/x.js', ROOT), 'node_modules/a/node_modules/b/x.js');
  assert.equal(moduleKey('/work/agent-app/src/app/index.tsx', ROOT), 'src/app/index.tsx');
  assert.equal(moduleKey('/work/assistant/design-system/tokens.json', ROOT), '../assistant/design-system/tokens.json');
  assert.equal(moduleKey('\0shim:HMRClientProdShim.js', ROOT), '\0shim:HMRClientProdShim.js');
  assert.equal(moduleKey(undefined, ROOT), 'MODULE_NOT_FOUND');
});

test('fnv1a32 is the reference FNV-1a', () => {
  assert.equal(fnv1a32(''), 0x811c9dc5);
  assert.equal(fnv1a32('a'), 0xe40c292c);
  assert.equal(fnv1a32('foobar'), 0xbf9cf968);
});

test('ids are stable across builds and locations, and segmented so vendor and app never collide', () => {
  const paths = [
    '/work/agent-app/node_modules/react/index.js',
    '/work/agent-app/node_modules/react-native/index.js',
    '/work/agent-app/node_modules/react-native-reanimated/src/index.ts',
    '/work/agent-app/src/components/ReplyMenu.tsx',
    '/work/agent-app/index.ts',
  ];
  const a = createStableModuleIdFactory(ROOT)();
  const b = createStableModuleIdFactory('/other/clone/agent-app')();
  const idsA = paths.map(a);
  // Same file reached from another clone: same id for node_modules, same id for project-relative files.
  assert.deepEqual(paths.map((p) => b(p.replace('/work/agent-app', '/other/clone/agent-app'))), idsA);
  // Build order does not matter (no sequential numbering).
  const c = createStableModuleIdFactory(ROOT)();
  assert.deepEqual([...paths].reverse().map(c).reverse(), idsA);
  for (const [i, p] of paths.entries()) {
    const id = idsA[i];
    const vendor = p.includes('/node_modules/');
    assert.ok(vendor ? id < LAYER_BASE.app : id >= LAYER_BASE.app && id <= LAYER_BASE.app + SEGMENT_MASK, `${p} -> ${id}`);
    assert.ok(Number.isSafeInteger(id) && id < 2 ** 31, 'fits a Hermes small int');
  }
  assert.equal(new Set(idsA).size, idsA.length);
});

test('no collisions over thousands of realistic module paths, and a forced collision re-hashes deterministically', () => {
  const factory = createStableModuleIdFactory(ROOT)();
  const ids = new Set();
  for (let i = 0; i < 4000; i += 1) {
    const p = i % 4 ? `${ROOT}/node_modules/pkg${i % 97}/lib/file${i}.js` : `${ROOT}/src/feature${i % 13}/Thing${i}.tsx`;
    ids.add(factory(p));
  }
  assert.equal(ids.size, 4000);
  // A real in-segment collision (birthday search over fixed keys, so it is the same pair every run):
  // the later key moves to its '#1' re-hash, the move is reported, and it is reproducible.
  const seen = new Map();
  let pair = null;
  for (let i = 0; pair === null && i < 400_000; i += 1) {
    const key = `src/twin${i}.ts`;
    const slot = fnv1a32(key) & SEGMENT_MASK;
    if (seen.has(slot)) pair = [seen.get(slot), key];
    else seen.set(slot, key);
  }
  assert.ok(pair, 'a 30-bit collision exists among 400k keys');
  const collisions = [];
  const make = () => createStableModuleIdFactory(ROOT, {onCollision: (c) => collisions.push(c)})();
  const f1 = make();
  const first = f1(`${ROOT}/${pair[0]}`);
  const moved = f1(`${ROOT}/${pair[1]}`);
  assert.equal(first, LAYER_BASE.app + (fnv1a32(pair[0]) & SEGMENT_MASK));
  assert.notEqual(moved, first);
  assert.equal(moved, LAYER_BASE.app + (fnv1a32(`${pair[1]}#1`) & SEGMENT_MASK));
  assert.equal(collisions.length, 1);
  assert.equal(f1(`${ROOT}/${pair[1]}`), moved, 'memoised');
  const f2 = make();
  f2(`${ROOT}/${pair[0]}`);
  assert.equal(f2(`${ROOT}/${pair[1]}`), moved);
});

test('modules are layered: node_modules + bundler shims + prelude/polyfills -> vendor, first-party + run calls -> app', () => {
  const mod = (p, type = 'js/module') => ({path: p, output: [{type}]});
  assert.equal(layerOfPath(`${ROOT}/node_modules/react/index.js`), 'vendor');
  assert.equal(layerOfPath('\0shim:HMRClientProdShim.js'), 'vendor');
  assert.equal(layerOfPath(`${ROOT}/src/app?ctx=abc`), 'app');
  assert.equal(layerOfModule(mod('__prelude__', 'js/script/virtual')), 'vendor');
  assert.equal(layerOfModule(mod(`${ROOT}/node_modules/@react-native/js-polyfills/console.js`, 'js/script')), 'vendor');
  assert.equal(layerOfModule(mod(`require-${ROOT}/index.ts`, 'js/script/virtual')), 'app');
  assert.equal(layerOfModule(mod('source-url', 'js/script/virtual')), 'app');
  assert.equal(layerOfModule(mod(`${ROOT}/src/x.ts`)), 'app');
  assert.equal(layerOfModule(mod(`${ROOT}/node_modules/x/index.js`)), 'vendor');
});

function fakeGraph() {
  const m = (p, type = 'js/module', deps = []) => ({path: p, output: [{type}], dependencies: new Map(deps.map((d) => [d, {absolutePath: d}]))});
  const pre = [m('__prelude__', 'js/script/virtual'), m(`${ROOT}/node_modules/metro-runtime/require.js`, 'js/script')];
  const react = `${ROOT}/node_modules/react/index.js`;
  const entry = `${ROOT}/index.ts`;
  const comp = `${ROOT}/src/C.tsx`;
  const graph = {dependencies: new Map([[react, m(react)], [entry, m(entry, 'js/module', [comp, react])], [comp, m(comp, 'js/module', [react])]])};
  return {pre, graph, entry, react, comp};
}

test('the serializer wrapper emits only its layer and only the app layer runs anything', async () => {
  const {pre, graph, entry} = fakeGraph();
  const seen = {};
  const inner = async (entryPoint, preModules, g, options) => {
    seen.pre = preModules.length;
    seen.kept = [...preModules, ...g.dependencies.values()].filter(options.processModuleFilter).map((x) => x.path);
    seen.runModule = options.runModule;
    seen.runBefore = options.runBeforeMainModule;
    return 'code';
  };
  const factory = createStableModuleIdFactory(ROOT)();
  const options = {runModule: true, runBeforeMainModule: [`${ROOT}/node_modules/react-native/InitializeCore.js`], createModuleId: factory};
  assert.equal(await wrapSerializer(inner, 'vendor')(entry, pre, graph, {...options}), 'code');
  assert.deepEqual(seen, {pre: 2, kept: ['__prelude__', `${ROOT}/node_modules/metro-runtime/require.js`, `${ROOT}/node_modules/react/index.js`], runModule: false, runBefore: []});
  await wrapSerializer(inner, 'app')(entry, pre, graph, {...options});
  assert.deepEqual(seen.kept, [`${ROOT}/index.ts`, `${ROOT}/src/C.tsx`]);
  assert.equal(seen.pre, 0);
  assert.equal(seen.runModule, true);
  assert.throws(() => wrapSerializer(inner, 'both'), /vendor or app/);
});

test('applySplitBundle is a no-op without HAIPRO_SPLIT_LAYER and writes a linkable manifest with it', async () => {
  const untouched = {serializer: {customSerializer: () => 'x'}};
  assert.equal(applySplitBundle(untouched, {projectRoot: ROOT, env: {}}), untouched);
  assert.equal(untouched.serializer.createModuleIdFactory, undefined);

  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'split-test-'));
  try {
    const manifests = {};
    for (const layer of ['vendor', 'app']) {
      const config = {serializer: {customSerializer: async () => 'code'}};
      const out = path.join(dir, `${layer}.json`);
      applySplitBundle(config, {projectRoot: ROOT, env: {HAIPRO_SPLIT_LAYER: layer, HAIPRO_SPLIT_MODULES_OUT: out}});
      const {pre, graph, entry} = fakeGraph();
      const createModuleId = config.serializer.createModuleIdFactory();
      await config.serializer.customSerializer(entry, pre, graph, {runModule: true, runBeforeMainModule: [], createModuleId});
      manifests[layer] = JSON.parse(fs.readFileSync(out, 'utf8'));
    }
    assert.deepEqual(manifests.app.run.length, 1);
    const link = linkCheck(manifests.vendor, manifests.app);
    assert.equal(link.ok, true, link.errors.join('\n'));
    assert.equal(link.stats.appModules, 2);
    assert.equal(link.stats.vendorModules, 1);
  } finally {
    fs.rmSync(dir, {recursive: true, force: true});
  }
});

test('linkCheck catches undefined deps, duplicate ids, wrong segments and a vendor that runs code', () => {
  const v = {modules: [{key: 'node_modules/r.js', id: 5, layer: 'vendor', deps: []}], run: []};
  const a = {modules: [{key: 'src/x.ts', id: LAYER_BASE.app + 1, layer: 'app', deps: [5, 99]}], run: [LAYER_BASE.app + 1, 1234]};
  const result = linkCheck(v, a);
  assert.equal(result.ok, false);
  assert.ok(result.errors.some((e) => e.includes('undefined module 99')));
  assert.ok(result.errors.some((e) => e.includes('__r(1234)')));
  const dup = linkCheck({modules: [...v.modules, {key: 'node_modules/s.js', id: 5, layer: 'vendor', deps: []}], run: [7]},
    {modules: [{key: 'src/y.ts', id: 6, layer: 'app', deps: []}], run: []});
  assert.ok(dup.errors.some((e) => e.includes('defined twice')));
  assert.ok(dup.errors.some((e) => e.includes('in the vendor segment')));
  assert.ok(dup.errors.some((e) => e.includes('must not run')));
});

test('linkCheck refuses one module key under two ids across the layers', () => {
  const shared = 'node_modules/shared/index.js';
  const v = {modules: [{key: shared, id: 5, layer: 'vendor', deps: []}], run: []};
  const a = {modules: [{key: shared, id: LAYER_BASE.app + 9, layer: 'app', deps: [5]}], run: [LAYER_BASE.app + 9]};
  const result = linkCheck(v, a);
  assert.equal(result.ok, false);
  assert.ok(result.errors.some((e) => e.includes(`${shared} has id 5 in vendor and id ${LAYER_BASE.app + 9} in app`)), result.errors.join('\n'));
  // The same key with the same id in both manifests is still the "defined twice" error, not this one.
  const same = linkCheck(v, {modules: [{key: shared, id: 5, layer: 'vendor', deps: []}], run: []});
  assert.ok(same.errors.some((e) => e.includes('defined twice')));
  assert.ok(!same.errors.some((e) => e.includes('has id 5 in vendor and')));
});

test('build driver: arguments, the bundled hermesc and React Native\'s release flags', () => {
  assert.deepEqual(parseArgs(['--out', 'o', '--base', 'b', '--full']), {entry: 'index.ts', base: 'b', out: 'o', full: true});
  assert.throws(() => parseArgs([]), /--out/);
  assert.throws(() => parseArgs(['--out', 'o', '--wat']), /unknown/);
  assert.deepEqual(HERMES_FLAGS, ['-emit-binary', '-O', '-w']);
  assert.match(hermescPath(path.resolve(__dirname, '..'), 'darwin'), /hermesc\/osx-bin\/hermesc$/);
  assert.match(hermescPath(path.resolve(__dirname, '..'), 'linux'), /hermesc\/linux64-bin\/hermesc$/);
});

test('benchmark edits are real one-line edits of an existing file and are always restorable', () => {
  for (const edit of EDITS) {
    const file = path.resolve(__dirname, '..', edit.file);
    const before = fs.readFileSync(file, 'utf8');
    const restore = applyEdit(edit);
    try {
      const after = fs.readFileSync(file, 'utf8');
      assert.notEqual(after, before);
      assert.equal(after.split('\n').length, before.split('\n').length);
    } finally {
      restore();
    }
    assert.equal(fs.readFileSync(file, 'utf8'), before);
  }
});

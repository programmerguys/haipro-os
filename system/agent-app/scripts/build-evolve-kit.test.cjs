// SPDX-License-Identifier: Apache-2.0
'use strict';
const {Buffer} = require('node:buffer');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const {
  DEFAULT_FACTORY, buildKit, crc32, escapeKey, kitFiles, linkModule, moduleSource, parseArgs, parseModule, placeNewModule, rewrite, splitDefinition,
  writeKit, zipFiles,
} = require('./build-evolve-kit.cjs');
const {overlayTextCheck} = require('./build-split-hbc.cjs');

const FIXTURES = path.resolve(__dirname, '../../../flavors/haipro/tests/fixtures/liveos-hotpatch');
const read = (rel) => fs.readFileSync(path.join(FIXTURES, rel), 'utf8');
const vectors = JSON.parse(read('vectors.json'));
const table = () => new Map(Object.entries(JSON.parse(read('kit/linktable.json')).ids));

function linkEdits() {
  const ids = table();
  const placed = new Map();
  const overlay = {newModuleId: (key) => placed.get(key), newModuleOwner: (id) => [...placed].find(([, v]) => v === id)?.[0]};
  return vectors.edits.map((name) => {
    const linked = linkModule(read(`edits/${name}`), ids, overlay);
    if (linked.isNew) placed.set(linked.key, linked.id);
    return linked;
  });
}

test('the kit built from the fixture base is the committed golden kit, byte for byte (zip too)', () => {
  const built = buildKit({base: path.join(FIXTURES, 'base'), buildId: vectors.baseBuildId, generatedAtMs: 1796840000000});
  const files = kitFiles(built);
  for (const [name, data] of files) assert.equal(data.toString('utf8'), read(`kit/${name}`), name);
  assert.equal(files.length, fs.readdirSync(path.join(FIXTURES, 'kit/modules')).length + 2);
  assert.ok(zipFiles(files).equals(fs.readFileSync(path.join(FIXTURES, 'kit.zip'))), 'deterministic zip');
  const out = fs.mkdtempSync(path.join(os.tmpdir(), 'evolve-kit-'));
  writeKit(path.join(out, 'kit'), built);
  assert.equal(fs.readFileSync(path.join(out, 'kit/kit.json'), 'utf8'), read('kit/kit.json'));
});

test('round trip: every app.js module → kit source → linked back is the identical line', () => {
  const ids = table();
  const keyOfId = new Map([...ids].map(([k, v]) => [v, k]));
  const lines = read('base/app.js').split('\n').filter((l) => l.startsWith('__d('));
  assert.equal(lines.length, 7);
  for (const line of lines) {
    const {id} = splitDefinition(line);
    const {source} = moduleSource(keyOfId.get(id), line, keyOfId);
    assert.equal(linkModule(source, ids).definition, line);
  }
  // r(d[N]) inside a string, template text, comment or regex stays as it is; code is inverted.
  const app = read('kit/modules/src%2FApp.tsx.module.js');
  assert.match(app, /o='r\(d\[0\]\) is text'/);
  assert.match(app, /\$\{r\("\.\.\/assistant\/design-system\/tokens\.json"\)\.label\} r\(d\[1\]\) \$\{`in \$\{n\.x\}`\}/);
  assert.match(app, /p=\/r\(d\[0\]\)x\/\.source/);
  assert.match(app, /\/\*r\(d\[1\]\) in a comment\*\//);
  assert.match(read('kit/modules/src%2Flazy.ts.module.js'), /\(d\["src\/minusone\/Feed\.tsx"\],d\.paths\)/);
  assert.match(read('kit/modules/src%2Funused.ts.module.js'), /^\/\/ @factory function\(g,r,_i,a,m,e,d\)\n\/\/ @deps \["node_modules\/react\/index\.js",/m);
});

test('the kit refuses to ship a module that would not link back (self-check)', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'evolve-kit-bad-'));
  for (const name of ['vendor.modules.json', 'app.modules.json', 'vendor.hbc', 'app.hbc']) fs.copyFileSync(path.join(FIXTURES, 'base', name), path.join(dir, name));
  // A string-literal require in code cannot come out of Metro; if it did, linking would rewrite it.
  const appJs = read('base/app.js').replace('e.v=t.version', 'e.v=r("node_modules/react/index.js").version');
  fs.writeFileSync(path.join(dir, 'app.js'), appJs);
  assert.throws(() => buildKit({base: dir, buildId: 'x1'}), /KIT_ROUND_TRIP: src\/unused\.ts/);
  fs.writeFileSync(path.join(dir, 'app.js'), read('base/app.js').split('\n').slice(1).join('\n'));
  assert.throws(() => buildKit({base: dir, buildId: 'x1'}), /KIT_LINE_MISSING: index\.ts/);
});

test('golden link: the JavaScript linker gives exactly the definitions MicroLinker.java is held to', () => {
  const expected = JSON.parse(read('expected/linked.json'));
  const linked = linkEdits();
  assert.deepEqual(linked.map(({key, id, isNew, depIds, definition}) => ({key, id, isNew, depIds, definition})), expected);
  const multi = linked.find((m) => m.key === 'src/App.tsx').definition;
  assert.ok(!/\n/.test(multi), 'one line');
  assert.ok(multi.includes("'r(\"src/never-linked.ts\") stays text'"), 'string not linked');
  assert.ok(multi.includes('\u2028'), 'newlines kept as U+2028');
});

test('DoD ①: the overlay passes overlayTextCheck against the full app layer it stands for', () => {
  const linked = linkEdits();
  const overlay = read('expected/overlay.hbc');
  assert.equal(overlay, [...linked].sort((a, b) => (a.key < b.key ? -1 : 1)).map((m) => `${m.definition}\n`).join(''));
  const base = read('base/app.js');
  const byId = new Map(linked.map((m) => [m.id, m.definition]));
  const full = base.split('\n').map((line) => (line.startsWith('__d(') && byId.has(splitDefinition(line).id) ? byId.get(splitDefinition(line).id) : line));
  for (const m of linked) if (m.isNew) full.unshift(m.definition);
  assert.equal(overlayTextCheck(overlay, full.join('\n'), linked.length, base), null);
  // Ids and dependency ids: an edited module keeps its base id and resolves deps to the base's ids.
  const ids = table();
  for (const m of linked) {
    if (!m.isNew) assert.equal(m.id, ids.get(m.key));
    m.depKeys.forEach((key, n) => assert.equal(m.depIds[n], ids.get(key) ?? linked.find((x) => x.key === key).id));
  }
});

test('the linked overlay runs: U+2028 ends comments, ASI holds, template text keeps its newline', () => {
  const overlay = read('expected/overlay.hbc');
  const ids = table();
  const registry = new Map();
  const sandbox = {
    __d: (factory, id, deps) => { if (!registry.has(id)) registry.set(id, {factory, deps}); },
  };
  vm.runInNewContext(overlay, sandbox);
  const stubs = new Map([
    [ids.get('node_modules/react/index.js'), {createElement: (type, props, child) => ({type, props, child}), a: 8}],
    [ids.get('node_modules/react-native/index.js'), {View: 'View'}],
    [ids.get('../assistant/design-system/tokens.json'), {label: 'tokens'}],
  ]);
  const cache = new Map();
  const req = (id) => {
    if (stubs.has(id)) return stubs.get(id);
    if (cache.has(id)) return cache.get(id).exports;
    const def = registry.get(id);
    assert.ok(def, `module ${id} defined`);
    const module = {exports: {}};
    cache.set(id, module);
    def.factory({}, req, req, req, module, module.exports, def.deps);
    return module.exports;
  };
  const app = req(ids.get('src/App.tsx'));
  const out = app.default();
  // App (multi-line edit) → Feed (colour edit) → View; Badge (new module) got the template text with its newline.
  assert.equal(out.type, 'View');
  assert.equal(JSON.stringify(out.props), JSON.stringify({style: {color: '#FF5A1F'}})); // objects from the vm realm
  const badge = req(ids.get('src/minusone/Badge.tsx') ?? JSON.parse(read('expected/linked.json')).find((m) => m.key === 'src/minusone/Badge.tsx').id);
  assert.deepEqual(badge.Badge('line one\nline two tokens'), {type: 'Text', props: null, child: 'line one\nline two tokens'});
  let seen = null;
  const spy = {...stubs.get(ids.get('node_modules/react/index.js')), createElement: (type, props, child) => { if (type === 'Text') seen = child; return {type, props, child}; }};
  stubs.set(ids.get('node_modules/react/index.js'), spy);
  cache.clear();
  req(ids.get('src/App.tsx')).default();
  assert.equal(seen, 'line one\nline two tokens', 'template text kept its newline; the // comment ended at U+2028');
});

test('rejections: same codes as MicroLinker.java', () => {
  const ids = table();
  for (const r of vectors.rejects) assert.throws(() => linkModule(r.source, ids), (e) => e.code === r.code, r.name);
  // A property named like the factory parameter, or r("…") inside a regex class, is not a link.
  assert.deepEqual(linkModule('// @module src/nodeps.ts\nvar q=x.r("src/missing.ts"),w=/[r("src\\/missing.ts")]/;\n', ids).depIds, []);
});

test('path-hash ids and the Mac collision rule', () => {
  for (const v of vectors.pathHash) {
    const vendor = v.key.startsWith('node_modules/');
    const id = placeNewModule(v.key, () => undefined);
    if (!vendor) assert.equal(id, v.id, v.key);
  }
  const owners = new Map(Object.entries(vectors.collision.taken).map(([k, id]) => [id, k]));
  assert.equal(placeNewModule(vectors.collision.key, (id) => owners.get(id)), vectors.collision.expectId);
});

test('module header parsing, escaping and the scanner on its own', () => {
  assert.equal(parseModule('// @module a.ts\n// @factory function(g, _r, i, a, m, e, d)\nx\n').factory, 'function(g,_r,i,a,m,e,d)');
  assert.equal(parseModule('// @module a.ts\nx').factory, DEFAULT_FACTORY);
  assert.equal(escapeKey('src/a b/路.tsx'), 'src%2Fa%20b%2F%E8%B7%AF.tsx');
  const inverted = rewrite('r(d[0]);a++/r(d[0])/1;x=/r(d[0])/;`${r(d[0])}`', {require: 'r', depMap: 'd', mode: 'invert', invertKey: () => 'k.js'});
  assert.equal(inverted.code, 'r("k.js");a++/r("k.js")/1;x=/r(d[0])/;`${r("k.js")}`');
});

test('crc32, zip layout and arguments', () => {
  assert.equal(crc32(Buffer.from('123456789')), 0xcbf43926);
  const zip = zipFiles([['kit.json', Buffer.from('{}')]]);
  assert.equal(zip.readUInt32LE(0), 0x04034b50);
  assert.equal(zip.readUInt32LE(zip.length - 22), 0x06054b50);
  assert.throws(() => parseArgs(['--base', 'x']), /required/);
  assert.equal(parseArgs(['link', '--kit', 'k', 'a.module.js']).files[0], 'a.module.js');
});

// HAIPRO_REAL_BASE=<build-split-hbc --out dir> [HAIPRO_REAL_OVERLAY=<--overlay-from build>/overlay.js]
test('real split build (optional): every module round-trips; Mac overlay lines link identically', {skip: !process.env.HAIPRO_REAL_BASE}, () => {
  const base = process.env.HAIPRO_REAL_BASE;
  const t0 = process.hrtime.bigint();
  const built = buildKit({base, buildId: 'real-base'});
  const ms = Number(process.hrtime.bigint() - t0) / 1e6;
  assert.ok(built.kit.modules > 0);
  console.log(`real base: ${built.kit.modules} modules round-tripped, link table ${Object.keys(built.linktable.ids).length} ids, ${ms.toFixed(0)} ms`);
  if (!process.env.HAIPRO_REAL_OVERLAY) return;
  const ids = new Map(Object.entries(built.linktable.ids));
  const keyOfId = new Map([...ids].map(([k, v]) => [v, k]));
  const lines = fs.readFileSync(process.env.HAIPRO_REAL_OVERLAY, 'utf8').split('\n').filter((l) => l.startsWith('__d('));
  for (const line of lines) {
    const {id, depIds} = splitDefinition(line);
    const {source} = moduleSource(keyOfId.get(id), line, keyOfId);
    const linked = linkModule(source, ids);
    assert.equal(linked.definition, line, keyOfId.get(id));
    assert.equal(linked.id, id);
    assert.deepEqual(new Set(linked.depIds), new Set(depIds));
  }
  console.log(`real Mac overlay: ${lines.length} module(s) → kit source → MicroLinker form identical (id, dep ids, bytes)`);
});

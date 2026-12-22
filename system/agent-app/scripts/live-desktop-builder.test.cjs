// SPDX-License-Identifier: Apache-2.0
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {test} = require('node:test');
const vm = require('node:vm');
const swc = require('@swc/core');
const {KEY, transform, verifiedOverlay, linkCjs, createDesktopBuilder} = require('./live-desktop-builder.cjs');
const {moduleHash, LAYER_BASE} = require('./split-bundle.cjs');

// Dependency order is deliberately different from both import order and module IDs.
const indexes = new Map([['react-native', 0], ['react/jsx-runtime', 1], ['react', 2]]);
const entry = {key: KEY, id: LAYER_BASE.app + 45, deps: [93, 7, 36], layer: 'app'};
const source = `import React, {useMemo, useState} from 'react';
import type {DesktopProps} from './desktopContract';
import {Text, Pressable, StyleSheet} from 'react-native';
type Data = {amount?: number};
const styles = StyleSheet.create({label: {color: '#332211'}});
export default function Split({data, saveData}: DesktopProps) {
  const [people, setPeople] = useState<number>(4);
  const amount = (data as Data).amount ?? 0;
  const share = useMemo(() => amount / people, [amount, people]);
  return <Pressable onPress={() => {
      setPeople(n => n + 1);
      saveData({share, people});
    }}>
    <Text style={styles.label}>每人🎵 {share}</Text>
    <Text>{"require('not-a-dependency')"}</Text>
  </Pressable>;
}`;

// Executes this file's own fixed fixtures only. No file or model output is evaluated.
function runFixture(code) {
  const generated = transform(swc, code, entry, indexes);
  let definition;
  const context = {__d: (...args) => { definition = args; }};
  vm.runInNewContext(generated.line, context, {timeout: 2000, contextCodeGeneration: {strings: false, wasm: false}});
  const [factory, id, deps] = definition;
  assert.equal(id, entry.id);
  assert.deepEqual([...deps], entry.deps);
  const jsx = (type, props) => ({type, props});
  let state;
  const imports = new Map([
    [93, {Text: 'Text', Pressable: 'Pressable', StyleSheet: {create: s => s}}],
    [7, {jsx, jsxs: jsx}],
    [36, {
      useMemo: fn => fn(),
      useState(initial) {
        state ??= initial;
        return [state, update => { state = update(state); }];
      },
    }],
  ]);
  const loaded = [];
  const mod = {exports: {}};
  const requireById = n => {
    assert.ok(imports.has(n), 'request must point to a known Metro module');
    loaded.push(n);
    return imports.get(n);
  };
  factory({}, requireById, null, null, mod, mod.exports, deps);
  assert.deepEqual([...new Set(loaded)].sort(), [...entry.deps].sort());
  let saved;
  const render = amount => mod.exports.default({data: {amount}, saveData: value => { saved = {...value}; }});
  return {render, saved: () => saved, ...generated};
}

test('real SWC compiles hooks, TS-only imports, app data, JSX, callbacks and literal lookalikes', () => {
  const app = runFixture(source);
  assert.equal(app.line.includes('\n'), false);
  assert.doesNotMatch(app.line, /desktopContract|DesktopProps/);
  const view = app.render(259);
  assert.equal(view.type, 'Pressable');
  const [label, literal] = view.props.children;
  assert.deepEqual([...label.props.children], ['每人🎵 ', 64.75]);
  assert.equal(label.props.style.color, '#332211');
  assert.equal(literal.props.children, "require('not-a-dependency')");
  assert.equal(app.saved(), undefined);
  view.props.onPress();
  assert.deepEqual(app.saved(), {share: 64.75, people: 4});
  assert.equal(app.render(250).props.children[0].props.children[1], 50);
  assert.equal(app.render(undefined).props.children[0].props.children[1], 0);
});

test('style, numeric and arithmetic edits independently alter the executable leaf and its hash', () => {
  const original = transform(swc, source, entry, indexes);
  assert.deepEqual(transform(swc, source, entry, indexes), original);
  const hashes = new Set([original.hash]);
  for (const [before, after, share, color] of [
    ['#332211', '#efefef', 64.75, '#efefef'],
    ['(4)', '(7)', 37, '#332211'],
    ['amount / people', 'Math.ceil(amount / people)', 65, '#332211'],
  ]) {
    const edit = runFixture(source.replace(before, after));
    hashes.add(edit.hash);
    const label = edit.render(259).props.children[0];
    assert.equal(label.props.style.color, color);
    assert.equal(label.props.children[1], share);
  }
  assert.equal(hashes.size, 4);
  const reordered = transform(swc, source, {...entry, deps: [7, 93, 36]}, indexes);
  assert.notEqual(reordered.hash, original.hash);
});

test('the linker preserves UTF-8 spans and excludes comments, strings and fake dependency text', () => {
  const prefix = 'const s = "亮色🎨 require(\'ghost\')"; /* require("blocked") */\n';
  const code = prefix + "const a=require('react'), tag='中文', b=require('react-native');";
  assert.equal(linkCjs(swc, code, new Map([['react', 1],['react-native', 0]])),
    prefix + "const a=require(__liveDeps[1]), tag='中文', b=require(__liveDeps[0]);");
  assert.throws(() => linkCjs(swc, prefix, new Map([['ghost', 0]])), /graph-changed/);
});

test('missing, extra, dynamic or invalid dependencies cannot silently enter the graph', () => {
  assert.throws(() => transform(swc, "import 'unknown-provider';\n" + source, entry, indexes), /graph-changed/);
  assert.throws(() => transform(swc, source.replaceAll('react-native', 'other-app'), entry, indexes), /graph-changed/);
  assert.throws(() => transform(swc, source, entry, new Map([...indexes,['react-native-svg', 3]])), /graph-changed/);
  for (const call of ['require(key)', 'require()', 'require("react", "other")', 'require(...xs)']) {
    assert.throws(() => linkCjs(swc, call, indexes), /dynamic-require/);
  }
  for (const expr of ['import("elsewhere")', 'let r = require;', 'const magic = __liveDeps[0];']) {
    assert.throws(() => linkCjs(swc,expr,indexes), /unexpected-binding/);
  }
  assert.throws(() => transform(swc, 'export default function Broken( {', entry, indexes));
});

test('verifies the Metro envelope against both code and dependencies before accepting a seed', () => {
  const {line,hash} = transform(swc, source, entry, indexes);
  const manifest = {modules: [{...entry,hash}], overlay: [KEY]};
  const suffix = ',' + entry.id + ',' + JSON.stringify(entry.deps) + ');';
  assert.ok(line.endsWith(suffix));
  const naked = line.slice(0,-suffix.length) + ');';
  assert.equal(moduleHash({output:[{type:'js/module', data:{code:naked}}]}, entry.deps),hash);
  assert.equal(verifiedOverlay(manifest, line + '\n').get(KEY), line);
  assert.throws(() => verifiedOverlay(manifest, line.replace('#332211','#111111')), /invalid-seed-hash/);
  assert.throws(() => verifiedOverlay({...manifest,modules:[{...entry,hash:'bad'}]}, line), /invalid-seed-hash/);
  assert.throws(() => verifiedOverlay(manifest, line.replace(suffix, ',' + entry.id + ',[93,7];);')), /invalid-seed-module/);
  assert.throws(() => verifiedOverlay(manifest, line.replace(suffix, ',' + entry.id + ',[93,7]);')), /invalid-seed-deps/);
  assert.throws(() => verifiedOverlay(manifest, line + '\n' + line), /invalid-seed-module/);
  assert.throws(() => verifiedOverlay(manifest, ''), /incomplete-seed/);
});

test('resident build keeps another overlay edit, produces Hermes bytecode and rejects source drift', t => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'live-compiler-fixture-'));
  t.after(() => fs.rmSync(tmp, {recursive: true, force: true}));
  const appRoot = path.join(tmp, 'app');
  const baseDir = path.join(tmp, 'base');
  const seedDir = path.join(tmp, 'seed');
  const leaf = path.join(appRoot, KEY);
  for (const dir of [baseDir, seedDir, path.dirname(leaf)]) fs.mkdirSync(dir, {recursive:true});
  fs.symlinkSync(path.resolve(__dirname, '../node_modules'), path.join(appRoot,'node_modules'), 'dir');
  const writeJson = (dir, name, value) => fs.writeFileSync(path.join(dir,name), JSON.stringify(value));
  writeJson(appRoot,'package.json',{name:'live-compiler-fixture',private:true});
  fs.writeFileSync(leaf, source);
  const digest = 'fixture-vendor';
  const vendor = ['node_modules/react-native/index.js','node_modules/react/jsx-runtime.js','node_modules/react/index.js']
    .map((key, i) => ({key, id: entry.deps[i], deps: [], layer: 'vendor', hash: 'test-only-' + i}));
  writeJson(baseDir,'vendor.modules.json',{vendorDigest:digest,modules:vendor});
  const other = {key:'src/second.js', id: LAYER_BASE.app + 12, layer: 'app', deps: []};
  const otherFile = path.join(appRoot,other.key);
  fs.writeFileSync(otherFile,'export default 20;');
  const second = '__d(function(g,r,i,a,m,e,d){m.exports=20;});';
  const secondHash = moduleHash({output:[{type:'js/module',data:{code:second}}]}, []);
  const secondLine = second.slice(0,-2) + ',' + other.id + ',[]);';
  const first = {...entry,hash:transform(swc,source,entry,indexes).hash};
  writeJson(baseDir,'app.modules.json',{
    vendorDigest:digest,modules:[first,{...other,hash:'previous-version'}],
  });
  // GeneratedDesktop is present in the base but initially absent from the overlay.
  writeJson(seedDir,'app.modules.json',{
    vendorDigest:digest,modules:[first,{...other,hash:secondHash}],overlay:[other.key],
  });
  fs.writeFileSync(path.join(seedDir,'overlay.js'),secondLine);
  const proof = {mode:'overlay',overlay:{baseTextChecked:true,ok:true},link:{ok:true},base:baseDir};
  writeJson(seedDir,'build-info.json',{...proof,overlay:{baseTextChecked:false,ok:true}});
  assert.throws(() => createDesktopBuilder({appRoot,baseDir,seedDir}), /unverified-seed/);
  writeJson(seedDir,'build-info.json',proof);
  const builder = createDesktopBuilder({appRoot,baseDir,seedDir});
  try {
    for (const color of ['#111111','#ff88dd']) {
      const next = source.replace('#332211', color);
      assert.throws(() => builder.build(next), /source-drift/);
      fs.writeFileSync(leaf,next);
      const result = builder.build(next);
      assert.equal(result.modules, 2);
      const expected = transform(swc,next,entry,indexes);
      assert.equal(result.hash,expected.hash);
      assert.ok(fs.statSync(result.filename).size > 0);
      assert.equal(fs.readFileSync(path.join(path.dirname(result.filename),'overlay.js'),'utf8'),
        [secondLine, expected.line].join('\n'));
    }
    fs.appendFileSync(otherFile,'\n// stale');
    assert.throws(() => builder.validate(), /stale-graph/);
  } finally {
    builder.close();
  }
});

test('the livekit export has a real Metro dependency slot; deep imports never alias it', () => {
  const imports = new Map([...indexes, ['../livekit', 3]]);
  const input = "import {Metric} from '../livekit';\n" + source.replace('<Text style=', '<Metric value={share}/><Text style=');
  const generated = transform(swc, input, {...entry, deps:[...entry.deps,LAYER_BASE.app+99]}, imports);
  assert.match(generated.line, /require\(__liveDeps\[3\]\)/);
  assert.throws(() => transform(swc,input.replace('../livekit','../livekit/core'),entry,imports), /graph-changed/);
});

test('a JSX checkpoint preserves seeded IDs even when the current view has no React hooks', () => {
  const next = transform(swc, "import {View} from 'react-native'; export default function Desktop(){return <View/>}", entry, indexes);
  assert.match(next.line, /require\(__liveDeps\[1\]\)/);
  assert.match(next.line, /require\(__liveDeps\[0\]\)/);
  assert.doesNotMatch(next.line, /require\(__liveDeps\[2\]\)/);
  assert.ok(next.line.endsWith(JSON.stringify(entry.deps)+');'));
  assert.throws(() => transform(swc,source,entry,new Map([...indexes,['react',1]])),/graph-changed/);
});

'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {createRequire} = require('node:module');
const root = path.resolve(__dirname, '../../../../agent-app');
const load = createRequire(path.join(root, 'package.json'));
const ts = load('typescript');
const {inferCollections} = require('./infer-collections.cjs');

const sample = `export function usePage(){
  const ids = ['a', 'b'];
  const initial = {a: 3, b: 5};
  const spare = {a: 1, b: 2};
  const bucket = {};
  ids.forEach(id => {bucket[id] = initial[id] - spare[id]});
  const rows = [];
  ids.forEach(k => {
    const qty = bucket[k];
    if(qty > 0) rows.push({id: k, count: qty});
    else rows.push({id: k, count: -qty});
  });
  return {rows};
}`;
const emit = code => ts.transpileModule(code, {fileName:'Widget.tsx', compilerOptions:{
  target:ts.ScriptTarget.ES2020, jsx:ts.JsxEmit.React, module:ts.ModuleKind.CommonJS,
}}).outputText;

test('a complete pass establishes present keys only at the subsequent read', async () => {
  const {compileNative} = await import('../../../../agent-app/scripts/live-mdx.mjs');
  const check = load('./scripts/live-check-worker.cjs').createChecker(root);
  const opts = {desktop:true, review:true};
  const mdx = sample + '\n\n<View><Pressable onPress={props.openAllApps}><Text>{ui.rows.length}</Text></Pressable></View>';
  const input = compileNative('home', mdx);
  const {code} = inferCollections(input, ts);
  assert.match(check(input, opts), /TS7053/);
  assert.equal(check(code, opts), null);
  assert.equal(emit(input), emit(code));
  assert.match(code, /Partial<Record<\(typeof ids\)\[number\], number>>/);
  assert.match(code, /bucket\[k\]!/);
  assert.match(code, /count: number/);
  assert.deepEqual(inferCollections(code, ts), {code, fixes:[]});
  assert.match(check(code.replace('a: 3, b: 5', 'a: 3'), opts), /TS7053/);
  assert.match(check(code.replace('count: qty', "count: 'bad'"), opts), /TS2322/);
});

test('conditional, async, escaped, shadowed, deleted or unknown values retain diagnostics', () => {
  for (const input of [
    sample.replace('bucket[id] =', 'if (id === "a") bucket[id] ='),
    sample.replace('id =>', 'async id =>'),
    sample.replace('bucket[id] =', 'bucket[other] ='),
    sample.replace('bucket[k]', 'bucket[other]'),
    sample.replace('initial[id] - spare[id]', 'unknownValue'),
    sample.replace('const rows', 'const alias = bucket; const rows'),
    sample.replace('const rows', 'const alias = {bucket}; const rows'),
    sample.replace('const rows', 'delete bucket.a; const rows'),
    sample.replace('const rows', 'interfere(); const rows'),
    sample.replace('const rows', 'ids.pop(); const rows'),
    sample.replace('const qty', 'k = "a"; const qty'),
    sample.replace('const qty', 'const bucket = {}; const qty'),
    sample.replace("'b'", "'__proto__'"),
  ]) {
    const result = inferCollections(input, ts);
    assert.doesNotMatch(result.code, /bucket\[k\]!|Partial<Record/);
    assert.equal(emit(input), emit(result.code));
  }
});

test('read-only list and a filtered subset retain the literal key type without manufacturing keys',async()=>{
  const src='export function usePage(){const list=["x","y"];const values={x:10,y:11};list.forEach(k=>{values[k]++});const filtered=values.x>0?list:list.filter(k=>k==="y");filtered.forEach(k=>{values[k]--});const data=list.map(k=>values[k]);return {data}}';
  const out=inferCollections(src,ts);
  assert.match(out.code,/as const/);
  assert.equal(emit(out.code),emit(src));
  assert.deepEqual(inferCollections(src.replace('return {data}', 'list.push("z");return {data}'),ts).fixes,[]);
});

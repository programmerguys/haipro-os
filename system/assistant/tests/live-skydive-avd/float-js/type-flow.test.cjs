'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const {createRequire} = require('node:module');
const root = path.resolve(__dirname, '../../../../agent-app');
const load = createRequire(path.join(root, 'package.json'));
const ts = load('typescript');
const {inferFlow} = require('./type-flow.cjs');
const emit = code => ts.transpileModule(code, {fileName:'Widget.tsx', compilerOptions:{
  target:ts.ScriptTarget.ES2020, jsx:ts.JsxEmit.React, module:ts.ModuleKind.CommonJS,
}}).outputText;

test('rechecks destructured helper results and guarded sparse reads with unchanged JS', () => {
  const input = `export function usePage(){
    const decode = (text) => {
      const [x, y] = text.split(',').map(Number);
      return {x, y};
    };
    function label(a, b) {
      const names = {0: "none", "-1": "negative"};
      return names[a] ?? String(b);
    }
    const {x, y} = decode("2,3");
    return {result: label(x + 1, y)};
  }`;
  const {code} = inferFlow(input, ts);
  assert.match(code, /\(text: string\)/);
  assert.match(code, /label\(a: number, b: number\)/);
  assert.match(code, /readonly \[key: number\]: string \| undefined/);
  assert.equal(emit(code), emit(input));
  assert.deepEqual(inferFlow(code, ts), {code, fixes:[]});
});

test('unproved calls, aliases, conflicting argument types and shadowed names stay untouched', () => {
  for (const use of [
    'f(missing)', 'f()', 'f(...[1])', 'f(1); f("a")', 'f(1); return {f}',
    'f(1); const alias=f', 'f(1); f(null)', 'function g(f: Function){ f(1) }',
    'f(1); f(unknownValue as unknown)', 'f(1); f(flag ? "a" : 1)',
  ]) {
    const code = 'function usePage(){ const f=x=>x; ' + use + ' }';
    assert.deepEqual(inferFlow(code, ts), {code, fixes:[]}, use);
  }
});

test('only isolated, numeric, string-valued, fallback-protected lookups qualify', () => {
  const base = 'function usePage(k:number){const m={1:"ok"}; return m[k] || "missing"}';
  for (const code of [
    base.replace('k:number', 'k:string'), base.replace('k:number', 'k:unknown'),
    base.replace('1:', '"01":'), base.replace('1:', '[1]:'), base.replace('1:', '...other,1:'),
    base.replace('"ok"', 'true'), base.replace(' || "missing"', ''),
    base.replace('return', 'm[k]="x";return'), base.replace('return', 'const other=m;return'),
    base.replace('return', 'delete m[k];return'), base.replace('return', 'send({m});return'),
  ]) assert.deepEqual(inferFlow(code, ts), {code, fixes:[]}, code);
});


test('single bare arrow parameter only gains required parentheses after erasure', () => {
  const input = "function usePage(){ const f = x => x.length; return f('x') }";
  assert.equal(emit(inferFlow(input, ts).code), emit(input.replace('x =>', '(x) =>')));
});

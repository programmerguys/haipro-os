// SPDX-License-Identifier: Apache-2.0
'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {createHash} = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const {valid, restore, overlays, audit} = require('./check-candidate-types.cjs');
const hash = s => createHash('sha256').update(s).digest('hex');
const source = 'one\r\ntwo\r\nthree';
const good = {
  path: 'src/qaAudit/Example.tsx', baseline: hash(source), effective: hash('zero\none\r\nthree'),
  againstFactory: ['--- \n', '+++ \n', '@@ -0,0 +1 @@\n', '+zero\n', '@@ -2 +2,0 @@\n', '-two\r\n'],
};
function added(name, text) {
  return {path: 'src/qaAudit/' + name, baseline: null, effective: hash(text),
    againstFactory: ['--- \n', '+++ \n', '@@ -0,0 +1 @@\n', '+' + text]};
}

test('exact insertion and deletion preserve untouched CRLF, Unicode and end-of-file', () => {
  assert.equal(restore(source, good), 'zero\none\r\nthree');
  const row = added('Fresh.ts', 'export const name = "月亮";');
  assert.equal(restore(null, row), 'export const name = "月亮";');
});

test('reject wrong base, tampered digest, moved lines, injected paths and ambiguous coordinates', () => {
  for (const delta of [{baseline: null}, {effective: hash('wrong')}, {againstFactory: [
    '--- /tmp/file\n', ...good.againstFactory.slice(1)]}, ...['+zero\n+more\n', '-oops\n', '@@ -2 +1 @@\n'].map(bad => ({
      againstFactory: good.againstFactory.map((line, i) => i === 5 ? bad : line),
    }))]) assert.throws(() => restore(source, {...good, ...delta}));
  assert.throws(() => restore(source + '!', good));
});

test('only isolated source files, no aliasing or command inputs', () => {
  for (const name of ['src/../fake.ts', '/src/file.ts', 'src/cmd:run.ts', 'src/a.ts\0', 'src/a.d.ts',
    'src\\x.ts', 'src/module.test.ts', 'src/node_modules/t.ts', 'src/path.x.js', 'src/android/old.ts'])
    assert.equal(valid(name), false);
  const row = added('Fresh.ts', 'export {};');
  assert.throws(() => overlays([row, {...row, path: 'src/qaAudit/fresh.ts'}]));
  assert.throws(() => overlays([]));
  assert.throws(() => restore(null, added('Blob.ts', 'a'.repeat(512 * 1024 + 1))));
});

test('uses the actual checkout tsconfig, resolves virtual imports and never evaluates candidates', () => {
  const dir = path.resolve(__dirname, '../../../../system/agent-app/src/qaAudit');
  assert.equal(fs.existsSync(dir), false);
  assert.throws(() => audit([{...added('Skipped.ts', 'export {};'), effective: hash('// @ts-nocheck\nexport {};'),
    againstFactory: ['--- \n', '+++ \n', '@@ -0,0 +1,2 @@\n', '+// @ts-nocheck\n', '+export {};']}]));
  const dep = added('Model.ts', 'export const item = { title: "one" };');
  const src = 'import {item} from "./Model"; const ready = item.title; throw Error("private-sentinel");';
  assert.equal(audit([dep, added('Consumer.tsx', src)]).clean, true);
  const result = audit([dep, added('Consumer.tsx', src.replace('item.title', 'item.unsupported'))]);
  assert.equal(result.clean, false);
  assert.deepEqual(result.diagnostics.map(d => d.code), ['TS2339']);
  assert.equal(result.diagnostics[0].file, 'src/qaAudit/Consumer.tsx');
  assert.equal(result.diagnostics[0].line, 1);
  assert(!/private-sentinel|unsupported/.test(JSON.stringify(result)));
  assert.equal(fs.existsSync(dir), false);
});

// SPDX-License-Identifier: Apache-2.0
// Recover two archived, device-authored callbacks without executing either one.
const assert = require('node:assert/strict');
const path = require('node:path');
const root = path.resolve(__dirname, '../../../../..');
const ts = require(path.join(root, 'system/agent-app/node_modules/typescript'));
const source = (revision, file) => require(path.join(root, 'evidence/live-os/autonomy/dev3', revision, file + '.json'));

function extract(revision) {
  const evidence = source(revision, 'source');
  assert.equal(evidence.insertOnly, true);
  const lines = evidence.deviceDiff.slice(3);
  assert.ok(lines.length && lines.every(l => l.startsWith('+')));
  const text = 'const view = <>' + lines.map(l => l.slice(1)).join('') + '</>;';
  const sf = ts.createSourceFile('record.tsx', text, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  assert.equal(sf.parseDiagnostics.length, 0);
  const blocks = [];
  function collect(node) {
    if (ts.isJsxAttribute(node) && node.name.getText(sf) === 'onPress') {
      const callback = node.initializer.expression;
      assert.ok(ts.isArrowFunction(callback) && ts.isBlock(callback.body) && !callback.modifiers?.length);
      assert.equal(callback.parameters.length, 0);
      blocks.push(callback.body.getText(sf));
    }
    ts.forEachChild(node, collect);
  }
  collect(sf);
  assert.equal(blocks.length, 1);
  return blocks[0];
}

process.stdout.write(JSON.stringify({
  request: ['checked','focus'].map(rev => source(rev,'turn').input).join('\n'),
  current: extract('focus'), earlier: extract('checked')
}));

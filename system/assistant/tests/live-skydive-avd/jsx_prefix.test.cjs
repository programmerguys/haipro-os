// SPDX-License-Identifier: Apache-2.0
'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {spawnSync} = require('node:child_process');
const {closePrefix} = require('./jsx_prefix.cjs');
const ts = require('../../../agent-app/node_modules/typescript');
const start = `
import { View, Text } from 'react-native';
import type { DesktopProps } from './desktopContract';
export default function Desktop(props: DesktopProps) {
  const data = props.data;
  return `;

function verify(prefix, suffix) {
  const before = start + prefix;
  const result = closePrefix(before);
  assert.equal(result, before + suffix + ';\n}\n');
  const file = ts.createSourceFile('test.tsx', result, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  assert.deepEqual(file.parseDiagnostics, []);
}

test('close all open ancestors and return parentheses from the inside out', () => {
  verify('<Canvas><Ink>10:20</Ink>', '</Canvas>');
  verify('(<Canvas><Stack><Now/>', '</Stack></Canvas>)');
  verify('((\n<Canvas>\n  <Stack> <Now />\n\t', '</Stack></Canvas>))');
  verify('<Canvas><View><Text>汉字</Text></View>', '</Canvas>');
  verify('<Canvas><Text>hi</Text><View/>', '</Canvas>');
  verify('(<Canvas/>', ')');
  verify('<Canvas></Canvas>', '');
});

test('nested fragments, member tags, type arguments, hyphenated and Unicode names', () => {
  verify('(<><props.Card><props.Shortcut id="any.app" />', '</props.Card></>)');
  verify('<Canvas><><Tile/></>', '</Canvas>');
  verify('<><><Row/><props.Shortcut/>', '</></>');
  verify('<UI.Sheet.Stack<string>><Now/>', '</UI.Sheet.Stack>');
  verify('<my-tile><标题><Now/>', '</标题></my-tile>');
});

test('ignore delimiters in expressions, JSX comments, attributes, callbacks and strings', () => {
  verify('<A title=">/"><B title={"</A>"}><C onPress={() => { const t = "=> [{}]"; }}/>','</B></A>');
  verify('(<View>{/* </View> */}<Text>{String(a > b)}</Text>', '</View>)');
  verify('<View><Row>{[1,2].map(x => <Cell value={x} />)}</Row>', '</View>');
  verify('<View><Text>{`</Canvas> [${x}]`}</Text>', '</View>');
});

test('reject partial syntax and invalid boundaries without repairing broken source', () => {
  for (const tail of [
    '', '<Canvas>', '(<><Stack>', '<Canvas><Stack/>hello', '<Canvas><Stack/>hello>',
    '<Canvas><Row></Other>', '<Canvas><Row/></Canvas></bad>', '<Canvas><Row/></',
    '<Stack title="<Text/>', '<Stack value={<Text/>', '(<Stack><Tile label={a >',
    '(<Stack>{foo && <Pressable/>', '<Canvas>{items.map(x => <Tile/>',
    '<Canvas><Text>abc</Text>{/* comment */}', '(<A/><B/>', '<A/>);}', 'a ? <A/> : <B/>',
    '() => <Item/>', '<View>\0<Icon/>', '(<Canvas><Item a={1 + }/>'
  ]) assert.equal(closePrefix(start+tail),null,tail);
  for (const invalid of [
    null,42,undefined,'','<Now/>',start.replace('Desktop(', 'Other(')+'<Now/>',
    start.replace('export default ','')+'<Now/>',
    start.replace('const data','const =')+'<Now/>',
    start+'\n<Canvas><Now/>',
    start+'<Now/>; }\nfunction another() { return (<List><Row/>'
  ]) assert.equal(closePrefix(invalid),null,invalid);
});

test('CLI writes only completed source, never evaluates inputs or echoes failures', () => {
  const cli=require.resolve('./jsx_prefix.cjs');
  function run(input) {
    const result=spawnSync(process.execPath,[cli],{input,encoding:'utf8',timeout:9000});
    assert.equal(result.status,0);
    assert.equal(result.stderr,'');
    return result.stdout;
  }
  const valid='throw Error("NEVER EXECUTE");\n'+start+'(<Page><Text>🌏 首屏</Text>';
  assert.equal(run(valid),closePrefix(valid));
  assert.equal(run(start+'<Bad secret="not logged"/>broken>'),'');
  assert.equal(run(Buffer.concat([Buffer.from([0xff]),Buffer.from(valid)])),'');
});

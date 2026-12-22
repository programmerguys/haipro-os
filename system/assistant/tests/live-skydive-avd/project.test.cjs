// SPDX-License-Identifier: Apache-2.0
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {spawnSync} = require('node:child_process');
const ts = require('../../../agent-app/node_modules/typescript');
const {worker} = require('./project.cjs');

const sample = `import {Text, View} from "react-native";
import {Metric, Label, Canvas, Focus} from "../livekit";
import type {DesktopProps} from "./desktopContract";
export default function Desktop(props: DesktopProps) {
  const n = 500;
  return (<Canvas top={props.topInset} bottom={props.bottomInset}>
    <View><Label>One</Label>
      <Metric value={n} size={34} tone="ink" />
      <Text>
        第二行
      </Text>
      <Metric value={n + 1} color="#CB3678"/>
      <Label>{n}</Label>
      {n > 0 && <Label>Conditional</Label>}
      {[0].map(v => <Label key={v}>Mapped</Label>)}
    </View>
    <Focus open={false} onClose={() => props.openAllApps()}>
      <Label>Hidden</Label><Metric value={0} />
    </Focus>
  </Canvas>);
}`;

function prepare(base = sample) {
  const handle = worker();
  const result = handle({base});
  return {...result, patch: candidate => handle({candidate}).patch};
}

test('one slot per visible leaf, preserving dynamic values and original fallbacks', () => {
  const {source, count, patch} = prepare();
  assert.equal(count, 4);
  assert.equal(ts.createSourceFile('preview.tsx', source, ts.ScriptTarget.Latest, true).parseDiagnostics.length, 0);
  assert.match(source, /__liveVisual\?\.\[0\]\?\.text \?\? "One"/);
  assert.match(source, /__liveVisual\?\.\[1\]\?\.size \?\? 34/);
  assert.match(source, /__liveVisual\?\.\[2\]\?\.text \?\? "第二行"/);
  assert.match(source, /__liveVisual\?\.\[3\]\?\.color \?\? "#CB3678"/);
  assert.equal(source.slice(source.indexOf('<Focus')), sample.slice(sample.indexOf('<Focus')));
  assert.deepEqual(patch(sample.replace('One', '两项').replace('size={34}', 'color="#123b8E" size={52}')
    .replace('第二行','你好').replace('#CB3678','#112299')),
    {'0':{text:'两项'},'1':{color:'#123b8E',size:52},'2':{text:'你好'},'3':{color:'#112299'}});
  // Each candidate still refers to the original source, never the previous proposed edit.
  assert.deepEqual(patch(sample.replace('size={34}', 'size={46}')), {'1': {size:46}});
  assert.deepEqual(patch(sample.replace('n + 1}', 'n + 1} size={48}')), {'3': {size:48}});
});

test('unrelated edit, conditional, expression, action, new prop or hidden content invalidates the entire patch', () => {
  const {patch} = prepare();
  const draft = sample.replace('One', 'Changed');
  for (const [original, change] of [
    ['500','999'], ['{n}', '{n + 1}'], ['tone="ink"', 'tone="accent"'],
    ['Mapped', 'Forbidden'], ['Hidden', 'Other'], ['Conditional','New'],
    ['Changed','{readValue()}'], ['Changed','<Text>Other</Text>'],
    ['<View>', '<View onTouchStart={start}>'], ['<View>', '<View {...props}>'],
    ['<Metric ', '<Metric onPress={run} '], ['<Metric ', '<Metric {...x} '],
    ['<Metric ', '<Metric color={sideEffect()} '], ['<Metric ', '<Metric color="#ff00aa" color="#123456" '],
    ['<Metric ', '<Metric style={{opacity:1}} '], ['<Metric ', '<Metric key="abc" '],
    ['<Metric ', '<Other '], ['<Label>', '<Label children="unexpected">'],
    ['<Label>', '<Label __preview={{}} >'], ['<Text>', '<Text>\n more words'],
    ['<Label>', '<Label>\n &copy;'], ['size={34}', 'size={8+8}'], ['size={34}', 'size={n}'],
    ['size={34}', 'size={1}'], ['size={34}', 'size={1024}'], ['size={34}', ''],
    [' color="#CB3678"', ''], ['#CB3678', 'rgb(1,2,3)'], ['#CB3678','#fff'],
    ['#CB3678', '#334455FF'], ['#CB3678', 'not-a-color'],
    ['Changed', 'x'.repeat(161)], ['Changed','control\u202e'], ['Changed', 'a\0b'],
    ['Changed', '{globalThis.testWrite=42}'], ['DesktopProps)', 'DesktopProps, extra: string)'],
  ]) {
    const edited = draft.replace(original,change);
    assert.notEqual(edited,draft,original);
    assert.equal(patch(edited), null, change);
  }
  assert.equal(globalThis.testWrite, undefined);
  assert.equal(patch(draft+'\nvoid 0;'), null);
  assert.equal(patch(draft.slice(0,-3)), null);
  assert.equal(patch(sample), null);
});

test('same literal on two nodes is unambiguous, including renamed imports', () => {
  const base = sample.replace('Metric, Label','Metric as Price, Label').replaceAll('<Metric ', '<Price ')
    .replace('Focus}', 'Focus as Detail}').replace('<Focus ', '<Detail ').replace('</Focus>', '</Detail>')
    .replace('<Label>One</Label>','<Label>One</Label><Label>One</Label>');
  const {patch, count} = prepare(base);
  assert.equal(count, 5);
  assert.deepEqual(patch(base.replace('One</Label><Label>One', 'One</Label><Label>Two')), {1: {text:'Two'}});
  assert.deepEqual(patch(base.replace('tone="ink"', 'tone="ink" color={\'#fF0022\'}')), {2: {color:'#fF0022'}});
  assert.equal(patch(base.replace('Hidden','Other')), null);
});

test('local declarations cannot impersonate an imported component, including aliases', () => {
  const alias = sample.replace('Metric, Label','Metric as Price, Label').replaceAll('<Metric ', '<Price ');
  for (const base of [
    sample.replace('const n', 'const Metric = () => null; const n'),
    sample.replace('const n', 'function Label() { return null; } const n'),
    sample.replace('const n', 'class Text {} const n'),
    sample.replace('const n', 'const {x: {local: View}} = obj; const n'),
    sample.replace('const n', 'const [Metric] = list; const n'),
    sample.replace('props: DesktopProps', 'Canvas: DesktopProps'),
    sample.replace('const n', 'const render = (Metric) => Metric; const n'),
    alias.replace('const n', 'const Price = Label; const n'),
  ]) {
    const p = prepare(base);
    assert.equal(p.count, 0);
    assert.equal(p.source, base);
    assert.equal(p.patch(base.replace('One','Two')), null);
  }
  const property = sample.replace('const n', 'const names = {Metric: 1}; const n');
  assert.equal(prepare(property).count, 4);
});

test('only the exact original source asks the host to reset an existing preview', () => {
  const handle = worker();
  const edit = sample.replace('One', 'Two');
  assert.deepEqual(handle({candidate:sample}), {patch:null});
  handle({base:sample});
  assert.deepEqual(handle({candidate:edit}), {patch:{0:{text:'Two'}}});
  assert.deepEqual(handle({candidate:sample + ' '}), {patch:null});
  assert.deepEqual(handle({candidate:sample.replace('500','100')}), {patch:null});
  assert.deepEqual(handle({candidate:sample}), {patch:null,reset:true});
  handle({base:edit});
  assert.deepEqual(handle({candidate:sample}), {patch:{0:{text:'One'}}});
  assert.deepEqual(handle({candidate:edit}), {patch:null,reset:true});
});

test('unsupported and malformed baselines have no slots; a replacement base revokes the old mapping', () => {
  const handle = worker();
  assert.deepEqual(handle({candidate:sample}),{patch:null});
  assert.equal(handle({base:sample}).count,4);
  for (const base of [sample.replace('Desktop(', 'Page('), sample.replace('props: DesktopProps','{topInset}: DesktopProps'),
    sample.replace('return (', 'return null; return ('), sample.replace('const n', 'const __liveVisual'),
    sample.replace('500', 'props.__preview'), sample.slice(0,-4), '']) {
    assert.deepEqual(handle({base}),{source:base,count:0});
    assert.deepEqual(handle({candidate:sample.replace('One','Other')}),{patch:null});
  }
});

test('worker emits one JSON line per request and never executes candidate code', () => {
  const input = [
    JSON.stringify({base:sample}), '{bad', JSON.stringify({candidate: sample + '\nprocess.exit(82)'}),
    JSON.stringify({candidate:sample.replace('One','Two')}), JSON.stringify({candidate:sample}),
  ].join('\n');
  const proc = spawnSync(process.execPath,[require.resolve('./project.cjs')],{encoding:'utf8',input,timeout:10000});
  assert.equal(proc.status, 0, proc.stderr);
  const output = proc.stdout.trim().split('\n').map(s=>JSON.parse(s));
  assert.equal(output[0].count,4);
  assert.deepEqual(output.slice(1),[{patch:null},{patch:null},{patch:{0:{text:'Two'}}},{patch:null,reset:true}]);
});

const fixture = process.env.LIVEOS_QA_FIXTURE;
test('real emulator baseline passes original preflight, and only the changed overview color projects',
  {skip: !fixture && 'Set LIVEOS_QA_FIXTURE to the local skydive-loop directory'}, () => {
    const base = fs.readFileSync(path.join(fixture,'base/ready.tsx'),'utf8');
    const candidate = fs.readFileSync(path.join(fixture,'live-rtc-04/01/ready.tsx'),'utf8');
    const {source, count, patch} = prepare(base);
    assert.equal(count, 2);
    const root = path.resolve(__dirname, '../../../agent-app');
    const check = require('../../../agent-app/scripts/live-check-worker.cjs').createChecker(root);
    assert.equal(check(source), null);
    assert.deepEqual(patch(candidate), {1:{color:'#7878FF'}});
    assert.equal(patch(candidate.replace('size={76}','size={81}')), null);
});

test('ignore indentation only in JSX whitespace, keep meaningful text and code', () => {
  const handle = worker();
  handle({base: sample});
  const next = sample.replace('>One<', '>Now<').replace('      <Metric', '  <Metric');
  assert.deepEqual(handle({candidate: next}).patch, {0: {text:'Now'}});
  assert.equal(handle({candidate: next.replace('const n = 500', 'const n = 501')}).patch, null);
  assert.equal(handle({candidate: next.replace('</Label>\n  <Metric', '</Label> <Metric')}).patch, null);
});

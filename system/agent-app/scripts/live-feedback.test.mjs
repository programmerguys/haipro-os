// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

const script = fileURLToPath(new URL('./live-feedback.mjs', import.meta.url));
const desktop = `import {Canvas, Bars as PrivateAlias} from '../livekit';
import type {DesktopProps} from './desktopContract';
export default function Home(p:DesktopProps) {
  return <Canvas top={p.topInset} bottom={p.bottomInset}>
    <PrivateAlias values={[1,2]} onSelect={()=>p.openAllApps()}/>
  </Canvas>;
}`;
const setup = `import {Pressable, Text, StyleSheet} from 'react-native';
import type {OnboardProps} from './contract';
export default function Start({enter}: OnboardProps) {
  return <Pressable onPress={enter}><Text>进入</Text></Pressable>;
}`;
const request = (source, home = true, question = false) => JSON.stringify({source, desktop: home, question});

test('serial JSONL checks changed sources, keeps rejections private and closes without a response', () => {
  const normalizable = setup.replace('<Pressable ', '<Pressable style={{...StyleSheet.absoluteFillObject}} ');
  const normalized = normalizable.replace('absoluteFillObject', 'absoluteFill');
  const lowContrast = normalizable.replace('<Text>', "<Text style={{color:'#121212',backgroundColor:'#111111'}}>");
  const photo = 'data:image/jpeg;base64,/9j/AAAAAAAAAAAAAAAA/9k=';
  /** @type {[string, RegExp | null, string?][]} */
  const cases = [
    ['{PrivateMalformed', /JSON/],
    ['null', /source/],
    [JSON.stringify({source: setup, desktop: 'false', question: false}), /布尔/],
    [request('界'.repeat(180000)), /512 KiB/],
    [request(desktop, true, true), /桌面不需要/],
    [request(desktop), null],
    [request(desktop.replace('values=', 'PrivateProp=')), /TS2322.*Bars.*values.*onSelect/],
    [request(desktop.replace('Canvas,', 'Canvas, PrivateImport,')), /TS2305.*livekit.*Canvas/],
    [request(desktop.replace('values={[1,2]}', '')), /TS2741.*Bars.*values/],
    [request(desktop + '\nconst PrivateAnswer: number = "' + photo + '";'), /TS2322/],
    [request(desktop.replace('export default', 'export')), /默认导出/],
    [request(desktop + '\nthrow new Error("PrivateExecution");'), null],
    [request('fetch("PrivateUrl");\n' + desktop), null],
    [request(setup, false), null],
    [request(setup, false, true), /lastAnswer/],
    [request(normalizable, false), null, normalized],
    [request(normalizable + '\nconst privateValue: number = false;', false), /TS2322/],
    [request(lowContrast, false), /难以区分/],
    [request(normalized, false), null],
    [request(desktop.replace('1,2', '3,4')), null],
  ];
  const input = [...cases.map(([line]) => line), '{"close":true}', 'ignored', ''].join('\r\n');
  const result = spawnSync(process.execPath, [script], {input, encoding: 'utf8', timeout: 60000});
  assert.equal(result.status, 0);
  assert.equal(result.stderr, '');
  assert.doesNotMatch(result.stdout, /private|data:image|AAAA|\.tsx|\/Users/i);
  const responses = result.stdout.trimEnd().split('\n').map(line => JSON.parse(line));
  assert.equal(responses.length, cases.length);
  for (const [i, {ms, ...reply}] of responses.entries()) {
    assert.ok(Number.isFinite(ms) && ms >= 0);
    const [, error, prepared] = cases[i];
    if (error) assert.match(reply.issue, error);
    assert.deepEqual(reply, {
      ok: !error, issue: error ? reply.issue : '', ...(prepared ? {prepared} : {}),
    }, 'case ' + i);
  }
});

test('feedback groups a multiline kit invocation without leaking source', () => {
  const bad = desktop.replace('<PrivateAlias values={[1,2]} onSelect={()=>p.openAllApps()}/>',
    '<PrivateAlias\n      values={[1,2]}\n      secretFlag="private-attr"\n      onSelect={()=>p.openAllApps()}\n    />');
  const proc = spawnSync(process.execPath,[script],{input: request(bad)+'\n',encoding:'utf8'});
  assert.equal(proc.status, 0);
  const msg = JSON.parse(proc.stdout);
  assert.equal(msg.ok, false);
  assert.match(msg.issue, /\[jsx:\d+-\d+\]/);
  assert.doesNotMatch(msg.issue, /PrivateAlias|secretFlag|private-attr/);
});

import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import path from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

import {check} from './onboard-check.mjs';

const introduction = [
  "import React from 'react';",
  "import {Image, Pressable, Text} from 'react-native';",
  "import type {OnboardProps} from './contract';",
].join('\n');
const done = [
  introduction,
  'export default function Onboard({enter}: OnboardProps) {',
  '  return <Pressable onPress={enter}><Text>进入桌面</Text></Pressable>;',
  '}',
].join('\n');

test('mounts an enter-only completion page against the real contract', () => {
  assert.equal(check(done), null);
  assert.match(check(done, {question: true}), /lastAnswer/);
});

test('allows inline media, photo attribution, ordinary text and explicit answers', () => {
  const source = [
    introduction,
    "const photo = 'data:image/jpeg;base64,/9j/AAAAAAAAAAAAAAAA/9k=';",
    'export default function Onboard({enter, save, state}: OnboardProps) {',
    '  const choose = () => save({...state, lastAnswer: {question: "看什么", answer: "fetch"}});',
    '  return <><Image source={{uri: photo}}/><Pressable onPress={choose}><Text>fetch</Text></Pressable>',
    '    <Pressable onPress={() => enter()}><Text>进入桌面</Text></Pressable></>;',
    '}',
    '// Photo credits (resized JPEG previews): [{"source":"https://commons.wikimedia.org/wiki/File:example.jpg"}]',
  ].join('\n');
  assert.equal(check(source, {question: true}), null);
});

test('setup can request OS permissions or open system settings with the real API', () => {
  const code = 'import {Linking,PermissionsAndroid} from "react-native";\n' +
    done.replace('onPress={enter}', 'onPress={async () => {await PermissionsAndroid.check(PermissionsAndroid.PERMISSIONS.CAMERA); await Linking.openSettings(); enter();}}');
  assert.equal(check(code),null);
  assert.match(check(code.replace('openSettings()', 'notAvailable()')), /TS2339/);
});

test('reject missing modules, invalid contracts and disabled type checks', () => {
  for (const code of [
    'import {x} from "does-not-exist";', 'import {bindOnboard} from "./contract";', 'export * from "./elsewhere";',
    '// @ts-nocheck', '/// <reference path="other.ts" />',
  ]) {
    assert.ok(check(code + '\n' + done), code);
  }
  assert.ok(check(done.replace('onPress={enter}', 'onPress={() => {}}')));
  assert.ok(check(done.replace('import type', 'import')));
  assert.ok(check(done.repeat(4000)));
});

test('strict errors return only codes, positions and safe descriptions', () => {
  const error = check(done + '\nconst example: number = "private_answer"; function f(private_arg) {}');
  assert.match(error, /TS2322/);
  assert.match(error, /TS7006/);
  assert.doesNotMatch(error, /private|example|\.tsx|\/Users/);
  assert.match(check(done.replace('export default', 'export')), /默认导出/);
});

test('cli exits nonzero without disclosing the input path', () => {
  const script = fileURLToPath(new URL('./onboard-check.mjs', import.meta.url));
  const result = spawnSync(process.execPath, [script, path.join(path.dirname(script), 'private_missing.tsx')], {encoding: 'utf8'});
  assert.equal(result.status, 1);
  assert.equal(result.stdout, '');
  assert.match(result.stderr, /预检失败/);
  assert.doesNotMatch(result.stderr, /private|\.tsx|\/Users/);
});

const desktopHeader = introduction.replace('OnboardProps', 'DesktopProps').replace('./contract', './desktopContract');
const desktop = [
  desktopHeader,
  'export default function Today({apps, openApp, openAllApps}: DesktopProps) {',
  '  return <>{apps.map(a => <Pressable key={a.packageName} onPress={() => openApp(a.packageName)}>',
  '    <Text>{a.label}</Text></Pressable>)}<Pressable onPress={openAllApps}><Text>全部应用</Text></Pressable></>;',
  '}',
].join('\n');

test('desktop mounts a function of any name with real host props, without setup callbacks', () => {
  assert.equal(check(desktop, {desktop: true}), null);
  assert.equal(check(desktopHeader + '\nexport default (p: DesktopProps) => <Text>{p.apps.length}</Text>;', {desktop: true}), null);
  assert.equal(check([
    desktopHeader,
    'export default function Counter(_props: DesktopProps) {',
    '  const [n, setN] = React.useState(0);',
    '  return <Pressable onPress={() => setN(n+1)}><Text>{n}</Text></Pressable>;',
    '}',
  ].join('\n'), {desktop: true}), null);
});

test('desktop rejects static screens and wrong props', () => {
  for (const node of ['<Text>apps</Text>', '<Pressable onPress={() => {}}/>']) {
    assert.match(check(desktopHeader + '\nexport default ({apps}: DesktopProps) => ' + node + ';', {desktop: true}), /可互动/);
  }
  for (const source of [
    done, desktop.replace('import type', 'import'), desktop.replace('./desktopContract', '../livehome/desktopContract'),
    desktop.replace('DesktopProps', 'OnboardProps'),
  ]) {
    assert.ok(check(source, {desktop: true}));
  }
  assert.match(check(desktop.replace('openApp(a.packageName)', 'openApp(44)'), {desktop: true}), /TS2345/);
  assert.match(check(desktop.replace('export default', 'export'), {desktop: true}), /默认导出.*DesktopProps/);
  assert.ok(check(desktop));
});

test('review detects a dark label on a dark button and leaves dynamic colors to the host', () => {
  const screen = done.replace('Image, Pressable', 'Image, StyleSheet, Pressable')
    .replace('<Pressable ', '<Pressable style={styles.button} ')
    .replace('<Text>', '<Text style={styles.ink}>')
    + "\nconst styles=StyleSheet.create({button:{backgroundColor:'#252525'},ink:{color:'#161616'}});";
  assert.match(check(screen, {review:true}), /文字 #161616 与背景 #252525/);
  assert.equal(check(screen), null);
  assert.equal(check(screen.replace('#161616','#FAFAFA'), {review:true}), null);
  assert.equal(check(screen.replace("color:'#161616'", "color:Math.random() > .5 ? '#161616' : '#FFFFFF'"), {review:true}), null);
});

test('preparation supports RN absolute fill only for the imported style API and rechecks other errors', () => {
  const src = done.replace('Image, Pressable', 'Image, StyleSheet, Pressable')
    .replace('<Pressable ', '<Pressable style={{...StyleSheet.absoluteFillObject}} ');
  const output = [];
  const prepared = code => output.push(code);
  assert.match(check(src),/TS2551/);
  assert.equal(check(src, {prepared,review:true}), null);
  assert.deepEqual(output,[src.replace('absoluteFillObject','absoluteFill')]);
  assert.ok(check(src.replace('return <','const bad: number = false; return <'),{prepared}));
  assert.ok(check(src.replace('return <','const StyleSheet = {absoluteFill: {}}; return <'),{prepared}));
  assert.equal(output.length,1);
});

test('inline literal keys preserve their types, and an unknown key still fails', () => {
  const src = done.replace('  return', '  const metrics = {speed:1}; return')
    .replace('进入桌面',"{[{key:'speed'}].map(r => metrics[r.key])}");
  const writes = [];
  const prepared = code => writes.push(code);
  assert.match(check(src),/TS7053/);
  assert.equal(check(src,{prepared}), null);
  assert.equal(writes[0],src.replace("[{key:'speed'}]", "([{key:'speed'}] as const)"));
  assert.ok(check(src.replace('{speed:1}', '{other:1}'),{prepared}));
  assert.equal(writes.length,1);
});

test('an explicitly empty button is not rescued by a working sibling', () => {
  const src = "import React from 'react'; import {Pressable} from 'react-native'; import type {DesktopProps} from './desktopContract'; export default function Desktop(p:DesktopProps){return <><Pressable onPress={p.openAllApps}/><Pressable onPress={()=>{/* TODO */}}/></>}";
  assert.match(check(src,{desktop:true}),/点击事件为空/);
});

test('programs can compose the kit with checked types', () => {
  const desktop = "import React from 'react';import {Canvas,Bars} from '../livekit';import type {DesktopProps} from './desktopContract';export default function Desktop(p:DesktopProps){const [selected,select]=React.useState(0);return <Canvas top={p.topInset} bottom={p.bottomInset}><Bars values={[1,2]} selected={selected} onSelect={select}/></Canvas>}";
  assert.equal(check(desktop,{desktop:true}),null);
  assert.ok(check(desktop.replace('../livekit','../livekit/not-available'),{desktop:true}));
  assert.ok(check(desktop.replace('values={[1,2]}', 'values="invalid"'),{desktop:true}));
  const setup = "import {Label} from '../livekit';\n" + done.replace('<Text>', '<Label>').replace('</Text>', '</Label>');
  assert.equal(check(setup),null);
});

test('a Home program can access the OS and create any installed shortcut', () => {
  const program = desktopHeader + `
    import {Linking, NativeModules} from 'react-native';
    import {home} from './HomeBridge';
    export default (p: DesktopProps) => <>
      <p.Shortcut id={p.apps[0].packageName} />
      <Pressable onPress={() => { void home.listApps(); void Linking.openSettings(); void NativeModules; }} />
    </>;`;
  assert.equal(check(program, {desktop: true}), null);
  assert.equal(check(desktopHeader + '\nexport default (p: DesktopProps) => <p.Shortcut id="any.package" />;', {desktop:true}),null);
});

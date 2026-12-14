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

test('no arbitrary module graph, native calls, network or code loading', () => {
  for (const code of [
    'import "unapproved";', 'import {bindOnboard} from "./contract";', 'export * from "./elsewhere";',
    'import {NativeModules as modules} from "react-native";', 'import {Linking} from "react-native";',
    'import {SvgUri} from "react-native-svg";', 'import("other");', 'require("other");',
    'eval("foo")', 'new Function("foo");', 'fetch("foo");', 'globalThis["fetch"]("foo");',
    'const uri = "https://example.invalid";', 'const uri = "file:///example";', 'const uri = "livephoto:p1";',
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

test('desktop rejects static screens, wrong props and unsafe imports', () => {
  for (const node of ['<Text>apps</Text>', '<Pressable onPress={() => {}}/>']) {
    assert.match(check(desktopHeader + '\nexport default ({apps}: DesktopProps) => ' + node + ';', {desktop: true}), /可互动/);
  }
  for (const source of [
    done, desktop.replace('import type', 'import'), desktop.replace('./desktopContract', '../livehome/desktopContract'),
    desktop.replace('DesktopProps', 'OnboardProps'), 'import {Linking} from "react-native";\n' + desktop,
    'fetch("test");\n' + desktop, 'import("./HomeBridge");\n' + desktop,
  ]) {
    assert.ok(check(source, {desktop: true}));
  }
  assert.match(check(desktop.replace('openApp(a.packageName)', 'openApp(44)'), {desktop: true}), /TS2345/);
  assert.match(check(desktop.replace('export default', 'export'), {desktop: true}), /默认导出.*DesktopProps/);
  assert.ok(check(desktop));
});

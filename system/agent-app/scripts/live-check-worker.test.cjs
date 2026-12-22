// SPDX-License-Identifier: Apache-2.0
'use strict';

const assert = require('node:assert/strict');
const {execFileSync, spawnSync} = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {performance} = require('node:perf_hooks');
const {test} = require('node:test');
const {createChecker} = require('./live-check-worker.cjs');

const root = path.resolve(__dirname, '../../..');
const qa = path.join(root, 'out/live-onboard-qa');
const snapshot = path.join(qa, 'snapshot/system/agent-app');
const archive = '138dc3770';
const files = ['scripts/onboard-check.mjs', 'src/livehome/desktopContract.ts', 'src/liveonboard/contract.ts'];
const archived = spawnSync('git', ['cat-file', '-e', archive + ':system/agent-app/' + files[0]],
  {cwd: root, stdio: 'ignore'}).status === 0;
const local = [snapshot,path.resolve(__dirname,'..')].find(app => files.every(f => fs.existsSync(path.join(app, f))));
const unavailable = !archived && !local && 'Install the LiveOS test kit or fetch the onboarding archive';
const desktop = {desktop: true};
const question = {desktop: false, question: true};
const end = {desktop: false};
const setupSource = `import React from 'react';
import {Pressable, Text} from 'react-native';
import type {OnboardProps} from './contract';
export default function Welcome({enter}:OnboardProps) {
  return <Pressable onPress={enter}><Text>进入</Text></Pressable>;
}`;
const appSource = `import React from 'react';
import {Pressable,Text} from 'react-native';
import type {DesktopProps} from './desktopContract';
export default function Start({openApp}:DesktopProps) {
  return <Pressable onPress={()=>openApp("x")}><Text>打开</Text></Pressable>;
}`;

function fixture(t) {
  const tmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'live-check-worker-')));
  t.after(() => fs.rmSync(tmp, {recursive: true, force: true}));
  for (const file of files) {
    const dest = path.join(tmp, file);
    fs.mkdirSync(path.dirname(dest), {recursive: true});
    const source = archived
      ? execFileSync('git', ['show', archive + ':system/agent-app/' + file], {cwd: root})
      : fs.readFileSync(path.join(local, file));
    fs.writeFileSync(dest, source);
  }
  const modules = fs.existsSync(path.join(snapshot,'node_modules')) ?
    path.join(snapshot,'node_modules') : path.resolve(__dirname,'../node_modules');
  fs.symlinkSync(modules,path.join(tmp,'node_modules'),'dir');
  return tmp;
}

function measured(fn) {
  const start = performance.now();
  const result = fn();
  return [result, +(performance.now()-start).toFixed(2)];
}

test('same preflight, same strict diagnostics on each change, no cross-surface leak', {skip: unavailable}, t => {
  const tmp = fixture(t);
  const reference = require(path.join(tmp, files[0])).check;
  const check = createChecker(tmp);
  const cases = [
    [appSource, desktop, null],
    [appSource.replace('openApp("x")', 'openApp(44)'), desktop, /TS2345/],
    [appSource + '\nfunction broken(secretText) {}', desktop, /TS7006/],
    [appSource.replace('export default', 'export'), desktop, /默认导出/],
    [appSource.replace('openApp("x")', 'openApp("y")'), desktop, null],
    [setupSource,end,null],
    [setupSource,question,/lastAnswer/],
    [setupSource,desktop,/导入/],
    [appSource,end,/导入/],
    [appSource,desktop,null],
  ];
  for (const [source, options, expected] of cases) {
    const value = check(source,options);
    if (expected) assert.match(value, expected);
    else assert.equal(value,null);
    assert.equal(value,reference(source,options));
    if (value) assert.doesNotMatch(value,/secretText|\.tsx|\/Users/);
  }
  for (const prefix of [
    '// @ts-ignore', '/// <reference path="x.ts"/>', 'import other from "elsewhere";',
    'import {NativeModules} from "react-native";', 'import("other");', 'require("other");',
    'fetch("url");', 'const x="https://example.invalid";', 'const y="livephoto:p1";',
    'globalThis["fetch"]("url")', 'eval("foo");', 'const syntax = ;',
  ]) {
    const source = prefix+'\n'+appSource;
    const issue = check(source);
    assert.ok(issue);
    assert.equal(issue,reference(source,desktop));
  }
  assert.equal(check(appSource),null);
  assert.ok(check(appSource.repeat(4096)));
  const contract = path.join(tmp,files[1]);
  const initial = fs.readFileSync(contract,'utf8');
  const changed = initial.replace('openApp: (packageName: string)', 'openApp: (packageName: number)');
  assert.notEqual(initial,changed);
  fs.writeFileSync(contract,changed);
  assert.match(check(appSource), /TS2345/);
  fs.writeFileSync(contract,initial);
  assert.equal(check(appSource),null);
});

const real = [
  ['desktop-test/capture.tsx',desktop], ['desktop-test/split.tsx',desktop],
  ['auto-media/runs/outdoors.tsx',question], ['auto-media/runs/wedding2.tsx',question],
  ['auto-media/runs/developer.tsx',question], ['auto-media/runs/wedding.tsx',question],
].map(([file,opts]) => [path.join(qa,file.startsWith('desktop') ? 'first-boot' : 'concept',file),opts]);

test('real generated TSX and the original rejected wedding sample', {
  skip: unavailable || (real.some(([file]) => !fs.existsSync(file)) && 'Local generation archive missing'),
}, t => {
  const tmp = fixture(t);
  const reference = require(path.join(tmp, files[0])).check;
  const check = createChecker(tmp);
  const samples = real.map(([file,opts]) => [path.basename(file),fs.readFileSync(file,'utf8'),opts]);
  t.diagnostic('pre-test load ' + os.loadavg().join(' '));
  for (const [name,source,opts] of samples) {
    const [expected,cold] = measured(()=>reference(source,opts));
    const [value,resident] = measured(()=>check(source,opts));
    assert.equal(value,expected,name);
    if (name==='wedding.tsx') assert.match(value,/TS2551/);
    else assert.equal(value,null,name);
    t.diagnostic(JSON.stringify({name,cold,resident}));
  }
  if (process.env.LIVE_CHECK_BENCH !== '1') return;
  // Compare the actual CLI wall time, including startup, with a resident worker.
  // Every warm call sees new code. Do not quote repeated identical cache hits.
  const cli = [];
  for (const [file,opts] of real.slice(0,5)) {
    const [result, ms] = measured(() => spawnSync(process.execPath, [
      path.join(tmp, files[0]), opts.desktop ? '--desktop' : '--question', file,
    ], {encoding:'utf8', cwd: tmp, timeout: 120000}));
    assert.equal(result.status, 0);
    assert.equal(result.stdout.trim(), 'ONBOARD_OK');
    cli.push(ms);
  }
  t.diagnostic(JSON.stringify({cli, cliMedian:[...cli].sort((a,b) => a-b)[2]}));
  const warm=[];
  for (let i=0;i<20;i++) {
    const [,source,opts] = samples[i%2];
    const [value,ms] = measured(()=>check(source+'\nconst iteration = '+i+';',opts));
    assert.equal(value,null);
    warm.push(ms);
  }
  warm.sort((a,b)=>a-b);
  t.diagnostic(JSON.stringify({median:warm[10],p95:warm[18],warm,load:os.loadavg()}));
});

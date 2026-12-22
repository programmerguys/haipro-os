// SPDX-License-Identifier: Apache-2.0
'use strict';
// Verify the isolated files as compiled. Never evaluate generated device code here.
const fs = require('node:fs');
const path = require('node:path');
const {createRequire} = require('node:module');
const {createHash} = require('node:crypto');
const {Script} = require('node:vm');
const assert = require('node:assert/strict');
const req = createRequire(path.resolve(__dirname,'../../../../agent-app/package.json'));
const ts = req('typescript');
const modules = path.dirname(path.dirname(req.resolve('react-native/package.json')));
const root = path.join(process.env.HOME,'haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/pixel-qa/js-build');
const file = (...parts) => path.join(root,...parts);
const read = (...parts) => fs.readFileSync(file(...parts),'utf8');
const sha = value => createHash('sha256').update(value).digest('hex');
const stages = process.argv.length>2 ? process.argv.slice(2) : ['blank','01','02','03','04'];

const entries = [];
for(const stage of stages){
  assert.match(stage,/^[a-z0-9_-]+$/i);
  const meta = JSON.parse(read(stage+'.json'));
  const code = read(stage+'.js');
  const source = read('project',stage,'Desktop.tsx');
  assert.equal(meta.stage,stage);
  assert.equal(meta.sha256,sha(code));
  assert.equal(meta.bytes,Buffer.byteLength(code));
  assert.equal(meta.sourceSha256,sha(source));
  assert.equal(meta.reactNative,'0.88.1');
  assert.ok(code.includes('__DEV__=false') && !code.includes('/Users/'));
  assert.match(code,/AppRegistry\.registerComponent\(['"]LiveStage['"]/);
  assert.match(code,/NativeModules\.StageStore/);
  assert.ok(code.includes('.read()')&&code.includes('.ready()')&&code.includes('.write('));
  new Script(code,{filename:stage+'.js'});
  entries.push(file('project',stage,'index.tsx'));
}
const config={
  target:ts.ScriptTarget.ES2022, module:ts.ModuleKind.ESNext, moduleResolution:ts.ModuleResolutionKind.Bundler,
  jsx:ts.JsxEmit.ReactJSX, strict:true, allowSyntheticDefaultImports:true, noEmit:true,
  skipLibCheck:true, customConditions:['react-native'], types:[],
  paths:{
    'react':[path.join(modules,'@types/react/index.d.ts')],
    'react/*':[path.join(modules,'@types/react/*')],
    'react-native':[path.join(modules,'react-native/types_generated/index.d.ts')],
    'expo-localization':[file('project','locale.ts')],
  }
};
const check=ts.createProgram(entries,config);
const errors=ts.getPreEmitDiagnostics(check);
if(errors.length) {
  console.error(ts.formatDiagnostics(errors.slice(0,6),{getCurrentDirectory:()=>root,
    getCanonicalFileName:s=>s,getNewLine:()=>'\n'}));
  process.exitCode=1;
} else console.log('checked', entries.length, 'source+bundle pairs, syntax, release mode, bridge and TypeScript');

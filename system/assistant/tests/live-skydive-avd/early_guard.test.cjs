// SPDX-License-Identifier: Apache-2.0
'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {spawnSync} = require('node:child_process');
const {check} = require('./early_guard.cjs');

const imports = `
import React,{useCallback,useState,useEffect} from 'react';
import {View,Pressable,Text,StyleSheet} from 'react-native';
import {Action,Label,Metric} from '../livekit';
import type {DesktopProps} from './desktopContract';
`;
function desktop(body='', event='onPress={()=>setCount(count+1)}', parameter='props', extra='') {
  return imports + extra + `
  export default function Desktop(${parameter}:DesktopProps){
    const [count,setCount]=useState(0);
    ${body}
    return <View><Pressable ${event}><Text>{count}</Text></Pressable></View>;
  }`;
}
function ok(code) { assert.deepEqual(check(code),{ok:true,issue:''}); }
function blocked(code) {
  const r=check(code);
  assert.equal(r.ok,false);
  assert.match(r.issue,/^EARLY_[A-Z_]+$/);
  assert.notEqual(r.issue,'EARLY_GUARD_FAILED');
}

test('active local UI including live interval, scoped reads, and explicit tap saves', () => {
  ok(desktop());
  ok(desktop(`
    const number=(k:string)=>props.data[k];
    const target=typeof props.data.until==="number"?props.data.until:0;
    useEffect(()=>{
      const id=setInterval(()=>setCount(Math.max(0,Math.ceil((target-Date.now())/1000))),250);
      return ()=>clearInterval(id);
    },[target]);
    function persist(){void props.saveData({...props.data,until:Date.now()+count*1000});}
    const press=useCallback(()=>persist(),[props.data]);
  `, 'onPress={press}'));
  ok(desktop('', 'onPress={async()=>{await props.saveData({...props.data,count})}}'));
  ok(desktop(`const {data,saveData:put}=props;
    const save=React.useCallback(()=>{void put({...data,count})},[put,data,count]);
  `, 'onLongPress={save}'));
  ok(desktop('', 'onPress={()=>{void put({count})}}','{saveData:put}'));
  ok(desktop(`const commit=()=>{void props.saveData({count})}`, 'onPress={count>0?commit:()=>commit()}'));
});

test('decline external access and launch paths even under aliases', () => {
  for (const expression of [
    'props.openApp("example.app")','props.openAllApps()','const x=props.apps',
    'const {openApp:go}=props; go("test")','const launch=props["open"+"App"]',
    'const {data,...others}=props','const alias=props','const object={props}',
    'go(props)','fetch("/api")','new WebSocket("abc")','console.log(props.data)',
    'const x = "https://example.org"','const read=require("fs")',
    'import("camera")','const code=globalThis["fetch"]','const u=window',
    'const s=(()=>{}).constructor("doSomething()")',
  ]) blocked(desktop(expression));
  for (const clause of [
    "import {Camera} from 'expo-camera';",
    "import Plugin from './plugin';",
    "import {Linking as open} from 'react-native';",
    "import {Vibration as buzz} from 'react-native';",
    "import * as Native from 'react-native';",
    "import {Camera as takePhoto} from 'react-native';",
    "import {Image} from 'react-native';",
    "export * from 'other';",
  ]) blocked(desktop('',undefined,undefined,clause));
  blocked(desktop('', 'onPress={()=>props.openAllApps()}'));
});

test('reject every write path with a non-event ancestor', () => {
  for (const body of [
    'void props.saveData({});',
    'useEffect(()=>{void props.saveData({})},[]);',
    'const {saveData:put}=props; useEffect(()=>{void put({})},[put]);',
    'setInterval(()=>props.saveData({}), 500);',
    'void (()=>props.saveData({}))();',
    'const [x]=useState(()=>props.saveData({}));',
    'const write=props.saveData; write({});',
    'const {saveData}=props; const a={saveData}; a.saveData({});',
    'const {saveData}=props; const w=saveData; w({});',
    'const p=props["saveData"]; p({});',
    'void arguments[0].saveData({});',
    'const bus = new BroadcastChannel("external");',
    'const {saveData}=props; setTimeout(saveData, 1, {});',
    'const save=()=>props.saveData({}); React.useEffect(()=>{save()},[]);',
    'const save=()=>props.saveData({}); const r=()=>save(); r();',
    'const save=()=>props.saveData({}); const r=()=>save(); setTimeout(r,500);',
  ]) blocked(desktop(body));
  const handler='const save=()=>{void props.saveData({count})};';
  for (const use of [
    'useEffect(save,[])','useEffect(()=>{save()},[])','setInterval(save,250)',
    'save();','const obj={save};','let hold=save;',
  ]) blocked(desktop(handler+use,'onPress={save}'));
  blocked(desktop(handler,'onLayout={save}'));
  blocked(desktop(handler,'onPress={save()}'));
  blocked(desktop(handler,'onPress={()=>setTimeout(save,1)}'));
  blocked(desktop(handler,'onPress={save}').replaceAll('Pressable ','Unknown '));
});

test('reject malformed sources without reporting source fragments', () => {
  for (const v of [null,42,'','\0','x'.repeat(48001),'const t=1','export default function Desktop(',desktop('const a= ;')]) {
    blocked(v);
  }
  const run=spawnSync(process.execPath,[path.join(__dirname,'early_guard.cjs')],{
    input:desktop('fetch("SENSITIVE_EXAMPLE")'),encoding:'utf8'
  });
  assert.equal(run.status,0);
  assert.equal(run.stderr,'');
  assert.equal(run.stdout.trim().split('\n').length,1);
  assert.deepEqual(JSON.parse(run.stdout),{ok:false,issue:'EARLY_EXTERNAL'});
});

test('worker correlates checks, rejects malformed frames and never echoes input', () => {
  const input=[
    JSON.stringify({id:1, source:desktop('fetch("SENSITIVE_EXAMPLE")')}),
    'SENSITIVE_EXAMPLE',
    JSON.stringify({id:2, source:desktop()}),
  ].join('\n')+'\n';
  const run=spawnSync(process.execPath,[path.join(__dirname,'early_guard.cjs'),'--worker'],{
    input, encoding:'utf8', timeout:6000
  });
  assert.equal(run.status,0);
  assert.equal(run.stderr,'');
  assert.deepEqual(run.stdout.trim().split('\n').map(line=>JSON.parse(line)),[
    {id:1,ok:false,issue:'EARLY_EXTERNAL'},
    {id:null,ok:false,issue:'EARLY_SOURCE'},
    {id:2,ok:true,issue:''}
  ]);
});

test('coverage on recorded real first renders', {skip:!process.env.LIVEOS_QA_FIXTURE}, () => {
  const fixture=process.env.LIVEOS_QA_FIXTURE;
  for (const id of ['01','03','04','05','06','07','08','09']) {
    const result=check(fs.readFileSync(path.join(fixture,'pomo-'+id,'01/ready.tsx'),'utf8'));
    if (id==='03') assert.equal(result.issue,'EARLY_WRITE_OUTSIDE_EVENT');
    else assert.equal(result.ok,true,id);
  }
});

test('prove zero on empty data and seconds-to-milliseconds mistakes only on a displayed countdown', () => {
  const code = `
  import {clock as format, Action as Button, Metric, Label} from '../livekit';
  import {useState as state} from 'react';
  export default function Desktop(p:DesktopProps) {
    const [tick,setTick] = state(Date.now());
    const d = p.data as Record<string,unknown>;
    const end = typeof d['until']==='number'? d['until'] as number:0;
    const left = typeof p.data.left==='number'?p.data.left:0;
    const active = end > tick;
    const amt=active?Math.max(0,Math.ceil((end-tick)/1000)):left;
    const caption=active?'暂停':'开始';
    return <><Metric value={format(amt)}/><Button label={caption} onPress={()=>setTick(Date.now())}/></>;
  }`;
  const positive=code.replace('p.data.left:0','p.data.left:7*60');
  assert.equal(check(code).issue,'EARLY_CLOCK_ZERO');
  ok(positive);
  for (const display of ['<Metric value={format(amt*1000)}/>','<Label>{format(1000*amt)}</Label>'])
    assert.equal(check(positive.replace('<Metric value={format(amt)}/>',display)).issue,'EARLY_CLOCK_MILLISECONDS');
  for (const other of [
    code.replace('p.data.left:0','p.data.left:unknownDefault()'),
    code.replace('end-tick','tick-end'),
    code.replace('</>','<Button label="设置" /></>'),
    code.replace('</>','<SettingsInput/></>'),
    code.replace('format(amt)','format(amt+1)'),
    code.replace('format(amt)','format(amt/1000)'),
    code.replace('const caption=',"const format=(t:number)=>t; const caption="),
    code.replace('value={format(amt)}','value={1}').replace('setTick(Date.now())','format(amt*1000)'),
  ]) ok(other);
});

const timerCases=[
  ['sprint-06/01','EARLY_CLOCK_ZERO'],
  ['sprint-07/01','EARLY_CLOCK_ZERO'],
  ['sprint-08/01','EARLY_CLOCK_MILLISECONDS'],
  ['sprint-08/02','EARLY_CLOCK_MILLISECONDS'],
  ['sprint-09/01','EARLY_CLOCK_ZERO'],
  ['steer-01/01',''],['steer-01/02',''],['steer-01/03',''],
];
const timerRoot=process.env.LIVEOS_QA_FIXTURE;
test('recorded desktop countdowns on a fresh session', {
  skip:!timerRoot || !fs.existsSync(path.join(timerRoot,'sprint-09/01/ready.tsx')),
}, ()=>{
  for (const [dir,expected] of timerCases) {
    const r=check(fs.readFileSync(path.join(timerRoot,dir,'ready.tsx'),'utf8'));
    assert.equal(r.issue,expected,dir);
    assert.equal(r.ok,expected==='',dir);
  }
});

function checkSurface(sources, surface) {
  const env={...process.env};
  if (surface===undefined) delete env.LIVEOS_SURFACE;
  else env.LIVEOS_SURFACE=surface;
  const input=sources.map((source,i)=>JSON.stringify({
    id:i+1,source,surface:'home',LIVEOS_SURFACE:'home'
  })).join('\n')+'\n';
  const run=spawnSync(process.execPath,[path.join(__dirname,'early_guard.cjs'),'--worker'],{
    input,env,encoding:'utf8',timeout:12000
  });
  assert.equal(run.status,0,run.stderr);
  assert.equal(run.stderr,'');
  const replies=run.stdout.trim().split('\n').map(line=>JSON.parse(line));
  assert.equal(replies.length,sources.length);
  return replies.map((r,i)=>{
    assert.equal(r.id,i+1);
    assert.equal(r.ok,!r.issue);
    assert.notEqual(r.issue,'EARLY_GUARD_FAILED',sources[i]);
    return r.issue;
  });
}

const fullExamples=[
  desktop('const id=props.apps[0]?.packageName;', 'onPress={()=>props.openApp(id)}'),
  desktop('', 'onPress={props.openAllApps}'),
  desktop('const icons=props.apps.map(a=><props.Shortcut key={a.packageName} id={a.packageName}/>);'),
  desktop('const {Wallpaper}=props; const background=<Wallpaper/>;'),
  desktop('const theme=NativeModules.Appearance;',undefined,undefined,
    "import {NativeModules} from 'react-native';"),
  desktop('const result=fetch("https://example.org");'),
  desktop('void props.saveData({});'),
];

test('Home validates syntax and the desktop entry, not a list of allowed OS APIs',()=>{
  const invalid=[
    ['', 'EARLY_SOURCE'],
    [desktop('const missing=;'),'EARLY_SYNTAX'],
    [desktop().replace('function Desktop','function Other'),'EARLY_DESKTOP'],
    [desktop().replace('export default','export'),'EARLY_DESKTOP'],
  ];
  const sources=[...fullExamples,...invalid.map(pair=>pair[0])];
  assert.deepEqual(checkSurface(sources,'home'),[...fullExamples.map(()=>''),...invalid.map(pair=>pair[1])]);
});

test('provisional tool checks stay active by default, even when jobs request Home',()=>{
  for(const surface of [undefined,'tool','Home']) {
    const replies=checkSurface([...fullExamples,desktop()],surface);
    assert.equal(replies.pop(),'');
    for(const issue of replies) assert.match(issue,/^EARLY_[A-Z_]+$/);
  }
});

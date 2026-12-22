'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const path=require('node:path');
const ts=require('node:module').createRequire(path.resolve(__dirname,'../../../../agent-app/package.json'))('typescript');
const {qualifyHookFields}=require('./hook-bindings.cjs');

const hook="function usePage(){ const color='#222';return {color,fontSize:34}; }";
const page=(jsx,body='',outer=hook)=>outer+'\nfunction Desktop(){ const ui=usePage();'+body+'return <>'+jsx+'</>; }';
const fix=code=>qualifyHookFields(code,ts);
const unchanged=code=>assert.deepEqual(fix(code),{code,fixes:[]});
const text='<Text style={{fontSize:34,color}}/>';

test('only a matching shorthand in an inline style acquires a qualified value',()=>{
  const input=page('<Text style={{fontSize, /*ink*/ color, margin:2}}>{fontSize}</Text>');
  const output=page('<Text style={{fontSize:ui.fontSize, /*ink*/ color:ui.color, margin:2}}>{ui.fontSize}</Text>');
  assert.deepEqual(fix(input),{code:output,fixes:['ui.fontSize','ui.color']});
  unchanged(output);
  unchanged(page('<View style={{color:ui.color,other}}/>'));
});

test('respect imports, locals, parameters, destructuring and shadowed ui',()=>{
  unchanged("import {color} from 'palette';\n"+page(text));
  unchanged(page(text,"const color='#fff';"));
  unchanged(page('{rows.map(color=>'+text+')}'));
  unchanged(page('{rows.map(({color})=>'+text+')}'));
  unchanged(page('{rows.map(ui=>'+text+')}'));
  unchanged(page('{rows.map(()=>{const color="red";return '+text+'})}'));
  const local='{rows.map(color=>'+text+')}';
  assert.equal(fix(page(local+text)).code,page(local+'<Text style={{fontSize:34,color:ui.color}}/>'));
});

test('not applied to arbitrary objects, callbacks, nested values or other props',()=>{
  unchanged(page('<Thing data={{color}} onPress={()=>send({color})}/>'));
  unchanged(page('<Text style={{shadowOffset:{color}}}/>'));
  unchanged(page('<Text style={choice?{color}:other}/>'));
  unchanged(page('<Text style={toStyle({color})}/>'));
  unchanged(page('<Text style={styles}/>','const styles={color};'));
  unchanged(page('<View/>','',hook+'\nfunction Another(){return '+text+';}'));
});

test('an exact, unambiguous field and the original usePage binding are required',()=>{
  for(const body of ['return {fg:color};','return {...palette,color};','return {color,color};',
    'if(flag)return {};return {color};','return flag?{color}:{};']){
    unchanged(page(text,'','function usePage(){'+body+'}'));
  }
  unchanged(page(text).replace('const ui=usePage();','const ui=readState();'));
  unchanged(page('<Text style={{__proto__}}/>','','function usePage(){return {__proto__};}'));
  assert.equal(fix(page(text,'','function usePage(){const f=()=>{return 1};return {color:f()};}')).fixes[0],'ui.color');
});

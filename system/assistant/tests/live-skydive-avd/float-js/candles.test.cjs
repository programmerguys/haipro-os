'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const path=require('node:path');
const fs=require('node:fs');
const ts=require('node:module').createRequire(path.resolve(__dirname,'../../../../agent-app/package.json'))('typescript');
const js=ts.transpileModule(fs.readFileSync(path.join(__dirname,'candles.js'),'utf8'),{
  fileName:'candles.jsx',reportDiagnostics:true,
  compilerOptions:{target:ts.ScriptTarget.ES2020,module:ts.ModuleKind.CommonJS,jsx:ts.JsxEmit.React},
});
assert.deepEqual(js.diagnostics,[]);
const api={};
const react={memo:fn=>fn,createElement:(type,props,...children)=>({type,props,children})};
require('node:vm').compileFunction(js.outputText,['exports','require'])(api,id=>{
  if (id==='react-native') return {View:'View'};
  assert.equal(id,'react');
  return {__esModule:true,default:react};
});
const {candleGeometry:geometry,createCandles}=api;
const data=Object.freeze([Object.freeze([92,105,90,100]),Object.freeze([100,102,97,100])]);

test('one appended bar per quote, including previous close, independent of earlier calls',()=>{
  for (const price of [100,107,93,0,-1,93,100]) {
    const {bars,summary}=geometry({data,price});
    assert.equal(bars.length,3);
    assert.equal(summary.count,3);
    assert.equal(summary.open,100);
    assert.equal(summary.high,Math.max(100,price));
    assert.equal(summary.low,Math.min(100,price));
    assert.equal(summary.close,price);
    assert.equal(bars[2].direction,price>100?'up':price<100?'down':'flat');
  }
  assert.equal(geometry({data}).bars.length,2);
});

test('body, wick, flat candle and reference share the same linear projection',()=>{
  const {bars,referenceY}=geometry({data:[[-2,4,-5,3],[3,4,-5,-2],[0,0,0,0]],
    height:104,min:-5,max:5,reference:0});
  assert.equal(referenceY,52);
  assert.deepEqual(bars[0],{top:12,bottom:102,bodyTop:22,bodyHeight:50,direction:'up'});
  assert.deepEqual(bars[1],{...bars[0],direction:'down'});
  assert.equal(bars[2].bodyTop+bars[2].bodyHeight/2,referenceY);
});

test('respect viewport until an extremum, price or reference exceeds it',()=>{
  const at=price=>geometry({data,min:80,max:120,price});
  assert.deepEqual(at(117).bars.slice(0,2),at(82).bars.slice(0,2));
  assert.deepEqual(geometry({data,price:96}).bars.slice(0,2),geometry({data,price:102}).bars.slice(0,2));
  assert.equal(at(131).summary.max,131);
  const {summary}=geometry({data,min:97,max:98,reference:85});
  assert.equal(summary.min,85);
  assert.equal(summary.max,105);
});

test('constant, negative and extreme finite inputs cannot overflow the canvas',()=>{
  const M=Number.MAX_VALUE;
  for (const [o,h,l,c] of [[-M,M,-M,M],[M,M,M,M],[-M,-M,-M,-M],[0,0,0,0],
    [-11,-10,-12,-12],[0,Number.MIN_VALUE,0,0]]) {
    const {summary,bars,height}=geometry({data:[[o,h,l,c]],min:l,max:h});
    assert.equal(height,120);
    assert.ok(Number.isFinite(summary.min)&&Number.isFinite(summary.max)&&summary.min<summary.max);
    for (const n of [bars[0].top,bars[0].bottom,bars[0].bodyTop,bars[0].bodyHeight]){
      assert.ok(n>=0 && n<=height);
    }
  }
  for(const bad of [[],null,[[1,2,3]],[[2,1,0,0]],[[0,1,0,NaN]]]){
    assert.equal(geometry({data:bad}),null);
  }
});

test('injected Frame reports the same OHLC and scale used for display',()=>{
  const Candles=createCandles({Frame:'Measured'});
  const root=Candles({data,min:80,max:120,reference:100,price:100,flat:'#123456'});
  assert.equal(root.type,'Measured');
  assert.equal(root.props.accessibilityLabel,'Candles');
  assert.deepEqual(JSON.parse(root.props.accessibilityValue.text),
    {count:3,open:100,high:100,low:100,close:100,min:80,max:120});
  assert.equal(root.children[1][2].props.color,'#123456');
});

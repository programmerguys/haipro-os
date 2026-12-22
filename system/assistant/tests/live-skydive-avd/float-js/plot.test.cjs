'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const path=require('node:path');
const fs=require('node:fs');
const ts=require('node:module').createRequire(path.resolve(__dirname,'../../../../agent-app/package.json'))('typescript');

const source=fs.readFileSync(path.join(__dirname,'plot.js'),'utf8');
const js=ts.transpileModule(source,{fileName:'plot.jsx',reportDiagnostics:true,
  compilerOptions:{target:ts.ScriptTarget.ES2020,module:ts.ModuleKind.CommonJS,jsx:ts.JsxEmit.React}});
assert.deepEqual(js.diagnostics,[]);
function load(React={}) {
  const mod={};
  require('node:vm').compileFunction(js.outputText,['exports','require'])(mod,id=>{
    if(id==='react-native')return {View:'View'};
    assert.equal(id,'react');
    return {__esModule:true,default:React};
  });
  return mod;
}
const {plotGeometry:plot}=load();
const close=(a,b,eps=1e-6)=>assert.ok(Math.abs(a-b)<eps,a+' ≠ '+b);

test('the same domain maps to the same screen locations throughout a parameter change',()=>{
  for(const width of [280,337.7,382]){
    for(const a of [-2,-1,0,.5,2]){
      const g=plot({fn:x=>a*x*x,mark:1},width);
      assert.equal(g.height,188);
      close(g.zeroX,width/2);
      close(g.zeroY,94);
      close(g.point.cx,(width-18)*.75+9);
      close(g.point.cy,94-a*170/8);
      assert.ok(g.segments.length>8 && g.segments.length<50);
      for(const [i,s] of g.segments.entries()){
        const x=((s.x0+s.x1)/2-g.left)/(g.right-g.left)*4-2;
        close((s.y0+s.y1)/2,g.py(a*x*x),.36);
        if(i) {
          close(g.segments[i-1].x1,s.x0);
          close(g.segments[i-1].y1,s.y0);
        }
      }
    }
  }
});

test('asymmetric axes, clipped chords and boundary markers use actual dimensions',()=>{
  const g=plot({fn:x=>2*x,xmin:-1,xmax:3,ymin:-1,ymax:2,mark:1,height:192},338);
  close(g.zeroX,89); close(g.zeroY,125);
  close(g.segments[0].x0,g.px(-.5)); close(g.segments[0].y0,g.bottom);
  close(g.segments.at(-1).x1,g.point.cx); close(g.point.cy,g.top);
  const other=plot({fn:x=>x,xmin:1,xmax:4,ymin:1,ymax:4,mark:4},330);
  assert.equal(other.zeroX,null);assert.equal(other.zeroY,null);
  assert.ok(other.point.cx+6<330 && other.point.cy-6>0);
  assert.equal(plot({fn:x=>x,mark:5},330).point,null);
  assert.equal(plot({fn:()=>100,mark:1},330).point,null);
});

test('do not join across a hole, pole or discontinuous jump',()=>{
  for(const fn of [x=>1/x,x=>x<0?-1:1,x=>{if(Math.abs(x)<.1)throw Error('not defined');return x;}]){
    const g=plot({fn},340);
    assert.ok(g.segments.some(s=>s.x0<g.zeroX));
    assert.ok(g.segments.some(s=>s.x0>g.zeroX));
    assert.ok(g.segments.every(s=>s.x1<=g.zeroX || s.x0>=g.zeroX));
    assert.ok(g.segments.every(s=>Math.abs(s.y1-s.y0)<50));
  }
});

test('bound sample count and prevent invalid layout values even on pathological ranges',()=>{
  assert.equal(plot({fn:Math.sin},0),null);
  assert.equal(plot({fn:Math.sin,xmin:2,xmax:2},300),null);
  assert.equal(plot({fn:Math.sin,ymax:Infinity},300),null);
  assert.equal(plot({},300),null);
  for(const value of [null,1e307,NaN,undefined,-Infinity]){
    const g=plot({fn:()=>value,mark:1},350);
    assert.equal(g.point,null);
    assert.equal(g.segments.length,0);
  }
  let calls=0;
  const g=plot({fn:x=>{calls++;return Math.sin(999*x);},mark:0,grid:true,ticks:true},2048);
  assert.ok(calls<=322 && g.segments.length<=160);
  assert.ok(g.segments.every(s=>Object.values(s).every(Number.isFinite)));
  assert.ok(g.xs.length<=16 && g.ys.length<=16);
});

test('the measured root receives the Plot label only after drawable geometry exists',()=>{
  const state=[];
  let cursor;
  const react={
    createElement:(type,props,...children)=>({type,props,children}),
    useCallback:fn=>fn, useMemo:fn=>fn(), memo:fn=>fn,
    useState:init=>{const i=cursor++;return [state[i]??init,v=>{state[i]=v;}];},
  };
  const Plot=load(react).createPlot({Text:'Text',Frame:'Measured'});
  function render(fn){cursor=0;return Plot({fn,mark:0,ticks:true,grid:true});}
  const initial=render(Math.sin);
  assert.equal(initial.type,'Measured');
  assert.equal(initial.props.accessibilityLabel,'');
  initial.props.onLayout({nativeEvent:{layout:{width:312,height:188}}});
  const ready=render(Math.sin);
  assert.equal(ready.props.accessibilityLabel,'Plot');
  assert.equal(ready.children[0].props.box.width,312);
  assert.equal(render(()=>NaN).props.accessibilityLabel,'');
  ready.props.onLayout({nativeEvent:{layout:{width:375,height:188}}});
  assert.equal(render(Math.cos).children[0].props.box.width,375);
});

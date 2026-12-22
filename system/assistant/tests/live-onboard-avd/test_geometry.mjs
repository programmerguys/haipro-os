import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {inspectGeometry} from './geometry.mjs';

const svg = s=>'<Svg viewBox="0 0 100 64">'+s+'</Svg>';

test('offset viewBox, decimals, equality, and one exact overflow',()=>{
  const valid='<Svg viewBox="-10,-20,40,60"><Rect x={-10} y={-20} width="40" height="60"/><Circle cx="10" cy={0} r={20}/></Svg>';
  assert.deepEqual(inspectGeometry(valid),[]);
  assert.match(inspectGeometry(valid.replace('r={20}','r={20.5}'))[0],/Circle.*超出/);
  assert.match(inspectGeometry(svg('<Rect x={-1} width={5} height={5}/>'))[0],/左边界 -1/);
  assert.deepEqual(inspectGeometry(svg('<Circle cx={90} cy={9} r={0}/>')),[]);
});

test('evaluate both grid axes inside Array.from including row shifts',()=>{
  const cells='const cols=5, cell=100/cols; const rows=3; export function X(){return '+
    svg('{Array.from({length:rows*cols},(_,i)=>{const x=(i%cols)*cell, y=Math.floor(i/cols)*cell;return <Rect x={x+2} y={y+1} width={cell-2} height={cell-2}/>})}')+'}';
  assert.deepEqual(inspectGeometry(cells),[]);
  assert.match(inspectGeometry(cells.replace('x+2','x+4'))[0],/第5格右边界 102/);
  assert.match(inspectGeometry(cells.replace('y+1','y+8'))[0],/第11格下边界 66/);
});

test('literal arrays, map index, derived count, local destructuring and template viewBox',()=>{
  const s='const points=[{x:4},{x:3},{x:6}]; const step = 10; const width=points.length*step;'+
    '<Svg viewBox={\x600 0 \x24{width} 28\x60}>{points.map(({x},i)=><Circle cx={x+i*step} cy={14} r={4}/>)}</Svg>';
  assert.deepEqual(inspectGeometry(s),[]);
  assert.match(inspectGeometry(s.replace('x:6','x:9'))[0],/第3格右边界 33/);
  assert.match(inspectGeometry(svg('{[1,30,97].map(x=><Circle cx={x} cy={30} r={5}/>)}'))[0],/左边界 -4/);
});

test('chained Array.from and map; independent scopes restore the outer binding',()=>{
  const input='const cells=Array.from({length:9},(_,i)=>i+1); const w=15;'+svg('{cells.map((n,i)=>{const w=4; return <Rect x={n*10} y={10} width={w} height={40}/>})}<Rect x={90} width={w} height={20}/>');
  assert.equal(inspectGeometry(input).length,1);
  assert.match(inspectGeometry(input)[0],/右边界 105/);
  assert.deepEqual(inspectGeometry(input.replace('w=15','w=10')),[]);
});

test('ignore unknown geometry, transforms, definitions, conditional and unreachable cells',()=>{
  for (const item of [
    '<G transform="scale(0.1)"><Rect x={120} y={0} width={3} height={4}/></G>',
    '<Circle cx={90} cy={30} r={props.radius}/>',
    '<Rect x={100} width="25%" height="12"/>',
    '<Defs><Rect width={140} height={80}/></Defs>',
    '{enabled ? <Circle cx={400} cy={0} r={20}/> : null}',
    '{[].map((p,i)=><Rect width={200} height={22}/>)}',
    '{[10,90,110].map(x=>x<100 ? <Circle cx={x} cy={9} r={5}/> : null)}',
    '{Array.from({length:6},(_,i)=>{if(i>=5)return null; return <Rect x={i*20} y={0} width={20} height={6}/>})}',
  ]) assert.deepEqual(inspectGeometry(svg(item)),[],item);
  assert.deepEqual(inspectGeometry('<Svg viewBox={props.box}><Rect width={500} height={500}/></Svg>'),[]);
  assert.deepEqual(inspectGeometry('const xs=[1,2,3];'+svg('{xs.map((x,i)=>')),[]);
});

test('report no more than three issues across the entire document, deduplicate array instances',()=>{
  const d=svg('{Array.from({length:120},(_,i)=><Rect x={i} width={35} height={4}/>)}');
  assert.equal(inspectGeometry(d).length,1);
  assert.equal(inspectGeometry('<>'+d.repeat(5)+'</>').length,3);
});

test('CLI reads TSX as text only and always emits JSON',()=>{
  const path=fileURLToPath(new URL('./geometry.mjs',import.meta.url));
  const input='throw new Error("must not run"); const z='+svg('<Rect width="103" height="5"/>');
  const child=spawnSync(process.execPath,[path],{input,encoding:'utf8',timeout:4000});
  assert.equal(child.status,0);
  assert.equal(child.stderr,'');
  assert.deepEqual(JSON.parse(child.stdout),inspectGeometry(input));
  assert.match(JSON.parse(child.stdout)[0],/右边界 103/);
});

test('read a constant field from the usePage return record without running hooks or guessing state',()=>{
  const source='export function usePage(props) {const [flag,setFlag]=useState(true); const n=16; const cols=4; return {n,cols,step:20,flag,x:props.x}}' +
    'export default function Screen(props){const ui=usePage(props);return '+svg(
      '{Array.from({length:ui.n}).map((_,i)=><Rect x={i%ui.cols*ui.step} y={Math.floor(i/ui.cols)*ui.step} width={18} height={18}/>)}'+
      '<Circle cx={ui.x} cy={40} r={8}/>{ui.flag && <Rect width={200} height={5}/>}')+'}';
  const issues=inspectGeometry(source);
  assert.equal(issues.length,1);
  assert.match(issues[0],/第13格下边界 78/);
  assert.deepEqual(inspectGeometry(source.replace('n=16','n=12')),[]);
  assert.deepEqual(inspectGeometry(source.replace('n=16','n=props.n')),[]);
});

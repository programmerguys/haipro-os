import {test,before,after} from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createHash} from 'node:crypto';
import {mkdtempSync,readFileSync,rmSync,writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';

const hook='export function usePage() { const [n,setN]=useState(4); const inc=()=>setN(v=>v+1); return {n,inc,per:328/n}; }';
const title=hook+'\n\n<View style={{paddingHorizontal:20}}><Text>晚饭试算</Text></View>';
const reading=title+'\n\n<View><Text>{ui.per.toFixed(2)} 元</Text></View>';
const controls=reading+'\n\n<View><Pressable accessibilityLabel="增加人数" onPress={ui.inc}><Text>{ui.n}</Text></Pressable></View>';
const partial=source=>({stream:'partial',source});
let worker,lines,prefix,temp;

before(async()=>{
  let path=process.env.FLOAT_PREFIX;
  if(!path){
    temp=mkdtempSync(join(tmpdir(),'live-float-check-'));
    path=join(temp,'prefix.js');
    writeFileSync(path,'// __liveFloatRegister\n');
  }
  prefix=readFileSync(path);
  worker=spawn(process.execPath,[fileURLToPath(new URL('./compile.mjs',import.meta.url)),path],{stdio:['pipe','pipe','inherit']});
  lines=createInterface({input:worker.stdout})[Symbol.asyncIterator]();
  assert.equal((await lines.next()).value,'READY');
});
after(()=>{
  worker?.stdin.end();
  worker?.kill();
  if(temp)rmSync(temp,{recursive:true,force:true});
});

async function compile(input){
  worker.stdin.write(JSON.stringify(input)+'\n');
  const reply=await lines.next();
  assert.ok(!reply.done,'compiler stopped unexpectedly');
  const result=JSON.parse(reply.value);
  if(result.issue){
    assert.equal(result.module,undefined);
    assert.equal(result.sha,undefined);
  }else{
    const hash=createHash('sha256').update(prefix).update(result.module).digest('hex');
    assert.equal(result.sha,hash);
    assert.ok(result.module.startsWith('\n;globalThis.__liveFloatRegister('));
    assert.doesNotMatch(result.tsx+'\n'+result.module,/FloatPreviewHost|host\.apps/);
  }
  return result;
}

test('incremental native views preserve the hook and require real controls at completion',async t=>{
  const elapsed=[];
  const results=[];
  for(const input of [partial(title),partial(reading),partial(controls),controls]){
    const start=performance.now();
    const result=await compile(input);
    elapsed.push((performance.now()-start).toFixed(2));
    assert.equal(result.issue,'');
    results.push(result);
  }
  t.diagnostic('Title, amount, controls, exact final (ms) '+elapsed.join(' / '));
  const [a,b,c,final]=results;
  assert.equal(new Set([a.sha,b.sha,c.sha]).size,3);
  assert.ok(a.tsx.includes('晚饭试算'));
  assert.ok(!a.tsx.includes('ui.per.toFixed'));
  assert.match(b.tsx,/ui\.per\.toFixed/);
  assert.doesNotMatch(b.tsx,/Pressable/);
  assert.match(c.tsx,/onPress=\{ui\.inc\}/);
  assert.deepEqual(final,c);
  assert.equal((await compile(partial(reading))).issue,'');
  assert.equal((await compile(reading)).issue,'');
});

test('only a complete hook and complete top-level views can stream',async()=>{
  for(const source of [hook,'export function usePage(){',title+'\n\n<View>',title+'\n\n<Text>outside</Text>','<View><Text>no hook</Text></View>']){
    assert.ok((await compile(partial(source))).issue);
  }
  const finalOnly='<Pressable onPress={props.openAllApps}><Text>打开</Text></Pressable>';
  assert.equal((await compile(finalOnly)).issue,'');
  assert.ok((await compile(partial(finalOnly))).issue);
  assert.equal((await compile(partial(title+'\n\n<View style={{height:1}}/>'))).issue,'');
});

test('preview and final enforce the same diagnostics before emitting a bundle',async()=>{
  for(const [source,reason] of [
    [controls.replace('ui.per','ui.missing'),/TS2339/],
    [controls.replace('ui.per.toFixed(2)','fetch("x")'),/external/],
    [controls.replace('paddingHorizontal:20','width:500'),/Width/],
    [controls.replace('paddingHorizontal:20',"backgroundColor:'#FFFFFF'").replace('<Text>晚饭','<Text style={{color:"#FFFFFF"}}>晚饭'),/反差/],
    [controls.replace('onPress={ui.inc}','onPress={()=>{}}'),/空|动作/],
    [controls.replace('<View style','const ui = usePage()\n<View style'),/Unexpected text/],
  ]){
    for(const input of [partial(source),source]){
      const result=await compile(input);
      assert.match(result.issue,reason);
    }
  }
});

test('no object other than the explicit preview protocol is accepted',async()=>{
  for(const input of [null, {},{role:'count',view:title},{source:title},{stream:'final',source:controls},
    {stream:'partial',source:title,role:'count'},partial(''),partial(13),partial(' '.repeat(25001))]){
    assert.ok((await compile(input)).issue);
  }
});

test('hot checks agree with the stock preflight, including invalid controls and mounting',async()=>{
  const root=fileURLToPath(new URL('../../../../agent-app/',import.meta.url));
  const {createChecker:fast}=await import('./compile-check.cjs');
  const {createChecker:stock}=await import('../../../../agent-app/scripts/live-check-worker.cjs');
  const quick=fast(root), normal=stock(root);
  const code=(await compile(controls)).tsx;
  const cases=[
    code,
    code.replace('props: DesktopProps) {\n  const ui', 'props: DesktopProps & {missing: number}) {\n  const ui'),
    code.replace('ui.inc','ui.badCallback'),
    code.replace('ui.n}', 'ui.unknown}'),
    code.replace('ui.inc','false'),
    code.replace("import {View", "import {NotInRN,View"),
    code.replace('useState(4)',"useState('not a number')"),
    code.replace('ui.inc', '() => {}'),
    code.replace('ui.inc','() => { const broken: number = "oops"; }'),
    code.replace('ui.inc', '() => { doesNotExist() }'),
    code.replace('ui.inc', '() => { const a: boolean = props.text; }'),
    code.replace('ui.inc', '() => { const a: boolean = +ui.n; }'),
    '// @ts-ignore\n'+code,
    'declare global { let y:number }\n'+code,
    code + '\nconst unused: number = "invalid"',
    code + '\nimport type {NotInReact} from "react"',
    code + '\nconst x = (n) => n;',
    code,
  ];
  let accepted=0,rejected=0;
  for(const source of cases){
    const opts={desktop:true,review:true};
    const expected=normal(source,opts);
    assert.equal(quick(source,opts),expected,source);
    if(expected)rejected++;else accepted++;
  }
  assert.ok(rejected>=12);
  assert.ok(accepted>=2);
});

test('kit styles lower to native props and preserve the chosen tree, overrides and live state',async()=>{
  const src=hook+'\n\n<View kit="inset stack"><View kit="row"><Text kit="display" style={{fontSize:52}}>{ui.n}</Text><Pressable kit={ui.n>4?"disc green":"disc ink"} accessibilityLabel="加" onPress={ui.inc}><Text kit="symbol white">+</Text></Pressable></View></View>';
  const a=await compile(partial(src)), b=await compile(src);
  assert.equal(a.issue,'');assert.deepEqual(b,a);
  assert.deepEqual(b.fixes,[]);
  assert.ok(b.primitives.includes('green'));
  assert.doesNotMatch(b.tsx,/\bkit\s*=/);
  assert.match(b.tsx,/fontSize:52/);
  assert.doesNotMatch(b.tsx,/fontSize:56/);
  assert.match(b.tsx,/includeFontPadding:false/);
  assert.match(b.tsx,/minWidth:48/);
  assert.equal(b.tsx.match(/<Pressable/g).length,1);
  assert.match(b.tsx,/onPress=\{ui.inc\}/);
  assert.match(b.tsx,/ui.n>4/);
  assert.match(b.tsx,/paddingHorizontal:20/);
});

test('only a real hook delimiter is repaired and ambiguous references still fail',async()=>{
  const s=hook+controls.slice(hook.length+1);
  const a=await compile(s);
  assert.equal(a.issue,'');assert.deepEqual(a.fixes,['MDX hook separator']);
  assert.ok((await compile(s.replace('ui.inc','ui.notDefined'))).issue);
  assert.ok((await compile(controls.replace('<View>', '<View kit="__proto__">'))).issue);
  assert.ok((await compile(controls.replace('<View>', '<View kit="tile" style={{width:490}}>'))).issue);
  assert.ok((await compile(controls.replace('ui.inc','()=>fetch("noop")'))).issue);
});

test('missing hook qualifiers are repaired in value expressions only',async()=>{
  const doc=hook+'\n\n<View><Pressable kit="pill ink" accessibilityLabel="增加" onPress={inc}><Text kit="label white">{n}</Text></Pressable></View>';
  const r=await compile(doc);
  assert.equal(r.issue,'');assert.deepEqual(r.fixes,['ui.inc','ui.n']);
  assert.match(r.tsx,/onPress=\{ui.inc\}/);
  const local=await compile(hook+'\n\n<View>{[1,2].map(n=>(<Pressable key={n} onPress={ui.inc}><Text>{n}</Text></Pressable>))}</View>');
  assert.equal(local.issue,'');assert.deepEqual(local.fixes,[]);
  assert.ok((await compile(doc.replace('onPress={inc}','onPress={missing}'))).issue);
});

test('palette contrast follows linked state without changing literal author styles',async()=>{
  const doc=hook+'\n\n<View><Pressable kit={ui.n>4?"pill teal":"pill ink"} onPress={ui.inc}><Text kit={ui.n>4?"label white":"label ink"}>{ui.n}</Text></Pressable></View>';
  const r=await compile(doc);
  assert.equal(r.issue,'');assert.equal(r.fixes.length,2);
  assert.match(r.tsx,/#086854/);
  assert.ok((await compile(hook+'\n\n<View><Pressable kit="pill soft" onPress={ui.inc}><Text kit="label" style={{color:"#FFFFFF"}}>{ui.n}</Text></Pressable></View>')).issue);
});

test('the controlled native catalog has real callbacks and prop checking in streaming and final output',async()=>{
  const widgets=[
    '<StepControl value={ui.n} onChange={ui.inc} min={0} max={12}/>',
    '<TaskList items={["a","b"]} checked={[true,false]} onChange={ui.inc}/>',
    '<SegmentedControl value="b" options={["a","b"]} onChange={ui.inc}/>',
    '<SwitchRow label="test" checked={false} onChange={ui.inc}/>',
    '<ActionButton label="test" onPress={ui.inc}/>',
    '<ScoreBoard leftLabel="a" rightLabel="b" left={ui.n} right={0} onPressLeft={ui.inc} onPressRight={ui.inc}/>',
    '<FlipCard front="a" back="b" flipped={false} onPress={ui.inc}/>',
    '<MetricValue label="test" value={ui.n}/>',
    '<DataRow label="test" value={ui.n}/>',
    '<ProgressTrack value={ui.n} total={12}/>',
  ];
  const doc=items=>hook+'\n\n<View>'+items.join('\n')+'</View>';
  const preview=await compile(partial(doc([widgets[0]])));
  assert.equal(preview.issue,'');
  assert.deepEqual(preview.components,['StepControl']);
  const full=await compile(doc(widgets));
  assert.equal(full.issue,'');
  assert.equal(full.components.length,10);
  assert.match(full.module,/require\("\.\/components"\)/);
  assert.equal((await compile(doc(widgets.slice(7)))).issue,'');
  assert.ok((await compile(doc([widgets[1].replace('[true,false]','[1,0]')]))).issue);
  assert.ok((await compile(doc([widgets[5].replace(' onPressRight={ui.inc}','')]))).issue);
  assert.ok((await compile(doc([widgets[4].replace('ui.inc','()=>{}')]))).issue);
});

test('unwrap only the redundant host namespace for typed kit events',async()=>{
  const src=hook.replace('return {n,inc,per:328/n}', 'return {ui:{n,inc,per:328/n}}');
  const tag='<View><StepControl value={ui.n} onChange={ui.inc}/></View>';
  const result=await compile(src+'\n\n'+tag);
  assert.equal(result.issue,'');assert.deepEqual(result.fixes,['unwrap usePage.ui']);
  const nested=await compile(src+'\n\n'+tag.replaceAll('ui.','ui.ui.'));
  assert.equal(nested.issue,'');assert.deepEqual(nested.fixes,[]);
  assert.ok((await compile(src+'\n\n'+tag.replace('ui.n','ui.bad'))).issue);
});

test('an embedded interactive component needs no synthesized button, business hook or binding',async()=>{
  const top='export function usePage(){return {}}\n\n<View>';
  const kit=['<Accordion items={[{title:"x",body:"y"}]}/>','<CardDeck cards={[{front:"x",back:"y"}]}/>','<HistoryStepper initial={4} max={10}/>','<QuantityList items={[{label:"x",price:0.2}]}/>','<ChoiceSet options={["a","b"]} max={1}/>','<SwitchRow label="x"/>','<TaskList items={["a"]}/>','<ScoreKeeper leftLabel="x" rightLabel="y"/>'];
  for(const c of kit){
    const doc=top+c+'</View>';
    const out=await compile(doc);assert.equal(out.issue,'');
    assert.ok(out.components.length===1);
    assert.doesNotMatch(out.tsx,/FloatPreviewHost|host\.apps|<Pressable/);
  }
  for(const bad of ['<Accordion items={123}/>','<Unknown data={[]}/>'])assert.ok((await compile(top+bad+'</View>')).issue);
  assert.equal((await compile(top+'<MetricValue value={9} label="x"/></View>')).issue,'');
});
test('kit uses registered styles only, regardless of property spelling',async()=>{
 const tag='<View className="inset stack"><SwitchRow label="a"/></View>';
 const a=await compile(hook+'\n\n'+tag);
 assert.equal(a.issue,'');assert.deepEqual(a.fixes,['className -> kit']);
 assert.equal(a.module,(await compile(hook+'\n\n'+tag.replace('className','kit'))).module);
 assert.ok((await compile(hook+'\n\n'+tag.replace('inset stack','wrong-class'))).issue);
});

test('turn preview and final cannot repeat an unchanged literal patch from cache',async t=>{
  const target=process.env.FLOAT_PREFIX||join(temp,'prefix.js');
  const child=spawn(process.execPath,[fileURLToPath(new URL('./compile.mjs',import.meta.url)),target,'--turns'],
    {stdio:['pipe','pipe','inherit']});
  t.after(()=>{child.stdin.end();child.kill()});
  const out=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  assert.equal((await out.next()).value,'READY');
  async function issue(state,stream,patch){
    const source='export function usePage() { return {} }\n\n<View><Text>Test</Text><Next label="open" '+patch+' /></View>';
    child.stdin.write(JSON.stringify({state,stream,source})+'\n');
    return JSON.parse((await out.next()).value).issue;
  }
  const patch='patch={{group:"a,b"}}';
  assert.equal(await issue({group:'a'},'partial',patch),'');
  for(const s of ['partial','final'])assert.match(await issue({group:'a,b'},s,patch),/UNCHANGED_PATCH/);
  assert.equal(await issue({group:'a,b'},'final',''),'');
  assert.equal(await issue({group:'a,b'},'final','patch={{group:null}}'),'');
  assert.equal(await issue({group:'a,b'},'final','patch={{group:"a,b",active:false}}'),'');
});

test('a free-form local drag interaction can be the sole control of a lesson',async t=>{
  const target=process.env.FLOAT_PREFIX||join(temp,'prefix.js');
  const child=spawn(process.execPath,[fileURLToPath(new URL('./compile.mjs',import.meta.url)),target,'--turns'],
    {stdio:['pipe','pipe','inherit']});
  t.after(()=>{child.stdin.end();child.kill()});
  const out=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  assert.equal((await out.next()).value,'READY');
  const issue=async source=>{
    child.stdin.write(JSON.stringify({state:{},stream:'final',source})+'\n');
    return JSON.parse((await out.next()).value).issue;
  };
  const doc='export function usePage(){const [t,setT]=useState(0.5);return {t,setT}}\n\n'+
    '<View><Scrub label="参数" value={ui.t} onChange={ui.setT}><View><Text>{ui.t}</Text></View></Scrub></View>';
  assert.equal(await issue(doc),'');
  assert.ok(await issue(doc.replace('onChange={ui.setT}','')));
  assert.ok(await issue(doc.replace('value={ui.t}','value="not a number"')));
});

test('an agent may draw arbitrary functions with a numeric Scrub, but a plot alone is not a control',async t=>{
  const target=process.env.FLOAT_PREFIX||join(temp,'prefix.js');
  const child=spawn(process.execPath,[fileURLToPath(new URL('./compile.mjs',import.meta.url)),target,'--turns'],
    {stdio:['pipe','pipe','inherit']});
  t.after(()=>{child.stdin.end();child.kill()});
  const out=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  assert.equal((await out.next()).value,'READY');
  async function check(source){
    child.stdin.write(JSON.stringify({state:{},stream:'final',source})+'\n');
    return JSON.parse((await out.next()).value);
  }
  const plot='<Plot fn={x=>Math.sin(x*ui.a)} mark={1} grid ticks/>';
  const range='<Scrub label="振动" value={ui.a} min={-4} max={4} step={0.1} onChange={ui.setA}/>';
  const src='export function usePage(){const [a,setA]=useState(1);return {a,setA}}\n\n<View>'+plot+range+'</View>';
  const result=await check(src);
  assert.equal(result.issue,'');
  assert.ok(result.components.includes('Plot')&&result.components.includes('Scrub'));
  assert.equal((await check(src.replace(range,''))).issue,'');
  assert.ok((await check(src.replace('x=>Math.sin(x*ui.a)','x=>"invalid"'))).issue);
});

test('Candles stays data-driven and single JSX returns are lifted without a template',async t=>{
  const target=process.env.FLOAT_PREFIX||join(temp,'prefix.js')
  const child=spawn(process.execPath,[fileURLToPath(new URL('./compile.mjs',import.meta.url)),target,'--turns'],{stdio:['pipe','pipe','inherit']})
  t.after(()=>{child.stdin.end();child.kill()})
  const out=createInterface({input:child.stdout})[Symbol.asyncIterator]()
  assert.equal((await out.next()).value,'READY')
  async function check(source){
    child.stdin.write(JSON.stringify({state:{},stream:'final',source})+'\n')
    return JSON.parse((await out.next()).value)
  }
  const doc='export function usePage(){const [p,setP]=useState(7);return (<View><Text>{p}</Text><Candles data={[[4,6,1,3]]} price={p}/><Scrub label="Price" value={p} onChange={setP}/></View>)}'
  const result=await check(doc)
  assert.equal(result.issue,'')
  assert.ok(result.fixes.includes('separate returned View from state hook'))
  assert.ok(result.components.includes('Candles'))
  assert.ok((await check(doc.replace('[[4,6,1,3]]','["bad"]'))).issue)
  assert.ok((await check(doc.replace('return (','if(p>0)return null;return ('))).issue)
})

test('a streamed MDX region consumes live props and never inherits whole page code from cache',async t=>{
  const target=process.env.FLOAT_PREFIX||join(temp,'prefix.js');
  const child=spawn(process.execPath,[fileURLToPath(new URL('./compile.mjs',import.meta.url)),target,'--turns'],{stdio:['pipe','pipe','inherit']});
  t.after(()=>{child.stdin.end();child.kill()});
  const out=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  assert.equal((await out.next()).value,'READY');
  const source='export function usePage(){const [p,setP]=useState(100);return {p,setP}}\n\n<View><Scrub label="Price" value={ui.p} onChange={ui.setP}/></View>';
  async function compilePart(region,body=source){
    child.stdin.write(JSON.stringify({source:body,state:{},stream:'partial',region})+'\n');
    return JSON.parse((await out.next()).value)
  }
  const page=await compilePart(false),piece=await compilePart(true);
  assert.equal(piece.issue,'');
  assert.ok(page.module.includes('const ui = usePage()'));
  assert.ok(piece.module.includes('const ui = props.data'));
  assert.ok(!piece.module.includes('usePage'));
  assert.equal(page.sha,(await compilePart(false)).sha);
  assert.ok((await compilePart(true,source.replace('ui.p','ui.missing'))).issue);
})

test('Taku panel kit and any catalog/custom controls compile freely in turn mode without mandatory Next or Scrub',async t=>{
  const target=process.env.FLOAT_PREFIX||join(temp,'prefix.js');
  const child=spawn(process.execPath,[fileURLToPath(new URL('./compile.mjs',import.meta.url)),target,'--turns'],{stdio:['pipe','pipe','inherit']});
  t.after(()=>{child.stdin.end();child.kill()});
  const out=createInterface({input:child.stdout})[Symbol.asyncIterator]();
  assert.equal((await out.next()).value,'READY');
  async function check(source,stream='final'){
    child.stdin.write(JSON.stringify({state:{},stream,source,region:stream==='partial'})+'\n');
    return JSON.parse((await out.next()).value);
  }
  const panelDoc='export function usePage(){const [p,setP]=useState(18);return {p,setP}}\n\n'+
    '<View style={{gap:10}}>'+
      '<View style={{flexDirection:"row",gap:8}}>'+
        '<StatTile label="咖啡粉" value={ui.p} unit="g" tone="neutral"/>'+
        '<StatTile label="总注水" value={ui.p*15} unit="ml" tone="positive"/>'+
      '</View>'+
      '<RangeMeter value={ui.p} min={10} max={30} label="浓度区间" status="均衡" tone="brand"/>'+
      '<SegmentBar segments={[{label:"闷蒸",value:ui.p*2},{label:"主注",value:ui.p*13}]} legend/>'+
      '<InfoRow label="建议水温" value="92 ℃" detail="浅中烘" highlight divider/>'+
      '<StatusTag label="1:15 黄金比" tone="brand"/>'+
      '<Next label="生成注水步骤"/>'+
    '</View>';
  const ok=await check(panelDoc,'final');
  assert.equal(ok.issue,'');
  for(const name of ['StatTile','RangeMeter','SegmentBar','InfoRow','StatusTag','Next']){
    assert.ok(ok.components.includes(name),'missing '+name);
  }
  // Declarative panel components alone without Next or Scrub now compile freely.
  const noControl=panelDoc.replace('<Next label="生成注水步骤"/>','');
  assert.equal((await check(noControl,'final')).issue,'');
  // Partial region with panel components compiles cleanly for streaming work region.
  const regionOk=await check(noControl,'partial');
  assert.equal(regionOk.issue,'');
  // Previously whitelisted-out components (TaskList, Pressable, useState) now compile in turn mode.
  const freeDoc='export function usePage(){const [n,setN]=useState(0);return {n,inc:()=>setN(v=>v+1)}}\n\n'+
    '<View style={{gap:8}}>'+
      '<TaskList items={["准备滤纸","温杯"]}/>'+
      '<Pressable onPress={ui.inc}><Text>点我 {ui.n}</Text></Pressable>'+
    '</View>';
  const freeOk=await check(freeDoc,'final');
  assert.equal(freeOk.issue,'');
  assert.ok(freeOk.components.includes('TaskList'));

  // Optional SlotImage semantic cutout primitive compiles cleanly in both final and partial region modes.
  const slotDoc='export function usePage(){return {}}\n\n'+
    '<View style={{flexDirection:"row",gap:10,alignItems:"center"}}>'+
      '<SlotImage id="egg" query="煮鸡蛋" width={64} height={64} radius={12}/>'+
      '<StatTile label="蛋白质" value="6.3" unit="g" tone="positive"/>'+
    '</View>';
  const slotFinal=await check(slotDoc,'final');
  assert.equal(slotFinal.issue,'');
  assert.ok(slotFinal.components.includes('SlotImage'));
  const slotRegion=await check(slotDoc,'partial');
  assert.equal(slotRegion.issue,'');
  assert.ok(slotRegion.components.includes('SlotImage'));
})

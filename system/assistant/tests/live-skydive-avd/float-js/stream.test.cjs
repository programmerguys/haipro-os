// Offline React reconciliation tests. Provide Playwright through NODE_PATH.
// Android window geometry and real presentation are verified on the AVD.
'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const req=require('node:module').createRequire(path.resolve(__dirname,'../../../../agent-app/package.json'));
const ts=req('typescript');
const read=file=>fs.readFileSync(file,'utf8');
const js=ts.transpileModule(read(path.join(__dirname,'index.js')),{
  fileName:'index.jsx',
  compilerOptions:{jsx:ts.JsxEmit.React,esModuleInterop:true,target:ts.ScriptTarget.ES2020,module:ts.ModuleKind.CommonJS},
}).outputText;

function installHost({withEvents,geometry}){
  const React=modules.react;
  const node=tag=>React.forwardRef((props,ref)=>{
    const style=typeof props.style==='function'?props.style({pressed:false}):props.style;
    const flat=Object.assign({},...[style].flat(Infinity).filter(Boolean));
    const layout={display:flat.display,minHeight:flat.minHeight};
    if(geometry){
      // Mirror only the RN properties used in the measured hit-region test.
      for(const k of ['position','left','top','right','bottom','width','height','opacity',
        'alignItems','justifyContent'])if(['string','number'].includes(typeof flat[k]))layout[k]=flat[k];
      if(tag==='i')Object.assign(layout,{display:'block',width:props.size,height:props.size});
      if(tag==='div'||tag==='button'){
        layout.display=layout.display||'flex';
        layout.flexDirection=flat.flexDirection||'column';
      }
    }
    let children=props.children;
    if(geometry&&props.contentContainerStyle){
      const css=props.contentContainerStyle;
      layout.flexGrow=flat.flexGrow;
      layout.overflowY='auto';
      children=React.createElement('div',{'data-card-flow':'',style:{
        display:'flex',flexDirection:'column',flexGrow:css.flexGrow,rowGap:css.rowGap,
        paddingTop:css.paddingTop,paddingBottom:css.paddingBottom,
      }},children);
    }
    if(geometry&&flat.marginTop!=null)layout.marginTop=flat.marginTop;
    if(geometry&&flat.rowGap!=null)layout.rowGap=flat.rowGap;
    return React.createElement(tag,{ref,disabled:props.disabled,onClick:props.onPress,
      role:props.accessibilityRole==='progressbar'?'progressbar':props.accessibilityRole==='adjustable'?'slider':undefined,
      'aria-busy':props.accessibilityState?.busy,'aria-disabled':props.accessibilityState?.disabled,
      tabIndex:props.onAccessibilityAction?0:undefined,onKeyDown:props.onAccessibilityAction?e=>{
        if(e.key==='ArrowRight'||e.key==='ArrowLeft')props.onAccessibilityAction({
          nativeEvent:{actionName:e.key==='ArrowRight'?'increment':'decrement'}});
      }:undefined,
      style:layout,'data-native-id':props.nativeID,'aria-label':props.accessibilityLabel},children);
  });
  HTMLElement.prototype.measureLayout=function(_,callback){
    const {x,y,width,height}=this.getBoundingClientRect();
    callback(x,y,width,height);
  };
  HTMLElement.prototype.measure=function(callback){
    const {x,y,width,height}=this.getBoundingClientRect();
    callback(x,y,width,height);
  };
  window.receipts=[];
  window.measures=[];
  window.slot=-1;
  const View=node('div');
  // This host checks transitions and ownership. It does not simulate elapsed
  // animation time; the Android recording is the evidence for rendered motion.
  const animation=()=>({start(){},stop(){},reset(){}});
  class Value {
    constructor(n){this.value=n}
    setValue(n){this.value=n}
    stopAnimation(done){done?.(this.value)}
    interpolate(){return this}
  }
  const events=new EventTarget();
  window.signal=(name,detail)=>events.dispatchEvent(new CustomEvent(name,{detail}));
  modules['react-native']={
    View,ScrollView:node('div'),Text:node('span'),Image:node('img'),Pressable:node('button'),ActivityIndicator:node('i'),
    Animated:{View,Value,subtract:()=>0,sequence:animation,timing:animation,loop:animation,parallel:animation},
    Easing:{bezier:()=>x=>x,in:x=>x,out:x=>x,quad:x=>x*x,linear:x=>x},
    DeviceEventEmitter:withEvents?{addListener(name,fn){
      const invoke=e=>fn(e.detail);
      events.addEventListener(name,invoke);
      return {remove:()=>events.removeEventListener(name,invoke)};
    }}:undefined,
    AccessibilityInfo:{isReduceMotionEnabled:async()=>false,addEventListener:()=>({remove(){}})},
    NativeModules:{StageStore:{
      viewport:()=>440,selected:()=>slot,ready:h=>measures.push(h),report:t=>receipts.push(JSON.parse(t)),close:()=>{slot=-1},
    }},
    AppRegistry:{registerComponent(_,make){
      modules['react-dom/client'].createRoot(document.getElementById('root')).render(React.createElement(make()));
    }},
  };
  window.control=(more)=>(React,require,exports)=>{
    const {StepControl,MetricValue}=require('./components');
    const {View}=require('react-native');
    const h=React.createElement;
    exports.default=()=>{
      const [value,onChange]=React.useState(3);
      return h(React.Fragment,null,h(View,null,h(StepControl,{value,onChange,label:'份数'})),
        more?h(View,null,h(MetricValue,{label:'两倍',value:value*2})):null);
    };
  };
  window.localTool=more=>(React,require,exports)=>{
    const {ChoiceSet}=require('./components');
    const {View,Text}=require('react-native');
    const h=React.createElement;
    exports.default=()=>h(React.Fragment,null,
      h(View,null,h(ChoiceSet,{options:['海棠','梨花','紫藤'],initial:[],max:2,clearable:true})),
      more?h(View,null,h(Text,null,'已经补全')):null);
  };
  // Mimic two successive compiled MDX outputs with the same hook prefix.
  window.code=(name,more=false)=>(React,require,exports)=>{
    const {Text,View,Pressable}=require('react-native');
    const h=React.createElement;
    exports.default=()=>{
      const [n,set]=React.useState(0);
      const first=h(View,null,h(Pressable,{accessibilityLabel:name,onPress:()=>set(x=>x+1)},h(Text,null,name+n)));
      return more?h(React.Fragment,null,first,h(View,null,h(Text,null,'appended-'+name))):h(React.Fragment,null,first);
    };
  };
}

let chromium;
try{({chromium}=require('playwright'))}catch(e){if(e.code!=='MODULE_NOT_FOUND')throw e}
async function setup(t,{withEvents=false,geometry=false}={}){
  const browser=await chromium.launch({headless:true,channel:'chrome'});
  t.after(()=>browser.close());
  const page=await browser.newPage();
  page.setDefaultTimeout(3300);
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  page.on('console',msg=>{if(msg.type()==='error')errors.push(msg.text())});
  await page.route('**/*',r=>r.abort());
  await page.setContent('<main id="root"></main>');
  await page.addScriptTag({content:'window.modules={};window.require=id=>modules[id];'});
  for(const name of ['scheduler','react','react-dom','react-dom/client']){
    const file=path.join(path.dirname(req.resolve(name)),'cjs',name.replace('/','-')+'.production.js');
    await page.addScriptTag({content:'((exports)=>{'+read(file)+'\n})(modules["'+name+'"]={})'});
  }
  await page.evaluate(installHost,{withEvents,geometry});
  await page.evaluate(x=>{modules['./components.json']=x},JSON.parse(read(path.join(__dirname,'components.json'))));
  for(const part of ['plot','candles','controls','readouts','panel-kit','transitions','tools','discovery']){
    const source=read(path.join(__dirname,part+'.js'));
    const content=ts.transpileModule(source,{fileName:part+'.jsx',compilerOptions:{
      jsx:ts.JsxEmit.React,esModuleInterop:true,target:ts.ScriptTarget.ES2020,module:ts.ModuleKind.CommonJS,
    }}).outputText;
    await page.addScriptTag({content:'((exports)=>{'+content+'\n})(modules["./'+part+'"]={})'});
  }
  await page.addScriptTag({content:'((exports)=>{'+js+'\n})({})'});
  const state=()=>page.evaluate(()=>receipts.at(-1));
  const match=(slot,revision,label)=>page.waitForFunction(([s,r,l])=>{
    const now=receipts.at(-1);
    return now?.slot===s&&now.revision===r&&measures.length>0&&(!l||now.items.some(v=>v.label===l));
  },[slot,revision,label]).catch(async e=>{throw new Error(JSON.stringify({message:e.message,slot,revision,label,errors,report:await state()}))});
  return {page,state,match,errors};
}
test('streamed slots keep hooks, targets and selection across hidden updates and failures',{
  skip:chromium?false:'Set NODE_PATH to an offline Playwright installation',
},async t=>{
  const {page,state,match,errors}=await setup(t);
  await page.evaluate(()=>__liveFloatStart(['a','b','c','d'],-1,null));
  await match(-1,0);
  assert.deepEqual((await state()).slots.map(s=>s.samples),[0,0,0,0]);
  await page.evaluate(()=>{window.slot=0});
  await match(0,0);
  await page.evaluate(()=>__liveFloatMount(0,code('A'),true));
  await match(0,1,'A0');
  assert.equal((await state()).complete,false);
  await page.getByRole('button',{name:'A',exact:true}).click();
  await match(0,1,'A1');
  const target=await page.getByRole('button',{name:'A',exact:true}).elementHandle();
  const before=await page.evaluate(()=>measures.length);
  await page.evaluate(()=>__liveFloatMount(1,code('B'),false));
  await match(0,2,'A1');
  await page.waitForFunction(n=>measures.length>n,before);
  assert.deepEqual((await state()).slots.map(s=>s.complete),[false,true,false,false]);
  await page.evaluate(()=>__liveFloatMount(0,code('A',true),false));
  await match(0,3,'appended-A');
  assert.equal((await state()).complete,true);
  assert.equal((await state()).samples,2);
  assert.equal(await target.evaluate(v=>v.isConnected&&v.textContent==='A1'),true);
  await page.evaluate(()=>{window.slot=1});
  await match(1,3,'B0');
  await page.getByRole('button',{name:'B',exact:true}).click();
  await match(1,3,'B1');
  await page.evaluate(()=>__liveFloatFail(2));
  await match(1,4,'B1');
  await page.evaluate(()=>{window.slot=2});
  await match(2,4,'未能加载此工具');
  assert.equal((await state()).failed,true);
  await page.evaluate(()=>{window.slot=0});
  await match(0,4,'A1');
  await page.evaluate(()=>{window.slot=3;__liveFloatMount(3,control(false),true)});
  await match(3,5,'3');
  const step=page.getByRole('button',{name:'增加份数',exact:true});
  await step.click();
  await match(3,5,'4');
  const originalStep=await step.elementHandle();
  await page.evaluate(()=>__liveFloatMount(3,control(true),false));
  await match(3,6,'8');
  assert.equal(await originalStep.evaluate(node=>node.isConnected),true);
  await step.click();
  await match(3,6,'10');
  await page.evaluate(()=>{window.slot=2;__liveFloatMount(2,localTool(false),true)});
  await match(2,7,'0/2');
  const pick=page.getByRole('button',{name:'梨花',exact:true});
  await pick.click();
  await match(2,7,'1/2');
  const chip=await pick.elementHandle();
  await page.evaluate(()=>__liveFloatMount(2,localTool(true),false));
  await match(2,8,'已经补全');
  assert.equal(await chip.evaluate(n=>n.isConnected),true);
  await match(2,8,'1/2');
  await page.getByRole('button',{name:'紫藤'}).click();
  await match(2,8,'2/2');
  assert.ok(await page.getByRole('button',{name:'海棠'}).isDisabled());
  await page.getByRole('button',{name:'清空'}).click();
  await match(2,8,'0/2');
  assert.deepEqual(errors,[]);
});

test('Next freezes the current choice and accepts only the next generation',{
  skip:chromium?false:'Set NODE_PATH to an offline Playwright installation',
},async t=>{
  const {page,state,match,errors}=await setup(t);
  await page.evaluate(()=>{
    window.card=value=>(React,require,exports)=>{
      const {Next}=require('./components'),{View,Text}=require('react-native');
      const h=React.createElement;
      exports.default=()=>h(React.Fragment,null,h(View,null,
        h(Text,null,'【合计】'),h(Next,{label:value,intent:'select',patch:{key:value}})));
    };
    __liveFloatStart(['open'],-1,null,false,true);
  });
  await page.waitForFunction(()=>receipts.at(-1)?.slot===-1);
  await page.evaluate(()=>{window.slot=0});
  await match(0,0);
  await page.evaluate(()=>__liveFloatMount(0,card('A'),false,1,{'【合计】':'94 元'}));
  await match(0,1,'94 元');
  const button=page.getByRole('button',{name:'A',exact:true});
  await button.evaluate(el=>{el.click();el.click()});
  await page.waitForFunction(()=>receipts.at(-1)?.event?.intent==='select');
  const e=(await state()).event;
  assert.equal(e.action_id,'1:1');
  assert.deepEqual(e.patch,{key:'A'});
  assert.equal(await button.isDisabled(),true);
  await page.evaluate(()=>{
    __liveFloatMount(0,card('future'),false,3);
    __liveFloatMount(0,card('B'),false,2,{'【合计】':'109 元'});
    __liveFloatMount(0,card('late'),false,1);
    __liveFloatMount(0,card('duplicate'),false,2);
  });
  await match(0,2,'109 元');
  assert.equal(await page.getByRole('button',{name:'B',exact:true}).isEnabled(),true);
  assert.equal(await button.count(),0);
  assert.deepEqual(errors,[]);
});

test('only the tapped Next shows progress, with duplicate labels, retries and stale signals',{
  skip:chromium?false:'Set NODE_PATH to an offline Playwright installation',
},async t=>{
  const {page,state,match,errors}=await setup(t,{withEvents:true});
  await page.evaluate(()=>{
    window.options=message=>(React,require,exports)=>{
      const {Next}=require('./components'),{View,Text}=require('react-native');
      const h=React.createElement;
      const choice=key=>h(Next,{label:'选择',intent:'pick',patch:{key},variant:'quiet'},
        h(View,null,h(Text,null,key)));
      exports.default=()=>h(React.Fragment,null,h(View,null,
        h(Text,null,message),choice('left'),choice('right')));
    };
    __liveFloatStart(['工具'],-1,null,false,true);
  });
  await page.waitForFunction(()=>receipts.at(-1)?.slot===-1);
  await page.evaluate(()=>{window.slot=0;signal('LiveFloatSelection',0)});
  await match(0,0);
  const rail=page.getByRole('progressbar');
  assert.equal(await rail.count(),1);
  await page.evaluate(()=>__liveFloatMount(0,options('before'),true,1));
  await match(0,1,'before');
  assert.equal((await state()).loading.stage,'rendering');
  assert.equal(await rail.count(),1);
  await page.evaluate(()=>__liveFloatMount(0,options('before'),false,1));
  await match(0,2,'before');
  assert.equal(await rail.count(),0);
  const choices=page.getByRole('button',{name:'选择',exact:true});
  const close=page.getByRole('button',{name:'收起浮层',exact:true});
  const buttons=()=>choices.evaluateAll(nodes=>nodes.map(n=>[n.disabled,n.getAttribute('aria-busy')==='true']));
  const idle=[[false,false],[false,false]];
  const right=[[true,false],[true,true]];
  const waitStage=stage=>page.waitForFunction(s=>receipts.at(-1)?.loading?.stage===s,stage);
  const events=()=>page.evaluate(()=>[...new Set(receipts.map(r=>r.event?.action_id).filter(Boolean))]);
  assert.deepEqual(await buttons(),idle);
  const original=await choices.nth(1).elementHandle();
  await choices.evaluateAll(([a,b])=>{b.click();a.click();b.click()});
  await page.waitForFunction(()=>receipts.at(-1)?.event?.intent==='pick');
  assert.deepEqual(await buttons(),right);
  assert.equal(await rail.count(),1);
  assert.equal(await choices.first().locator('i').count(),0);
  assert.equal(await choices.last().locator('i').count(),1);
  assert.ok(await close.isEnabled());
  assert.deepEqual((await state()).event.patch,{key:'right'});
  assert.deepEqual(await events(),['1:1']);
  await waitStage('waiting');
  await page.evaluate(async()=>{
    for(const stamp of ['0:1','0:3','1:2'])signal('LiveFloatStarted',stamp);
    await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)));
  });
  assert.equal((await state()).loading.stage,'waiting');
  await page.evaluate(()=>signal('LiveFloatStarted','0:2'));
  await waitStage('streaming');
  assert.deepEqual(await buttons(),right);
  assert.equal(await original.evaluate(node=>node.isConnected),true);
  assert.ok((await state()).items.some(it=>it.label==='before'));
  assert.deepEqual(await events(),['1:1']);
  await page.evaluate(()=>__liveFloatFail(0));
  await match(0,3,'before');
  assert.ok((await state()).failed);
  assert.equal((await state()).loading,null);
  assert.deepEqual(await buttons(),idle);
  assert.equal(await rail.count(),0);
  assert.equal(await choices.locator('i').count(),0);
  await choices.first().click();
  await waitStage('waiting');
  assert.deepEqual(await buttons(),[[true,true],[true,false]]);
  assert.deepEqual((await state()).event.patch,{key:'left'});
  assert.deepEqual(await events(),['1:1','1:2']);
  await page.evaluate(()=>__liveFloatMount(0,options('after'),false,2));
  await match(0,4,'after');
  assert.equal((await state()).loading,null);
  assert.deepEqual(await buttons(),idle);
  assert.equal(await rail.count(),0);
  assert.equal(await choices.locator('i').count(),0);
  assert.equal(await original.evaluate(node=>node.isConnected),false);
  await choices.last().click();
  await waitStage('waiting');
  await close.click();
  assert.equal(await page.evaluate(()=>window.slot),-1);
  assert.deepEqual(errors,[]);
});

test('nested Next places feedback over a trailing or explicitly marked caption, not the row centre',{
  skip:chromium?false:'Set NODE_PATH to an offline Playwright installation',
},async t=>{
  const {page,state,match,errors}=await setup(t,{withEvents:true,geometry:true});
  await page.addStyleTag({content:'button {margin:0; padding:0; border:0}'});
  await page.evaluate(()=>{
    window.rows=(React,require,exports)=>{
      const {Next}=require('./components'),{View,Text}=require('react-native');
      const h=React.createElement;
      const label=(value,left,nativeID)=>h(Text,{nativeID,
        style:{position:'absolute',left,top:20,width:52,height:24,color:'#181818'}},value);
      const row=(name,marked)=>h(Next,{label:'参加',intent:'join',patch:{name},variant:'quiet',
        style:{position:'relative',width:320,height:64,alignItems:'stretch'}},
        h(View,{style:{position:'relative',width:320,height:64}},
          label(name,112,'person'),
          h(View,{style:{position:'absolute',left:marked?176:248,top:8,width:64,height:48}},
            label('算进来',6,marked?'action-caption':undefined)),
          marked?label('2 人',260,'count'):null));
      exports.default=()=>h(React.Fragment,null,h(View,null,row('小夏',false),row('小周',true)));
    };
    __liveFloatStart(['分摊'],-1,null,false,true);
  });
  await page.waitForFunction(()=>receipts.at(-1)?.slot===-1);
  await page.evaluate(()=>{window.slot=0;signal('LiveFloatSelection',0)});
  await match(0,0);
  await page.evaluate(()=>__liveFloatMount(0,rows,false,1));
  await match(0,1,'小夏');
  const choices=page.getByRole('button',{name:'参加',exact:true});
  const center=async node=>{
    const b=await node.boundingBox();
    return {x:b.x+b.width/2,y:b.y+b.height/2};
  };
  for(const [i,person] of ['小夏','小周'].entries()){
    const chosen=choices.nth(i),other=choices.nth(1-i);
    const caption=chosen.getByText('算进来',{exact:true});
    const nameNode=chosen.locator('[data-native-id="person"]');
    const spot=await center(caption);
    const boxes=(await state()).items.filter(r=>r.type==='button'&&r.label==='参加')
      .sort((a,b)=>a.y-b.y);
    assert.deepEqual(boxes[i].face,spot);
    const rowBox=await chosen.boundingBox();
    await caption.click();
    await page.waitForFunction(name=>receipts.at(-1)?.event?.patch?.name===name,person);
    assert.deepEqual(await center(chosen.locator('i')),spot);
    assert.deepEqual(await chosen.boundingBox(),rowBox);
    assert.equal(await caption.evaluate(n=>getComputedStyle(n).opacity),'0');
    assert.equal(await nameNode.evaluate(n=>getComputedStyle(n).opacity),'1');
    const nameBox=await nameNode.boundingBox();
    assert.ok((await chosen.locator('i').boundingBox()).x>=nameBox.x+nameBox.width);
    if(i===1)assert.equal(await chosen.getByText('2 人').evaluate(n=>getComputedStyle(n).opacity),'1');
    assert.equal(await other.getByText('算进来').evaluate(n=>getComputedStyle(n).opacity),'1');
    assert.equal(await other.locator('i').count(),0);
    await page.evaluate(()=>__liveFloatFail(0));
    await match(0,i+2,'小夏');
    assert.equal(await caption.evaluate(n=>getComputedStyle(n).opacity),'1');
    assert.equal(await chosen.locator('i').count(),0);
  }
  assert.deepEqual(errors,[]);
});

test('region patches preserve the active slider, avoid rebuilding siblings, and unlock only on the final receipt',{
  skip:chromium?false:'Set NODE_PATH to an offline Playwright installation',
},async t=>{
  const {page,state,match,errors}=await setup(t,{withEvents:true});
  await page.evaluate(()=>{
    window.calls={};
    window.region=name=>(React,require,exports)=>{
      const {Text,View}=require('react-native'),{Next,Scrub}=require('./components');
      const h=React.createElement;
      exports.default=({data})=>{
        calls[name]=(calls[name]||0)+1;
        const content=name==='price'
          ?h(Scrub,{label:'range',value:data.p,onChange:data.setP,min:0,max:20,step:1})
          :name==='options'
            ?[h(Next,{key:1,label:'one'}),h(Next,{key:2,label:'two'})]
            :h(Text,null,name+':'+data.p);
        return h(React.Fragment,null,h(View,null,content));
      };
    };
    __liveFloatStart(['example'],-1,null,false,true);
  });
  await page.waitForFunction(()=>receipts.at(-1)?.slot===-1);
  await page.evaluate(()=>{window.slot=0;signal('LiveFloatSelection',0)});
  await match(0,0);
  const input=page.getByRole('slider');
  const first=page.getByRole('button',{name:'one'});
  const second=page.getByRole('button',{name:'two'});
  const counts=()=>page.evaluate(()=>({...calls}));
  const busy=async()=>{
    assert.ok(await first.isDisabled()&&await second.isDisabled());
    assert.equal(await first.locator('i').count(),0);
    assert.equal(await second.locator('i').count(),1);
    assert.equal(await input.getAttribute('aria-disabled'),'false');
  };
  await page.evaluate(()=>{
    __liveFloatPatch(0,2,true,{bad:region('future')});
    __liveFloatPatch(0,1,true,{b:region('before'),a:region('price'),c:region('options')},8);
  });
  await match(0,1,'before:8');
  assert.equal((await state()).loading.stage,'rendering');
  assert.ok(await first.isDisabled());
  const handle=await input.elementHandle();
  await input.press('ArrowLeft');
  await match(0,1,'before:7');
  const before=await counts();
  await page.evaluate(()=>__liveFloatPatch(0,1,false,{}));
  await match(0,2,'before:7');
  assert.deepEqual(await counts(),before);
  assert.ok(await second.isEnabled());
  await page.evaluate(()=>{
    __liveFloatPatch(0,1,false,{b:region('duplicate')});
    __liveFloatPatch(0,2,false,{b:region('unrequested')});
    __liveFloatMount(0,code('mixed'),false,2);
  });
  await second.click();
  await page.waitForFunction(()=>receipts.at(-1)?.event?.label==='two');
  assert.equal((await state()).event.action_id,'1:1');
  await busy();
  await input.press('ArrowRight');
  await match(0,2,'before:8');
  const clickCounts=await counts();
  await page.evaluate(()=>{
    __liveFloatPatch(0,2,true,{b:region('new'),d:region('last')},19);
    __liveFloatPatch(0,1,false,{a:null});
  });
  await match(0,3,'new:8');
  assert.equal((await state()).loading.stage,'rendering');
  assert.deepEqual(await counts(),{...clickCounts,new:1,last:1});
  await busy();
  await input.press('ArrowRight');
  await match(0,3,'last:9');
  await match(0,3,'new:9');
  assert.ok(await handle.evaluate(el=>el.isConnected));
  const labels=await page.locator('span, [role="slider"]').allTextContents();
  assert.ok(labels.indexOf('new:9')<labels.indexOf('one')&&labels.indexOf('two')<labels.indexOf('last:9'));
  const beforeDelete=await counts();
  await page.evaluate(()=>__liveFloatPatch(0,2,false,{d:null}));
  await match(0,4,'new:9');
  assert.equal((await state()).loading,null);
  assert.equal(await page.getByText('last:9').count(),0);
  assert.ok(await first.isEnabled()&&await second.isEnabled());
  assert.deepEqual(await counts(),beforeDelete);
  assert.ok(await handle.evaluate(el=>el.isConnected));
  await first.click();
  await page.waitForFunction(()=>receipts.at(-1)?.event?.label==='one');
  assert.equal((await state()).event.action_id,'2:2');
  assert.deepEqual(errors,[]);
});

test('regional card gives spare height to sibling gaps and preserves slider and button positions',{
  skip:chromium?false:'Set NODE_PATH to an offline Playwright installation',
},async t=>{
  const {page,match,errors}=await setup(t,{withEvents:true,geometry:true});
  await page.evaluate(()=>{
    window.block=(name,height)=>(React,require,exports)=>{
      const h=React.createElement,{View}=require('react-native'),{Scrub,Next}=require('./components');
      exports.default=({data})=>h(React.Fragment,null,h(View,null,
        name==='price'?h(View,null,h(Scrub,{label:'price',value:data.p,onChange:data.setP,min:0,max:10})):
        name==='ask'?h(Next,{label:'continue'}):h(View,{style:{height}})));
    };
    __liveFloatStart(['practice'],-1,null,false,true);
  });
  await match(-1,0);
  await page.evaluate(()=>{window.slot=0;signal('LiveFloatSelection',0)});
  await match(0,0);
  await page.evaluate(()=>__liveFloatPatch(0,1,true,{sum:block('total',36),a:block('price')},5));
  await match(0,1);
  const boxes=()=>page.locator('[data-card-flow]').evaluate(node=>{
    const list=Array.from(node.children,c=>c.getBoundingClientRect());
    return {slider:list[1].top,footer:list.at(-1).top,inset:node.getBoundingClientRect().bottom-list.at(-1).bottom,
      gap:list[2]?.top-list[1].bottom,controlGap:list[1].top-list[0].bottom};
  });
  const start=(await boxes()).slider;
  await page.evaluate(()=>__liveFloatPatch(0,1,false,{b:block('explanation',32),c:block('diagram',104),d:block('ask')}));
  await match(0,2);
  const regular=await boxes();
  assert.equal(regular.slider,start);
  assert.equal(regular.controlGap,10);
  assert.equal(regular.inset,20);
  assert.ok(regular.gap>=10);
  await page.getByRole('button',{name:'continue'}).click();
  await page.evaluate(()=>__liveFloatPatch(0,2,true,{b:block('explanation',56),c:null}));
  await match(0,3);
  const sparse=await boxes();
  assert.equal(sparse.slider,start);
  assert.equal(sparse.footer,regular.footer);
  assert.ok(sparse.gap>regular.gap);
  assert.deepEqual(errors,[]);
});

test('action mode keeps the input mounted as the work area changes shape',{
  skip:chromium?false:'Set NODE_PATH to an offline Playwright installation',
},async t=>{
  const {page,match,errors}=await setup(t,{withEvents:true,geometry:true});
  await page.evaluate(()=>{
    window.part=name=>(React,require,exports)=>{
      const h=React.createElement,{Text,View}=require('react-native'),{Scrub,Next}=require('./components');
      exports.default=({data})=>h(React.Fragment,null,h(View,null,
        name==='input'?h(View,null,h(Text,null,'Count '+data.p),
          h(Scrub,{label:'count',value:data.p,onChange:data.setP,min:1,max:8,step:1})):
        name==='action'?h(Next,{label:'split'}):name==='next'?h(Next,{label:'check'}):
        name==='measure'?h(View,{style:{height:166}},h(Text,null,'Water '+data.p*270)):
        h(View,{style:{height:166,flexDirection:'row'}},[54,81,135].map(x=>h(View,{key:x},h(Text,null,'Add '+data.p*x))))));
    };
    __liveFloatStart(['demo'],-1,null,false,true,true);
  });
  await match(-1,0);
  await page.evaluate(()=>{window.slot=0;signal('LiveFloatSelection',0)});
  await match(0,0);
  await page.evaluate(()=>__liveFloatPatch(0,1,false,{input:part('input'),work:part('measure'),q:part('action')},2));
  await match(0,1,'Water 540');
  const knob=page.getByRole('slider'),node=await knob.elementHandle();
  await knob.press('ArrowRight');
  await match(0,1,'Water 810');
  await page.getByRole('button',{name:'split'}).click();
  await page.evaluate(()=>__liveFloatPatch(0,2,true,{work:part('split')}));
  await match(0,2,'Add 162');
  assert.equal(await page.getByText('Water 810').count(),0);
  await page.evaluate(()=>__liveFloatPatch(0,2,false,{q:part('next')}));
  await match(0,3,'Add 405');
  assert.ok(await node.evaluate(el=>el.isConnected));
  assert.equal(await page.getByText('Count 3').count(),1);
  await knob.press('ArrowRight');
  await match(0,3,'Add 216');
  assert.deepEqual(errors,[]);
});

// RN host for ephemeral, independently authored components. No business state.
import React from 'react';
import {createPlot} from './plot';
import {createCandles} from './candles';
import {createTools} from './tools';
import {createDiscovery} from './discovery';
import {createControls} from './controls';
import {createReadouts} from './readouts';
import {createPanelKit,TAKU,fontFor} from './panel-kit';
import catalog from './components.json';
import {AppRegistry,NativeModules,View,Text,Image,Pressable,ScrollView,TextInput,ActivityIndicator,AccessibilityInfo,Animated,Easing,DeviceEventEmitter} from 'react-native';

const store=NativeModules.StageStore;
let progress=null;
let hostMotion=false;
const views=new Map();
let slotImageState={};
const slotImageListeners=new Set();
function subscribeSlotImages(fn){
  slotImageListeners.add(fn);
  return ()=>slotImageListeners.delete(fn);
}
function getSlotImagesSnapshot(){return slotImageState;}
function applySlotImagesPayload(raw){
  let p=raw;
  if(typeof raw==='string'){try{p=JSON.parse(raw);}catch{return;}}
  if(!p||typeof p!=='object')return;
  const i=Number.isInteger(p.slot)?p.slot:selected;
  if(i<0||i>3)return;
  const turn=Number.isInteger(p.turn)&&p.turn>0?p.turn:0;
  const prev=slotImageState[i];
  if(turn>0&&prev&&prev.turn>turn)return;
  const reset=turn>0&&prev&&turn>prev.turn;
  const images=reset?{}:{...(prev?.images||{})};
  const missing=reset?{}:{...(prev?.missing||{})};
  if(p.images&&typeof p.images==='object'){
    for(const [k,uri] of Object.entries(p.images)){
      if(typeof uri==='string'&&/^data:image\/(?:jpeg|jpg|png|webp);base64,/.test(uri)){
        images[k]=uri;
        delete missing[k];
      }
    }
  }
  if(Array.isArray(p.missing)){
    for(const k of p.missing){
      if(typeof k==='string'&&!images[k])missing[k]=true;
    }
  }
  slotImageState={...slotImageState,[i]:{turn:turn||prev?.turn||0,images,missing}};
  for(const fn of slotImageListeners)fn();
}
globalThis.__liveFloatPatchImages=applySlotImagesPayload;
function seedSlotImages(i){
  if(i<0||!store.slotImages)return;
  try{
    const raw=store.slotImages(i);
    if(raw)applySlotImagesPayload(raw);
  }catch{}
}
function SlotImage({id,query,width=64,height=64,radius=12,resizeMode='cover',style}){
  const slot=React.useContext(Slot);
  const all=React.useSyncExternalStore(subscribeSlotImages,getSlotImagesSnapshot);
  const entry=slot>=0?all[slot]:null;
  const uri=id?entry?.images?.[id]:null;
  const isMissing=!!(id&&entry?.missing?.[id]);
  const [failed,setFailed]=React.useState(false);
  const [pulse]=React.useState(()=>new Animated.Value(0.55));
  const [fade]=React.useState(()=>new Animated.Value(0));
  const safeW=Number.isFinite(Number(width))&&Number(width)>0?Math.min(320,Number(width)):64;
  const safeH=Number.isFinite(Number(height))&&Number(height)>0?Math.min(320,Number(height)):64;
  const safeRadius=Number.isFinite(Number(radius))&&Number(radius)>=0?Number(radius):12;
  React.useEffect(()=>{
    setFailed(false);
  },[uri]);
  React.useEffect(()=>{
    if(uri||isMissing||failed||!hostMotion){pulse.setValue(0.72);return;}
    const loop=Animated.loop(Animated.sequence([
      Animated.timing(pulse,{toValue:1,duration:650,useNativeDriver:true,isInteraction:false}),
      Animated.timing(pulse,{toValue:0.48,duration:650,useNativeDriver:true,isInteraction:false}),
    ]));
    loop.start();
    return ()=>loop.stop();
  },[uri,isMissing,failed,pulse]);
  React.useEffect(()=>{
    if(!uri||failed)return;
    if(!hostMotion){fade.setValue(1);return;}
    fade.setValue(0);
    const anim=Animated.timing(fade,{toValue:1,duration:220,easing:Easing.out(Easing.quad),useNativeDriver:true,isInteraction:false});
    anim.start();
    return ()=>anim.stop();
  },[uri,failed,fade]);
  if(!id||isMissing||failed)return null;
  return <View accessible={!!query} accessibilityLabel={query||id} style={[{
    width:safeW,height:safeH,borderRadius:safeRadius,overflow:'hidden',backgroundColor:TAKU.fillInset,flexShrink:0,
  },style]}>
    {uri?<Animated.View style={{width:'100%',height:'100%',opacity:fade}}>
      <Image source={{uri}} resizeMode={resizeMode} onError={()=>setFailed(true)}
        style={{width:'100%',height:'100%'}}/>
    </Animated.View>:<Animated.View style={{width:'100%',height:'100%',backgroundColor:TAKU.fillControl,opacity:pulse}}/>}
  </View>;
}
let selected=0;
let latestItems=[];
const Slot=React.createContext(0);
const TurnContext=React.createContext(null);
const ActionRegion=React.createContext(null);
const PinMetaContext=React.createContext(null);

// The touch target may be a whole row. Prefer an explicitly marked action
// caption or an isolated trailing control, not the centre of the hit area.
function resolveFace({box,labels}){
  if(!box)return null;
  const only=labels.length===1;
  const explicit=labels.find(t=>t.marked);
  const trailing=labels.filter(({item:r})=>
    r.x>=box.x+box.w*.60 && r.w<=box.w*.40 &&
    Math.abs(r.y+r.h/2-box.y-box.h/2)<Math.max(9,box.h*.25));
  const face=explicit || (only?labels[0]:trailing.length===1?trailing[0]:null);
  if(!face)return null;
  const {item:r,id,ink}=face;
  const cx=r.x+r.w/2,cy=r.y+r.h/2;
  if(cx<box.x||cx>box.x+box.w||cy<box.y||cy>box.y+box.h)return null;
  box.face={x:cx,y:cy};
  return {id,x:cx-box.x,y:cy-box.y,ink};
}
const ScrollOrigin=React.createContext(null);
let root, scheduled=null, serial=0, lastEvent=null, commits=0;
function note(immediate=false){
  if (scheduled!==null){
    if(immediate!==true)return;
    cancelAnimationFrame(scheduled);
  }
  function readLayout(){
    scheduled=null;
    if(!root) return;
    const items=[],regions=new Map();
    const slot=selected, snapshot=progress;
    const listing=Array.from(views).filter(([,e])=>e.slot===slot);
    let count=listing.length;
    const batch=++serial;
    const finish=()=>{
      if (--count>0 || !root || batch!==serial || slot!==selected || snapshot!==progress) return;
      const status=snapshot?.slots[slot] || emptyStatus;
      for(const [owner,group] of regions){
        if(group.box&&!group.box.disabled)owner.face=resolveFace(group);
      }
      latestItems=items;
      store.report(JSON.stringify({items,event:lastEvent,batch,slot,
        ...(snapshot?.interactiveTurns ? {interactiveTurns:true,loading:snapshot.loading}:{}),
        revision:snapshot?.revision??revision,slots:snapshot?.slots,...status}));
    };
    if (!count) { finish(); return }
    for (const [id,entry] of listing) {
      entry.node.measureLayout(root,(x,y,w,h)=>{
        if(views.get(id)===entry && w>0 && h>0){
          // Fabric measureLayout is in content coordinates, even after scrolling.
          const offset=entry.scroll?.current;
          const item={type:entry.type,label:entry.label,disabled:entry.disabled,
            x:x-(offset?.x||0),y:y-(offset?.y||0),w,h};
          if(entry.value)item.value=entry.value;
          items.push(item);
          if(entry.owner){
            const group=regions.get(entry.owner)??{labels:[]};
            if(entry.type==='button')group.box=item;
            else if(entry.type==='text')group.labels.push({id,item,ink:entry.ink,marked:entry.marked});
            regions.set(entry.owner,group);
          }
        }
        finish();
      },finish);
    }
  }
  if(immediate===true) readLayout();
  else scheduled=requestAnimationFrame(readLayout);
}
function label(v) {
  if(typeof v==='number'||typeof v==='string')return String(v);
  if(Array.isArray(v))return v.map(label).join('');
  return labelOfElement(v);
}
function labelOfElement(v){return v&&v.props?label(v.props.children):''}
// Substitute display strings at render time, never interpolate them into JS.
function boundText(children,values) {
  if(!values)return children;
  if(Array.isArray(children))return children.map(v=>boundText(v,values));
  if(typeof children!=='string')return children;
  return children.replace(/【[^【】]+】/g,k=>Object.prototype.hasOwnProperty.call(values,k)?values[k]:k);
}
function observed(Component,type){
  return React.forwardRef((props,outer)=>{
    const ref=React.useRef(null);
    const slot=React.useContext(Slot);
    const scroll=React.useContext(ScrollOrigin);
    React.useImperativeHandle(outer,()=>ref.current);
    const turn=React.useContext(TurnContext);
    const children=type==='text'?boundText(props.children,turn?.values):props.children;
    const owner=React.useContext(ActionRegion);
    const caption=type!=='text'?(props.accessibilityLabel||label(children)):label(children);
    React.useLayoutEffect(()=>{
      if(!ref.current) return;
      views.set(ref,{slot,scroll,node:ref.current,type,label:caption,disabled:!!props.disabled,
        value:type==='plot'||type==='slider'||type==='candles'?props.accessibilityValue:undefined,
        owner,marked:props.nativeID==='action-caption',ink:props.style?.color});
      note();
      return ()=>{views.delete(ref);note()};
    });
    const extra={children};
    if(type==='text'&&owner&&turn?.target===owner&&owner.face?.id===ref){
      extra.style=[props.style,{opacity:0}];
    }
    if(type==='button')extra.onPress=(event)=>{
      const previous=lastEvent;
      lastEvent={label:caption,serial:commits+1,slot};
      if(props.onPress&&props.onPress(event)===false)lastEvent=previous;
      else commits++;
      note();
    };
    if(type==='button' && typeof props.style!=='function'){
      extra.style=({pressed})=>[props.style, pressed && !props.disabled && {opacity:.62}];
    }
    return <Component {...props} {...extra} ref={ref} collapsable={false}
      onLayout={e=>{if(props.onLayout)props.onLayout(e);note()}} />;
  });
}
const Label=observed(Text,'text');
const Tap=observed(Pressable,'button');
const DragRegion=observed(View,'slider');
// Native components share the same observed touch and text endpoints as raw MDX.
const observedNodes={Text:Label,Pressable:Tap};
const controls=createControls(observedNodes);
const readouts=createReadouts(observedNodes);
function SparkleGlyph({color}){
  return <View style={{width:14,height:14,alignItems:'center',justifyContent:'center',marginRight:6}}>
    <View style={{position:'absolute',width:2,height:12,borderRadius:1,backgroundColor:color}}/>
    <View style={{position:'absolute',width:12,height:2,borderRadius:1,backgroundColor:color}}/>
    <View style={{width:5,height:5,borderRadius:1,backgroundColor:color,transform:[{rotate:'45deg'}]}}/>
  </View>;
}
// A continuation describes a single user decision. The host owns sequencing;
// model-authored documents cannot supply code to execute on a later turn.
function Next({label,intent,patch={},variant='primary',children,style}) {
  const turn=React.useContext(TurnContext);
  const token=React.useRef({}).current;
  const active=turn?.target===token;
  const disabled=!turn||turn.locked;
  const filled=variant==='primary';
  const surface=filled?TAKU.ink:variant==='quiet'?'transparent':TAKU.fillControl;
  const simple=children==null||typeof children==='string';
  label=boundText(label,turn?.values);
  const text=children||label;
  return <ActionRegion.Provider value={token}><Tap accessibilityLabel={label} accessibilityRole="button" disabled={disabled}
    accessibilityState={{disabled,busy:active}}
    onPress={()=>{
      if (!disabled&&turn.claim(token)) {
        lastEvent={...lastEvent,turn:turn.id,revision:turn.revision,action_id:turn.id+':'+lastEvent.serial,
          intent:intent||label,patch};
      } else return false;
    }}
    style={({pressed})=>[{minHeight:44,paddingHorizontal:16,paddingVertical:10,flexDirection:'row',alignItems:'center',
      justifyContent:'center',borderRadius:TAKU.radiusPill,backgroundColor:surface},style,
      pressed&&!disabled&&{opacity:.80,...(turn?.motion?{transform:[{scale:.98}]}:{})}]}>
    {simple?<>
      {filled&&!active?<SparkleGlyph color={TAKU.textOnPrimary}/>:null}
      <Label style={{fontFamily:fontFor(text,'medium'),fontSize:15,lineHeight:22,fontWeight:'500',includeFontPadding:false,
        opacity:active?0:1,color:filled?TAKU.textOnPrimary:TAKU.ink}}>{text}</Label>
    </>:children}
    {active?<TapFeedback face={token.face} simple={simple} filled={filled} motion={turn.motion}/>:null}
  </Tap></ActionRegion.Provider>;
}

// An overlay never participates in flex sizing. Keep the original text node,
// accessibility label and touch rectangle intact throughout the request.
function TapFeedback({face,simple,filled,motion}) {
  const [show]=React.useState(()=>new Animated.Value(motion?0:1));
  React.useLayoutEffect(()=>{
    if(!motion){show.setValue(1);return}
    const enter=Animated.timing(show,{toValue:1,duration:130,useNativeDriver:true,isInteraction:false});
    enter.start();
    return ()=>enter.stop();
  },[motion,show]);
  // A pale outline glyph on white needs a stronger active stroke.
  const ink=face?.ink&&/^#[b-eB-E][0-9a-fA-F][b-eB-E][0-9a-fA-F][b-eB-E][0-9a-fA-F]$/.test(face.ink)
    ?'#50545B':face?.ink??(simple&&filled?'#FFFFFF':'#18191B');
  const position=face?{left:face.x-10,top:face.y-10,width:20,height:20}:
    simple?{left:0,right:0,top:0,bottom:0}:{right:0,top:0};
  return <View pointerEvents="none" accessible={false} importantForAccessibility="no-hide-descendants"
      style={[{position:'absolute',alignItems:'center',justifyContent:'center'},position]}>
    <Animated.View style={[!simple&&!face&&{width:24,height:24,alignItems:'center',justifyContent:'center',
      backgroundColor:'#FFFFFF',borderRadius:12,borderWidth:1,borderColor:'#DDDFE1'},
      {opacity:show,transform:[{scale:show.interpolate({inputRange:[0,1],outputRange:[.72,1]})}]}]}>
      {motion?<ActivityIndicator size={simple?20:16} color={ink}/>:
        <Text style={{color:ink,fontSize:16,includeFontPadding:false}}>···</Text>}
    </Animated.View>
  </View>;
}

// The rail represents activity, not a percentage of output tokens. Motion is
// bounded until the corresponding device commit. It never holds back a frame.
function TurnRail({loading,failed,motion}) {
  const [fill]=React.useState(()=>new Animated.Value(.07));
  const [opacity]=React.useState(()=>new Animated.Value(loading?1:0));
  const [width,setWidth]=React.useState(0);
  const previous=React.useRef(null);
  const turn=loading?.turn,stage=loading?.stage;
  React.useLayoutEffect(()=>{
    const before=previous.current;
    previous.current=turn;
    const to=(value,toValue,duration)=>Animated.timing(value,{toValue,duration,
      easing:Easing.bezier(.16,.74,.28,1),useNativeDriver:true,isInteraction:false});
    let animation;
    if(turn!=null){
      if(turn!==before)fill.setValue(.07);
      opacity.setValue(1);
      // The initial response accelerates locally. Only the first model delta
      // unlocks the longer run, and a compiled preview advances the final part.
      const [target,ms]=stage==='rendering'?[.955,580]:stage==='streaming'?[.9,2700]:[.50,1450];
      if(!motion){fill.setValue(target);return}
      animation=to(fill,target,ms);
    } else if(before!=null&&!failed&&motion){
      animation=Animated.sequence([to(fill,1,115),to(opacity,0,200)]);
    } else {
      opacity.setValue(0);
      return;
    }
    animation.start();
    return ()=>animation.stop();
  },[turn,stage,failed,motion,fill,opacity]);
  return <Animated.View pointerEvents="none" accessibilityRole={loading?'progressbar':undefined}
    accessible={!!loading} accessibilityLabel={loading?'正在生成':undefined}
    onLayout={e=>setWidth(e.nativeEvent.layout.width)}
    style={{position:'absolute',height:2.5,left:18,right:18,bottom:0,opacity,
      backgroundColor:TAKU.fillInset,overflow:'hidden',borderRadius:2}}>
    {width>0?<Animated.View style={{height:2.5,borderRadius:2,backgroundColor:TAKU.brand,
      transform:[{translateX:fill.interpolate({inputRange:[0,1],outputRange:[-width,0]})}]}}/>:null}
  </Animated.View>;
}
// Scrub is a horizontal gesture surface. Its caller may draw the entire
// control; omitting children opts into Taku's RangeScale tick-bar numeric control.
function Scrub({label,value,onChange,min=0,max=1,step,style,children}) {
  const turn=React.useContext(TurnContext);
  const pinMeta=React.useContext(PinMetaContext);
  const width=React.useRef(0);
  React.useLayoutEffect(()=>{
    if(pinMeta)pinMeta.setScrub({label:String(label||''),min,max,step:step>0?step:1});
  },[pinMeta,label,min,max,step]);
  const span=max-min;
  const disabled=!!(turn?.locked&&!turn.regional)||!Number.isFinite(span)||span<=0;
  const clamp=x=>Math.max(0,Math.min(1,x));
  const ratio=disabled?0:clamp((value-min)/span);
  const ticks=29;
  const activeTick=Math.round(ratio*(ticks-1));
  const increment=step>0?step:span/20;
  function update(v){
    if(disabled||!Number.isFinite(v))return;
    const next=step>0?min+Math.round((v-min)/step)*step:v;
    onChange(Number(Math.max(min,Math.min(max,next)).toFixed(8)));
  }
  function change(event){
    const pad=children==null?6:0;
    if(width.current>2*pad)update(min+span*clamp((event.nativeEvent.locationX-pad)/(width.current-2*pad)));
  }
  return <DragRegion style={[style,{minHeight:48}]} accessible accessibilityRole="adjustable"
    accessibilityLabel={label} accessibilityState={{disabled}}
    accessibilityValue={{min:0,max:100,now:Math.round(ratio*100),text:String(value)}}
    accessibilityActions={[{name:'increment'},{name:'decrement'}]}
    onAccessibilityAction={e=>{
      const action=e.nativeEvent.actionName;
      if(action==='increment'||action==='decrement')update(value+(action==='increment'?increment:-increment));
    }}
    onLayout={e=>{width.current=e.nativeEvent.layout.width}}
    onStartShouldSetResponder={()=>!disabled}
    onResponderGrant={change} onResponderMove={change} onResponderRelease={change}
    onResponderTerminationRequest={()=>false}>
    <View pointerEvents="none">{children??<View style={{paddingVertical:0,gap:4}}>
      <View style={{flexDirection:'row',alignItems:'baseline',justifyContent:'space-between'}}>
        <Label style={{fontFamily:fontFor(label,'medium'),fontSize:13,lineHeight:17,color:TAKU.textTertiary,fontWeight:'500',includeFontPadding:false}}>{label}</Label>
        <Label style={{fontFamily:'TakuDisplay',fontSize:17,lineHeight:21,color:TAKU.ink,fontWeight:'500',fontVariant:['tabular-nums'],includeFontPadding:false}}>{value}</Label>
      </View>
      <View style={{height:18,flexDirection:'row',alignItems:'center',justifyContent:'space-between',paddingHorizontal:2}}>
        {Array.from({length:ticks},(_,i)=>{
          const isMarker=i===activeTick;
          const filled=i<activeTick;
          return <View key={i} style={{
            width:isMarker?3.5:2,
            height:isMarker?18:11,
            borderRadius:2,
            backgroundColor:isMarker?TAKU.brand:filled?TAKU.ink:TAKU.tickInactive,
          }}/>;
        })}
      </View>
      <View style={{flexDirection:'row',justifyContent:'space-between'}}>
        <Text style={{fontFamily:'TakuDisplay',fontSize:11,lineHeight:13,color:TAKU.textQuaternary,fontVariant:['tabular-nums'],includeFontPadding:false}}>{min}</Text>
        <Text style={{fontFamily:'TakuDisplay',fontSize:11,lineHeight:13,color:TAKU.textQuaternary,fontVariant:['tabular-nums'],includeFontPadding:false}}>{max}</Text>
      </View>
    </View>}</View>
  </DragRegion>;
}
const Plot=createPlot({Text:Label,Frame:observed(View,'plot')});
const Candles=createCandles({Frame:observed(View,'candles')});
const components={Next,Scrub,Plot,Candles,SlotImage,...controls,...readouts,...createPanelKit(observedNodes),...createDiscovery(observedNodes),
  ...createTools(observedNodes,controls,readouts)};
for (const name of Object.keys(catalog)) {
  if(!components[name])throw new Error('Missing floating component: '+name);
}
const libraries={
  './components':components,
  'react':React,
  'react-native':{View,Text:Label,Pressable:Tap,ScrollView,TextInput,ActivityIndicator},
  '../livekit':{Ink:Label}
};
// Keep a single React component identity across append-only MDX versions.
// The compiler accepts only the identical hook prefix for continuations.
function load(factory){
  const exports={};
  factory(React,id=>libraries[id],exports);
  return exports.default;
}
const shell={width:'100%',flexShrink:0,backgroundColor:TAKU.surface,borderRadius:TAKU.radiusCard,borderWidth:1,borderColor:TAKU.separator,overflow:'hidden'};
// Android chooses the free space once, relative to the pressed annotation.
// Keep the outer frame and first row stable as streaming adds more sections.
function frameStyle(_single) {
  const limit=store.viewport?.();
  const height=Number.isFinite(limit)&&limit>0?limit:500;
  return {minHeight:56,maxHeight:height};
}
const controlGap=8;
const cardFlow={paddingTop:8,paddingBottom:8,rowGap:8};
function hasSlider(node){
  return node?.type===Scrub || (node?.type===View&&React.Children.toArray(node.props.children).some(hasSlider));
}
function Body({shown=true,children}){
  const offset=React.useRef({x:0,y:0});
  function onScroll(e){
    offset.current=e.nativeEvent.contentOffset;
    note();
  }
  return <ScrollView style={{display:shown?'flex':'none',flexGrow:0,flexShrink:1}}
    contentContainerStyle={cardFlow}
    showsVerticalScrollIndicator
    contentInsetAdjustmentBehavior="never" keyboardShouldPersistTaps="handled"
    overScrollMode="never" scrollEventThrottle={32} onScroll={onScroll}
    onContentSizeChange={note}>
    <ScrollOrigin.Provider value={offset}>{children}</ScrollOrigin.Provider>
  </ScrollView>;
}
function parseIconRows(raw){
  if(typeof raw!=='string')return null;
  const rows=raw.trim().split('/');
  if(rows.length!==8)return null;
  let lit=0;
  for(const row of rows){
    if(row.length!==8)return null;
    for(let i=0;i<8;i++){
      const c=row[i];
      if(c==='#'||c==='*')lit++;
      else if(c!=='.')return null;
    }
  }
  return lit>0?rows:null;
}
function DotMark({iconMatrix}){
  const rows=React.useMemo(()=>parseIconRows(iconMatrix),[iconMatrix]);
  if(rows){
    return <View style={{width:24,height:24,marginRight:8,flexDirection:'column',justifyContent:'space-between'}}>
      {rows.map((row,y)=><View key={y} style={{width:24,height:3,flexDirection:'row',alignItems:'center'}}>
        {Array.from(row,(ch,x)=><View key={x} style={{width:3,height:3,alignItems:'center',justifyContent:'center'}}>
          {ch==='.'?null:<View style={{width:2.15,height:2.15,borderRadius:1.1,backgroundColor:ch==='*'?TAKU.brand:TAKU.ink}}/>}
        </View>)}
      </View>)}
    </View>;
  }
  return <View style={{width:14,height:14,flexDirection:'row',flexWrap:'wrap',gap:3,alignItems:'center',justifyContent:'center',marginRight:8}}>
    <View style={{width:4.5,height:4.5,borderRadius:2.25,backgroundColor:TAKU.ink}}/>
    <View style={{width:4.5,height:4.5,borderRadius:2.25,backgroundColor:TAKU.brand}}/>
    <View style={{width:4.5,height:4.5,borderRadius:2.25,backgroundColor:TAKU.ink,opacity:0.48}}/>
    <View style={{width:4.5,height:4.5,borderRadius:2.25,backgroundColor:TAKU.ink}}/>
  </View>;
}
function PinGlyph({color}){
  return <View style={{width:16,height:16,alignItems:'center',justifyContent:'center',transform:[{rotate:'35deg'}]}}>
    <View style={{width:9,height:2,borderRadius:1,backgroundColor:color}}/>
    <View style={{width:5.5,height:5.5,backgroundColor:color,marginTop:-0.5,borderBottomLeftRadius:1,borderBottomRightRadius:1}}/>
    <View style={{width:1.8,height:5,borderBottomLeftRadius:1,borderBottomRightRadius:1,backgroundColor:color,marginTop:-0.5}}/>
  </View>;
}
function Header({title,iconMatrix,pending=false,pinned=false,onPin,children}){
  return <View style={{height:56,paddingLeft:18,paddingRight:10,flexDirection:'row',alignItems:'center',flexShrink:0,
    borderBottomWidth:1,borderBottomColor:TAKU.fillInset}}>
    <DotMark iconMatrix={iconMatrix}/>
    <Text numberOfLines={1} style={{flexShrink:1,fontFamily:fontFor(title,'medium'),fontSize:15,fontWeight:'500',includeFontPadding:false,color:TAKU.ink}}>{title}</Text>
    <View style={{flex:1}}/>
    {pending?<ActivityIndicator size={16} color={TAKU.textTertiary} accessibilityLabel="正在生成" style={{marginRight:4}}/>:null}
    {onPin?<Tap accessibilityLabel={pinned?'已固定到桌面':'固定到桌面'} accessibilityRole="button"
      accessibilityState={{selected:pinned}} onPress={onPin}
      style={({pressed})=>[{height:48,width:42,alignItems:'center',justifyContent:'center'},pressed&&{opacity:.72,transform:[{scale:.94}]}]}>
      <View style={{width:32,height:32,alignItems:'center',justifyContent:'center',borderRadius:16,
        backgroundColor:pinned?TAKU.brand:TAKU.fillInset}}>
        <PinGlyph color={pinned?TAKU.textOnPrimary:TAKU.ink}/>
      </View>
    </Tap>:null}
    <Tap accessibilityLabel="关闭浮层" accessibilityRole="button" onPress={()=>store.close()}
      style={{height:48,width:42,alignItems:'center',justifyContent:'center'}}>
      <View style={{width:32,height:32,alignItems:'center',justifyContent:'center',borderRadius:16,backgroundColor:TAKU.fillInset}}>
        <Text style={{fontSize:20,includeFontPadding:false,color:TAKU.ink}}>×</Text>
      </View>
    </Tap>
    {children}
  </View>
}
let latest, notify, revision=0;
globalThis.__liveFloatApply=factory=>{
  latest=load(factory);
  revision++;
  if (notify) notify(revision);
};
globalThis.__liveFloatRegister=(factory, label)=>{
  latest=load(factory);
  const data={};
  function Content(){
    return latest({data});
  }
  function FloatSurface(){
    const [version,update]=React.useState(revision);
    React.useLayoutEffect(()=>{
      notify=update;
      return ()=>{notify=undefined};
    },[]);
    React.useLayoutEffect(()=>{
      let first=requestAnimationFrame(()=>{
        if(!root || version!==revision)return;
        root.measure((_x,_y,_w,h)=>{
          if(version===revision&&h>0)store.ready(Math.ceil(h));
          note();
        });
      });
      return ()=>cancelAnimationFrame(first);
    },[version]);
    return <View ref={node=>{root=node}} collapsable={false}
      onLayout={note}
      style={[shell,frameStyle(!!label)]}>
      {label?<Header title={label}/>:null}
      <Body>
        <Content/>
        {label&&!version?<View style={{flexGrow:1,minHeight:36,justifyContent:'center',paddingBottom:12}}>
          <ActivityIndicator size={20} color="#66666A" accessibilityLabel="正在补充操作"/>
        </View>:null}
      </Body>
    </View>
  }
  AppRegistry.registerComponent('LiveFloat',()=>FloatSurface);
};

// A new, complete top-level View appears in place as soon as it is available.
// Only new nodes animate. Reconciliation never hides the previous controls.
const emptyStatus={samples:0,complete:false,failed:false};
// The user-generated root describes content, not a second viewport. Keep a
// declared height as a minimum so overflowing actions remain scrollable.
// Densely composed action views have a finite height. Use native text
// fitting for their short captions, and let component rows share the
// available space instead of drawing through the persistent action.
function hasTextDescendant(node){
  if(!React.isValidElement(node))return false;
  if(node.type===Label||node.type===Text||node.type===Scrub||node.type===Next)return true;
  if(node.props?.children==null)return false;
  return React.Children.toArray(node.props.children).some(hasTextDescendant);
}
function fitAction(node,root=true,inRow=false){
  if(!React.isValidElement(node))return node;
  const {style,children}=node.props;
  const raw=Array.isArray(style)?Object.assign({},...style):style||{};
  if(node.type===Label){
    const size=Number(raw.fontSize)||15;
    const textVal=label(children);
    const bigNumber=size>=22&&textVal.length<=12;
    const lh=Math.max(Math.ceil(size*1.35),typeof raw.lineHeight==='number'?raw.lineHeight:0);
    return React.cloneElement(node,{
      adjustsFontSizeToFit:bigNumber,minimumFontScale:.82,
      ...(bigNumber?{numberOfLines:1}:{}),
      style:[style,{includeFontPadding:false,flexShrink:inRow?1:0,lineHeight:lh}],
    });
  }
  if(node.type!==View)return node;
  const hasText=hasTextDescendant(node);
  const limits={minWidth:0};
  if(hasText){
    // Strip fixed heights on any text-bearing container so content adapts naturally and never overlaps.
    if(typeof raw.height==='number')limits.height=undefined;
    if(typeof raw.maxHeight==='number')limits.maxHeight=undefined;
    if(!inRow&&(typeof raw.flex==='number'||typeof raw.flexBasis==='number')){
      limits.flex=undefined;
      limits.flexBasis=undefined;
      limits.flexGrow=0;
      limits.flexShrink=0;
    }else if(inRow){
      limits.flexShrink=1;
    }
  }else{
    limits.flexShrink=1;
  }
  // Only clamp overly large padding/gap values so authored spacing breathes comfortably.
  for(const key of ['padding','paddingTop','paddingBottom','paddingVertical','gap','rowGap']){
    const cap=key.endsWith('ap')?16:18;
    if(typeof raw[key]==='number'&&raw[key]>cap)limits[key]=cap;
  }
  if(root)Object.assign(limits,{width:'100%',maxWidth:'100%'});
  return React.cloneElement(node,{style:[style,limits]},
    React.Children.map(children,child=>fitAction(child,false,raw.flexDirection==='row')));
}

function Block({fade,style,afterFirst=false,...props}){
  const turn=React.useContext(TurnContext);
  const box=turn && style && typeof style.height==='number'
    ? [style,{height:undefined,minHeight:turn.actionViews?undefined:style.height,maxHeight:undefined}] : style;
  const revealOnMount=React.useRef(fade).current;
  const [opacity]=React.useState(()=>new Animated.Value(revealOnMount ? .42 : 1));
  React.useLayoutEffect(()=>{
    if(!revealOnMount)return;
    const reveal=Animated.timing(opacity,{toValue:1,duration:150,useNativeDriver:true,isInteraction:false});
    reveal.start();
    return ()=>reveal.stop();
  },[opacity,revealOnMount]);
  const paired=afterFirst&&React.Children.toArray(props.children).some(hasSlider);
  const margin=paired?controlGap-cardFlow.rowGap:undefined;
  let content=turn?.actionViews ? fitAction(props.children) : props.children;
  if(turn?.regional&&content?.type===View){
    const {style:layout,children}=content.props;
    const spacing=layout?.rowGap??layout?.gap??0;
    if(!Array.isArray(layout)&&(layout?.flexDirection??'column')==='column'&&
       spacing<controlGap&&React.Children.count(children)>1&&
       React.Children.toArray(children).some(child=>child?.type===Scrub)){
      content=React.cloneElement(content,{style:[layout,{rowGap:controlGap}]});
    }
  }
  return <Animated.View {...props} style={[box,margin!=null&&{marginTop:margin},{opacity}]}>
    {content}
  </Animated.View>;
}

// The publisher guarantees that a streamed continuation has an identical
// hook prefix. Keep the host component identity for the entire slot lifetime.
const Tool=React.memo(function Tool({part,animate,afterFirst}){
  const tree=part.render({data:part.data});
  if(tree?.type!==React.Fragment)return tree;
  return React.Children.map(tree.props.children,child=>
    child?.type===View ? <Block {...child.props} fade={animate} afterFirst={afterFirst}/> : child);
});

// Each compiled region is stateless. Keep the shared input outside the patch
// map so a replacement can never reset a drag to the model's earlier snapshot.
const Region=React.memo(function Region({render,data,afterFirst}){
  return <Tool part={{render,data}} animate={false} afterFirst={afterFirst}/>;
});
const renderIds=new WeakMap();
let nextRenderId=1;
function renderKey(key,fn){
  let id=renderIds.get(fn);
  if(!id){id=nextRenderId++;renderIds.set(fn,id);}
  return key+':'+id;
}
function isFooterKey(key,footerSet){
  if(footerSet&&footerSet.length)return footerSet.includes(key);
  return key==='q'||key==='action'||key==='next';
}
function RegionalCard({part,shown,turnValue,failed,samples,interactiveTurns,startedHas,pinReporter}){
  const [p,setP]=React.useState(part.initial);
  const pRef=React.useRef(p);
  pRef.current=p;
  const data=React.useMemo(()=>({p,setP}),[p]);
  const scrubRef=React.useRef({label:'',min:0,max:100,step:1});
  const pinMeta=React.useMemo(()=>({setScrub:info=>{
    scrubRef.current=info;
    if(pinReporter)pinReporter({p:pRef.current,scrub:info,turn:part.turn});
  }}),[part.turn,pinReporter]);
  React.useLayoutEffect(()=>{
    if(pinReporter)pinReporter({p,scrub:scrubRef.current,turn:part.turn});
  },[p,part.turn,pinReporter]);
  const entries=Array.from(part.regions);
  const middle=entries.filter(([k])=>!isFooterKey(k,part.footer));
  const footer=entries.filter(([k])=>isFooterKey(k,part.footer));
  return <View style={{display:shown?'flex':'none',flexShrink:1,flexGrow:0}}>
    <PinMetaContext.Provider value={pinMeta}>
      <TurnContext.Provider value={turnValue}>
        <Body shown={true}>
          {middle.map(([key,render],idx)=>
            <Region key={renderKey(key,render)} render={render} data={data} afterFirst={idx>0}/>)}
          {failed?<Label style={{marginHorizontal:22,marginBottom:16,fontSize:15,color:'#656569'}}>
            {samples?'剩余内容未能加载':'未能加载此工具'}
          </Label>:null}
        </Body>
        {footer.length?<View style={{flexShrink:0,paddingTop:8,paddingBottom:12,backgroundColor:TAKU.surface,
          borderTopWidth:1,borderTopColor:TAKU.separator}}>
          {footer.map(([key,render])=><Region key={renderKey(key,render)} render={render} data={data} afterFirst={false}/>)}
        </View>:null}
      </TurnContext.Provider>
    </PinMetaContext.Provider>
  </View>;
}

globalThis.__liveFloatStart=(labels,index,factory,pending=false,interactiveTurns=false,actionViews=false)=>{
  slotImageState={};
  // This registry stores code & progress only; every tool owns its own hooks.
  let current={revision:0,parts:labels.map(()=>null),slots:labels.map(()=>emptyStatus)};
  const snapshot=()=>current;
  const listeners=new Set();
  function subscribe(listener){
    listeners.add(listener);
    return ()=>listeners.delete(listener);
  }
  function put(i,part,status){
    const parts=current.parts.slice(),slots=current.slots.slice();
    parts[i]=part;
    slots[i]=status;
    current={revision:current.revision+1,parts,slots};
    for(const listener of listeners)listener();
  }
  const waiting=new Map();
  const started=new Set();
  function loadState(i,state){
    if(!interactiveTurns||i<0)return null;
    const slot=state.slots[i];
    const request=waiting.get(i);
    if(request&&request.turn===slot.turn&&!slot.complete&&!slot.failed)
      return {turn:slot.turn,stage:'rendering'};
    if(request || (!state.parts[i]&&!slot.failed)){
      const turn=request?.turn??1;
      return {turn,stage:started.has(i)?'streaming':'waiting'};
    }
    if(!slot.failed&&!slot.complete)return {turn:slot.turn,stage:'rendering'};
    return null;
  }
  function claim(i,part,token){
    if(!interactiveTurns||current.parts[i]?.turn!==part.turn||waiting.has(i)||store.selected()!==i)return false;
    if(part.regions&&!current.slots[i].complete)return false;
    waiting.set(i,{token,turn:part.turn+1});
    started.delete(i);
    current={...current};
    for(const fn of listeners)fn();
    return true;
  }
  globalThis.__liveFloatMount=(i,chunk,more=false,turn=0,values=null,regional=false)=>{
    // Both payload types use the same verified Android split entry and slot.
    if(regional){
      const descriptors={};
      chunk(React,id=>libraries[id],descriptors);
      return globalThis.__liveFloatPatch(i,turn,more,descriptors.regions,descriptors.initial,descriptors.footer);
    }
    if(current.parts[i]?.regions)return;
    const old=current.parts[i]?.turn??0;
    if (interactiveTurns) {
      if(!Number.isSafeInteger(turn)||turn<1||turn<old||turn>old+1||
          (turn===old&&current.slots[i].complete))return;
      if(turn>old){waiting.delete(i);started.delete(i)}
    }
    const part={render:load(chunk),turn,values,data:current.parts[i]?.data??{}};
    put(i,part,{samples:current.slots[i].samples+1,complete:!more,failed:false,...(interactiveTurns?{turn}:{})});
  };
  globalThis.__liveFloatPatch=(i,turn,more,updates,initial=0,footer=null)=>{
    if(!interactiveTurns||!Number.isInteger(i)||i<0||i>=labels.length||
       !Number.isSafeInteger(turn)||turn<1||typeof more!=='boolean'||
       !updates||typeof updates!=='object'||Array.isArray(updates))return;
    const part=current.parts[i],slot=current.slots[i],old=part?.turn??0;
    if((part&&!part.regions)||turn<old||turn>old+1||
       (turn===old&&(slot.complete||slot.failed))||
       (turn>1&&waiting.get(i)?.turn!==turn))return;
    const regions=new Map(part?.regions);
    for(const [key,factory] of Object.entries(updates)){
      if(factory===null){regions.delete(key);continue}
      if(typeof factory!=='function')return;
      const render=load(factory);
      if(typeof render!=='function')return;
      regions.set(key,render);
    }
    const footerKeys=Array.isArray(footer)?footer.filter(k=>typeof k==='string'):(part?.footer??null);
    // A partial render keeps the original button's busy token. Only Next is
    // locked until the final receipt, including an empty completion patch.
    if(!more){waiting.delete(i);started.delete(i)}
    put(i,{regions,turn,initial:part?part.initial:initial,footer:footerKeys},
      {samples:slot.samples+1,complete:!more,failed:false,turn});
  };
  globalThis.__liveFloatFail=i=>{
    started.delete(i);
    waiting.delete(i);
    put(i,current.parts[i],{...current.slots[i],complete:false,failed:true});
  };
  // A warm, empty surface has no active tool and a zero revision.
  if(index!==-1||factory!==null)globalThis.__liveFloatMount(index,factory,pending);

  function Group(){
    const [slot,switchTo]=React.useState(()=>store.selected());
    const state=React.useSyncExternalStore(subscribe,snapshot);
    const [motion,setMotion]=React.useState(false);
    const [pinnedSlots,setPinnedSlots]=React.useState({});
    const [iconSlots,setIconSlots]=React.useState({});
    const livePinData=React.useRef({});
    const generation=React.useRef(0);
    const reportPinData=React.useCallback(i=>info=>{
      livePinData.current[i]=info;
    },[]);
    const togglePin=React.useCallback(()=>{
      if(slot<0)return;
      const already=!!pinnedSlots[slot];
      let meta={};
      try{meta=JSON.parse(store.meta?.()||'{}');}catch{}
      const cardId=meta.id||('pin-'+String(meta.sessionId||labels[slot]||'card'));
      if(already){
        const ok=store.unpin?store.unpin(cardId):false;
        if(ok)setPinnedSlots(prev=>({...prev,[slot]:false}));
        return;
      }
      const live=livePinData.current[slot]||{};
      const ignore=new Set(['关闭浮层','收起浮层','固定到桌面','已固定到桌面']);
      const sliders=latestItems.filter(it=>it.type==='slider');
      const inSlider=it=>sliders.some(s=>it.x+it.w/2>=s.x&&it.x+it.w/2<=s.x+s.w&&it.y+it.h/2>=s.y&&it.y+it.h/2<=s.y+s.h);
      const sorted=latestItems.filter(it=>it.type==='text'&&it.label&&!ignore.has(it.label)&&!inSlider(it))
        .sort((a,b)=>a.y-b.y||a.x-b.x);
      const nextBtn=latestItems.find(it=>it.type==='button'&&!ignore.has(it.label));
      const previewTexts=[];
      for(const it of sorted){
        const t=String(it.label).trim();
        if(!t||t===nextBtn?.label)continue;
        if(!previewTexts.includes(t))previewTexts.push(t);
        if(previewTexts.length>=12)break;
      }
      const payload={
        id:cardId,
        slot,
        title:labels[slot]||meta.label||'工具卡',
        request:meta.request||'',
        sessionId:meta.sessionId||'',
        ...(iconSlots[slot]||meta.iconMatrix?{iconMatrix:iconSlots[slot]||meta.iconMatrix}:{}),
        p:typeof live.p==='number'&&Number.isFinite(live.p)?live.p:undefined,
        scrub:live.scrub||null,
        turn:live.turn||1,
        texts:previewTexts,
        nextLabel:nextBtn?.label||'',
        pinnedAt:Date.now(),
      };
      const ok=store.pin?store.pin(JSON.stringify(payload)):false;
      if(ok)setPinnedSlots(prev=>({...prev,[slot]:true}));
    },[slot,pinnedSlots,iconSlots]);
    React.useLayoutEffect(()=>{
      let alive=true;
      const update=value=>{hostMotion=!value;if(alive)setMotion(!value)};
      AccessibilityInfo.isReduceMotionEnabled().then(update,()=>{});
      const subscription=AccessibilityInfo.addEventListener('reduceMotionChanged',update);
      return ()=>{alive=false;subscription.remove()};
    },[]);
    React.useLayoutEffect(()=>{
      // An installation is not a selection. Only the native control chooses
      // which title, body and hit targets are visible, even on a cache hit.
      const events=DeviceEventEmitter?.addListener('LiveFloatSelection',i=>{
        if(Number.isInteger(i) && i>=-1 && i<labels.length)switchTo(i);
      });
      const first=interactiveTurns&&DeviceEventEmitter?.addListener('LiveFloatStarted',value=>{
        if(typeof value!=='string')return;
        const [i,id]=value.split(':').map(Number);
        if(i!==store.selected()||!Number.isInteger(i)||i<0||i>=labels.length)return;
        const live=loadState(i,current);
        if(!live||live.turn!==id||live.stage!=='waiting')return;
        started.add(i);
        current={...current};
        for(const fn of listeners)fn();
      });
      const iconSub=DeviceEventEmitter?.addListener('LiveFloatIcon',value=>{
        if(typeof value!=='string')return;
        const sep=value.indexOf(':');
        if(sep<=0)return;
        const i=Number(value.slice(0,sep));
        const mat=value.slice(sep+1);
        if(Number.isInteger(i)&&i>=0&&i<labels.length&&parseIconRows(mat)){
          setIconSlots(prev=>prev[i]===mat?prev:{...prev,[i]:mat});
        }
      });
      const slotImgSub=DeviceEventEmitter?.addListener('LiveFloatSlotImages',applySlotImagesPayload);
      const timer=setInterval(()=>{
        const next=store.selected();
        if(next!==slot)switchTo(next);
      },events?200:32);
      return ()=>{events?.remove();if(first)first.remove();iconSub?.remove();slotImgSub?.remove();clearInterval(timer)};

    },[slot]);
    React.useLayoutEffect(()=>{
      if(slot<0)return;
      seedSlotImages(slot);
      try{
        const meta=JSON.parse(store.meta?.()||'{}');
        if(meta.iconMatrix&&parseIconRows(meta.iconMatrix)){
          setIconSlots(prev=>prev[slot]===meta.iconMatrix?prev:{...prev,[slot]:meta.iconMatrix});
        }
      }catch{}
    },[slot]);
    const measure=React.useCallback(()=>{
      const token=++generation.current;
      const read=()=>{
        if(token!==generation.current||!root||state!==snapshot())return;
        root.measure((_x,_y,_w,h)=>{
          if(token!==generation.current||state!==snapshot()||!root)return;
          const next=store.selected();
          if(next!==slot){switchTo(next);return}
          if(h>0){
            if(store.readyAt)store.readyAt(Math.ceil(h),state.revision,slot);
            else store.ready(Math.ceil(h));
          }
          note(!!store.readyAt);
        });
      };
      // Fabric's layout effect can synchronously read the committed layout.
      // Wait for a frame only on runtimes without the revision-aware bridge.
      if(store.readyAt)read();else requestAnimationFrame(read);
    },[slot,state]);
    React.useLayoutEffect(()=>{
      selected=slot;
      progress={revision:state.revision,slots:state.slots,interactiveTurns,loading:loadState(slot,state)};
      const next=store.selected();
      if(next!==slot)switchTo(next);
      else measure(); // A hidden slot update still needs its own native receipt.
      return ()=>{generation.current++};
    },[measure]);
    const status=state.slots[slot]||emptyStatus;
    return <View ref={node=>{root=node}} collapsable={false} onLayout={measure}
      style={[shell,frameStyle(labels.length===1)]}>
      {slot>=0?<Slot.Provider value={slot}>
        <Header title={labels[slot]} iconMatrix={iconSlots[slot]} pinned={!!pinnedSlots[slot]} onPin={store.pin?togglePin:undefined}
          pending={!interactiveTurns&&status.samples>0&&!status.complete&&!status.failed}>
          {interactiveTurns?<TurnRail key={slot} loading={loadState(slot,state)} failed={status.failed} motion={motion}/>:null}
        </Header>
      </Slot.Provider>:null}
      {state.parts.map((part,i)=>{
        const entry=state.slots[i];
        const turnValue=interactiveTurns&&part?{id:part.turn,revision:state.revision,values:part.values,
          actionViews,spread:false,
          regional:!!part.regions,locked:waiting.has(i)||!!part.regions&&!entry.complete,
          target:waiting.get(i)?.token,motion,claim:token=>claim(i,part,token)}:null;
        if(part?.regions){
          return <Slot.Provider key={i} value={i}>
            <RegionalCard key="regions" part={part} shown={i===slot} turnValue={turnValue}
              failed={entry.failed} samples={entry.samples} interactiveTurns={interactiveTurns}
              startedHas={started.has(i)} pinReporter={reportPinData(i)}/>
          </Slot.Provider>;
        }
        return <Slot.Provider key={i} value={i}>
          <Body key={part?.turn??0} shown={i===slot}>
            <TurnContext.Provider value={turnValue}>
            {part?<Tool part={part} animate={motion&&i===slot&&entry.samples>1&&(!interactiveTurns||part.turn===1)}/>:null}
            {!part&&!entry.failed&&i===slot?(interactiveTurns?
              <View style={{paddingHorizontal:22,paddingTop:20,paddingBottom:24}} pointerEvents="none">
                <Text accessibilityLiveRegion="polite" style={{fontSize:14,color:'#595C60'}}>
                  {started.has(i)?'正在生成界面…':'正在准备…'}
                </Text>
              </View>:
              <ActivityIndicator style={{height:122}} size={24} color="#171717" accessibilityLabel="正在生成"/>):null}
            {entry.failed?<Label style={{marginHorizontal:22,marginBottom:24,fontSize:15,color:'#656569'}}>
              {entry.samples?'剩余内容未能加载':'未能加载此工具'}
            </Label>:null}
            </TurnContext.Provider>
          </Body>
        </Slot.Provider>;
      })}
    </View>;
  }
  AppRegistry.registerComponent('LiveFloat',()=>Group);
};

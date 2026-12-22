import React from 'react';
import {View} from 'react-native';
import {history,move,quantities,adjust,money,priceOf,completion} from './transitions';

const ink='#191A19',muted='#606462',faint='#F1F2F2';
const row={flexDirection:'row',alignItems:'center'};
const center={alignItems:'center',justifyContent:'center'};
const base={fontSize:16,lineHeight:22,includeFontPadding:false,color:ink};
const numeric={...base,fontWeight:'500',fontVariant:['tabular-nums']};
const small={...base,color:muted,fontSize:14,lineHeight:20};
const large={...numeric,fontSize:38,lineHeight:46,letterSpacing:-.8};

// Controlled variants preserve the existing contract. With no callback the
// same view updates its own value and keeps it across streaming re-renders.
function local(Component,field,event,initial,change){
  return function LocalControl(props) {
    const [state,set]=React.useState(()=>props[field]??initial(props));
    if(props[event])return <Component {...props}/>;
    return <Component {...props} {...{[field]:state,[event]:change?()=>set(change):set}}/>;
  };
}
export function createTools({Text,Pressable}, controls,readouts) {
  const {StepControl,ActionButton}=controls;
  const {ProgressTrack}=readouts;

  function HistoryStepper({initial=0,min=0,max,step=1,unit,label,style,showPercent=true}){
    const start=Math.min(max,Math.max(min,initial));
    const [s,send]=React.useReducer(move,start,history);
    const ratio=completion(s.value,max);
    return <View style={[{gap:18},style]}>
      <StepControl value={s.value} label={label} unit={unit} step={step}
        min={min} max={max} onChange={value=>send({type:'set',value})}/>
      {showPercent&&max>0&&min>=0?<View style={{paddingHorizontal:18,paddingVertical:15,gap:11,backgroundColor:faint,borderRadius:19}}>
        <View style={{...row,justifyContent:'space-between'}}>
          <Text style={{...numeric,fontSize:25,lineHeight:32}}>{Math.round(1000*ratio)/10}%</Text>
          <Text style={small}>{s.value} / {max}{unit?' '+unit:''}</Text>
        </View>
        <ProgressTrack value={ratio} total={1}/>
      </View>:null}
      <View style={{...row,gap:8}}>
        <ActionButton style={{flex:1}} label="撤销" onPress={()=>send({type:'undo'})} disabled={!s.past.length} variant="secondary"/>
        <ActionButton style={{flex:1}} label="重做" onPress={()=>send({type:'redo'})} disabled={!s.future.length} variant="secondary"/>
        <ActionButton style={{flex:1}} label="重置" variant="quiet" onPress={()=>send({type:'reset',value:start})}/>
      </View>
    </View>;
  }

  function QuantityList({items,maxTotal=Infinity,unit='件',currency='¥',resettable=true,style}){
    const limit=Math.max(0,Math.floor(maxTotal));
    const [counts,set]=React.useState(()=>quantities(items,limit));
    const total=counts.reduce((a,b)=>a+b,0);
    const cents=items.reduce((sum,item,i)=>sum+priceOf(item)*(counts[i]??0),0);
    return <View style={[{gap:12},style]}>
      <View style={{...row,justifyContent:'space-between',paddingTop:5,paddingBottom:6}}>
        <View style={{flex:1,gap:5}}>
          <Text style={small}>合计 · {total} {unit}</Text>
          <View style={{...row,gap:3,alignItems:'baseline'}}>
            <Text style={{...numeric,fontSize:21,lineHeight:28}}>{currency}</Text>
            <Text numberOfLines={1} adjustsFontSizeToFit style={{...large,flexShrink:1}}>{money(cents)}</Text>
          </View>
        </View>
        {resettable?<ActionButton label="重置" variant="secondary" onPress={()=>set(quantities(items,limit))}/>:null}
      </View>
      {items.map((item,i)=>{
        const q=counts[i]??0;
        function button(delta) {
          const plus=delta>0, disabled=plus?total>=limit:q<=0;
          return <Pressable accessibilityRole="button" accessibilityLabel={(plus?'增加':'减少')+item.label}
            accessibilityState={{disabled}} disabled={disabled}
            onPress={()=>set(v=>adjust(v,i,delta,limit))} style={{...center,width:48,height:48}}>
            <View style={{...center,width:38,height:38,borderRadius:19,backgroundColor:disabled?faint:plus?ink:'#E9EBEA'}}>
              <View style={{width:14,height:2,borderRadius:1,backgroundColor:disabled?'#A5A7A6':plus?'white':ink}}/>
              {plus?<View style={{position:'absolute',width:2,height:14,borderRadius:1,backgroundColor:disabled?'#A5A7A6':'white'}}/>:null}
            </View>
          </Pressable>;
        }
        return <View key={i} style={{...row,minHeight:69}}>
          <View style={{flex:1,gap:4,paddingRight:6}}>
            <Text numberOfLines={2} style={{...base,fontSize:17,fontWeight:'500'}}>{item.label}</Text>
            <Text style={small}>{currency}{money(priceOf(item))} / {unit}</Text>
          </View>
          {button(-1)}
          <Text style={{...numeric,width:38,textAlign:'center',fontSize:21,lineHeight:28}}>{q}</Text>
          {button(1)}
        </View>;
      })}
      {Number.isFinite(limit)&&limit>0?<View style={{gap:10,paddingTop:4}}>
        <ProgressTrack value={total} total={limit}/>
        <Text style={small}>{total>=limit?'已达上限':'还可选 '+(limit-total)+' '+unit} · 最多 {limit} {unit}</Text>
      </View>:null}
    </View>;
  }
  function ScoreKeeper({leftLabel,rightLabel,initialLeft=0,initialRight=0,step=1,style}){
    const [points,update]=React.useState([initialLeft,initialRight]);
    const [l,r]=points;
    const status=l===r?'平局':(l>r?leftLabel:rightLabel)+'领先 '+Math.abs(l-r)+' 分';
    const Board=readouts.ScoreBoard;
    return <View style={[{gap:19},style]}>
      <Board leftLabel={leftLabel} rightLabel={rightLabel} left={l} right={r} detail={status}
        onPressLeft={()=>update(([a,b])=>[a+step,b])} onPressRight={()=>update(([a,b])=>[a,b+step])}/>
      <ActionButton label="清零" variant="secondary" onPress={()=>update([0,0])}/>
    </View>;
  }
  return {HistoryStepper,QuantityList,ScoreKeeper,
    StepControl:local(controls.StepControl,'value','onChange',p=>p.min??0),
    SwitchRow:local(controls.SwitchRow,'checked','onChange',()=>false),
    TaskList:local(controls.TaskList,'checked','onChange',p=>p.items.map(()=>false)),
    SegmentedControl:local(controls.SegmentedControl,'value','onChange',p=>p.options[0]),
    FlipCard:local(readouts.FlipCard,'flipped','onPress',()=>false,v=>!v)};
}

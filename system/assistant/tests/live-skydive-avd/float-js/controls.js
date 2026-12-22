// The float shell supplies the white surface, insets, pressed feedback and
// instrumentation. No local copy of tool state or delayed visual updates.
import React from 'react';
import {View} from 'react-native';

const ink='#1B1B1B', muted='rgba(0,0,0,0.64)', track='rgba(0,0,0,0.08)', white='#FFFFFF';
const row={flexDirection:'row',alignItems:'center',gap:12};
const center={alignItems:'center',justifyContent:'center'};
const body={fontSize:16,lineHeight:24,includeFontPadding:false,color:ink};
const small={...body,fontSize:14,lineHeight:20,color:muted};
const numeral={...body,fontSize:48,lineHeight:58,letterSpacing:-1.5,fontVariant:['tabular-nums']};
const stroke={position:'absolute',height:1.6,borderRadius:1,backgroundColor:white};

function Check({checked}){
  return <View style={{width:24,height:24,borderRadius:6,borderWidth:checked?0:2,
    borderColor:'#858585',backgroundColor:checked?ink:'transparent'}}>
    {checked?<React.Fragment>
      <View style={[stroke,{left:5,top:14.4,width:7,transform:[{rotate:'46deg'}]}]}/>
      <View style={[stroke,{left:7,top:11.3,width:14,transform:[{rotate:'-52deg'}]}]}/>
    </React.Fragment>:null}
  </View>;
}

// Keep input precision when stepping decimal quantities, including 1e-7.
function decimals(n){
  const [digits,exponent=0]=String(n).split('e');
  return Math.max(0,(digits.split('.')[1]?.length||0)-Number(exponent));
}

function Scale({fraction}){
  return <View style={{height:16,flexDirection:'row',justifyContent:'space-between',alignItems:'center'}}>
    {Array.from({length:21},(_,i)=><View key={i} style={{
      width:2,height:i%5===0?14:7,borderRadius:1,
      backgroundColor:i/20<=fraction?ink:'#D5D5D5'
    }}/>)}
    <View style={{position:'absolute',left:(fraction*100)+'%',marginLeft:-2,
      width:4,height:16,borderRadius:2,backgroundColor:'#FF5A1F'}}/>
  </View>;
}

export function createControls({Text,Pressable}){
  function TaskList({items,checked,onChange,label,style}){
    const states=items.map((_,i)=>!!checked[i]);
    const count=states.filter(Boolean).length;
    const total=items.length;
    return <View style={[{paddingVertical:6,gap:8},style]}>
      <View style={[row,{alignItems:'baseline',gap:3}]} accessible
        accessibilityLabel={(label||'已完成')+' '+count+'/'+total}>
        <Text style={numeral}>{count}</Text>
        <Text style={body}>/{total}</Text>
        <Text style={[small,{flexShrink:1,marginLeft:5}]}>{label||'已完成'}</Text>
      </View>
      <View>
        {items.map((item,i)=><Pressable key={i} accessibilityLabel={item}
          accessibilityRole="checkbox" accessibilityState={{checked:states[i]}}
          style={[row,{minHeight:54,paddingVertical:6}]}
          onPress={()=>onChange(states.map((on,j)=>i===j?!on:on))}>
          <Text style={[body,{flex:1},states[i]&&{textDecorationLine:'line-through',color:muted}]}>{item}</Text>
          <Check checked={states[i]}/>
        </Pressable>)}
      </View>
      <View style={{height:8,borderRadius:4,backgroundColor:track}}>
        <View style={{height:8,borderRadius:4,backgroundColor:'#64CE74',width:(total?100*count/total:0)+'%'}}/>
      </View>
    </View>;
  }

  function StepControl({value,onChange,min=-Infinity,max=Infinity,step=1,label,unit,style}){
    const range=Number.isFinite(max-min)&&max>min;
    const precision=Math.min(100,Math.max(decimals(value),decimals(step)));
    function button(direction){
      const plus=direction>0;
      const raw=Number((value+direction*step).toFixed(precision));
      const next=Math.max(min,Math.min(max,raw));
      const disabled=!(step>0&&Number.isFinite(next)&&min<=max&&(next-value)*direction>0);
      return <Pressable accessibilityLabel={(plus?'增加':'减少')+(label||'')}
        accessibilityRole="button" disabled={disabled} accessibilityState={{disabled}}
        onPress={()=>onChange(next)} style={[center,{width:48,height:48,borderRadius:24,
          backgroundColor:disabled?track:ink}]}>
        <View style={[stroke,{width:17,backgroundColor:disabled?'#999999':white}]}/>
        {plus?<View style={[stroke,{width:17,backgroundColor:disabled?'#999999':white,
          transform:[{rotate:'90deg'}]}]}/>:null}
      </Pressable>;
    }
    return <View style={[{minHeight:118,justifyContent:'center',gap:10},style]}>
      {label?<Text style={[small,{textAlign:'center'}]}>{label}</Text>:null}
      <View style={[row,{gap:6}]}>
        {button(-1)}
        <View style={{flex:1,flexDirection:'row',alignItems:'baseline',justifyContent:'center',gap:4}}
          accessible accessibilityLabel={String(value)+(unit||'')} accessibilityLiveRegion="polite">
          <Text style={[numeral,{flexShrink:1}]} numberOfLines={1} adjustsFontSizeToFit>{value}</Text>
          {unit?<Text style={[body,{flexShrink:1}]}>{unit}</Text>:null}
        </View>
        {button(1)}
      </View>
      {range?<Scale fraction={Math.min(1,Math.max(0,(value-min)/(max-min)))}/>:null}
    </View>;
  }

  function SegmentedControl({options,value,onChange,style}){
    const selected=options.indexOf(value);
    return <View accessibilityRole="radiogroup" style={[{flexDirection:'row',flexWrap:'wrap',
      paddingHorizontal:4,borderRadius:24,backgroundColor:track},style]}>
      {options.map((option,i)=><Pressable key={i} accessibilityRole="radio"
        accessibilityLabel={option} accessibilityState={{checked:selected===i}}
        onPress={()=>onChange(option)} style={{flex:1,minWidth:48,minHeight:48,paddingVertical:4}}>
        <View style={[center,{flexGrow:1,paddingHorizontal:4,paddingVertical:4,borderRadius:20,
          backgroundColor:selected===i?white:'transparent'}]}>
          <Text style={[small,{color:ink,textAlign:'center',fontWeight:selected===i?'500':'400'}]}>{option}</Text>
        </View>
      </Pressable>)}
    </View>;
  }

  function SwitchRow({label,checked,onChange,detail,style}){
    return <Pressable accessibilityRole="switch" accessibilityLabel={label}
      accessibilityState={{checked}} accessibilityHint={detail}
      onPress={()=>onChange(!checked)} style={[row,{minHeight:62,paddingVertical:8},style]}>
      <View style={{flex:1,gap:2}}>
        <Text style={body}>{label}</Text>
        {detail?<Text style={small}>{detail}</Text>:null}
      </View>
      <View style={{width:48,height:30,padding:5,borderRadius:15,
        backgroundColor:checked?ink:'#D3D3D3',alignItems:checked?'flex-end':'flex-start'}}>
        <View style={{width:20,height:20,borderRadius:10,backgroundColor:white}}/>
      </View>
    </Pressable>;
  }

  function ActionButton({label,onPress,variant='primary',disabled=false,style}){
    const fill=variant==='primary'?ink:variant==='secondary'?track:'transparent';
    return <Pressable accessibilityRole="button" accessibilityLabel={label}
      disabled={disabled} accessibilityState={{disabled}} onPress={onPress}
      style={[center,{minHeight:48,minWidth:48,paddingVertical:10,paddingHorizontal:12,
        borderRadius:24,backgroundColor:fill},style,disabled&&{opacity:.42}]}>
      <Text style={[body,{fontWeight:'500',textAlign:'center',color:variant==='primary'?white:ink}]}>{label}</Text>
    </Pressable>;
  }

  return {TaskList,StepControl,SegmentedControl,SwitchRow,ActionButton};
}

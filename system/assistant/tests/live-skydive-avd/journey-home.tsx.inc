import {useEffect, useState} from 'react';
import {View} from 'react-native';
import {Canvas, Label, Metric} from '../livekit';
import type {DesktopProps} from './desktopContract';

export default function Desktop(props: DesktopProps) {
  const [now, setNow] = useState(new Date());
  useEffect(() => {
    const t=setInterval(()=>setNow(new Date()),1000);
    return ()=>clearInterval(t);
  },[]);
  const two=(n:number)=>String(n).padStart(2,'0');
  return <Canvas top={props.topInset} bottom={props.bottomInset} theme="light">
    <props.Wallpaper />
    <View style={{flex:1, paddingHorizontal:24, paddingBottom:28}}>
      <View style={{flex:1, alignItems:'center',paddingTop:60}}>
        <Label size={17} style={{color:'#324056',letterSpacing:1}}>{(now.getMonth()+1)+'月'+now.getDate()+'日   星期'+'日一二三四五六'[now.getDay()]}</Label>
        <Metric color="#15273E" size={84} value={two(now.getHours())+':'+two(now.getMinutes())}/>
      </View>
      <View style={{flexDirection:'row',justifyContent:'space-between'}}>
        <props.Shortcut id="org.haipro.liveos.journey" label="云旅" tone="dark"/>
        <props.Shortcut id="com.android.calendar" label="日历" tone="dark"/>
        <props.Shortcut id="com.android.deskclock" label="时钟" tone="dark"/>
        <props.Shortcut id="com.android.settings" label="设置" tone="dark"/>
      </View>
    </View>
  </Canvas>;
}

import React from 'react';
import {View} from 'react-native';

const finite=Number.isFinite;
const limit=v=>Math.max(-Number.MAX_VALUE,Math.min(Number.MAX_VALUE,v));
const heightOf=h=>finite(h) && h>=8 && h<=4096 ? h : 120;

// Keep the viewport anchored to the historical range. An optional live quote
// can expand it, but moving within it never rescales the previous candles.
export function candleGeometry({data,min,max,price,reference,height}) {
  if (!Array.isArray(data) || !data.length) return null;
  const rows=[];
  let low=Infinity,high=-Infinity;
  for (const row of data) {
    if (!Array.isArray(row) || row.length!==4 || !row.every(finite)) return null;
    const [o,h,l,c]=row;
    if (!(l<=Math.min(o,c) && h>=Math.max(o,c))) return null;
    low=Math.min(low,l);
    high=Math.max(high,h);
    rows.push({open:o,high:h,low:l,close:c});
  }
  if (finite(reference)) {
    low=Math.min(low,reference);
    high=Math.max(high,reference);
  }
  if (finite(min) && finite(max) && min>max) [min,max]=[max,min];
  // Scale before subtracting so even a full negative-to-positive finite
  // range cannot overflow. A constant series still has a non-zero span.
  const pad=high===low ? Math.max(Math.abs(high)*.05 || 1,Number.MIN_VALUE) : high*.08-low*.08;
  min=finite(min) ? Math.min(min,low) : limit(low-pad);
  max=finite(max) ? Math.max(max,high) : limit(high+pad);
  if (min===max) {
    min=limit(low-pad);
    max=limit(high+pad);
  }
  if (finite(price)) {
    const open=rows[rows.length-1].close;
    rows.push({open,high:Math.max(open,price),low:Math.min(open,price),close:price});
    min=Math.min(min,price);
    max=Math.max(max,price);
  }
  const heightDp=heightOf(height);
  const scale=finite(max-min) ? 1 : .5;
  const range=max*scale-min*scale;
  const y=v=>2+(heightDp-4)*((max*scale-v*scale)/range);
  const bars=rows.map(({open,high,low,close})=>{
    const top=y(high),bottom=y(low);
    const a=y(open),b=y(close);
    const bodyHeight=Math.max(open===close ? 2 : 1,Math.abs(b-a));
    return {top,bottom,bodyTop:(a+b-bodyHeight)/2,bodyHeight,
      direction:close===open?'flat':close>open?'up':'down'};
  });
  return {height:heightDp,bars,referenceY:finite(reference)?y(reference):null,
    summary:{count:rows.length,...rows[rows.length-1],min,max}};
}

const column={flex:1,alignItems:'center'};
const wick={position:'absolute',width:1.5,borderRadius:.75};
const body={position:'absolute',width:'56%',maxWidth:24,borderRadius:2};
const guide={position:'absolute',left:0,right:0,height:1,opacity:.35};

export function createCandles({Frame=View}) {
  // Flat props let unchanged history skip native work even for fresh data arrays.
  const Candle=React.memo(function Candle({top,bottom,bodyTop,bodyHeight,color}) {
    return <View style={column}>
      <View style={[wick,{top,height:bottom-top,backgroundColor:color}]}/>
      <View style={[body,{top:bodyTop,height:bodyHeight,backgroundColor:color}]}/>
    </View>;
  });
  return function Candles({data,min,max,height,price,reference,
    up='#00876B',down='#DC4944',flat='#697381'}) {
    const geometry=candleGeometry({data,min,max,height,price,reference});
    if (!geometry) return null;
    const {bars,referenceY,summary}=geometry;
    const palette={up,down,flat};
    return <Frame pointerEvents="none" accessibilityLabel="Candles"
      accessibilityValue={{text:JSON.stringify(summary)}}
      style={{height:geometry.height,flexShrink:0,alignSelf:'stretch',flexDirection:'row'}}>
      {referenceY!=null && <View style={[guide,{top:referenceY-.5,backgroundColor:flat}]}/>}
      {bars.map(({direction,...dims},i)=><Candle key={i} {...dims} color={palette[direction]}/>)}
    </Frame>;
  };
}

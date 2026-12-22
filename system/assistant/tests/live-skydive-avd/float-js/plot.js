import React from 'react';
import {View} from 'react-native';

const absolute = {position:'absolute'};
const heightOf = h => Number.isFinite(h) && h > 0 && h <= 4096 ? h : 188;

// Generate only legible principal ticks, including zero once when in range.
function divisions(min, max, pixels, spacing) {
  const step = (max-min) / Math.max(1, Math.floor(pixels/spacing));
  const scale = 10 ** Math.floor(Math.log10(step));
  const delta = [1, 2, 5, 10].find(n => n*scale >= step) * scale;
  const first = Math.ceil(min/delta);
  if (!Number.isSafeInteger(first) || !Number.isFinite(delta) || delta <= 0) return [];
  const values = [];
  for (let i=0; i<16; i++) {
    const v = (first+i)*delta;
    if (v > max) break;
    if (v >= min) values.push(v);
  }
  return values;
}

function frame(width, height, xmin, xmax, ymin, ymax, ticks, grid) {
  if (![width,xmin,xmax,ymin,ymax,xmax-xmin,ymax-ymin].every(Number.isFinite) ||
      width < 24 || height < 24 || width > 16384 || xmin >= xmax || ymin >= ymax) return null;
  const left = ticks && width >= 120 ? 20 : 9, top = ticks && height >= 72 ? 14 : 9;
  const right = width-left, bottom = height-top;
  const px = x => left+(x-xmin)/(xmax-xmin)*(right-left);
  const py = y => bottom-(y-ymin)/(ymax-ymin)*(bottom-top);
  const zeroX = xmin <= 0 && xmax >= 0 ? px(0) : null;
  const zeroY = ymin <= 0 && ymax >= 0 ? py(0) : null;
  const xs = ticks || grid ? divisions(xmin,xmax,right-left,54).map(v=>({v,p:px(v)})) : [];
  const ys = ticks || grid ? divisions(ymin,ymax,bottom-top,34).map(v=>({v,p:py(v)})) : [];
  return {width,height,left,top,right,bottom,xmin,xmax,ymin,ymax,px,py,zeroX,zeroY,xs,ys};
}

// Work in screen coordinates. Refine curved spans, clip intersections before
// rotation, and leave a gap where a finite, continuous chord cannot be found.
function trace(box, fn, mark) {
  const {left,right,top,bottom,xmin,xmax,ymin,ymax,px,py} = box;
  const segments = [];
  function sample(x) {
    try {
      const y = fn(x);
      return Number.isFinite(y) ? y : NaN;
    } catch { return NaN; }
  }
  function chord(x0,y0,x1,y1,depth) {
    const xm = (x0+x1)/2;
    const ym = py(sample(xmin+(xmax-xmin)*((xm-left)/(right-left))));
    if (Math.min(y0,ym,y1) > bottom || Math.max(y0,ym,y1) < top) return;
    if (!(Math.abs(ym-(y0+y1)/2) <= .35)) {
      if (depth < 2) {
        chord(x0,y0,xm,ym,depth+1);
        chord(xm,ym,x1,y1,depth+1);
      }
      return;
    }
    if (y0 < top || y0 > bottom || y1 < top || y1 > bottom) {
      const edge0 = Math.max(top,Math.min(y0,bottom));
      const edge1 = Math.max(top,Math.min(y1,bottom));
      const dy = y1-y0;
      if (!dy || !Number.isFinite(dy) || edge0 === edge1) return;
      const dx = x1-x0;
      x1 = x0+dx*((edge1-y0)/dy);
      x0 += dx*((edge0-y0)/dy);
      y0 = edge0;
      y1 = edge1;
    }
    segments.push({x0,y0,x1,y1});
  }
  // At most 40 spans × four subdivisions, independent of display density.
  const n = Math.min(40,Math.max(10,2*Math.ceil((right-left)/24)));
  let x0=left, y0=py(sample(xmin));
  for (let i=1; i<=n; i++) {
    const x1=left+(right-left)*(i/n);
    const y1=py(sample(i===n ? xmax : xmin+(xmax-xmin)*(i/n)));
    chord(x0,y0,x1,y1,0);
    x0=x1; y0=y1;
  }
  let point=null;
  if (Number.isFinite(mark) && mark>=xmin && mark<=xmax) {
    const y=sample(mark);
    if (y>=ymin && y<=ymax) point={x:mark,y,cx:px(mark),cy:py(y)};
  }
  return {segments,point};
}

// Data and drawing use the same projection, including endpoint insets.
export function plotGeometry({fn, mark, xmin=-2, xmax=2, ymin=-4, ymax=4, height, ticks=false, grid=false}, width) {
  const box=frame(width,heightOf(height),xmin,xmax,ymin,ymax,ticks,grid);
  return box && typeof fn==='function' ? {...box,...trace(box,fn,mark)} : null;
}

function segment({x0,y0,x1,y1},i,color) {
  const dx=x1-x0, dy=y1-y0;
  // A small overlap hides seams from native pixel snapping between neighbours.
  const width=Math.hypot(dx,dy)+1.6;
  return <View key={i} style={{...absolute,left:(x0+x1-width)/2,top:(y0+y1)/2-1.25,
    width,height:2.5,borderRadius:1.25,backgroundColor:color,
    transform:[{rotate:Math.atan2(dy,dx)+'rad'}]}}/>;
}

function rule(key,x0,y0,x1,y1,color,weight=1) {
  return <View key={key} style={{...absolute,backgroundColor:color,
    left:Math.min(x0,x1)-(x0===x1?weight/2:0),top:Math.min(y0,y1)-(y0===y1?weight/2:0),
    width:Math.abs(x1-x0)||weight,height:Math.abs(y1-y0)||weight}}/>;
}

export function createPlot({Text, Frame=View}) {
  // Keep the tick labels, grid and axes mounted while the curve is scrubbed.
  const Axes=React.memo(function Axes({box,axes,grid,ticks,dark}) {
    const {left,right,top,bottom,zeroX,zeroY,xs,ys}=box;
    const line=dark?'#FFFFFF66':'#1B24324D', faint=dark?'#FFFFFF1A':'#1B243215';
    const ink=dark?'#E6E9EE':'#525962';
    const ox=axes && zeroX!=null ? zeroX : left;
    const oy=axes && zeroY!=null ? zeroY : bottom;
    function label(key,v,x,y) {
      return <Text key={key} numberOfLines={1} adjustsFontSizeToFit style={{...absolute,
        left:x-19,top:y-7,width:38,textAlign:'center',fontSize:11,lineHeight:14,
        includeFontPadding:false,color:ink}}>{String(Number(v.toPrecision(4)))}</Text>;
    }
    return <>
      {grid && xs.map(({v,p})=>rule('gx'+v,p,top,p,bottom,faint))}
      {grid && ys.map(({v,p})=>rule('gy'+v,left,p,right,p,faint))}
      {axes && zeroX!=null && rule('vertical',zeroX,top,zeroX,bottom,line)}
      {axes && zeroY!=null && rule('horizontal',left,zeroY,right,zeroY,line)}
      {ticks && box.width>=120 && box.height>=72 && <>
        {xs.map(({p,v})=>rule('tx'+v,p,oy-2,p,oy+2,line))}
        {ys.map(({p,v})=>rule('ty'+v,ox-2,p,ox+2,p,line))}
        {xs.map(({p,v})=>Math.abs(p-ox)>28 && label('x'+v,v,p,oy+(oy>bottom-16?-12:12)))}
        {ys.map(({p,v})=>Math.abs(p-oy)>20 && label('y'+v,v,ox+(ox<left+26?23:-23),p))}
      </>}
    </>;
  });
  return function Plot({fn,mark,xmin=-2,xmax=2,ymin=-4,ymax=4,height,grid=false,
    ticks=false,axes=true,color,accent='#FF5A1F',background='#FFFFFF'}) {
    const [width,setWidth]=React.useState(0);
    const [measuredHeight,setMeasuredHeight]=React.useState(0);
    const measure=React.useCallback(e=>{
      const {width:w,height:actual}=e.nativeEvent.layout;
      setWidth(w);
      setMeasuredHeight(actual);
    },[]);
    const h=heightOf(height);
    const box=React.useMemo(()=>measuredHeight>0 && Math.abs(measuredHeight-h)<1
      ? frame(width,measuredHeight,xmin,xmax,ymin,ymax,ticks,grid) : null,
      [width,h,measuredHeight,xmin,xmax,ymin,ymax,ticks,grid]);
    const data=box && typeof fn==='function' ? trace(box,fn,mark) : null;
    const rgb=/^#([0-9a-f]{2})([0-9a-f]{2})([0-9a-f]{2})/i.exec(background);
    const dark=!!rgb && (.299*parseInt(rgb[1],16)+.587*parseInt(rgb[2],16)+.114*parseInt(rgb[3],16)<135);
    const stroke=color || (dark?'#FFFFFF':'#1B1B1B');
    const point=data?.point;
    return <Frame pointerEvents="none" onLayout={measure}
      accessibilityValue={point?{text:JSON.stringify([point.x,point.y])}:undefined}
      accessibilityLabel={data && (data.segments.length || point) ? 'Plot' : ''}
      style={{alignSelf:'stretch',height:h,flexShrink:0,overflow:'hidden',backgroundColor:background}}>
      {box && <Axes box={box} axes={axes} grid={grid} ticks={ticks} dark={dark}/>}
      {point && <View style={{...absolute,left:0,top:0,right:0,bottom:0,opacity:.42}}>
        {rule('mx',point.cx,point.cy,point.cx,box.zeroY??(ymin>0?box.bottom:box.top),accent)}
        {rule('my',point.cx,point.cy,box.zeroX??(xmin>0?box.left:box.right),point.cy,accent)}
      </View>}
      {data?.segments.map((s,i)=>segment(s,i,stroke))}
      {point && <View style={{...absolute,left:point.cx-6,top:point.cy-6,width:12,height:12,
        borderRadius:6,backgroundColor:accent,borderWidth:2,borderColor:background}}/>}
    </Frame>;
  };
}

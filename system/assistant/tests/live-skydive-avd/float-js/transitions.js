// Shared local transitions. A control owns its state for its entire mounted
// lifetime, even when the server appends another block with fresh props.
export function history(initial) {
  return {past:[], value:initial, future:[]};
}
export function move(s,action) {
  const {past,value,future}=s;
  switch(action.type){
    case 'undo': return !past.length?s:{past:past.slice(0,-1),value:past[past.length-1],future:[value,...future]};
    case 'redo': return !future.length?s:{past:[...past,value],value:future[0],future:future.slice(1)};
    case 'reset': return history(action.value);
    case 'set': return value===action.value?s:{past:[...past,value],value:action.value,future:[]};
    default: return s;
  }
}
const count=n=>Number.isFinite(n)?Math.max(0,Math.floor(n)):0;
export function quantities(items,limit=Infinity){
  let room=limit;
  return items.map(item=>{
    const n=Math.min(room,count(item.initial));
    room-=n;
    return n;
  });
}
export function adjust(values,index,delta,limit=Infinity){
  if(index<0||index>=values.length||values[index]+delta<0||
     (delta>0&&values.reduce((a,b)=>a+b,0)+delta>limit))return values;
  return values.map((q,i)=>i===index?q+delta:q);
}
export const money=n=>(n/100).toFixed(2).replace(/\.00$/,'');
export const priceOf=item=>Math.round(item.price*100);

// The ratio shown next to "value / maximum" uses the total as denominator.
// The selectable minimum belongs to the stepper, not to that fraction.
export function completion(value,maximum) {
  return maximum>0 ? Math.min(1,Math.max(0,value/maximum)) : 0;
}

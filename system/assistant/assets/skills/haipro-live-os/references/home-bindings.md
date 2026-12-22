# Native MDX

MDX v3 with JavaScript expressions, compiled to strict native TSX. No HTML, no TS type syntax, no imports needed. Use an ordinary JS hook at the beginning. This example illustrates scope, not content:

export function usePage(props) {
  const [active,setActive] = useState(0)
  const [marks,setMarks] = useState([false,false,true])
  const count = marks.filter(Boolean).length
  const reset = () => setMarks([false,false,false])
  return {active,setActive,marks,setMarks,count,reset}
}

Leave a blank line between the function and the document. Only one usePage. Inside it use LOCAL variable names; in the JSX every such field must be returned then accessed via ui (ui.count). Only ui, props and built-ins exist in the document. Use literal numbers and strings from the task. No bare declarations outside this function. No export default. Do not use useState([]), useState(null), or a string to index an object with fixed keys. Use data arrays, numeric indices, initialized booleans, or a plain string.

Critical TypeScript compatibility: write ZERO-ARG named actions in usePage. For arguments use contextual JSX callbacks, which infer types correctly. Example of a safe independent toggle, where names is an array of strings:
{ui.names.map((name,i)=><Choice key={name} label={name} selected={ui.marks[i]} onPress={()=>ui.setMarks(prev=>prev.map((b,j)=>i===j?!b:b))} />)}
If a standalone helper really needs an argument, every one MUST have a JS default like (i=0, delta=1)=>... or (s="")=>... . No implicit untyped parameter, no "any", no "as" syntax, no missing false branch in ternaries. Never mutate an array in place. Never attach an empty event callback.

## Runtime contract
Use this exact root (change theme when appropriate):
<Canvas top={props.topInset} bottom={props.bottomInset} theme="light">
Close with </Canvas>. The safe content area is about 395 × 760dp. Leave 16dp margins. Use an explicit background matching the brief. <Now size={40} color="#222222"/> renders local time, <Now date size={16} color="#222222"/> the date. Both accept style. <AppMenu size={44} label="全部应用" onPress={props.openAllApps}/> opens installed apps. Place them where appropriate. Other DesktopProps include props.apps, props.openApp(packageName), props.Shortcut, props.data (Record of unknown values), props.saveData({...props.data,field:value}). Use real system capabilities when needed, never guess app package names.

For these components use the following prop names, omit irrelevant optional props. Native controls already handle touch feedback.
- Stack vertical, Row horizontal wrapping. Both accept gap number, align="start"|"center"|"end"|"stretch", spread boolean, grow boolean, style RN. Tile adds material="night" (deep blue contour with pale type and luminous mint accent), "paper" (warm white, dark ink), "glass" (frosted on pale background), pad={18}, radius={28}, onPress. Avoid material inside material. Ink children, size={16}, weight="regular"|"medium"|"bold", tone="primary"|"muted"|"accent", color or style. Badge label={string} tone="warm"|"mint"|"neutral".
- Action label={string} onPress kind="primary"|"secondary"|"quiet" disabled style. Pill accepts label, active, onPress, disabled, style only. Stepper min max step value (all numbers) unit (short string) onChange={ui.setValue}. Choice label selected={boolean} onPress icon can be "check", "star", "bag", "key", "camera", "id", "phone", "headphones" or "card". The icon is optional. CheckMark checked={boolean} is visual only. Field label numeric value={string} onChangeText={ui.setDraft}. For custom interactions use Pressable onPress accessibilityLabel with Ink inside. Keep visible state for every control. No competing nested touches.
- Dial value={number} max={number} label={string} caption={string} size={158} for a graduated scale; use the real short numeric value in label. Gauge value={number} max={number} size={54} displays a fraction. Rail value={number} max={number} height={8} color. Spark values={arrayOfNumbers} active={index} labels={arrayOfStrings} onSelect={ui.setIndex} height={115} color. Segments same props for a proportion band. Bars values labels captions height selected={index} onSelect (ONLY selected for Bars, never active). Rings values={ratios0to1} size colors. Grid columns={number} count={number} gap={4} renderCell={i=>(...)}. Only use callbacks you implement. For a timer, useElapsed(totalSeconds) in usePage returns elapsed,remaining,running,start(),pause(),toggle(),seek(seconds),reset(); clock(seconds) returns MM:SS.
- Prebound React useState, useRef, useMemo, useEffect. Native View, Pressable, ScrollView, Text, TextInput, Image. Svg width="100%" height={156} viewBox="0 0 320 156" with Path, Rect, Circle, Line, G, Defs, LinearGradient, RadialGradient, Stop, Ellipse, Polygon, Polyline, ClipPath. No Text or Ink inside Svg. SVG bounds must include every graphic. Avoid untrusted resources.

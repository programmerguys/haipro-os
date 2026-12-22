// Reuse LiveOS MDX lowering and native preflight. No application code runs on the build machine.
import {compileNative} from '../../../../agent-app/scripts/live-mdx.mjs';
import {reviewNative} from '../../../../agent-app/scripts/mdx/quality.mjs';
import {expandPrimitives} from './primitives.cjs';
import {qualifyHookFields} from './hook-bindings.cjs';
import {inferCollections} from './infer-collections.cjs';
import {inferFlow} from './type-flow.cjs';
import {normalize} from './normalize.cjs';
import {createChecker} from './compile-check.cjs';
import {createRequire} from 'node:module';
import {fileURLToPath} from 'node:url';
import {createInterface} from 'node:readline';
import {readFileSync} from 'node:fs';
import {createHash} from 'node:crypto';
const root=new URL('../../../../agent-app/',import.meta.url);
const req=createRequire(new URL('package.json',root));
const ts=req('typescript');
const catalog=JSON.parse(readFileSync(new URL('./components.json',import.meta.url),'utf8'));
const turnMode=process.argv.includes('--turns');
if(turnMode)catalog.Next={local:true,props:{
  label:'string','intent?':'string','patch?':'Record<string,string|number|boolean|null>',
  'variant?':"'primary'|'secondary'|'quiet'",'children?':'import("react").ReactNode'
}};
if(turnMode)catalog.Scrub={local:true,props:{
  label:'string',value:'number',onChange:'(fraction:number)=>void','step?':'number',
  'min?':'number','max?':'number','children?':'import("react").ReactNode'
}};
if(turnMode)catalog.Candles={props:{
  data:'number[][]','price?':'number','reference?':'number','height?':'number',
  'min?':'number','max?':'number','up?':'string','down?':'string','flat?':'string'
}};
if(turnMode)catalog.Plot={props:{
  fn:'(x:number)=>number','mark?':'number','height?':'number','xmin?':'number','xmax?':'number',
  'ymin?':'number','ymax?':'number','ticks?':'boolean','grid?':'boolean','axes?':'boolean',
  'color?':'string','accent?':'string','background?':'string'
}};
function componentType(name) {
  const props=Object.entries(catalog[name].props).map(([key,type])=>key+':'+type).join(';');
  return 'declare const '+name+':import("react").FC<{'+props+
    ';style?:import("react-native").StyleProp<import("react-native").ViewStyle>}>;';
}
const check=createChecker(fileURLToPath(root));
const header=readFileSync(process.argv[2],'utf8');
if(!header.includes('__liveFloatRegister'))throw new Error('Missing runtime');
// A completed prefix is independently checked. Only permit a missing action while
// actually streaming. Turn sessions also supply the current selection for
// checking literal patches. Do not execute expressions or guess future screens.
function repeatsSelection(node,state){
  const obj=node.attributes.properties.find(a=>ts.isJsxAttribute(a)&&a.name.text==='patch')?.initializer?.expression;
  if(!obj||!ts.isObjectLiteralExpression(obj)||!obj.properties.length)return false;
  return obj.properties.every(p=>{
    if(!ts.isPropertyAssignment(p)||p.name.text==null)return false;
    const key=p.name.text,v=p.initializer;
    if(v.kind===ts.SyntaxKind.NullKeyword)return !Object.hasOwn(state,key);
    if(!Object.hasOwn(state,key))return false;
    if(ts.isStringLiteral(v))return state[key]===v.text;
    if(ts.isNumericLiteral(v))return state[key]===Number(v.text);
    if([ts.SyntaxKind.TrueKeyword,ts.SyntaxKind.FalseKeyword].includes(v.kind))return state[key]===(v.kind===ts.SyntaxKind.TrueKeyword);
    return false;
  });
}
const baseHash=createHash('sha256').update(header);
let lastInteractive;
let warming=true;
// A single exported state hook sometimes returns its only View directly.
// Lift that literal tree out without evaluating anything or inventing UI.
// Leave control flow, additional declarations and ambiguous bindings alone.
function splitReturnedView(source){
  const file=ts.createSourceFile('Hook.jsx',source,ts.ScriptTarget.Latest,true,ts.ScriptKind.JSX);
  const [hook]=file.statements;
  if(file.parseDiagnostics.length||file.statements.length!==1||!hook||!ts.isFunctionDeclaration(hook)||
     hook.name?.text!=='usePage'||hook.parameters.length||hook.asteriskToken||!hook.body||
     hook.modifiers?.length!==1||hook.modifiers[0].kind!==ts.SyntaxKind.ExportKeyword)return;
  const list=hook.body.statements;
  const last=list[list.length-1];
  if(!last||!ts.isReturnStatement(last)||!last.expression)return;
  let tree=last.expression;
  while(ts.isParenthesizedExpression(tree))tree=tree.expression;
  if(!ts.isJsxElement(tree)||tree.openingElement.tagName.getText(file)!=='View')return;
  const names=new Set();
  for(const stmt of list.slice(0,-1)){
    if(!ts.isVariableStatement(stmt)||!(stmt.declarationList.flags & ts.NodeFlags.Const))return;
    for(const d of stmt.declarationList.declarations){
      const parts=ts.isArrayBindingPattern(d.name)?d.name.elements.map(b=>b.name):[d.name];
      for(const id of parts){
        if(!id||!ts.isIdentifier(id)||names.has(id.text)||['ui','__proto__','arguments'].includes(id.text))return;
        names.add(id.text);
      }
    }
  }
  if(!names.size)return;
  return source.slice(0,last.getStart(file))+'return {'+[...names].join(',')+'};}\n\n'+tree.getText(file);
}
function compile(input){
  const partial=input?.stream==='partial';
  const state=turnMode&&input?.state&&typeof input.state==='object'&&!Array.isArray(input.state)
    &&(partial||input.stream==='final')?input.state:null;
  const region=turnMode && partial && input.region===true;
  const stateKey=JSON.stringify([state,region]);
  if (!state && typeof input!=='string' && (!partial || Object.keys(input).length!==2)){
    return {issue:'Expected a complete MDX string or {stream:"partial",source:string}.'};
  }
  const mdx=(partial||state)?input.source:input;
  if (typeof mdx!=='string'||!mdx||mdx.length>25000) return {issue:'MDX_SIZE'};
  if (/\b(?:import|require|NativeModules|fetch|eval|globalThis|global|TurboModuleRegistry|XMLHttpRequest|setInterval|WebSocket|Linking)\b/.test(mdx))return {issue:'No external module is available for this offline surface.'};
  // A preview that already passed *all* final checks can also serve the exact
  // same document when the SSE ends. Never reuse a read-only preview as final.
  if(lastInteractive?.source===mdx&&lastInteractive.stateKey===stateKey)return lastInteractive.output;
  let raw;
  const fixes=[];
  try { raw=compileNative('home',mdx); }
  catch (err) {
    const raised=turnMode && /^MDX_EMPTY/.test(err.message) && splitReturnedView(mdx);
    if(raised) {
      raw=compileNative('home',raised);
      fixes.push('separate returned View from state hook');
    } else {
    // Only repair the MDX ESM/JSX delimiter of a complete top-level hook.
    if (!/^MDX_PARSE/.test(err.message)) throw err;
    const src=ts.createSourceFile('Float.jsx',mdx,ts.ScriptTarget.Latest,true,ts.ScriptKind.JSX);
    const hook=src.statements[0];
    if (!hook || !ts.isFunctionDeclaration(hook) || hook.name?.text!=='usePage' ||
        !hook.body || mdx[hook.end-1]!=='}' || !/^[ \t]*\r?\n[ \t]*<View[\s>]/.test(mdx.slice(hook.end))) throw err;
    raw=compileNative('home',mdx.slice(0,hook.end)+'\n'+mdx.slice(hook.end));
    fixes.push('MDX hook separator');
    }
  }
  const qualified=qualifyHookFields(raw,ts);
  const normalized=normalize(qualified.code,ts);
  const collections=inferCollections(normalized.code,ts);
  const flow=inferFlow(collections.code,ts);
  const {code,primitives,fixes:paintFixes}=expandPrimitives(flow.code,ts);
  fixes.push(...qualified.fixes,...normalized.fixes,...collections.fixes,...flow.fixes,...paintFixes);
  // The native components are registered by the prefix. MDX turns a stray
  // statement or paragraph into visible Ink, which can pass TypeScript checks.
  // Only literal prose identifies this mistake. The lowerer also emits
  // <Ink>{value}</Ink> in a helper for valid child expressions such as a map.
  if (code.includes('<Ink>{"')) return {issue:'Unexpected text outside native JSX. After the hook put a blank line then <View> immediately. The compiler already binds ui. Never write const ui = usePage() or any other top-level statement. Put visible text inside Text.'};
  const imports=code.match(/^import .*$/gm) || [];
  if (imports.some(x=>x.includes('livekit')&&!/^import \{Ink\}/.test(x)))return {issue:'Use only View, Text and Pressable for this surface, including labels.'};
  const file=ts.createSourceFile('Float.tsx',code,ts.ScriptTarget.Latest,true,ts.ScriptKind.TSX);
  if(partial){
    const page=file.statements.find(s=>ts.isFunctionDeclaration(s)&&s.name?.text==='Desktop'&&
      s.modifiers?.some(m=>m.kind===ts.SyntaxKind.DefaultKeyword));
    const body=page?.body?.statements;
    const tree=body?.find(ts.isReturnStatement)?.expression;
    const hasHook=body?.some(s=>ts.isVariableStatement(s)&&s.declarationList.declarations.some(d=>
      d.name.getText(file)==='ui'&&d.initializer&&ts.isCallExpression(d.initializer)&&
      d.initializer.expression.getText(file)==='usePage'));
    if(!hasHook||!tree||!ts.isJsxFragment(tree)||!tree.children.length||!tree.children.every(child=>{
      const tag=ts.isJsxElement(child)?child.openingElement:ts.isJsxSelfClosingElement(child)?child:null;
      return tag?.tagName.getText(file)==='View';
    })){
      return {issue:'A preview requires export function usePage and complete top-level View blocks.'};
    }
  }
  const components=new Set();
  let overflow=false, interactive=false, unboundAction=false, repeated=false;
  function scan(node){
    if(ts.isJsxOpeningElement(node)||ts.isJsxSelfClosingElement(node)){
      const name=node.tagName.getText(file);
      const spec=Object.hasOwn(catalog,name)?catalog[name]:null;
      if(spec)components.add(name);
      if(state&&name==='Next'&&repeatsSelection(node,state))repeated=true;
      if(turnMode && (name==='Pressable'||(spec&&!['Next','Scrub','Plot','Candles','StatTile','RangeMeter','SegmentBar','StatusTag','InfoRow','MetricValue','DataRow','ProgressTrack'].includes(name))))unboundAction=true;
      if(spec?.local)interactive=true;
      const actions=spec?Object.keys(spec.props).filter(key=>/^on[A-Z]/.test(key)).map(k=>k.replace(/\?$/,'')):
        name==='Pressable'?['onPress']:[];
      interactive ||= node.attributes.properties.some(attr=>ts.isJsxAttribute(attr)&&
        actions.includes(attr.name.getText(file))&&attr.initializer&&ts.isJsxExpression(attr.initializer)&&
        attr.initializer.expression&&attr.initializer.expression.kind!==ts.SyntaxKind.NullKeyword&&
        attr.initializer.expression.getText(file)!=='undefined');
    }
    if(ts.isJsxAttribute(node) && node.name.getText(file)==='style'){
      const obj=node.initializer?.expression;
      if(obj&&ts.isObjectLiteralExpression(obj)){
        const dims={};
        for(const prop of obj.properties)if(ts.isPropertyAssignment(prop)&&ts.isNumericLiteral(prop.initializer)){
          dims[prop.name.getText(file)]=Number(prop.initializer.text);
        }
        const margin=dims.marginHorizontal??dims.margin??0;
        if(dims.width+(dims.marginLeft??margin)+(dims.marginRight??margin)>379.5)overflow=true;
      }
    }
    ts.forEachChild(node,scan);
  }
  scan(file);
  if(repeated)return {issue:'UNCHANGED_PATCH 当前选择已经生效。请对照 state，只修改重复按钮，让它能真正改变当前选择，调整 label、intent、patch。纯查看操作省略 patch。'};
  if(turnMode && !warming && (unboundAction||(!partial&&!components.has('Next')&&!components.has('Scrub'))))
    return {issue:'Use View and Text with Next for new actions, or Scrub for local dragging.'};
  if(!interactive&&!partial)return {issue:'Interactive native Pressable needed.'};
  if(overflow)return {issue:'Width plus margins exceeds window. Remove fixed width and outside margins; use paddingHorizontal inside a naturally stretched View.'};
  const warnings=reviewNative(code,{surface:'home',width:378,height:480});
  if(warnings.length)return {issue:warnings.slice(0,2).join(' / ')};
  // The desktop checker requires an app host or a control. For read-only prefixes
  // supply a type-only reference to the real host contract, never an invented
  // action. The candidate still goes through the same TS and contrast review.
  // No witness is added to the source, compiled output or interactive/final path.
  const names=[...components];
  const typed=names.length ? code+'\n'+names.map(componentType).join('\n') : code;
  const checked=interactive?typed:typed+'\ntype FloatPreviewHost = {render: (host: DesktopProps) => typeof host.apps};\n';
  const localActions=new Set(names.filter(name=>catalog[name].local));
  const issue=check(checked,{desktop:true,review:true,localActions});
  if(issue){
    const notes=new Set();
    const lines=code.split('\n');
    for(const [,num,line,col] of issue.matchAll(/TS(2304|7006) L(\d+):(\d+)/g)){
      const id=lines[Number(line)-1]?.slice(Number(col)-1).match(/^[a-zA-Z_$][a-zA-Z0-9_$]*/)?.[0];
      if(id)notes.add(num==='2304'?('Missing identifier '+id+'. Check ui.'+id+' in JSX.'):('Infer '+id+' via a JS default or typed array.'));
    }
    return {issue:[issue,...notes].join(' ').slice(0,650)};
  }
  // A region owns no hooks. After checking the regular MDX, bind it to the
  // enclosing live state. Only lower the generated Desktop's UI initializer.
  let runtime=code;
  if(region){
    const page=file.statements.find(s=>ts.isFunctionDeclaration(s)&&s.name?.text==='Desktop');
    const init=page?.body?.statements.flatMap(s=>ts.isVariableStatement(s)?[...s.declarationList.declarations]:[])
      .find(d=>d.name.getText(file)==='ui')?.initializer;
    const hook=file.statements.find(s=>ts.isFunctionDeclaration(s)&&s.name?.text==='usePage');
    const prop=page?.parameters[0]?.name;
    if(!hook||!init||!prop||!ts.isIdentifier(prop)||init.getText(file)!=='usePage()'||
       hook.getStart(file)>=init.getStart(file))return {issue:'Expected shared region binding.'};
    runtime=code.slice(0,hook.getStart(file))+code.slice(hook.end,init.getStart(file))+
      prop.text+'.data'+code.slice(init.end);
  }
  const result=ts.transpileModule(runtime,{fileName:'Widget.tsx',reportDiagnostics:true,
    compilerOptions:{target:ts.ScriptTarget.ES2020,jsx:ts.JsxEmit.React,module:ts.ModuleKind.CommonJS}});
  if(result.diagnostics?.length)return {issue:'Invalid native component syntax'};
  const bindings=names.length?'const {'+names.join(',')+'}=require("./components");\n':'';
  const module='\n;globalThis.__liveFloatRegister(function(React,require,exports){\n'+bindings+result.outputText+'\n});\n';
  const output={issue:'',tsx:typed,components:names,primitives,fixes,sha:baseHash.copy().update(module).digest('hex'),module};
  if(partial&&interactive)lastInteractive={source:mdx,stateKey,output};
  return output;
}
// Warm both checker paths before the user opens a panel. Nothing is published.
const preview="export function usePage() { const [n,setN]=useState(0);return {n,setN} }\n\n<View><Text>{ui.n}</Text></View>";
for(const input of [preview+"\n\n<View><Pressable onPress={()=>ui.setN(ui.n+1)}><Text>{'+'}</Text></Pressable></View>",{stream:'partial',source:preview}]){
  const warm=compile(input);
  if(warm.issue)throw new Error(warm.issue);
}
// Pay the first Fabric-style event/conditional check during idle warmup.
for (const n of [0,1,2]){
  const source = "export function usePage(){const [on,set]=useState(false);return {on,flip:()=>set(!on)}}\n\n"+
    "<View style={{paddingHorizontal:16}}><Pressable accessibilityLabel='toggle' onPress={ui.flip} style={{height:"+
    (48+n)+",backgroundColor:'#171717'}}><Text style={{color:'#fff',fontSize:16}}>{ui.on?'on':'off'}</Text></Pressable></View>";
  const warm=compile({stream:'partial',source});
  if(warm.issue)throw new Error(warm.issue);
}
lastInteractive=undefined;
warming=false;
console.log('READY');
for await (const line of createInterface({input:process.stdin,crlfDelay:Infinity})){
  try {
    console.log(JSON.stringify(compile(JSON.parse(line))));
  }catch(e){
    console.log(JSON.stringify({issue:/^MDX_[A-Z_]+(?: L\d+:\d+)?$/.test(e.message)?e.message:'Bad document'}));
  }
}

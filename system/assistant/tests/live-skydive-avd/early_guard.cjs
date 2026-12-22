// Additional preflight for an ephemeral desktop while speech is in progress.
// Parse, never evaluate. The normal type check, signing, and QA isolation still apply.
'use strict';
const ts = require('../../../agent-app/node_modules/typescript');
const fs = require('node:fs');

// The caller selects the surface per process. A JSON job cannot change modes.
const fullHome=process.env.LIVEOS_SURFACE==='home';

const forbidden = new Set((
  'apps openApp openAllApps fetch XMLHttpRequest EventSource WebSocket WebView Worker ' +
  'arguments WebTransport BroadcastChannel MessageChannel MessagePort SharedWorker ' +
  'RTCPeerConnection RTCDataChannel Notification indexedDB requireNativeModule ' +
  'NativeModulesProxy NativeComponentRegistry WebSocketModule ' +
  'navigator window document global globalThis process localStorage sessionStorage AsyncStorage ' +
  'NativeModules NativeEventEmitter TurboModuleRegistry DeviceEventEmitter AppRegistry ' +
  'requireNativeComponent codegenNativeComponent UIManager AppState BackHandler StatusBar ' +
  'PlatformColor Linking Clipboard PermissionsAndroid Share Settings DevSettings DevMenu ' +
  'Camera CameraRoll Image ImageBackground ImageStore ImagePicker PushNotificationIOS ' +
  'Networking FileReader NativeAppEventEmitter Alert AlertIOS Vibration ToastAndroid ' +
  'AccessibilityInfo ActionSheetIOS Keyboard LayoutAnimation LogBox NativeDialogManagerAndroid ' +
  'Appearance I18nManager PanResponder TVEventHandler Systrace ' +
  'eval Function require __r module exports console constructor __proto__ prototype Reflect'
).split(' '));
const gestures = new Set([
  'onPress','onLongPress','onPressIn','onPressOut','onChangeText','onSubmitEditing',
  'onValueChange','onSelect','onChange','onTouchStart','onTouchEnd','onAccessibilityAction',
  'onAccessibilityTap','onResponderRelease','onAccessibilityEscape',
]);
const inputFields = new Set(['data','topInset','bottomInset','saveData']);
const fail = issue => ({ok:false, issue});
const plain = n => ts.isParenthesizedExpression(n) || ts.isAsExpression(n) ||
  ts.isNonNullExpression(n) || ts.isSatisfiesExpression(n) || ts.isTypeAssertionExpression(n);
function outer(n) {
  while (plain(n.parent) && n.parent.expression === n) n = n.parent;
  return n;
}
function owner(n) {
  for (let p=n.parent; p; p=p.parent) if (ts.isFunctionLike(p)) return p;
  return undefined;
}

// Prove a narrow countdown shape from the returned JSX and immutable lexical
// bindings. Unknown expressions, custom controls and other clocks are left alone.
function countdownIssue(root, sym, imported, reactCall) {
  const K=ts.SyntaxKind;
  const from=(n,lib,name)=>ts.isIdentifier(n) && imported.get(sym(n))?.join(':')===lib+':'+name;
  const constant=d=>d && ts.isVariableDeclaration(d) && (d.parent.flags & ts.NodeFlags.Const);
  function resolve(n) {
    for (let i=0;n && i<32;i++) {
      if (plain(n)) {n=n.expression;continue;}
      const d=ts.isIdentifier(n) && sym(n)?.valueDeclaration;
      if (!constant(d) || !d.initializer) return n;
      n=d.initializer;
    }
    return n;
  }
  const binary=(n,k)=>ts.isBinaryExpression(n) && n.operatorToken.kind===k;
  const numeric=(n,v)=>ts.isNumericLiteral(n) && Number(n.text)===v;
  const builtin=(n,obj,fn)=>ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression)
    && ts.isIdentifier(n.expression.expression) && n.expression.expression.text===obj
    && !sym(n.expression.expression) && n.expression.name.text===fn;
  function timestamp(n) {
    if (builtin(n,'Date','now')) return true;
    const d=ts.isIdentifier(n) && sym(n)?.valueDeclaration;
    if (!d || !ts.isBindingElement(d) || !ts.isArrayBindingPattern(d.parent) ||
        d.parent.elements[0]!==d || !constant(d.parent.parent)) return false;
    const init=d.parent.parent.initializer;
    return init && reactCall(init,'useState') && init.arguments.length===1 &&
      builtin(resolve(init.arguments[0]),'Date','now');
  }
  function emptyField(n) {
    if (!(ts.isPropertyAccessExpression(n) ||
          (ts.isElementAccessExpression(n) && ts.isStringLiteral(n.argumentExpression)))) return false;
    const key=ts.isPropertyAccessExpression(n)?n.name.text:n.argumentExpression.text;
    const obj=resolve(n.expression);
    return !(key in Object.prototype) && ts.isPropertyAccessExpression(obj) && obj.name.text==='data'
      && ts.isIdentifier(obj.expression) && sym(obj.expression)?.valueDeclaration===root.parameters[0];
  }
  function initiallyZero(n) {
    // A missing field cannot pass the numeric type test. Follow only the
    // fallback branch of a type guard on the empty desktop's data.
    for (let i=0;i<24;i++) {
      n=resolve(n);
      if (!ts.isConditionalExpression(n)) return numeric(n,0);
      const c=resolve(n.condition);
      if (!binary(c,K.EqualsEqualsEqualsToken) || !ts.isTypeOfExpression(c.left)
          || !emptyField(resolve(c.left.expression)) || !ts.isStringLiteral(c.right)
          || c.right.text!=='number') return false;
      n=n.whenFalse;
    }
    return false;
  }
  const returns=root.body.statements.filter(ts.isReturnStatement);
  if (returns.length!==1 || !returns[0].expression) return '';
  const clocks=[], buttons=[];
  let hasOtherInput=false;
  function displayArg(expression) {
    if (!expression) return;
    const n=resolve(expression);
    if (ts.isCallExpression(n) && from(n.expression,'../livekit','clock') && n.arguments.length===1)
      clocks.push(resolve(n.arguments[0]));
  }
  function scan(n) {
    if (ts.isJsxExpression(n)) {
      if (ts.isJsxElement(n.parent)) {
        const tag=n.parent.openingElement.tagName;
        if (from(tag,'../livekit','Label') || from(tag,'react-native','Text')) displayArg(n.expression);
        else hasOtherInput=true;
      }
      return;
    }
    if (ts.isJsxOpeningElement(n) || ts.isJsxSelfClosingElement(n)) {
      if (from(n.tagName,'../livekit','Metric')) {
        const value=n.attributes.properties.find(a=>ts.isJsxAttribute(a) && a.name.text==='value')?.initializer;
        if (value && ts.isJsxExpression(value)) displayArg(value.expression);
      }
      if (from(n.tagName,'../livekit','Action')) buttons.push(n);
      else if (!['../livekit:Canvas','../livekit:Metric','../livekit:Label','react-native:View',
                 'react-native:Text'].includes(imported.get(sym(n.tagName))?.join(':'))) hasOtherInput=true;
      if (n.attributes.properties.some(a=>ts.isJsxSpreadAttribute(a) ||
          (gestures.has(a.name.text) && (a.name.text!=='onPress'||!buttons.includes(n))))) hasOtherInput=true;
    }
    ts.forEachChild(n,scan);
  }
  const view=resolve(returns[0].expression);
  if (!ts.isJsxElement(view) && !ts.isJsxFragment(view) && !ts.isJsxSelfClosingElement(view)) return '';
  scan(view);
  if (clocks.length!==1) return '';
  let secs=clocks[0], scaled=false;
  if (binary(secs,K.AsteriskToken)) {
    if (numeric(resolve(secs.right),1000)) secs=resolve(secs.left);
    else if (numeric(resolve(secs.left),1000)) secs=resolve(secs.right);
    else return '';
    scaled=true;
  }
  if (!ts.isConditionalExpression(secs)) return '';
  const running=resolve(secs.condition);
  if (!binary(running,K.GreaterThanToken)) return '';
  const until=resolve(running.left), now=resolve(running.right);
  if (!timestamp(now)) return '';
  let value=resolve(secs.whenTrue);
  if (builtin(value,'Math','max') && value.arguments.length===2 && numeric(value.arguments[0],0))
    value=resolve(value.arguments[1]);
  if (builtin(value,'Math','ceil') && value.arguments.length===1) value=resolve(value.arguments[0]);
  if (!binary(value,K.SlashToken) || !numeric(resolve(value.right),1000)) return '';
  const delta=resolve(value.left);
  const same=(a,b)=>a===b || (ts.isIdentifier(a) && ts.isIdentifier(b) && sym(a) && sym(a)===sym(b));
  if (!binary(delta,K.MinusToken) || !same(resolve(delta.left),until) || !same(resolve(delta.right),now))
    return '';
  if (scaled) return 'EARLY_CLOCK_MILLISECONDS';
  if (hasOtherInput || buttons.length!==1 || !initiallyZero(until) || !initiallyZero(secs.whenFalse))
    return '';
  const label=buttons[0].attributes.properties.find(a=>a.name.text==='label')?.initializer;
  if (!label || !ts.isJsxExpression(label) || !label.expression) return '';
  const text=resolve(label.expression);
  return ts.isConditionalExpression(text) && resolve(text.condition)===running &&
    ts.isStringLiteral(text.whenTrue) && text.whenTrue.text==='暂停' &&
    ts.isStringLiteral(text.whenFalse) && text.whenFalse.text==='开始' ? 'EARLY_CLOCK_ZERO' : '';
}

function inspect(source) {
  if (typeof source!=='string' || !source.trim() || source.length>48000 || source.includes('\0')) return fail('EARLY_SOURCE');
  const f=ts.createSourceFile('Desktop.tsx',source,ts.ScriptTarget.Latest,true,ts.ScriptKind.TSX);
  if (f.parseDiagnostics.length) return fail('EARLY_SYNTAX');
  const root=f.statements.filter(n=>ts.isFunctionDeclaration(n) &&
    n.modifiers?.some(m=>m.kind===ts.SyntaxKind.DefaultKeyword));
  if (root.length!==1 || root[0].name?.text!=='Desktop' || root[0].parameters.length!==1 ||
      !root[0].body) return fail('EARLY_DESKTOP');

  // A full Home module uses the OS host contract, not the provisional tool
  // subset. Keep TSX parsing and entry validation here; the publisher still
  // checks types, resolves the real imports, builds and signs the module.
  if (fullHome) return {ok:true,issue:''};

  // Resolve only lexical bindings in this source, without touching dependency files.
  const program=ts.createProgram(['Desktop.tsx'],{
    noLib:true,noResolve:true,types:[],jsx:ts.JsxEmit.ReactJSX,target:ts.ScriptTarget.Latest,
  },{
    getSourceFile:name=>name===f.fileName?f:undefined,
    getDefaultLibFileName:()=>'',getCurrentDirectory:()=>'',getDirectories:()=>[],
    fileExists:()=>false,readFile:()=>undefined,writeFile:()=>{},
    getCanonicalFileName:x=>x,useCaseSensitiveFileNames:()=>true,getNewLine:()=>'\n',
  });
  const checker=program.getTypeChecker();
  const sym=n=>checker.getSymbolAtLocation(n);
  const refs=new Map(), imported=new Map(), writes=[];
  let error='';
  const reject=why=>{error ||= why;};
  function visit(n) {
    if (error) return;
    if (ts.isImportDeclaration(n)) {
      const lib=n.moduleSpecifier.text, c=n.importClause;
      if (!c || !['react','react-native','../livekit','./desktopContract'].includes(lib)
          || (lib==='./desktopContract' && !c.isTypeOnly)
          || (c.name && lib!=='react') || (c.namedBindings && !ts.isNamedImports(c.namedBindings))) {
        reject('EARLY_IMPORT');return;
      }
      if (c.name) imported.set(sym(c.name),[lib,'default']);
      for (const item of c.namedBindings?.elements || []) {
        const name=(item.propertyName || item.name).text;
        if (forbidden.has(name) || name==='default') reject('EARLY_EXTERNAL');
        imported.set(sym(item.name),[lib,name]);
      }
    }
    if (ts.isImportEqualsDeclaration(n) || ts.isImportTypeNode(n) || ts.isModuleDeclaration(n) ||
        ts.isExportDeclaration(n) || n.kind===ts.SyntaxKind.ImportKeyword || ts.isExportAssignment(n) ||
        ts.isMetaProperty(n) || n.kind===ts.SyntaxKind.ThisKeyword) reject('EARLY_IMPORT');
    if (ts.isIdentifier(n)) {
      if (forbidden.has(n.text)) reject('EARLY_EXTERNAL');
      if (!ts.isDeclarationName(n) || ts.isShorthandPropertyAssignment(n.parent)) {
        const key=ts.isShorthandPropertyAssignment(n.parent)
          ? checker.getShorthandAssignmentValueSymbol(n.parent) : sym(n);
        if (key) {
          if (!refs.has(key)) refs.set(key,[]);
          refs.get(key).push(n);
        }
      }
    }
    if (ts.isStringLiteralLike(n) || ts.isTemplateLiteralToken(n)) {
      if (/\b(?:https?|ftp|ws|wss|file|intent|javascript|blob|content):[\\/]|^\s*data:/i.test(n.text) ||
         ((ts.isElementAccessExpression(n.parent) || ts.isComputedPropertyName(n.parent)) &&
         forbidden.has(n.text))) reject('EARLY_EXTERNAL');
    }
    ts.forEachChild(n,visit);
  }
  visit(f);
  if (error) return fail(error);
  const uses=name=>{
    const key=sym(name);
    if (!key) reject('EARLY_UNRESOLVED_BINDING');
    return refs.get(key) || [];
  };
  function reactCall(n, method) {
    if (!ts.isCallExpression(n)) return false;
    const e=n.expression;
    if (ts.isIdentifier(e)) return imported.get(sym(e))?.join(':')==='react:'+method;
    return ts.isPropertyAccessExpression(e) && e.name.text===method &&
      imported.get(sym(e.expression))?.join(':')==='react:default';
  }
  function dependency(n) {
    const p=n.parent;
    return ts.isArrayLiteralExpression(p) && ['useEffect','useMemo','useCallback','useLayoutEffect'].some(
      method=>reactCall(p.parent,method) && p.parent.arguments[1]===p);
  }
  function save(n) {
    const ref=outer(n), call=ref.parent;
    if (dependency(ref)) return;
    if (ts.isCallExpression(call) && call.expression===ref && call.arguments.length===1) {
      writes.push(call);
    } else reject('EARLY_STORAGE_ESCAPE');
  }
  function destructure(pattern) {
    if (!ts.isObjectBindingPattern(pattern)) return reject('EARLY_PROPS_ESCAPE');
    for (const e of pattern.elements) {
      const k=e.propertyName || e.name;
      if (e.dotDotDotToken || !ts.isIdentifier(e.name) || !ts.isIdentifier(k) ||
          !inputFields.has(k.text) || e.initializer) return reject('EARLY_PROPS_ESCAPE');
      if (k.text==='saveData') uses(e.name).forEach(save);
    }
  }
  const param=root[0].parameters[0];
  if (param.initializer || param.dotDotDotToken) return fail('EARLY_PROPS_ESCAPE');
  if (!ts.isIdentifier(param.name)) destructure(param.name);
  else for (const n of uses(param.name)) {
    const ref=outer(n), p=ref.parent;
    if (dependency(ref)) continue;
    if (ts.isVariableDeclaration(p) && p.initializer===ref) {
      destructure(p.name);
    } else if (ts.isPropertyAccessExpression(p) && p.expression===ref && inputFields.has(p.name.text)) {
      if (p.name.text==='saveData') save(p);
    } else reject('EARLY_PROPS_ESCAPE');
  }
  if (error) return fail(error);

  // Every reference to a writer must eventually end at a trusted UI event.
  // A writer shared by an effect and a button is rejected, as are late callbacks.
  const proven=new Map();
  function eventUse(a) {
    const node=outer(a), p=node.parent;
    if (ts.isConditionalExpression(p) && p.condition!==node) return eventUse(p);
    if (ts.isCallExpression(p) && p.expression===node) return eventOnly(owner(p));
    if (!ts.isJsxExpression(p) || !ts.isJsxAttribute(p.parent)
       || !gestures.has(p.parent.name.text)) return false;
    const tag=p.parent.parent.parent.tagName;
    return ts.isIdentifier(tag) && ['../livekit','react-native'].includes(imported.get(sym(tag))?.[0]);
  }
  function eventOnly(fn) {
    if (!fn || fn===root[0]) return false;
    if (proven.has(fn)) return proven.get(fn);
    proven.set(fn,false);
    let name, ok=false;
    if (ts.isFunctionDeclaration(fn)) name=fn.name;
    else if (ts.isArrowFunction(fn) || ts.isFunctionExpression(fn)) {
      let binding=outer(fn);
      if (reactCall(binding.parent,'useCallback') && binding.parent.arguments[0]===binding)
        binding=outer(binding.parent);
      const p=binding.parent;
      if (ts.isVariableDeclaration(p) && p.initializer===binding) name=p.name;
      else ok=eventUse(binding);
    }
    if (name && ts.isIdentifier(name)) {
      const all=uses(name).filter(n=>!dependency(outer(n)));
      ok=all.length>0 && all.every(eventUse);
    }
    proven.set(fn,ok);
    return ok;
  }
  if (writes.some(call=>!eventOnly(owner(call)))) return fail('EARLY_WRITE_OUTSIDE_EVENT');
  error ||= countdownIssue(root[0],sym,imported,reactCall);
  return error ? fail(error) : {ok:true,issue:''};
}
function check(source) {
  try { return inspect(source); }
  catch { return fail('EARLY_GUARD_FAILED'); }
}
module.exports={check};
if (require.main===module && process.argv[2]==='--worker') {
  // Only TypeScript itself stays warm. Each request gets its own source file,
  // program, checker and binding maps. Never print source or parser diagnostics.
  const input=require('node:readline').createInterface({input:process.stdin,crlfDelay:Infinity});
  input.on('line', line=>{
    let id=null, result=fail('EARLY_SOURCE');
    try {
      const job=JSON.parse(line);
      if (Number.isSafeInteger(job.id) && job.id>0) {
        id=job.id;
        result=check(job.source);
      }
    } catch {}
    process.stdout.write(JSON.stringify({id,...result})+'\n');
  });
} else if (require.main===module) {
  let result=fail('EARLY_SOURCE');
  try {
    const raw=fs.readFileSync(0);
    if (raw.length<=192000) result=check(new TextDecoder('utf-8',{fatal:true}).decode(raw));
  } catch {}
  process.stdout.write(JSON.stringify(result)+'\n');
}

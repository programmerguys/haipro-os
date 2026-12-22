// SPDX-License-Identifier: Apache-2.0
// Lint a candidate, never import, transpile or evaluate it. Unknown values
// are intentionally different from absent props and from empty callbacks.
import ts from 'typescript';

const unknown = Symbol('dynamic');
const containers = new Set(['Canvas','Stack','Row','Tile','View','ScrollView','Pressable','SafeAreaView']);
const textTags = new Set(['Text','Ink','Label','Metric','Now']);
const buttons = new Set(['Action','Choice','AppMenu','Button','TouchableOpacity','TouchableHighlight']);
const plain = n => {
  while (n && (ts.isParenthesizedExpression(n) || ts.isAsExpression(n) ||
      ts.isSatisfiesExpression(n) || ts.isNonNullExpression(n))) n=n.expression;
  return n;
};

// Resolve only unambiguous, declarative literals. No type loader or file I/O.
function bindings(file) {
  const defs = new Map(), aliases = new Map();
  function bind(name,value) {
    if (ts.isIdentifier(name)) defs.set(name.text,defs.has(name.text) ? null : value);
  }
  function scan(n) {
    if (ts.isVariableDeclaration(n)) bind(n.name, n.parent.flags & ts.NodeFlags.Const ? n.initializer : null);
    if (ts.isParameter(n) || ts.isBindingElement(n)) bind(n.name,null);
    if (ts.isFunctionDeclaration(n) && n.name) bind(n.name,n);
    if (ts.isImportSpecifier(n)) {
      const mod=n.parent.parent.parent.moduleSpecifier.text;
      aliases.set(n.name.text, ['react-native','../livekit'].includes(mod) ? (n.propertyName??n.name).text : '');
    }
    ts.forEachChild(n,scan);
  }
  scan(file);
  function resolve(n,depth=0) {
    n=plain(n);
    if (!n || depth>12) return n;
    if (ts.isIdentifier(n) && defs.get(n.text)) return resolve(defs.get(n.text),depth+1);
    if (ts.isPropertyAccessExpression(n)) {
      let obj=resolve(n.expression,depth+1);
      if (ts.isCallExpression(obj) && obj.expression.getText(file)==='StyleSheet.create') obj=obj.arguments[0];
      if (obj && ts.isObjectLiteralExpression(obj) && obj.properties.every(p=>ts.isPropertyAssignment(p)&&!ts.isComputedPropertyName(p.name))) {
        const props=obj.properties.filter(p=>p.name.text===n.name.text);
        if (props.length===1) return resolve(props[0].initializer,depth+1);
      }
    }
    return n;
  }
  function literal(n) {
    if (!n) return undefined;
    n=resolve(n);
    if (ts.isStringLiteralLike(n)) return n.text;
    if (ts.isNumericLiteral(n)) return Number(n.text);
    if (ts.isPrefixUnaryExpression(n) && n.operator===ts.SyntaxKind.MinusToken && ts.isNumericLiteral(n.operand)) return -Number(n.operand.text);
    if (n.kind===ts.SyntaxKind.TrueKeyword) return true;
    if (n.kind===ts.SyntaxKind.FalseKeyword) return false;
    if (n.kind===ts.SyntaxKind.NullKeyword) return null;
    return unknown;
  }
  const arrays = new Map();
  function style(n,depth=0) {
    if (!n) return {};
    if (depth>10) return null;
    n=resolve(n);
    if (ts.isArrayLiteralExpression(n)) {
      if (arrays.has(n)) return arrays.get(n);
      arrays.set(n,null); // cyclic or recursive style aliases are unknown
      const flat=Object.create(null);
      for (const item of n.elements) {
        const next=style(item,depth+1);
        if (!next) return null;
        Object.assign(flat,next);
      }
      arrays.set(n,flat);
      return flat;
    }
    if (!ts.isObjectLiteralExpression(n)) return [null,false].includes(literal(n)) ? {} : null;
    const props=Object.create(null);
    for (const p of n.properties) {
      if (!ts.isPropertyAssignment(p) || ts.isComputedPropertyName(p.name)) return null;
      props[p.name.text]=literal(p.initializer);
    }
    return props;
  }
  function element(node) {
    if (!ts.isJsxElement(node) && !ts.isJsxSelfClosingElement(node)) return null;
    const tag=ts.isJsxElement(node)?node.openingElement:node;
    const name=tag.tagName.getText(file);
    const kind=aliases.get(name)??(defs.has(name)?'':name);
    const attrs=new Map();
    for (const a of tag.attributes.properties) {
      if (ts.isJsxSpreadAttribute(a)) return {kind, node, dynamic:true};
      const init=a.initializer;
      attrs.set(a.name.getText(file),init && ts.isJsxExpression(init)?init.expression:init);
    }
    const prop=k=>attrs.has(k)&&!attrs.get(k)?true:literal(attrs.get(k));
    return {kind,node,attrs,prop,style:style(attrs.get('style'))};
  }
  return {resolve,literal,element};
}

function noEffect(handler,resolve,literal) {
  if (!handler) return false;
  const fn=resolve(handler);
  if (literal(fn)===null || (ts.isIdentifier(fn)&&fn.text==='undefined')) return true;
  if (!ts.isFunctionLike(fn) || !fn.body) return false;
  function inert(n) {
    if (!n) return true;
    n=plain(n);
    if (ts.isVoidExpression(n)) return inert(n.expression);
    if (ts.isCallExpression(n)) {
      return /^console\.(?:log|info|debug|warn)$/.test(n.expression.getText()) && n.arguments.every(inert);
    }
    return literal(n)!==unknown || ts.isIdentifier(n) || ts.isArrowFunction(n) ||
      ts.isFunctionExpression(n) || (ts.isPropertyAccessExpression(n) && ts.isIdentifier(n.expression));
  }
  return ts.isBlock(fn.body) ? fn.body.statements.every(s=>ts.isEmptyStatement(s) ||
    ((ts.isExpressionStatement(s)||ts.isReturnStatement(s))&&inert(s.expression))) : inert(fn.body);
}

function luminance(value) {
  if (typeof value!=='string') return null;
  value=value.trim().toLowerCase();
  if (value==='black') return 0;
  if (value==='white') return 1;
  const hex=/^#([0-9a-f]{3}|[0-9a-f]{6})$/.exec(value)?.[1];
  const rgb=hex ? (hex.length===3?hex.replace(/./g,c=>c+c):hex).match(/../g).map(x=>parseInt(x,16))
    : /^rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*1(?:\.0+)?)?\)$/.exec(value)?.slice(1).map(Number);
  if (!rgb || rgb.some(x=>x>255)) return null;
  return rgb.reduce((sum,c,i)=>{
    const v=c/255;
    return sum+[.2126,.7152,.0722][i]*(v<=.04045?v/12.92:((v+.055)/1.055)**2.4);
  },0);
}

function background(el,parent,children) {
  const {style,kind,prop}=el;
  if (!style || style.opacity!=null && style.opacity!==1 || style.experimental_backgroundImage!=null) return null;
  if (children.some(child=>/^(?:props\.Wallpaper|ImageBackground|LinearGradient|Image|Svg)$/.test(child.kind)
       || child.style?.position==='absolute')) return null;
  if (kind==='Tile' && prop('material')==='night') return ['#102035','#2F5968'];
  if ('backgroundColor' in style && style.backgroundColor!=='transparent') return [style.backgroundColor];
  if (kind==='Canvas') {
    const theme=prop('theme');
    return theme===unknown?null:[theme==='light'?'#F6F5F3':'#080809'];
  }
  if (kind==='Tile') return null; // translucent depends on underlying content
  return containers.has(kind)||textTags.has(kind)?parent:null;
}

// Only count nonshrinkable, fixed sizes in ordinary, unwrapped normal flow.
// Unknown siblings may add space, but can also introduce negative offsets.
function excess(el,children,limits) {
  const {kind,style}=el;
  if (!style || !containers.has(kind) || kind==='ScrollView' || style.transform ||
      !children.length || [unknown,'wrap','wrap-reverse'].includes(style.flexWrap) ||
      (kind==='Row' && style.flexWrap!=='nowrap') || style.flexDirection===unknown) return;
  const dir=style.flexDirection??(kind==='Row'?'row':'column');
  if (typeof dir!=='string') return;
  const axis=dir.startsWith('row')?'width':'height';
  let limit=limits[axis];
  if ((style.overflow==='hidden'||kind==='Tile') && Number.isFinite(style[axis])) limit=Math.min(limit,style[axis]);
  if (!(limit>0 && Number.isFinite(limit))) return;
  let total=0;
  for (const child of children) {
    const s=child.style;
    if (!s || s.transform || s.position || s.flex || s.flexShrink || s.flexBasis ||
        s.display || Object.keys(s).some(k=>k.startsWith('margin')&&(s[k]===unknown || s[k]<0))) return;
    if (!['View','Pressable','Stack','Row','Tile'].includes(child.kind)) continue;
    if (axis==='width' && !['View','Pressable'].includes(child.kind)) continue; // kit caps width
    if (s[axis==='width'?'maxWidth':'maxHeight']!=null) continue;
    if (Number.isFinite(s[axis]) && s[axis]>0) total+=s[axis];
  }
  if (total>limit+1) return axis;
}

function returnsOf(fn) {
  if (!fn?.body) return [];
  if (!ts.isBlock(fn.body)) return [fn.body];
  const values=[];
  function find(n) {
    if (ts.isReturnStatement(n)) values.push(n.expression);
    else if (!ts.isFunctionLike(n)) ts.forEachChild(n,find);
  }
  find(fn.body);
  return values;
}

export function reviewNative(code,{surface='home',width=360,height=730}={}) {
  const file=ts.createSourceFile('Screen.tsx',code,ts.ScriptTarget.Latest,true,ts.ScriptKind.TSX);
  if (file.parseDiagnostics.length) return []; // the syntax/type checker owns invalid source
  const {resolve,literal,element}=bindings(file);
  const entry=file.statements.find(n=>ts.isExportAssignment(n) ||
    (ts.isFunctionDeclaration(n)&&n.modifiers?.some(m=>m.kind===ts.SyntaxKind.DefaultKeyword)));
  if (!entry) return [];
  const values=returnsOf(ts.isExportAssignment(entry)?resolve(entry.expression):entry);
  const issues=new Set();
  function report(node,message) {
    const line=file.getLineAndCharacterOfPosition(node.getStart(file)).line+1;
    issues.add('L'+line+' '+message);
  }
  function empty(node) {
    if (!node) return true;
    node=plain(node);
    if (ts.isJsxText(node)) return !node.text.trim();
    if (ts.isJsxExpression(node)) return empty(node.expression);
    if (ts.isJsxFragment(node)) return node.children.every(empty);
    const el=element(node);
    if (!el) {
      const v=literal(node);
      return v===null || typeof v==='boolean' || (typeof v==='string' && !v.trim());
    }
    if (el.dynamic || el.attrs.has('children') || !el.style) return false;
    if (el.style.display==='none' || (el.style.opacity===0&&!el.attrs.has('onLayout'))) return true;
    if (el.kind!=='Canvas' && Object.keys(el.style).some(k=>/^(background|border|shadow|outline|width|height|position|transform)/.test(k))) return false;
    return ['Canvas','Stack','Row','View','ScrollView','Text','Ink','Label'].includes(el.kind)
      && (!node.children || node.children.every(empty));
  }
  if (values.length && values.every(empty)) {
    report(entry,surface==='lock'?'锁屏没有可见内容，请提供可读的锁屏信息。':'画面没有可见内容，请呈现真实信息或有意义的空状态。');
    return [...issues];
  }
  function visit(node,paint,limits,active=false) {
    if (!node || issues.size>=5) return;
    if (ts.isConditionalExpression(node)) {
      const state=literal(node.condition);
      if (state!==false) visit(node.whenTrue,paint,limits,active);
      if (state!==true) visit(node.whenFalse,paint,limits,active);
      return;
    }
    if (ts.isBinaryExpression(node)&&node.operatorToken.kind===ts.SyntaxKind.AmpersandAmpersandToken&&literal(node.left)===false) return;
    const el=element(node);
    if (!el) return ts.forEachChild(node,n=>visit(n,paint,limits,active));
    const kids=node.children??[];
    const direct=kids.map(element).filter(Boolean);
    if (el.dynamic) {
      for (const k of kids) visit(k,null,{width:Infinity,height:Infinity},true);
      return;
    }
    const {kind,prop,style,attrs}=el;
    if (style?.display==='none') return;
    const disabled=prop('disabled') || prop('accessibilityState')===unknown;
    const events=[...attrs.keys()].filter(k=>/^on(?:Press|LongPress|Touch|Responder|Accessibility|Click)/.test(k));
    const roleButton=prop('accessibilityRole')==='button'||prop('role')==='button';
    const actionable=buttons.has(kind)||kind==='Pressable'||(roleButton&&['Text','View','Ink','Label'].includes(kind));
    if (!active && !disabled && events.length===1 && ['onPress','onLongPress'].includes(events[0]) &&
        noEffect(attrs.get(events[0]),resolve,literal)) {
      report(node,'点击没有实际操作。请调用有效的状态更新或系统动作，暂不可用时标明禁用。');
    } else if (!active && !disabled && actionable && !events.length && !direct.some(c=>c.dynamic||c.attrs?.has('onPress'))) {
      report(node,'按钮没有绑定操作。请接入真实回调，或去掉按钮语义。');
    }
    const bg=background(el,paint,direct);
    if (bg && style && textTags.has(kind) && !style.textShadowColor &&
        (kind==='Now'||kind==='Metric'||kids.some(k=>!empty(k)))) {
      const fg=luminance(style.color??(['Ink','Metric','Now'].includes(kind)?prop('color'):undefined));
      if (fg!=null && bg.every(fill=>{
        const b=luminance(fill);
        return b!=null && (Math.max(fg,b)+.05)/(Math.min(fg,b)+.05)<3;
      })) report(node,'文字与背景反差过低。请换用清晰的前景颜色，或让 Ink 使用材质默认颜色。');
    }
    const scroll=kind==='ScrollView';
    const horizontal=prop('horizontal');
    if (scroll) limits={width:horizontal===false||horizontal===undefined?limits.width:Infinity,
                        height:horizontal===true?limits.height:Infinity};
    const axis=excess(el,direct,limits);
    if (!axis && (kind==='Pressable' || kind==='View') && style && kids.length &&
        !style.transform && !style.position && !style.flex && !style.flexShrink &&
        !style.flexBasis && !style.overflow && !Object.keys(style).some(k=>k.startsWith('margin'))) {
      for (const dim of ['width','height']) {
        const max=dim==='width'?'maxWidth':'maxHeight';
        if (style[max]==null && Number.isFinite(style[dim]) && style[dim]>limits[dim]+1) {
          report(node,dim==='width'?'容器固定宽度超出屏幕，请改用可用宽度或设置横向滚动。'
            :'容器固定高度超出屏幕，请改用可用高度或设置纵向滚动。');
        }
      }
    }
    if (axis) report(node,axis==='width'?'同一行的固定宽度已超出可用空间，请允许换行、收缩或横向滚动。'
      :'纵向固定高度已超出可用空间，请允许自适应或纵向滚动。');
    // A wrapper supplied by the owner may implement its own scroll or zoom.
    const constrained=containers.has(kind) && style && !style.transform;
    const next=constrained ? limits : {width:Infinity,height:Infinity};
    for (const k of kids) visit(k,bg,next,active||events.length>0);
  }
  for (const value of values) visit(value,null,{width,height});
  return [...issues];
}

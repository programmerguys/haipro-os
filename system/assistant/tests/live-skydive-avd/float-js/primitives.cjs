'use strict';

// A compile-time vocabulary for native styles. No JSX or business state is
// inserted. Children, order, callbacks and hook identity belong to the author.
const tokens = require('./primitives.json');
const own = (dict, token) => Object.hasOwn(dict,token) && dict[token];

function luminance(hex) {
  const [r,g,b]=hex.slice(1).match(/../g).map(value=>{
    const channel=parseInt(value,16)/255;
    return channel<=0.04045 ? channel/12.92 : ((channel+0.055)/1.055)**2.4;
  });
  return 0.2126*r + 0.7152*g + 0.0722*b;
}
function readable(fg,bg) {
  const a=luminance(fg), b=luminance(bg);
  return (Math.max(a,b)+0.05)/(Math.min(a,b)+0.05)>=4.5;
}

function expandPrimitives(code, ts) {
  const used = new Set(), fixes = new Set();
  if (!/\b(?:kit|className)\s*=/.test(code)) return {code, primitives:[], fixes:[]};
  const file = ts.createSourceFile('Float.tsx',code,ts.ScriptTarget.Latest,true,ts.ScriptKind.TSX);
  if (file.parseDiagnostics.length) throw new Error('MDX_SYNTAX');
  const edits = [];
  const patch = (node, value) => edits.push([node.getStart(file), node.end, value]);
  function resolve(value, tag) {
    const text = tag === 'Text';
    const style = text ? {color:tokens.paint.ink[0],includeFontPadding:false} :
      tag === 'Pressable' ? {minWidth:48,minHeight:48} : {};
    const words = value.trim().split(/\s+/).filter(Boolean);
    for (const word of words) {
      const paint = own(tokens.paint,word);
      const part = (text && own(tokens.type,word)) || own(tokens.shape,word) || own(tokens.flow,word);
      if (paint) style[text?'color':'backgroundColor'] = paint[text ? 0 : 1];
      else if (part) Object.assign(style,part);
      else throw new Error('MDX_KIT_TOKEN');
      used.add(word);
    }
    return style;
  }
  // Limit colour correction to palette pairs. Never override native styles.
  const valueOf = a=>a&&ts.isJsxExpression(a)?a.expression:a;
  function background(node) {
    for (let p=node.parent?.parent;p;p=p.parent) {
      if(!ts.isJsxElement(p))continue;
      const props=p.openingElement.attributes.properties;
      const style=valueOf(props.find(a=>a.name?.text==='style')?.initializer);
      if(props.some(ts.isJsxSpreadAttribute) || (style&&(!ts.isObjectLiteralExpression(style)||
         style.properties.some(p=>!p.name||ts.isComputedPropertyName(p.name)||p.name.text==='backgroundColor'))))return;
      const kit=valueOf((props.find(a=>a.name?.text==='kit')??props.find(a=>a.name?.text==='className'))?.initializer);
      if(!kit)continue;
      if(ts.isConditionalExpression(kit))return kit;
      if(ts.isStringLiteralLike(kit)&&resolve(kit.text,'View').backgroundColor)return kit;
    }
  }
  function autoInk(style,bg) {
    if(!style.color||!bg||!ts.isStringLiteralLike(bg))return;
    const fill=resolve(bg.text,'View').backgroundColor;
    if(!fill||readable(style.color,fill))return;
    const pair=Object.values(tokens.paint).find(v=>v[1]===fill);
    const color=[pair?.[0],tokens.paint.ink[0],tokens.paint.white[0]].find(c=>c&&readable(c,fill));
    if(color) {
      fixes.add('kit contrast '+style.color+' on '+fill+' -> '+color);
      style.color=color;
    }
  }
  function styleSource(expr, tag, omit, bg) {
    if (ts.isParenthesizedExpression(expr)) return styleSource(expr.expression,tag,omit,bg);
    if (ts.isConditionalExpression(expr)) {
      const aligned=bg&&ts.isConditionalExpression(bg)&&bg.condition.getText(file)===expr.condition.getText(file);
      const yes=styleSource(expr.whenTrue,tag,omit,aligned?bg.whenTrue:bg);
      const no=styleSource(expr.whenFalse,tag,omit,aligned?bg.whenFalse:bg);
      return '(('+expr.condition.getText(file)+')?'+yes+':'+no+')';
    }
    if (!ts.isStringLiteralLike(expr)) throw new Error('MDX_KIT_LITERAL');
    const style = resolve(expr.text,tag);
    for(const key of omit)delete style[key];
    if(tag==='Text'&&bg) {
      // A pure state lookup can supply both the background and its text colour.
      // Never duplicate calls, assignments, or arbitrary conditional expressions.
      if(ts.isConditionalExpression(bg)&&/^ui[.][a-zA-Z_$][\w$]*(?:\[[a-zA-Z_$][\w$]*\])?$/.test(bg.condition.getText(file))){
        const yes=styleSource(expr,tag,omit,bg.whenTrue),no=styleSource(expr,tag,omit,bg.whenFalse);
        return yes===no ? yes : '(('+bg.condition.getText(file)+')?'+yes+':'+no+')';
      }
      autoInk(style,bg);
    }
    return '{'+Object.entries(style).map(([k,v])=>k+':'+JSON.stringify(v)).join(',')+'}';
  }
  function visit(node) {
    if (ts.isJsxOpeningElement(node)||ts.isJsxSelfClosingElement(node)) {
      const props=node.attributes.properties;
      const attr=name=>props.find(a=>ts.isJsxAttribute(a)&&a.name.text===name);
      // Accept a Web property spelling only for literal, known kit vocabulary.
      // Never forward arbitrary CSS or silently discard unknown styles.
      const alias=attr('className');
      const native=attr('kit');
      let kit=native;
      if (!native && alias && ts.isStringLiteral(alias.initializer ?? alias) &&
          alias.initializer.text.trim()) {
        kit=alias;
        fixes.add('className -> kit');
      }
      if(kit) {
        const tag=node.tagName.getText(file);
        if(!['Text','View','Pressable'].includes(tag))throw new Error('MDX_KIT_TARGET');
        const st=attr('style');
        const val=kit.initializer;
        const expr=val&&ts.isJsxExpression(val)?val.expression:val;
        if(!expr)throw new Error('MDX_KIT_LITERAL');
        const obj=st?.initializer?.expression;
        const literal=obj&&ts.isObjectLiteralExpression(obj);
        const omit=literal ? obj.properties.map(p=>p.name?.text).filter(Boolean) : [];
        const base=styleSource(expr,tag,omit,tag==='Text'&&!omit.includes('backgroundColor')?background(node):undefined);
        if (!st) patch(kit,'style={'+base+'}');
        else {
          if(!obj)throw new Error('MDX_KIT_STYLE');
          patch(kit,'');
          if (literal && base.startsWith('{')) {
            // Leave explicit properties visible to preflight, including sizes.
            const first=obj.getStart(file)+1;
            if(base.length>2)edits.push([first,first,base.slice(1,-1)+',']);
          } else if (ts.isArrowFunction(obj)&&tag==='Pressable'&&!ts.isBlock(obj.body)) {
            patch(obj.body,'['+base+',('+obj.body.getText(file)+')]');
          } else patch(obj,'['+base+',('+obj.getText(file)+')]');
        }
      }
    }
    ts.forEachChild(node,visit);
  }
  visit(file);
  let next=code.length;
  for(const [a,b,s] of edits.sort((x,y)=>y[0]-x[0])) {
    if(b>next)throw new Error('MDX_KIT_OVERLAP');
    code=code.slice(0,a)+s+code.slice(b);
    next=a;
  }
  return {code,primitives:[...used],fixes:[...fixes]};
}
module.exports={expandPrimitives};

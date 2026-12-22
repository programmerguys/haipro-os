// Pure TSX analysis. No module loading from the document, transpiling or eval.
import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {resolve} from 'node:path';
import {fileURLToPath} from 'node:url';

const ts = createRequire(new URL('../../../agent-app/package.json', import.meta.url))('typescript');
const K = ts.SyntaxKind;
const finite = Number.isFinite;
const MAX_CELLS = 2048;
const scalar = v => typeof v === 'number' || typeof v === 'string' || typeof v === 'boolean';
const numeric = v => finite(v) ? v : typeof v === 'string' && v.trim() && finite(Number(v)) ? Number(v) : undefined;
const math = new Map(['floor','trunc','ceil','round','min','max','abs','sqrt','pow'].map(k => [k, Math[k]]));
const coordinateWrappers = /^(?:transform|rotation|rotate|scale[XY]?|translate[XY]?|matrix|clipPath|mask|style)$/;
const hidden = new Set(['Defs','ClipPath','Mask','Symbol','Pattern','Marker','ForeignObject']);
const ungroup = n => {
  while (n && (ts.isParenthesizedExpression(n) || ts.isAsExpression(n) ||
      ts.isTypeAssertionExpression(n) || ts.isNonNullExpression(n) || ts.isSatisfiesExpression(n))) n=n.expression;
  return n;
};

function binary(k,a,b) {
  if (!finite(a) || !finite(b)) return undefined;
  switch (k) {
    case K.PlusToken: return a+b;
    case K.MinusToken: return a-b;
    case K.AsteriskToken: return a*b;
    case K.SlashToken: return b ? a/b : undefined;
    case K.PercentToken: return b ? a%b : undefined;
    case K.AsteriskAsteriskToken: return a**b;
    case K.LessThanToken: return a<b;
    case K.LessThanEqualsToken: return a<=b;
    case K.GreaterThanToken: return a>b;
    case K.GreaterThanEqualsToken: return a>=b;
    case K.EqualsEqualsEqualsToken: return a===b;
    case K.ExclamationEqualsEqualsToken: return a!==b;
  }
}

function bind(name, value, env) {
  if (ts.isIdentifier(name)) {
    env.set(name.text,value);
  } else if (ts.isArrayBindingPattern(name) || ts.isObjectBindingPattern(name)) {
    name.elements.forEach((item,i) => {
      if (!ts.isBindingElement(item)) return;
      const key=ts.isArrayBindingPattern(name) ? i : (item.propertyName ?? item.name).text;
      const member=!item.dotDotDotToken && value && typeof value==='object' && Object.hasOwn(value,key);
      bind(item.name,member ? value[key] : undefined,env);
    });
  }
}

function parameters(fn,env,args) {
  const local=new Map(env);
  fn.parameters.forEach((p,i)=>bind(p.name,p.dotDotDotToken ? undefined : args[i],local));
  return local;
}

function parseBox(s) {
  if (typeof s!=='string') return;
  const a=s.trim().split(/[\s,]+/).map(Number);
  if (a.length!==4 || !a.every(finite) || a[2]<=0 || a[3]<=0) return;
  return [a[0],a[1],a[0]+a[2],a[1]+a[3]];
}

export function inspectGeometry(source) {
  if (typeof source!=='string' || !source.trim() || source.length>524288) return [];
  const findings=new Map();
  let budget=250000, elements=65536;
  const pageSymbol=Symbol('usePage');
  let pageConstants;
  const available=()=>--budget>0;
  const file=ts.createSourceFile('Surface.tsx',source,ts.ScriptTarget.Latest,true,ts.ScriptKind.TSX);
  if (file.parseDiagnostics.length) return [];

  // The only recognized iteration sources are statically known arrays and
  // Array.from. Unknown cells stay unknown; their indices are still exact.
  function iteration(call,env,depth) {
    if (depth>50 || !ts.isPropertyAccessExpression(call.expression)) return;
    const {expression:obj,name}=call.expression;
    const from=name.text==='from' && ts.isIdentifier(obj) && obj.text==='Array' && !env.has('Array');
    if (!from && name.text!=='map') return;
    const a=value(from ? call.arguments[0] : obj,env,depth+1);
    const length=a?.length;
    if (!Number.isInteger(length) || length<0 || length>MAX_CELLS || (!from && !Array.isArray(a))) return;
    const fn=ungroup(call.arguments[from ? 1 : 0]);
    const inline=fn && (ts.isArrowFunction(fn) || ts.isFunctionExpression(fn)) && fn.body;
    return {a,length,fn:inline ? fn : undefined,identity:from && !fn,from};
  }

  function value(node,env,depth=0) {
    const n=ungroup(node);
    if (!n || depth>50 || !available()) return;
    const read=c=>value(c,env,depth+1);
    if (ts.isNumericLiteral(n)) return Number(n.text);
    if (ts.isStringLiteralLike(n)) return n.text;
    if (ts.isIdentifier(n)) return env.get(n.text);
    if (n.kind===K.TrueKeyword || n.kind===K.FalseKeyword) return n.kind===K.TrueKeyword;
    if (ts.isTemplateExpression(n)) {
      let result=n.head.text;
      for (const part of n.templateSpans) {
        const v=read(part.expression);
        if (!scalar(v) || result.length>300) return;
        result+=String(v)+part.literal.text;
      }
      return result;
    }
    if (ts.isArrayLiteralExpression(n)) {
      if ((elements-=n.elements.length)<0 || n.elements.length>MAX_CELLS || n.elements.some(ts.isSpreadElement)) return;
      return n.elements.map(read);
    }
    if (ts.isObjectLiteralExpression(n)) {
      const record=Object.create(null);
      for (const p of n.properties) {
        if (ts.isPropertyAssignment(p) && !ts.isComputedPropertyName(p.name)) record[p.name.text]=read(p.initializer);
        else if (ts.isShorthandPropertyAssignment(p)) record[p.name.text]=read(p.name);
        else return;
      }
      return record;
    }
    if (ts.isPropertyAccessExpression(n) || ts.isElementAccessExpression(n)) {
      const obj=read(n.expression);
      const k=ts.isElementAccessExpression(n)?read(n.argumentExpression):n.name.text;
      if (obj && typeof obj==='object' && scalar(k) && Object.hasOwn(obj,k)) return obj[k];
      return;
    }
    if (ts.isPrefixUnaryExpression(n)) {
      const v=read(n.operand);
      if (finite(v)) return n.operator===K.MinusToken ? -v : n.operator===K.PlusToken ? v : undefined;
    }
    if (ts.isBinaryExpression(n)) return binary(n.operatorToken.kind,read(n.left),read(n.right));
    if (ts.isConditionalExpression(n)) {
      const c=read(n.condition);
      if (scalar(c)) return read(c ? n.whenTrue : n.whenFalse);
    }
    if (ts.isCallExpression(n) && ts.isIdentifier(n.expression) && env.get(n.expression.text)===pageSymbol) {
      return pageConstants;
    }
    if (ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression)) {
      const {expression:obj,name}=n.expression;
      if (ts.isIdentifier(obj) && obj.text==='Math' && !env.has('Math') && math.has(name.text) && n.arguments.length<=10) {
        const args=n.arguments.map(read);
        return args.every(finite) ? math.get(name.text)(...args) : undefined;
      }
      const it=iteration(n,env,depth);
      if (it) {
        if ((elements-=it.length)<0) return;
        if (!it.fn || ts.isBlock(it.fn.body)) return it.identity && Array.isArray(it.a) ? it.a : Array(it.length).fill(undefined);
        const cells=[];
        for (let i=0;i<it.length && available();i++) {
          const local=parameters(it.fn,env,[it.a[i],i,it.from ? undefined : it.a]);
          cells.push(value(it.fn.body,local,depth+1));
        }
        if (cells.length===it.length) return cells;
      }
    }
  }

  function shape(tag,el,attrs,env,box,cell) {
    const dim=(k,fallback)=>attrs.has(k) ? numeric(value(attrs.get(k),env)) : fallback;
    let bounds;
    if (tag==='Rect') {
      const x=dim('x',0), y=dim('y',0), w=dim('width'), h=dim('height');
      if (w<=0 || h<=0) return;
      bounds=[x,y,x+w,y+h];
    } else {
      const cx=dim('cx',0), cy=dim('cy',0), r=dim('r');
      if (!(r>0)) return;
      bounds=[cx-r,cy-r,cx+r,cy+r];
    }
    bounds.forEach((v,i)=>{
      if (!finite(v)) return;
      const delta=(i<2 ? -1 : 1)*(v-box[i]);
      if (delta<=1e-6) return;
      const prev=findings.get(el.pos);
      if (prev && prev.delta>=delta) return;
      const line=file.getLineAndCharacterOfPosition(el.getStart(file)).line+1;
      const at=cell ? ' 第'+cell+'格' : '';
      const side=['左','上','右','下'][i];
      const message='SVG L'+line+' '+tag+at+side+'边界 '+Number(v.toFixed(3))+' 超出 viewBox '+side+'界 '+box[i]+'，请调整间距、尺寸或视区。';
      findings.set(el.pos,{delta,message});
    });
  }

  function visit(node,env,box,cell,depth=0) {
    if (!node || depth>180 || !available()) return;
    const walk=(n,e=env,b=box,index=cell)=>visit(n,e,b,index,depth+1);
    if (ts.isSourceFile(node) || ts.isBlock(node)) {
      const local=new Map(env);
      for (const statement of node.statements) {
        // Branch-dependent early returns make later cells uncertain.
        if (ts.isIfStatement(statement)) {
          const cond=value(statement.expression,local);
          if (!scalar(cond)) break;
          const branch=cond ? statement.thenStatement : statement.elseStatement;
          if (branch) walk(branch,local);
          if (branch && (ts.isReturnStatement(branch)||ts.isBlock(branch))) break;
          continue;
        }
        walk(statement,local);
        if (ts.isReturnStatement(statement)) break;
      }
      return;
    }
    if (ts.isVariableDeclarationList(node)) {
      for (const decl of node.declarations) {
        walk(decl.initializer);
        bind(decl.name,node.flags & ts.NodeFlags.Const ? value(decl.initializer,env) : undefined,env);
      }
      return;
    }
    if (ts.isFunctionLike(node)) {
      if (node.body) walk(node.body,parameters(node,env,[]));
      return;
    }
    if (ts.isConditionalExpression(node)) {
      const c=value(node.condition,env);
      if (scalar(c)) walk(c ? node.whenTrue : node.whenFalse);
      return;
    }
    if (ts.isBinaryExpression(node) && [K.AmpersandAmpersandToken,K.BarBarToken,K.QuestionQuestionToken].includes(node.operatorToken.kind)) {
      const c=value(node.left,env);
      if (scalar(c) && (node.operatorToken.kind===K.AmpersandAmpersandToken ? c : node.operatorToken.kind===K.BarBarToken && !c)) walk(node.right);
      return;
    }
    if (ts.isCallExpression(node)) {
      const it=iteration(node,env,0);
      if (it?.fn) {
        for (let i=0;i<it.length && available();i++) {
          walk(it.fn.body,parameters(it.fn,env,[it.a[i],i,it.from ? undefined : it.a]),box,i+1);
        }
        return;
      }
      if (ts.isPropertyAccessExpression(node.expression) && ['map','from'].includes(node.expression.name.text)) return;
    }
    if (ts.isJsxElement(node) || ts.isJsxSelfClosingElement(node)) {
      const el=ts.isJsxElement(node) ? node.openingElement : node;
      const tag=el.tagName.getText(file).split('.').at(-1);
      if (hidden.has(tag)) return;
      const attrs=new Map();
      for (const a of el.attributes.properties) {
        if (!ts.isJsxAttribute(a)) return;
        const init=a.initializer;
        attrs.set(a.name.getText(file),init && ts.isJsxExpression(init) ? init.expression : init);
      }
      if (tag==='Svg' || tag==='svg') {
        box=parseBox(value(attrs.get('viewBox'),env));
      } else if (box) {
        if ([...attrs.keys()].some(k=>coordinateWrappers.test(k))) return;
        if (tag==='Rect' || tag==='Circle') shape(tag,el,attrs,env,box,cell);
        else if (tag!=='G' && tag!=='g') box=undefined;
      }
      if (ts.isJsxElement(node)) for (const child of node.children) walk(child,env,box);
      return;
    }
    ts.forEachChild(node,n=>walk(n));
  }

  // Cross the generated hook boundary by projecting constants from a simple
  // return record. Never invoke the hook or derive live state from an initial
  // render. Unknown props, stateful calls and callback values stay undefined.
  const globals=new Map();
  const hook=file.statements.find(n=>ts.isFunctionDeclaration(n) && n.name?.text==='usePage');
  if (hook?.body) {
    const local=parameters(hook,globals,[]);
    for (const statement of hook.body.statements) {
      if (ts.isReturnStatement(statement)) {
        const result=value(statement.expression,local);
        if (result && typeof result==='object' && !Array.isArray(result)) pageConstants=result;
        break;
      }
      if (ts.isVariableStatement(statement)) {
        const vars=statement.declarationList;
        for (const decl of vars.declarations) {
          bind(decl.name,vars.flags & ts.NodeFlags.Const ? value(decl.initializer,local) : undefined,local);
        }
      } else if (!ts.isFunctionDeclaration(statement) && !ts.isExpressionStatement(statement)) break;
    }
    globals.set('usePage',pageSymbol);
  }
  visit(file,globals,undefined);
  return [...findings.values()].sort((a,b)=>b.delta-a.delta).slice(0,3).map(v=>v.message);
}

if (process.argv[1] && resolve(process.argv[1])===fileURLToPath(import.meta.url)) {
  try { process.stdout.write(JSON.stringify(inspectGeometry(readFileSync(0,'utf8')))+'\n'); }
  catch { process.stdout.write('[]\n'); }
}

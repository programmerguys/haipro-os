'use strict';

// The lowerer binds the sole return object of usePage to ui. A name omitted
// from that namespace is recoverable only when it is an unbound reference
// inside the rendered JSX, with an unambiguous property in that return.
function qualifyHookFields(code, ts) {
  const name='Float.tsx';
  const f=ts.createSourceFile(name,code,ts.ScriptTarget.Latest,true,ts.ScriptKind.TSX);
  const find=n=>f.statements.find(s=>ts.isFunctionDeclaration(s)&&s.name?.text===n)?.body;
  const hook=find('usePage'), page=find('Desktop');
  const returns=hook?.statements.filter(ts.isReturnStatement);
  const shape=returns?.[0]?.expression;
  const root=page?.statements.find(ts.isReturnStatement)?.expression;
  const unchanged={code,fixes:[]};
  if (!shape||returns.length!==1||!ts.isObjectLiteralExpression(shape)||!root||f.parseDiagnostics.length) return unchanged;
  const fields=new Set();
  for (const p of shape.properties) {
    if ((!ts.isShorthandPropertyAssignment(p)&&!ts.isPropertyAssignment(p))||!ts.isIdentifier(p.name)) return unchanged;
    fields.add(p.name.text);
  }
  const binding=page.statements.filter(ts.isVariableStatement).flatMap(s=>[...s.declarationList.declarations])
    .find(d=>d.name.text==='ui'&&d.initializer&&ts.isCallExpression(d.initializer)&&d.initializer.expression.text==='usePage');
  if(!binding)return unchanged;
  const options={noLib:true,noResolve:true,types:[],jsx:ts.JsxEmit.React};
  const host=ts.createCompilerHost(options);
  host.getSourceFile=n=>n===name?f:undefined;
  host.fileExists=n=>n===name;
  host.readFile=()=>undefined;
  const checker=ts.createProgram([name],options,host).getTypeChecker();
  // One redundant literal wrapper is unambiguous when every read on the
  // host binding names a real member of the inner object. Do not rewrite
  // intentional nested namespaces or dynamic access.
  const only=shape.properties[0];
  if (fields.size===1&&shape.properties.length===1&&fields.has('ui')&&ts.isPropertyAssignment(only)
      &&ts.isObjectLiteralExpression(only.initializer)) {
    const inner=only.initializer;
    const keys=new Set(inner.properties.filter(p=>ts.isShorthandPropertyAssignment(p)||ts.isPropertyAssignment(p)).map(p=>p.name.text));
    const reads=[];
    function collect(n) {
      if (ts.isIdentifier(n)&&n.text==='ui'&&checker.getSymbolAtLocation(n)===checker.getSymbolAtLocation(binding.name)) {
        reads.push(ts.isPropertyAccessExpression(n.parent)&&n.parent.expression===n?n.parent.name.text:null);
      }
      ts.forEachChild(n,collect);
    }
    collect(root);
    if (reads.length&&!keys.has('ui')&&reads.every(key=>key&&keys.has(key))) {
      return {code:code.slice(0,shape.getStart(f))+inner.getText(f)+code.slice(shape.end),fixes:['unwrap usePage.ui']};
    }
  }
  const fixes=new Set(), positions=[];
  const hostUI=checker.getSymbolAtLocation(binding.name);
  function otherReturn(n) {
    if(ts.isFunctionLike(n))return false;
    if(ts.isReturnStatement(n))return n!==returns[0];
    return ts.forEachChild(n,otherReturn);
  }
  const uniqueReturn=fields.size===shape.properties.length&&!otherReturn(hook);
  function styleShorthand(prop) {
    const obj=prop.parent, expr=obj.parent, attr=expr.parent;
    if(!uniqueReturn||prop.objectAssignmentInitializer||prop.name.text==='__proto__'||
        !ts.isObjectLiteralExpression(obj)||!ts.isJsxExpression(expr)||expr.expression!==obj||
        !ts.isJsxAttribute(attr)||attr.name.getText(f)!=='style')return false;
    // A shorthand's own symbol is its property key, not its lexical value.
    return !checker.getShorthandAssignmentValueSymbol(prop)&&
      checker.resolveName('ui',prop.name,ts.SymbolFlags.Value,false)===hostUI;
  }
  function visit(n) {
    if(ts.isShorthandPropertyAssignment(n)&&fields.has(n.name.text)&&styleShorthand(n)){
      fixes.add('ui.'+n.name.text);
      positions.push([n.name.getStart(f),n.name.getText(f)+':ui.']);
    } else if(ts.isIdentifier(n)&&fields.has(n.text)&&ts.isInExpressionContext(n)&&
        !ts.isShorthandPropertyAssignment(n.parent)&&!ts.isJsxAttribute(n.parent)&&
        !ts.isJsxOpeningElement(n.parent)&&!ts.isJsxClosingElement(n.parent)&&!ts.isJsxSelfClosingElement(n.parent)&&
        !(ts.isPropertyAccessExpression(n.parent)&&n.parent.name===n)&&
        !checker.getSymbolAtLocation(n)&&checker.resolveName('ui',n,ts.SymbolFlags.Value,false)===hostUI) {
      fixes.add('ui.'+n.text);
      positions.push([n.getStart(f),'ui.']);
    }
    ts.forEachChild(n,visit);
  }
  visit(root);
  for (const [at,prefix] of positions.reverse())code=code.slice(0,at)+prefix+code.slice(at);
  return {code,fixes:[...fixes]};
}
module.exports={qualifyHookFields};

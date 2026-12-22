'use strict';

// Only consider local, synchronous forEach passes over a fixed literal list.
// The regular strict RN checker still checks every edit and the whole hook.
function inferCollections(code, ts) {
  const fixes = [], edits = [];
  const unchanged = {code, fixes};
  if (!code.includes('forEach')) return unchanged;
  const file = ts.createSourceFile('Collections.tsx', code, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  const body = file.statements.find(s => ts.isFunctionDeclaration(s) && s.name?.text === 'usePage')?.body;
  if (!body || file.parseDiagnostics.length) return unchanged;
  const opts = {noLib:true, noResolve:true, types:[], strict:true, jsx:ts.JsxEmit.React};
  const host = ts.createCompilerHost(opts);
  host.getSourceFile = n => n === file.fileName ? file : undefined;
  host.readFile = () => undefined;
  host.fileExists = n => n === file.fileName;
  const checker = ts.createProgram([file.fileName], opts, host).getTypeChecker();
  const decl = n => ts.isIdentifier(n) ? checker.getSymbolAtLocation(n)?.valueDeclaration : undefined;
  const refs = new Map(), lists = [], empty = [], arrays = new Set();
  function visit(n) {
    if (ts.isIdentifier(n)) {
      const d = ts.isShorthandPropertyAssignment(n.parent)
        ? checker.getShorthandAssignmentValueSymbol(n.parent)?.valueDeclaration : decl(n);
      if (d && d.name !== n) {
        if (!refs.has(d)) refs.set(d, []);
        refs.get(d).push(n);
      }
    }
    ts.forEachChild(n, visit);
  }
  visit(body);
  for (const s of body.statements) {
    if (!ts.isVariableStatement(s) || !(s.declarationList.flags & ts.NodeFlags.Const)) continue;
    for (const d of s.declarationList.declarations) {
      const init = d.initializer;
      if (!init || d.type || !ts.isIdentifier(d.name)) continue;
      if (ts.isObjectLiteralExpression(init) && !init.properties.length) empty.push(d);
      if (!ts.isArrayLiteralExpression(init)) continue;
      if (!init.elements.length) arrays.add(d);
      else if (init.elements.every(e => ts.isStringLiteral(e) && e.text !== '__proto__')) lists.push(d);
    }
  }

  function pass(id) {
    const prop = id.parent, call = prop.parent;
    if (!ts.isPropertyAccessExpression(prop) || prop.expression !== id || prop.name.text !== 'forEach' ||
        !ts.isCallExpression(call) || call.expression !== prop || call.arguments.length !== 1 ||
        !ts.isExpressionStatement(call.parent) || call.parent.parent !== body) return;
    const fn = call.arguments[0];
    if (!ts.isArrowFunction(fn) || fn.modifiers?.length || !ts.isBlock(fn.body) || fn.parameters.length !== 1) return;
    const key = fn.parameters[0];
    if (key.type || key.initializer || key.dotDotDotToken || !ts.isIdentifier(key.name)) return;
    return {key, statements:fn.body.statements, call};
  }
  function indexed(id, key) {
    const access = id.parent;
    return ts.isElementAccessExpression(access) && access.expression === id && decl(access.argumentExpression) === key;
  }
  const sources = new Map();
  function insert(pos, text, note) {
    edits.push([pos, text]);
    fixes.push(note);
  }
  for (const list of lists) {
    const passes = (refs.get(list) ?? []).map(pass);
    if (!passes.length) continue;
    if (passes.some(p => !p)) {
      // A filtered subset of a literal key list still contains only those keys.
      // Keep this separate from the much stricter complete-write proof below.
      const uses=refs.get(list) ?? [];
      const readOnly = id => {
        const access=id.parent;
        if (ts.isPropertyAccessExpression(access)&&access.expression===id&&
            ['map','filter','forEach'].includes(access.name.text)&&ts.isCallExpression(access.parent)) return true;
        if (!ts.isConditionalExpression(access) || access.condition===id) return false;
        const alt=access.whenTrue===id?access.whenFalse:access.whenTrue;
        return ts.isCallExpression(alt)&&ts.isPropertyAccessExpression(alt.expression)&&
          alt.expression.name.text==='filter'&&decl(alt.expression.expression)===list;
      };
      if (uses.every(readOnly) && passes.some(p=>p&&refs.get(p.key)?.some(n=>
          ts.isElementAccessExpression(n.parent)&&n.parent.argumentExpression===n))) {
        insert(list.initializer.end, ' as const', list.name.text + ' as const');
      }
      continue;
    }
    if (!passes.some(p => refs.get(p.key)?.some(n => ts.isElementAccessExpression(n.parent) &&
        n.parent.argumentExpression === n))) continue;
    const union = '(typeof ' + list.name.getText(file) + ')[number]';
    // Narrowing a literal list only removes possible keys. Incorrect names
    // are still errors on any closed table, including writes.
    insert(list.initializer.end, ' as const', list.name.text + ' as const');
    for (const p of passes) sources.set(p.key, union);
    for (const d of empty) {
      // The empty dictionary must have exactly one complete fill and one
      // later read. No escapes, aliases, other writes or conditional fills.
      const uses = refs.get(d);
      if (uses?.length !== 2) continue;
      const [write, read] = uses;
      const fill = passes.find(p => indexed(write, p.key));
      const use = passes.find(p => indexed(read, p.key));
      if (!fill || !use || fill.call.end > use.call.pos || d.end > fill.call.pos) continue;
      const between = body.statements.slice(body.statements.indexOf(fill.call.parent) + 1,
        body.statements.indexOf(use.call.parent));
      if (between.some(s => !ts.isVariableStatement(s) ||
          !s.declarationList.declarations.every(variable => arrays.has(variable)))) continue;
      const stmt = fill.statements[0];
      if (fill.statements.length !== 1 || !ts.isExpressionStatement(stmt)) continue;
      const assign = stmt.expression;
      if (!ts.isBinaryExpression(assign) || assign.left !== write.parent ||
          assign.operatorToken.kind !== ts.SyntaxKind.EqualsToken) continue;
      const first = use.statements[0];
      if (!ts.isVariableStatement(first) || !(first.declarationList.flags & ts.NodeFlags.Const)) continue;
      const out = first.declarationList.declarations[0];
      if (out.initializer !== read.parent || !ts.isIdentifier(out.name) || out.type) continue;
      const flags = checker.getTypeAtLocation(assign.right).flags;
      const type = flags & ts.TypeFlags.NumberLike ? 'number' : flags & ts.TypeFlags.StringLike ? 'string' :
        flags & ts.TypeFlags.BooleanLike ? 'boolean' : null;
      if (!type) continue;
      insert(d.name.end, ': Partial<Record<' + union + ', ' + type + '>>', d.name.text + ': sparse ' + type);
      // TS does not propagate writes through callbacks. Only this proven
      // post-fill read is present; the dictionary itself remains partial.
      insert(read.parent.end, '!', d.name.text + ': complete forEach read');
      sources.set(out, type);
    }
  }
  function fieldType(expr) {
    if (ts.isIdentifier(expr)) return sources.get(decl(expr));
    if (ts.isPrefixUnaryExpression(expr) && expr.operator === ts.SyntaxKind.MinusToken &&
        fieldType(expr.operand) === 'number') return 'number';
    if (ts.isNumericLiteral(expr)) return 'number';
    if (ts.isStringLiteral(expr)) return 'string';
  }
  if (!edits.length) return unchanged;
  for (const arr of arrays) {
    const shapes = new Set();
    for (const ref of refs.get(arr) ?? []) {
      const prop = ref.parent, call = prop.parent;
      if (!ts.isPropertyAccessExpression(prop) || prop.name.text !== 'push' || !ts.isCallExpression(call) ||
          call.expression !== prop || call.arguments.length !== 1 || !ts.isObjectLiteralExpression(call.arguments[0])) continue;
      const props = call.arguments[0].properties;
      const fields = props.map(p => {
        if (!ts.isPropertyAssignment(p) || !ts.isIdentifier(p.name)) return;
        const type = fieldType(p.initializer);
        return type && p.name.getText(file) + ': ' + type;
      });
      shapes.add(fields.length && fields.every(Boolean) ? fields.join(', ') : undefined);
    }
    if (shapes.size === 1 && !shapes.has(undefined)) {
      insert(arr.name.end, ': Array<{' + [...shapes][0] + '}>', arr.name.text + ': collected objects');
    }
  }
  for (const [at, text] of edits.sort((a,b) => b[0]-a[0])) code = code.slice(0,at) + text + code.slice(at);
  return {code, fixes};
}
module.exports = {inferCollections};

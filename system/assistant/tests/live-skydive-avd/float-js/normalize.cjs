'use strict';

// Work on the lowered TSX. Only edit the affected spans: reprinting the whole
// tree can change JSX whitespace. The caller still runs the full native checks.
function normalize(code, ts, filename = 'Float.tsx') {
  const file = ts.createSourceFile(filename, code, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  const fixes = [], edits = [];
  if (file.parseDiagnostics.length) return {code, fixes};
  const hook = file.statements.find(s => ts.isFunctionDeclaration(s) && s.name?.text === 'usePage');
  const helpers = [], calls = [], texts = [], states = [];
  const maps = [], arrays = new Map(), indexes = [];
  const stringList = n => ts.isArrayLiteralExpression(n) && n.elements.length && n.elements.every(ts.isStringLiteral);
  function visit(node) {
    if (ts.isCallExpression(node) && ts.isIdentifier(node.expression)) calls.push(node);
    if (ts.isElementAccessExpression(node)) indexes.push(node);
    if (ts.isCallExpression(node) && ts.isPropertyAccessExpression(node.expression) &&
        node.expression.name.text === 'map') maps.push(node);
    if ((ts.isJsxOpeningElement(node) || ts.isJsxSelfClosingElement(node)) &&
        node.tagName.text === 'Text' && node.attributes.properties.some(a => a.name?.text === 'includeFontPadding')) {
      texts.push(node);
    }
    ts.forEachChild(node, visit);
  }
  function untyped(p) {
    return !p.type && !p.initializer && !p.questionToken && !p.dotDotDotToken && ts.isIdentifier(p.name);
  }
  function helper(name, fn) {
    if (fn.body && !fn.typeParameters && fn.parameters.some(untyped)) helpers.push({name, fn});
  }
  for (const s of hook?.body?.statements ?? []) {
    if (ts.isFunctionDeclaration(s) && s.name) helper(s.name, s);
    if (!ts.isVariableStatement(s) || !(s.declarationList.flags & ts.NodeFlags.Const)) continue;
    for (const {name, initializer: init, type} of s.declarationList.declarations) {
      if (type || !init) continue;
      if (ts.isIdentifier(name) && stringList(init)) arrays.set(name, init);
      if (ts.isIdentifier(name) && (ts.isArrowFunction(init) || ts.isFunctionExpression(init))) helper(name, init);
      if (ts.isArrayBindingPattern(name) && ts.isCallExpression(init) &&
          init.expression.text === 'useState' && init.arguments.length === 1 && !init.typeArguments) {
        states.push({name, init});
      }
    }
  }
  const enumState = states.some(s => ts.isStringLiteral(s.init.arguments[0])) && code.includes('.map');
  if (!helpers.length && !enumState && !code.includes('includeFontPadding')) return {code, fixes};
  visit(file);
  if (!helpers.length && !texts.length && !enumState) return {code, fixes};

  // Resolve lexical identities in memory only. No file system, library or
  // module lookup. A shadowing local must never count as a hook or RN import.
  const options = {noLib:true, noResolve:true, types:[], strict:true, jsx:ts.JsxEmit.React};
  const host = ts.createCompilerHost(options);
  host.getSourceFile = name => name === filename ? file : undefined;
  host.readFile = () => undefined;
  host.fileExists = name => name === filename;
  const checker = ts.createProgram([filename], options, host).getTypeChecker();
  const symbol = n => checker.getSymbolAtLocation(n);
  function imported(id, from) {
    const decl = symbol(id)?.declarations;
    return decl?.length === 1 && ts.isImportSpecifier(decl[0]) &&
      !decl[0].propertyName && decl[0].parent.parent.parent.moduleSpecifier.text === from;
  }
  for (const tag of texts) {
    if (!imported(tag.tagName, 'react-native')) continue;
    const attrs = tag.attributes.properties;
    if (attrs.some(ts.isJsxSpreadAttribute)) continue;
    const pads = attrs.filter(a => a.name.text === 'includeFontPadding');
    const styles = attrs.filter(a => a.name.text === 'style');
    if (pads.length !== 1 || styles.length > 1) continue;
    const pad = pads[0];
    // Only literal booleans. Do not move code across other props, strip
    // comments/directives, overwrite a style or guess at spread precedence.
    const match = /^includeFontPadding(?:\s*=\s*\{\s*(true|false)\s*\})?$/.exec(pad.getText(file));
    if (!match) continue;
    const entry = 'includeFontPadding: ' + (match[1] ?? 'true');
    if (styles.length) {
      const obj = styles[0].initializer?.expression;
      if (!obj || !ts.isObjectLiteralExpression(obj) || obj.properties.some(p =>
          !p.name || ts.isComputedPropertyName(p.name) || p.name.text === 'includeFontPadding')) continue;
      const start = obj.getStart(file) + 1;
      edits.push([start, start, entry + (obj.properties.length ? ', ' : '')]);
    }
    edits.push([pad.getStart(file), pad.end, styles.length ? '' : 'style={{' + entry + '}}']);
    fixes.push('Text.includeFontPadding -> style');
  }

  const values = new Map(), setters = new Map();
  function primitive(expr) {
    if (!expr) return;
    if (ts.isIdentifier(expr) && values.has(symbol(expr))) return values.get(symbol(expr));
    const flags = checker.getTypeAtLocation(expr).flags;
    if (flags & ts.TypeFlags.NumberLike && !(flags & ts.TypeFlags.EnumLike)) return 'number';
    if (flags & ts.TypeFlags.StringLike) return 'string';
    if (flags & ts.TypeFlags.BooleanLike) return 'boolean';
  }
  for (const {name, init} of states) {
    if (!imported(init.expression, 'react')) continue;
    const initial = init.arguments[0];
    let type = primitive(initial);
    // Nonempty homogeneous literal state supplies the setter's array type.
    // Do not guess for holes, spreads, empty arrays or mixed element types.
    if (!type && ts.isArrayLiteralExpression(initial) && initial.elements.length) {
      const kinds = new Set(initial.elements.map(e => {
        if (ts.isStringLiteral(e)) return 'string';
        if (ts.isNumericLiteral(e)) return 'number';
        if (e.kind === ts.SyntaxKind.TrueKeyword || e.kind === ts.SyntaxKind.FalseKeyword) return 'boolean';
      }));
      if (kinds.size === 1 && !kinds.has(undefined)) type = [...kinds][0] + '[]';
    }
    if (!type) continue;
    for (const [i, table] of [values, setters].entries()) {
      const el = name.elements[i];
      if (el && ts.isBindingElement(el) && !el.initializer && !el.dotDotDotToken &&
          ts.isIdentifier(el.name)) table.set(symbol(el.name), type);
    }
  }
  // Index once per prefix rather than scanning every call for every parameter.
  const direct = new Map(), forwarded = new Map();
  function record(table, key, value) {
    if (!key) return;
    if (!table.has(key)) table.set(key, []);
    table.get(key).push(value);
  }
  for (const c of calls) {
    const callee = symbol(c.expression);
    record(direct, callee, c.arguments.some(ts.isSpreadElement) ? undefined : c.arguments);
    const arg = c.arguments[0];
    if (setters.has(callee) && c.arguments.length === 1 && ts.isIdentifier(arg)) {
      record(forwarded, symbol(arg), setters.get(callee));
    }
  }
  // A literal list can supply a closed key union when its mapped element
  // both reads a boolean dictionary and is passed to that dictionary's updater.
  // Resolve shorthand exports by their declaration, never by a matching name.
  function binding(expr) {
    const decl = symbol(expr)?.valueDeclaration;
    return decl && ts.isShorthandPropertyAssignment(decl)
      ? checker.getShorthandAssignmentValueSymbol(decl)?.valueDeclaration : decl;
  }
  const candidates = new Map(), sources = new Map(), typed = new Set();
  for (const map of states.length && (arrays.size || enumState) ? maps : []) {
    const source = map.expression.expression, callback = map.arguments[0];
    const list = binding(source), array = stringList(source) ? source : arrays.get(list?.name);
    if (!array || !callback || !ts.isArrowFunction(callback) || !callback.parameters.length) continue;
    const key = callback.parameters[0];
    if (!untyped(key)) continue;
    const reads = new Set(), invoked = new Set();
    function inspect(n) {
      if (ts.isElementAccessExpression(n) && binding(n.argumentExpression) === key) reads.add(binding(n.expression));
      if (ts.isCallExpression(n) && n.arguments.length === 1 && binding(n.arguments[0]) === key) invoked.add(binding(n.expression));
      ts.forEachChild(n, inspect);
    }
    inspect(callback.body);
    for (const {name, init} of states) {
      const [state, setter] = name.elements, obj = init.arguments[0];
      if (!state?.name || !setter?.name || !imported(init.expression, 'react')) continue;
      const keys = new Set(array.elements.map(e => e.text));
      // Conversely, a selected key can index a complete lookup table.
      // Require a real setter call and an exact match of option and table keys.
      if (ts.isStringLiteral(obj) && keys.has(obj.text) && invoked.has(setter)) {
        for (const access of indexes) {
          if (binding(access.argumentExpression) !== state) continue;
          const table = binding(access.expression);
          if (!table?.initializer || !ts.isVariableDeclaration(table) || table.type ||
              !(table.parent.flags & ts.NodeFlags.Const) || table.parent.parent.parent !== hook.body ||
              !ts.isObjectLiteralExpression(table.initializer)) continue;
          const props = table.initializer.properties;
          if (props.length !== keys.size || props.some(p => !ts.isPropertyAssignment(p) ||
              !keys.has(p.name.text) || !ts.isNumericLiteral(p.initializer))) continue;
          if (!typed.has(init)) {
            edits.push([init.expression.end, init.expression.end, '<keyof typeof ' + table.name.getText(file) + '>']);
            fixes.push(state.name.text + ': keyof typeof ' + table.name.getText(file));
            typed.add(init);
          }
          if (!typed.has(array)) {
            if (source === array) edits.push([array.getStart(file), array.getStart(file), '(']);
            edits.push([array.end, array.end, source === array ? ' as const)' : ' as const']);
            typed.add(array);
          }
          break;
        }
      }
      if (!list || !reads.has(state) || !ts.isObjectLiteralExpression(obj) || !obj.properties.length) continue;
      if (obj.properties.some(p => !ts.isPropertyAssignment(p) || !keys.has(p.name.text) ||
          ![ts.SyntaxKind.TrueKeyword, ts.SyntaxKind.FalseKeyword].includes(p.initializer.kind))) continue;
      for (const {name: id, fn} of helpers) {
        if (!invoked.has(id.parent) || fn.parameters.length !== 1 || !untyped(fn.parameters[0]) ||
            direct.has(symbol(id)) || forwarded.has(symbol(fn.parameters[0].name))) continue;
        if (!calls.some(c => c.pos >= fn.body.pos && c.end <= fn.body.end && binding(c.expression) === setter)) continue;
        record(candidates, fn, {list, init});
        record(sources, init, list);
      }
    }
  }
  for (const [fn, links] of candidates) {
    const {list, init} = links[0];
    if (links.some(l => l.list !== list || l.init !== init) || sources.get(init).some(l => l !== list)) continue;
    const type = '(typeof ' + list.name.getText(file) + ')[number]';
    if (!typed.has(list.initializer)) edits.push([list.initializer.end, list.initializer.end, ' as const']);
    if (!typed.has(init)) edits.push([init.expression.end, init.expression.end, '<Partial<Record<' + type + ', boolean>>>']);
    typed.add(list.initializer);
    typed.add(init);
    record(forwarded, symbol(fn.parameters[0].name), type);
  }
  for (const {name, fn} of helpers) {
    const callers = direct.get(symbol(name)) ?? [];
    fn.parameters.forEach((p, i) => {
      if (!untyped(p)) return;
      // All local callers must agree. For callbacks exported to JSX the
      // setter supplies evidence even before the first interactive block.
      const evidence = new Set(forwarded.get(symbol(p.name)));
      for (const args of callers) evidence.add(primitive(args?.[i]));
      if (evidence.size !== 1 || evidence.has(undefined)) return;
      const [type] = evidence;
      const bare = ts.isArrowFunction(fn) && !fn.getChildren(file).some(n => n.kind === ts.SyntaxKind.OpenParenToken);
      if (bare) edits.push([p.name.getStart(file), p.name.getStart(file), '(']);
      edits.push([p.name.end, p.name.end, ': ' + type + (bare ? ')' : '')]);
      fixes.push(name.text + '.' + p.name.text + ': ' + type);
    });
  }
  for (const [start, end, text] of edits.sort((a, b) => b[0] - a[0])) {
    code = code.slice(0, start) + text + code.slice(end);
  }
  return {code, fixes};
}
module.exports = {normalize};

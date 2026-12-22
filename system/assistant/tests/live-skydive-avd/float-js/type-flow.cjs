'use strict';

// Only the compiler's fixed standard library is trusted. No candidate path,
// module, triple-slash reference or package can reach the filesystem.
const libraries = new WeakMap();
function checkerFor(file, ts) {
  const options = {strict:true, noLib:true, noResolve:true, types:[], jsx:ts.JsxEmit.React};
  if (!libraries.has(ts)) {
    const path = require('node:path');
    const lib = path.join(path.dirname(ts.getDefaultLibFilePath(options)), 'lib.es5.d.ts');
    libraries.set(ts, ts.createSourceFile('lib.es5.d.ts', ts.sys.readFile(lib), ts.ScriptTarget.Latest, true));
  }
  const files = new Map([file, libraries.get(ts)].map(f => [f.fileName, f]));
  const host = {
    getCurrentDirectory:() => '/', getDefaultLibFileName:() => 'lib.es5.d.ts',
    useCaseSensitiveFileNames:() => true, getCanonicalFileName:n => n, getNewLine:() => '\n',
    getSourceFile:n => files.get(n), fileExists:n => files.has(n), readFile:n => files.get(n)?.text,
    resolveModuleNames:names => names.map(() => undefined), writeFile:() => {},
  };
  return ts.createProgram([...files.keys()], options, host).getTypeChecker();
}

function inferFlow(code, ts) {
  const fixes = [];
  // Re-check after each round: typing a callee can resolve destructured
  // return fields that are arguments to another helper. Bound preview cost.
  for (let round = 0; round < 4; round++) {
    const file = ts.createSourceFile('Flow.tsx', code, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
    const body = file.statements.find(s => ts.isFunctionDeclaration(s) && s.name?.text === 'usePage')?.body;
    if (!body || file.parseDiagnostics.length) break;
    const helpers = [], tables = [], edits = [];
    const plain = p => ts.isIdentifier(p.name) && !p.type && !p.initializer && !p.dotDotDotToken && !p.questionToken;
    function helper(d, fn) {
      if (fn.body && !fn.typeParameters && fn.parameters.some(plain)) helpers.push([d, fn]);
    }
    function collect(n) {
      if (ts.isFunctionDeclaration(n) && n.name && n.parent === body) helper(n, n);
      if (ts.isVariableDeclaration(n) && !n.type && ts.isIdentifier(n.name) &&
          n.initializer && (n.parent.flags & ts.NodeFlags.Const)) {
        const init = n.initializer;
        if (n.parent.parent.parent === body && (ts.isArrowFunction(init) || ts.isFunctionExpression(init))) helper(n, init);
        if (ts.isObjectLiteralExpression(init) && init.properties.length && init.properties.every(p =>
            ts.isPropertyAssignment(p) && (ts.isNumericLiteral(p.name) || ts.isStringLiteral(p.name)) &&
            String(Number(p.name.text)) === p.name.text && Number.isSafeInteger(Number(p.name.text)) &&
            ts.isStringLiteral(p.initializer))) tables.push(n);
      }
      ts.forEachChild(n, collect);
    }
    collect(body);
    if (!helpers.length && !tables.length) break;
    const checker = checkerFor(file, ts);
    const refs = new Map();
    function visit(n) {
      if (ts.isIdentifier(n)) {
        const sym = ts.isShorthandPropertyAssignment(n.parent)
          ? checker.getShorthandAssignmentValueSymbol(n.parent) : checker.getSymbolAtLocation(n);
        const d = sym?.valueDeclaration;
        if (d && n !== d.name) {
          if (!refs.has(d)) refs.set(d, []);
          refs.get(d).push(n);
        }
      }
      ts.forEachChild(n, visit);
    }
    visit(body);
    function primitive(arg) {
      if (!arg) return;
      const flags = checker.getBaseTypeOfLiteralType(checker.getTypeAtLocation(arg)).flags;
      if (flags & ts.TypeFlags.Number) return 'number';
      if (flags & ts.TypeFlags.String) return 'string';
      if (flags & ts.TypeFlags.Boolean) return 'boolean';
    }
    for (const [d, fn] of helpers) {
      const uses = refs.get(d);
      if (!uses?.length || uses.some(n => !ts.isCallExpression(n.parent) || n.parent.expression !== n ||
          n.parent.arguments.some(ts.isSpreadElement))) continue;
      fn.parameters.forEach((p, i) => {
        if (!plain(p)) return;
        const types = new Set(uses.map(n => primitive(n.parent.arguments[i])));
        if (types.size !== 1 || types.has(undefined)) return;
        const [type] = types;
        const bare = ts.isArrowFunction(fn) && !fn.getChildren(file).some(n => n.kind === ts.SyntaxKind.OpenParenToken);
        if (bare) edits.push([p.name.getStart(file), '(']);
        edits.push([p.name.end, ': ' + type + (bare ? ')' : '')]);
        fixes.push(d.name.text + '.' + p.name.text + ': ' + type);
      });
    }
    for (const d of tables) {
      // Every use must read a broad numeric index with an explicit fallback.
      // No writes, aliases, escapes or unguarded missing keys.
      const uses = refs.get(d);
      if (!uses?.length || !uses.every(n => {
        const access = n.parent, fallback = access.parent;
        return ts.isElementAccessExpression(access) && access.expression === n &&
          checker.getTypeAtLocation(access.argumentExpression).flags === ts.TypeFlags.Number &&
          ts.isBinaryExpression(fallback) && fallback.left === access &&
          [ts.SyntaxKind.BarBarToken, ts.SyntaxKind.QuestionQuestionToken].includes(fallback.operatorToken.kind);
      })) continue;
      const type = '{readonly [key: number]: string | undefined}';
      edits.push([d.name.end, ': ' + type]);
      fixes.push(d.name.text + ': ' + type);
    }
    if (!edits.length) break;
    for (const [at, text] of edits.sort((a, b) => b[0] - a[0])) code = code.slice(0, at) + text + code.slice(at);
  }
  return {code, fixes};
}
module.exports = {inferFlow};

// Compare compiler outputs after the ordinary checker has accepted prepared.
// No generated module is evaluated or loaded. This is not a type checker.
import {createRequire} from 'node:module';
import {pathToFileURL} from 'node:url';

const ts = createRequire(new URL('../../../agent-app/package.json', import.meta.url))('typescript');
const compilerOptions = {
  target: ts.ScriptTarget.ES2022,
  module: ts.ModuleKind.ESNext,
  jsx: ts.JsxEmit.ReactJSX,
  sourceMap: false,
  inlineSourceMap: false,
  inlineSources: false,
  newLine: ts.NewLineKind.LineFeed,
};

function emit(source) {
  if (typeof source !== 'string' || !source.trim()) return null;
  const {outputText, diagnostics} = ts.transpileModule(source, {
    fileName: 'surface.tsx', reportDiagnostics: true, compilerOptions,
  });
  if (!outputText?.trim() || diagnostics?.some(d => d.category === ts.DiagnosticCategory.Error)) return null;
  // The compiler can emit just a strict directive or an empty export for type-only input.
  const file = ts.createSourceFile('surface.js', outputText, compilerOptions.target, false, ts.ScriptKind.JS);
  const hasCode = file.statements.some(node => !ts.isEmptyStatement(node) &&
    !(ts.isExpressionStatement(node) && ts.isStringLiteral(node.expression) && node.expression.text === 'use strict') &&
    !(ts.isExportDeclaration(node) && !node.moduleSpecifier &&
      node.exportClause && ts.isNamedExports(node.exportClause) && !node.exportClause.elements.length));
  return hasCode ? Buffer.from(outputText, 'utf8') : null;
}

export function sameRuntime(original, prepared) {
  try {
    const first = emit(original);
    const second = emit(prepared);
    return first !== null && second !== null && first.equals(second);
  } catch {
    return false;
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  let same = false;
  try {
    process.stdin.setEncoding('utf8');
    let input = '';
    for await (const chunk of process.stdin) input += chunk;
    const {original, prepared} = JSON.parse(input);
    same = sameRuntime(original, prepared);
  } catch {
    // Fail closed without disclosing input, compiler diagnostics or JavaScript.
  }
  process.stdout.write(same ? 'same' : 'different');
}

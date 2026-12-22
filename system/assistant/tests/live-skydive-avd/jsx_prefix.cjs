// SPDX-License-Identifier: Apache-2.0
// Build a disposable TSX checkpoint by appending closers only. Never evaluate
// generated source. The caller still checks the complete program before use.
'use strict';
const ts = require('../../../agent-app/node_modules/typescript');
const fs = require('node:fs');

function parse(source) {
  return ts.createSourceFile('Desktop.tsx', source, ts.ScriptTarget.Latest, false, ts.ScriptKind.TSX);
}

function closePrefix(source) {
  if (typeof source !== 'string' || source.includes('\0')) return null;
  const text = source.trimEnd();
  if (!text.endsWith('>')) return null;
  try {
    const file = parse(text);
    const fn = file.statements.at(-1);
    if (!fn || !ts.isFunctionDeclaration(fn) || fn.name?.text !== 'Desktop' || !fn.body ||
        !fn.modifiers?.some(t => t.kind === ts.SyntaxKind.ExportKeyword) ||
        !fn.modifiers.some(t => t.kind === ts.SyntaxKind.DefaultKeyword)) return null;
    const last = fn.body.statements.at(-1);
    if (!last || !ts.isReturnStatement(last) || !last.expression) return null;

    // Missing closers are zero-width recovery nodes exactly at end-of-input.
    // Walk only the open right edge of the return tree. A cut inside a JSX
    // expression, callback, text node, opening tag or attribute is ambiguous.
    let node = last.expression;
    let parens = 0;
    while (ts.isParenthesizedExpression(node)) {
      parens++;
      node = node.expression;
    }
    const suffix = [];
    for (;;) {
      if (!node || node.end !== text.length) return null;
      if (ts.isJsxSelfClosingElement(node)) {
        if (!text.endsWith('/>')) return null;
        break;
      }
      const fragment = ts.isJsxFragment(node);
      if (!fragment && !ts.isJsxElement(node)) return null;
      const close = fragment ? node.closingFragment : node.closingElement;
      if (close.pos !== close.end) break;
      if (close.end !== text.length) return null;
      const name = fragment ? '' : node.openingElement.tagName.getText(file);
      suffix.push('</' + name + '>');
      node = node.children.at(-1);
    }
    const result = source + suffix.reverse().join('') + ')'.repeat(parens) + ';\n}\n';
    return parse(result).parseDiagnostics.length === 0 ? result : null;
  } catch {
    return null;
  }
}

module.exports = {closePrefix};
if (require.main === module) {
  try {
    const source = new TextDecoder('utf-8', {fatal:true, ignoreBOM:true}).decode(fs.readFileSync(0));
    const result = closePrefix(source);
    if (result !== null) process.stdout.write(result);
  } catch {
    // A malformed or interrupted request has no publishable checkpoint.
  }
}

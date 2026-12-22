// SPDX-License-Identifier: Apache-2.0
'use strict';

// The renderer runs only the signed, instrumented baseline. Candidate code is
// parsed as data; a patch is valid only against this exact original source.
const ts = require('../../../agent-app/node_modules/typescript');
const readline = require('node:readline');

function replace(source, changes) {
  let result = '', cursor = 0;
  for (const [start, end, replacement] of changes.sort((a,b) => a[0] - b[0])) {
    if (cursor > start) throw new Error('overlapping spans');
    result += source.slice(cursor, start) + replacement;
    cursor = end;
  }
  return result + source.slice(cursor);
}

function textLiteral(only) {
  if (!only || !ts.isJsxText(only)) return null;
  // A single JSX line, optionally on a line of its own. Never interpolate
  // source into JavaScript, or reinterpret entities as unescaped text.
  const lines = only.getFullText().split(/\r?\n/);
  const pieces = lines.map((s,i) => {
    if (i > 0) s = s.replace(/^ +/, '');
    if (i < lines.length - 1) s = s.replace(/ +$/, '');
    return s;
  }).filter(Boolean);
  const text = pieces[0];
  return pieces.length === 1 && text.trim() && text.length <= 160 &&
    !/[&<>{}\u0000-\u001f\u007f\u2028-\u202e\u2066-\u2069]/.test(text) ? text : null;
}

function metricValues(tag) {
  const fields = {};
  for (const attr of tag.attributes.properties) {
    if (!ts.isJsxAttribute(attr)) return null;
    const name = attr.name.getText();
    if (name === 'style') return null; // May override both properties.
    if (name !== 'color' && name !== 'size') continue;
    if (fields[name] || !attr.initializer || !/^\s*$/.test(attr.getFullText().slice(0,attr.getLeadingTriviaWidth()))) return null;
    const raw = attr.initializer.getText();
    if (name === 'size') {
      const m = /^\{\s*(\d{1,3})\s*\}$/.exec(raw);
      if (!m || Number(m[1]) < 8 || Number(m[1]) > 160) return null;
      fields.size = {attr, value: Number(m[1])};
    } else {
      const m = /^["'](#[\da-f]{6})["']$/i.exec(raw) || /^\{\s*["'](#[\da-f]{6})["']\s*\}$/i.exec(raw);
      if (!m) return null;
      fields.color = {attr, value: m[1]};
    }
  }
  return fields;
}

function analyse(source, instrument) {
  if (typeof source !== 'string' || source.length > 524288 || /\0|__preview|__liveVisual/.test(source)) return null;
  const file = ts.createSourceFile('GeneratedDesktop.tsx', source, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  if (file.parseDiagnostics.length) return null;
  const fn = file.statements.find(n => ts.isFunctionDeclaration(n) && n.name?.text === 'Desktop');
  const param = fn?.parameters[0];
  if (!fn?.body || fn.parameters.length !== 1 || !ts.isIdentifier(param.name) || param.type?.getText() !== 'DesktopProps') return null;
  const returns = fn.body.statements.filter(ts.isReturnStatement);
  if (returns.length !== 1 || !returns[0].expression) return null;
  const bindings = new Map();
  for (const imp of file.statements.filter(ts.isImportDeclaration)) {
    const named = imp.importClause?.namedBindings;
    if (!named || !ts.isNamedImports(named) || imp.importClause.isTypeOnly) continue;
    const from = imp.moduleSpecifier.text;
    for (const entry of named.elements) {
      const kind = (entry.propertyName ?? entry.name).text;
      if (!entry.isTypeOnly && ((from === '../livekit' && ['Canvas','Surface','Metric','Label'].includes(kind)) ||
          (from === 'react-native' && ['View','ScrollView','Pressable','Text'].includes(kind)))) {
        bindings.set(entry.name.text, kind);
      }
    }
  }

  // The fast path resolves imports by local name. A lexical binding (including
  // parameters and destructuring) can change its meaning. Fall back for the
  // entire function, even if the shadow is in a nested scope.
  function shadowsImport(node) {
    if (node.name && ts.isIdentifier(node.name) && bindings.has(node.name.text) &&
        (ts.isVariableDeclaration(node) || ts.isBindingElement(node) || ts.isParameter(node) ||
         ts.isFunctionDeclaration(node) || ts.isFunctionExpression(node) || ts.isClassDeclaration(node) ||
         ts.isClassExpression(node) || ts.isEnumDeclaration(node) || ts.isModuleDeclaration(node))) return true;
    return ts.forEachChild(node, shadowsImport);
  }
  if (shadowsImport(fn)) return null;

  const edits = [], masks = [], nodes = [];
  // Compare the entire byte-preserving skeleton after removing only eligible
  // literal slots. Keep node boundaries, identity, handlers and expressions.
  function walk(el) {
    // A newline containing only indentation between JSX children is not
    // rendered. Preserve meaningful spaces and all JavaScript source bytes.
    if (ts.isJsxText(el) && /^[ \t\r\n]*\n[ \t\r\n]*$/.test(el.getFullText())) {
      masks.push([el.pos, el.end, '\n']);
      return;
    }
    if (ts.isJsxFragment(el)) return el.children.forEach(walk);
    if (!ts.isJsxElement(el) && !ts.isJsxSelfClosingElement(el)) return;
    const tag = ts.isJsxElement(el) ? el.openingElement : el;
    const kind = bindings.get(tag.tagName.getText());
    if (!kind) return; // Includes Focus/Modal and opaque custom components.
    const slot = nodes.length;
    const lookup = '__liveVisual?.[' + slot + ']?.';
    if (kind === 'Metric') {
      const fields = metricValues(tag);
      if (!fields) return;
      const values = {};
      for (const name of ['color','size']) {
        const field = fields[name];
        if (field) {
          const {attr, value} = field;
          values[name] = value;
          masks.push([attr.pos, attr.end, '']);
          if (instrument) edits.push([attr.initializer.getStart(), attr.end,
            '{' + lookup + name + ' ?? ' + JSON.stringify(value) + '}']);
        } else if (instrument) {
          edits.push([tag.tagName.end, tag.tagName.end, ' ' + name + '={' + lookup + name + '}']);
        }
      }
      nodes.push({kind, values});
    } else if (kind === 'Label' || kind === 'Text') {
      if (!ts.isJsxElement(el) || el.children.length !== 1) return;
      const child = el.children[0];
      const text = textLiteral(child);
      if (text == null) return;
      nodes.push({kind, values: {text}});
      masks.push([child.pos, child.end, '\0']);
      if (instrument) edits.push([child.pos, child.end, '{' + lookup + 'text ?? ' + JSON.stringify(text) + '}']);
    } else if (ts.isJsxElement(el)) {
      // Deliberately never enter maps, callbacks, conditionals, or prop expressions.
      el.children.forEach(walk);
    }
  }
  let root = returns[0].expression;
  while (ts.isParenthesizedExpression(root)) root = root.expression;
  walk(root);
  if (!nodes.length) return null;
  if (instrument) {
    const start = returns[0].getStart();
    const access = 'const __liveVisual = (' + param.name.text +
      ' as DesktopProps & {__preview?: Record<string,{color?:string;text?:string;size?:number}>}).__preview;\n  ';
    edits.push([start, start, access]);
  }
  return {nodes, skeleton: replace(source, masks), source: instrument ? replace(source, edits) : undefined};
}

function project(base, candidate) {
  if (!base) return null;
  const next = analyse(candidate, false);
  if (!next || next.nodes.length !== base.nodes.length || next.skeleton !== base.skeleton) return null;
  const patch = {};
  for (let i = 0; i < base.nodes.length; i++) {
    const before = base.nodes[i], after = next.nodes[i];
    if (before.kind !== after.kind) return null;
    for (const name of Object.keys(before.values)) if (!Object.hasOwn(after.values, name)) return null;
    for (const [name, value] of Object.entries(after.values)) {
      if (before.values[name] !== value) (patch[i] ??= {})[name] = value;
    }
  }
  return Object.keys(patch).length ? patch : null;
}

function worker() {
  let baseline = null, original = null;
  return function handle(request) {
    if (Object.hasOwn(request, 'base')) {
      baseline = null;
      original = typeof request.base === 'string' && request.base.length <= 524288 ? request.base : null;
      baseline = analyse(original, true);
      return {source: baseline?.source ?? request.base, count: baseline?.nodes.length ?? 0};
    }
    // A byte-identical revert explicitly clears a prior tentative patch.
    // Unsupported proposals must defer instead of erasing that patch.
    if (original !== null && request.candidate === original) return {patch: null, reset: true};
    return {patch: project(baseline, request.candidate)};
  };
}

module.exports = {worker};
if (require.main === module) {
  const handle = worker();
  readline.createInterface({input: process.stdin, crlfDelay: Infinity}).on('line', line => {
    try { process.stdout.write(JSON.stringify(handle(JSON.parse(line))) + '\n'); }
    catch { process.stdout.write('{"patch":null}\n'); }
  });
}

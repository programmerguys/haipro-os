#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
'use strict';
/**
 * The evolve kit (Live-OS spec §4.2): what the phone needs to change its own UI without a computer.
 *
 *   node scripts/build-evolve-kit.cjs --base BUILD_DIR --build-id BASE_BUILD_ID --out KIT_DIR [--zip FILE]
 *                                     [--host-abi 1] [--generated-at-ms N]
 *   node scripts/build-evolve-kit.cjs link --kit KIT_DIR MODULE.module.js [MODULE.module.js ...]
 *
 * Input: a split build (`build-split-hbc.cjs --out BUILD_DIR`: app.js, app.modules.json, vendor.modules.json,
 * vendor.hbc, app.hbc) and the build id it was signed with. Output:
 *
 *   KIT_DIR/kit.json            {schema:"haipro.evolve-kit/1", base:{buildId, hostAbi, vendor:{sha256,size}, app:{sha256,size}}, modules, generatedAtMs}
 *   KIT_DIR/linktable.json      {schema:"haipro.linktable/1", ids:{"<path key>": <module id>, ...}, collisions:[...]}
 *   KIT_DIR/modules/<escaped path key>.module.js     one per first-party module
 *   --zip FILE                  the same files, deterministic (fixed times, sorted), for `hotpatch/kit/install`
 *
 * A module file is the module's production code exactly as the serializer emitted it in app.js, with every
 * dependency written by path instead of by index: `r(d[3])` → `r("node_modules/react/index.js")`, a bare `d[2]`
 * (async import) → `d["src/x.tsx"]`. Two header lines keep the round trip exact: `// @factory` when Metro's
 * minifier renamed a factory parameter (`_r`, `_e`, `_d`), and `// @deps` with the base's dependency order (a
 * minified body may no longer reference every dependency). The phone's MicroLinker (broker) undoes this; `link`
 * here is the same algorithm in JavaScript, and every module is linked back and compared byte for byte with its
 * app.js line before the kit is written. Escaped path key: every UTF-8 byte outside [A-Za-z0-9._-] as %XX.
 *
 * The scanner knows strings, template literals, comments and regular expression literals, so `r("...")` in any
 * of those is text, never a link. Kept in step with MicroLinker.java by the golden vectors in
 * flavors/haipro/tests/fixtures/liveos-hotpatch/.
 */
const {Buffer} = require('node:buffer');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const zlib = require('zlib');
const {fnv1a32, SEGMENT_MASK, LAYER_BASE} = require('./split-bundle.cjs');

const KIT_SCHEMA = 'haipro.evolve-kit/1';
const LINKTABLE_SCHEMA = 'haipro.linktable/1';
const DEFAULT_FACTORY = 'function(g,r,i,a,m,e,d)';
const MODULE_SUFFIX = '.module.js';
const MAX_SALT = 64;

class KitError extends Error {
  constructor(code, detail) {
    super(detail ? `${code}: ${detail}` : code);
    this.code = code;
  }
}

// ------------------------------------------------------------------------------------------------ characters

const isDigit = (c) => c >= '0' && c <= '9';
function isSpace(c) {
  return c === ' ' || c === '\t' || c === '\u000b' || c === '\f' || c === '\u00a0' || c === '\ufeff' || c === '\u2028' || c === '\u2029' ||
    (c > '\u007f' && /\p{Zs}/u.test(c));
}
function isIdentStart(c) {
  return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c === '_' || c === '$' || c === '\\' ||
    (c > '\u007f' && !isSpace(c) && /[\p{L}\p{Nl}\p{Sc}\p{Pc}]/u.test(c));
}
function isIdentPart(c) {
  return isIdentStart(c) || isDigit(c) || (c > '\u007f' && !isSpace(c) && /[\p{Mn}\p{Mc}\p{Nd}]/u.test(c)) || c === '\u200c' || c === '\u200d';
}
function isIdentifier(name) {
  if (!name || !isIdentStart(name[0]) || name[0] === '\\') return false;
  for (let k = 1; k < name.length; k += 1) if (!isIdentPart(name[k]) || name[k] === '\\') return false;
  return true;
}
const normalizeNewlines = (text) => (text.includes('\r') ? text.replace(/\r\n/g, '\n').replace(/\r/g, '\n') : text);

function checkKey(key) {
  if (typeof key !== 'string' || key === '' || key.length > 1024) throw new KitError('HOTPATCH_MODULE_HEADER', 'missing path key');
  if (/[\u0000-\u001f\u007f"\\\u2028\u2029]/.test(key)) throw new KitError('HOTPATCH_MODULE_HEADER', 'path key has a control, quote or backslash character');
  // Project-relative ("../assistant/design-system/…" is a real watch-folder key); never a file path here.
  if (key.startsWith('/')) throw new KitError('HOTPATCH_MODULE_HEADER', `path key must be project-relative: ${key}`);
}

// ------------------------------------------------------------------------------------------------ scanner

const REGEX_KEYWORDS = new Set(['return', 'typeof', 'instanceof', 'in', 'of', 'new', 'delete', 'void', 'throw', 'case', 'do', 'else', 'yield', 'await']);
const K_NONE = 0, K_WORD = 1, K_NUMBER = 2, K_PUNCT = 3, K_LITERAL = 4, K_CLOSE = 5;

/**
 * One pass over a factory body (same rules as MicroLinker.Rewrite). mode 'link': `R("key")` → `R(D[i])`,
 * `D["key"]` → `D[i]`, newlines kept single-line (U+2028, or `\n` inside template text). mode 'invert':
 * `R(D[N])` → `R("key")`, `D[N]` → `D["key"]`. Only code context; a name after `.` is a property.
 */
function rewrite(body, {require: R, depMap: D, mode, linkKey, invertKey}) {
  const s = mode === 'link' ? normalizeNewlines(body) : body;
  let i = 0;
  let out = '';
  let lastKind = K_NONE, lastWord = '', lastPunct = '';
  const numericIndexes = [];
  const stack = [];
  const unbalanced = (why) => new KitError('HOTPATCH_MODULE_UNBALANCED', why);
  const peek = (n) => (i + n < s.length ? s[i + n] : '\0');
  const at = (n) => (n >= 0 && n < s.length ? s[n] : '\0');
  const skipSpaces = (n) => { while (n < s.length && isSpace(s[n])) n += 1; return n; };

  const punct = (c) => {
    if (lastKind === K_PUNCT && i > 0 && s[i - 1] === lastPunct[lastPunct.length - 1]) lastPunct += c;
    else lastPunct = c;
    out += c; i += 1; lastKind = K_PUNCT;
  };
  const regexAllowed = () => {
    switch (lastKind) {
      case K_NONE: return true;
      case K_WORD: return REGEX_KEYWORDS.has(lastWord);
      case K_NUMBER: case K_LITERAL: case K_CLOSE: return false;
      default: return !(lastPunct.endsWith('++') || lastPunct.endsWith('--'));
    }
  };
  const lineComment = () => {
    let end = i;
    while (end < s.length && s[end] !== '\n') end += 1;
    out += s.slice(i, end); i = end;
  };
  const blockComment = () => {
    const end = s.indexOf('*/', i + 2);
    if (end < 0) throw unbalanced('unterminated comment');
    const text = s.slice(i, end + 2);
    out += mode === 'link' ? text.replace(/\n/g, '\u2028') : text;
    i = end + 2;
  };
  const string = (quote) => {
    const start = i;
    i += 1;
    while (i < s.length) {
      const c = s[i];
      if (c === '\\') { i += 2; continue; }
      if (c === quote) { i += 1; const text = s.slice(start, i); out += mode === 'link' ? text.replace(/\n/g, '\u2028') : text; return; }
      if (c === '\n') throw unbalanced('unterminated string');
      i += 1;
    }
    throw unbalanced('unterminated string');
  };
  const template = () => {
    while (i < s.length) {
      const c = s[i];
      if (c === '\\') {
        out += c;
        if (i + 1 < s.length) out += mode === 'link' && s[i + 1] === '\n' ? '\u2028' : s[i + 1];
        i += 2;
        continue;
      }
      if (c === '`') { out += c; i += 1; return false; }
      if (c === '$' && peek(1) === '{') { out += '${'; i += 2; stack.push('$'); lastKind = K_PUNCT; lastPunct = '{'; return true; }
      if (c === '\n' && mode === 'link') { out += '\\n'; i += 1; continue; }
      out += c; i += 1;
    }
    throw unbalanced('unterminated template literal');
  };
  const regex = () => {
    const start = i;
    i += 1;
    let inClass = false;
    while (i < s.length) {
      const c = s[i];
      if (c === '\n') throw unbalanced('unterminated regular expression');
      if (c === '\\') { i += 2; continue; }
      if (c === '[') inClass = true;
      else if (c === ']') inClass = false;
      else if (c === '/' && !inClass) {
        i += 1;
        while (i < s.length && isIdentPart(s[i])) i += 1;
        out += s.slice(start, i);
        return;
      }
      i += 1;
    }
    throw unbalanced('unterminated regular expression');
  };
  const number = () => {
    const start = i;
    const hex = s[start] === '0' && (at(start + 1) === 'x' || at(start + 1) === 'X');
    while (i < s.length && (isIdentPart(s[i]) || s[i] === '.' || ((s[i] === '+' || s[i] === '-') && (s[i - 1] === 'e' || s[i - 1] === 'E') && !hex))) i += 1;
    out += s.slice(start, i);
    lastKind = K_NUMBER;
  };
  const literalKey = (start) => {
    const quote = s[start];
    let close = start + 1;
    while (close < s.length && s[close] !== quote) {
      if (s[close] === '\\' || s[close] === '\n') throw new KitError('HOTPATCH_DEP_KEY_INVALID', 'a dependency key must be a plain string');
      close += 1;
    }
    if (close >= s.length) throw unbalanced('unterminated string');
    const key = s.slice(start + 1, close);
    checkKey(key);
    return {key, end: close + 1};
  };
  const linkCall = (name) => {
    let p = skipSpaces(i);
    if (at(p) !== '(') return false;
    p = skipSpaces(p + 1);
    if (at(p) === '"' || at(p) === "'") {
      const {key, end} = literalKey(p);
      const close = skipSpaces(end);
      if (at(close) !== ')') return false;
      out += `${name}(${D}[${linkKey(key)}])`;
      i = close + 1;
      return true;
    }
    if (s.startsWith(D, p) && !isIdentPart(at(p + D.length))) {
      const after = skipSpaces(p + D.length);
      if (at(after) === '[') {
        const digits = skipSpaces(after + 1);
        let d = digits;
        while (isDigit(at(d))) d += 1;
        if (d > digits && at(skipSpaces(d)) === ']') numericIndexes.push(Number(s.slice(digits, d)));
      }
    }
    return false;
  };
  const linkIndex = (name) => {
    let p = skipSpaces(i);
    if (at(p) !== '[') return false;
    p = skipSpaces(p + 1);
    if (at(p) === '"' || at(p) === "'") {
      const {key, end} = literalKey(p);
      const close = skipSpaces(end);
      if (at(close) !== ']') return false;
      out += `${name}[${linkKey(key)}]`;
      i = close + 1;
      return true;
    }
    let d = p;
    while (isDigit(at(d))) d += 1;
    if (d > p && at(skipSpaces(d)) === ']') numericIndexes.push(Number(s.slice(p, d)));
    return false;
  };
  const invertCall = (name) => {
    const head = `(${D}[`;
    if (!s.startsWith(head, i)) return false;
    let d = i + head.length;
    const start = d;
    while (isDigit(at(d))) d += 1;
    if (d === start || !s.startsWith('])', d)) return false;
    out += `${name}("${invertKey(Number(s.slice(start, d)))}")`;
    i = d + 2;
    return true;
  };
  const invertIndex = (name) => {
    if (at(i) !== '[') return false;
    let d = i + 1;
    const start = d;
    while (isDigit(at(d))) d += 1;
    if (d === start || at(d) !== ']') return false;
    out += `${name}["${invertKey(Number(s.slice(start, d)))}"]`;
    i = d + 1;
    return true;
  };
  const word = () => {
    const start = i;
    while (i < s.length && isIdentPart(s[i])) i += 1;
    const name = s.slice(start, i);
    const property = lastKind === K_PUNCT && lastPunct.endsWith('.') && !lastPunct.endsWith('...');
    let done = false;
    if (!property) {
      if (name === R) done = mode === 'link' ? linkCall(name) : invertCall(name);
      if (!done && name === D) done = mode === 'link' ? linkIndex(name) : invertIndex(name);
    }
    if (!done) out += name;
    lastKind = done ? K_CLOSE : K_WORD;
    lastWord = name;
  };

  while (i < s.length) {
    const c = s[i];
    if (c === '\n') { out += mode === 'link' ? '\u2028' : '\n'; i += 1; continue; }
    if (isSpace(c)) { out += c; i += 1; continue; }
    if (c === '/' && peek(1) === '/') { lineComment(); continue; }
    if (c === '/' && peek(1) === '*') { blockComment(); continue; }
    if (c === "'" || c === '"') { string(c); lastKind = K_LITERAL; continue; }
    if (c === '`') { out += c; i += 1; if (template()) continue; lastKind = K_LITERAL; continue; }
    if (c === '/') {
      if (regexAllowed()) { regex(); lastKind = K_LITERAL; continue; }
      punct(c); continue;
    }
    if (isIdentStart(c)) { word(); continue; }
    if (isDigit(c) || (c === '.' && isDigit(peek(1)))) { number(); continue; }
    if (c === '(' || c === '[' || c === '{') { stack.push(c); out += c; i += 1; lastKind = K_PUNCT; lastPunct = c; continue; }
    if (c === ')' || c === ']' || c === '}') {
      if (!stack.length) throw unbalanced(`unexpected '${c}'`);
      const open = stack.pop();
      if (open === '$') {
        if (c !== '}') throw unbalanced(`template substitution closed by '${c}'`);
        out += c; i += 1;
        if (template()) continue;
        lastKind = K_LITERAL;
        continue;
      }
      if ((c === ')' && open !== '(') || (c === ']' && open !== '[') || (c === '}' && open !== '{')) throw unbalanced(`'${open}' closed by '${c}'`);
      out += c; i += 1;
      lastKind = c === '}' ? K_PUNCT : K_CLOSE;
      lastPunct = c;
      continue;
    }
    punct(c);
  }
  if (stack.length) throw unbalanced(`unclosed '${stack[stack.length - 1] === '$' ? '${' : stack[stack.length - 1]}'`);
  return {code: out, numericIndexes};
}

// ------------------------------------------------------------------------------------------------ modules

function parseFactory(factory) {
  const f = factory.replace(/ /g, '');
  if (!f.startsWith('function(') || !f.endsWith(')')) throw new KitError('HOTPATCH_MODULE_HEADER', '@factory must be function(g,r,i,a,m,e,d)');
  const params = f.slice('function('.length, -1).split(',');
  if (params.length !== 7) throw new KitError('HOTPATCH_MODULE_HEADER', '@factory takes exactly 7 parameters');
  if (new Set(params).size !== 7 || !params.every(isIdentifier)) throw new KitError('HOTPATCH_MODULE_HEADER', '@factory parameters must be distinct identifiers');
  return params;
}

/** Header of a module source (MicroLinker.parse). */
function parseModule(source) {
  if (typeof source !== 'string' || source === '') throw new KitError('HOTPATCH_MODULE_HEADER', 'empty module source');
  let text = normalizeNewlines(source);
  if (text.startsWith('\ufeff')) text = text.slice(1);
  let key = null, factory = DEFAULT_FACTORY, deps = null, pos = 0, first = true;
  while (pos < text.length) {
    const end = text.indexOf('\n', pos);
    const line = end < 0 ? text.slice(pos) : text.slice(pos, end);
    if (first) {
      if (!line.startsWith('// @module ')) throw new KitError('HOTPATCH_MODULE_HEADER', "the first line must be '// @module <path key>'");
      key = line.slice('// @module '.length).replace(/[ \t]+$/, '');
      first = false;
    } else if (line.startsWith('// @factory ')) {
      factory = line.slice('// @factory '.length).replace(/[ \t]+$/, '');
    } else if (line.startsWith('// @deps ')) {
      try { deps = JSON.parse(line.slice('// @deps '.length)); } catch { throw new KitError('HOTPATCH_MODULE_HEADER', '@deps is not a JSON array of path keys'); }
      if (!Array.isArray(deps) || !deps.every((d) => typeof d === 'string')) throw new KitError('HOTPATCH_MODULE_HEADER', '@deps is not a JSON array of path keys');
      deps.forEach(checkKey);
    } else {
      break;
    }
    pos = end < 0 ? text.length : end + 1;
  }
  checkKey(key);
  const params = parseFactory(factory);
  let body = text.slice(pos);
  if (body.endsWith('\n')) body = body.slice(0, -1);
  return {key, params, factory: `function(${params.join(',')})`, deps, body};
}

const isVendorKey = (key) => key.startsWith('node_modules/') || key.startsWith('\0');

/** Mac rule (split-bundle.cjs createStableModuleIdFactory): app segment, re-hash `key#n` on a collision. */
function placeNewModule(key, owners) {
  for (let salt = 0; salt <= MAX_SALT; salt += 1) {
    const id = LAYER_BASE.app + (fnv1a32(salt === 0 ? key : `${key}#${salt}`) & SEGMENT_MASK);
    const owner = owners(id);
    if (owner === undefined || owner === null || owner === key) return id;
  }
  throw new KitError('HOTPATCH_ID_COLLISION', `cannot place new module ${key}`);
}

/**
 * MicroLinker.link in JavaScript. `table`: Map key → id. `overlay`: {newModuleId(key), newModuleOwner(id)}.
 * Returns {key, id, isNew, depKeys, depIds, definition} (definition without a trailing newline).
 */
function linkModule(source, table, overlay = {newModuleId: () => undefined, newModuleOwner: () => undefined}) {
  const mod = parseModule(source);
  const owners = new Map([...table].map(([k, id]) => [id, k]));
  const isNew = !table.has(mod.key);
  let selfId;
  if (!isNew) selfId = table.get(mod.key);
  else {
    if (isVendorKey(mod.key)) throw new KitError('HOTPATCH_NEW_VENDOR_MODULE', `${mod.key} is a third-party module the base does not have: that needs a full build`);
    selfId = overlay.newModuleId(mod.key) ?? placeNewModule(mod.key, (id) => owners.get(id) ?? overlay.newModuleOwner(id));
  }
  const deps = [];
  const index = new Map();
  for (const dep of mod.deps || []) {
    if (index.has(dep)) throw new KitError('HOTPATCH_MODULE_HEADER', `@deps lists ${dep} twice`);
    index.set(dep, deps.length);
    deps.push(dep);
  }
  const {code, numericIndexes} = rewrite(mod.body, {
    require: mod.params[1], depMap: mod.params[6], mode: 'link',
    linkKey: (dep) => {
      if (!index.has(dep)) { index.set(dep, deps.length); deps.push(dep); }
      return index.get(dep);
    },
  });
  const depIds = deps.map((dep) => {
    let id = table.get(dep);
    if (id === undefined) id = dep === mod.key && isNew ? selfId : overlay.newModuleId(dep);
    if (id === undefined || id === null) throw new KitError('HOTPATCH_DEP_UNKNOWN', `${mod.key} depends on ${dep}, which is neither in the base nor in the overlay set`);
    return id;
  });
  for (const n of numericIndexes) {
    if (n >= deps.length) throw new KitError('HOTPATCH_DEP_INDEX', `${mod.key} uses ${mod.params[6]}[${n}] but has ${deps.length} dependencies`);
  }
  const definition = `__d(${mod.factory}{${code}},${selfId},[${depIds.join(',')}]);`;
  if (/[\n\r]/.test(definition)) throw new KitError('HOTPATCH_NOT_DEFINITION', `${mod.key}: the linked definition is not a single line`);
  return {key: mod.key, id: selfId, isNew, depKeys: deps, depIds, definition};
}

/** Escaped path key: every UTF-8 byte outside [A-Za-z0-9._-] as %XX (EvolveKit.escapeKey). */
function escapeKey(key) {
  let out = '';
  for (const byte of Buffer.from(key, 'utf8')) {
    const c = String.fromCharCode(byte);
    out += /[A-Za-z0-9._-]/.test(c) ? c : `%${byte.toString(16).toUpperCase().padStart(2, '0')}`;
  }
  return out;
}

const DEFINE = /^__d\(function\(([^)]*)\)\{/;
const TAIL = /\},(\d+),\[([\d,]*)\]\);?$/;

/** One app.js `__d(` line → {factory, params, body, id, depIds}. */
function splitDefinition(line) {
  const head = DEFINE.exec(line);
  const tail = TAIL.exec(line);
  if (!head || !tail || tail.index < head[0].length) throw new KitError('KIT_LINE_UNPARSEABLE', line.slice(0, 120));
  return {
    params: head[1].split(','),
    body: line.slice(head[0].length, tail.index),
    id: Number(tail[1]),
    depIds: tail[2] === '' ? [] : tail[2].split(',').map(Number),
  };
}

/** The kit source of one module from its app.js line. */
function moduleSource(key, line, keyOfId) {
  const def = splitDefinition(line);
  const params = def.params;
  if (params.length !== 7) throw new KitError('KIT_LINE_UNPARSEABLE', `${key}: factory has ${params.length} parameters`);
  const depKeys = def.depIds.map((id) => {
    const dep = keyOfId.get(id);
    if (dep === undefined) throw new KitError('KIT_DEP_UNKNOWN', `${key} depends on id ${id}, which no manifest names`);
    return dep;
  });
  const {code} = rewrite(def.body, {
    require: params[1], depMap: params[6], mode: 'invert',
    invertKey: (n) => {
      if (n >= depKeys.length) throw new KitError('KIT_DEP_INDEX', `${key}: index ${n} of ${depKeys.length}`);
      return depKeys[n];
    },
  });
  const factory = `function(${params.join(',')})`;
  let header = `// @module ${key}\n`;
  if (factory !== DEFAULT_FACTORY) header += `// @factory ${factory}\n`;
  if (depKeys.length) header += `// @deps ${JSON.stringify(depKeys)}\n`;
  return {source: `${header}${code}\n`, id: def.id};
}

function sha256File(file) {
  const data = fs.readFileSync(file);
  return {sha256: crypto.createHash('sha256').update(data).digest('hex'), size: data.length};
}

/** Builds the kit in memory: {kit, linktable, modules: Map(escapedName → source)}. Throws on any mismatch. */
function buildKit({base, buildId, hostAbi = 1, generatedAtMs = Date.now()}) {
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(buildId || '')) throw new KitError('KIT_BUILD_ID_INVALID', String(buildId));
  const read = (name) => JSON.parse(fs.readFileSync(path.join(base, name), 'utf8'));
  const vendor = read('vendor.modules.json');
  const app = read('app.modules.json');
  const ids = new Map();
  const keyOfId = new Map();
  for (const row of [...vendor.modules, ...app.modules]) {
    if (row.id === null || row.id === undefined) continue;
    if (ids.has(row.key) && ids.get(row.key) !== row.id) throw new KitError('KIT_LINK_TABLE', `${row.key} has two ids`);
    if (keyOfId.has(row.id) && keyOfId.get(row.id) !== row.key) throw new KitError('KIT_LINK_TABLE', `id ${row.id} has two keys`);
    ids.set(row.key, row.id);
    keyOfId.set(row.id, row.key);
  }
  const appRows = app.modules.filter((m) => m.id !== null && m.id !== undefined);
  const lines = new Map();
  for (const line of fs.readFileSync(path.join(base, 'app.js'), 'utf8').split('\n')) {
    if (!line.startsWith('__d(')) continue;
    const {id} = splitDefinition(line);
    if (lines.has(id)) throw new KitError('KIT_LINE_DUPLICATE', `id ${id} defined twice in app.js`);
    lines.set(id, line);
  }
  const modules = new Map();
  for (const row of appRows) {
    const line = lines.get(row.id);
    if (!line) throw new KitError('KIT_LINE_MISSING', `${row.key} (${row.id}) has no definition in app.js`);
    checkKey(row.key);
    const name = escapeKey(row.key);
    if (name.length > 240) throw new KitError('KIT_KEY_TOO_LONG', row.key);
    const {source} = moduleSource(row.key, line, keyOfId);
    // The kit is only as good as its round trip: link it back and demand app.js's exact line.
    const linked = linkModule(source, ids);
    const expected = line.endsWith(';') ? line : `${line};`;
    if (linked.definition !== expected) throw new KitError('KIT_ROUND_TRIP', `${row.key} does not link back to its app.js line`);
    modules.set(`${name}${MODULE_SUFFIX}`, source);
  }
  const kit = {
    schema: KIT_SCHEMA,
    base: {buildId, hostAbi, vendor: sha256File(path.join(base, 'vendor.hbc')), app: sha256File(path.join(base, 'app.hbc'))},
    modules: modules.size,
    generatedAtMs,
  };
  const sortedIds = {};
  for (const key of [...ids.keys()].sort()) sortedIds[key] = ids.get(key);
  const linktable = {schema: LINKTABLE_SCHEMA, ids: sortedIds, collisions: [...(vendor.collisions || []), ...(app.collisions || [])]};
  return {kit, linktable, modules};
}

function writeKit(out, {kit, linktable, modules}) {
  fs.rmSync(out, {recursive: true, force: true});
  fs.mkdirSync(path.join(out, 'modules'), {recursive: true});
  const files = kitFiles({kit, linktable, modules});
  for (const [name, data] of files) fs.writeFileSync(path.join(out, name), data);
  return files;
}

/** [name, Buffer] in zip order. */
function kitFiles({kit, linktable, modules}) {
  const files = [
    ['kit.json', Buffer.from(`${JSON.stringify(kit, null, 2)}\n`)],
    ['linktable.json', Buffer.from(`${JSON.stringify(linktable)}\n`)],
  ];
  for (const name of [...modules.keys()].sort()) files.push([`modules/${name}`, Buffer.from(modules.get(name), 'utf8')]);
  return files;
}

// ------------------------------------------------------------------------------------------------ zip

const CRC_TABLE = (() => {
  const table = new Uint32Array(256);
  for (let n = 0; n < 256; n += 1) {
    let c = n;
    for (let k = 0; k < 8; k += 1) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c >>> 0;
  }
  return table;
})();

function crc32(data) {
  let c = 0xffffffff;
  for (const byte of data) c = CRC_TABLE[(c ^ byte) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

/** A deterministic zip (deflate, 1980-01-01 00:00 timestamps, no extra fields). */
function zipFiles(files) {
  const locals = [];
  const central = [];
  let offset = 0;
  for (const [name, data] of files) {
    const nameBuf = Buffer.from(name, 'utf8');
    const deflated = zlib.deflateRawSync(data, {level: 9});
    const crc = crc32(data);
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(0x0800, 6); // UTF-8 names
    local.writeUInt16LE(8, 8);
    local.writeUInt16LE(0, 10);
    local.writeUInt16LE(0x21, 12); // 1980-01-01
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(deflated.length, 18);
    local.writeUInt32LE(data.length, 22);
    local.writeUInt16LE(nameBuf.length, 26);
    local.writeUInt16LE(0, 28);
    locals.push(local, nameBuf, deflated);
    const entry = Buffer.alloc(46);
    entry.writeUInt32LE(0x02014b50, 0);
    entry.writeUInt16LE(20, 4);
    entry.writeUInt16LE(20, 6);
    entry.writeUInt16LE(0x0800, 8);
    entry.writeUInt16LE(8, 10);
    entry.writeUInt16LE(0, 12);
    entry.writeUInt16LE(0x21, 14);
    entry.writeUInt32LE(crc, 16);
    entry.writeUInt32LE(deflated.length, 20);
    entry.writeUInt32LE(data.length, 24);
    entry.writeUInt16LE(nameBuf.length, 28);
    entry.writeUInt32LE(offset, 42);
    central.push(entry, nameBuf);
    offset += 30 + nameBuf.length + deflated.length;
  }
  const centralBuf = Buffer.concat(central);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(files.length, 8);
  end.writeUInt16LE(files.length, 10);
  end.writeUInt32LE(centralBuf.length, 12);
  end.writeUInt32LE(offset, 16);
  return Buffer.concat([...locals, centralBuf, end]);
}

// ------------------------------------------------------------------------------------------------ CLI

function readKitTable(kitDir) {
  const table = JSON.parse(fs.readFileSync(path.join(kitDir, 'linktable.json'), 'utf8'));
  if (table.schema !== LINKTABLE_SCHEMA) throw new KitError('HOTPATCH_KIT_INVALID', 'linktable.json schema');
  return new Map(Object.entries(table.ids));
}

function parseArgs(argv) {
  const args = {command: 'build', base: null, buildId: null, out: null, zip: null, hostAbi: 1, generatedAtMs: null, kit: null, files: []};
  let rest = argv;
  if (rest[0] === 'link') { args.command = 'link'; rest = rest.slice(1); }
  for (let i = 0; i < rest.length; i += 1) {
    const flag = rest[i];
    const value = () => { if (i + 1 >= rest.length) throw new Error(`${flag} needs a value`); return rest[++i]; };
    if (flag === '--base') args.base = value();
    else if (flag === '--build-id') args.buildId = value();
    else if (flag === '--out') args.out = value();
    else if (flag === '--zip') args.zip = value();
    else if (flag === '--host-abi') args.hostAbi = Number(value());
    else if (flag === '--generated-at-ms') args.generatedAtMs = Number(value());
    else if (flag === '--kit') args.kit = value();
    else if (!flag.startsWith('--') && args.command === 'link') args.files.push(flag);
    else throw new Error(`unknown argument ${flag}`);
  }
  if (args.command === 'build' && (!args.base || !args.buildId || !args.out)) throw new Error('--base, --build-id and --out are required');
  if (args.command === 'link' && (!args.kit || !args.files.length)) throw new Error('link needs --kit KIT_DIR and module files');
  return args;
}

function main(argv) {
  const args = parseArgs(argv);
  if (args.command === 'link') {
    const table = readKitTable(args.kit);
    const placed = new Map();
    const overlay = {newModuleId: (key) => placed.get(key), newModuleOwner: (id) => [...placed].find(([, v]) => v === id)?.[0]};
    const out = [];
    for (const file of args.files) {
      const linked = linkModule(fs.readFileSync(file, 'utf8'), table, overlay);
      if (linked.isNew) placed.set(linked.key, linked.id);
      out.push(linked);
    }
    process.stdout.write(JSON.stringify(out.map(({key, id, isNew, depIds, definition}) => ({key, id, isNew, depIds, definition}))) + '\n');
    return 0;
  }
  const t0 = process.hrtime.bigint();
  const built = buildKit({base: path.resolve(args.base), buildId: args.buildId, hostAbi: args.hostAbi,
    generatedAtMs: args.generatedAtMs ?? Date.now()});
  const files = writeKit(path.resolve(args.out), built);
  let zipBytes = null;
  if (args.zip) {
    const zip = zipFiles(files);
    fs.writeFileSync(path.resolve(args.zip), zip);
    zipBytes = zip.length;
  }
  const ms = Number(process.hrtime.bigint() - t0) / 1e6;
  process.stdout.write(JSON.stringify({ok: true, baseBuildId: args.buildId, modules: built.kit.modules,
    linkTable: Object.keys(built.linktable.ids).length, linktableBytes: files[1][1].length, zipBytes, ms: Math.round(ms * 10) / 10}) + '\n');
  return 0;
}

if (require.main === module) {
  try {
    process.exitCode = main(process.argv.slice(2));
  } catch (error) {
    process.stderr.write(`${error.message}\n`);
    process.exitCode = error instanceof KitError ? 1 : 2;
  }
}

module.exports = {
  DEFAULT_FACTORY, KIT_SCHEMA, KitError, LINKTABLE_SCHEMA, buildKit, crc32, escapeKey, kitFiles, linkModule, moduleSource, parseArgs,
  parseModule, placeNewModule, rewrite, splitDefinition, writeKit, zipFiles,
};

#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
// External QA only. Rebuild each source in memory, never import or execute a candidate.
// node flavors/haipro/liveos/acceptance/check-candidate-types.cjs evidence/.../turn.json
// Exit 0: checked project clean. 1: TypeScript errors. 2: not verified.
'use strict';
const fs = require('node:fs');
const path = require('node:path');
const {createHash} = require('node:crypto');
const root = path.resolve(__dirname, '../../../..');
const app = path.join(root, 'system/agent-app');
const ts = require(path.join(app, 'node_modules/typescript'));
const maxBytes = 512 * 1024;
const sha = value => createHash('sha256').update(value).digest('hex');
function verify(ok) { if (!ok) throw new Error('UNVERIFIED'); }
function inside(base, file) { return file === base || file.startsWith(base + path.sep); }
function valid(key) {
  return typeof key === 'string' && key.length <= 240 && key.startsWith('src/') && /\.tsx?$/.test(key)
    && !/\.(test|spec|d)\.tsx?$/.test(key)
    && key.split('/').every(part => /^[A-Za-z0-9_@+-][A-Za-z0-9._@+-]{0,119}$/.test(part) &&
      !['node_modules', 'android', 'ios', '__tests__', '__mocks__', '__fixtures__', 'shots'].includes(part));
}

// The mobile evidence writer uses unified_diff(..., n=0) as an array of lines.
// No header or hunk text may supply a filename, program option or shell argument.
function restore(original, row) {
  verify(valid(row.path) && (original === null ? row.baseline === null :
    Buffer.byteLength(original) <= maxBytes && sha(original) === row.baseline));
  const diff = row.againstFactory;
  verify(Array.isArray(diff) && diff.length >= 4 && diff[0] === '--- \n' && diff[1] === '+++ \n');
  const lines = (original || '').match(/[^\n]*\n|[^\n]+$/g) || [];
  const out = [];
  let from = 0, index = 2;
  while (index < diff.length) {
    const h = /^@@ -(\d{1,7})(?:,(\d{1,7}))? \+(\d{1,7})(?:,(\d{1,7}))? @@\n$/.exec(diff[index++]);
    verify(h);
    const minus = Number(h[2] ?? 1), plus = Number(h[4] ?? 1);
    const start = Number(h[1]) - Number(minus > 0);
    verify(start >= from && start + minus <= lines.length);
    while (from < start) out.push(lines[from++]);
    verify(Number(h[3]) === out.length + Number(plus > 0));
    let removed = 0, added = 0, changed = false;
    while (index < diff.length && !diff[index].startsWith('@@ ')) {
      const line = diff[index++];
      verify(/^[ +\-][^\n]*\n?$/.test(line));
      if (line[0] !== '+') {
        verify(from < lines.length && lines[from++] === line.slice(1));
        removed++;
      }
      if (line[0] !== '-') { out.push(line.slice(1)); added++; }
      if (line[0] !== ' ') changed = true;
    }
    verify(changed && removed === minus && added === plus);
  }
  const restored = out.join('') + lines.slice(from).join('');
  verify(restored.isWellFormed() && Buffer.byteLength(restored) <= maxBytes && sha(restored) === row.effective);
  return restored;
}

function overlays(rows) {
  verify(Array.isArray(rows) && rows.length > 0 && rows.length <= 8);
  const edits = new Map();
  for (const row of rows) {
    verify(valid(row.path));
    let file = app;
    for (const component of row.path.split('/')) {
      file = path.join(file, component);
      const stat = fs.lstatSync(file, {throwIfNoEntry: false});
      verify(!stat || !stat.isSymbolicLink());
    }
    const key = file.toLowerCase();
    verify(!edits.has(key));
    const old = fs.lstatSync(file, {throwIfNoEntry: false});
    verify(!old || (old.isFile() && old.size <= maxBytes && fs.realpathSync.native(file) === file));
    const raw = old ? fs.readFileSync(file) : null;
    if (raw) verify(sha(raw) === row.baseline);
    edits.set(key, {file, text: restore(raw && raw.toString('utf8'), row)});
  }
  return edits;
}

// The trusted project defines the only disk inputs. Candidate imports cannot expand the
// readable set, even through absolute paths, symlinks or triple-slash references.
function audit(rows) {
  const edits = overlays(rows);
  const config = path.join(app, 'tsconfig.json');
  const parsed = ts.getParsedCommandLineOfConfigFile(config, {noEmit: true, incremental: false}, {
    ...ts.sys, onUnRecoverableConfigFileDiagnostic: () => verify(false),
    readDirectory: (dir, ext, exclude, include, depth) =>
      ts.sys.readDirectory(dir, ext, [...(exclude || []), 'out', 'android', 'ios'], include, depth),
  });
  verify(parsed && !parsed.errors.length);
  const roots = parsed.fileNames;
  const disk = ts.createCompilerHost(parsed.options);
  const allowed = new Set(roots.map(f => path.resolve(f)));
  allowed.add(path.join(app, '../assistant/design-system/tokens.json'));
  const packages = path.join(app, 'node_modules');
  for (const asset of ts.sys.readDirectory(path.join(app, 'src'), ['.json'], ['**/out', '**/node_modules'], ['**/*.json']))
    allowed.add(path.resolve(asset));
  const directories = new Set();
  for (const file of [...allowed, ...Array.from(edits.values(), x => x.file)]) {
    if (file === path.join(app, '../assistant/design-system/tokens.json')) continue;
    verify(inside(app, file) && !inside(path.join(app, 'out'), file));
    for (let d = path.dirname(file); inside(app, d); d = path.dirname(d)) directories.add(d);
  }
  const resolved = f => path.resolve(app, f);
  const safe = f => {
    if (!allowed.has(f) && !inside(packages, f)) return false;
    try { return fs.realpathSync.native(f) === f; } catch { return false; }
  };
  const virtual = f => {
    const entry = edits.get(f.toLowerCase());
    return entry && f === entry.file ? entry.text : undefined;
  };
  const host = {
    ...disk,
    getCurrentDirectory: () => app,
    fileExists: f => virtual(resolved(f)) !== undefined || safe(resolved(f)) && disk.fileExists(resolved(f)),
    readFile: f => virtual(resolved(f)) ?? (safe(resolved(f)) ? disk.readFile(resolved(f)) : undefined),
    directoryExists: d => directories.has(resolved(d)) ||
      resolved(d) === path.resolve(app, '../assistant/design-system') ||
      inside(packages, resolved(d)) && safe(resolved(d)) && disk.directoryExists(resolved(d)),
    getDirectories: d => safe(resolved(d)) ? disk.getDirectories(resolved(d)) : [],
    readDirectory: () => [], realpath: resolved,
    writeFile: () => verify(false),
    getSourceFile(f, options) {
      const source = host.readFile(f);
      return source === undefined ? undefined : ts.createSourceFile(f, source, options, true);
    },
  };
  const program = ts.createProgram([...new Set([...roots, ...Array.from(edits.values(), x => x.file)])], parsed.options, host);
  for (const {file, text} of edits.values()) {
    const source = program.getSourceFile(file);
    // A candidate may not claim clean diagnostics by disabling the checker.
    verify(source?.text === text && source.checkJsDirective?.enabled !== false && !source.commentDirectives?.length);
  }
  const errors = ts.getPreEmitDiagnostics(program).filter(d => d.category === ts.DiagnosticCategory.Error);
  return {scope: 'offline-project-typecheck', compiler: ts.version, candidateFiles: edits.size,
    clean: !errors.length, errorCount: errors.length, diagnostics: errors.slice(0, 100).map(d => {
      const name = d.file && path.relative(app, d.file.fileName).split(path.sep).join('/');
      const at = d.file && d.start !== undefined && d.file.getLineAndCharacterOfPosition(d.start);
      return {code: 'TS' + d.code, file: valid(name) ? name : null,
        line: at ? at.line + 1 : null, column: at ? at.character + 1 : null};
    })};
}

module.exports = {valid, restore, overlays, audit};
if (require.main === module) {
  try {
    verify(process.argv.length === 3);
    const file = path.resolve(process.argv[2]);
    verify(inside(path.join(root, 'evidence'), file) && file.endsWith('.json') && fs.realpathSync.native(file) === file);
    const info = fs.lstatSync(file);
    verify(info.isFile() && info.size <= 16 * 1024 * 1024);
    const result = audit(JSON.parse(fs.readFileSync(file, 'utf8')).files);
    console.log(JSON.stringify(result));
    process.exitCode = result.clean ? 0 : 1;
  } catch {
    console.log(JSON.stringify({scope: 'offline-project-typecheck', clean: false, error: 'UNVERIFIED'}));
    process.exitCode = 2;
  }
}

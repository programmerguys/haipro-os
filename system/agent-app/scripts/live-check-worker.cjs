// SPDX-License-Identifier: Apache-2.0
'use strict';

const fs = require('node:fs');
const {createRequire} = require('node:module');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {compileFunction} = require('node:vm');

// The preflight lives with the trusted, pinned app kit. Give its TypeScript import a
// private compiler cache without monkey-patching the process-wide TypeScript API.
// Only the checker is loaded here. Never pass a generated page to compileFunction.
function loadChecker(filename, load, ts, compiler) {
  const source = fs.readFileSync(filename, 'utf8')
    .replaceAll('import.meta.url', JSON.stringify(pathToFileURL(filename).href));
  const {outputText} = ts.transpileModule(source, {
    fileName: 'onboard-check.ts',
    compilerOptions: {
      target: ts.ScriptTarget.ES2022,
      module: ts.ModuleKind.CommonJS,
      esModuleInterop: true,
    },
  });
  const api = {};
  compileFunction(outputText, ['exports', 'require'], {filename})(api, id => id === 'typescript' ? compiler : load(id));
  if (typeof api.check !== 'function') throw new Error('Unavailable onboarding preflight');
  return api.check;
}

// Separate the type graphs for the two possible surfaces. Each keeps at most one
// previous program. node_modules is immutable within the lifetime of a kit.
function incrementalCompiler(ts) {
  const programs = new Map();
  const dependencies = path.sep + 'node_modules' + path.sep;
  let version = 0;

  function createProgram(roots, options, host) {
    const [page] = roots;
    let previous = programs.get(page);
    const {getSourceFile} = host;
    host.getSourceFile = (name, language, report, refresh) => {
      const old = !refresh && previous?.getSourceFile(name);
      if (old && ((!roots.includes(name) && name.includes(dependencies)) || old.text === host.readFile(name))) return old;
      const file = getSourceFile(name, language, report, refresh);
      if (file) file.version = String(++version);
      return file;
    };
    try {
      // Let TypeScript invalidate dependents, including the host's mount check,
      // and keep diagnostics for unchanged kit files. Still ask for all diagnostics.
      const builder = ts.createSemanticDiagnosticsBuilderProgram(roots, options, host, previous);
      programs.set(page, builder);
      return Object.create(builder.getProgram(), {
        getSemanticDiagnostics: {value: builder.getSemanticDiagnostics},
      });
    } finally {
      // A TS program retains its host. Never link all historical candidate programs.
      host.getSourceFile = getSourceFile;
      previous = undefined;
    }
  }
  return Object.create(ts, {createProgram: {value: createProgram}});
}

/**
 * Create once per trusted app snapshot, then pass candidate strings to check().
 * Defaults to --desktop. For setup call check(code, {desktop:false, question:true}).
 * A null result means success; all error strings come from the same redacting CLI.
 * Recreate after updating dependencies or replacing the checker itself.
 */
function createChecker(appRoot) {
  const filename = path.resolve(appRoot, 'scripts/onboard-check.mjs');
  const load = createRequire(filename);
  const ts = load('typescript');
  const original = loadChecker(filename, load, ts, incrementalCompiler(ts));
  function check(code, {question = false, desktop = !question, review = false, prepared = undefined, localActions = undefined} = {}) {
    try {
      return original(code, {desktop, question, review, prepared, localActions});
    } catch {
      return '预检失败，检查文件和本地 TypeScript 环境';
    }
  }
  check.check = check;
  return check;
}

module.exports = {createChecker};

'use strict';

const fs = require('node:fs');
const path = require('node:path');
const {createRequire} = require('node:module');
const {pathToFileURL} = require('node:url');
const {compileFunction} = require('node:vm');

// Use the kit's own policy, diagnostics, compiler options and mount check.
// Only the trusted checker module is compiled on the host. Candidate strings
// are passed to check() as data and are never evaluated.
function loadPolicy(filename, load, ts, api) {
  const src = fs.readFileSync(filename,'utf8')
    .replaceAll('import.meta.url', JSON.stringify(pathToFileURL(filename).href));
  const {outputText} = ts.transpileModule(src, {
    fileName: 'onboard-check.ts',
    compilerOptions: {
      module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022, esModuleInterop: true,
    },
  });
  const policy = {};
  compileFunction(outputText, ['exports','require'], {filename})(
    policy, id => id === 'typescript' ? api : load(id));
  return policy.check;
}

// All float previews import a subset of this fixed graph. Pre-resolve the
// whole union once, including Ink (a map expression can add that dependency
// halfway through the response). Rebuilt for each short-lived render session.
function createGraph(ts, roots, options, host) {
  const [page,mount] = roots;
  const base = ts.createCompilerHost(options);
  const files = new Map([
    [page, [
      "import React from 'react';",
      "import {Text,View,Pressable} from 'react-native';",
      "import {Ink} from '../livekit';",
      "import type {DesktopProps} from './desktopContract';",
      'export default function Desktop(props:DesktopProps){return <View/>}',
    ].join('\n')],
    [mount, host.readFile(mount)],
  ]);
  const {readFile,fileExists} = base;
  base.readFile = n => files.get(n) ?? readFile(n);
  base.fileExists = n => files.has(n) || fileExists(n);
  const graph = ts.createProgram(roots,options,base);
  if (ts.getPreEmitDiagnostics(graph).length) throw Error('Cannot prewarm trusted graph');
  return graph;
}

// Preserve the TypeScript checker's expensive React Native instantiations.
// Every candidate and mount are fresh, external TSX modules. Neither can
// augment ambient declarations, modify dependencies, or add module paths.
function hotCompiler(ts) {
  let graph, checker, target, sequence = 0;
  const current = new Map();
  function createProgram(roots, options, host) {
    if (roots.length !== 2 || !options.strict || !options.noEmit) throw Error('Unexpected check');
    if (!graph) {
      graph = createGraph(ts,roots,options,host);
      target = Object.create(graph, {
        getSourceFile:{value: name => current.get(name) ?? graph.getSourceFile(name)},
      });
    }
    current.clear();
    // Bound the lifetime of per-node caches. Only the trusted graph is kept.
    if (sequence++ % 64 === 0) checker = ts.createTypeChecker(target);
    // Prepare the two virtual roots, including their implicit jsx-runtime
    // imports. This parsing step does not rebuild the dependencies: semantic
    // analysis below runs against the real, fully resolved strict graph.
    const inputs = ts.createProgram(roots,{...options,noLib:true,noResolve:true},host);
    for (const name of roots) {
      const source = inputs.getSourceFile(name);
      const reference = graph.getSourceFile(name);
      if (!source || !reference || source.path!==reference.path || !ts.isExternalModule(source)
          || source.moduleAugmentations?.length || source.referencedFiles.length ||
          source.imports.some(node=>!reference.imports.some(ref=>ref.text===node.text))) {
        throw Error('Outside the prewarmed graph');
      }
      // The checker keys diagnostics by fileName; module lookup uses path.
      // Give diagnostics fresh identities, retaining both original paths.
      source.fileName=name+'.'+sequence+'.tsx';
      ts.bindSourceFile(source,options);
      if (source.symbol?.globalExports || source.jsGlobalAugmentations) throw Error('Unexpected global');
      current.set(name,source);
    }
    return Object.create(target,{
      getTypeChecker:{value:()=>checker},
      getSyntacticDiagnostics:{value:()=>[...current.values()].flatMap(f=>f.parseDiagnostics)},
      getGlobalDiagnostics:{value:()=>checker.getGlobalDiagnostics()},
      getSemanticDiagnostics:{value:()=>[...current.values()].flatMap(f=>[
        ...f.bindDiagnostics,...checker.getDiagnostics(f),
      ])},
    });
  }
  return Object.create(ts,{createProgram:{value:createProgram}});
}

function createChecker(appRoot) {
  const filename = path.resolve(appRoot,'scripts/onboard-check.mjs');
  const load = createRequire(filename);
  const ts = load('typescript');
  const normal = load('./live-check-worker.cjs').createChecker(appRoot);
  // The fast path uses non-public compiler internals. Any other version,
  // unsupported shape, preflight error or diagnostic uses the stock worker.
  if (ts.version!=='6.0.3') return normal;
  let fast;
  return function check(source, options) {
    if (options.desktop && options.review && !options.prepared && !options.question) {
      try {
        fast ??= loadPolicy(filename,load,ts,hotCompiler(ts));
        if (fast(source,options)===null) return null;
      } catch { /* Recheck through the normal path below. */ }
    }
    return normal(source,options);
  };
}
module.exports = {createChecker};

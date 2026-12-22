// SPDX-License-Identifier: Apache-2.0
'use strict';
/**
 * Resident, development-only compiler for LiveOS voice edits. The production Metro
 * export is the reference graph. Replace one pure TSX leaf, retaining ALL other
 * changes since the signed base. No APK, release bundle or Metro settings change.
 */
const fs = require('node:fs');
const {Buffer} = require('node:buffer');
const path = require('node:path');
const {createRequire} = require('node:module');
const {performance} = require('node:perf_hooks');
const {spawnSync} = require('node:child_process');
const {moduleHash, overlayCheck} = require('./split-bundle.cjs');
const {HERMES_FLAGS, hermescPath, OVERLAY_COMPACT_BYTES} = require('./build-split-hbc.cjs');
const KEY = 'src/livehome/GeneratedDesktop.tsx';
const read = file => fs.readFileSync(file, 'utf8');
const json = file => JSON.parse(read(file));
const guard = (ok, reason) => { if (!ok) throw new Error(reason); };

const packageKeys = new Map([
  ['node_modules/react/index.js', 'react'],
  ['node_modules/react-native/index.js', 'react-native'],
  ['node_modules/react/jsx-runtime.js', 'react/jsx-runtime'],
  ['node_modules/react-native-svg/src/index.ts', 'react-native-svg'],
]);

// Reuse only IDs already linked by Metro. Never rewrite strings or comments
// resembling a require. SWC spans refer to UTF-8 byte positions, starting at 1.
function linkCjs(swc, code, indexes) {
  const bytes = Buffer.from(code);
  const segments = [];
  const used = new Set();
  let pos = 0;
  function visit(node) {
    if (!node || typeof node !== 'object') return;
    if (node.type === 'CallExpression' && node.callee.type === 'Identifier' && node.callee.value === 'require') {
      const arg = node.arguments[0];
      guard(node.arguments.length === 1 && !arg.spread && arg.expression.type === 'StringLiteral', 'dynamic-require');
      const spec = arg.expression.value;
      const index = indexes.get(spec);
      guard(index !== undefined, 'graph-changed');
      used.add(spec);
      const {start, end} = arg.expression.span;
      guard(start > pos && end <= bytes.length + 1, 'invalid-require-span');
      segments.push(bytes.toString('utf8', pos, start - 1), '__liveDeps[' + index + ']');
      pos = end - 1;
      return;
    }
    if (node.type === 'Import' || node.type === 'Identifier' && ['require','__liveDeps'].includes(node.value)) {
      throw new Error('unexpected-binding');
    }
    for (const key in node) if (key !== 'span') visit(node[key]);
  }
  visit(swc.parseSync(code, {syntax:'ecmascript',isModule:false}));
  // JSX checkpoints can omit unused imports (e.g. React hooks with only
  // host-backed state). Never compact the seeded slots or invent a new ID.
  guard(used.size === indexes.size || used.has('react/jsx-runtime'), 'graph-changed');
  segments.push(bytes.toString('utf8', pos));
  return segments.join('');
}

function transform(swc, source, entry, indexes) {
  const slots = new Set(indexes.values());
  guard(indexes.size === entry.deps.length && entry.deps.every((_, i) => slots.has(i)), 'graph-changed');
  const {code} = swc.transformSync(source, {
    filename: KEY, swcrc: false, configFile: false, sourceMaps: false,
    jsc: {
      parser: {syntax:'typescript',tsx:true}, target: 'es5',
      transform: {react: {runtime:'automatic',development:false}},
      minify: {compress:false,mangle:false,format:{comments:false,asciiOnly:true}},
    },
    minify:true, module: {type:'commonjs',strictMode:true},
  });
  const linked = linkCjs(swc, code, indexes);
  const factory = 'function(global,require,_$$_IMPORT_DEFAULT,_$$_IMPORT_ALL,module,exports,__liveDeps){' + linked + '}';
  const naked = '__d(' + factory + ');';
  const hash = moduleHash({output:[{type:'js/module',data:{code:naked}}]},entry.deps);
  return {hash,line:'__d(' + factory + ',' + entry.id + ',' + JSON.stringify(entry.deps) + ');'};
}

function verifiedOverlay(app, js) {
  const byId = new Map(app.modules.map(m=>[m.id,m]));
  const lines = new Map();
  for (const line of js.split('\n')) {
    if (!line.trim()) continue;
    const match = /,(\d+),\[([\d,]*)\]\);$/.exec(line);
    const row = match && byId.get(Number(match[1]));
    guard(row && line.startsWith('__d(') && !lines.has(row.key) && app.overlay.includes(row.key), 'invalid-seed-module');
    guard(match[2] === row.deps.join(','), 'invalid-seed-deps');
    const code = line.slice(0,match.index) + ');';
    guard(moduleHash({output:[{type:'js/module',data:{code}}]},row.deps)===row.hash,'invalid-seed-hash');
    lines.set(row.key,line);
  }
  guard(lines.size===app.overlay.length,'incomplete-seed');
  return lines;
}

function fingerprint(file) {
  const s=fs.statSync(file,{throwIfNoEntry:false});
  return s ? [s.ino,s.size,s.mtimeMs,s.ctimeMs].join('/') : '-';
}

// The work directory belongs to this session; a fresh standard overlay must be built
// from its snapshot at startup. Changed configuration or other modules require reseeding.
function sealSourceGraph(appRoot) {
  const dir = path.join(appRoot,'src');
  const watch = fs.readdirSync(dir,{recursive:true,withFileTypes:true})
    .filter(d=>d.isFile() || d.isSymbolicLink())
    .map(d=>path.join(d.parentPath,d.name));
  for(const rel of ['index.ts','package.json','metro.config.js','babel.config.js','bun.lock',
    'package-lock.json','tsconfig.json','scripts/onboard-check.mjs','../assistant/design-system/tokens.json']){
    watch.push(path.resolve(appRoot,rel));
  }
  const times=watch.map(fingerprint);
  return () => {
    for (let i=0;i<watch.length;i++) guard(fingerprint(watch[i])===times[i], 'seed-changed');
  };
}

function createDesktopBuilder({appRoot,baseDir,seedDir}) {
  const load = createRequire(path.join(appRoot,'package.json'));
  const swc = load('@swc/core');
  const hermesc = hermescPath(appRoot);
  const base = {app:json(path.join(baseDir,'app.modules.json')),vendor:json(path.join(baseDir,'vendor.modules.json'))};
  const app = json(path.join(seedDir,'app.modules.json'));
  const proof = json(path.join(seedDir,'build-info.json'));
  guard(proof.mode==='overlay' && proof.overlay.baseTextChecked && proof.overlay.ok &&
    proof.link.ok && path.resolve(proof.base)===path.resolve(baseDir), 'unverified-seed');
  guard(overlayCheck(base,app).ok,'invalid-seed-graph');
  const entry = app.modules.find(m=>m.key===KEY);
  guard(entry && Number.isInteger(entry.id), 'missing-leaf');
  const lines = verifiedOverlay(app,read(path.join(seedDir,'overlay.js')));
  const deps = new Map(base.vendor.modules.map(m=>[m.id,packageKeys.get(m.key)]));
  // Bind the design library only if Metro actually resolved it in this app graph.
  // Every other local dependency still requires the standard exporter.
  const kit = app.modules.find(m => m.key === 'src/livekit/index.ts');
  if (kit) deps.set(kit.id, '../livekit');
  const indexes = new Map(entry.deps.map((id,i)=>[deps.get(id),i]));
  guard(!indexes.has(undefined) && indexes.size===entry.deps.length,'unknown-vendor-dependency');
  const ordered=app.modules.filter(m=>m.key===KEY||lines.has(m.key)).sort((a,b)=>a.id-b.id);
  const current={...app,overlay:ordered.map(m=>m.key)};
  const files=new Set(['package.json','metro.config.js','babel.config.js','bun.lock','package-lock.json',
    'tsconfig.json','scripts/onboard-check.mjs','node_modules','src/app','src']);
  for(const m of app.modules) if (m.key!==KEY && !m.key.includes('?')) files.add(m.key);
  const inputs=[...files].map(f=>path.resolve(appRoot,f));
  for(const f of ['app.modules.json','vendor.modules.json','vendor.hbc','app.hbc'])inputs.push(path.join(baseDir,f));
  const stamps=inputs.map(fingerprint);
  const sourcePath=path.join(appRoot,KEY);
  const dir=fs.mkdtempSync(path.join(seedDir,'leaf-'));
  const filename=path.join(dir,'overlay.hbc');
  function validate() {
    for (let i=0;i<inputs.length;i++) guard(fingerprint(inputs[i])===stamps[i], 'stale-graph');
  }
  function build(source) {
    const start=performance.now();
    validate();
    guard(fs.lstatSync(sourcePath).isFile() && read(sourcePath)===source,'source-drift');
    const graph=performance.now();
    const replacement=transform(swc,source,entry,indexes);
    const transformed=performance.now();
    const next={...current,modules:app.modules.map(m=>m===entry?{...entry,hash:replacement.hash}:m)};
    const check=overlayCheck(base,next);
    guard(check.ok,check.reason);
    const js=ordered.map(m=>m===entry?replacement.line:lines.get(m.key)).join('\n');
    fs.writeFileSync(path.join(dir,'overlay.js'),js);
    const linked=performance.now();
    const child=spawnSync(hermesc,[...HERMES_FLAGS,'-out','overlay.hbc','overlay.js'],{cwd:dir,timeout:15000});
    guard(child.status===0 && fs.statSync(filename).size<=OVERLAY_COMPACT_BYTES,'hermes-or-size');
    validate();
    guard(read(sourcePath)===source,'source-drift');
    const end=performance.now();
    return {filename,hash:replacement.hash,modules:ordered.length,ms:{graph:graph-start,transform:transformed-graph,
      link:linked-transformed,hermes:end-linked,total:end-start}};
  }
  return {build,validate,close:()=>fs.rmSync(dir,{recursive:true,force:true})};
}
module.exports={KEY,createDesktopBuilder,sealSourceGraph,linkCjs,transform,verifiedOverlay};

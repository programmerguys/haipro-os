#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
'use strict';
/**
 * The live-UI kit: what the phone needs to change its live desktop and system apps from TypeScript source, with
 * no computer (broker `liveui/*`, LiveUiActions.java). It complements the evolve kit (build-evolve-kit.cjs),
 * which carries the base's link table; both kits name the same base build.
 *
 *   node scripts/build-liveui-kit.cjs --base BUILD_DIR --build-id BASE_BUILD_ID --out KIT_DIR [--zip FILE]
 *                                     [--esbuild ANDROID_ARM64_BINARY] [--generated-at-ms N]
 *
 * KIT_DIR/liveui-kit.json   {schema:"haipro.liveui-kit/1", baseBuildId, roots, compile, esbuild:{version, platform,
 *                            sha256, size}, files:[{path, sha256, size}], resolve:{"<bare specifier>": "<path key>"},
 *                            generatedAtMs}
 * KIT_DIR/bin/esbuild       the pinned @esbuild/android-arm64 binary (downloaded and checked when --esbuild is absent)
 * KIT_DIR/src/…             the editable first-party sources under ROOTS (the whole src/ tree: every screen the base
 *                            bundles), as the base was built from them
 *
 * The phone resolves an import the way Metro did for this base: a relative specifier by the file rules below
 * (exact, then per source extension `.android.ext`, `.native.ext`, `.ext`, then `/index` the same way), a bare one
 * by `resolve`. Before anything is written, every import of every editable file is resolved with those rules and
 * checked against the dependencies Metro recorded for that module in the base (app.modules.json): a resolver that
 * would pick another file than Metro did fails the build. An import Metro dropped (a type-only import) is fine.
 * The kit holds exactly the base's editable modules under ROOTS: one the checkout lacks is drift and fails the build
 * (the checkout is not the base's source); a source file the base does not bundle (a web-only screen, a dev probe,
 * dead code) is left out and listed as `notInBase`, because nothing on the phone could import it. The phone may
 * still create such a file (LiveUiActions: a new module).
 */
const {Buffer} = require('node:buffer');
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');
const zlib = require('zlib');
const {zipFiles} = require('./build-evolve-kit.cjs');

const KIT_SCHEMA = 'haipro.liveui-kit/1';
const APP_ROOT = path.resolve(__dirname, '..');
/** The whole first-party source tree (LiveUiWorkspace.ROOTS; until 2026-12 only src/livehome/, src/liveapps/, src/liveshell/). */
const ROOTS = ['src/'];
/** Editable on the phone (LiveUiWorkspace.EDITABLE_EXTENSIONS). */
const EDITABLE_EXTENSIONS = ['.ts', '.tsx', '.js', '.jsx', '.json'];
/** Metro's sourceExts for this app (expo/metro-config), in resolution order; LiveUiCompiler.SOURCE_EXTENSIONS. */
const SOURCE_EXTENSIONS = ['ts', 'tsx', 'mjs', 'js', 'jsx', 'json', 'cjs'];
const PLATFORM = 'android';
/** What esbuild emits, so the phone and every check here agree (LiveUiCompiler.ARGS). */
const COMPILE = {format: 'cjs', jsx: 'automatic', target: 'es2020', platform: 'neutral', supported: {'dynamic-import': false}};
/** Always imported by compiled JSX. */
const IMPLICIT_SPECIFIERS = ['react/jsx-runtime'];
/** The only esbuild the phone runs (LiveUiCompiler.ESBUILD_SHA256 pins the same binary). */
const ESBUILD = {
  version: '0.25.10',
  platform: 'android-arm64',
  tarball: 'https://registry.npmjs.org/@esbuild/android-arm64/-/android-arm64-0.25.10.tgz',
  integrity: 'sha512-LSQa7eDahypv/VO6WKohZGPSJDq5OVOo3UoFR1E4t4Gj1W7zEQMUhI+lo81H+DtB+kP+tDgBp+M4oNCwp6kffg==',
  sha256: 'f6e7738194929b8c5dff60ca43d9f6749a13ca66b04c4471301f4c29b010e058',
};
/** Never app source (LiveUiWorkspace.EXCLUDED_SEGMENTS / TEST_FILE). */
const EXCLUDED_SEGMENTS = new Set(['node_modules', 'android', 'ios', '__tests__', '__mocks__', '__fixtures__', 'shots']);
const TEST_FILE = /\.(test|spec)\.[cm]?[jt]sx?$/;
const MAX_FILE_BYTES = 512 * 1024;

class LiveUiKitError extends Error {
  constructor(code, detail) {
    super(detail ? `${code}: ${detail}` : code);
    this.code = code;
  }
}

const sha256 = (data) => crypto.createHash('sha256').update(data).digest('hex');
const toPosix = (p) => p.split(path.sep).join('/');

// ------------------------------------------------------------------------------------------------ sources

function isEditable(rel) {
  if (!ROOTS.some((root) => rel.startsWith(root))) return false;
  if (!EDITABLE_EXTENSIONS.includes(path.posix.extname(rel))) return false;
  if (TEST_FILE.test(rel)) return false;
  return !rel.split('/').some((segment) => EXCLUDED_SEGMENTS.has(segment) || segment.startsWith('.'));
}

/** Editable files under ROOTS: [{path, data}], sorted by path. */
function collectSources(appRoot) {
  const out = [];
  const walk = (dir) => {
    for (const entry of fs.readdirSync(dir, {withFileTypes: true})) {
      const full = path.join(dir, entry.name);
      const rel = toPosix(path.relative(appRoot, full));
      if (entry.isSymbolicLink()) throw new LiveUiKitError('LIVE_UI_KIT_SOURCE', `${rel} is a symbolic link`);
      if (entry.isDirectory()) { if (!EXCLUDED_SEGMENTS.has(entry.name)) walk(full); }
      else if (entry.isFile() && isEditable(rel)) {
        const data = fs.readFileSync(full);
        if (data.length > MAX_FILE_BYTES) throw new LiveUiKitError('LIVE_UI_KIT_SOURCE', `${rel} is over ${MAX_FILE_BYTES} bytes`);
        out.push({path: rel, data});
      }
    }
  };
  for (const root of ROOTS) {
    const dir = path.join(appRoot, root);
    if (fs.existsSync(dir)) walk(dir);
  }
  return out.sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0));
}

/** The base's module graph: keys, and each module's dependency keys. */
function readBase(baseDir) {
  const modules = [];
  for (const layer of ['vendor', 'app']) {
    const file = path.join(baseDir, `${layer}.modules.json`);
    if (!fs.existsSync(file)) throw new LiveUiKitError('LIVE_UI_KIT_BASE', `${file} is missing (a build-split-hbc.cjs --out directory)`);
    modules.push(...JSON.parse(fs.readFileSync(file, 'utf8')).modules);
  }
  const byId = new Map(modules.map((m) => [m.id, m.key]));
  const keys = new Set(modules.map((m) => m.key));
  const deps = new Map(modules.map((m) => [m.key, new Set((m.deps || []).map((id) => byId.get(id)).filter(Boolean))]));
  return {keys, deps};
}

// ------------------------------------------------------------------------------------------------ imports

/**
 * Imports of one file: [{specifier, typeOnly, kind}] (TypeScript's parser), `kind` 'import' or 'require'.
 */
function importsOf(text, fileName) {
  const ts = require('typescript');
  const kind = fileName.endsWith('.tsx') || fileName.endsWith('.jsx') || fileName.endsWith('.js') ? ts.ScriptKind.TSX : ts.ScriptKind.TS;
  const source = ts.createSourceFile(fileName, text, ts.ScriptTarget.Latest, true, kind);
  const out = [];
  const visit = (node) => {
    if (ts.isImportDeclaration(node) && ts.isStringLiteral(node.moduleSpecifier)) {
      const clause = node.importClause;
      const typeOnly = Boolean(clause && (clause.isTypeOnly ||
        (!clause.name && clause.namedBindings && ts.isNamedImports(clause.namedBindings) &&
          clause.namedBindings.elements.length > 0 && clause.namedBindings.elements.every((e) => e.isTypeOnly))));
      out.push({specifier: node.moduleSpecifier.text, typeOnly, kind: 'import'});
    } else if (ts.isExportDeclaration(node) && node.moduleSpecifier && ts.isStringLiteral(node.moduleSpecifier)) {
      out.push({specifier: node.moduleSpecifier.text, typeOnly: node.isTypeOnly, kind: 'import'});
    } else if (ts.isCallExpression(node) && node.arguments.length === 1 && ts.isStringLiteralLike(node.arguments[0]) &&
      ((ts.isIdentifier(node.expression) && node.expression.text === 'require') || node.expression.kind === ts.SyntaxKind.ImportKeyword)) {
      out.push({specifier: node.arguments[0].text, typeOnly: false,
        kind: node.expression.kind === ts.SyntaxKind.ImportKeyword ? 'import' : 'require'});
    }
    ts.forEachChild(node, visit);
  };
  visit(source);
  return out;
}

const isRelative = (spec) => spec === '.' || spec === '..' || spec.startsWith('./') || spec.startsWith('../');

/** Candidate path keys for a file prefix, in Metro's order (LiveUiCompiler.candidates). */
function candidates(prefix) {
  const out = [prefix];
  for (const ext of SOURCE_EXTENSIONS) out.push(`${prefix}.${PLATFORM}.${ext}`, `${prefix}.native.${ext}`, `${prefix}.${ext}`);
  for (const ext of SOURCE_EXTENSIONS) out.push(`${prefix}/index.${PLATFORM}.${ext}`, `${prefix}/index.native.${ext}`, `${prefix}/index.${ext}`);
  return out;
}

/** A relative import of `importer` (a path key) → path key, or null. `exists(key)` says whether a module is there. */
function resolveRelative(importer, specifier, exists) {
  const prefix = path.posix.normalize(path.posix.join(path.posix.dirname(importer), specifier)).replace(/\/$/, '');
  for (const key of candidates(prefix)) if (exists(key)) return key;
  return null;
}

/**
 * Node-style `exports` with Metro's conditions for Android: `import` for an import declaration or `import()`,
 * `require` for a `require()` call.
 */
function resolveExports(exportsField, subpath, kind = 'import') {
  const conditions = ['react-native', kind, 'default'];
  const pick = (value) => {
    if (typeof value === 'string') return value;
    if (Array.isArray(value)) { for (const v of value) { const r = pick(v); if (r) return r; } return null; }
    if (value && typeof value === 'object') {
      for (const [k, v] of Object.entries(value)) if (conditions.includes(k)) { const r = pick(v); if (r) return r; }
    }
    return null;
  };
  let map = exportsField;
  if (typeof map === 'string' || Array.isArray(map) || (map && !Object.keys(map).some((k) => k.startsWith('.')))) map = {'.': map};
  const key = subpath ? `./${subpath}` : '.';
  if (map[key] !== undefined) return pick(map[key]);
  for (const [pattern, target] of Object.entries(map)) {
    const star = pattern.indexOf('*');
    if (star < 0) continue;
    const head = pattern.slice(0, star), tail = pattern.slice(star + 1);
    if (key.startsWith(head) && key.endsWith(tail) && key.length >= head.length + tail.length) {
      const resolved = pick(target);
      if (resolved) return resolved.replace('*', key.slice(head.length, key.length - tail.length));
    }
  }
  return null;
}

/** A bare specifier → the path key Metro gives it in this app (package exports, then main fields), or null. */
function resolveBare(specifier, appRoot, exists, kind = 'import') {
  const parts = specifier.split('/');
  const name = specifier.startsWith('@') ? parts.slice(0, 2).join('/') : parts[0];
  const subpath = parts.slice(specifier.startsWith('@') ? 2 : 1).join('/');
  const pkgKey = `node_modules/${name}`;
  let pkg = null;
  try { pkg = JSON.parse(fs.readFileSync(path.join(appRoot, pkgKey, 'package.json'), 'utf8')); } catch { /* not installed */ }
  const tryPath = (rel) => (rel ? resolveRelative(`${pkgKey}/package.json`, `./${rel.replace(/^\.\//, '')}`, exists) : null);
  if (pkg && pkg.exports !== undefined) {
    const target = resolveExports(pkg.exports, subpath, kind);
    const hit = target && exists(path.posix.normalize(`${pkgKey}/${target}`)) ? path.posix.normalize(`${pkgKey}/${target}`) : null;
    if (hit) return hit;
  }
  if (subpath) return tryPath(subpath);
  if (pkg) {
    for (const field of ['react-native', 'browser', 'main']) {
      if (typeof pkg[field] === 'string') { const hit = tryPath(pkg[field]); if (hit) return hit; }
    }
  }
  return tryPath('index');
}

/**
 * The bare-specifier map for the phone: every bare import of every first-party module in the base, plus the JSX
 * runtime, resolved the Metro way and kept only when the base has that module. The phone sees only esbuild's
 * `require()` calls, so one specifier has one key: an import's resolution (Metro's `import` condition) wins over a
 * `require()` of the same specifier.
 */
function buildResolveMap(appRoot, base) {
  const exists = (key) => base.keys.has(key);
  const map = {};
  const viaRequire = new Set();
  const unresolved = [];
  const add = (spec, kind = 'import') => {
    if (isRelative(spec) || spec.startsWith('/')) return;
    if (spec in map && !(kind === 'import' && viaRequire.has(spec))) return;
    const key = resolveBare(spec, appRoot, exists, kind);
    if (!key) { if (!(spec in map)) unresolved.push(spec); return; }
    map[spec] = key;
    if (kind === 'require') viaRequire.add(spec); else viaRequire.delete(spec);
  };
  IMPLICIT_SPECIFIERS.forEach((spec) => add(spec));
  const firstParty = [];
  for (const key of [...base.keys].sort()) {
    if (key.startsWith('node_modules/') || !/\.[cm]?[jt]sx?$/.test(key)) continue;
    const file = path.join(appRoot, key);
    if (!fs.existsSync(file)) continue;
    const imports = importsOf(fs.readFileSync(file, 'utf8'), key);
    firstParty.push({key, imports});
    for (const {specifier, kind} of imports) add(specifier, kind);
  }
  // Same Metro cross-check as checkAgainstMetro, for the bare imports of every first-party module.
  const problems = [];
  for (const {key, imports} of firstParty) {
    const metroDeps = base.deps.get(key) || new Set();
    for (const {specifier, typeOnly} of imports) {
      const picked = map[specifier];
      if (typeOnly || !picked || metroDeps.has(picked)) continue;
      const rival = [...metroDeps].find((k) => packageOf(k) === packageOf(picked) && !Object.values(map).includes(k));
      if (rival) problems.push(`${key}: '${specifier}' resolves to ${picked} here but Metro bundled ${rival}`);
    }
  }
  if (problems.length) throw new LiveUiKitError('LIVE_UI_KIT_RESOLVE', problems.join('; '));
  for (const spec of IMPLICIT_SPECIFIERS) {
    if (!map[spec]) throw new LiveUiKitError('LIVE_UI_KIT_RESOLVE', `${spec} is not in the base; compiled JSX needs it`);
  }
  return {map: Object.fromEntries(Object.entries(map).sort(([a], [b]) => (a < b ? -1 : 1))), unresolved: [...new Set(unresolved)].filter((s) => !(s in map)).sort()};
}

/** Package of a path key under node_modules (`node_modules/@a/b/x.js` → `@a/b`). */
function packageOf(key) {
  const parts = key.split('/');
  if (parts[0] !== 'node_modules') return null;
  return parts[1].startsWith('@') ? `${parts[1]}/${parts[2]}` : parts[1];
}

/**
 * Every value import of every editable file resolves (relative rules, then `resolve`) to a module the base has,
 * and to the one Metro picked when Metro kept the import. Returns {imports, elided}.
 */
function checkAgainstMetro(sources, base, resolveMap) {
  const editable = new Set(sources.map((s) => s.path));
  const exists = (key) => (isEditable(key) ? editable.has(key) : base.keys.has(key));
  let imports = 0;
  const elided = [];
  const problems = [];
  for (const {path: file, data} of sources) {
    if (file.endsWith('.json')) continue;
    const metroDeps = base.deps.get(file) || new Set();
    const picks = [];
    for (const {specifier, typeOnly} of importsOf(data.toString('utf8'), file)) {
      if (typeOnly) continue;
      imports += 1;
      const key = isRelative(specifier) ? resolveRelative(file, specifier, exists) : resolveMap[specifier] || null;
      if (!key) { problems.push(`${file}: cannot resolve '${specifier}'`); continue; }
      picks.push({specifier, key});
    }
    const matched = new Set(picks.map((p) => p.key).filter((k) => metroDeps.has(k)));
    const unmatched = [...metroDeps].filter((k) => !matched.has(k));
    for (const {specifier, key} of picks) {
      if (metroDeps.has(key)) continue;
      // Metro kept no dependency for this import (only used as a type): fine, unless Metro resolved the same
      // import to another file, which shows as an unmatched dependency of the same package or path.
      const pkg = packageOf(key);
      const stem = (k) => k.replace(/\.[^./]+$/, '').replace(/\.(android|native)$/, '').replace(/\/index$/, '');
      const rival = unmatched.find((k) => (pkg ? packageOf(k) === pkg : stem(k) === stem(key)));
      if (rival) problems.push(`${file}: '${specifier}' resolves to ${key} here but Metro bundled ${rival}`);
      else elided.push(`${file}: ${specifier}`);
    }
  }
  if (problems.length) throw new LiveUiKitError('LIVE_UI_KIT_RESOLVE', problems.join('; '));
  return {imports, elided};
}

// ------------------------------------------------------------------------------------------------ esbuild

/** `package/bin/esbuild` out of the npm tarball (ustar, gzip). */
function extractFromTarball(tgz, wanted) {
  const tar = zlib.gunzipSync(tgz);
  for (let at = 0; at + 512 <= tar.length;) {
    const header = tar.subarray(at, at + 512);
    if (header.every((b) => b === 0)) break;
    const name = header.subarray(0, 100).toString('utf8').replace(/\0.*$/s, '');
    const prefix = header.subarray(345, 500).toString('utf8').replace(/\0.*$/s, '');
    const size = parseInt(header.subarray(124, 136).toString('utf8').replace(/\0.*$/s, '').trim() || '0', 8);
    const full = prefix ? `${prefix}/${name}` : name;
    if (full === wanted) return Buffer.from(tar.subarray(at + 512, at + 512 + size));
    at += 512 + Math.ceil(size / 512) * 512;
  }
  throw new LiveUiKitError('LIVE_UI_KIT_ESBUILD', `${wanted} not in the tarball`);
}

function checkEsbuild(data, pin = ESBUILD) {
  const digest = sha256(data);
  if (digest !== pin.sha256) {
    throw new LiveUiKitError('LIVE_UI_KIT_ESBUILD', `esbuild sha256 ${digest} is not the pinned ${pin.platform} ${pin.version} (${pin.sha256})`);
  }
  return data;
}

/** The pinned esbuild for the phone: --esbuild FILE, else a checked download cached in ~/.cache/haipro-liveui. */
async function loadEsbuild(file, {cacheDir = path.join(os.homedir(), '.cache', 'haipro-liveui'), fetchImpl = globalThis.fetch, pin = ESBUILD} = {}) {
  if (file) return checkEsbuild(fs.readFileSync(file), pin);
  const cached = path.join(cacheDir, `esbuild-${pin.platform}-${pin.version}`);
  if (fs.existsSync(cached)) {
    const data = fs.readFileSync(cached);
    if (sha256(data) === pin.sha256) return data;
  }
  const response = await fetchImpl(pin.tarball);
  if (!response.ok) throw new LiveUiKitError('LIVE_UI_KIT_ESBUILD', `download ${pin.tarball}: HTTP ${response.status}`);
  const tgz = Buffer.from(await response.arrayBuffer());
  const integrity = `sha512-${crypto.createHash('sha512').update(tgz).digest('base64')}`;
  if (integrity !== pin.integrity) throw new LiveUiKitError('LIVE_UI_KIT_ESBUILD', `tarball integrity ${integrity} is not ${pin.integrity}`);
  const data = checkEsbuild(extractFromTarball(tgz, 'package/bin/esbuild'), pin);
  fs.mkdirSync(cacheDir, {recursive: true});
  fs.writeFileSync(`${cached}.part`, data, {mode: 0o755});
  fs.renameSync(`${cached}.part`, cached);
  return data;
}

// ------------------------------------------------------------------------------------------------ kit

/**
 * The kit's files as [[name, data]] (liveui-kit.json first) plus a summary. `esbuild` is the binary's bytes,
 * already checked against `pin`.
 */
function buildKit({baseDir, buildId, appRoot = APP_ROOT, esbuild, pin = ESBUILD, generatedAtMs = Date.now()}) {
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(buildId || '')) throw new LiveUiKitError('LIVE_UI_KIT_ARG', `bad --build-id ${buildId}`);
  const base = readBase(baseDir);
  const all = collectSources(appRoot);
  const sources = all.filter((s) => base.keys.has(s.path));
  const notInBase = all.filter((s) => !base.keys.has(s.path)).map((s) => s.path);
  const editable = new Set(sources.map((s) => s.path));
  const missing = [...base.keys].filter((k) => isEditable(k) && !editable.has(k)).sort();
  if (missing.length) {
    throw new LiveUiKitError('LIVE_UI_KIT_DRIFT', `the checkout is not the source of base ${buildId}: missing ${missing.join(', ')}`);
  }
  const resolve = buildResolveMap(appRoot, base);
  const check = checkAgainstMetro(sources, base, resolve.map);
  const manifest = {
    schema: KIT_SCHEMA,
    baseBuildId: buildId,
    roots: ROOTS,
    compile: COMPILE,
    esbuild: {version: pin.version, platform: pin.platform, sha256: pin.sha256, size: esbuild.length},
    files: sources.map((s) => ({path: s.path, sha256: sha256(s.data), size: s.data.length})),
    resolve: resolve.map,
    generatedAtMs,
  };
  const files = [['liveui-kit.json', Buffer.from(`${JSON.stringify(manifest, null, 2)}\n`)], ['bin/esbuild', esbuild],
    ...sources.map((s) => [s.path, s.data])];
  return {files, summary: {baseBuildId: buildId, files: sources.length, resolve: Object.keys(resolve.map).length,
    unresolvedBare: resolve.unresolved, imports: check.imports, elided: check.elided.length, notInBase, esbuild: manifest.esbuild}};
}

function writeKit(outDir, files) {
  fs.rmSync(outDir, {recursive: true, force: true});
  for (const [name, data] of files) {
    const target = path.join(outDir, name);
    fs.mkdirSync(path.dirname(target), {recursive: true});
    fs.writeFileSync(target, data, {mode: name === 'bin/esbuild' ? 0o755 : 0o644});
  }
}

function parseArgs(argv) {
  const args = {base: null, buildId: null, out: null, zip: null, esbuild: null, generatedAtMs: null};
  for (let i = 0; i < argv.length; i += 1) {
    const flag = argv[i];
    const value = argv[i + 1];
    if (value === undefined) throw new LiveUiKitError('LIVE_UI_KIT_ARG', `${flag} needs a value`);
    if (flag === '--base') args.base = value;
    else if (flag === '--build-id') args.buildId = value;
    else if (flag === '--out') args.out = value;
    else if (flag === '--zip') args.zip = value;
    else if (flag === '--esbuild') args.esbuild = value;
    else if (flag === '--generated-at-ms') args.generatedAtMs = Number(value);
    else throw new LiveUiKitError('LIVE_UI_KIT_ARG', `unknown argument ${flag}`);
    i += 1;
  }
  if (!args.base || !args.buildId || !args.out) throw new LiveUiKitError('LIVE_UI_KIT_ARG', '--base, --build-id and --out are required');
  return args;
}

async function main(argv) {
  const args = parseArgs(argv);
  const esbuild = await loadEsbuild(args.esbuild);
  const {files, summary} = buildKit({baseDir: path.resolve(args.base), buildId: args.buildId, esbuild,
    generatedAtMs: args.generatedAtMs ?? Date.now()});
  writeKit(path.resolve(args.out), files);
  if (args.zip) fs.writeFileSync(path.resolve(args.zip), zipFiles(files));
  process.stdout.write(`${JSON.stringify({...summary, out: path.resolve(args.out), zip: args.zip ? path.resolve(args.zip) : null})}\n`);
}

if (require.main === module) {
  main(process.argv.slice(2)).catch((error) => {
    process.stderr.write(`${error.message}\n`);
    process.exit(1);
  });
}

module.exports = {
  COMPILE, EDITABLE_EXTENSIONS, ESBUILD, KIT_SCHEMA, LiveUiKitError, ROOTS, SOURCE_EXTENSIONS, buildKit, buildResolveMap,
  candidates, checkAgainstMetro, checkEsbuild, collectSources, extractFromTarball, importsOf, isEditable, loadEsbuild,
  parseArgs, readBase, resolveBare, resolveExports, resolveRelative,
};

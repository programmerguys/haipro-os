'use strict';
/**
 * Dev-only dual-track Metro Babel transformer (docs/HOT_RELOAD_EXECUTION_CONTRACT.md, M1.2).
 *
 * Metro keeps its dependency graph, HMR protocol and the Expo transform worker; only the per-file
 * `babelTransformerPath` step changes.
 *
 * - Rust track (@swc/core): one native pass strips TypeScript, compiles JSX (automatic runtime),
 *   inserts React Refresh registrations and lowers block scoping, which Expo's Hermes V1 preset also
 *   lowers (the bundled hermesc compiles `let`/`const` without -Xes6-block-scoping, so loop closures
 *   would share one binding). The output is parsed into a Babel AST, its locations are remapped onto
 *   the original source, and the metadata Metro asks for (function map, import locations, CommonJS
 *   export detection) is filled in.
 * - Babel track: the stock `@expo/metro-config` transformer, exactly what Metro ran before.
 *
 * A file takes the Rust track only when it is first-party app source in a native dev bundle and uses
 * nothing that only an Expo/Babel plugin rewrites (see BABEL_ONLY_FEATURES). Everything else, and any
 * Rust-track error, goes to Babel, which also reports real syntax errors. Production bundles always use
 * Babel. `HAIPRO_FAST_TRANSFORM=0` turns the Rust track off.
 */
const fs = require('node:fs');
const path = require('node:path');
const {threadId} = require('node:worker_threads');

const APP_ROOT = path.resolve(__dirname, '..');
const ROUTING_VERSION = '1';
const resolveFromApp = id => require.resolve(id, {paths: [APP_ROOT]});
const UPSTREAM_PATH = resolveFromApp('@expo/metro-config/build/babel-transformer');
const FAST_EXTENSIONS = new Map([['.ts', 'ts'], ['.tsx', 'tsx'], ['.js', 'jsx'], ['.jsx', 'jsx']]);
const DEFAULT_SOURCE_DIRS = ['src', 'app'];

/**
 * Source features that an Expo/Babel plugin rewrites in a native dev bundle, or that the two tracks
 * would treat differently. A match sends the file to Babel. Mirrors babel-preset-expo 58
 * (configs/expo.js, configs/hermes-v1.js, configs/typescript.js) and the worklets plugin, and errs
 * towards falling back: a false positive only costs speed.
 */
const BABEL_ONLY_FEATURES = [
  ['flow', /@flow\b|@noflow\b/],
  ['worklet', /['"]worklet['"]/],
  ['reanimated', /react-native-(?:reanimated|worklets|gesture-handler)|\b(?:useAnimated\w*|useDerivedValue|useFrameCallback|useScrollViewOffset|useSharedValue|useWorklet\w*|withTiming|withSpring|withDecay|withRepeat|withSequence|withDelay|withClamp|runOnUI|runOnJS|runOnRuntime|scheduleOnUI|scheduleOnRN|createWorklet\w*|makeShareable\w*)\b|\bGesture\s*\./],
  ['define-inline', /\bprocess\s*\.\s*env\b/],
  ['import-meta', /\bimport\s*\.\s*meta\b/],
  ['directive', /^\s*['"]use (?:client|server|dom|memo|no memo)['"]/m],
  ['codegen', /\b(?:codegenNativeComponent|codegenNativeCommands|TurboModuleRegistry)\b/],
  ['decorator', /^\s*@[A-Za-z_$]/m],
  ['class-static-block', /\bstatic\s*\{/],
  ['async-generator', /\basync\s*\*|\basync\s+function\s*\*|\bfor\s+await\b/],
  ['async-arrow-rest', /\basync\s*\([^)]*\.\.\./],
  ['restricted-import', /['"](?:server-only|client-only)['"]/],
  ['deep-rn-import', /['"]react-native\/(?:Libraries|src)\//],
  ['router-server-export', /\bexport\s+(?:async\s+)?(?:function|const|let|var)\s+(?:loader|generateMetadata|generateStaticParams)\b/],
  // TypeScript forms where SWC and @babel/plugin-transform-typescript disagree (Babel rejects `declare` fields).
  ['ts-special', /\bdeclare\s|\bconst\s+enum\b|\bnamespace\s+[\w$.]+\s*\{|\bmodule\s+[\w$.]+\s*\{|\bimport\s+[\w$]+\s*=|\bexport\s*=|\bexport\s+as\s+namespace\b/],
  ['jsx-pragma', /@jsx(?:ImportSource|Runtime|Frag)?\b/],
];

let upstream = null;
let rust = null;
let rustUnavailable = null;
const stats = {rust: 0, babel: 0, fallback: 0, rustMs: 0, babelMs: 0, reasons: Object.create(null)};
let burst = {rust: 0, babel: 0, rustMs: 0, babelMs: 0};
let flushTimer = null;

function getUpstream() {
  upstream ??= require(UPSTREAM_PATH);
  return upstream;
}

function fastTransformEnabled(env = process.env) {
  return env.HAIPRO_FAST_TRANSFORM !== '0';
}

function sourceDirs(projectRoot, env = process.env) {
  const configured = env.HAIPRO_FAST_TRANSFORM_DIRS?.split(',').map(dir => dir.trim()).filter(Boolean);
  return (configured?.length ? configured : DEFAULT_SOURCE_DIRS).map(dir => path.resolve(projectRoot, dir) + path.sep);
}

const truthy = value => value === true || value === 'true';

/** Decide the track for one file. Pure apart from reading `env`; exported for tests. */
function routeFile({filename, src, options}, env = process.env) {
  const babelTrack = reason => ({track: 'babel', reason});
  if (!fastTransformEnabled(env)) return babelTrack('disabled');
  if (options?.dev !== true) return babelTrack('production');
  const custom = options.customTransformOptions ?? {};
  if (options.platform === 'web' || custom.environment != null || custom.dom != null) return babelTrack('non-native-target');
  if (options.type === 'script') return babelTrack('script');
  // Expo leaves ESM to Metro's import/export plugin only in this mode; otherwise Babel must emit CommonJS.
  if (options.experimentalImportSupport !== true) return babelTrack('commonjs-required');
  if (truthy(custom.reactCompiler) || truthy(custom.optimize) || truthy(custom.isLoaderBundle)) return babelTrack('custom-transform');
  if (typeof filename !== 'string' || /(?:^|[/\\])node_modules[/\\]/.test(filename)) return babelTrack('node_modules');
  const lang = FAST_EXTENSIONS.get(path.extname(filename));
  if (!lang || filename.endsWith('.d.ts')) return babelTrack('extension');
  const projectRoot = options.projectRoot ?? APP_ROOT;
  const absolute = path.resolve(projectRoot, filename);
  if (!sourceDirs(projectRoot, env).some(dir => absolute.startsWith(dir))) return babelTrack('outside-app-source');
  if (typeof src !== 'string') return babelTrack('no-source');
  for (const [reason, pattern] of BABEL_ONLY_FEATURES) {
    if (pattern.test(src)) return babelTrack(reason);
  }
  return {track: 'rust', reason: 'app-source', lang};
}

function loadRustTrack() {
  if (rust) return rust;
  if (rustUnavailable) throw rustUnavailable;
  try {
    const expoPreset = path.dirname(resolveFromApp('babel-preset-expo/package.json'));
    const expoMetro = path.dirname(resolveFromApp('@expo/metro/package.json'));
    rust = {
      swc: require(resolveFromApp('@swc/core')),
      babel: require(resolveFromApp('@babel/core')),
      parser: require(resolveFromApp('@babel/parser')),
      traceMapping: require(require.resolve('@jridgewell/trace-mapping', {paths: [expoPreset, APP_ROOT]})),
      detectDynamicExports: require(path.join(expoPreset, 'build/plugins/detect-dynamic-exports')).detectDynamicExports,
      // The same copies Expo's transform worker loads (see transformJSWithBabelFallback).
      generateFunctionMap: require(require.resolve('metro-source-map', {paths: [expoMetro, APP_ROOT]})).generateFunctionMap,
      locToKey: require(require.resolve('metro/private/ModuleGraph/worker/importLocationsPlugin', {paths: [expoMetro, APP_ROOT]})).locToKey,
    };
    return rust;
  } catch (error) {
    // A missing native binding (unsupported host, --omit=optional) must not retry for every file.
    rustUnavailable = Object.assign(new Error(`Rust track unavailable: ${error.message}`), {code: 'HAIPRO_RUST_UNAVAILABLE'});
    throw rustUnavailable;
  }
}

function swcOptions(filename, lang) {
  const typescript = lang === 'ts' || lang === 'tsx';
  return {
    filename,
    swcrc: false,
    configFile: false,
    isModule: true,
    sourceMaps: true,
    inputSourceMap: false,
    jsc: {
      parser: typescript ? {syntax: 'typescript', tsx: lang === 'tsx'} : {syntax: 'ecmascript', jsx: true},
      transform: {
        // SWC only emits React Refresh registrations in development mode, which also selects React's dev
        // JSX runtime (`jsxDEV` from react/jsx-dev-runtime, with source locations) where babel-preset-expo
        // uses plain `jsx()`. Both are React's own dev-bundle entry points.
        react: {runtime: 'automatic', importSource: 'react', development: true, refresh: true},
        // @babel/plugin-transform-typescript 7: type-only fields dropped, parameter properties assigned in the constructor.
        useDefineForClassFields: false,
      },
    },
    // Only block scoping is lowered; every other modern feature passes through as on the Babel track.
    env: {targets: {chrome: '200'}, include: ['transform-block-scoping']},
  };
}

const SKIPPED_AST_KEYS = new Set(['loc', 'start', 'end', 'extra', 'range', 'leadingComments', 'trailingComments', 'innerComments', 'comments', 'tokens']);

/**
 * Point every AST location back at the original source. The emitted map has segments for tokens, not
 * for every node edge, so a position with no segment on its line takes the next segment, then the
 * parent's location: Metro's function map and code frames need a location on every source node.
 */
function remapLocations(ast, map, src, traceMapping) {
  const lines = src.split('\n');
  const whole = {start: {line: 1, column: 0, index: 0}, end: {line: lines.length, column: lines.at(-1).length, index: src.length}};
  const tracer = new traceMapping.TraceMap(map);
  // @babel/parser shares Position objects between nodes, so results are cached by identity, never mutated in place.
  const cache = new Map();
  const original = position => {
    let mapped = cache.get(position);
    if (mapped !== undefined) return mapped;
    const needle = {line: position.line, column: position.column, bias: traceMapping.GREATEST_LOWER_BOUND};
    let hit = traceMapping.originalPositionFor(tracer, needle);
    if (hit.line == null) {
      needle.bias = traceMapping.LEAST_UPPER_BOUND;
      hit = traceMapping.originalPositionFor(tracer, needle);
    }
    mapped = hit.line == null ? null : {line: hit.line, column: hit.column, index: position.index};
    cache.set(position, mapped);
    return mapped;
  };
  const before = (a, b) => a.line < b.line || (a.line === b.line && a.column < b.column);
  ast.loc = {...ast.loc, ...whole};
  ast.program.loc = {...ast.program.loc, ...whole};
  const stack = [ast.program.body, ast.program.directives];
  const parents = [ast.program.loc, ast.program.loc];
  while (stack.length) {
    const node = stack.pop();
    const parentLoc = parents.pop();
    if (Array.isArray(node)) {
      for (let i = 0; i < node.length; i++) {
        const child = node[i];
        if (child && typeof child === 'object') {
          stack.push(child);
          parents.push(parentLoc);
        }
      }
      continue;
    }
    let loc = parentLoc;
    if (node.loc && typeof node.type === 'string') {
      const start = original(node.loc.start) ?? parentLoc.start;
      const end = original(node.loc.end) ?? parentLoc.end;
      loc = {start, end: before(end, start) ? start : end, filename: node.loc.filename, identifierName: node.loc.identifierName};
      node.loc = loc;
    }
    for (const key in node) {
      if (SKIPPED_AST_KEYS.has(key)) continue;
      const value = node[key];
      if (value && typeof value === 'object') {
        stack.push(value);
        parents.push(loc);
      }
    }
  }
}

/** metro/private/ModuleGraph/worker/importLocationsPlugin without a Babel traversal: imports are top level. */
function importDeclarationLocs(ast, locToKey) {
  const locs = new Set();
  for (const node of ast.program.body) {
    const isImport = node.type === 'ImportDeclaration' && node.importKind !== 'type';
    const isReexport = (node.type === 'ExportNamedDeclaration' || node.type === 'ExportAllDeclaration') &&
      node.source != null && node.exportKind !== 'type';
    if ((isImport || isReexport) && node.loc != null) locs.add(locToKey(node.loc));
  }
  return locs;
}

function pluginName(plugin) {
  const fn = Array.isArray(plugin) ? plugin[0] : plugin;
  return typeof fn === 'function' ? fn.name : '';
}

function transformWithRust({filename, src, options, plugins = []}, lang) {
  const loaded = loadRustTrack();
  let output;
  try {
    output = loaded.swc.transformSync(src, swcOptions(filename, lang));
  } catch (error) {
    throw Object.assign(new Error(`swc: ${error?.message ?? error}`), {code: 'HAIPRO_RUST_PARSE'});
  }
  const ast = loaded.parser.parse(output.code, {sourceType: 'module', sourceFilename: filename});
  remapLocations(ast, JSON.parse(output.map), src, loaded.traceMapping);

  // Metro passes its metadata collectors as Babel plugins; the two known ones run without a Babel pass.
  const metro = {};
  const generic = [];
  for (const plugin of plugins) {
    const name = pluginName(plugin);
    if (name === 'functionMapBabelPlugin') metro.functionMap = loaded.generateFunctionMap(ast, {filename});
    else if (name === 'importLocationsPlugin') metro.unstable_importDeclarationLocs = importDeclarationLocs(ast, loaded.locToKey);
    else generic.push(plugin);
  }
  // Expo's detect-dynamic-exports only flags `module.exports` / `exports` writes; skip its traversal when neither appears.
  const mayHaveCjsExports = /\bexports\b/.test(src);
  let metadata = {hasCjsExports: false};
  let finalAst = ast;
  if (mayHaveCjsExports || generic.length) {
    const pass = loaded.babel.transformFromAstSync(ast, output.code, {
      ast: true, code: false, babelrc: false, configFile: false, cloneInputAst: false, sourceType: 'module', filename,
      cwd: options?.projectRoot ?? APP_ROOT,
      plugins: [...generic, ...(mayHaveCjsExports ? [loaded.detectDynamicExports] : [])],
    });
    if (!pass?.ast) throw new Error('Babel metadata pass returned no AST');
    finalAst = pass.ast;
    metadata = {...pass.metadata, hasCjsExports: Boolean(pass.metadata?.hasCjsExports)};
  }
  metadata.metro = {...metadata.metro, ...metro};
  return {ast: finalAst, metadata};
}

function statsEnabled(env = process.env) {
  return env.HAIPRO_FAST_TRANSFORM_STATS !== '0';
}

function formatStats(current = stats, recent = burst) {
  const total = current.rust + current.babel;
  const pct = total ? Math.round((current.rust / total) * 100) : 0;
  const avg = (ms, n) => (n ? (ms / n).toFixed(2) : '-');
  const top = Object.entries(current.reasons).sort((a, b) => b[1] - a[1]).slice(0, 4).map(([k, v]) => `${k}=${v}`).join(' ');
  return `[haipro-fast-transform] pid=${process.pid} tid=${threadId} burst: rust ${recent.rust}/${recent.rust + recent.babel} ` +
    `avg rust ${avg(recent.rustMs, recent.rust)}ms babel ${avg(recent.babelMs, recent.babel)}ms | total: rust ${current.rust}/${total} (${pct}%) ` +
    `avg rust ${avg(current.rustMs, current.rust)}ms babel ${avg(current.babelMs, current.babel)}ms fallback ${current.fallback}` +
    (top ? ` | babel reasons ${top}` : '');
}

function record(track, ms, reason) {
  stats[track] += 1;
  stats[`${track}Ms`] += ms;
  burst[track] += 1;
  burst[`${track}Ms`] += ms;
  if (track === 'babel') stats.reasons[reason] = (stats.reasons[reason] ?? 0) + 1;
  if (!statsEnabled() || flushTimer) return;
  // One line per burst of work (an HMR edit, the initial bundle), not one per file.
  flushTimer = setTimeout(() => {
    flushTimer = null;
    console.log(formatStats());
    burst = {rust: 0, babel: 0, rustMs: 0, babelMs: 0};
  }, 1000);
  flushTimer.unref?.();
}

const FALLBACK_REASONS = {HAIPRO_RUST_PARSE: 'rust-parse-error', HAIPRO_RUST_UNAVAILABLE: 'rust-unavailable'};

function transform(args) {
  let decision = routeFile(args);
  if (decision.track === 'rust') {
    const started = performance.now();
    try {
      const result = transformWithRust(args, decision.lang);
      record('rust', performance.now() - started, decision.reason);
      return result;
    } catch (error) {
      stats.fallback += 1;
      decision = {track: 'babel', reason: FALLBACK_REASONS[error?.code] ?? 'rust-error'};
      if (process.env.HAIPRO_FAST_TRANSFORM_DEBUG === '1') console.warn(`[haipro-fast-transform] ${args.filename}: ${error?.message ?? error}`);
    }
  }
  const started = performance.now();
  const result = getUpstream().transform(args);
  record('babel', performance.now() - started, decision.reason);
  return result;
}

function swcVersion() {
  try {
    return JSON.parse(fs.readFileSync(resolveFromApp('@swc/core/package.json'), 'utf8')).version;
  } catch {
    return 'missing';
  }
}

/** Metro already hashes this file; add the inputs that change routing or output without editing it. */
function getCacheKey(options) {
  const upstreamKey = getUpstream().getCacheKey?.(options) ?? '';
  return [upstreamKey, 'haipro-fast', ROUTING_VERSION, swcVersion(), fastTransformEnabled() ? 'on' : 'off',
    process.env.HAIPRO_FAST_TRANSFORM_DIRS ?? ''].join('|');
}

/** Test hook: clear the cached Rust-track load result and the counters. */
function resetForTests(overrides = {}) {
  rust = overrides.rust ?? null;
  rustUnavailable = null;
  Object.assign(stats, {rust: 0, babel: 0, fallback: 0, rustMs: 0, babelMs: 0, reasons: Object.create(null)});
  burst = {rust: 0, babel: 0, rustMs: 0, babelMs: 0};
}

module.exports = {
  transform,
  getCacheKey,
  routeFile,
  transformWithRust,
  formatStats,
  stats,
  resetForTests,
  loadRustTrack,
  BABEL_ONLY_FEATURES,
  UPSTREAM_PATH,
};

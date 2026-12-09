'use strict';
/**
 * Two-layer static split of the production JS bundle (docs/HOT_RELOAD_EXECUTION_CONTRACT.md, M1.3).
 *
 *   vendor  Metro prelude + polyfills + every module under node_modules (React, React Native,
 *           Reanimated, Expo, ...). Defines modules only, runs nothing. Changes only when a
 *           dependency or the set of third-party modules the app reaches changes.
 *   app     first-party modules (src/, app/, index.ts, the design-system watch folder, expo-router's
 *           require.context module) + the run-before-main / main-module `__r` calls.
 *
 * Both layers are serialised from the *same* Metro graph, one layer per `expo export:embed` run,
 * selected by HAIPRO_SPLIT_LAYER=vendor|app (metro.config.js). Loaded in that order into one Hermes
 * runtime, the app layer's `__d`/`__r` calls land in the registry the vendor layer's prelude created.
 *
 * Module ids must agree across the two runs *and* across releases (so an unchanged vendor stays
 * byte-identical and the app delta stays small), so Metro's sequential numbering is replaced by a
 * location-independent hash of the module's path, segmented by layer so a vendor id can never equal an
 * app id. Collisions inside a segment are resolved by deterministic re-hashing and reported; the
 * build manifest records every id so the publisher can prove the two layers agree.
 * Without HAIPRO_SPLIT_LAYER nothing here is installed and the APK bundle is built exactly as before.
 *
 * Overlay (LSM memtable, W2 PR-1): every manifest row also carries a content hash of the module as Metro
 * serialises it (transformed code + dependency ids), and each manifest the digest of the whole vendor side
 * of the graph. With HAIPRO_SPLIT_OVERLAY_BASE (the base build's app.modules.json) the app run additionally
 * serialises *only* the app modules whose hash differs from the base (or that are new) into
 * HAIPRO_SPLIT_OVERLAY_OUT: `__d` calls and nothing else. Loaded between vendor and the base's app layer,
 * those definitions win because Metro's production `define` ignores a second definition of an id
 * (metro-runtime require.js: `if (modules.has(moduleId)) return`), and the base app layer still runs the
 * entry. overlayCheck proves the result links exactly like a full rebuild would.
 */
const {Buffer} = require('buffer');
const crypto = require('crypto');
const path = require('path');

const LAYERS = ['vendor', 'app'];
const SEGMENT_BITS = 30;
const SEGMENT_MASK = (1 << SEGMENT_BITS) - 1; // 0x3fffffff
const LAYER_BASE = {vendor: 0, app: 1 << SEGMENT_BITS}; // vendor [0, 2^30), app [2^30, 2^31)
const NODE_MODULES = '/node_modules/';

function toPosix(file) {
  return file.split(path.sep).join('/');
}

/**
 * The location-independent key a module id is derived from: `node_modules/<pkg>/<file>` for third-party
 * modules (whatever checkout, worktree or symlinked node_modules they resolve through), the
 * project-relative posix path for first-party files, and the raw name for virtual modules
 * (`__prelude__`, `require-…`, `\0…`).
 */
function moduleKey(modulePath, projectRoot) {
  if (typeof modulePath !== 'string' || modulePath === '') return 'MODULE_NOT_FOUND';
  const posix = toPosix(modulePath);
  const nm = posix.indexOf(NODE_MODULES);
  if (nm >= 0) return 'node_modules/' + posix.slice(nm + NODE_MODULES.length);
  if (!path.isAbsolute(modulePath)) return posix;
  return toPosix(path.relative(projectRoot, modulePath));
}

/**
 * Which layer a module path belongs to: node_modules and bundler-generated `\0…` virtual modules (Expo's
 * shims for React Native internals) are vendor, everything else is first-party app code. Virtual Metro
 * *scripts* (prelude, polyfills, run statements) are classified by layerOfModule.
 */
function layerOfPath(modulePath) {
  if (typeof modulePath !== 'string') return 'app';
  return modulePath.startsWith('\0') || toPosix(modulePath).includes(NODE_MODULES) ? 'vendor' : 'app';
}

/** FNV-1a 32-bit over UTF-8 bytes: tiny, dependency-free, identical in every Node version. */
function fnv1a32(text) {
  let hash = 0x811c9dc5;
  for (const byte of Buffer.from(text, 'utf8')) {
    hash ^= byte;
    hash = Math.imul(hash, 0x01000193) >>> 0;
  }
  return hash >>> 0;
}

/**
 * Metro `createModuleIdFactory` replacement. Returns `(modulePath) => id` with
 * id = LAYER_BASE[layer] + (fnv1a32(key [+ '#n']) & 0x3fffffff). Same path → same id in every build;
 * a collision inside a segment re-hashes the later path with '#1', '#2', … (deterministic for a given
 * graph) and is recorded in `collisions` so the build can report it.
 */
function createStableModuleIdFactory(projectRoot, {onCollision} = {}) {
  return () => {
    const byPath = new Map();
    const byId = new Map();
    const factory = (modulePath) => {
      const known = byPath.get(modulePath);
      if (known !== undefined) return known;
      const key = moduleKey(modulePath, projectRoot);
      const base = LAYER_BASE[layerOfPath(modulePath)];
      let id;
      for (let salt = 0; ; salt += 1) {
        id = base + (fnv1a32(salt === 0 ? key : `${key}#${salt}`) & SEGMENT_MASK);
        const owner = byId.get(id);
        if (owner === undefined || owner === key) break;
        if (onCollision) onCollision({id, key, owner, salt});
        if (salt > 64) throw new Error(`split-bundle: cannot place ${key}`);
      }
      byPath.set(modulePath, id);
      byId.set(id, key);
      return id;
    };
    return factory;
  };
}

/** Content hash of one module as the serializer will emit it: its transformed output + resolved dep ids. */
function moduleHash(module, deps) {
  const hash = crypto.createHash('sha256');
  for (const out of module.output || []) {
    hash.update(String(out.type || ''));
    hash.update('\0');
    hash.update(String((out.data && out.data.code) || ''));
    hash.update('\0');
  }
  hash.update(JSON.stringify(deps || []));
  return hash.digest('hex').slice(0, 32);
}

/**
 * Digest of the vendor side of a graph (prelude, polyfills, every vendor module: key, id, hash). Equal
 * digests mean the vendor layer serialises to the same bytes, so an overlay build never has to export it.
 */
function vendorDigest(rows) {
  const hash = crypto.createHash('sha256');
  for (const row of [...rows].sort((a, b) => (a.key < b.key ? -1 : a.key > b.key ? 1 : 0))) {
    hash.update(`${row.key}\0${row.id === null || row.id === undefined ? '' : row.id}\0${row.hash}\n`);
  }
  return hash.digest('hex');
}

function isVirtualScript(module) {
  const type = module.output && module.output[0] && module.output[0].type;
  return typeof type === 'string' && type.startsWith('js/script');
}

/**
 * `vendor` or `app` for one module as Metro hands it to the serializer: the prelude and polyfills
 * (`js/script`, `js/script/virtual` named `__prelude__`) go to vendor; the appended run statements
 * (`require-…`, `source-url`, `source-map`) to app; real modules by path.
 */
function layerOfModule(module) {
  if (isVirtualScript(module)) {
    const name = String(module.path);
    return name.startsWith('require-') || name === 'source-url' || name === 'source-map' ? 'app' : 'vendor';
  }
  return layerOfPath(module.path);
}

/**
 * Wraps the configured serializer (Expo's) so it emits only [layer]'s modules. The vendor layer keeps
 * the prelude/polyfills and runs nothing; the app layer drops them and keeps the `__r` calls.
 */
function wrapSerializer(serializer, layer, {onModules, overlay, keyOf = (p) => p} = {}) {
  if (!LAYERS.includes(layer)) throw new Error(`HAIPRO_SPLIT_LAYER must be vendor or app, got ${layer}`);
  if (typeof serializer !== 'function') throw new Error('split-bundle: no serializer to wrap');
  if (overlay && layer !== 'app') throw new Error('split-bundle: an overlay is built from the app layer only');
  return async (entryPoint, preModules, graph, options) => {
    const baseFilter = options.processModuleFilter || (() => true);
    const keep = (module) => baseFilter(module) && layerOfModule(module) === layer;
    const layered = {
      ...options,
      processModuleFilter: keep,
      runModule: layer === 'app' ? options.runModule : false,
      runBeforeMainModule: layer === 'app' ? options.runBeforeMainModule : [],
    };
    const describe = (m) => {
      const virtual = isVirtualScript(m);
      const deps = virtual ? [] : [...(m.dependencies ? m.dependencies.values() : [])]
        .filter((d) => typeof d.absolutePath === 'string' && graph.dependencies.has(d.absolutePath))
        .map((d) => options.createModuleId(d.absolutePath));
      return {module: m, path: m.path, layer: layerOfModule(m), id: virtual ? null : options.createModuleId(m.path), deps, hash: moduleHash(m, deps)};
    };
    const all = [...preModules, ...graph.dependencies.values()].filter(baseFilter).map(describe);
    const own = all.filter((m) => m.layer === layer);
    const run = layer === 'app' && options.runModule
      ? [...options.runBeforeMainModule.filter((p) => graph.dependencies.has(p)), entryPoint].map((p) => options.createModuleId(p))
      : [];
    const digest = vendorDigest(all.filter((m) => m.layer === 'vendor').map((m) => ({key: keyOf(m.path), id: m.id, hash: m.hash})));
    let overlayKeys = null;
    if (overlay) {
      // Only modules whose content (or dependency ids) differ from the base, or that the base lacks.
      const changed = new Set(own.filter((m) => m.id !== null && overlay.isChanged(m.path, m.hash)).map((m) => m.module));
      overlayKeys = [...changed].map((m) => m.path);
      const result = await serializer(entryPoint, [], graph, {
        ...options,
        processModuleFilter: (m) => baseFilter(m) && changed.has(m),
        runModule: false,
        runBeforeMainModule: [],
      });
      overlay.write(serializedCode(result), {count: changed.size});
    }
    if (onModules) {
      onModules(own.map(({path: p, layer: l, id, deps, hash}) => ({path: p, layer: l, id, deps, hash})), {run, vendorDigest: digest, overlay: overlayKeys});
    }
    return serializer(entryPoint, layer === 'app' ? [] : preModules, graph, layered);
  };
}

/**
 * The bundle text out of a serializer result: a code string, `{code}`, or Expo's static-output artifact
 * list (`{artifacts: [{type: 'js', source}]}`, possibly as a JSON string), which is what `expo export:embed`
 * hands its serializer for Hermes builds.
 */
function serializedCode(result) {
  let value = result;
  if (typeof value === 'string' && value.startsWith('{"artifacts"')) {
    try { value = JSON.parse(value); } catch { return result; }
  }
  if (typeof value === 'string') return value;
  if (value && typeof value.code === 'string') return value.code;
  if (value && Array.isArray(value.artifacts)) {
    const js = value.artifacts.filter((a) => a && a.type === 'js' && typeof a.source === 'string');
    if (js.length === 1) return js[0].source;
  }
  throw new Error('split-bundle: the serializer returned neither code, {code} nor one js artifact');
}

/**
 * metro.config.js hook: a no-op unless HAIPRO_SPLIT_LAYER is set. HAIPRO_SPLIT_OVERLAY_BASE (the base
 * build's app.modules.json) + HAIPRO_SPLIT_OVERLAY_OUT turn the app run into an overlay run as well.
 */
function applySplitBundle(config, {projectRoot, env = process.env} = {}) {
  const layer = env.HAIPRO_SPLIT_LAYER;
  if (!layer) return config;
  const root = projectRoot || config.projectRoot;
  const collisions = [];
  config.serializer = config.serializer || {};
  config.serializer.createModuleIdFactory = createStableModuleIdFactory(root, {onCollision: (c) => collisions.push(c)});
  const manifestPath = env.HAIPRO_SPLIT_MODULES_OUT;
  const fs = require('fs');
  let overlay;
  if (env.HAIPRO_SPLIT_OVERLAY_BASE && env.HAIPRO_SPLIT_OVERLAY_OUT) {
    const base = JSON.parse(fs.readFileSync(env.HAIPRO_SPLIT_OVERLAY_BASE, 'utf8'));
    const baseHashes = new Map(base.modules.map((m) => [m.key, m.hash]));
    overlay = {
      isChanged: (modulePath, hash) => baseHashes.get(moduleKey(modulePath, root)) !== hash,
      write: (code) => fs.writeFileSync(env.HAIPRO_SPLIT_OVERLAY_OUT, code),
    };
  }
  config.serializer.customSerializer = wrapSerializer(config.serializer.customSerializer, layer, {
    overlay,
    keyOf: (p) => moduleKey(p, root),
    onModules: manifestPath ? (modules, {run, vendorDigest: digest, overlay: overlayPaths}) => {
      const rows = modules.map((m) => ({key: moduleKey(m.path, root), id: m.id, layer: m.layer, deps: m.deps, hash: m.hash}));
      const doc = {layer, collisions, run, vendorDigest: digest, modules: rows};
      if (overlayPaths) doc.overlay = overlayPaths.map((p) => moduleKey(p, root));
      fs.writeFileSync(manifestPath, JSON.stringify(doc) + '\n');
    } : undefined,
  });
  return config;
}

/**
 * Proves two layer manifests (HAIPRO_SPLIT_MODULES_OUT) link into one runtime: every module id is
 * unique and inside its layer's segment, a module key has the same id wherever it appears, every dependency and every `__r` target is defined by one of
 * the two layers, and nothing in vendor depends on app code except Metro-visible app modules that the
 * app layer defines (expo-router's require.context module). Returns {ok, errors, stats}.
 */
function linkCheck(vendor, app) {
  const errors = [];
  const defined = new Map();
  const byKey = new Map();
  for (const manifest of [vendor, app]) {
    for (const m of manifest.modules) {
      if (m.id === null || m.id === undefined) continue;
      // One source module must have one id in both export runs: under two ids it would be defined (and
      // initialised) twice in the one runtime, and each layer would bind to a different instance.
      const seen = byKey.get(m.key);
      if (seen && seen.id !== m.id) errors.push(`${m.key} has id ${seen.id} in ${seen.layer} and id ${m.id} in ${m.layer}`);
      else if (!seen) byKey.set(m.key, m);
      const segment = m.id >= LAYER_BASE.app ? 'app' : 'vendor';
      if (segment !== m.layer) errors.push(`${m.key} (${m.layer}) has id ${m.id} in the ${segment} segment`);
      if (defined.has(m.id)) errors.push(`id ${m.id} defined twice: ${defined.get(m.id).key}, ${m.key}`);
      defined.set(m.id, m);
    }
  }
  let crossLayer = 0;
  for (const manifest of [vendor, app]) {
    for (const m of manifest.modules) {
      for (const dep of m.deps || []) {
        const target = defined.get(dep);
        if (!target) errors.push(`${m.key} depends on undefined module ${dep}`);
        else if (target.layer !== m.layer) crossLayer += 1;
      }
    }
  }
  for (const id of app.run || []) if (!defined.has(id)) errors.push(`__r(${id}) has no module`);
  if ((vendor.run || []).length) errors.push('the vendor layer must not run modules');
  const count = (manifest) => manifest.modules.filter((m) => m.id !== null && m.id !== undefined).length;
  return {
    ok: errors.length === 0,
    errors,
    stats: {vendorModules: count(vendor), appModules: count(app), crossLayerEdges: crossLayer,
      collisions: (vendor.collisions || []).length + (app.collisions || []).length},
  };
}

/**
 * Proves an overlay build links into the base exactly like a full rebuild would (`overlay ∪ app`):
 *
 * - the vendor side of the graph is unchanged (same digest), so the base vendor.hbc is this build's vendor;
 * - the run statements are unchanged, so the base app layer runs the right entry;
 * - every module this build did *not* put in the overlay exists in the base app layer under the same key,
 *   id and content hash (an id that moved — a new module re-hashing an old one, say — means the base
 *   bytecode would wire stale ids: refuse);
 * - every overlay module keeps its base id, or, when new, takes an id no base module owns;
 * - the merged view (base vendor + base app with the overlay rows in front) passes linkCheck.
 *
 * `base` = {vendor, app} manifests of the base build; `current` = this build's app manifest (with
 * `overlay`, the overlay's module keys). Returns {ok, reason, errors, stats}; `reason` is the first
 * failing rule (the build falls back to a full rebuild on any).
 */
function overlayCheck(base, current) {
  const errors = [];
  let reason = null;
  const fail = (code, message) => { if (!reason) reason = code; errors.push(message); };
  for (const [name, manifest] of [['base vendor', base.vendor], ['base app', base.app], ['current app', current]]) {
    if (!manifest || !Array.isArray(manifest.modules)) return {ok: false, reason: 'manifest-missing', errors: [`${name} manifest missing`], stats: {}};
    if (manifest.modules.some((m) => m.id !== null && m.id !== undefined && typeof m.hash !== 'string') || typeof manifest.vendorDigest !== 'string') {
      return {ok: false, reason: 'base-without-hashes', errors: [`${name} manifest has no content hashes (built before overlays)`], stats: {}};
    }
  }
  if (!Array.isArray(current.overlay)) return {ok: false, reason: 'not-an-overlay-run', errors: ['current manifest lists no overlay'], stats: {}};
  if (current.vendorDigest !== base.vendor.vendorDigest || current.vendorDigest !== base.app.vendorDigest) {
    fail('vendor-changed', 'the vendor side of the graph changed (new dependency, upgraded package or moved file)');
  }
  if (JSON.stringify(current.run || []) !== JSON.stringify(base.app.run || [])) fail('run-changed', 'the run statements changed');
  const real = (m) => m.id !== null && m.id !== undefined;
  const baseApp = new Map(base.app.modules.filter(real).map((m) => [m.key, m]));
  const baseOwner = new Map();
  for (const m of [...base.vendor.modules, ...base.app.modules].filter(real)) baseOwner.set(m.id, m.key);
  const inOverlay = new Set(current.overlay);
  const overlayRows = [];
  for (const m of current.modules.filter(real)) {
    const was = baseApp.get(m.key);
    if (inOverlay.has(m.key)) {
      overlayRows.push(m);
      if (was && was.id !== m.id) fail('id-drift', `${m.key} moved from id ${was.id} to ${m.id}`);
      if (!was && baseOwner.has(m.id)) fail('id-collision', `new module ${m.key} takes id ${m.id} of ${baseOwner.get(m.id)}`);
      continue;
    }
    if (!was) fail('missing-from-overlay', `${m.key} is not in the base and not in the overlay`);
    else if (was.id !== m.id) fail('id-drift', `${m.key} moved from id ${was.id} to ${m.id}`);
    else if (was.hash !== m.hash) fail('stale-module', `${m.key} changed but is not in the overlay`);
  }
  for (const key of inOverlay) if (!current.modules.some((m) => m.key === key)) fail('overlay-unknown', `overlay module ${key} is not in the graph`);
  // The merged runtime view: overlay definitions win (first define), the rest is the base app layer.
  const merged = {
    run: base.app.run || [],
    modules: [...overlayRows, ...base.app.modules.filter((m) => real(m) && !inOverlay.has(m.key))],
  };
  const link = linkCheck(base.vendor, merged);
  for (const e of link.errors) fail('link', e);
  return {
    ok: errors.length === 0,
    reason,
    errors,
    stats: {overlayModules: overlayRows.length, newModules: overlayRows.filter((m) => !baseApp.has(m.key)).length,
      appModules: current.modules.filter(real).length, ...link.stats},
  };
}

module.exports = {
  linkCheck,
  moduleHash,
  overlayCheck,
  serializedCode,
  vendorDigest,
  LAYERS,
  LAYER_BASE,
  SEGMENT_MASK,
  applySplitBundle,
  createStableModuleIdFactory,
  fnv1a32,
  layerOfModule,
  layerOfPath,
  moduleKey,
  wrapSerializer,
};

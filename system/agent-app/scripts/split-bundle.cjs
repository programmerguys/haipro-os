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
 */
const {Buffer} = require('buffer');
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
function wrapSerializer(serializer, layer, {onModules} = {}) {
  if (!LAYERS.includes(layer)) throw new Error(`HAIPRO_SPLIT_LAYER must be vendor or app, got ${layer}`);
  if (typeof serializer !== 'function') throw new Error('split-bundle: no serializer to wrap');
  return async (entryPoint, preModules, graph, options) => {
    const baseFilter = options.processModuleFilter || (() => true);
    const keep = (module) => baseFilter(module) && layerOfModule(module) === layer;
    const layered = {
      ...options,
      processModuleFilter: keep,
      runModule: layer === 'app' ? options.runModule : false,
      runBeforeMainModule: layer === 'app' ? options.runBeforeMainModule : [],
    };
    if (onModules) {
      const modules = [...preModules, ...graph.dependencies.values()];
      onModules(modules.filter(keep).map((m) => ({
        path: m.path,
        layer: layerOfModule(m),
        id: isVirtualScript(m) ? null : options.createModuleId(m.path),
        deps: isVirtualScript(m) ? [] : [...(m.dependencies ? m.dependencies.values() : [])]
          .filter((d) => typeof d.absolutePath === 'string' && graph.dependencies.has(d.absolutePath))
          .map((d) => options.createModuleId(d.absolutePath)),
      })), {
        run: layer === 'app' && options.runModule
          ? [...options.runBeforeMainModule.filter((p) => graph.dependencies.has(p)), entryPoint].map((p) => options.createModuleId(p))
          : [],
      });
    }
    return serializer(entryPoint, layer === 'app' ? [] : preModules, graph, layered);
  };
}

/** metro.config.js hook: a no-op unless HAIPRO_SPLIT_LAYER is set. */
function applySplitBundle(config, {projectRoot, env = process.env} = {}) {
  const layer = env.HAIPRO_SPLIT_LAYER;
  if (!layer) return config;
  const root = projectRoot || config.projectRoot;
  const collisions = [];
  config.serializer = config.serializer || {};
  config.serializer.createModuleIdFactory = createStableModuleIdFactory(root, {onCollision: (c) => collisions.push(c)});
  const manifestPath = env.HAIPRO_SPLIT_MODULES_OUT;
  config.serializer.customSerializer = wrapSerializer(config.serializer.customSerializer, layer, {
    onModules: manifestPath ? (modules, {run}) => {
      const fs = require('fs');
      const rows = modules.map((m) => ({key: moduleKey(m.path, root), id: m.id, layer: m.layer, deps: m.deps}));
      fs.writeFileSync(manifestPath, JSON.stringify({layer, collisions, run, modules: rows}) + '\n');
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

module.exports = {
  linkCheck,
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

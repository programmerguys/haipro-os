'use strict';
/**
 * Selects the Metro JS transform mode for dev vs production builds (Fable 5.2 PR-4).
 *
 * - Production builds (NODE_ENV=production, CI=1/true, HAIPRO_SPLIT_LAYER set, or CLI args
 *   export / export:embed / prebuild / --dev false) ALWAYS use stock Expo Babel (`mode: 'babel'`).
 * - Dev builds default to Expo 58's built-in Noxcturnal native Oxc transform worker
 *   (`mode: 'noxcturnal'`), keeping `babelTransformerPath` at Expo's default so
 *   `noxcturnal-transformer.js` does not fall back with `custom-babel-transformer`.
 * - M1.2's custom SWC transformer remains available as an explicit fallback via
 *   `HAIPRO_FAST_TRANSFORM=swc`.
 * - Pure stock Babel in dev is available via `HAIPRO_FAST_TRANSFORM=0|babel|off` or
 *   `HAIPRO_NOXCTURNAL=0|false|off`.
 * - When a fast track is explicitly requested (`HAIPRO_NOXCTURNAL=1|true|on`,
 *   `HAIPRO_FAST_TRANSFORM=noxcturnal`, or `HAIPRO_FAST_TRANSFORM=swc`), missing native
 *   dependencies fail loudly at startup rather than silently degrading to Babel.
 */
const path = require('node:path');

const APP_ROOT = path.resolve(__dirname, '..');
const FALSY = new Set(['0', 'false', 'off', 'no']);
const TRUTHY = new Set(['1', 'true', 'on', 'yes']);

function normalizeFlag(value) {
  return typeof value === 'string' ? value.trim().toLowerCase() : '';
}

function isProductionInvocation(env = process.env, argv = process.argv) {
  if (normalizeFlag(env.NODE_ENV) === 'production') return true;
  const ci = normalizeFlag(env.CI);
  if (ci === '1' || ci === 'true') return true;
  if (typeof env.HAIPRO_SPLIT_LAYER === 'string' && env.HAIPRO_SPLIT_LAYER.trim() !== '') return true;
  const args = Array.isArray(argv) ? argv : [];
  for (let i = 0; i < args.length; i += 1) {
    const arg = String(args[i]);
    if (arg === 'export' || arg === 'export:embed' || arg === 'prebuild') return true;
    if (arg === '--dev=false') return true;
    if (arg === '--dev' && String(args[i + 1]) === 'false') return true;
  }
  return false;
}

function defaultResolve(id, appRoot) {
  return require.resolve(id, {paths: [appRoot]});
}

function assertDependency(packageName, mode, {appRoot = APP_ROOT, resolve = defaultResolve} = {}) {
  try {
    return resolve(packageName, appRoot);
  } catch (error) {
    const hint = mode === 'swc'
      ? 'Install @swc/core or unset HAIPRO_FAST_TRANSFORM=swc (use HAIPRO_FAST_TRANSFORM=0 for stock Babel).'
      : 'Install Expo 58\'s noxcturnal package or disable it with HAIPRO_NOXCTURNAL=0.';
    throw new Error(
      `[haipro-transform] Fast transform track "${mode}" was explicitly requested, ` +
      `but required dependency "${packageName}" could not be resolved from ${appRoot}: ${error.message}. ${hint}`,
    );
  }
}

/**
 * Resolve the active transform mode and validate required dependencies.
 * Returns `{ mode: 'noxcturnal' | 'swc' | 'babel', production: boolean, explicit: boolean, reason: string }`.
 */
function resolveTransformMode({
  env = process.env,
  argv = process.argv,
  appRoot = APP_ROOT,
  resolve = defaultResolve,
} = {}) {
  if (isProductionInvocation(env, argv)) {
    return {mode: 'babel', production: true, explicit: false, reason: 'production-stock-babel'};
  }

  const fastRaw = normalizeFlag(env.HAIPRO_FAST_TRANSFORM);
  const noxRaw = normalizeFlag(env.HAIPRO_NOXCTURNAL);

  let mode = 'noxcturnal';
  let explicit = false;
  let reason = 'dev-default-noxcturnal';

  if (fastRaw === 'swc') {
    mode = 'swc';
    explicit = true;
    reason = 'explicit-swc';
  } else if (fastRaw === 'noxcturnal') {
    mode = 'noxcturnal';
    explicit = true;
    reason = 'explicit-noxcturnal';
  } else if (fastRaw === 'babel' || FALSY.has(fastRaw)) {
    mode = 'babel';
    explicit = true;
    reason = 'explicit-babel';
  } else if (TRUTHY.has(noxRaw)) {
    mode = 'noxcturnal';
    explicit = true;
    reason = 'explicit-noxcturnal-env';
  } else if (FALSY.has(noxRaw)) {
    mode = 'babel';
    explicit = true;
    reason = 'explicit-noxcturnal-off';
  }

  if (mode === 'swc') {
    assertDependency('@swc/core', 'swc', {appRoot, resolve});
  } else if (mode === 'noxcturnal') {
    if (explicit) {
      assertDependency('noxcturnal', 'noxcturnal', {appRoot, resolve});
    } else {
      try {
        resolve('noxcturnal', appRoot);
      } catch {
        return {mode: 'babel', production: false, explicit: false, reason: 'noxcturnal-missing-fallback'};
      }
    }
  }

  return {mode, production: false, explicit, reason};
}

/**
 * Apply the resolved transform mode to a Metro config object.
 * Crucial: when `mode === 'noxcturnal'`, do NOT override `config.transformer.babelTransformerPath`
 * so `@expo/metro-config`'s `isDefaultExpoTransformer` stays true and `noxcturnal-transformer.js`
 * does not fall back with `custom-babel-transformer`.
 */
function applyTransformMode(config, options = {}) {
  const appRoot = options.appRoot ?? APP_ROOT;
  const decision = resolveTransformMode({...options, appRoot});
  config.transformer = config.transformer ?? {};

  if (decision.mode === 'noxcturnal') {
    config.transformer.unstable_noxcturnalTransformWorker = true;
  } else if (decision.mode === 'swc') {
    config.transformer.unstable_noxcturnalTransformWorker = false;
    config.transformer.babelTransformerPath = path.join(__dirname, 'metro-fast-transformer.cjs');
  } else {
    config.transformer.unstable_noxcturnalTransformWorker = false;
  }

  return decision;
}

module.exports = {
  APP_ROOT,
  isProductionInvocation,
  resolveTransformMode,
  applyTransformMode,
};

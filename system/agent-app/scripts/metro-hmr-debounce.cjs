'use strict';
/**
 * Lowers Metro's HMR change debounce for the dev server (docs/HOT_RELOAD_EXECUTION_CONTRACT.md, M1.2).
 *
 * Metro 0.87 has no config field for this: HmrServer batches file-change events with
 * `debounceAsyncQueue(handler, 50)`, a literal. The file watcher has no debounce on macOS either
 * (NativeWatcher forwards fs.watch / FSEvents events as they arrive; FallbackWatcher's 100 ms constant
 * only applies on hosts without recursive fs.watch). So the one real knob is that 50 ms, and this module
 * turns it into `HAIPRO_HMR_DEBOUNCE_MS` (default 8, clamped to 0..50) by wrapping the module export
 * HmrServer reads at call time. It patches only Metro copies whose HmrServer source still has that exact
 * call; anything else is left alone and reported, so a Metro upgrade cannot silently change behaviour.
 */
const fs = require('node:fs');
const path = require('node:path');

const METRO_HMR_DEBOUNCE_MS = 50;
const DEFAULT_DEBOUNCE_MS = 8;
const PATCHED = Symbol.for('haipro.hmrDebounce');
const HMR_CALL = /_debounceAsyncQueue\.default\)\(\s*async \(\) => \{[\s\S]{0,400}?\},\s*50,\s*\)/;

function debounceMs(env = process.env) {
  const raw = env.HAIPRO_HMR_DEBOUNCE_MS;
  // Number('  ') is 0, not NaN: a blank value must mean "unset", never "no debounce at all".
  if (raw == null || String(raw).trim() === '') return DEFAULT_DEBOUNCE_MS;
  const value = Number(raw);
  if (!Number.isFinite(value)) return DEFAULT_DEBOUNCE_MS;
  return Math.min(METRO_HMR_DEBOUNCE_MS, Math.max(0, Math.round(value)));
}

/** Every Metro copy the dev server may load: Expo CLI goes through @expo/metro, which can nest its own. */
function metroRoots(appRoot) {
  const roots = new Set();
  const searchFrom = [appRoot];
  try {
    searchFrom.unshift(path.dirname(require.resolve('@expo/metro/package.json', {paths: [appRoot]})));
  } catch {
    // No @expo/metro: plain Metro only.
  }
  for (const from of searchFrom) {
    try {
      roots.add(path.dirname(require.resolve('metro/package.json', {paths: [from]})));
    } catch {
      // Not resolvable from here.
    }
  }
  return [...roots];
}

function patchMetroCopy(root, ms, load = require) {
  const version = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8')).version;
  if (!/^0\.87\./.test(version)) return {root, version, status: 'skipped', reason: 'unsupported-version'};
  const hmrSource = fs.readFileSync(path.join(root, 'src/HmrServer.js'), 'utf8');
  if (!HMR_CALL.test(hmrSource) || !hmrSource.includes('require("./lib/debounceAsyncQueue")')) {
    return {root, version, status: 'skipped', reason: 'hmr-source-changed'};
  }
  const queue = load(path.join(root, 'src/lib/debounceAsyncQueue.js'));
  if (typeof queue.default !== 'function') return {root, version, status: 'skipped', reason: 'no-default-export'};
  const original = queue.default[PATCHED]?.original ?? queue.default;
  const wrapped = function debounceAsyncQueue(fn, delay) {
    // HmrServer is the only caller in Metro 0.87; match its literal so any future caller keeps its own delay.
    return original(fn, delay === METRO_HMR_DEBOUNCE_MS ? ms : delay);
  };
  wrapped[PATCHED] = {original, ms};
  queue.default = wrapped;
  return {root, version, status: 'patched', ms};
}

/**
 * Apply once from metro.config.js. Returns what happened per Metro copy (for tests and logs).
 * `HAIPRO_HMR_DEBOUNCE_MS=50` restores Metro's stock behaviour.
 */
function applyHmrDebounce({appRoot, env = process.env, log = console.log, load = require} = {}) {
  const ms = debounceMs(env);
  const results = metroRoots(appRoot).map(root => {
    try {
      return patchMetroCopy(root, ms, load);
    } catch (error) {
      return {root, status: 'skipped', reason: `error: ${error.message}`};
    }
  });
  const patched = results.filter(result => result.status === 'patched');
  const skipped = results.filter(result => result.status !== 'patched');
  if (log && env.HAIPRO_FAST_TRANSFORM_STATS !== '0') {
    if (patched.length) log(`[haipro-hmr] Metro HMR debounce ${METRO_HMR_DEBOUNCE_MS}ms -> ${ms}ms (${patched.map(r => `metro@${r.version}`).join(', ')})`);
    for (const result of skipped) log(`[haipro-hmr] left Metro at ${result.root} unchanged: ${result.reason}`);
  }
  return {ms, results};
}

module.exports = {applyHmrDebounce, debounceMs, patchMetroCopy, metroRoots, DEFAULT_DEBOUNCE_MS, METRO_HMR_DEBOUNCE_MS, PATCHED};

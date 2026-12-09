'use strict';
/**
 * Adaptive Metro HMR change debounce for the dev server (Fable 5.2 PR-4 / M1.2).
 *
 * Metro 0.87 hard-codes `debounceAsyncQueue(handler, 50)` in HmrServer.
 * On single-file saves (the common dev HMR case), waiting even 8 ms adds pure latency.
 * On multi-file bursts (e.g. `git checkout`, formatter save-all), coalescing avoids flooding Metro.
 *
 * This module wraps Metro's `debounceAsyncQueue` export for HmrServer's 50 ms call site:
 * - Single-file save (idle queue, outside the burst window): flushes immediately (0 ms extra wait).
 * - Multi-file burst (overlapping calls or events within `DEFAULT_BURST_WINDOW_MS`): coalesces
 *   with `HAIPRO_HMR_DEBOUNCE_MS` (default 8 ms, clamped to 0..50).
 * - `HAIPRO_HMR_DEBOUNCE_MS=50` restores Metro's stock fixed 50 ms `debounceAsyncQueue`.
 * - Non-50 ms callers and unsupported Metro versions / changed HmrServer sources are untouched.
 */
const fs = require('node:fs');
const path = require('node:path');

const METRO_HMR_DEBOUNCE_MS = 50;
const DEFAULT_DEBOUNCE_MS = 8;
const DEFAULT_BURST_WINDOW_MS = 50;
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

/**
 * Leading-edge immediate flush for isolated single-file saves, switching to a `burstDelayMs`
 * coalescing window while rapid multi-file changes are arriving within `burstWindowMs`.
 */
function createAdaptiveDebounceAsyncQueue(
  fn,
  burstDelayMs,
  {burstWindowMs = DEFAULT_BURST_WINDOW_MS, now = () => performance.now()} = {},
) {
  let timeout = null;
  let waiting = false;
  let executing = false;
  let callbacks = [];
  let lastActivityAt = -Infinity;

  function schedule(delayMs) {
    if (waiting) clearTimeout(timeout);
    waiting = true;
    timeout = setTimeout(() => {
      timeout = null;
      waiting = false;
      void execute();
    }, delayMs);
  }

  async function execute() {
    const currentCallbacks = callbacks;
    callbacks = [];
    executing = true;
    try {
      const res = await fn();
      for (const cb of currentCallbacks) cb.resolve(res);
    } catch (error) {
      for (const cb of currentCallbacks) cb.reject(error);
    } finally {
      executing = false;
      lastActivityAt = now();
      if (callbacks.length > 0) {
        if (burstDelayMs === 0) {
          void execute();
        } else {
          schedule(burstDelayMs);
        }
      }
    }
  }

  return () =>
    new Promise((resolve, reject) => {
      const t = now();
      const isBurst = executing || waiting || (t - lastActivityAt) < burstWindowMs;
      lastActivityAt = t;
      callbacks.push({resolve, reject});
      if (executing) return;
      if (!isBurst || burstDelayMs === 0) {
        void execute();
        return;
      }
      schedule(burstDelayMs);
    });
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
  const adaptive = ms < METRO_HMR_DEBOUNCE_MS;
  const wrapped = function debounceAsyncQueue(fn, delay) {
    // HmrServer is the only caller in Metro 0.87; match its literal so any future caller keeps its own delay.
    if (delay !== METRO_HMR_DEBOUNCE_MS) return original(fn, delay);
    if (!adaptive) return original(fn, ms);
    return createAdaptiveDebounceAsyncQueue(fn, ms);
  };
  wrapped[PATCHED] = {original, ms, adaptive};
  queue.default = wrapped;
  return {root, version, status: 'patched', ms, adaptive};
}

/**
 * Apply once from metro.config.js. Returns what happened per Metro copy (for tests and logs).
 * `HAIPRO_HMR_DEBOUNCE_MS=50` restores Metro's stock fixed 50 ms behaviour.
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
    if (patched.length) {
      const modeDesc = ms < METRO_HMR_DEBOUNCE_MS ? `adaptive 0ms / burst ${ms}ms` : `${ms}ms`;
      log(`[haipro-hmr] Metro HMR debounce ${METRO_HMR_DEBOUNCE_MS}ms -> ${modeDesc} (${patched.map(r => `metro@${r.version}`).join(', ')})`);
    }
    for (const result of skipped) log(`[haipro-hmr] left Metro at ${result.root} unchanged: ${result.reason}`);
  }
  return {ms, results};
}

module.exports = {
  applyHmrDebounce,
  createAdaptiveDebounceAsyncQueue,
  debounceMs,
  patchMetroCopy,
  metroRoots,
  DEFAULT_DEBOUNCE_MS,
  DEFAULT_BURST_WINDOW_MS,
  METRO_HMR_DEBOUNCE_MS,
  PATCHED,
};

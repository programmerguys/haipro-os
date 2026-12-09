/**
 * Dev-only HMR latency probe (docs/HOT_RELOAD_EXECUTION_CONTRACT.md, M1.2): for every Fast Refresh it
 * logs how long the phone took from receiving the update to the React commit and to the next frame.
 *
 * - received: the first module of an HMR update is defined. Metro evaluates each updated module as
 *   `__d(factory, id, deps, name, inverseDependencies)`; only hot updates pass the fifth argument.
 * - commit: `__ReactRefresh.performReactRefresh()` returns. It runs React's scheduleRefresh, which
 *   flushes synchronously, so the refreshed tree is committed when it returns. metro-runtime waits a
 *   fixed 30 ms (require.js) before calling it; that wait is part of the measured span on purpose.
 * - frame: the next requestAnimationFrame callback after the commit, the JS-side proxy for the first
 *   frame on screen (contract §4.1 Photon still needs SurfaceFlinger / gfxinfo for the real number).
 *
 * Pure logic over an injected environment so node tests can drive it; React Native wiring is
 * `installHmrProbe()` from index.ts behind `__DEV__`. Production bundles never call it.
 */
export type HmrSample = {
  seq: number;
  modules: number;
  /** received -> commit (JS Commit). */
  commitMs: number;
  /** received -> next frame callback (JS-side Photon proxy). */
  frameMs: number;
  /** Time spent inside performReactRefresh itself. */
  refreshMs: number;
};

type Refresh = {performReactRefresh?: (...args: unknown[]) => unknown};
type Define = (...args: unknown[]) => unknown;

export type HmrProbeEnv = {
  global: Record<string, unknown>;
  now: () => number;
  requestAnimationFrame: (callback: () => void) => unknown;
  log?: (line: string) => void;
  /** Samples kept for `summary()` / on-device collection; oldest dropped first. */
  capacity?: number;
};

export type HmrProbe = {
  samples: HmrSample[];
  summary: () => {n: number; commit: {p50: number; p95: number}; frame: {p50: number; p95: number}} | null;
  uninstall: () => void;
};

const PROBE_KEY = '__HAIPRO_HMR_PROBE__';
const round = (value: number) => Math.round(value * 10) / 10;

function percentile(values: number[], q: number): number {
  const sorted = [...values].sort((a, b) => a - b);
  return round(sorted[Math.min(sorted.length - 1, Math.max(0, Math.ceil(q * sorted.length) - 1))]);
}

export function createHmrProbe(env: HmrProbeEnv): HmrProbe | null {
  const g = env.global;
  const prefix = typeof g.__METRO_GLOBAL_PREFIX__ === 'string' ? g.__METRO_GLOBAL_PREFIX__ : '';
  const existing = g[PROBE_KEY] as HmrProbe | undefined;
  if (existing) return existing;
  const refresh = g[`${prefix}__ReactRefresh`] as Refresh | undefined;
  const define = g[`${prefix}__d`] as Define | undefined;
  if (typeof refresh?.performReactRefresh !== 'function' || typeof define !== 'function') return null;

  const capacity = env.capacity ?? 200;
  const log = env.log ?? (() => {});
  const samples: HmrSample[] = [];
  let seq = 0;
  let receivedAt: number | null = null;
  let modules = 0;

  const originalRefresh = refresh.performReactRefresh;
  const wrappedDefine: Define = function (this: unknown, ...args: unknown[]) {
    if (args.length >= 5 && args[4] != null) {
      receivedAt ??= env.now();
      modules += 1;
    }
    return define.apply(this, args);
  };
  const wrappedRefresh = function (this: unknown, ...args: unknown[]) {
    const started = env.now();
    try {
      return originalRefresh.apply(this, args);
    } finally {
      const committed = env.now();
      const from = receivedAt ?? started;
      const count = modules;
      receivedAt = null;
      modules = 0;
      const id = ++seq;
      env.requestAnimationFrame(() => {
        const sample: HmrSample = {
          seq: id,
          modules: count,
          commitMs: round(committed - from),
          frameMs: round(env.now() - from),
          refreshMs: round(committed - started),
        };
        samples.push(sample);
        if (samples.length > capacity) samples.shift();
        log(`[haipro-hmr-probe] seq=${sample.seq} modules=${sample.modules} commitMs=${sample.commitMs} ` +
          `frameMs=${sample.frameMs} refreshMs=${sample.refreshMs}`);
      });
    }
  };

  g[`${prefix}__d`] = wrappedDefine;
  refresh.performReactRefresh = wrappedRefresh;
  const probe: HmrProbe = {
    samples,
    summary() {
      if (!samples.length) return null;
      const commit = samples.map(s => s.commitMs);
      const frame = samples.map(s => s.frameMs);
      return {
        n: samples.length,
        commit: {p50: percentile(commit, 0.5), p95: percentile(commit, 0.95)},
        frame: {p50: percentile(frame, 0.5), p95: percentile(frame, 0.95)},
      };
    },
    uninstall() {
      if (g[`${prefix}__d`] === wrappedDefine) g[`${prefix}__d`] = define;
      if (refresh.performReactRefresh === wrappedRefresh) refresh.performReactRefresh = originalRefresh;
      delete g[PROBE_KEY];
    },
  };
  g[PROBE_KEY] = probe;
  return probe;
}

/** React Native entry point; call only under `__DEV__`. Samples stay reachable as `globalThis.__HAIPRO_HMR_PROBE__`. */
export function installHmrProbe(): HmrProbe | null {
  try {
    return createHmrProbe({
      global: globalThis as unknown as Record<string, unknown>,
      now: () => (globalThis.performance?.now ? globalThis.performance.now() : Date.now()),
      requestAnimationFrame: callback => globalThis.requestAnimationFrame(() => callback()),
      log: line => console.log(line),
    });
  } catch {
    return null;
  }
}

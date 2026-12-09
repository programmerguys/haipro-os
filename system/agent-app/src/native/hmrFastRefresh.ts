/**
 * Dev-only immediate React Refresh trigger (Fable 5.2 PR-4).
 *
 * Metro's `metro-runtime/src/polyfills/require.js` schedules `Refresh.performReactRefresh()`
 * behind a hard-coded 30 ms `setTimeout` after each hot module evaluation. Because Metro's
 * HMR protocol sends all modified modules in an `update` message followed immediately by an
 * `update-done` event, we can flush `performReactRefresh()` synchronously on `update-done`
 * without modifying `node_modules`.
 *
 * When `require.js`'s 30 ms timer later fires, `react-refresh/runtime`'s `performReactRefresh()`
 * sees `pendingUpdates.length === 0` and returns `null` immediately (a safe no-op).
 *
 * Only ever invoked behind `if (__DEV__)` in `index.ts`; production bundles never load or call it.
 */

type Refresh = {performReactRefresh?: (...args: unknown[]) => unknown};
type EmitFn = (event: unknown, ...args: unknown[]) => unknown;
type HmrClientLike = {
  emit?: EmitFn;
  isEnabled?: () => boolean;
};

export type ImmediateRefreshEnv = {
  global: Record<string, unknown>;
  hmrClientPrototype: HmrClientLike | null | undefined;
};

export type ImmediateRefreshHandle = {
  getFlushes: () => number;
  uninstall: () => void;
};

const HANDLE_KEY = '__HAIPRO_HMR_FAST_REFRESH__';

export function createImmediateReactRefresh(env: ImmediateRefreshEnv): ImmediateRefreshHandle | null {
  const g = env.global;
  const existing = g[HANDLE_KEY] as ImmediateRefreshHandle | undefined;
  if (existing) return existing;

  const proto = env.hmrClientPrototype;
  const prefix = typeof g.__METRO_GLOBAL_PREFIX__ === 'string' ? g.__METRO_GLOBAL_PREFIX__ : '';
  const initialRefresh = g[`${prefix}__ReactRefresh`] as Refresh | undefined;
  if (typeof proto?.emit !== 'function' || typeof initialRefresh?.performReactRefresh !== 'function') {
    return null;
  }

  const originalEmit = proto.emit;
  let installed = true;
  let flushes = 0;

  const wrappedEmit: EmitFn = function (this: HmrClientLike | null | undefined, event: unknown, ...args: unknown[]) {
    const result = originalEmit.call(this, event, ...args);
    if (installed && event === 'update-done') {
      const enabled = typeof this?.isEnabled === 'function' ? this.isEnabled() : true;
      if (enabled) {
        // Resolve dynamically so probes or wrappers installed after us still observe the call.
        const currentRefresh = g[`${prefix}__ReactRefresh`] as Refresh | undefined;
        if (typeof currentRefresh?.performReactRefresh === 'function') {
          currentRefresh.performReactRefresh();
          flushes += 1;
        }
      }
    }
    return result;
  };

  proto.emit = wrappedEmit;

  const handle: ImmediateRefreshHandle = {
    getFlushes: () => flushes,
    uninstall() {
      installed = false;
      if (proto.emit === wrappedEmit) {
        proto.emit = originalEmit;
      }
      delete g[HANDLE_KEY];
    },
  };

  g[HANDLE_KEY] = handle;
  return handle;
}

/** React Native dev entry point; call only under `__DEV__`. Never touches `node_modules`. */
export function installImmediateReactRefresh(): ImmediateRefreshHandle | null {
  if (typeof __DEV__ !== 'undefined' && !__DEV__) return null;
  try {
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    const MetroHMRClient = require('metro-runtime/src/modules/HMRClient') as {prototype?: HmrClientLike} | undefined;
    return createImmediateReactRefresh({
      global: globalThis as unknown as Record<string, unknown>,
      hmrClientPrototype: MetroHMRClient?.prototype,
    });
  } catch {
    return null;
  }
}

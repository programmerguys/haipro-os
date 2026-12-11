/**
 * The live shell's overlay window and touch claims on the JS side (Wave 2B). Native: `TakuOverlayWindow`
 * (modules/taku-agent liveshell/overlay/: TouchableRegionController.kt owns the claims, OverlayWindowHost.kt the
 * window).
 *
 * The red line lives in native: the window passes every touch through to the app beneath unless React holds a
 * live claim, and a claim is a lease. This side only asks, renews and reports its own faults:
 * - `createRegionLease` claims rectangles and renews them while the JS thread is alive. A stalled thread stops
 *   renewing and native releases at the deadline on its own.
 * - `installOverlayFaultGuard` reports every uncaught JS error to native (release at once) before the previous
 *   global handler runs.
 *
 * Pure: no React or Expo import (liveShellNative.ts binds it). Never throws.
 */
export type TouchRegion = {id: string; x: number; y: number; w: number; h: number};

export type OverlayAnswer = {ok: boolean; code: string | null; regions: number; leaseMs: number};
export type OverlayStatus = {
  available: boolean;
  shown: boolean;
  mode: 'regions' | 'passThrough';
  regions: number;
  leaseRemainingMs: number;
  lastRelease: string | null;
  fidelity: string | null;
  trusted: boolean;
  regionApi: boolean;
  error: string | null;
};

type Subscription = {remove(): void};
export type OverlayNative = {
  show?: (component: string | null, propsJson: string | null) => Promise<unknown>;
  hide?: () => Promise<unknown>;
  setTouchableRegions?: (regions: TouchRegion[], leaseMs: number | null) => unknown;
  renew?: (leaseMs: number | null) => unknown;
  clearRegions?: () => unknown;
  reportFault?: (reason: string | null) => unknown;
  /** Absent on APKs older than the on-demand control center host (LiveControlCenterLauncher.kt). */
  reportReady?: () => unknown;
  status?: () => unknown;
  addListener?: (event: string, listener: (payload: unknown) => void) => Subscription;
};

export type OverlayWindow = {
  available(): boolean;
  show(props?: Record<string, string | number | boolean>): Promise<OverlayStatus>;
  hide(): Promise<OverlayStatus>;
  setTouchableRegions(regions: readonly TouchRegion[], leaseMs?: number): OverlayAnswer;
  renew(leaseMs?: number): OverlayAnswer;
  clearRegions(): boolean;
  reportFault(reason: string): boolean;
  /** The hosted root drew its first frame: native's 1.5 s first-frame watchdog stands down. */
  reportReady(): boolean;
  status(): OverlayStatus;
  /** Native released every claim (`leaseExpired`, `fault:*`, `hidden`, …). */
  onTouchReleased(listener: (reason: string) => void): () => void;
};

export const TOUCH_RELEASED_EVENT = 'onTouchReleased';
export const OVERLAY_COMPONENT = 'LiveControlCenter';
/** Mirrors TouchableRegionController.kt. */
export const MAX_REGIONS = 16;
export const MAX_ID_CHARS = 64;
export const DEFAULT_LEASE_MS = 3000;
export const MIN_LEASE_MS = 250;
export const MAX_LEASE_MS = 10000;

const UNAVAILABLE: OverlayAnswer = Object.freeze({ok: false, code: 'OVERLAY_UNAVAILABLE', regions: 0, leaseMs: 0}) as OverlayAnswer;
export const EMPTY_OVERLAY_STATUS: OverlayStatus = Object.freeze({
  available: false, shown: false, mode: 'passThrough', regions: 0, leaseRemainingMs: 0, lastRelease: null,
  fidelity: null, trusted: false, regionApi: false, error: null,
}) as OverlayStatus;

const isRecord = (value: unknown): value is Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value);
const finite = (value: unknown): number => (typeof value === 'number' && Number.isFinite(value) ? value : 0);

export function decodeOverlayAnswer(raw: unknown): OverlayAnswer {
  if (!isRecord(raw)) return {ok: false, code: 'OVERLAY_BAD_ANSWER', regions: 0, leaseMs: 0};
  return {
    ok: raw.ok === true,
    code: typeof raw.code === 'string' ? raw.code : (raw.ok === true ? null : 'OVERLAY_BAD_ANSWER'),
    regions: finite(raw.regions),
    leaseMs: finite(raw.leaseMs),
  };
}

export function decodeOverlayStatus(raw: unknown): OverlayStatus {
  if (!isRecord(raw)) return {...EMPTY_OVERLAY_STATUS, available: true};
  return {
    available: true,
    shown: raw.shown === true,
    mode: raw.mode === 'regions' ? 'regions' : 'passThrough',
    regions: finite(raw.regions),
    leaseRemainingMs: finite(raw.leaseRemainingMs),
    lastRelease: typeof raw.lastRelease === 'string' ? raw.lastRelease : null,
    fidelity: typeof raw.fidelity === 'string' ? raw.fidelity : null,
    trusted: raw.trusted === true,
    regionApi: raw.regionApi === true,
    error: typeof raw.error === 'string' ? raw.error : null,
  };
}

/**
 * The same checks native makes, so a bad rectangle fails here with a clear reason instead of releasing the window:
 * dp values, finite, positive size, unique non-empty ids, at most MAX_REGIONS. Null when invalid.
 */
export function sanitizeRegions(regions: readonly TouchRegion[]): TouchRegion[] | null {
  if (!Array.isArray(regions) || regions.length > MAX_REGIONS) return null;
  const ids = new Set<string>();
  const out: TouchRegion[] = [];
  for (const r of regions) {
    if (!isRecord(r)) return null;
    const {id, x, y, w, h} = r as TouchRegion;
    if (typeof id !== 'string' || !id || id.length > MAX_ID_CHARS || ids.has(id)) return null;
    if (![x, y, w, h].every(n => typeof n === 'number' && Number.isFinite(n)) || w <= 0 || h <= 0) return null;
    ids.add(id);
    out.push({id, x, y, w, h});
  }
  return out;
}

const leaseArg = (leaseMs: number | undefined): number | null => (typeof leaseMs === 'number' ? leaseMs : null);

export function createOverlayWindow(native: OverlayNative | null | undefined): OverlayWindow {
  const sync = (fn: (() => unknown) | undefined): OverlayAnswer => {
    if (!fn) return {...UNAVAILABLE};
    try { return decodeOverlayAnswer(fn()); } catch { return {ok: false, code: 'OVERLAY_CALL_FAILED', regions: 0, leaseMs: 0}; }
  };
  const bound = <K extends keyof OverlayNative>(name: K) => {
    const fn = native?.[name];
    return typeof fn === 'function' ? (fn as (...args: unknown[]) => unknown).bind(native) : undefined;
  };
  const async = async (fn: (() => Promise<unknown>) | undefined): Promise<OverlayStatus> => {
    if (!fn) return {...EMPTY_OVERLAY_STATUS};
    try { return decodeOverlayStatus(await fn()); } catch { return {...EMPTY_OVERLAY_STATUS, available: true, error: 'callFailed'}; }
  };
  return {
    available: () => typeof native?.setTouchableRegions === 'function',
    show(props) {
      const show = bound('show');
      let json: string | null = null;
      try { json = props ? JSON.stringify(props) : null; } catch { json = null; }
      return async(show && (() => show(OVERLAY_COMPONENT, json) as Promise<unknown>));
    },
    hide() {
      const hide = bound('hide');
      return async(hide && (() => hide() as Promise<unknown>));
    },
    setTouchableRegions(regions, leaseMs) {
      const set = bound('setTouchableRegions');
      if (!set) return {...UNAVAILABLE};
      const clean = sanitizeRegions(regions);
      if (clean === null) {
        // Never leave an old claim standing because the new one was malformed.
        sync(bound('clearRegions'));
        return {ok: false, code: 'REGION_BAD_INPUT', regions: 0, leaseMs: 0};
      }
      return sync(() => set(clean, leaseArg(leaseMs)));
    },
    renew(leaseMs) {
      const renew = bound('renew');
      return sync(renew && (() => renew(leaseArg(leaseMs))));
    },
    clearRegions() {
      const clear = bound('clearRegions');
      if (!clear) return false;
      try { return clear() === true; } catch { return false; }
    },
    reportFault(reason) {
      const report = bound('reportFault');
      if (!report) return false;
      try { return report(String(reason).slice(0, 64)) === true; } catch { return false; }
    },
    reportReady() {
      const ready = bound('reportReady');
      if (!ready) return false;
      try { return ready() === true; } catch { return false; }
    },
    status() {
      const status = bound('status');
      if (!status) return {...EMPTY_OVERLAY_STATUS};
      try { return decodeOverlayStatus(status()); } catch { return {...EMPTY_OVERLAY_STATUS, available: true, error: 'callFailed'}; }
    },
    onTouchReleased(listener) {
      const add = native?.addListener;
      if (typeof add !== 'function') return () => {};
      let subscription: Subscription | null = null;
      try {
        subscription = add.call(native, TOUCH_RELEASED_EVENT, (payload: unknown) =>
          listener(isRecord(payload) && typeof payload.reason === 'string' ? payload.reason : 'unknown'));
      } catch { return () => {}; }
      return () => { try { subscription?.remove(); } catch { /* module already gone */ } };
    },
  };
}

type Timers = {
  setInterval: (fn: () => void, ms: number) => unknown;
  clearInterval: (handle: unknown) => void;
};

export type RegionLease = {
  /** Claims [regions] (an empty list releases). Answers what native answered. */
  claim(regions: readonly TouchRegion[]): OverlayAnswer;
  release(): void;
  /** Stops renewing and releases; the lease is unusable afterwards. */
  dispose(): void;
};

/**
 * Keeps one claim alive while JS is: renews every `renewEveryMs` (a third of the lease by default). If native
 * already let the claim go (the deadline passed while this thread was stalled) the next tick claims the same
 * rectangles again, once per lapse. Anything else (a fault, a hide) stays released until the next `claim`.
 */
export function createRegionLease(
  overlay: OverlayWindow,
  options: {leaseMs?: number; renewEveryMs?: number; timers?: Timers} = {},
): RegionLease {
  const leaseMs = Math.min(MAX_LEASE_MS, Math.max(MIN_LEASE_MS, options.leaseMs ?? DEFAULT_LEASE_MS));
  const every = options.renewEveryMs ?? Math.floor(leaseMs / 3);
  const timers: Timers = options.timers ?? {
    setInterval: (fn, ms) => setInterval(fn, ms),
    clearInterval: handle => clearInterval(handle as ReturnType<typeof setInterval>),
  };
  let regions: TouchRegion[] = [];
  let handle: unknown = null;
  let disposed = false;

  const stop = () => {
    if (handle !== null) timers.clearInterval(handle);
    handle = null;
  };
  // One re-claim per lapse: a stall that recovers gets its claim back, a window that keeps refusing does not loop.
  let retried = false;
  const tick = () => {
    if (disposed || regions.length === 0) return stop();
    const renewed = overlay.renew(leaseMs);
    if (renewed.ok) { retried = false; return; }
    if (renewed.code === 'REGION_NOT_CLAIMED' && !retried) {
      retried = true;
      if (overlay.setTouchableRegions(regions, leaseMs).ok) return;
    }
    regions = [];
    stop();
  };
  return {
    claim(next) {
      if (disposed) return {ok: false, code: 'LEASE_DISPOSED', regions: 0, leaseMs: 0};
      const answer = overlay.setTouchableRegions(next, leaseMs);
      retried = false;
      regions = answer.ok && answer.regions > 0 ? (sanitizeRegions(next) ?? []) : [];
      if (regions.length > 0 && handle === null) handle = timers.setInterval(tick, every);
      if (regions.length === 0) stop();
      return answer;
    },
    release() {
      regions = [];
      stop();
      overlay.clearRegions();
    },
    dispose() {
      if (disposed) return;
      regions = [];
      stop();
      overlay.clearRegions();
      disposed = true;
    },
  };
}

type GlobalErrorHandler = (error: unknown, isFatal?: boolean) => void;
export type ErrorUtilsLike = {
  getGlobalHandler: () => GlobalErrorHandler;
  setGlobalHandler: (handler: GlobalErrorHandler) => void;
};

/** Every uncaught JS error releases the overlay's claims before the previous handler (red box, crash) runs. */
export function installOverlayFaultGuard(overlay: OverlayWindow, errorUtils: ErrorUtilsLike | null | undefined): () => void {
  if (!errorUtils || typeof errorUtils.getGlobalHandler !== 'function' || typeof errorUtils.setGlobalHandler !== 'function') {
    return () => {};
  }
  const previous = errorUtils.getGlobalHandler();
  const guard: GlobalErrorHandler = (error, isFatal) => {
    const name = error instanceof Error ? error.name : typeof error;
    overlay.reportFault(`${isFatal ? 'fatal' : 'error'}:${name}`);
    previous?.(error, isFatal);
  };
  errorUtils.setGlobalHandler(guard);
  return () => {
    if (errorUtils.getGlobalHandler() === guard) errorUtils.setGlobalHandler(previous);
  };
}

/** An in-memory overlay for tests and the gallery; it applies the same lease rules as native with an injected clock. */
export function createMockOverlayWindow(clock: () => number = Date.now): OverlayWindow & {
  claimed(): TouchRegion[]; faults: string[]; releases: string[]; readies: number[];
  /** A release native makes on its own (`outside` for a tap outside the window). */
  nativeRelease(reason: string): void;
} {
  let regions: TouchRegion[] = [];
  let deadline = 0;
  let shown = false;
  const listeners = new Set<(reason: string) => void>();
  const faults: string[] = [];
  const releases: string[] = [];
  const readies: number[] = [];
  const release = (reason: string) => {
    const had = regions.length > 0;
    regions = [];
    deadline = 0;
    if (had) { releases.push(reason); for (const l of [...listeners]) l(reason); }
  };
  const expire = () => { if (regions.length > 0 && clock() >= deadline) release('leaseExpired'); };
  const lease = (ms?: number) => Math.min(MAX_LEASE_MS, ms ?? DEFAULT_LEASE_MS);
  const status = (): OverlayStatus => ({
    ...EMPTY_OVERLAY_STATUS, available: true, shown, mode: regions.length ? 'regions' : 'passThrough', regions: regions.length,
    leaseRemainingMs: Math.max(0, deadline - clock()), fidelity: 'mock', regionApi: true,
  });
  return {
    faults, releases, readies,
    nativeRelease: reason => release(reason),
    claimed: () => { expire(); return [...regions]; },
    available: () => true,
    show: async () => { shown = true; return status(); },
    hide: async () => { release('hidden'); shown = false; return status(); },
    setTouchableRegions(next, leaseMs) {
      const clean = sanitizeRegions(next);
      if (clean === null || (leaseMs !== undefined && !(leaseMs >= MIN_LEASE_MS))) {
        release('rejected');
        return {ok: false, code: clean === null ? 'REGION_BAD_INPUT' : 'REGION_BAD_LEASE', regions: 0, leaseMs: 0};
      }
      if (clean.length === 0) { release('empty'); return {ok: true, code: null, regions: 0, leaseMs: 0}; }
      regions = clean;
      deadline = clock() + lease(leaseMs);
      return {ok: true, code: null, regions: clean.length, leaseMs: lease(leaseMs)};
    },
    renew(leaseMs) {
      expire();
      if (regions.length === 0) return {ok: false, code: 'REGION_NOT_CLAIMED', regions: 0, leaseMs: 0};
      deadline = clock() + lease(leaseMs);
      return {ok: true, code: null, regions: regions.length, leaseMs: lease(leaseMs)};
    },
    clearRegions: () => { release('cleared'); return true; },
    reportFault: reason => { faults.push(reason); release(`fault:js:${reason}`); return true; },
    reportReady: () => { readies.push(clock()); return true; },
    status,
    onTouchReleased(listener) {
      listeners.add(listener);
      return () => { listeners.delete(listener); };
    },
  };
}

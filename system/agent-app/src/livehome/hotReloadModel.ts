/**
 * Live UI auto hot reload, the app's half (pure: no React or React Native import, so node tests drive it).
 *
 * The broker hot-cuts every live-UI source file an agent saves (LiveUiAutoApplyQueue.java) and says so on the live
 * data bus as {@link HOT_RELOAD_TOPIC}: `applying` while a cut is queued or running, `live` between cuts, `done` when
 * the agent's turn ended. The desktop shows one small "updating" pill while it is `applying` (./HotReload.tsx).
 *
 * Every cut reloads the React runtime. The old runtime leaves a marker in the hot-cut snapshot right before it goes
 * ({@link CUT_MARKER}, src/native/hotCutInstall.ts); the new one sees it and, for a short settle window after its first
 * frame, runs each layout change under LayoutAnimation ({@link HOT_CUT_LAYOUT}): what moves glides, what appears
 * fades in. No container, no layout of its own: it works for whatever the agent wrote.
 */

export const HOT_RELOAD_TOPIC = 'liveui.applying';

export type HotReloadState = 'idle' | 'applying' | 'live' | 'done';

export interface HotReloadStatus {
  state: HotReloadState;
  /** The file the last edit touched (`src/…`), when the broker named one. */
  path: string | null;
  turn: string | null;
}

export const IDLE: HotReloadStatus = {state: 'idle', path: null, turn: null};

const STATES: readonly HotReloadState[] = ['applying', 'live', 'done'];

/** The broker's value, checked: anything unexpected reads as idle (no pill). */
export function parseHotReload(value: unknown): HotReloadStatus {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return IDLE;
  const v = value as Record<string, unknown>;
  const state = STATES.find(s => s === v.state);
  if (!state) return IDLE;
  return {
    state,
    path: typeof v.path === 'string' && v.path.length <= 240 ? v.path : null,
    turn: typeof v.turn === 'string' ? v.turn : null,
  };
}

/** The pill shows only while a cut is on its way. */
export function showsPill(status: HotReloadStatus): boolean {
  return status.state === 'applying';
}

/**
 * The transition every layout change gets right after a hot cut: a short fade for views that appear or go, a soft
 * spring for views that move or resize. Values are React Native's LayoutAnimation type/property names.
 */
export const HOT_CUT_LAYOUT = {
  duration: 300,
  create: {type: 'easeInEaseOut', property: 'opacity'},
  update: {type: 'spring', springDamping: 0.85},
  delete: {type: 'easeInEaseOut', property: 'opacity'},
} as const;

/** Snapshot surface of the "a hot cut is coming" marker (hotCutState.savePosition, scroll/<surface>). */
export const CUT_MARKER = 'livehome-hotcut';
/** A marker older than this is a leftover (a cut that never happened, a cold start much later): ignored. */
export const MARKER_FRESH_MS = 15_000;
/** How long after the new runtime's first frame layout changes keep animating. */
export const SETTLE_MS = 1_200;

/** The marker the old runtime writes right before a cut. */
export function cutMarker(now: number): {at: number} {
  return {at: Math.floor(now)};
}

/** True when this runtime came up from a hot cut a moment ago (a fresh marker), not from a cold start. */
export function cameFromCut(marker: unknown, now: number): boolean {
  if (marker === null || typeof marker !== 'object') return false;
  const at = (marker as {at?: unknown}).at;
  return typeof at === 'number' && Number.isFinite(at) && at <= now + 1_000 && now - at <= MARKER_FRESH_MS;
}

export const pillCopy = {
  en: {updating: 'Updating…'},
  zh: {updating: '正在热更新'},
} as const;

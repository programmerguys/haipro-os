/**
 * Routing for `LiveSysAppsRoot`: one React surface hosting four tools. The host opens it with an
 * initial `route` prop (e.g. a launcher shortcut for "Calculator"); inside, a tab bar switches tools
 * and hardware Back walks a small history before handing control back to the host. Pure reducer.
 */

export const SYS_APPS = ['clock', 'calc', 'files', 'settings'] as const;
export type SysApp = typeof SYS_APPS[number];

export interface RouteState {app: SysApp; history: SysApp[]}

export const HISTORY_MAX = 8;

/** Accepts the tool id or a few aliases a launcher/intent might pass; anything else opens the clock. */
export function parseRoute(raw: unknown): SysApp {
  if (typeof raw !== 'string') return 'clock';
  const key = raw.trim().toLowerCase();
  const aliases: Record<string, SysApp> = {
    clock: 'clock', timer: 'clock', stopwatch: 'clock', alarm: 'clock', worldclock: 'clock',
    calc: 'calc', calculator: 'calc', convert: 'calc',
    files: 'files', file: 'files', documents: 'files',
    settings: 'settings', prefs: 'settings', preferences: 'settings',
  };
  return Object.prototype.hasOwnProperty.call(aliases, key) ? aliases[key] : 'clock';
}

export const initialRoute = (raw?: unknown): RouteState => ({app: parseRoute(raw), history: []});

export function navigate(state: RouteState, app: SysApp): RouteState {
  if (!(SYS_APPS as readonly string[]).includes(app) || app === state.app) return state;
  return {app, history: [...state.history, state.app].slice(-HISTORY_MAX)};
}

/** `handled: false` means the stack is empty and Back belongs to the host (close the surface). */
export function back(state: RouteState): {state: RouteState; handled: boolean} {
  const previous = state.history.at(-1);
  if (!previous) return {state, handled: false};
  return {state: {app: previous, history: state.history.slice(0, -1)}, handled: true};
}

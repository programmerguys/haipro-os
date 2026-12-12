// SPDX-License-Identifier: Apache-2.0
/**
 * TakuAgent's restore contract (spec §3.4): which state cells the JS side keeps, how each is encoded, the order a
 * new generation reads them back in, and the throttled writers that keep them current. The table mirrors
 * spec/live-state/cells.json (the node test fails when they drift); the store is src/native/stateCells.ts.
 *
 * Restore order: session/current → nav/route → panel/* → composer (attachments; drafts and scroll anchors stay in
 * the hot-cut snapshot, src/chat/chatHotCutKeeper.ts) → composer focus → stream cursor. [runRestore] reads every
 * cell once, in that order, before the first consumer needs it; a cell that fails, expired or has a version this
 * code does not know is skipped and recorded, and never stops the cells after it. Consumers take their value once
 * per runtime ([AgentStateKeeper] `take*`), so a later remount does not jump back to stale state.
 *
 * Writes are cheap (one ~100-byte append to an mmap'd log, in memory) but some sources fire per frame or per
 * keystroke: focus and selection are written at most every 100 ms, the stream cursor every 500 ms, each with a
 * trailing write so the last value always lands, and [flush] writes what is pending (the app going to the
 * background). "Lossless" means every cell equals its last successful write (spec §3.7).
 *
 * Pure logic, no React import; src/state/agentState.ts binds it.
 */
import {utf8Length, type CellRead, type CellSpec, type ReadOutcome, type StateCells} from '../native/stateCells.ts';

export const MINUTE = 60_000;
export const HOUR = 60 * MINUTE;
export const DAY = 24 * HOUR;
export const ROUTE_MAX_SCREENS = 8;
export const ROUTE_PARAM_MAX_BYTES = 1024;
export const ATTACHMENTS_MAX = 8;
export const FOCUS_INTERVAL_MS = 100;
export const STREAM_INTERVAL_MS = 500;

export type SessionCell = {id: string};
export type RouteScreen = {name: string; params: Record<string, string>};
export type RouteCell = {stack: RouteScreen[]};
export type PanelCell = {open: string[]};
export type AttachmentsCell = {ids: string[]};
export type FocusCell = {focused: boolean; selStart: number; selEnd: number; imeVisible: boolean};
export type StreamCell = {brokerEpoch: string; seq: number};
export type RestoreReport = {atMs: number; totalMs: number; stages: Record<string, {outcome: ReadOutcome | 'skipped'; ms: number; count?: number}>};

const record = (value: unknown): Record<string, unknown> | null =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : null;
const nonEmpty = (value: unknown, max = 512): value is string => typeof value === 'string' && value.length > 0 && value.length <= max;
const strings = (value: unknown): string[] | null => Array.isArray(value) ? value.filter((v): v is string => typeof v === 'string') : null;
const count = (value: unknown): number | null => typeof value === 'number' && Number.isInteger(value) && value >= 0 ? value : null;

function routeParams(value: unknown): Record<string, string> {
  const out: Record<string, string> = {};
  for (const [k, v] of Object.entries(record(value) ?? {})) if (typeof v === 'string' && utf8Length(v) <= ROUTE_PARAM_MAX_BYTES) out[k] = v;
  return out;
}

function decodeRoute(payload: unknown): RouteCell | null {
  const stack = record(payload)?.stack;
  if (!Array.isArray(stack)) return null;
  const screens: RouteScreen[] = [];
  for (const item of stack) {
    const screen = record(item);
    if (!screen || !nonEmpty(screen.name, 128)) return null;
    screens.push({name: screen.name, params: routeParams(screen.params)});
  }
  return screens.length ? {stack: screens.slice(-ROUTE_MAX_SCREENS)} : null;
}

function decodeFocus(payload: unknown): FocusCell | null {
  const v = record(payload);
  if (!v || typeof v.focused !== 'boolean') return null;
  const a = count(v.selStart) ?? 0, b = count(v.selEnd) ?? 0;
  return {focused: v.focused, selStart: Math.min(a, b), selEnd: Math.max(a, b), imeVisible: v.imeVisible === true};
}

export const FUSION_PAGE_TABS = ['chat', 'apps', 'saved', 'settings'] as const;
export type FusionPageCell = {tab: typeof FUSION_PAGE_TABS[number]; stripOpen: boolean};

function decodeFusionPage(payload: unknown): FusionPageCell | null {
  const v = record(payload);
  const tab = v?.tab;
  if (typeof tab !== 'string' || !(FUSION_PAGE_TABS as readonly string[]).includes(tab)) return null;
  return {tab: tab as FusionPageCell['tab'], stripOpen: v?.stripOpen === true};
}

export type TaskPanelCell = {
  identity: string; open: boolean; expanded: string[]; focused: boolean; selStart: number; selEnd: number;
  anchor: string; offset: number; y: number; draftAt: number; pending: 'steer' | 'stop' | '';
};

function decodeTaskPanel(payload: unknown): TaskPanelCell | null {
  const v = record(payload);
  if (!v || !nonEmpty(v.identity, 1024) || typeof v.open !== 'boolean') return null;
  const a = count(v.selStart) ?? 0, b = count(v.selEnd) ?? 0;
  const pixels = (value: unknown) => typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : 0;
  return {identity: v.identity, open: v.open,
    expanded: (strings(v.expanded) ?? []).filter(id => nonEmpty(id, 256)).slice(-32),
    focused: v.focused === true, selStart: Math.min(a, b), selEnd: Math.max(a, b),
    anchor: nonEmpty(v.anchor, 256) ? v.anchor : '', offset: pixels(v.offset), y: pixels(v.y),
    draftAt: count(v.draftAt) ?? 0, pending: v.pending === 'steer' || v.pending === 'stop' ? v.pending : ''};
}

/** The JS cells of spec/live-state/cells.json, keyed by type. */
export const CELLS = {
  session: {type: 'session.current', version: 1, minRead: 1, maxBytes: 512, ttlMs: 0,
    decode: (p: unknown) => { const id = record(p)?.id; return nonEmpty(id, 256) ? {id} : null; },
    encode: (v: SessionCell) => ({id: v.id})} satisfies CellSpec<SessionCell>,
  route: {type: 'nav.route', version: 1, minRead: 1, maxBytes: 10240, ttlMs: DAY,
    decode: decodeRoute, encode: (v: RouteCell) => decodeRoute(v)} satisfies CellSpec<RouteCell>,
  panel: {type: 'panel.open', version: 1, minRead: 1, maxBytes: 1024, ttlMs: 10 * MINUTE,
    decode: (p: unknown) => { const open = strings(record(p)?.open); return open ? {open} : null; },
    encode: (v: PanelCell) => ({open: [...v.open]})} satisfies CellSpec<PanelCell>,
  taskPanel: {type: 'task.panel', version: 1, minRead: 1, maxBytes: 8192, ttlMs: 10 * MINUTE,
    decode: decodeTaskPanel, encode: (v: TaskPanelCell) => decodeTaskPanel(v)} satisfies CellSpec<TaskPanelCell>,
  attachments: {type: 'composer.attachments', version: 1, minRead: 1, maxBytes: 2048, ttlMs: DAY,
    decode: (p: unknown) => { const ids = strings(record(p)?.ids); return ids ? {ids: ids.slice(0, ATTACHMENTS_MAX)} : null; },
    encode: (v: AttachmentsCell) => ({ids: v.ids.slice(0, ATTACHMENTS_MAX)})} satisfies CellSpec<AttachmentsCell>,
  focus: {type: 'composer.focus', version: 1, minRead: 1, maxBytes: 256, ttlMs: 10 * MINUTE,
    decode: decodeFocus, encode: (v: FocusCell) => decodeFocus(v)} satisfies CellSpec<FocusCell>,
  stream: {type: 'stream.cursor', version: 1, minRead: 1, maxBytes: 256, ttlMs: HOUR,
    decode: (p: unknown) => { const v = record(p); const seq = count(v?.seq); return v && nonEmpty(v.brokerEpoch, 128) && seq !== null ? {brokerEpoch: v.brokerEpoch, seq} : null; },
    encode: (v: StreamCell) => ({brokerEpoch: v.brokerEpoch, seq: v.seq})} satisfies CellSpec<StreamCell>,
  restore: {type: 'liveos.restore', version: 1, minRead: 1, maxBytes: 2048, ttlMs: HOUR,
    decode: (p: unknown) => record(p) as RestoreReport | null, encode: (v: RestoreReport) => v} satisfies CellSpec<RestoreReport>,
  // Fusion FM-0: the -1 page's tab and run strip (FM-5 writes and restores it; no restore stage reads it before then).
  fusionPage: {type: 'fusion.page', version: 1, minRead: 1, maxBytes: 256, ttlMs: DAY,
    decode: decodeFusionPage, encode: (v: FusionPageCell) => decodeFusionPage(v)} satisfies CellSpec<FusionPageCell>,
};

export const keys = {
  session: 'session/current',
  route: 'nav/route',
  panel: (host: string) => `panel/${host}`,
  taskPanel: (host: string) => `task-panel/${host}`,
  attachments: (sessionId: string) => `composer/${sessionId}/attachments`,
  focus: (sessionId: string) => `composer/${sessionId}/focus`,
  stream: (sessionId: string) => `stream/${sessionId}`,
  restore: 'liveos/restore',
  fusionPage: 'fusion/page',
};

export const RESTORE_ORDER = ['session', 'route', 'panel', 'composer', 'focus', 'stream'] as const;
export type RestoreStage = typeof RESTORE_ORDER[number];

export type RestorePlan = {
  session: CellRead<SessionCell>;
  route: CellRead<RouteCell>;
  panels: Map<string, CellRead<PanelCell>>;
  attachments: CellRead<AttachmentsCell> | null;
  focus: CellRead<FocusCell> | null;
  stream: CellRead<StreamCell> | null;
  report: RestoreReport;
};

type Clocks = {now?: () => number; perfNow?: () => number};

const FAILED = <T,>(): CellRead<T> => ({outcome: 'failed', value: null});

/**
 * Reads every cell once, in [RESTORE_ORDER]. `stages` (tests) can replace a stage's reader to inject a failure.
 * The per-session cells belong to the restored session; without one their stages are `skipped`.
 */
export function runRestore(cells: StateCells, clocks: Clocks = {}, stages: Partial<Record<RestoreStage, () => void>> = {}): RestorePlan {
  const now = clocks.now ?? (() => Date.now());
  const perf = clocks.perfNow ?? (() => (typeof performance !== 'undefined' ? performance.now() : Date.now()));
  const plan: RestorePlan = {session: FAILED(), route: FAILED(), panels: new Map(), attachments: null, focus: null, stream: null,
    report: {atMs: now(), totalMs: 0, stages: {}}};
  const sessionId = () => plan.session.outcome === 'restored' ? plan.session.value!.id : '';
  const readers: Record<RestoreStage, () => ReadOutcome | 'skipped'> = {
    session: () => (plan.session = cells.read(keys.session, CELLS.session)).outcome,
    route: () => (plan.route = cells.read(keys.route, CELLS.route)).outcome,
    panel: () => {
      let outcome: ReadOutcome | 'skipped' = 'absent';
      for (const key of cells.keys('panel/')) {
        const read = cells.read(key, CELLS.panel);
        plan.panels.set(key.slice('panel/'.length), read);
        if (read.outcome === 'restored' || outcome === 'absent') outcome = read.outcome;
      }
      return outcome;
    },
    composer: () => sessionId() ? (plan.attachments = cells.read(keys.attachments(sessionId()), CELLS.attachments)).outcome : 'skipped',
    focus: () => sessionId() ? (plan.focus = cells.read(keys.focus(sessionId()), CELLS.focus)).outcome : 'skipped',
    stream: () => sessionId() ? (plan.stream = cells.read(keys.stream(sessionId()), CELLS.stream)).outcome : 'skipped',
  };
  const start = perf();
  for (const stage of RESTORE_ORDER) {
    const t0 = perf();
    let outcome: ReadOutcome | 'skipped';
    try {
      const injected = stages[stage];
      if (injected) injected();
      outcome = readers[stage]();
    } catch {
      outcome = 'failed';
    }
    plan.report.stages[stage] = {outcome, ms: Math.round((perf() - t0) * 100) / 100, ...(stage === 'panel' ? {count: plan.panels.size} : {})};
  }
  plan.report.totalMs = Math.round((perf() - start) * 100) / 100;
  return plan;
}

type Schedule = (callback: () => void, ms: number) => unknown;
type Cancel = (handle: unknown) => void;

/** A write of the latest value at most every `interval`, with a trailing write so the last one lands. */
function throttled(now: () => number, schedule: Schedule, cancel: Cancel, interval: number) {
  const last = new Map<string, number>();
  const pending = new Map<string, {write: () => void; handle: unknown}>();
  const run = (key: string, write: () => void) => { last.set(key, now()); write(); };
  return {
    submit(key: string, write: () => void) {
      const queued = pending.get(key);
      const wait = interval - (now() - (last.get(key) ?? -Infinity));
      if (wait <= 0) {
        if (queued) { cancel(queued.handle); pending.delete(key); }
        run(key, write);
        return;
      }
      if (queued) { queued.write = write; return; }
      const entry = {write, handle: undefined as unknown};
      entry.handle = schedule(() => { pending.delete(key); run(key, entry.write); }, wait);
      pending.set(key, entry);
    },
    flush() {
      for (const [key, entry] of [...pending]) { cancel(entry.handle); pending.delete(key); run(key, entry.write); }
    },
  };
}

export type KeeperOptions = Clocks & {schedule?: Schedule; cancel?: Cancel; focusIntervalMs?: number; streamIntervalMs?: number};

/**
 * Restores on first use and keeps the cells current. Every method is a no-op returning false/null when the store
 * is unavailable (web, gallery, an APK without PR B1's StateInstaller).
 */
export function createAgentStateKeeper(cells: StateCells, options: KeeperOptions = {}) {
  const now = options.now ?? (() => Date.now());
  const schedule = options.schedule ?? ((cb: () => void, ms: number) => setTimeout(cb, ms));
  const cancel = options.cancel ?? ((handle: unknown) => clearTimeout(handle as ReturnType<typeof setTimeout>));
  const focusWrites = throttled(now, schedule, cancel, options.focusIntervalMs ?? FOCUS_INTERVAL_MS);
  const streamWrites = throttled(now, schedule, cancel, options.streamIntervalMs ?? STREAM_INTERVAL_MS);
  let plan: RestorePlan | null = null;
  const taken = new Set<string>();
  const lastWritten = new Map<string, string>();

  function restored(): RestorePlan {
    if (plan) return plan;
    plan = runRestore(cells, options);
    if (cells.available()) cells.write(keys.restore, CELLS.restore, plan.report);
    return plan;
  }
  /** Writes unless the same value was the last successful write of this runtime. */
  function put<T>(key: string, spec: CellSpec<T>, value: T): boolean {
    restored();
    let json: string;
    try { json = JSON.stringify(spec.encode(value)); } catch { return false; }
    if (lastWritten.get(key) === json) return true;
    const ok = cells.write(key, spec, value);
    if (ok) lastWritten.set(key, json);
    return ok;
  }
  function clear(key: string, spec: CellSpec<unknown>): boolean {
    restored();
    if (lastWritten.get(key) === '') return true;
    const ok = cells.clear(key, spec);
    if (ok) lastWritten.set(key, '');
    return ok;
  }
  function takeOnce<T>(name: string, read: () => T | null): T | null {
    if (taken.has(name)) return null;
    taken.add(name);
    return read();
  }

  return {
    get available() { return cells.available(); },
    /** The restore run (performed on first use). */
    plan: restored,

    sessionSelected(id: string): boolean {
      return id ? put(keys.session, CELLS.session, {id}) : false;
    },
    /** A new, empty conversation is open: nothing to come back to but the main one. */
    sessionCleared(): boolean {
      return clear(keys.session, CELLS.session as CellSpec<unknown>);
    },
    /** The conversation the previous generation showed, once per runtime. */
    takeSession(): string | null {
      return takeOnce('session', () => restored().session.value?.id ?? null);
    },

    routeChanged(stack: readonly RouteScreen[]): boolean {
      const value = decodeRoute({stack});
      return value ? put(keys.route, CELLS.route, value) : false;
    },
    takeRoute(): RouteScreen[] | null {
      return takeOnce('route', () => restored().route.value?.stack ?? null);
    },

    panelsChanged(host: string, open: readonly string[]): boolean {
      if (!host) return false;
      return open.length ? put(keys.panel(host), CELLS.panel, {open: [...open]}) : clear(keys.panel(host), CELLS.panel as CellSpec<unknown>);
    },
    takePanels(host: string): string[] | null {
      return takeOnce(`panel/${host}`, () => restored().panels.get(host)?.value?.open ?? null);
    },

    attachmentsChanged(sessionId: string, ids: readonly string[]): boolean {
      if (!sessionId) return false;
      return ids.length ? put(keys.attachments(sessionId), CELLS.attachments, {ids: [...ids]})
        : clear(keys.attachments(sessionId), CELLS.attachments as CellSpec<unknown>);
    },
    /** The attachment refs the previous generation had pending for `sessionId` (a check: native owns the files). */
    takeAttachments(sessionId: string): string[] | null {
      return takeOnce(`attachments/${sessionId}`, () => {
        const p = restored();
        return p.session.value?.id === sessionId ? p.attachments?.value?.ids ?? null : null;
      });
    },

    /** Focus and selection of the composer; written at most every 100 ms, the last change always lands. */
    focusChanged(sessionId: string, focus: FocusCell): void {
      if (!sessionId) return;
      const value = decodeFocus(focus);
      if (!value) return;
      restored();
      focusWrites.submit(keys.focus(sessionId), () => { put(keys.focus(sessionId), CELLS.focus, value); });
    },
    takeFocus(sessionId: string): FocusCell | null {
      return takeOnce(`focus/${sessionId}`, () => {
        const p = restored();
        return p.session.value?.id === sessionId ? p.focus?.value ?? null : null;
      });
    },

    /** The last reply event applied for `sessionId`; written at most every 500 ms. */
    streamApplied(sessionId: string, brokerEpoch: string, seq: number): void {
      if (!sessionId || !brokerEpoch || !Number.isInteger(seq) || seq < 0) return;
      restored();
      streamWrites.submit(keys.stream(sessionId), () => { put(keys.stream(sessionId), CELLS.stream, {brokerEpoch, seq}); });
    },
    takeStream(sessionId: string): StreamCell | null {
      return takeOnce(`stream/${sessionId}`, () => {
        const p = restored();
        return p.session.value?.id === sessionId ? p.stream?.value ?? null : null;
      });
    },

    /** Writes every pending throttled value now (the app is going to the background). */
    flush(): void {
      focusWrites.flush();
      streamWrites.flush();
    },
  };
}

export type AgentStateKeeper = ReturnType<typeof createAgentStateKeeper>;

/**
 * A fresh subscription's first snapshot is behind what the previous generation already showed, in the same broker
 * epoch: the broker regressed (a rollback of its own state), so the screen must resync rather than show less.
 */
export function streamRegressed(remembered: StreamCell | null, brokerEpoch: string | undefined, seq: number): boolean {
  return !!remembered && !!brokerEpoch && remembered.brokerEpoch === brokerEpoch && seq < remembered.seq;
}

/** The screen stack of a React Navigation state (expo-router's root navigator), deepest single-route wrappers skipped. */
export function routeStack(state: unknown): RouteScreen[] {
  let current = record(state);
  for (let depth = 0; current && depth < 8; depth += 1) {
    const routes = Array.isArray(current.routes) ? current.routes.map(record).filter((r): r is Record<string, unknown> => !!r) : [];
    const nested = routes.length === 1 ? record(routes[0].state) : null;
    if (nested && typeof routes[0].name === 'string' && routes[0].name.startsWith('__')) { current = nested; continue; }
    return routes.filter(r => nonEmpty(r.name, 128)).map(r => ({name: r.name as string, params: routeParams(r.params)})).slice(-ROUTE_MAX_SCREENS);
  }
  return [];
}

/** The expo-router pathname of a route name (`index` → `/`, `settings/index` → `/settings`). */
export function routePath(name: string): string {
  const path = name.replace(/(^|\/)index$/, '');
  return `/${path}`;
}

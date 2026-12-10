// SPDX-License-Identifier: Apache-2.0
/**
 * Where the Fusion -1 page is: which of its four tabs shows and whether the run strip is expanded (Fusion contract
 * §3.6). The pair lives in the state cell `fusion.page` (src/state/restoreContract.ts, spec/live-state/cells.json),
 * so a hot cut, a rollback or a `kill -9` puts the user back on the tab they were on, with the chat's draft still
 * there. Pure logic, no React or Expo import: `page/pageBinding.ts` binds it to the app's StateCells.
 *
 * It also takes arrivals: Home asking the page for a tab or for the expanded strip (a tap on the Mac fleet widget,
 * FusionSeams.HomeRequest.MinusOne). An arrival comes through the Live-OS call `fusion.page.arrival.wait`, which a
 * native Fusion part registers; on a runtime without it the watcher stops at once and costs nothing.
 */
import type {LiveOs, LiveOsAnswer} from '../native/liveOs';
import type {CellRead, CellSpec} from '../native/stateCells';
import {CELLS, FUSION_PAGE_TABS, keys, type FusionPageCell} from '../state/restoreContract.ts';

export type FusionTab = FusionPageCell['tab'];
export type PageState = Readonly<FusionPageCell>;

export const TABS: readonly FusionTab[] = FUSION_PAGE_TABS;
export const INITIAL_PAGE: PageState = Object.freeze({tab: 'chat', stripOpen: false});

export type PageEvent =
  | {type: 'tab'; tab: FusionTab}
  /** Toggles, or sets when `open` is given. */
  | {type: 'strip'; open?: boolean}
  /** Home's request for this page: a tab to open (null or unknown: stay) and whether to expand the strip. */
  | {type: 'arrive'; tab?: string | null; expandStrip?: boolean};

export const isTab = (value: unknown): value is FusionTab => typeof value === 'string' && (TABS as readonly string[]).includes(value);

export function reducePage(state: PageState, event: PageEvent): PageState {
  let next: PageState = state;
  if (event.type === 'tab') next = isTab(event.tab) ? {...state, tab: event.tab} : state;
  else if (event.type === 'strip') next = {...state, stripOpen: event.open ?? !state.stripOpen};
  // An arrival never closes the strip: it only asks for more to be shown.
  else next = {tab: isTab(event.tab) ? event.tab : state.tab, stripOpen: state.stripOpen || event.expandStrip === true};
  return next.tab === state.tab && next.stripOpen === state.stripOpen ? state : next;
}

/** The part of StateCells the page needs; null (web, the gallery, an APK without StateCells) keeps state in memory. */
export interface PageCells {
  read<T>(key: string, spec: CellSpec<T>): CellRead<T>;
  write<T>(key: string, spec: CellSpec<T>, value: T): boolean;
}

export function createPageStore(cells: PageCells | null) {
  let state: PageState = INITIAL_PAGE;
  if (cells) {
    const restored = cells.read(keys.fusionPage, CELLS.fusionPage);
    if (restored.outcome === 'restored' && restored.value) state = {tab: restored.value.tab, stripOpen: restored.value.stripOpen};
  }
  const listeners = new Set<() => void>();
  return {
    get: (): PageState => state,
    dispatch(event: PageEvent): PageState {
      const next = reducePage(state, event);
      if (next === state) return state;
      state = next;
      // One ~40-byte write per tab change; a failed write only costs the restore, never the page.
      if (cells) cells.write(keys.fusionPage, CELLS.fusionPage, {tab: next.tab, stripOpen: next.stripOpen});
      for (const listener of [...listeners]) {
        try { listener(); } catch { /* one listener's error must not stop the others */ }
      }
      return state;
    },
    subscribe(listener: () => void): () => void {
      listeners.add(listener);
      return () => { listeners.delete(listener); };
    },
  };
}

export type PageStore = ReturnType<typeof createPageStore>;

// ---------------------------------------------------------------- arrivals from Home

export const ARRIVAL_WAIT = 'fusion.page.arrival.wait';
export const ARRIVAL_WAIT_MS = 25_000;
/** An arrival found already waiting when the page mounts is acted on only this fresh (a cold start from the widget). */
export const ARRIVAL_FRESH_MS = 5_000;

export interface PageArrival {sequence: number; tab: FusionTab | null; expandStrip: boolean; ageMs: number}

/** `{ok, arrival: {sequence, tab, expandStrip, ageMs} | null, timedOut}` → the arrival, or null. Never throws. */
export function parseArrival(answer: LiveOsAnswer): PageArrival | null {
  if (!answer.ok) return null;
  const raw = (answer as Record<string, unknown>).arrival;
  if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const value = raw as Record<string, unknown>;
  const sequence = value.sequence;
  if (typeof sequence !== 'number' || !Number.isInteger(sequence) || sequence < 0) return null;
  const ageMs = typeof value.ageMs === 'number' && Number.isFinite(value.ageMs) && value.ageMs >= 0 ? value.ageMs : Number.POSITIVE_INFINITY;
  return {sequence, tab: isTab(value.tab) ? value.tab : null, expandStrip: value.expandStrip === true, ageMs};
}

/** Codes that mean "this runtime has no arrival call": the watcher stops instead of retrying. */
const ABSENT = new Set(['LIVEOS_UNAVAILABLE', 'LIVEOS_UNKNOWN_CALL']);

export interface ArrivalOptions {
  retryMs?: number;
  sleep?: (ms: number) => Promise<void>;
  now?: () => number;
}

/** A wait that comes back empty sooner than this did not wait: the watcher pauses instead of asking again at once. */
const EMPTY_WAIT_FLOOR_MS = 1_000;

/**
 * Follows Home's arrivals while the page is mounted. The first answer only tells where the sequence stands: it is
 * applied when it is fresh (the page was started by that very request), otherwise skipped, so a reload never replays
 * an old "expand". Returns `stop`.
 */
export function watchArrivals(liveOs: Pick<LiveOs, 'callAsync'>, apply: (arrival: PageArrival) => void, options: ArrivalOptions = {}): () => void {
  const retryMs = options.retryMs ?? 2_000;
  const sleep = options.sleep ?? ((ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms)));
  const now = options.now ?? (() => Date.now());
  let stopped = false;
  void (async () => {
    let after = -1;
    let first = true;
    while (!stopped) {
      const asked = now();
      let answer: LiveOsAnswer;
      try { answer = await liveOs.callAsync(ARRIVAL_WAIT, {after, timeoutMs: first ? 0 : ARRIVAL_WAIT_MS}); }
      catch { answer = {ok: false, code: 'LIVEOS_CALL_FAILED'}; }
      if (stopped) return;
      if (!answer.ok) {
        if (ABSENT.has(answer.code)) return;
        await sleep(retryMs);
        continue;
      }
      const arrival = parseArrival(answer);
      const fresh = arrival !== null && arrival.sequence > after;
      if (arrival && fresh) {
        after = arrival.sequence;
        if (!first || arrival.ageMs <= ARRIVAL_FRESH_MS) {
          try { apply(arrival); } catch { /* the page's reducer does not throw; a listener's error ends here */ }
        }
      } else if (!first && now() - asked < EMPTY_WAIT_FLOOR_MS) {
        await sleep(retryMs);
      }
      first = false;
    }
  })();
  return () => { stopped = true; };
}

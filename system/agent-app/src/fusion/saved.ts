// SPDX-License-Identifier: Apache-2.0
/**
 * The Saved tab's view model (Fusion contract §3.6): one list that reads the Fusion saved store and Notebook's
 * screenshots together, as the broker's `fusion/saved/list` merges them (FM-4: FusionSavedUnion, skill reference
 * `haipro-fusion/references/saved.md`). Pure logic, no React or Expo import, so node tests drive it.
 *
 * The list only pulls: a page when the tab opens, the next page when its end is reached, a new first page 300 ms after
 * the search text stops changing. Answers that arrive for an earlier search, or for a page asked before the search
 * changed, are dropped, so the rows on screen always belong to the text in the search box. Without FM-4's group in
 * the broker the tab shows its empty state; it never reports that as an error.
 *
 * A list item carries a title and a 200-character preview; the whole text of a text or link item comes from
 * `fusion/saved/get` when its row is opened. Nothing here can open a file, an image or a Notebook entry with the
 * app that owns it: the broker has no action for that yet, so such a row opens in place and says so.
 */

export type SavedKind = 'text' | 'link' | 'file' | 'image' | 'screen' | 'notebook';
const KINDS = new Set<string>(['text', 'link', 'file', 'image', 'screen', 'notebook']);

/** FusionSavedUnion.MAX_LIMIT is 50; a page of 30 fills two screens. */
export const SAVED_PAGE_SIZE = 30;
export const SEARCH_DEBOUNCE_MS = 300;
/** The broker reads at most 200 characters of `query`. */
export const SAVED_QUERY_MAX = 120;
/** The newest entry is outlined while it is this fresh: what the user just put there is the first thing they look for. */
export const SAVED_FRESH_MS = 2 * 60_000;

export interface SavedItem {
  id: string;
  kind: SavedKind;
  /** What the row shows on its two lines: a text item's own words, anything else's title. */
  title: string;
  /** The beginning of the text (a text or link item) or Notebook's summary, shown when the row is opened. */
  preview: string;
  /** What the user typed when they saved it. */
  note: string;
  url: string;
  /** The app it came from, as the store labels it. */
  source: string;
  savedAt: number;
  /** The text was cut when it was saved (longer than the text menu keeps). */
  cut: boolean;
}

export interface SavedPage {
  items: SavedItem[];
  nextOffset: number | null;
  /** Notebook did not answer this time (slow or absent): the page holds the store's items only. */
  notebookMissing: boolean;
}

type Json = Record<string, unknown>;
const isRecord = (v: unknown): v is Json => v !== null && typeof v === 'object' && !Array.isArray(v);
const text = (v: unknown, max: number): string => typeof v === 'string' ? v.trim().slice(0, max) : '';
const oneLine = (v: unknown, max: number): string => text(v, max * 4).replace(/\s+/g, ' ').slice(0, max);
const time = (v: unknown): number => typeof v === 'number' && Number.isFinite(v) && v > 0 ? Math.floor(v) : 0;

function hostOf(url: string): string {
  const match = /^[a-z][a-z0-9+.-]*:\/\/([^/?#\s]+)/i.exec(url);
  return match ? match[1].replace(/^www\./i, '') : '';
}

function item(raw: unknown): SavedItem | null {
  if (!isRecord(raw)) return null;
  const id = text(raw.id, 160);
  const kind = raw.kind;
  if (!id || typeof kind !== 'string' || !KINDS.has(kind)) return null;
  const preview = oneLine(raw.preview ?? raw.summary, 400);
  const url = /^https?:\/\//i.test(text(raw.url, 2048)) ? text(raw.url, 2048) : '';
  const named = oneLine(raw.title, 240) || oneLine(raw.name, 240);
  // A text item is its words: the store's title is only their first line.
  const title = (kind === 'text' ? preview || named : named) || (kind === 'link' ? hostOf(url) || url : '') || preview;
  return {
    id, kind: kind as SavedKind, title, preview, note: oneLine(raw.note, 500), url, source: oneLine(raw.sourceLabel, 60),
    savedAt: time(raw.savedAt), cut: raw.cut === true,
  };
}

/**
 * One `fusion/saved/list` answer (`{items, offset, limit, hasMore, notebook}`) as the page asked at [offset]. Rows it
 * cannot read are dropped, never shown.
 */
export function parseSavedPage(value: unknown, offset: number): SavedPage {
  const record = isRecord(value) ? value : {};
  const rows = Array.isArray(record.items) ? record.items : [];
  const items: SavedItem[] = [];
  const seen = new Set<string>();
  for (const raw of rows) {
    const parsed = item(raw);
    if (!parsed || seen.has(savedKey(parsed))) continue;
    seen.add(savedKey(parsed));
    items.push(parsed);
  }
  // The next page starts after what this answer held, whether or not every row of it could be read.
  const nextOffset = record.hasMore === true && rows.length > 0 ? offset + rows.length : null;
  return {items, nextOffset, notebookMissing: record.notebook === 'timeout' || record.notebook === 'unavailable'};
}

/** The whole text of a text or link item from a `fusion/saved/get` answer, or null when it carries none. */
export function parseSavedText(value: unknown): string | null {
  const body = isRecord(value) && typeof value.text === 'string' ? value.text.trim() : '';
  return body ? body.slice(0, 200_000) : null;
}

/** A stable React key: Notebook entries keep ids of their own, which may collide with the store's. */
export const savedKey = (entry: Pick<SavedItem, 'id' | 'kind'>): string => `${entry.kind}/${entry.id}`;

export const normalizeQuery = (raw: string): string => raw.replace(/\s+/g, ' ').trim().slice(0, SAVED_QUERY_MAX);

export function listArgs(query: string, offset: number, limit: number = SAVED_PAGE_SIZE): Json {
  return {limit, offset, ...(query ? {query} : {})};
}

/** Whether opening the row fetches the item's whole text (`fusion/saved/get` takes the store's own ids only). */
export function hasFullText(entry: Pick<SavedItem, 'kind'>): boolean {
  return entry.kind === 'text' || entry.kind === 'link';
}

/** The DS icon for an entry (page/pageIcons.ts names). */
export function savedIcon(entry: Pick<SavedItem, 'kind'>): 'at' | 'link' | 'image' | 'document' {
  return entry.kind === 'text' ? 'at' : entry.kind === 'link' ? 'link' : entry.kind === 'file' ? 'document' : 'image';
}

/** Whether [entry], the first of the list, is the one the user just saved. */
export function isFresh(entry: Pick<SavedItem, 'savedAt'>, index: number, now: number): boolean {
  return index === 0 && entry.savedAt > 0 && now - entry.savedAt < SAVED_FRESH_MS && now - entry.savedAt > -SAVED_FRESH_MS;
}

const pad = (n: number) => String(n).padStart(2, '0');
const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** `刚刚` · `今天 16:20` · `昨天` · `12月3日` (and `2025年12月3日` for another year), in the phone's own time zone. */
export function savedWhen(now: number, at: number, language: 'en' | 'zh'): string {
  if (!(at > 0)) return '';
  const zh = language === 'zh';
  if (Math.abs(now - at) < 60_000) return zh ? '刚刚' : 'Just now';
  const then = new Date(at), today = new Date(now);
  const dayOf = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const days = Math.round((dayOf(today) - dayOf(then)) / 86_400_000);
  if (days === 0) return `${zh ? '今天' : 'Today'} ${pad(then.getHours())}:${pad(then.getMinutes())}`;
  if (days === 1) return zh ? '昨天' : 'Yesterday';
  if (then.getFullYear() === today.getFullYear()) return zh ? `${then.getMonth() + 1}月${then.getDate()}日` : `${MONTHS[then.getMonth()]} ${then.getDate()}`;
  return zh ? `${then.getFullYear()}年${then.getMonth() + 1}月${then.getDate()}日` : `${MONTHS[then.getMonth()]} ${then.getDate()}, ${then.getFullYear()}`;
}

export interface SavedWords {kindText: string; kindLink: string; kindFile: string; kindImage: string; kindScreen: string; notebook: string}

/** The row's second line: `浏览器 · 文字 · 刚刚`. Parts the store did not record are left out, never guessed. */
export function savedMeta(entry: SavedItem, now: number, language: 'en' | 'zh', words: SavedWords): string {
  const what = entry.kind === 'text' ? words.kindText : entry.kind === 'link' ? words.kindLink : entry.kind === 'file' ? words.kindFile
    : entry.kind === 'image' ? words.kindImage : words.kindScreen;
  const where = entry.source || (entry.kind === 'notebook' ? words.notebook : '');
  return [where, what, savedWhen(now, entry.savedAt, language)].filter(Boolean).join(' · ');
}

// ---------------------------------------------------------------- the list, its paging and its search

export interface SavedListState {
  /** The search the rows belong to. */
  query: string;
  items: SavedItem[];
  /** `idle`: showing what it has. `loading`: the first page of [query] is out. `more`: a further page is out. */
  phase: 'idle' | 'loading' | 'more';
  nextOffset: number | null;
  /** The last request failed (the rows it had stay); cleared by the next answer. */
  failed: boolean;
  /** The broker has no saved store (FM-4 not installed): the tab shows its empty state. */
  absent: boolean;
  /** Whether a first page for [query] has been answered at all. */
  loaded: boolean;
  /** Notebook's part is missing from what is shown. */
  notebookMissing: boolean;
  /** When this state was reached (ms): the clock the rows' "just now" and "today" are read against. */
  at: number;
}

export interface SavedListOptions {
  fetch: (args: Json) => Promise<unknown>;
  /** True for an error that means "no saved store here". */
  absent?: (error: unknown) => boolean;
  debounceMs?: number;
  setTimer?: (run: () => void, ms: number) => unknown;
  clearTimer?: (handle: unknown) => void;
  now?: () => number;
  onChange?: (state: SavedListState) => void;
}

/**
 * The list's request coordinator. Every request carries the ticket of the search it was made for; an answer whose
 * ticket is not the current one is dropped. `dispose` drops everything still out, so a tab that was left holds no
 * timer and applies no late answer.
 */
export function createSavedList(options: SavedListOptions) {
  const debounceMs = options.debounceMs ?? SEARCH_DEBOUNCE_MS;
  const setTimer = options.setTimer ?? ((run: () => void, ms: number) => setTimeout(run, ms));
  const clearTimer = options.clearTimer ?? ((handle: unknown) => clearTimeout(handle as ReturnType<typeof setTimeout>));
  const clock = options.now ?? (() => Date.now());
  let state: SavedListState = {query: '', items: [], phase: 'idle', nextOffset: null, failed: false, absent: false, loaded: false, notebookMissing: false, at: clock()};
  let ticket = 0;
  let timer: unknown = null;
  let disposed = false;

  const publish = (next: SavedListState) => {
    state = {...next, at: clock()};
    if (!disposed) options.onChange?.(state);
  };

  async function load(query: string, offset: number, mine: number) {
    let page: SavedPage | null = null, failure: unknown = null;
    try { page = parseSavedPage(await options.fetch(listArgs(query, offset)), offset); } catch (error) { failure = error ?? new Error('failed'); }
    if (disposed || mine !== ticket) return;
    if (!page) {
      const absent = options.absent?.(failure) === true;
      publish({...state, phase: 'idle', failed: !absent, absent, loaded: state.loaded || absent, ...(absent ? {items: [], nextOffset: null, notebookMissing: false} : {})});
      return;
    }
    const known = new Set(offset === 0 ? [] : state.items.map(savedKey));
    const items = offset === 0 ? page.items : [...state.items, ...page.items.filter(entry => !known.has(savedKey(entry)))];
    publish({...state, query, items, phase: 'idle', nextOffset: page.nextOffset, failed: false, absent: false, loaded: true,
      notebookMissing: offset === 0 ? page.notebookMissing : state.notebookMissing || page.notebookMissing});
  }

  const start = (query: string) => {
    ticket += 1;
    // The rows of the previous search stay until the new ones arrive: the list never flashes empty while typing.
    publish({...state, query, phase: 'loading', failed: false});
    void load(query, 0, ticket);
  };

  return {
    get: (): SavedListState => state,
    /** Loads the first page (the tab opened, or pull to refresh). */
    refresh(): void {
      if (disposed) return;
      if (timer !== null) { clearTimer(timer); timer = null; }
      start(state.query);
    },
    /** The search box changed: a new first page once the text has been still for the debounce. */
    setQuery(raw: string): void {
      if (disposed) return;
      const query = normalizeQuery(raw);
      if (timer !== null) { clearTimer(timer); timer = null; }
      if (query === state.query && state.phase !== 'loading') return;
      timer = setTimer(() => { timer = null; if (!disposed) start(query); }, debounceMs);
    },
    /** The end of the list came into view. */
    loadMore(): void {
      if (disposed || state.phase !== 'idle' || state.nextOffset === null || timer !== null) return;
      publish({...state, phase: 'more', failed: false});
      void load(state.query, state.nextOffset, ticket);
    },
    dispose(): void {
      disposed = true;
      ticket += 1;
      if (timer !== null) { clearTimer(timer); timer = null; }
    },
  };
}

export type SavedList = ReturnType<typeof createSavedList>;

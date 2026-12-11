/**
 * The live data bus on the JS side (`haipro.live-data/1`): fast-changing values any live surface reads by topic: a
 * flight's gate, a countdown target, focus state, the next meeting, the weather, the feed's cards (`feed.cards`).
 *
 * It replaces the prefab Feed and Panel templates' data half. An Agent writes a surface's code once (`liveui/write` +
 * `liveui/apply`) and from then on only moves its numbers here (`livedata/set` on the broker, or `set` in-app), with
 * no compile, no hot patch and no re-render of anything that did not subscribe to that topic.
 *
 * Native: `TakuLiveData` (modules/taku-agent liveshell/data/: LiveDataBus.kt merges the broker's
 * `files/live_data/bus.json` with the app's own `local.json`). Without it (web, gallery, an older APK) the store still
 * works in memory, so a surface renders its fallbacks and in-app writes.
 *
 * Pure: no React or Expo import (liveShellNative.ts binds it, useLiveData.ts is the hook). Never throws.
 */
export const LIVE_DATA_SCHEMA = 'haipro.live-data/1';
/** Mirrors LiveDataBus.kt and LiveDataActions.java. */
export const TOPIC = /^[a-z][a-z0-9_.-]{0,63}$/;
export const MAX_TOPICS = 64;
export const MAX_VALUE_CHARS = 8 * 1024;

export type LiveValue = null | boolean | number | string | LiveValue[] | {[key: string]: LiveValue};
export type LiveEntry = {value: LiveValue; at: number; ttlMs: number; source: string};
export type LiveSnapshot = Readonly<Record<string, LiveEntry>>;
export type SetResult = {ok: boolean; code: string | null};

type Subscription = {remove(): void};
export type LiveDataNative = {
  snapshot?: () => unknown;
  set?: (topic: string, valueJson: string | null, ttlMs: number | null) => unknown;
  addListener?: (event: 'onLiveData', listener: (payload: unknown) => void) => Subscription;
};

export type LiveDataStore = {
  /** Whether the native bus is there (false: in memory only). */
  native(): boolean;
  get<T extends LiveValue = LiveValue>(topic: string): T | undefined;
  entry(topic: string): LiveEntry | undefined;
  snapshot(): LiveSnapshot;
  /** Writes a topic (`null` clears it). [ttlMs] > 0 lets it expire on its own. */
  set(topic: string, value: LiveValue, options?: {ttlMs?: number}): SetResult;
  /** Calls [listener] whenever [topic] changes; `*` hears every change. Returns the unsubscribe. */
  subscribe(topic: string, listener: () => void): () => void;
  /** Drops the native subscription (tests, hot cuts). */
  dispose(): void;
};

const isRecord = (value: unknown): value is Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value);

/** Parses one bus document (`{schema, topics: {name: {value, at, ttlMs, source}}}`), dropping anything malformed. */
export function decodeLiveSnapshot(raw: unknown, now: number = Date.now()): Record<string, LiveEntry> {
  let doc = raw;
  if (typeof raw === 'string') { try { doc = JSON.parse(raw); } catch { return {}; } }
  if (!isRecord(doc) || doc.schema !== LIVE_DATA_SCHEMA || !isRecord(doc.topics)) return {};
  const out: Record<string, LiveEntry> = {};
  for (const [name, item] of Object.entries(doc.topics)) {
    if (Object.keys(out).length >= MAX_TOPICS) break;
    if (!TOPIC.test(name) || !isRecord(item) || !('value' in item) || item.value === null) continue;
    const at = typeof item.at === 'number' && Number.isFinite(item.at) ? item.at : 0;
    const ttlMs = typeof item.ttlMs === 'number' && Number.isFinite(item.ttlMs) && item.ttlMs > 0 ? item.ttlMs : 0;
    if (ttlMs > 0 && now >= at + ttlMs) continue;
    out[name] = {value: item.value as LiveValue, at, ttlMs, source: typeof item.source === 'string' ? item.source : 'broker'};
  }
  return out;
}

/** The checks native makes, so a bad write fails here with a reason. Null when it may be written. */
export function refuseWrite(topic: string, value: LiveValue): string | null {
  if (typeof topic !== 'string' || !TOPIC.test(topic)) return 'BAD_TOPIC';
  if (value === null) return null;
  let json: string;
  try { json = JSON.stringify(value); } catch { return 'BAD_VALUE'; }
  if (json === undefined) return 'BAD_VALUE';
  return json.length > MAX_VALUE_CHARS ? 'VALUE_TOO_LARGE' : null;
}

export function createLiveDataStore(native: LiveDataNative | null | undefined, clock: () => number = Date.now): LiveDataStore {
  let topics: Record<string, LiveEntry> = {};
  const listeners = new Map<string, Set<() => void>>();

  const notify = (changed: Iterable<string>) => {
    const all = listeners.get('*');
    for (const name of changed) for (const fn of listeners.get(name) ?? []) { try { fn(); } catch { /* a listener never breaks the bus */ } }
    if (all) for (const fn of all) { try { fn(); } catch { /* idem */ } }
  };
  const replace = (next: Record<string, LiveEntry>) => {
    const changed = new Set<string>();
    for (const name of new Set([...Object.keys(topics), ...Object.keys(next)])) {
      const a = topics[name], b = next[name];
      if (!a || !b || a.at !== b.at || JSON.stringify(a.value) !== JSON.stringify(b.value)) changed.add(name);
    }
    topics = next;
    if (changed.size) notify(changed);
  };

  let subscription: Subscription | null = null;
  if (native?.snapshot) {
    try { topics = decodeLiveSnapshot(native.snapshot(), clock()); } catch { topics = {}; }
  }
  if (native?.addListener) {
    try {
      subscription = native.addListener('onLiveData', payload => {
        replace(decodeLiveSnapshot(isRecord(payload) ? payload.json : payload, clock()));
      });
    } catch { subscription = null; }
  }

  const live = (name: string): LiveEntry | undefined => {
    const entry = topics[name];
    if (!entry) return undefined;
    if (entry.ttlMs > 0 && clock() >= entry.at + entry.ttlMs) return undefined;
    return entry;
  };

  return {
    native: () => !!native?.snapshot,
    get: <T extends LiveValue = LiveValue>(topic: string) => live(topic)?.value as T | undefined,
    entry: live,
    snapshot: () => {
      const out: Record<string, LiveEntry> = {};
      for (const name of Object.keys(topics)) { const entry = live(name); if (entry) out[name] = entry; }
      return Object.freeze(out);
    },
    set(topic, value, options = {}) {
      const refused = refuseWrite(topic, value);
      if (refused) return {ok: false, code: refused};
      const ttlMs = Math.max(0, Math.floor(options.ttlMs ?? 0));
      if (native?.set) {
        try {
          const answer = native.set(topic, value === null ? null : JSON.stringify(value), ttlMs);
          if (isRecord(answer) && answer.ok === false) return {ok: false, code: typeof answer.code === 'string' ? answer.code : 'SET_FAILED'};
        } catch { return {ok: false, code: 'SET_FAILED'}; }
      }
      // Native echoes the merged view through onLiveData; apply locally too, so the writer sees it this frame.
      const next = {...topics};
      if (value === null) delete next[topic];
      else next[topic] = {value, at: clock(), ttlMs, source: 'app'};
      replace(next);
      return {ok: true, code: null};
    },
    subscribe(topic, listener) {
      const set = listeners.get(topic) ?? new Set();
      set.add(listener);
      listeners.set(topic, set);
      return () => { set.delete(listener); if (set.size === 0) listeners.delete(topic); };
    },
    dispose() {
      try { subscription?.remove(); } catch { /* already gone */ }
      subscription = null;
      listeners.clear();
    },
  };
}

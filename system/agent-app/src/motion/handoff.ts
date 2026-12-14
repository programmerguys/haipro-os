/** Small, one-use view state. No labels, data, programs or callbacks cross runtimes. */
type Store = {
  savePosition(key: string, value: unknown): boolean;
  restorePosition(key: string): unknown;
};

export type RegionState = {expanded: Set<string>; scroll: number; undoId?: string};
type Entry = {session: string; at: number; expanded: string[]; scroll: number; undoId?: string};
const slot = 'motion/v1/feed';
const undo = (id: unknown) => typeof id === 'string' && /^[A-Za-z0-9._:-]{1,96}$/.test(id) ? {undoId: id} : {};
const exists = (item: unknown): item is string => typeof item === 'string' && /^[a-f0-9]{32}$/.test(item);

function recent(store: Store, now: number): Entry[] {
  const saved = store.restorePosition(slot);
  return Array.isArray(saved) ? saved.filter((v): v is Entry =>
    v && typeof v.session === 'string' && Number.isFinite(v.at) && now >= v.at && now - v.at < 6000 &&
    Number.isFinite(v.scroll) && v.scroll >= 0 && Array.isArray(v.expanded) &&
    v.expanded.length <= 12 && v.expanded.every(exists)).slice(-2) : [];
}

export function saveHandoff(store: Store, session: string, state: RegionState, now: number) {
  const other = recent(store, now).filter(v => v.session !== session).slice(-1);
  return store.savePosition(slot, [...other, {session, at: now, ...undo(state.undoId), expanded: [...state.expanded].filter(exists).slice(0, 12),
    scroll: Number.isFinite(state.scroll) ? Math.max(0, state.scroll) : 0}]);
}

export function readHandoff(store: Store, session: string | undefined, now: number): RegionState {
  const entry = session && recent(store, now).find(v => v.session === session);
  return entry ? {...undo(entry.undoId), expanded: new Set(entry.expanded), scroll: entry.scroll} : {expanded: new Set(), scroll: 0};
}

export function forgetHandoff(store: Store, session: string, now: number) {
  const all = recent(store, now);
  if (all.some(v => v.session === session)) store.savePosition(slot, all.filter(v => v.session !== session));
}


/** Physical pointers are tracked by the window, including intercepted ACTION_CANCEL.
 * Scroll events only extend a bounded quiet period. A lost JS end event cannot block future cuts. */
export function scrollLease(begin: () => () => void) {
  let release: (() => void) | undefined;
  let timer: ReturnType<typeof setTimeout> | undefined;
  function settle() {
    clearTimeout(timer);
    release?.();
    release = undefined;
  }
  function moving() {
    release ??= begin();
    clearTimeout(timer);
    timer = setTimeout(settle, 180);
  }
  return {moving, settle};
}

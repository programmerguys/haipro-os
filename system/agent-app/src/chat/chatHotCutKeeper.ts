/**
 * Keeps the chat's place across a hot cut (same-ReactHost reload): the composer draft per conversation
 * and the reading position per view, each as one small key in the native HotCutStateSnapshot (≤ 16 KB
 * per value; see src/native/hotCut.ts). Pure logic, no React import, so node tests drive it.
 *
 * Draft. Only a real pending edit is checkpointed synchronously, before the async write. A
 * renderer can show an empty placeholder or stale text without owning a write. The previous
 * draft/<thread> mirror has no base revision and is never replayed. Pending clear is a record too.
 *
 * Position. The in-memory position cache dies with the runtime; the last position per view is written
 * here at most every [scrollIntervalMs] while scrolling, and always at scroll end, then read back when
 * the view first opens in the new runtime.
 *
 * Every call is a no-op while `enabled` is false (hot bundles off: no native store).
 */
import type {AgentSurface} from '../hooks/agentSurface';
import type {ScrollPosition} from './chatWindow';

export type ChatHotCutState = {
  saveDraft: (sessionId: string, text: string) => boolean;
  restoreDraft: (sessionId: string) => string | null;
  draftSavedAt: (sessionId: string) => number | null;
  savePosition: (surfaceId: string, position: unknown) => boolean;
  restorePosition: (surfaceId: string) => unknown;
};

export type PendingDraft = {id: string; revision: string; text: string};
const draftKey = (thread: string, surface: AgentSurface) => `pending-v2/${surface}/${thread}`;

function pendingDraft(value: string | null): PendingDraft | null {
  if (!value) return null;
  try {
    const edit = JSON.parse(value);
    if (typeof edit?.id !== 'string' || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(edit.id) ||
      typeof edit.revision !== 'string' || typeof edit.text !== 'string' || edit.text.length > 16000) return null;
    return {id: edit.id, revision: edit.revision, text: edit.text};
  } catch { return null; }
}

type Options = {enabled: boolean; now?: () => number; scrollIntervalMs?: number; holdUnsaved?: () => () => void};

export const SCROLL_INTERVAL_MS = 250;

/** Accepts only a well-formed position; anything else (an older schema, a torn value) is ignored. */
export function parsePosition(value: unknown): ScrollPosition | null {
  if (!value || typeof value !== 'object') return null;
  const v = value as Record<string, unknown>;
  if (v.mode === 'bottom') return {mode: 'bottom'};
  if (v.mode === 'anchor' && typeof v.anchorId === 'string' && v.anchorId && typeof v.anchorOffsetPx === 'number' &&
    Number.isFinite(v.anchorOffsetPx) && typeof v.windowStartId === 'string') {
    return {mode: 'anchor', anchorId: v.anchorId, anchorOffsetPx: v.anchorOffsetPx, windowStartId: v.windowStartId};
  }
  return null;
}

export function createChatHotCutKeeper(state: ChatHotCutState | null | undefined, options: Options) {
  const enabled = options.enabled && !!state;
  const now = options.now ?? (() => Date.now());
  const interval = options.scrollIntervalMs ?? SCROLL_INTERVAL_MS;
  // One startup reconciliation per conversation, shared by the Activity and the -1 page.
  const restored = new Set<string>();
  const restoring = new Map<string, Promise<void>>();
  type Unmirrored = {edit: PendingDraft; at: number; retry: boolean; release: () => void};
  const unsaved = new Map<string, Unmirrored>();
  let sequence = 0;
  const lastWrite = new Map<string, number>();
  const lastPosition = new Map<string, string>();

  return {
    get enabled() { return enabled; },
    /** Neither surface may replay the other's in-flight writes from this runtime. */
    reconcile(session: string, recover: (edit: PendingDraft, superseded: boolean) => Promise<void>): Promise<void> {
      if (!enabled || !session) return Promise.resolve();
      const existing = restoring.get(session);
      if (existing) return existing;
      const ready = Promise.resolve().then(async () => {
        const pending: {edit: PendingDraft; at: number; acknowledge: () => void}[] = [];
        for (const surface of ['conversation', 'minusOne'] as const) {
          const key = draftKey(session, surface);
          const held = unsaved.get(key);
          if (held?.retry) {
            // Nothing went to disk. Keep the edit and its guard across a controller
            // remount until this exact save or conflict archive is acknowledged.
            pending.push({edit: held.edit, at: held.at, acknowledge() {
              if (unsaved.get(key) !== held) return;
              held.release();
              unsaved.delete(key);
            }});
          } else if (!held && !restored.has(session)) {
            const raw = state!.restoreDraft(key);
            const edit = pendingDraft(raw);
            const at = edit && state!.draftSavedAt(key);
            if (edit && at !== null) pending.push({edit, at, acknowledge() {
              if (state!.restoreDraft(key) === raw) state!.saveDraft(key, '');
            }});
          }
        }
        // On the same base, archive the older edit first. A cut between the two
        // operations still leaves the newer checkpoint for the next runtime.
        pending.sort((a, b) => a.at - b.at);
        for (const [index, {edit, acknowledge}] of pending.entries()) {
          await recover(edit, pending[index + 1]?.edit.revision === edit.revision);
          acknowledge();
        }
        restored.add(session);
      }).finally(() => { restoring.delete(session); });
      restoring.set(session, ready);
      return ready;
    },
    /** A later edit (including one from a remounted controller) owns its own acknowledgement. */
    checkpoint(session: string, surface: AgentSurface, edit: PendingDraft, rebase = false) {
      if (!enabled || !session) return;
      const key = draftKey(session, surface);
      const hold = unsaved.get(key);
      // Failed removal can leave an older record on disk. Its owner cannot
      // replace or release a newer, unmirrored edit held in this runtime.
      if (rebase && (hold?.edit.id ?? pendingDraft(state!.restoreDraft(key))?.id) !== edit.id) return;
      if (state!.saveDraft(key, JSON.stringify(edit))) {
        hold?.release();
        unsaved.delete(key);
      } else {
        // Oversize or failed mirrors must never leave an older prefix eligible for replay.
        state!.saveDraft(key, '');
        unsaved.set(key, {edit, at: ++sequence, retry: false, release: hold?.release ?? options.holdUnsaved?.() ?? (() => {})});
      }
    },
    failed(session: string, surface: AgentSurface, id: string) {
      const hold = unsaved.get(draftKey(session, surface));
      if (hold?.edit.id === id) hold.retry = true;
    },
    acknowledge(session: string, surface: AgentSurface, id: string) {
      if (!enabled || !session) return;
      const key = draftKey(session, surface);
      const hold = unsaved.get(key);
      if (hold && hold.edit.id !== id) return;
      if (hold) { hold.release(); unsaved.delete(key); }
      if (pendingDraft(state!.restoreDraft(key))?.id === id) state!.saveDraft(key, '');
    },
    /** Scrolled to `position`; `force` at scroll end. */
    rememberPosition(viewKey: string, position: ScrollPosition, force = false) {
      if (!enabled || !viewKey) return;
      const json = JSON.stringify(position);
      if (lastPosition.get(viewKey) === json) return;
      const at = now();
      if (!force && at - (lastWrite.get(viewKey) ?? -Infinity) < interval) return;
      if (state!.savePosition(viewKey, position)) {
        lastPosition.set(viewKey, json);
        lastWrite.set(viewKey, at);
      }
    },
    /** The position the previous runtime left for `viewKey`, if any. */
    restorePosition(viewKey: string): ScrollPosition | null {
      if (!enabled || !viewKey) return null;
      return parsePosition(state!.restorePosition(viewKey));
    },
  };
}

export type ChatHotCutKeeper = ReturnType<typeof createChatHotCutKeeper>;

/** What the chat needs of the StateCells keeper (src/state/restoreContract.ts). */
export type ChatPlaceCells = {
  sessionSelected: (id: string) => boolean;
  sessionCleared: () => boolean;
  takeSession: () => string | null;
  focusChanged: (sessionId: string, focus: {focused: boolean; selStart: number; selEnd: number; imeVisible: boolean}) => void;
  takeFocus: (sessionId: string) => {focused: boolean; selStart: number; selEnd: number; imeVisible: boolean} | null;
};

/**
 * The chat's place beyond the draft and the reading position (spec §3.4): which conversation is open
 * (`session/current`) and where the composer's caret was (`composer/<session>/focus`). These live in StateCells
 * (`live_state/agent.kv`), not in the hot-cut snapshot above, so they come back after a process death and an APK
 * swap too, with hot bundles on or off.
 *
 * Conversation. Only the surface that remembers its selection writes it (the -1 page shows the same conversation
 * without owning the choice). Opening a new, empty conversation clears it, so a restart lands on the main
 * conversation rather than an older one. The restored id is handed out once per runtime.
 *
 * Focus intent. Focus, blur and caret moves are merged into one value per conversation and written at most every
 * 100 ms (the keeper throttles; the last change always lands). After a reload the intent is handed out once, and
 * only when the input was focused: the screen focuses it again and puts the selection back, clamped to the text.
 */
export function createChatPlaceKeeper(cells: ChatPlaceCells | null | undefined) {
  const focus = new Map<string, {focused: boolean; selStart: number; selEnd: number; imeVisible: boolean}>();
  const update = (sessionId: string, patch: Partial<{focused: boolean; selStart: number; selEnd: number; imeVisible: boolean}>) => {
    if (!cells || !sessionId) return;
    const before = focus.get(sessionId) ?? {focused: false, selStart: 0, selEnd: 0, imeVisible: false};
    const next = {...before, ...patch};
    if (next.focused === before.focused && next.selStart === before.selStart && next.selEnd === before.selEnd && next.imeVisible === before.imeVisible && focus.has(sessionId)) return;
    focus.set(sessionId, next);
    cells.focusChanged(sessionId, next);
  };
  return {
    /** A conversation was selected on a surface; `remembers` = that surface owns the choice. */
    conversationSelected(id: string, remembers: boolean) {
      if (!cells || !remembers) return;
      if (id) cells.sessionSelected(id);
      else cells.sessionCleared();
    },
    /** The conversation the previous generation showed, once per runtime; null on a surface that does not own it. */
    restoredConversation(remembers: boolean): string | null {
      return cells && remembers ? cells.takeSession() : null;
    },
    focusChanged(sessionId: string, focused: boolean, imeVisible: boolean) {
      update(sessionId, {focused, imeVisible: focused && imeVisible});
    },
    selectionChanged(sessionId: string, start: number, end: number) {
      if (!Number.isInteger(start) || !Number.isInteger(end) || start < 0 || end < 0) return;
      update(sessionId, {selStart: Math.min(start, end), selEnd: Math.max(start, end)});
    },
    /** Once per conversation per runtime: the selection to restore if the input was focused, clamped to `textLength`. */
    takeFocusIntent(sessionId: string, textLength: number): {selStart: number; selEnd: number} | null {
      if (!cells || !sessionId) return null;
      const kept = cells.takeFocus(sessionId);
      if (!kept?.focused) return null;
      const clamp = (n: number) => Math.max(0, Math.min(textLength, n));
      return {selStart: clamp(kept.selStart), selEnd: clamp(kept.selEnd)};
    },
  };
}

export type ChatPlaceKeeper = ReturnType<typeof createChatPlaceKeeper>;

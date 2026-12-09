/**
 * Keeps the chat's place across a hot cut (same-ReactHost reload): the composer draft per conversation
 * and the reading position per view, each as one small key in the native HotCutStateSnapshot (≤ 16 KB
 * per value; see src/native/hotCut.ts). Pure logic, no React import, so node tests drive it.
 *
 * Draft. The composer's own draft store saves asynchronously, so the last keystrokes before a reload
 * could be lost. Every change is mirrored here (one ~100-byte append, synchronous). When the new runtime
 * has restored a conversation's draft, [reconcile] returns the mirrored text once if it differs: it is
 * by construction the newest text typed on this device. Before a conversation's draft is ready nothing
 * is mirrored (the composer shows '' while it restores, which must not erase the mirror). An empty draft
 * removes the key; one over the limit removes it too (never resurrect an older, shorter draft).
 *
 * Position. The in-memory position cache dies with the runtime; the last position per view is written
 * here at most every [scrollIntervalMs] while scrolling, and always at scroll end, then read back when
 * the view first opens in the new runtime.
 *
 * Every call is a no-op while `enabled` is false (hot bundles off: no native store).
 */
import type {ScrollPosition} from './chatWindow';

export type ChatHotCutState = {
  saveDraft: (sessionId: string, text: string) => boolean;
  restoreDraft: (sessionId: string) => string | null;
  savePosition: (surfaceId: string, position: unknown) => boolean;
  restorePosition: (surfaceId: string) => unknown;
};

type Options = {enabled: boolean; now?: () => number; scrollIntervalMs?: number};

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
  const reconciled = new Set<string>();
  const lastDraft = new Map<string, string>();
  const lastWrite = new Map<string, number>();
  const lastPosition = new Map<string, string>();

  return {
    get enabled() { return enabled; },
    /**
     * The conversation's own draft is ready (restored as `restored`). Returns the text to put in the
     * composer instead, once per conversation per runtime, or null to keep what is there.
     */
    reconcile(sessionId: string, restored: string): string | null {
      if (!enabled || !sessionId || reconciled.has(sessionId)) return null;
      reconciled.add(sessionId);
      const kept = state!.restoreDraft(sessionId);
      lastDraft.set(sessionId, restored);
      if (kept === null || kept === restored) return null;
      return kept;
    },
    /** The composer text changed; mirrored only after [reconcile] ran for this conversation. */
    draftChanged(sessionId: string, text: string) {
      if (!enabled || !sessionId || !reconciled.has(sessionId) || lastDraft.get(sessionId) === text) return;
      lastDraft.set(sessionId, text);
      state!.saveDraft(sessionId, text);
    },
    /** Whether [reconcile] already ran for the conversation (so changes are mirrored). */
    reconciled: (sessionId: string) => reconciled.has(sessionId),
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

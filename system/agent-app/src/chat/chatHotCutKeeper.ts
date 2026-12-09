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

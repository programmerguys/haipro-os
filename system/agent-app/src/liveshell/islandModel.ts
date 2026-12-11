/**
 * What the live island shows and which parts of its band it claims. Pure (no React or Expo import), so node tests
 * hold the touch rules: the island must never take a touch it does not need.
 *
 * Content comes from the live data bus topic [ISLAND_TOPIC], which an Agent (or any producer) sets:
 *
 * ```json
 * {"title": "NH968 · Gate 112", "value": "42m", "tone": "live", "progress": 0.4,
 *  "rows": [{"label": "Boarding", "value": "13:20"}, {"label": "Seat", "value": "32A"}]}
 * ```
 *
 * No topic, or an empty title: nothing is drawn and nothing is claimed (the resident window is fully pass-through).
 */
import {island} from './designTokens.ts';
import type {OverlayAnswer, RegionLease} from './OverlayWindowBridge.ts';

export const ISLAND_TOPIC = 'island';
/** The expanded card folds back on its own after this long without a touch. */
export const AUTO_COLLAPSE_MS = 8000;
export const MAX_ROWS = 4;

export type IslandTone = 'neutral' | 'live' | 'warn' | 'alert' | 'info';
export type IslandRow = {label: string; value: string};
export type IslandContent = {title: string; value: string | null; tone: IslandTone; progress: number | null; rows: IslandRow[]};
export type IslandMode = 'hidden' | 'compact' | 'expanded';
export type Region = {id: string; x: number; y: number; w: number; h: number};

const TONES: readonly IslandTone[] = ['neutral', 'live', 'warn', 'alert', 'info'];
const str = (value: unknown, max: number): string => (typeof value === 'string' ? value.trim().slice(0, max) : '');

export function decodeIslandContent(raw: unknown): IslandContent | null {
  if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const item = raw as Record<string, unknown>;
  const title = str(item.title, 48);
  if (!title) return null;
  const value = str(item.value, 12) || null;
  const tone = TONES.includes(item.tone as IslandTone) ? (item.tone as IslandTone) : 'neutral';
  const progress = typeof item.progress === 'number' && Number.isFinite(item.progress) ? Math.min(1, Math.max(0, item.progress)) : null;
  const rows = (Array.isArray(item.rows) ? item.rows : [])
    .map(row => (row && typeof row === 'object' ? {label: str((row as IslandRow).label, 24), value: str((row as IslandRow).value, 32)} : null))
    .filter((row): row is IslandRow => !!row && !!row.label)
    .slice(0, MAX_ROWS);
  return {title, value, tone, progress, rows};
}

/** The mode after an event; anything unexpected lands on the safe side (compact, or hidden without content). */
export function nextMode(mode: IslandMode, event: 'tap' | 'outside' | 'released' | 'timeout' | 'content', hasContent: boolean): IslandMode {
  if (!hasContent) return 'hidden';
  switch (event) {
    case 'tap': return mode === 'expanded' ? 'compact' : 'expanded';
    case 'content': return mode === 'hidden' ? 'compact' : mode;
    default: return 'compact';
  }
}

/** The compact capsule's width for its text (dp): an estimate, so the claim is known before layout. */
export function capsuleWidth(content: IslandContent): number {
  const titleChars = content.title.length;
  const valueChars = content.value ? content.value.length : 0;
  // Horizontal padding (28) + beacon (14) + gap (8) + title (~7.4/char) + optional divider & value (19 + ~7.8/char).
  const estimated = 50 + titleChars * 7.4 + (valueChars > 0 ? 19 + valueChars * 7.8 : 0);
  return Math.round(Math.min(island.compact.maxWidth, Math.max(island.compact.minWidth, estimated)));
}

/**
 * The rectangles the island claims in its band (dp, band coordinates: y = 0 is the status bar's bottom edge).
 * Hidden: none. Compact: just the capsule, centred (using measuredWidth when layout has reported it, else the estimate).
 * Expanded: the whole band, so a tap beside the card folds it (a tap below the band reaches the app and folds it too,
 * natively: `outside`).
 */
export function regionsFor(
  mode: IslandMode,
  content: IslandContent | null,
  screenWidth: number,
  measuredCapsule?: {width: number; height?: number} | null,
): Region[] {
  if (mode === 'hidden' || !content || !(screenWidth > 0)) return [];
  if (mode === 'expanded') return [{id: 'band', x: 0, y: 0, w: screenWidth, h: island.band}];
  const rawWidth = measuredCapsule && Number.isFinite(measuredCapsule.width) && measuredCapsule.width > 0
    ? Math.round(Math.min(island.compact.maxWidth, Math.max(island.compact.minWidth, measuredCapsule.width)))
    : capsuleWidth(content);
  const w = Math.min(rawWidth, screenWidth);
  const rawHeight = measuredCapsule?.height && Number.isFinite(measuredCapsule.height) && measuredCapsule.height > 0
    ? Math.round(Math.min(island.band - island.top, Math.max(island.compact.height, measuredCapsule.height)))
    : island.compact.height;
  return [{id: 'capsule', x: Math.floor((screenWidth - w) / 2), y: island.top, w, h: rawHeight}];
}

/**
 * Native releases that the island takes back by itself. `outside` is a tap anywhere outside the band (native
 * `ACTION_OUTSIDE`, which cannot tell compact from expanded); `leaseExpired` is a stall that recovered. Faults and
 * hides stay released: native tripped a breaker or removed the window.
 */
export const RECLAIM_ON = new Set(['outside', 'leaseExpired']);

export type IslandClaim = {
  /** The mode changed (or its content or the width did): claim what that mode needs. */
  follow(mode: IslandMode, regions: readonly Region[]): OverlayAnswer;
  /**
   * Native let go of every claim. Expanded: fold (the caller re-renders compact and [follow] claims the capsule).
   * Compact: claim the capsule again at once, so a tap on the app beneath never leaves the capsule dead.
   */
  released(reason: string): void;
  dispose(): void;
};

/**
 * The island's touch claim over a [RegionLease]. Without it a compact island lost its capsule for good on an
 * outside tap: the release folded nothing (already compact), so no state changed and nothing claimed again.
 */
export function createIslandClaim(lease: RegionLease, fold: () => void): IslandClaim {
  let mode: IslandMode = 'hidden';
  let wanted: Region[] = [];
  let disposed = false;
  return {
    follow(next, regions) {
      mode = disposed ? 'hidden' : next;
      wanted = disposed ? [] : [...regions];
      return lease.claim(wanted);
    },
    released(reason) {
      if (disposed) return;
      if (mode === 'expanded') { fold(); return; }
      if (mode === 'compact' && wanted.length > 0 && RECLAIM_ON.has(reason)) lease.claim(wanted);
    },
    dispose() {
      if (disposed) return;
      disposed = true;
      mode = 'hidden';
      wanted = [];
      lease.dispose();
    },
  };
}

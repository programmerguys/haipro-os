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
  const chars = content.title.length + (content.value ? content.value.length + 2 : 0);
  return Math.round(Math.min(island.compact.maxWidth, Math.max(island.compact.minWidth, 28 + chars * 7.5)));
}

/**
 * The rectangles the island claims in its band (dp, band coordinates). Hidden: none. Compact: just the capsule,
 * centred under the cutout. Expanded: the whole band, so a tap beside the card folds it (a tap below the band
 * reaches the app and folds it too, natively: `outside`).
 */
export function regionsFor(mode: IslandMode, content: IslandContent | null, screenWidth: number): Region[] {
  if (mode === 'hidden' || !content || !(screenWidth > 0)) return [];
  if (mode === 'expanded') return [{id: 'band', x: 0, y: 0, w: screenWidth, h: island.band}];
  const w = Math.min(capsuleWidth(content), screenWidth);
  return [{id: 'capsule', x: Math.round((screenWidth - w) / 2), y: island.top, w, h: island.compact.height}];
}

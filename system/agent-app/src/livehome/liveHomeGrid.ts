/**
 * Geometry and ordering of the skeleton live desktop: a plain 2D grid. Pure, so node tests pin it.
 * Wave 2 replaces the look; the layout document shape (`LiveHomeLayout`) is what it keeps building on.
 */
import type {HomeApp} from './homeBridgeContract';

export const LAYOUT_VERSION = 1;

/** The saved layout document (`files/live_home_layout.json`). Unknown fields are kept by native as is. */
export interface LiveHomeLayout {
  version: number;
  mode: '2d' | '3d';
  /** App keys (`package/activity`) in the order the user placed them. */
  order: string[];
  [extra: string]: unknown;
}

export const emptyLayout = (): LiveHomeLayout => ({version: LAYOUT_VERSION, mode: '2d', order: []});

const key = (app: Pick<HomeApp, 'packageName' | 'activityName'>) => `${app.packageName}/${app.activityName}`;

/** Reads a stored document, tolerating anything: a bad one is an empty layout. */
export function normalizeLayout(value: unknown): LiveHomeLayout {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return emptyLayout();
  const raw = value as Record<string, unknown>;
  const order = Array.isArray(raw.order) ? raw.order.filter((k): k is string => typeof k === 'string' && k.length > 0) : [];
  return {...raw, version: LAYOUT_VERSION, mode: raw.mode === '3d' ? '3d' : '2d', order: [...new Set(order)]};
}

/**
 * Apps in desktop order: the saved order first (dropping uninstalled ones), then new apps by label.
 * A package change therefore never reshuffles what the user placed.
 */
export function arrange(apps: readonly HomeApp[], layout: LiveHomeLayout): HomeApp[] {
  const byKey = new Map(apps.map(app => [key(app), app]));
  const placed = layout.order.map(k => byKey.get(k)).filter((app): app is HomeApp => !!app);
  const placedKeys = new Set(placed.map(key));
  const rest = apps.filter(app => !placedKeys.has(key(app))).sort((a, b) => a.label.localeCompare(b.label));
  return [...placed, ...rest];
}

/** The layout after arranging: same document, order rewritten to the current apps. */
export const withOrder = (layout: LiveHomeLayout, apps: readonly HomeApp[]): LiveHomeLayout => ({...layout, order: apps.map(key)});

export interface GridMetrics {columns: number; cell: number; icon: number; gap: number; side: number}

/** Four columns on a phone, more on wider screens; the cell never shrinks below a thumb. */
export function gridMetrics(width: number): GridMetrics {
  const usable = Number.isFinite(width) && width > 0 ? width : 360;
  const side = 20;
  const columns = Math.max(4, Math.min(8, Math.floor((usable - side * 2) / 88)));
  const cell = Math.floor((usable - side * 2) / columns);
  const icon = Math.min(60, Math.max(44, Math.round(cell * 0.62)));
  return {columns, cell, icon, gap: 16, side};
}

/** A one- or two-letter tile for an app whose icon is missing. */
export function monogram(label: string): string {
  const words = label.trim().split(/\s+/).filter(Boolean);
  if (words.length === 0) return '?';
  const first = Array.from(words[0])[0] ?? '?';
  const second = words.length > 1 ? Array.from(words[1])[0] ?? '' : '';
  return (first + second).toUpperCase();
}

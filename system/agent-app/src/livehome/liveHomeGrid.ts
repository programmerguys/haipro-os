/**
 * The live desktop's layout document and the 2D grid's ordering and metrics. Pure, so node tests pin it.
 * Both desktop modes (the 2D grid and the 3D deck) read and write this one document.
 */
import type {HomeApp} from './homeBridgeContract';

export const LAYOUT_VERSION = 1;
/** A phone dock holds four apps; a fifth would push the tiles under a thumb's width. */
export const DOCK_MAX = 4;

/** The saved layout document (`files/live_home_layout.json`). Unknown fields are kept by native as is. */
export interface LiveHomeLayout {
  version: number;
  mode: '2d' | '3d';
  /** App keys (`package/activity`) in the order the user placed them. */
  order: string[];
  /** App keys in the dock, left to right. Absent until the user changes the dock (then the default applies). */
  dock?: string[];
  /** The app the 3D deck rests on, so a restart or a hot cut comes back to the same card. */
  focus?: string;
  [extra: string]: unknown;
}

export const emptyLayout = (): LiveHomeLayout => ({version: LAYOUT_VERSION, mode: '2d', order: []});

const key = (app: Pick<HomeApp, 'packageName' | 'activityName'>) => `${app.packageName}/${app.activityName}`;
const keys = (value: unknown): string[] =>
  Array.isArray(value) ? [...new Set(value.filter((k): k is string => typeof k === 'string' && k.length > 0))] : [];

/** Reads a stored document, tolerating anything: a bad one is an empty layout. */
export function normalizeLayout(value: unknown): LiveHomeLayout {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return emptyLayout();
  const {dock, focus, ...raw} = value as Record<string, unknown>;
  const layout: LiveHomeLayout = {...raw, version: LAYOUT_VERSION, mode: raw.mode === '3d' ? '3d' : '2d', order: keys(raw.order)};
  if (Array.isArray(dock)) layout.dock = keys(dock).slice(0, DOCK_MAX);
  if (typeof focus === 'string' && focus) layout.focus = focus;
  return layout;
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

/** What a fresh dock reaches for, in order: phone, messages, browser, camera. Matched on the package name. */
const DOCK_ROLES: readonly RegExp[] = [
  /dialer|\.phone$|\.contacts$/i,
  /messag|\.mms$|\.sms$/i,
  /chrome|browser|firefox|\.webview_shell$/i,
  /camera/i,
];

/** The dock before the user touches it: one app per everyday role, topped up from the desktop order. */
export function defaultDock(apps: readonly HomeApp[]): HomeApp[] {
  const picked: HomeApp[] = [];
  for (const role of DOCK_ROLES) {
    const match = apps.find(app => role.test(app.packageName) && !picked.includes(app));
    if (match) picked.push(match);
  }
  for (const app of apps) {
    if (picked.length >= DOCK_MAX) break;
    if (!picked.includes(app)) picked.push(app);
  }
  return picked.slice(0, DOCK_MAX);
}

/** The dock's apps: the saved keys that are still installed, or the default when none were saved. */
export function dockApps(apps: readonly HomeApp[], layout: LiveHomeLayout): HomeApp[] {
  if (!layout.dock) return defaultDock(apps);
  const byKey = new Map(apps.map(app => [key(app), app]));
  return layout.dock.map(k => byKey.get(k)).filter((app): app is HomeApp => !!app).slice(0, DOCK_MAX);
}

/**
 * The layout after pinning or unpinning one app. The first change writes the dock out in full, so the
 * default the user was looking at is what they edited. Pinning into a full dock changes nothing.
 */
export function toggleDock(layout: LiveHomeLayout, apps: readonly HomeApp[], app: HomeApp): LiveHomeLayout {
  const current = dockApps(apps, layout).map(key);
  const target = key(app);
  if (current.includes(target)) return {...layout, dock: current.filter(k => k !== target)};
  if (current.length >= DOCK_MAX) return layout;
  return {...layout, dock: [...current, target]};
}

export interface GridMetrics {columns: number; cell: number; icon: number; gap: number; side: number}

/** Four columns on a phone, more on wider screens; the cell never shrinks below a thumb. */
export function gridMetrics(width: number): GridMetrics {
  const usable = Number.isFinite(width) && width > 0 ? width : 360;
  const side = 20;
  const columns = Math.max(4, Math.min(8, Math.floor((usable - side * 2) / 88)));
  const cell = Math.floor((usable - side * 2) / columns);
  const icon = Math.min(60, Math.max(44, Math.round(cell * 0.62)));
  return {columns, cell, icon, gap: 20, side};
}

/** A rect in the page's own coordinates, dp. */
export interface Anchor {x: number; y: number; width: number; height: number}
/** The page and the band of it that is clear of the status bar (top) and the AI entry strip (bottom), dp from the top. */
export interface Bounds {width: number; height: number; top: number; bottom: number}

export const MENU_WIDTH = 204;
export const MENU_ROW = 44;
/** The menu card's height: its head, `rows` actions, and the padding round them. */
export const menuHeight = (rows: number): number => MENU_ROW + 8 + 4 + rows * MENU_ROW + 12;

export interface MenuPlace {
  left: number;
  top: number;
  /** The menu's edge that faces the app: it grows out of that edge. */
  from: 'bottom' | 'top' | 'left' | 'right';
}

/**
 * Where the long-press menu goes, always wholly inside the clear band of the page: above the app it
 * belongs to, else below it, else beside it (a tall card in the middle of the page), else pinned
 * inside the band over the app.
 */
export function placeMenu(anchor: Anchor, bounds: Bounds, rows = 3): MenuPlace {
  const height = menuHeight(rows), gap = 10, margin = 12;
  const clamp = (value: number, low: number, high: number) => Math.max(low, Math.min(high, value));
  const lowest = bounds.bottom - margin - height, highest = bounds.top + margin;
  const centred = clamp(anchor.x + anchor.width / 2 - MENU_WIDTH / 2, margin, bounds.width - margin - MENU_WIDTH);
  const above = anchor.y - gap - height;
  if (above >= highest) return {left: centred, top: above, from: 'bottom'};
  const below = anchor.y + anchor.height + gap;
  if (below <= lowest) return {left: centred, top: below, from: 'top'};
  const level = clamp(anchor.y + anchor.height / 2 - height / 2, highest, Math.max(highest, lowest));
  const right = anchor.x + anchor.width + gap;
  if (right + MENU_WIDTH <= bounds.width - margin) return {left: right, top: level, from: 'left'};
  const left = anchor.x - gap - MENU_WIDTH;
  if (left >= margin) return {left, top: level, from: 'right'};
  return {left: centred, top: clamp(above, highest, Math.max(highest, lowest)), from: 'bottom'};
}

/** A one- or two-letter tile for an app whose icon is missing. */
export function monogram(label: string): string {
  const words = label.trim().split(/\s+/).filter(Boolean);
  if (words.length === 0) return '?';
  const first = Array.from(words[0])[0] ?? '?';
  const second = words.length > 1 ? Array.from(words[1])[0] ?? '' : '';
  return (first + second).toUpperCase();
}

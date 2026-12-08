/**
 * The Unified Screen Hub as the workspace page sees it: the screens `screen/list` reports (this phone's
 * background screen `local:bg` and every Mac that opted in, `remote:<nodeId>`), which one is selected, and the
 * geometry that turns a finger on the picture into the hub's normalized coordinates.
 *
 * The task service owns every screen and validates every call (gateway action `screens`, `{operation, args}`);
 * this module only parses its answers defensively and does the arithmetic, so it runs in plain Node tests.
 */

export const LOCAL_TARGET = 'local:bg';
export type ScreenKind = 'local' | 'remote';
export type ScreenOperation = 'snapshot' | 'screenshot' | 'click' | 'type' | 'press' | 'scroll' | 'launch';

export interface ScreenEntry {
  target: string;
  kind: ScreenKind;
  label: string;
  online: boolean;
  status: string;
  width: number;
  height: number;
  capabilities: ScreenOperation[];
  error: string;
}

export interface ScreenFrame {
  uri: string;
  width: number;
  height: number;
  capturedAt: number;
}

export interface Size {width: number; height: number}
export interface Rect {x: number; y: number; width: number; height: number}

const OPERATIONS: readonly ScreenOperation[] = ['snapshot', 'screenshot', 'click', 'type', 'press', 'scroll', 'launch'];
const record = (value: unknown): Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};
const text = (value: unknown, max = 80): string => typeof value === 'string' ? value.replace(/[\u0000-\u001f\u007f]+/g, ' ').trim().slice(0, max) : '';
const size = (value: unknown): number => typeof value === 'number' && Number.isInteger(value) && value > 0 && value <= 16384 ? value : 0;

/** One `screen/list` answer as rows; malformed rows are dropped, never shown. */
export function parseScreenList(value: unknown): ScreenEntry[] {
  const rows = record(value).screens;
  if (!Array.isArray(rows)) return [];
  const out: ScreenEntry[] = [];
  const seen = new Set<string>();
  for (const raw of rows) {
    const row = record(raw);
    const target = text(row.target, 64);
    const kind = target === LOCAL_TARGET ? 'local' : /^remote:[a-z0-9][a-z0-9_-]{0,31}$/.test(target) ? 'remote' : null;
    if (!kind || seen.has(target)) continue;
    seen.add(target);
    const capabilities = Array.isArray(row.capabilities)
      ? OPERATIONS.filter(operation => (row.capabilities as unknown[]).includes(operation)) : [];
    out.push({
      target, kind, label: text(row.label) || (kind === 'remote' ? target.slice('remote:'.length) : ''),
      online: row.online === true, status: text(row.status, 32), width: size(row.width), height: size(row.height),
      capabilities, error: text(row.error, 96),
    });
  }
  // The phone's own screen always leads, whatever order the answer used.
  return out.sort((a, b) => Number(b.kind === 'local') - Number(a.kind === 'local'));
}

/** Default entry for this phone's background screen when `screen/list` has not returned one yet. */
export const LOCAL_SCREEN_FALLBACK: ScreenEntry = {
  target: LOCAL_TARGET, kind: 'local', label: '', online: true, status: 'ready', width: 0, height: 0, capabilities: [], error: '',
};

/** Whether at least one remote computer screen is currently reported by the hub. */
export const hasRemoteScreens = (screens: readonly ScreenEntry[]): boolean => screens.some(screen => screen.kind === 'remote');

/** The unified screen hub always shows the top switcher so phone background and remote computer status stay clear. */
export const showsSwitcher = (_screens?: readonly ScreenEntry[]): boolean => true;

/** Switcher tabs in display order: this phone's background screen always leads, followed by any remote computers. */
export function switcherScreens(screens: readonly ScreenEntry[]): ScreenEntry[] {
  return screens.some(screen => screen.kind === 'local') ? [...screens] : [LOCAL_SCREEN_FALLBACK, ...screens];
}

/** The selection after a new list: a Mac that left the configuration falls back to the phone's background screen. */
export function keepSelection(selected: string, screens: readonly ScreenEntry[]): string {
  if (selected === LOCAL_TARGET) return LOCAL_TARGET;
  return screens.some(screen => screen.target === selected) ? selected : LOCAL_TARGET;
}

/** A screenshot answer as an image source; null when it is not a JPEG/PNG the hub vouched for. */
export function parseFrame(value: unknown): ScreenFrame | null {
  const frame = record(value);
  const mime = frame.mime === 'image/jpeg' || frame.mime === 'image/png' ? frame.mime : '';
  const data = typeof frame.data === 'string' && frame.data.length > 0 && /^[A-Za-z0-9+/]+={0,2}$/.test(frame.data) ? frame.data : '';
  const width = size(frame.width), height = size(frame.height);
  if (!mime || !data || !width || !height) return null;
  return {uri: `data:${mime};base64,${data}`, width, height, capturedAt: typeof frame.capturedAt === 'number' ? frame.capturedAt : 0};
}

/** Where an image of `image` size sits inside `view` with `resizeMode="contain"`. */
export function containRect(view: Size, image: Size): Rect {
  if (view.width <= 0 || view.height <= 0 || image.width <= 0 || image.height <= 0) return {x: 0, y: 0, width: 0, height: 0};
  const scale = Math.min(view.width / image.width, view.height / image.height);
  const width = image.width * scale, height = image.height * scale;
  return {x: (view.width - width) / 2, y: (view.height - height) / 2, width, height};
}

/**
 * The hub's normalized point (0..1, four decimals) for a touch at `touch` in the view, or null when the
 * finger landed on the letterbox outside the picture: a tap there must not click the edge of the Mac.
 */
export function normalizedPoint(touch: {x: number; y: number}, view: Size, image: Size): {x: number; y: number} | null {
  const rect = containRect(view, image);
  if (rect.width <= 0 || rect.height <= 0) return null;
  const x = (touch.x - rect.x) / rect.width, y = (touch.y - rect.y) / rect.height;
  if (!Number.isFinite(x) || !Number.isFinite(y) || x < 0 || x > 1 || y < 0 || y > 1) return null;
  const round = (v: number) => Math.round(v * 10_000) / 10_000;
  return {x: round(x), y: round(y)};
}

/** Pixels a finger travelled before a press becomes a scroll instead of a tap. */
export const TAP_SLOP = 10;
/** Finger travel (in view points) per wheel notch. */
export const NOTCH_PX = 24;

/**
 * Wheel notches for a drag of `dx`,`dy` view points, as on a touch screen: dragging the picture up shows what is
 * further down, so `dy` is positive. Clamped to the hub's ±50; zero for a drag inside the tap slop.
 */
export function dragToScroll(dx: number, dy: number): {dx: number; dy: number} {
  if (Math.hypot(dx, dy) < TAP_SLOP) return {dx: 0, dy: 0};
  const notches = (value: number) => Math.max(-50, Math.min(50, Math.round(-value / NOTCH_PX)));
  const vertical = Math.abs(dy) >= Math.abs(dx);
  return {dx: vertical ? 0 : notches(dx) || 0, dy: vertical ? notches(dy) || 0 : 0};
}

export type ScreenProblem = 'offline' | 'permission' | 'notEnabled' | 'busy' | 'failed';

/** How the page explains a failed call. The code itself is shown beside it, small. */
export function problemFor(code: string): ScreenProblem {
  if (/UNREACHABLE|TIMEOUT|OFFLINE|NO_NODE|NOT_FOUND/.test(code)) return 'offline';
  if (/PERMISSION/.test(code)) return 'permission';
  if (/NOT_ENABLED|NOT_ALLOWED|CAPABILITY_UNSUPPORTED/.test(code)) return 'notEnabled';
  if (/BUSY/.test(code)) return 'busy';
  return 'failed';
}

/** How often a visible Mac screen refreshes by itself, and the pause after an action before looking again. */
export const AUTO_REFRESH_MS = 4000;
export const AFTER_ACTION_MS = 450;
export const LIST_REFRESH_MS = 30_000;

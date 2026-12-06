/**
 * Windowed conversation rendering and per-thread reading positions.
 *
 * Opening a conversation mounts only its newest rows (INITIAL_WINDOW_SIZE); older rows join the
 * window a page at a time as the reader nears the top. The window is named by its first row's id,
 * not by a count, so rows that arrive at the end while the reader is away never push the rows they
 * were reading out of it.
 *
 * Where the reader left each conversation is kept in memory (ScrollPositionCache, LRU): either at
 * the newest message ("bottom"), or as a row plus that row's pixel offset from the viewport top.
 * The offset is relative to a row, not an absolute scrollY, so messages that arrive later (which
 * grow the content below) or a different window above it never move the restored picture.
 */

/** Rows mounted when a conversation opens at its newest message. */
export const INITIAL_WINDOW_SIZE = 12;

/** Older rows added to the window each time the reader nears its top. */
export const HISTORY_PAGE_SIZE = 18;

/** Conversations whose reading position is remembered. */
export const SCROLL_CACHE_LIMIT = 30;

/** A conversation left within this distance of its end reopens at the end (same as rejoining following). */
export const BOTTOM_STICK_DISTANCE = 24;

/** Older rows load once the reader is within this many viewports of the window's top. */
export const LOAD_OLDER_VIEWPORTS = 1;

/** The list stays hidden at most this long while it settles on its opening position. */
export const SETTLE_TIMEOUT_MS = 300;

export interface ChatWindow {
  /** The first mounted row; '' mounts from the start. */
  startId: string;
  /** How many rows the window held when last resolved: the fallback if `startId` leaves the list. */
  size: number;
}

export type ScrollPosition =
  | {mode: 'bottom'}
  | {
      mode: 'anchor';
      /** The row crossing the viewport top when the reader left. */
      anchorId: string;
      /** That row's top minus the viewport top, in dp (negative when its top half was scrolled off). */
      anchorOffsetPx: number;
      /** The window's first row at that time, so the same rows lie above the anchor again. */
      windowStartId: string;
    };

export function initialWindow<T extends {id: string}>(blocks: readonly T[], size = INITIAL_WINDOW_SIZE): ChatWindow {
  const start = Math.max(0, blocks.length - size);
  return {startId: blocks[start]?.id ?? '', size: blocks.length - start};
}

/** The index of the window's first row in `blocks`. */
export function windowStartIndex<T extends {id: string}>(blocks: readonly T[], window: ChatWindow): number {
  if (!window.startId) return 0;
  const index = blocks.findIndex(block => block.id === window.startId);
  // The first row left the list (an optimistic row settled under a native id, or history was
  // re-read): keep as many rows as before.
  return index >= 0 ? index : Math.max(0, blocks.length - Math.max(window.size, INITIAL_WINDOW_SIZE));
}

/** The rows to mount: from the window's first row to the newest. */
export function windowedBlocks<T extends {id: string}>(blocks: readonly T[], window: ChatWindow): readonly T[] {
  const start = windowStartIndex(blocks, window);
  return start === 0 ? blocks : blocks.slice(start);
}

export function hasOlder<T extends {id: string}>(blocks: readonly T[], window: ChatWindow): boolean {
  return windowStartIndex(blocks, window) > 0;
}

/** The window grown by one page of older rows. */
export function extendWindow<T extends {id: string}>(blocks: readonly T[], window: ChatWindow, page = HISTORY_PAGE_SIZE): ChatWindow {
  const start = Math.max(0, windowStartIndex(blocks, window) - page);
  return {startId: blocks[start]?.id ?? '', size: blocks.length - start};
}

/**
 * The window a conversation opens with: its newest rows, or for a remembered middle position the
 * window it had then, always reaching back to the anchor row (and its rows above, when known).
 */
export function windowForPosition<T extends {id: string}>(blocks: readonly T[], position: ScrollPosition | undefined): ChatWindow {
  if (!position || position.mode === 'bottom') return initialWindow(blocks);
  const anchor = blocks.findIndex(block => block.id === position.anchorId);
  if (anchor < 0) return initialWindow(blocks);
  const saved = position.windowStartId ? blocks.findIndex(block => block.id === position.windowStartId) : 0;
  // Without the old first row, a page above the anchor keeps it off the window's top edge.
  const start = saved >= 0 && saved <= anchor ? saved : Math.max(0, anchor - HISTORY_PAGE_SIZE);
  // The newest page is mounted too, so the window never starts below its usual opening size.
  const first = Math.min(start, Math.max(0, blocks.length - INITIAL_WINDOW_SIZE));
  return {startId: blocks[first]?.id ?? '', size: blocks.length - first};
}

export function shouldLoadOlder(input: {offsetY: number; viewportHeight: number; hasOlder: boolean; loading: boolean}): boolean {
  if (!input.hasOlder || input.loading || input.viewportHeight <= 0) return false;
  return input.offsetY <= input.viewportHeight * LOAD_OLDER_VIEWPORTS;
}

/** A row's frame in the list's content, as the list laid it out. */
export interface RowFrame {
  y: number;
  height: number;
}

/**
 * Where the reader is: "bottom" within BOTTOM_STICK_DISTANCE of the end, otherwise the first row
 * crossing (or below) the viewport top and its offset from it.
 */
export function capturePosition<T extends {id: string}>(input: {
  rows: readonly T[];
  frames: ReadonlyMap<string, RowFrame>;
  offsetY: number;
  distanceFromBottom: number;
  windowStartId: string;
}): ScrollPosition | null {
  if (input.distanceFromBottom <= BOTTOM_STICK_DISTANCE) return {mode: 'bottom'};
  for (const row of input.rows) {
    const frame = input.frames.get(row.id);
    if (!frame) continue;
    if (frame.y + frame.height > input.offsetY) {
      return {mode: 'anchor', anchorId: row.id, anchorOffsetPx: frame.y - input.offsetY, windowStartId: input.windowStartId};
    }
  }
  return null;
}

/** The scroll offset that puts the anchor row back `anchorOffsetPx` below the viewport top. */
export function restoreOffset(input: {anchor: RowFrame; anchorOffsetPx: number; contentHeight: number; viewportHeight: number}): number {
  const max = Math.max(0, input.contentHeight - input.viewportHeight);
  return Math.min(max, Math.max(0, input.anchor.y - input.anchorOffsetPx));
}

/** A small most-recently-used map (the controller's last-seen conversations). */
export class LruMap<V> {
  private readonly entries = new Map<string, V>();
  readonly limit: number;

  constructor(limit: number) {
    this.limit = Math.max(1, limit);
  }

  get(key: string): V | undefined {
    const value = this.entries.get(key);
    if (value !== undefined) {
      this.entries.delete(key);
      this.entries.set(key, value);
    }
    return value;
  }

  set(key: string, value: V): void {
    this.entries.delete(key);
    this.entries.set(key, value);
    while (this.entries.size > this.limit) {
      const oldest = this.entries.keys().next().value;
      if (oldest === undefined) break;
      this.entries.delete(oldest);
    }
  }

  delete(key: string): void {
    this.entries.delete(key);
  }

  has(key: string): boolean {
    return this.entries.has(key);
  }

  get size(): number {
    return this.entries.size;
  }
}

/** Most-recently-used reading positions, at most SCROLL_CACHE_LIMIT conversations by default. */
export class ScrollPositionCache extends LruMap<ScrollPosition> {
  constructor(limit = SCROLL_CACHE_LIMIT) {
    super(limit);
  }
}

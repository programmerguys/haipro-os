/**
 * Streaming Live UI (流式区块): the pure half of the live desktop's streaming board. An agent writes a reply with
 * live-UI blocks in it (`<<<LIVEUI_BLOCK id="hero">>>` … `<<<END_LIVEUI_BLOCK>>>`, the broker's LiveUiStreamParser);
 * each block that closes is written to ./blocks/<id>.tsx, listed in ./registry.ts and hot-cut in while the agent
 * writes the next one. StreamingBlocksHost.tsx shows them, one card per block, in registry order.
 *
 * A hot cut reloads the whole React runtime, so "a block that stays where it is" is not React keeping a component
 * alive: it is this file deciding, after every reload, which blocks the user has already seen (they come back at once,
 * in place, without an entrance) and which are new (they spring in, and the ones already there glide to make room).
 * What was seen is kept in the hot-cut state snapshot (src/native/hotCut.ts), which outlives the reload.
 *
 * No React Native import here, so node tests load it.
 */
import type {ComponentType} from 'react';
import type {Language} from '../../i18n';
import type {LiveSubpage, PageOrder} from '../subpages/subpageModel';

/** What every block component is given. Sizes in dp. */
export interface StreamBlockProps {
  /** The board's inner width (the card's width). */
  width: number;
  language: Language;
  /** True while the board is the page on screen (pause timers and animations when false). */
  active: boolean;
}

/** One registered block (./registry.ts, written by the broker). */
export interface StreamBlock {
  /** `[a-z][a-z0-9-]{0,39}`: the React key, and how the agent names the block again to replace or remove it. */
  id: string;
  /** The board it belongs to; only `home` (the live desktop's streaming board) for now. */
  target: string;
  component: ComponentType<StreamBlockProps>;
}

export const STREAM_BLOCK_ID = /^[a-z][a-z0-9-]{0,39}$/;
export const STREAM_TARGETS: readonly string[] = ['home'];
/** Mirrors LiveUiStreamParser.MAX_BLOCKS_PER_TURN / LiveUiActions.MAX_STREAM_BLOCKS. */
export const MAX_STREAM_BLOCKS = 32;
/** The live data bus topic the broker's stream lane publishes its progress on (LiveUiStreamQueue.TOPIC). */
export const STREAM_TOPIC = 'liveui.stream';
/** Where the board's memory lives in the hot-cut snapshot (`scroll/<surface>`). */
export const STREAM_SNAPSHOT_SURFACE = 'livehome-stream';
/** The streaming board's id among the live desktop's subpages (./subpages/subpageModel.ts). */
export const STREAM_PAGE_ID = 'live-stream';

/** A block's entrance (dp, ms): a short spring up from just below, fading in. */
export const ENTRANCE = {fromY: 14, fromOpacity: 0, spring: {stiffness: 260, damping: 26, mass: 1}} as const;
/** The placeholder's breath: opacity between these, one full breath in `periodMs`. */
export const BREATH = {low: 0.35, high: 0.7, periodMs: 1600} as const;

/** The blocks of one board, in order, and the registry entries left out (logged once, never thrown). */
export interface StreamArrangement {
  blocks: readonly StreamBlock[];
  skipped: readonly {id: string; reason: string}[];
}

/**
 * The blocks of `target` in registry order. A bad entry (bad id, repeated id, other board, no component, over the
 * limit) is skipped, never thrown: one broken line must not cost the user the board, let alone the desktop.
 */
export function arrangeStreamBlocks(registry: readonly StreamBlock[] | null | undefined, target = 'home'): StreamArrangement {
  const blocks: StreamBlock[] = [];
  const skipped: {id: string; reason: string}[] = [];
  const seen = new Set<string>();
  for (const entry of Array.isArray(registry) ? registry : []) {
    if (typeof entry !== 'object' || entry === null) { skipped.push({id: String(entry), reason: 'not an entry'}); continue; }
    const id = typeof entry.id === 'string' ? entry.id : '';
    if (!STREAM_BLOCK_ID.test(id)) { skipped.push({id: String(entry.id), reason: 'bad id'}); continue; }
    if (seen.has(id)) { skipped.push({id, reason: 'duplicate id'}); continue; }
    if (!STREAM_TARGETS.includes(entry.target)) { skipped.push({id, reason: `unknown target ${String(entry.target)}`}); continue; }
    if (entry.target !== target) continue;
    if (typeof entry.component !== 'function' && (typeof entry.component !== 'object' || entry.component === null)) {
      skipped.push({id, reason: 'no component'});
      continue;
    }
    if (blocks.length >= MAX_STREAM_BLOCKS) { skipped.push({id, reason: `more than ${MAX_STREAM_BLOCKS} blocks`}); continue; }
    seen.add(id);
    blocks.push(entry);
  }
  return {blocks, skipped};
}

/** The React key of a block: its id, and nothing else (a block replaced in place keeps its key). */
export function blockKey(block: Pick<StreamBlock, 'id'>): string {
  return `stream:${block.id}`;
}

// ---- What the user has seen, across hot cuts -------------------------------------------------------------------------

/** The board's memory in the hot-cut snapshot. */
export interface StreamMemory {
  /** Blocks already shown (their entrance played). */
  seen: string[];
  /** The page the live desktop was on (a pager key: `desktop`, `subpage:<id>`), or null. */
  page: string | null;
}

/** The snapshot port (src/native/hotCutInstall.ts `hotCutState`); tests pass a map. */
export interface StreamSnapshot {
  savePosition(surfaceId: string, position: unknown): boolean;
  restorePosition(surfaceId: string): unknown;
}

const EMPTY_MEMORY: StreamMemory = {seen: [], page: null};

export function readMemory(snapshot: StreamSnapshot | null | undefined): StreamMemory {
  let raw: unknown = null;
  try { raw = snapshot?.restorePosition(STREAM_SNAPSHOT_SURFACE) ?? null; } catch { raw = null; }
  if (typeof raw !== 'object' || raw === null) return EMPTY_MEMORY;
  const value = raw as {seen?: unknown; page?: unknown};
  const seen = Array.isArray(value.seen) ? value.seen.filter((id): id is string => typeof id === 'string' && STREAM_BLOCK_ID.test(id)) : [];
  const page = typeof value.page === 'string' && value.page.length <= 64 ? value.page : null;
  return {seen: [...new Set(seen)].slice(0, MAX_STREAM_BLOCKS * 2), page};
}

export function writeMemory(snapshot: StreamSnapshot | null | undefined, memory: StreamMemory): boolean {
  try {
    return snapshot?.savePosition(STREAM_SNAPSHOT_SURFACE, {seen: memory.seen.slice(-MAX_STREAM_BLOCKS * 2), page: memory.page}) === true;
  } catch {
    return false;
  }
}

/**
 * How a board that just mounted (first start, or right after a hot cut) shows its blocks: `settled` are on screen in
 * the first frame, as they were, with no entrance; `incoming` join a frame later, each with its entrance, while the
 * settled ones glide to their new places (LayoutAnimation). A block the user has not seen is always incoming, so the
 * first block of a stream enters like every later one (and after a cold start the board's cards come in once).
 */
export function revealPlan(blocks: readonly Pick<StreamBlock, 'id'>[], memory: StreamMemory): {settled: string[]; incoming: string[]} {
  const seen = new Set(memory.seen);
  const ids = blocks.map(block => block.id);
  return {settled: ids.filter(id => seen.has(id)), incoming: ids.filter(id => !seen.has(id))};
}

/** Memory after the board showed `ids` (blocks no longer on the board are forgotten, so an id used again re-enters). */
export function rememberSeen(memory: StreamMemory, ids: readonly string[]): StreamMemory {
  return {...memory, seen: [...ids]};
}

/** True when the board has a block the user has not seen yet (the desktop then opens on the board). */
export function hasUnseen(blocks: readonly Pick<StreamBlock, 'id'>[], memory: StreamMemory): boolean {
  const seen = new Set(memory.seen);
  return blocks.some(block => !seen.has(block.id));
}

// ---- The broker's progress (live data topic liveui.stream) ------------------------------------------------------------

export interface StreamStatus {
  state: 'idle' | 'streaming' | 'done';
  /** The block being written now (its header arrived, its body has not closed yet). */
  pending: string | null;
  turn: string | null;
}

export const IDLE: StreamStatus = {state: 'idle', pending: null, turn: null};

/** The live data value, checked: anything unexpected is idle (a stale or garbled value never shows a spinner). */
export function parseStatus(value: unknown): StreamStatus {
  if (typeof value !== 'object' || value === null) return IDLE;
  const v = value as {state?: unknown; pending?: unknown; turn?: unknown};
  const state = v.state === 'streaming' || v.state === 'done' ? v.state : 'idle';
  const pending = typeof v.pending === 'string' && STREAM_BLOCK_ID.test(v.pending) ? v.pending : null;
  const turn = typeof v.turn === 'string' ? v.turn.slice(0, 128) : null;
  return {state, pending: state === 'streaming' ? pending : null, turn};
}

/**
 * The placeholder the board shows below its blocks: the block being written when it is not on the board yet (a new
 * id), `first` while a stream has begun and no block has arrived at all, or null.
 */
export function placeholder(status: StreamStatus, blocks: readonly Pick<StreamBlock, 'id'>[]): {id: string} | null {
  if (status.state !== 'streaming') return null;
  if (status.pending) return blocks.some(block => block.id === status.pending) ? null : {id: status.pending};
  return blocks.length === 0 ? {id: 'first'} : null;
}

// ---- The board among the desktop's pages -----------------------------------------------------------------------------

/**
 * The live subpages with the streaming board added (when there is one): first of the `after` pages, so it is one swipe
 * from the icons. A registered subpage that took the board's id loses to it (logged by the pager as a duplicate).
 */
export function withStreamBoard(subpages: readonly LiveSubpage[], board: LiveSubpage | null): readonly LiveSubpage[] {
  return board ? [board, ...subpages] : subpages;
}

/**
 * The page the live desktop opens on after a (re)load. The icon page, as stock, unless the board is there and either
 * the user was on it before this hot cut, or a stream is running or just ended and brought a block the user has not
 * seen: then the board, so a reply that is building the screen is watched where it grows, cut after cut.
 */
export function openingPage(order: PageOrder, blocks: readonly Pick<StreamBlock, 'id'>[], memory: StreamMemory, status: StreamStatus): number {
  const board = order.pages.findIndex(page => page.kind === 'subpage' && page.subpage.id === STREAM_PAGE_ID);
  if (board < 0) return order.desktopIndex;
  if (memory.page === `subpage:${STREAM_PAGE_ID}`) return board;
  if (status.state !== 'idle' && hasUnseen(blocks, memory)) return board;
  return order.desktopIndex;
}

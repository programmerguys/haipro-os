/**
 * The Bots list's row swipe (chat/BotRows SwipeableBotRow, chat/ChatSidebar), as pure rules free of React Native so
 * they run in plain Node tests:
 *
 * - Gesture: only a clearly sideways move takes the row ([isRowSwipe]): leftward on a closed row, either way on an open
 *   one, past the slop and well more horizontal than vertical. Anything else stays the list's (vertical scroll) or the
 *   row's own (a tap opens the Bot).
 * - Geometry: the row follows the finger ([swipeOffset]) between closed (0) and open (-[SWIPE_OPEN_WIDTH]) with a soft
 *   resistance past either end; letting go settles it by speed first, then by how far it went ([settleSwipe]).
 * - One open row at most ([swipeReducer]): starting to swipe a row closes any other; a vertical scroll, a tap on any
 *   row, Back, or the open row leaving the list closes it.
 */

/** One action button's width and the gap before each (two buttons: Pin / Unpin and Archive). */
export const SWIPE_ACTION_WIDTH = 68;
export const SWIPE_ACTION_GAP = 6;
export const SWIPE_ACTIONS = 2;
/** How far an open row has slid: both buttons and their gaps. */
export const SWIPE_OPEN_WIDTH = SWIPE_ACTIONS * (SWIPE_ACTION_WIDTH + SWIPE_ACTION_GAP);
/** A move shorter than this is still a tap (or the start of a scroll). */
export const SWIPE_SLOP = 10;
/** How much more sideways than vertical a move must be. */
export const SWIPE_DIRECTION_RATIO = 1.5;
/** A release faster than this (px/ms) decides by its direction alone. */
export const SWIPE_FLING_VELOCITY = 0.35;
/** Past either end the row moves this fraction of the finger. */
export const SWIPE_RESISTANCE = 0.2;

/** Whether a move of ([dx], [dy]) from the touch's start takes the row: sideways enough, and toward a change. */
export function isRowSwipe(dx: number, dy: number, open: boolean): boolean {
  const ax = Math.abs(dx), ay = Math.abs(dy);
  if (ax < SWIPE_SLOP || ax < ay * SWIPE_DIRECTION_RATIO) return false;
  // A closed row only opens leftward: a rightward move on it is never this row's (nothing to reveal there).
  return open || dx < 0;
}

/** The row's offset (≤ 0 at rest) for a finger [dx] from where the drag began at [base], with resistance past the ends. */
export function swipeOffset(base: number, dx: number, width: number = SWIPE_OPEN_WIDTH): number {
  const raw = base + dx;
  if (raw > 0) return raw * SWIPE_RESISTANCE;
  if (raw < -width) return -width + (raw + width) * SWIPE_RESISTANCE;
  return raw;
}

/** Where a released row settles: a fling decides by its direction; otherwise past halfway opens. */
export function settleSwipe(offset: number, vx: number, width: number = SWIPE_OPEN_WIDTH): boolean {
  if (vx <= -SWIPE_FLING_VELOCITY) return true;
  if (vx >= SWIPE_FLING_VELOCITY) return false;
  return offset < -width / 2;
}

/** Which row is open (at most one) and which one a finger is dragging. */
export interface SwipeState {
  openId: string | null;
  draggingId: string | null;
}

export type SwipeEvent =
  /** A finger took row [id]: any other open row closes. */
  | {type: 'begin'; id: string}
  /** Row [id] was let go and settled open or closed. */
  | {type: 'settle'; id: string; open: boolean}
  /** Close whatever is open: a tap, Back, an action taken. */
  | {type: 'close'}
  /** The list began to scroll vertically. */
  | {type: 'scroll'}
  /** The list now holds [ids]: an open or dragged row that left it is forgotten. */
  | {type: 'prune'; ids: readonly string[]};

export const SWIPE_IDLE: SwipeState = {openId: null, draggingId: null};

export function swipeReducer(state: SwipeState, event: SwipeEvent): SwipeState {
  switch (event.type) {
    case 'begin':
      return {openId: state.openId === event.id ? state.openId : null, draggingId: event.id};
    case 'settle': {
      const openId = event.open ? event.id : state.openId === event.id ? null : state.openId;
      const draggingId = state.draggingId === event.id ? null : state.draggingId;
      return openId === state.openId && draggingId === state.draggingId ? state : {openId, draggingId};
    }
    case 'close':
      return state.openId === null ? state : {...state, openId: null};
    case 'scroll':
      // A drag in progress keeps going (the row refused to hand over its touch); only the open row closes.
      return state.openId === null ? state : {...state, openId: null};
    case 'prune': {
      const openId = state.openId !== null && event.ids.includes(state.openId) ? state.openId : null;
      const draggingId = state.draggingId !== null && event.ids.includes(state.draggingId) ? state.draggingId : null;
      return openId === state.openId && draggingId === state.draggingId ? state : {openId, draggingId};
    }
  }
}

/** What a tap on a row does: with any row open it only closes that row (it never opens a Bot by accident). */
export const rowTapAction = (state: SwipeState): 'close' | 'open' => state.openId !== null ? 'close' : 'open';

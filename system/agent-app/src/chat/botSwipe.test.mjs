import test from 'node:test';
import assert from 'node:assert/strict';
import {
  isRowSwipe, rowTapAction, settleSwipe, SWIPE_ACTION_GAP, SWIPE_ACTION_WIDTH, SWIPE_ACTIONS, SWIPE_FLING_VELOCITY, SWIPE_IDLE,
  SWIPE_OPEN_WIDTH, SWIPE_RESISTANCE, SWIPE_SLOP, swipeOffset, swipeReducer,
} from './botSwipe.ts';

test('gesture: only a clearly sideways move takes a row; a closed row only opens leftward', () => {
  assert.equal(SWIPE_OPEN_WIDTH, SWIPE_ACTIONS * (SWIPE_ACTION_WIDTH + SWIPE_ACTION_GAP));
  assert.equal(isRowSwipe(-SWIPE_SLOP, 0, false), true, 'leftward past the slop opens a closed row');
  assert.equal(isRowSwipe(-(SWIPE_SLOP - 1), 0, false), false, 'within the slop it is still a tap');
  assert.equal(isRowSwipe(30, 0, false), false, 'rightward on a closed row: nothing to reveal, left to the list');
  assert.equal(isRowSwipe(30, 0, true), true, 'rightward on an open row closes it');
  assert.equal(isRowSwipe(-30, 25, false), false, 'diagonal: not clearly sideways, the list keeps it');
  assert.equal(isRowSwipe(-30, 19, false), true, '1.5× more sideways than vertical');
  assert.equal(isRowSwipe(-4, 60, true), false, 'a vertical scroll is never a swipe');
});

test('geometry: the row follows the finger between 0 and -open, softly resisting past either end', () => {
  assert.equal(swipeOffset(0, -40), -40);
  assert.equal(swipeOffset(-SWIPE_OPEN_WIDTH, 30), -SWIPE_OPEN_WIDTH + 30, 'an open row drags back from where it was');
  assert.equal(swipeOffset(0, 50), 50 * SWIPE_RESISTANCE, 'past closed: resistance');
  assert.equal(swipeOffset(0, -SWIPE_OPEN_WIDTH - 100), -SWIPE_OPEN_WIDTH - 100 * SWIPE_RESISTANCE, 'past open: resistance');
});

test('settle: a fling decides by direction; otherwise past halfway opens', () => {
  assert.equal(settleSwipe(-10, -SWIPE_FLING_VELOCITY), true, 'a quick flick left opens even from a short drag');
  assert.equal(settleSwipe(-SWIPE_OPEN_WIDTH, SWIPE_FLING_VELOCITY), false, 'a quick flick right closes even from open');
  assert.equal(settleSwipe(-(SWIPE_OPEN_WIDTH / 2) - 1, 0), true);
  assert.equal(settleSwipe(-(SWIPE_OPEN_WIDTH / 2) + 1, 0), false);
});

test('one open row at most: swiping another closes the first; scroll, close and taps put it away', () => {
  let state = SWIPE_IDLE;
  state = swipeReducer(state, {type: 'begin', id: 'a'});
  assert.deepEqual(state, {openId: null, draggingId: 'a'});
  state = swipeReducer(state, {type: 'settle', id: 'a', open: true});
  assert.deepEqual(state, {openId: 'a', draggingId: null});
  assert.equal(rowTapAction(state), 'close', 'with a row open a tap only closes it');
  state = swipeReducer(state, {type: 'begin', id: 'b'});
  assert.deepEqual(state, {openId: null, draggingId: 'b'}, 'starting on another row closes the open one');
  state = swipeReducer(state, {type: 'settle', id: 'b', open: true});
  assert.equal(state.openId, 'b');
  state = swipeReducer(state, {type: 'begin', id: 'b'});
  assert.deepEqual(state, {openId: 'b', draggingId: 'b'}, 'dragging the open row itself keeps it open meanwhile');
  state = swipeReducer(state, {type: 'settle', id: 'b', open: false});
  assert.deepEqual(state, SWIPE_IDLE, 'dragged shut');
  assert.equal(rowTapAction(state), 'open');
  state = swipeReducer(swipeReducer(state, {type: 'begin', id: 'c'}), {type: 'settle', id: 'c', open: true});
  state = swipeReducer(state, {type: 'scroll'});
  assert.deepEqual(state, SWIPE_IDLE, 'a vertical scroll closes it');
  state = swipeReducer(swipeReducer(state, {type: 'begin', id: 'c'}), {type: 'settle', id: 'c', open: true});
  assert.deepEqual(swipeReducer(state, {type: 'close'}), SWIPE_IDLE, 'Back, a tap or an action closes it');
  assert.equal(swipeReducer(SWIPE_IDLE, {type: 'close'}), SWIPE_IDLE, 'nothing open: the same state (no re-render)');
});

test('cleanup: a row that leaves the list (archived, filtered out) is forgotten; a late settle of a gone drag changes nothing', () => {
  let state = swipeReducer(swipeReducer(SWIPE_IDLE, {type: 'begin', id: 'a'}), {type: 'settle', id: 'a', open: true});
  assert.equal(swipeReducer(state, {type: 'prune', ids: ['a', 'b']}), state, 'still listed: kept as is');
  assert.deepEqual(swipeReducer(state, {type: 'prune', ids: ['b']}), SWIPE_IDLE);
  state = swipeReducer(SWIPE_IDLE, {type: 'begin', id: 'x'});
  assert.deepEqual(swipeReducer(state, {type: 'prune', ids: []}), SWIPE_IDLE, 'a dragged row that vanished');
  const open = {openId: 'a', draggingId: null};
  assert.equal(swipeReducer(open, {type: 'settle', id: 'z', open: false}), open, 'another row settling shut leaves the open one alone');
});

test('row settle runs on the JS driver and lands exactly, with animated nodes built once (no stale native offset)', async () => {
  const {readFileSync} = await import('node:fs');
  const source = readFileSync(new URL('./BotRows.tsx', import.meta.url), 'utf8');
  const row = source.slice(source.indexOf('export function SwipeableBotRow'), source.indexOf('function SwipeAction('));
  assert.match(row, /useNativeDriver: false/);
  assert.doesNotMatch(row, /useNativeDriver: true/);
  assert.match(row, /if \(finished\) offset\.setValue\(toValue\)/);
  assert.match(row, /useMemo\(\(\) => Animated\.add\(offset, SWIPE_OPEN_WIDTH\), \[offset\]\)/);
  assert.match(row, /useMemo\(\(\) => offset\.interpolate\(/);
});

import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {
  BOTTOM_STICK_DISTANCE,
  HISTORY_PAGE_SIZE,
  INITIAL_WINDOW_SIZE,
  LruMap,
  SCROLL_CACHE_LIMIT,
  ScrollPositionCache,
  capturePosition,
  extendWindow,
  hasOlder,
  initialWindow,
  restoreOffset,
  shouldLoadOlder,
  windowForPosition,
  windowStartIndex,
  windowedBlocks,
} from './chatWindow.ts';
import {distanceFromBottom} from './chatScroll.ts';

const rowsOf = (count, from = 0) => Array.from({length: count}, (_, i) => ({id: `m${from + i}`}));
// Rows of varied height (a long reply, a one-line question...), stable per id.
const heightOf = id => 60 + (Number(id.slice(1)) * 37) % 140;
const PADDING_TOP = 96, PADDING_BOTTOM = 120, VIEWPORT = 800;

/** What the list lays out for `rows`: each row's frame in content coordinates, and the content height. */
function layoutOf(rows) {
  const frames = new Map();
  let y = PADDING_TOP;
  for (const row of rows) {
    const height = heightOf(row.id);
    frames.set(row.id, {y, height});
    y += height;
  }
  return {frames, contentHeight: y + PADDING_BOTTOM};
}

/** A conversation open on screen: its window, its laid-out rows, and where it is scrolled. */
function open(blocks, position) {
  const window = windowForPosition(blocks, position);
  const rows = windowedBlocks(blocks, window);
  const {frames, contentHeight} = layoutOf(rows);
  const maxOffset = Math.max(0, contentHeight - VIEWPORT);
  // The one programmatic, unanimated step the screen takes before it shows the list.
  const offsetY = position?.mode === 'anchor' && frames.has(position.anchorId)
    ? restoreOffset({anchor: frames.get(position.anchorId), anchorOffsetPx: position.anchorOffsetPx, contentHeight, viewportHeight: VIEWPORT})
    : maxOffset;
  return {window, rows, frames, contentHeight, offsetY};
}

function leave(view) {
  return capturePosition({rows: view.rows, frames: view.frames, offsetY: view.offsetY,
    distanceFromBottom: distanceFromBottom(view.contentHeight, VIEWPORT, view.offsetY), windowStartId: view.rows[0]?.id ?? ''});
}

/** Where a row sits on screen: its top relative to the viewport top. */
const onScreen = (view, id) => view.frames.get(id).y - view.offsetY;

test('a conversation opens with only its newest INITIAL_WINDOW_SIZE rows mounted', () => {
  assert.equal(INITIAL_WINDOW_SIZE, 12);
  const blocks = rowsOf(240);
  const window = initialWindow(blocks);
  const rows = windowedBlocks(blocks, window);
  assert.equal(rows.length, 12);
  assert.deepEqual(rows.map(row => row.id), rowsOf(12, 228).map(row => row.id));
  assert.equal(hasOlder(blocks, window), true);
  // A short conversation mounts all of it, and has nothing older.
  const short = rowsOf(5);
  assert.equal(windowedBlocks(short, initialWindow(short)).length, 5);
  assert.equal(hasOlder(short, initialWindow(short)), false);
  assert.deepEqual(windowedBlocks([], initialWindow([])), []);
});

test('rows that arrive later join below and never push the window\'s rows out of it', () => {
  const blocks = rowsOf(40);
  const window = initialWindow(blocks);
  const grown = [...blocks, ...rowsOf(5, 40)];
  const rows = windowedBlocks(grown, window);
  assert.equal(rows[0].id, 'm28');
  assert.equal(rows.length, 17);
  // The first row settling under a new id keeps as many rows as before.
  const renamed = grown.map(row => row.id === 'm28' ? {id: 'native-28'} : row);
  assert.equal(windowedBlocks(renamed, {startId: 'm28', size: 17}).length, 17);
});

test('nearing the top loads one page of older rows at a time, until the first row', () => {
  const blocks = rowsOf(50);
  let window = initialWindow(blocks);
  assert.equal(shouldLoadOlder({offsetY: VIEWPORT * 3, viewportHeight: VIEWPORT, hasOlder: true, loading: false}), false);
  assert.equal(shouldLoadOlder({offsetY: VIEWPORT / 2, viewportHeight: VIEWPORT, hasOlder: true, loading: false}), true);
  assert.equal(shouldLoadOlder({offsetY: 0, viewportHeight: VIEWPORT, hasOlder: true, loading: true}), false, 'one page at a time');
  assert.equal(shouldLoadOlder({offsetY: 0, viewportHeight: VIEWPORT, hasOlder: false, loading: false}), false);

  window = extendWindow(blocks, window);
  assert.equal(windowedBlocks(blocks, window).length, INITIAL_WINDOW_SIZE + HISTORY_PAGE_SIZE);
  assert.equal(windowStartIndex(blocks, window), 50 - 12 - 18);
  window = extendWindow(blocks, window);
  window = extendWindow(blocks, window);
  assert.equal(windowStartIndex(blocks, window), 0);
  assert.equal(hasOlder(blocks, window), false);
  assert.equal(windowedBlocks(blocks, window), blocks);
});

test('older rows joining at the top leave the reader\'s row where it was on screen', () => {
  const blocks = rowsOf(60);
  const before = open(blocks, undefined);
  // The reader scrolls near the top of the window.
  before.offsetY = 150;
  const reading = leave(before);
  assert.equal(reading.mode, 'anchor');
  const window = extendWindow(blocks, before.window);
  const rows = windowedBlocks(blocks, window);
  const {frames, contentHeight} = layoutOf(rows);
  // maintainVisibleContentPosition moves the offset by exactly the height added above the row.
  const added = frames.get(reading.anchorId).y - before.frames.get(reading.anchorId).y;
  const after = {window, rows, frames, contentHeight, offsetY: before.offsetY + added};
  assert.equal(onScreen(after, reading.anchorId), onScreen(before, reading.anchorId));
  assert.equal(added, rows.slice(0, HISTORY_PAGE_SIZE).reduce((sum, row) => sum + heightOf(row.id), 0));
});

test('a task never opened before lands at its newest message in one step', () => {
  const cache = new ScrollPositionCache();
  const blocks = rowsOf(120);
  const view = open(blocks, cache.get('task-b/chat'));
  assert.equal(view.rows.length, INITIAL_WINDOW_SIZE);
  assert.equal(view.offsetY, view.contentHeight - VIEWPORT);
  assert.equal(distanceFromBottom(view.contentHeight, VIEWPORT, view.offsetY), 0);
  // Its newest row is fully on screen above the composer's padding.
  const last = view.rows.at(-1).id;
  assert.equal(onScreen(view, last) + heightOf(last), VIEWPORT - PADDING_BOTTOM);
});

test('a task left in the middle reopens on the same half-visible rows, to the pixel, after new messages arrive', () => {
  const cache = new ScrollPositionCache();
  let blocks = rowsOf(80);
  const first = open(blocks, undefined);
  // The reader pages up once and stops with a row cut in half by the viewport top.
  first.window = extendWindow(blocks, first.window);
  first.rows = windowedBlocks(blocks, first.window);
  Object.assign(first, layoutOf(first.rows));
  const cut = first.rows[10];
  const cutFrame = first.frames.get(cut.id);
  first.offsetY = cutFrame.y + Math.round(cutFrame.height / 2);
  const bottomEdge = first.offsetY + VIEWPORT;
  const halfAtBottom = first.rows.find(row => {
    const frame = first.frames.get(row.id);
    return frame.y < bottomEdge && frame.y + frame.height > bottomEdge;
  });
  assert.ok(halfAtBottom, 'a row is cut by the viewport bottom too');

  const left = leave(first);
  assert.deepEqual(left, {mode: 'anchor', anchorId: cut.id, anchorOffsetPx: -Math.round(cutFrame.height / 2), windowStartId: first.rows[0].id});
  cache.set('task-a/chat', left);

  // Away, the task gets seven new messages: the old rows are pushed up in the conversation.
  blocks = [...blocks, ...rowsOf(7, 80)];
  const back = open(blocks, cache.get('task-a/chat'));
  // The window still reaches the anchor and the same rows above it.
  assert.equal(back.rows[0].id, first.rows[0].id);
  assert.ok(back.rows.some(row => row.id === cut.id));
  assert.equal(back.rows.length, first.rows.length + 7);
  // Both half-visible rows are exactly where they were on screen.
  assert.equal(onScreen(back, cut.id), onScreen(first, cut.id));
  assert.equal(onScreen(back, halfAtBottom.id), onScreen(first, halfAtBottom.id));
  // An absolute scrollY would not have survived: the content above the anchor is unchanged but the
  // remembered offset is relative to the row, so the restore is independent of what grew below.
  assert.equal(back.offsetY, first.offsetY);
});

test('a remembered anchor reopens right even when the rows above it are now a different window', () => {
  let blocks = rowsOf(100);
  const first = open(blocks, undefined);
  first.offsetY = 200;
  const left = leave(first);
  // The window's old first row is gone (history re-read under new ids): a page above the anchor stands in.
  blocks = blocks.map(row => row.id === left.windowStartId ? {id: 'm9000'} : row);
  blocks = [...blocks, ...rowsOf(3, 100)];
  const back = open(blocks, left);
  assert.ok(back.rows.some(row => row.id === left.anchorId));
  assert.equal(onScreen(back, left.anchorId), onScreen(first, left.anchorId));
  // An anchor that no longer exists opens at the newest message instead.
  const gone = open(rowsOf(20, 500), left);
  assert.equal(gone.offsetY, gone.contentHeight - VIEWPORT);
});

test('a task left at its newest message reopens at its new newest message', () => {
  const cache = new ScrollPositionCache();
  let blocks = rowsOf(30);
  const first = open(blocks, undefined);
  // Within BOTTOM_STICK_DISTANCE of the end counts as the end.
  first.offsetY -= BOTTOM_STICK_DISTANCE;
  const left = leave(first);
  assert.deepEqual(left, {mode: 'bottom'});
  cache.set('task-a/chat', left);
  blocks = [...blocks, ...rowsOf(4, 30)];
  const back = open(blocks, cache.get('task-a/chat'));
  assert.equal(back.rows.at(-1).id, 'm33');
  assert.equal(back.rows.length, INITIAL_WINDOW_SIZE);
  assert.equal(back.offsetY, back.contentHeight - VIEWPORT);
  // One dp further up is reading, not the end.
  first.offsetY -= 1;
  assert.equal(leave(first).mode, 'anchor');
});

test('restoring clamps to the content, and capture needs a laid-out row', () => {
  assert.equal(restoreOffset({anchor: {y: 100, height: 50}, anchorOffsetPx: 300, contentHeight: 2000, viewportHeight: 800}), 0);
  assert.equal(restoreOffset({anchor: {y: 1900, height: 50}, anchorOffsetPx: -40, contentHeight: 2000, viewportHeight: 800}), 1200);
  assert.equal(capturePosition({rows: rowsOf(3), frames: new Map(), offsetY: 400, distanceFromBottom: 500, windowStartId: 'm0'}), null);
});

test('reading positions are kept for the SCROLL_CACHE_LIMIT most recently used conversations', () => {
  assert.equal(SCROLL_CACHE_LIMIT, 30);
  const cache = new ScrollPositionCache();
  for (let i = 0; i < 30; i += 1) cache.set(`t${i}`, {mode: 'bottom'});
  cache.get('t0');
  cache.set('t30', {mode: 'bottom'});
  assert.equal(cache.size, 30);
  assert.equal(cache.has('t0'), true, 'reading it made it recent');
  assert.equal(cache.has('t1'), false, 'the least recently used left');
  cache.delete('t0');
  assert.equal(cache.get('t0'), undefined);
  const tiny = new LruMap(1);
  tiny.set('a', 1);
  tiny.set('b', 2);
  assert.equal(tiny.get('a'), undefined);
  assert.equal(tiny.get('b'), 2);
});

test('the chat screen mounts the window, restores unanimated behind a hidden frame and keeps position on prepend', async () => {
  const screen = await readFile(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(screen, /<FlatList key=\{viewKey\} ref=\{scroll\} data=\{rows\}/);
  assert.match(screen, /windowedBlocks\(visibleBlocks, chatWindow\.window\)/);
  assert.match(screen, /maintainVisibleContentPosition=\{\{minIndexForVisible: 0\}\}/);
  assert.match(screen, /CellRendererComponent=\{ChatRowCell\}/);
  assert.match(screen, /hidden && styles\.settling/);
  assert.match(screen, /settling: \{opacity: 0\}/);
  assert.match(screen, /scrollToOffset\(\{offset: restoreOffset\([^)]*\), animated: false\}\)/);
  assert.match(screen, /scrollToEnd\(false\)/);
  // The old absolute-offset restore is gone.
  assert.doesNotMatch(screen, /restoreY/);
});

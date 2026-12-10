import assert from 'node:assert/strict';
import test from 'node:test';
import {createStateSnapshot, MAX_VALUE_BYTES} from '../native/hotCut.ts';
import {createChatHotCutKeeper, createChatPlaceKeeper, parsePosition, SCROLL_INTERVAL_MS} from './chatHotCutKeeper.ts';

/** The native mmap store as JS sees it (HotCutStateSnapshot.kt): survives the "reload" below. */
function fakeNativeStore() {
  const store = new Map();
  const writes = [];
  return {
    store, writes,
    hotCutStatePut: (k, v) => { writes.push(k); store.set(k, v); return true; },
    hotCutStateGet: (k) => store.get(k) ?? null,
    hotCutStateRemove: (k) => { store.delete(k); return true; },
  };
}

/** One JS runtime: a fresh keeper over the same native store, as after a same-host reload. */
function runtime(native, now = () => 0) {
  return createChatHotCutKeeper(createStateSnapshot(native), {enabled: true, now});
}

test('a draft typed right before the hot cut comes back in the new runtime', () => {
  const native = fakeNativeStore();
  const before = runtime(native);
  assert.equal(before.reconcile('s1', ''), null, 'nothing kept yet');
  before.draftChanged('s1', 'hel');
  before.draftChanged('s1', 'hello wor');
  // Reload: the composer's async store only had "hel" when the runtime went away.
  const after = runtime(native);
  assert.equal(after.reconcile('s1', 'hel'), 'hello wor');
  assert.equal(after.reconcile('s1', 'hel'), null, 'once per conversation per runtime');
});

test('nothing is mirrored before the conversation draft is restored, so the restore blank never erases it', () => {
  const native = fakeNativeStore();
  runtime(native).reconcile('s1', '') ;
  const first = runtime(native);
  first.draftChanged('s1', 'x'); // not reconciled in this runtime yet: ignored
  assert.equal(native.writes.length, 0);
  first.reconcile('s1', '');
  first.draftChanged('s1', 'draft');
  const second = runtime(native);
  second.draftChanged('s1', ''); // the composer shows '' while restoring
  assert.equal(second.reconcile('s1', ''), 'draft');
});

test('the same draft as restored needs no change, and clearing the draft clears the key', () => {
  const native = fakeNativeStore();
  const a = runtime(native);
  a.reconcile('s1', '');
  a.draftChanged('s1', 'same');
  assert.equal(runtime(native).reconcile('s1', 'same'), null);
  a.draftChanged('s1', '');
  assert.equal(native.store.has('draft/s1'), false);
  assert.equal(runtime(native).reconcile('s1', 'old text'), null);
});

test('backspacing char by char to empty leaves nothing for the next runtime to resurrect (-1 composer)', () => {
  const native = fakeNativeStore();
  const a = runtime(native);
  a.reconcile('s1', '');
  for (const text of ['n', '你', '你好', '你好 a', '你好 ab']) a.draftChanged('s1', text);
  for (const text of ['你好 a', '你好 ', '你好', '你', '']) a.draftChanged('s1', text);
  assert.equal(native.store.has('draft/s1'), false, 'the empty draft removes the key');
  // A second surface on the same runtime (the conversation Activity) restores the emptied draft: still nothing.
  a.draftChanged('s1', '');
  assert.equal(native.store.has('draft/s1'), false);
  // Reload, then re-entry with the composer's own store already empty: no older text comes back.
  assert.equal(runtime(native).reconcile('s1', ''), null);
});

test('a draft over 16 KB is not written and removes the older one (never resurrect a shorter draft)', () => {
  const native = fakeNativeStore();
  const a = runtime(native);
  a.reconcile('s1', '');
  a.draftChanged('s1', 'short');
  a.draftChanged('s1', 'y'.repeat(MAX_VALUE_BYTES + 1));
  assert.equal(native.store.has('draft/s1'), false);
  assert.equal(runtime(native).reconcile('s1', 'y'.repeat(10)), null);
});

test('drafts of different conversations are kept apart', () => {
  const native = fakeNativeStore();
  const a = runtime(native);
  a.reconcile('s1', ''); a.reconcile('s2', '');
  a.draftChanged('s1', 'one'); a.draftChanged('s2', 'two');
  const b = runtime(native);
  assert.equal(b.reconcile('s2', ''), 'two');
  assert.equal(b.reconcile('s1', ''), 'one');
});

test('the reading position is throttled while scrolling, forced at scroll end, and read back after the cut', () => {
  const native = fakeNativeStore();
  let clock = 1000;
  const a = runtime(native, () => clock);
  const at = (offset) => ({mode: 'anchor', anchorId: 'm42', anchorOffsetPx: offset, windowStartId: 'm10'});
  a.rememberPosition('thread:s1', at(-10));
  clock += 30; a.rememberPosition('thread:s1', at(-20));
  clock += 30; a.rememberPosition('thread:s1', at(-30));
  assert.equal(native.writes.length, 1, 'one write per interval while scrolling');
  a.rememberPosition('thread:s1', at(-30), true);
  assert.equal(native.writes.length, 2, 'scroll end always lands');
  clock += SCROLL_INTERVAL_MS; a.rememberPosition('thread:s1', at(-30));
  assert.equal(native.writes.length, 2, 'an unchanged position is not rewritten');
  assert.deepEqual(runtime(native).restorePosition('thread:s1'), at(-30));
  assert.equal(runtime(native).restorePosition('thread:other'), null);
});

test('malformed or foreign positions are ignored', () => {
  assert.deepEqual(parsePosition({mode: 'bottom'}), {mode: 'bottom'});
  assert.equal(parsePosition({mode: 'anchor', anchorId: '', anchorOffsetPx: 1, windowStartId: ''}), null);
  assert.equal(parsePosition({mode: 'anchor', anchorId: 'a', anchorOffsetPx: Number.NaN, windowStartId: ''}), null);
  assert.equal(parsePosition('{"mode":"bottom"}'), null);
  const native = fakeNativeStore();
  native.store.set('scroll/v', '{torn');
  assert.equal(runtime(native).restorePosition('v'), null);
});

test('everything is inert while hot bundles are off', () => {
  const native = fakeNativeStore();
  const off = createChatHotCutKeeper(createStateSnapshot(native), {enabled: false});
  assert.equal(off.reconcile('s1', ''), null);
  off.draftChanged('s1', 'x');
  off.rememberPosition('v', {mode: 'bottom'}, true);
  assert.equal(off.restorePosition('v'), null);
  assert.equal(native.writes.length, 0);
  // And with no native store at all (an older APK under a newer bundle).
  const none = createChatHotCutKeeper(createStateSnapshot(null), {enabled: true});
  assert.equal(none.reconcile('s1', ''), null);
});

/** The StateCells keeper as the chat sees it (src/state/restoreContract.ts), recording calls. */
function fakePlaceCells({session = null, focus = null} = {}) {
  const log = [];
  return {
    log,
    sessionSelected: (id) => { log.push(['session', id]); return true; },
    sessionCleared: () => { log.push(['cleared']); return true; },
    takeSession: () => { const s = session; session = null; return s; },
    focusChanged: (id, f) => { log.push(['focus', id, {...f}]); },
    takeFocus: (id) => { const f = focus?.[id] ?? null; if (focus) delete focus[id]; return f; },
  };
}

test('place: only the surface that owns the selection writes session/current; a new chat clears it', () => {
  const cells = fakePlaceCells();
  const place = createChatPlaceKeeper(cells);
  place.conversationSelected('thr_1', false);
  assert.deepEqual(cells.log, [], 'the -1 page does not own the choice');
  place.conversationSelected('thr_1', true);
  place.conversationSelected('', true);
  assert.deepEqual(cells.log, [['session', 'thr_1'], ['cleared']]);
});

test('place: the restored conversation is handed out once, and only to the owning surface', () => {
  const place = createChatPlaceKeeper(fakePlaceCells({session: 'thr_9'}));
  assert.equal(place.restoredConversation(false), null);
  assert.equal(place.restoredConversation(true), 'thr_9');
  assert.equal(place.restoredConversation(true), null);
  assert.equal(createChatPlaceKeeper(null).restoredConversation(true), null, 'no store: nothing');
});

test('place: focus, blur and caret merge into one value per conversation; repeats are not written', () => {
  const cells = fakePlaceCells();
  const place = createChatPlaceKeeper(cells);
  place.focusChanged('s1', true, true);
  place.selectionChanged('s1', 7, 3);
  place.selectionChanged('s1', 3, 7);
  place.focusChanged('s1', false, true);
  place.selectionChanged('s1', -1, 2);
  assert.deepEqual(cells.log, [
    ['focus', 's1', {focused: true, selStart: 0, selEnd: 0, imeVisible: true}],
    ['focus', 's1', {focused: true, selStart: 3, selEnd: 7, imeVisible: true}],
    ['focus', 's1', {focused: false, selStart: 3, selEnd: 7, imeVisible: false}],
  ]);
});

test('place: a focus intent comes back once, only if the input was focused, clamped to the text', () => {
  const place = createChatPlaceKeeper(fakePlaceCells({focus: {
    s1: {focused: true, selStart: 4, selEnd: 40, imeVisible: true},
    s2: {focused: false, selStart: 1, selEnd: 1, imeVisible: false},
  }}));
  assert.deepEqual(place.takeFocusIntent('s1', 10), {selStart: 4, selEnd: 10});
  assert.equal(place.takeFocusIntent('s1', 10), null, 'once');
  assert.equal(place.takeFocusIntent('s2', 10), null, 'blurred: no refocus');
  assert.equal(place.takeFocusIntent('', 10), null);
});

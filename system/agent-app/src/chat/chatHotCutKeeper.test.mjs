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

const idA = 'af14094a-fa60-40dc-a9f4-047695ae786a';
const idB = 'c0400088-3850-4034-b803-4352935e4be4';
const edit = (text, id = idA, revision = 'r1') => ({id, revision, text});

test('the latest unacknowledged edit recovers once across both surfaces', async () => {
  const native = fakeNativeStore();
  const before = runtime(native);
  await before.reconcile('s1', assert.fail);
  before.checkpoint('s1', 'conversation', edit('hel'));
  before.checkpoint('s1', 'conversation', edit('hello wor', idB));
  before.acknowledge('s1', 'conversation', idA);
  before.checkpoint('s1', 'conversation', edit('late', idA), true);
  await before.reconcile('s1', assert.fail);
  const after = runtime(native), recovered = [];
  await Promise.all([after.reconcile('s1', e => recovered.push(e)), after.reconcile('s1', assert.fail)]);
  assert.deepEqual(recovered, [edit('hello wor', idB)]);
  assert.equal(native.store.size, 0);
});

test('rendered text and stale pre-revision mirrors cannot become writes', async () => {
  const native = fakeNativeStore();
  createStateSnapshot(native).saveDraft('s1', 'already cleared elsewhere');
  native.store.set('draft/pending-v2/conversation/s1', 'malformed');
  const before = runtime(native);
  await before.reconcile('s1', assert.fail);
  before.checkpoint('', 'conversation', edit('no session'));
  assert.equal(native.writes.length, 1);
});

test('the pending delete stays distinct from a missing draft until acknowledged', async () => {
  const native = fakeNativeStore();
  const a = runtime(native);
  for (const text of ['n', '你好', '你好 a', '你好', '你', '']) a.checkpoint('s1', 'minusOne', edit(text));
  const next = runtime(native), saved = [];
  await next.reconcile('s1', e => saved.push(e));
  assert.deepEqual(saved, [edit('')]);
  next.checkpoint('s1', 'minusOne', edit('', idB));
  next.acknowledge('s1', 'minusOne', idB);
  assert.equal(native.store.size, 0);
  await runtime(native).reconcile('s1', assert.fail);
});

test('an oversized checkpoint removes the stale short edit', async () => {
  const native = fakeNativeStore(), a = runtime(native);
  a.checkpoint('s1', 'conversation', edit('short'));
  a.checkpoint('s1', 'conversation', edit('y'.repeat(MAX_VALUE_BYTES + 1), idB));
  assert.equal(native.store.size, 0);
  await runtime(native).reconcile('s1', assert.fail);
});

test('sessions and the two entry points keep independent pending operations', async () => {
  const native = fakeNativeStore(), a = runtime(native);
  a.checkpoint('s1', 'conversation', edit('one'));
  a.checkpoint('s1', 'minusOne', edit('two', idB));
  a.checkpoint('s2', 'conversation', edit('three'));
  const after = runtime(native), saved = [];
  await after.reconcile('s2', e => saved.push(e.text));
  await after.reconcile('s1', e => saved.push(e.text));
  assert.deepEqual(saved, ['three', 'one', 'two']);
});

test('a failed recovery retries, without deleting an edit that arrived during acknowledgement', async () => {
  const native = fakeNativeStore();
  runtime(native).checkpoint('s1', 'conversation', edit('one'));
  const after = runtime(native);
  await assert.rejects(after.reconcile('s1', async () => { throw new Error('unavailable'); }), /unavailable/);
  await after.reconcile('s1', async current => {
    assert.equal(current.text, 'one');
    after.checkpoint('s1', 'conversation', edit('two', idB));
  });
  const saved = [];
  await runtime(native).reconcile('s1', e => saved.push(e.text));
  assert.deepEqual(saved, ['two']);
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

test('everything is inert while hot bundles are off', async () => {
  const native = fakeNativeStore();
  const off = createChatHotCutKeeper(createStateSnapshot(native), {enabled: false});
  await off.reconcile('s1', assert.fail);
  off.checkpoint('s1', 'conversation', edit('x'));
  off.rememberPosition('v', {mode: 'bottom'}, true);
  assert.equal(off.restorePosition('v'), null);
  assert.equal(native.writes.length, 0);
  // And with no native store at all (an older APK under a newer bundle).
  const none = createChatHotCutKeeper(createStateSnapshot(null), {enabled: true});
  await none.reconcile('s1', assert.fail);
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

test('if the snapshot cannot fit, the cut waits for the matching save acknowledgement', () => {
  const native = fakeNativeStore();
  let holds = 0;
  const keeper = createChatHotCutKeeper(createStateSnapshot(native),
    {enabled: true, holdUnsaved() { holds++; return () => { holds--; }; }});
  const large = '你'.repeat(8000);
  keeper.checkpoint('thread', 'conversation', edit(large));
  keeper.checkpoint('thread', 'conversation', edit(large + '!', idB));
  assert.equal(holds, 1);
  keeper.acknowledge('thread', 'conversation', idA);
  assert.equal(holds, 1);
  keeper.acknowledge('thread', 'conversation', idB);
  assert.equal(holds, 0);
  keeper.checkpoint('thread', 'minusOne', edit(large));
  keeper.checkpoint('thread', 'minusOne', edit('back to normal', idB));
  assert.equal(holds, 0);
});

test('a live oversized edit outranks stale storage when an older save completes late', async () => {
  const native = fakeNativeStore();
  native.hotCutStateRemove = () => false; // disk still holds A
  let holds = 0;
  const keeper = createChatHotCutKeeper(createStateSnapshot(native), {
    enabled: true, holdUnsaved() { holds++; return () => { holds--; }; },
  });
  await keeper.reconcile('thread', assert.fail);
  keeper.checkpoint('thread', 'conversation', edit('small', idA));
  const large = edit('大'.repeat(7000), idB);
  keeper.checkpoint('thread', 'conversation', large);
  keeper.failed('thread', 'conversation', idB);
  keeper.checkpoint('thread', 'conversation', edit('late', idA, 'r2'), true);
  keeper.acknowledge('thread', 'conversation', idA);
  assert.equal(holds, 1);
  let recovered = null;
  await keeper.reconcile('thread', async value => { recovered = value; });
  assert.equal(recovered?.id, idB);
  assert.equal(recovered?.revision, large.revision);
  assert.equal(recovered?.text.length, large.text.length);
  assert.equal(holds, 0);
});

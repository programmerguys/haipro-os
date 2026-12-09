import assert from 'node:assert/strict';
import test from 'node:test';
import {createStateSnapshot, MAX_VALUE_BYTES} from '../native/hotCut.ts';
import {createChatHotCutKeeper, parsePosition, SCROLL_INTERVAL_MS} from './chatHotCutKeeper.ts';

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

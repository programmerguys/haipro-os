import assert from 'node:assert/strict';
import test from 'node:test';
import {DRAIN_FRAMES, MAX_VALUE_BYTES, createHotCutParticipant, createStateSnapshot, decodeDraft, encodeDraft, instrumentAnimated, stateKeys} from './hotCut.ts';

function fakeNative() {
  const answers = [];
  const store = new Map();
  let listener = null;
  return {
    answers, store,
    emit: (token, deadline) => listener(deadline === undefined ? {token} : {token, deadline}),
    listening: () => listener !== null,
    native: {
      hotCutListen: () => true,
      hotCutQuiesced: (token, cancelled, frames, busy) => { answers.push({token, cancelled, frames, busy}); return true; },
      hotCutStatePut: (k, v) => { store.set(k, v); return true; },
      hotCutStateGet: (k) => store.get(k) ?? null,
      hotCutStateRemove: (k) => store.delete(k),
      addListener: (event, cb) => { assert.equal(event, 'onHotCutQuiesce'); listener = cb; return {remove: () => { listener = null; }}; },
    },
  };
}

function frameQueue() {
  const queue = [];
  return {requestFrame: (cb) => queue.push(cb), flush: () => { while (queue.length) queue.shift()(); }, pending: () => queue.length};
}

test('idle: the quiesce request is answered in the same JS turn as a skip', () => {
  const fake = fakeNative();
  const frames = frameQueue();
  const p = createHotCutParticipant(fake.native, frames);
  const off = p.listen();
  assert.ok(fake.listening());
  fake.emit(7);
  assert.deepEqual(fake.answers, [{token: 7, cancelled: 0, frames: 0, busy: false}]);
  assert.equal(frames.pending(), 0);
  off();
  assert.equal(fake.listening(), false);
});

test('animating: every tracked animation is cancelled, then the answer waits two frames', () => {
  const fake = fakeNative();
  const frames = frameQueue();
  const p = createHotCutParticipant(fake.native, frames);
  const cancelled = [];
  p.trackAnimation(() => cancelled.push('a'));
  p.trackAnimation(() => cancelled.push('b'));
  const done = p.trackAnimation(() => cancelled.push('finished-already'));
  done();
  p.trackAnimation(() => { throw new Error('broken stop'); });
  p.onQuiesce(3);
  assert.deepEqual(cancelled, ['a', 'b']);
  assert.equal(fake.answers.length, 0, 'not before the UI runtime drained');
  frames.flush();
  assert.deepEqual(fake.answers, [{token: 3, cancelled: 2, frames: DRAIN_FRAMES, busy: false}]);
  assert.equal(p.activeAnimations, 0);
});

test('a gesture in flight refuses the cut and cancels nothing', () => {
  const fake = fakeNative();
  const p = createHotCutParticipant(fake.native, frameQueue());
  let stopped = false;
  p.trackAnimation(() => { stopped = true; });
  const end = p.beginGesture();
  p.onQuiesce(1);
  assert.deepEqual(fake.answers, [{token: 1, cancelled: 0, frames: 0, busy: true}]);
  assert.equal(stopped, false);
  end(); end();
  assert.equal(p.activeGestures, 0);
});

test('without the native module everything is inert', () => {
  const p = createHotCutParticipant(null, frameQueue());
  assert.doesNotThrow(() => p.onQuiesce(1));
  assert.equal(typeof p.listen(), 'function');
  const s = createStateSnapshot(undefined);
  assert.equal(s.saveDraft('a', 'x'), false);
  assert.equal(s.restoreDraft('a'), null);
});

test('Animated drivers are tracked from start() to their end callback and stoppable by the barrier', () => {
  const fake = fakeNative();
  const frames = frameQueue();
  const p = createHotCutParticipant(fake.native, frames);
  const made = [];
  const driver = () => {
    const a = {stopped: false, end: null, start(cb) { this.end = cb; }, stop() { this.stopped = true; this.end?.({finished: false}); }};
    made.push(a);
    return a;
  };
  const Animated = {timing: driver, spring: driver, decay: driver, loop: driver, sequence: (list) => list};
  assert.equal(instrumentAnimated(Animated, p), true);
  assert.equal(instrumentAnimated(Animated, p), false, 'idempotent');
  const results = [];
  Animated.timing({}, {}).start((r) => results.push(r));
  Animated.loop({}).start();
  assert.equal(p.activeAnimations, 2);
  made[0].end({finished: true}); // the timing finished on its own
  assert.equal(p.activeAnimations, 1);
  assert.deepEqual(results, [{finished: true}]);
  p.onQuiesce(9);
  assert.equal(made[1].stopped, true, 'the running loop was stopped');
  frames.flush();
  assert.deepEqual(fake.answers.at(-1), {token: 9, cancelled: 1, frames: 2, busy: false});
  assert.equal(p.activeAnimations, 0);
});

test('state snapshot: fine-grained keys shared with Kotlin, big values refused', () => {
  const fake = fakeNative();
  const s = createStateSnapshot(fake.native);
  assert.equal(s.saveDraft('sess-1', '半句话'), true);
  assert.equal(s.saveScroll('chat', 1834.56), true);
  assert.equal(s.saveCurrentSession('sess-1'), true);
  assert.deepEqual([...fake.store.keys()], ['draft/sess-1', 'scroll/chat', 'session/current']);
  assert.equal(decodeDraft(fake.store.get('draft/sess-1')).text, '半句话');
  assert.equal(s.restoreDraft('sess-1'), '半句话');
  assert.equal(s.restoreScroll('chat'), 1834.6);
  assert.equal(s.restoreScroll('missing'), null);
  assert.equal(s.restoreCurrentSession(), 'sess-1');
  assert.equal(s.saveDraft('sess-1', ''), true, 'an empty draft clears the key');
  assert.equal(fake.store.has(stateKeys.draft('sess-1')), false);
  assert.equal(s.saveScroll('chat', NaN), false);
  assert.equal(s.saveDraft('big', 'x'.repeat(MAX_VALUE_BYTES + 1)), false);
  assert.equal(s.saveDraft('cjk', '字'.repeat(Math.floor(MAX_VALUE_BYTES / 3) + 1)), false, 'limit is UTF-8 bytes');
  const overhead = encodeDraft('', Date.now()).length;
  assert.equal(s.saveDraft('ok', 'x'.repeat(MAX_VALUE_BYTES - overhead)), true, 'the stored value (stamp + text) is what is capped');
  assert.equal(s.saveDraft('ok2', 'x'.repeat(MAX_VALUE_BYTES - overhead + 1)), false);
});

test('a draft that outgrows the limit removes the stored one instead of leaving a stale short version', () => {
  const fake = fakeNative();
  const s = createStateSnapshot(fake.native);
  assert.equal(s.saveDraft('sess', 'short start'), true);
  assert.equal(s.saveDraft('sess', 'x'.repeat(MAX_VALUE_BYTES + 10)), false);
  assert.equal(fake.store.has(stateKeys.draft('sess')), false, 'the stale short draft must not come back after a reload');
  assert.equal(s.restoreDraft('sess'), null);
});

test('draft stamps are a generation: a stale draft never resurrects over newer text', () => {
  const fake = fakeNative();
  let clock = 1_000;
  const s = createStateSnapshot(fake.native, {now: () => clock});
  s.saveDraft('sess', 'old');
  const oldStamp = s.draftSavedAt('sess');
  s.saveDraft('sess', 'same millisecond');
  assert.ok(s.draftSavedAt('sess') > oldStamp, 'strictly increasing even within one ms');
  // The remove of an oversized draft fails (native throws): the old value survives on disk...
  const stale = fake.store.get('draft/sess');
  fake.native.hotCutStateRemove = () => { throw new Error('io'); };
  clock = 5_000;
  assert.equal(s.saveDraft('sess', 'x'.repeat(MAX_VALUE_BYTES + 1)), false);
  assert.equal(fake.store.get('draft/sess'), stale);
  // ...but a caller that knows newer text exists (e.g. it held it since 5000) refuses it.
  assert.equal(s.restoreDraft('sess', {notBefore: 5_000}), null);
  assert.equal(s.restoreDraft('sess'), 'same millisecond');
  // Values from a writer without stamps still restore, but never pass a notBefore check.
  fake.store.set('draft/legacy', 'plain');
  assert.equal(s.restoreDraft('legacy'), 'plain');
  assert.equal(s.restoreDraft('legacy', {notBefore: 1}), null);
  assert.equal(s.draftSavedAt('legacy'), null);
});

test('drain window: a gesture or a new animation starting before the answer turns it into busy', () => {
  for (const intrude of ['gesture', 'animation']) {
    const fake = fakeNative();
    const frames = frameQueue();
    const p = createHotCutParticipant(fake.native, frames);
    p.trackAnimation(() => {});
    p.onQuiesce(4);
    let untrack = null;
    if (intrude === 'gesture') p.beginGesture();
    else untrack = p.trackAnimation(() => { throw new Error('must not be cancelled'); });
    frames.flush();
    assert.deepEqual(fake.answers, [{token: 4, cancelled: 1, frames: DRAIN_FRAMES, busy: true}], intrude);
    assert.equal(p.activeAnimations, intrude === 'animation' ? 1 : 0, 'the late animation is left running');
    untrack?.();
  }
  // An animation that starts and ends inside the drain leaves the moment safe.
  const fake = fakeNative();
  const frames = frameQueue();
  const p = createHotCutParticipant(fake.native, frames);
  p.trackAnimation(() => {});
  p.onQuiesce(5);
  p.trackAnimation(() => {})();
  frames.flush();
  assert.deepEqual(fake.answers, [{token: 5, cancelled: 1, frames: DRAIN_FRAMES, busy: false}]);
});

test('a quiesce request that arrives after native gave up cancels nothing', () => {
  const fake = fakeNative();
  const frames = frameQueue();
  let clock = 10_000;
  const p = createHotCutParticipant(fake.native, {...frames, now: () => clock});
  let stopped = 0;
  p.trackAnimation(() => { stopped += 1; });
  p.listen();
  fake.emit(1, 9_999); // deadline already passed
  assert.equal(stopped, 0, 'the user animation keeps running');
  assert.equal(p.activeAnimations, 1);
  assert.deepEqual(fake.answers, [{token: 1, cancelled: 0, frames: 0, busy: true}]);
  assert.equal(frames.pending(), 0);
  fake.emit(2, clock + 250); // in time: cancels and drains as before
  assert.equal(stopped, 1);
  frames.flush();
  assert.deepEqual(fake.answers.at(-1), {token: 2, cancelled: 1, frames: DRAIN_FRAMES, busy: false});
  fake.emit(3); // an older native without deadlines still works
  assert.deepEqual(fake.answers.at(-1), {token: 3, cancelled: 0, frames: 0, busy: false});
});

test('an Animated start() that throws is untracked at once', () => {
  const fake = fakeNative();
  const p = createHotCutParticipant(fake.native, frameQueue());
  const Animated = {timing: () => ({start() { throw new Error('bad config'); }, stop() {}})};
  instrumentAnimated(Animated, p);
  assert.throws(() => Animated.timing({}, {}).start(), /bad config/);
  assert.equal(p.activeAnimations, 0, 'no phantom animation blocks every later cut');
  p.onQuiesce(1);
  assert.deepEqual(fake.answers, [{token: 1, cancelled: 0, frames: 0, busy: false}]);
});

test('presses freeze their region, editing and a command only defer the runtime', () => {
  const log = [], calls = [];
  const guard = createHotCutParticipant({hotCutInputBusy: busy => log.push(busy), hotCutQuiesced: (...args) => calls.push(args)});
  const off = guard.subscribeSafety(() => log.push(guard.canSwap('region') ? 'free' : 'held'));
  const edit = guard.beginGesture('editor'), command = guard.beginGesture('command');
  assert.equal(guard.canSwap('region'), true);
  assert.equal(guard.canSwap('editor'), false);
  const a = guard.beginGesture(), b = guard.beginGesture();
  a(); a();
  assert.equal(guard.canSwap('region'), false);
  b();
  assert.equal(guard.canSwap('region'), true);
  edit();
  guard.onQuiesce(10);
  assert.deepEqual(calls[0], [10, 0, 0, true]);
  off(); command();
  assert.equal(guard.canSwap('runtime'), true);
  assert.equal(log.at(-1), false);
  guard.onQuiesce(11);
  assert.deepEqual(calls[1], [11, 0, 0, false]);
});

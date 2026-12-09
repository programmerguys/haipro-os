import assert from 'node:assert/strict';
import test from 'node:test';
import {DRAIN_FRAMES, MAX_VALUE_BYTES, createHotCutParticipant, createStateSnapshot, instrumentAnimated, stateKeys} from './hotCut.ts';

function fakeNative() {
  const answers = [];
  const store = new Map();
  let listener = null;
  return {
    answers, store,
    emit: (token) => listener({token}),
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
  assert.equal(s.restoreDraft('sess-1'), '半句话');
  assert.equal(s.restoreScroll('chat'), 1834.6);
  assert.equal(s.restoreScroll('missing'), null);
  assert.equal(s.restoreCurrentSession(), 'sess-1');
  assert.equal(s.saveDraft('sess-1', ''), true, 'an empty draft clears the key');
  assert.equal(fake.store.has(stateKeys.draft('sess-1')), false);
  assert.equal(s.saveScroll('chat', NaN), false);
  assert.equal(s.saveDraft('big', 'x'.repeat(MAX_VALUE_BYTES + 1)), false);
  assert.equal(s.saveDraft('cjk', '字'.repeat(Math.floor(MAX_VALUE_BYTES / 3) + 1)), false, 'limit is UTF-8 bytes');
  assert.equal(s.saveDraft('ok', 'x'.repeat(MAX_VALUE_BYTES)), true);
});

import assert from 'node:assert/strict';
import test from 'node:test';
import {createHotCutParticipant} from './hotCut.ts';
import {createFirstFrameReporter} from './hotBundleCommit.ts';
import {createVoiceHotCut, settlesAfterCommit} from './voiceHotCut.ts';

/** One shared call log across both native modules, so ordering between them is visible. */
function natives({accept = true} = {}) {
  const log = [];
  let listener = null;
  const agent = {
    hotCutListen: () => true,
    hotCutQuiesced: (token, cancelled, frames, busy) => { log.push(`agent.answer ${token} busy=${busy}`); return accept; },
    hotBundleCommitReady: () => { log.push('agent.commit'); return JSON.stringify({result: 'Committed', buildId: 'b2'}); },
    addListener: (_event, cb) => { listener = cb; return {remove: () => { listener = null; }}; },
  };
  const voice = {
    hotCutArm: () => { log.push('voice.arm'); return true; },
    hotCutDisarm: () => { log.push('voice.disarm'); return true; },
    hotCutSettle: () => { log.push('voice.settle'); return true; },
    audioIoShimStatus: () => JSON.stringify({phase: 'HOT_CUT_HOLD', armed: true, held: ['chat-focus'], holds: 1, adopted: 0, released: 0}),
  };
  return {log, agent, voice, emit: (token, deadline) => listener(deadline === undefined ? {token} : {token, deadline})};
}

function wire(n, frames) {
  const voiceHotCut = createVoiceHotCut(n.voice);
  const participant = createHotCutParticipant(n.agent, {
    requestFrame: frames?.requestFrame,
    prepare: () => { voiceHotCut.arm(); },
    abort: () => { voiceHotCut.disarm(); },
  });
  participant.listen();
  return {participant, voiceHotCut};
}

test('idle cut: the voice hold is armed before native gets the answer (so before the reload)', () => {
  const n = natives();
  wire(n);
  n.emit(4);
  assert.deepEqual(n.log, ['voice.arm', 'agent.answer 4 busy=false']);
});

test('animating cut: armed only after the drain cleared, right before the answer', () => {
  const n = natives();
  const queue = [];
  const {participant} = wire(n, {requestFrame: (cb) => queue.push(cb)});
  participant.trackAnimation(() => n.log.push('animation.stop'));
  n.emit(5);
  assert.deepEqual(n.log, ['animation.stop'], 'nothing armed while the drain could still turn busy');
  while (queue.length) queue.shift()();
  assert.deepEqual(n.log, ['animation.stop', 'voice.arm', 'agent.answer 5 busy=false']);
});

test('a request past its deadline never arms the hold (native already refused on timeout)', () => {
  const n = natives();
  wire(n);
  n.emit(9, Date.now() - 1);
  assert.deepEqual(n.log, ['agent.answer 9 busy=true']);
});

test('a drain that turns busy (new gesture / animation) never arms the hold', () => {
  for (const intrude of ['gesture', 'animation']) {
    const n = natives();
    const queue = [];
    const {participant} = wire(n, {requestFrame: (cb) => queue.push(cb)});
    participant.trackAnimation(() => n.log.push('animation.stop'));
    n.emit(8);
    if (intrude === 'gesture') participant.beginGesture();
    else participant.trackAnimation(() => {});
    while (queue.length) queue.shift()();
    assert.deepEqual(n.log, ['animation.stop', 'agent.answer 8 busy=true'], intrude);
  }
});

test('a gesture in flight answers busy and never arms: nothing will reload', () => {
  const n = natives();
  const {participant} = wire(n);
  participant.beginGesture();
  n.emit(6);
  assert.deepEqual(n.log, ['agent.answer 6 busy=true']);
});

test('native turning the answer down (too late) disarms the hold again', () => {
  const n = natives({accept: false});
  wire(n);
  n.emit(7);
  assert.deepEqual(n.log, ['voice.arm', 'agent.answer 7 busy=false', 'voice.disarm']);
});

test('the new runtime settles the hold right after its first frame committed the build', () => {
  const n = natives();
  const voiceHotCut = createVoiceHotCut(n.voice);
  const report = createFirstFrameReporter(n.agent, (response) => { if (settlesAfterCommit(response)) voiceHotCut.settle(); });
  assert.equal(report(), true);
  assert.equal(report(), false);
  assert.deepEqual(n.log, ['agent.commit', 'voice.settle']);
});

test('only answers that rule out a rollback reload settle the hold', () => {
  for (const result of ['Committed', 'AlreadyCommitted', 'builtin', 'off']) {
    assert.equal(settlesAfterCommit(JSON.stringify({result})), true, result);
  }
  // A withheld (drill), undelivered or ignored commit leaves the 3 s watchdog running: stay armed.
  for (const result of ['scheduled', 'not-trial', 'deferred', 'withheld', 'undelivered', 'Ignored']) {
    assert.equal(settlesAfterCommit(JSON.stringify({result})), false, result);
  }
  assert.equal(settlesAfterCommit(JSON.stringify({result: 'builtin', nativeSettlement: true})), false);
  for (const response of [undefined, null, '', 'not json', '{}']) assert.equal(settlesAfterCommit(response), false);
});

test('a throwing hold or a throwing reporter callback never breaks the barrier or the render', () => {
  const log = [];
  const participant = createHotCutParticipant(
    {hotCutQuiesced: (token) => { log.push(`answer ${token}`); return true; }},
    {prepare: () => { throw new Error('voice gone'); }},
  );
  participant.onQuiesce(8);
  assert.deepEqual(log, ['answer 8']);
  const report = createFirstFrameReporter({hotBundleCommitReady: () => '{"result":"Committed"}'}, () => { throw new Error('boom'); });
  assert.equal(report(), true);
});

test('an APK without the voice hold (older native under a newer bundle) is a silent no-op', () => {
  for (const native of [null, undefined, {}, {hotCutArm: 'nope'}]) {
    const v = createVoiceHotCut(native);
    assert.equal(v.arm(), false);
    assert.equal(v.disarm(), false);
    assert.equal(v.settle(), false);
    assert.equal(v.status(), null);
  }
  const throwing = createVoiceHotCut({hotCutArm: () => { throw new Error('x'); }, audioIoShimStatus: () => '{'});
  assert.equal(throwing.arm(), false);
  assert.equal(throwing.status(), null);
});

test('the shim status is readable for diagnostics', () => {
  const v = createVoiceHotCut(natives().voice);
  assert.deepEqual(v.status(), {phase: 'HOT_CUT_HOLD', armed: true, held: ['chat-focus'], holds: 1, adopted: 0, released: 0});
});

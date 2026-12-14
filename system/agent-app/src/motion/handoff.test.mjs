import test from 'node:test';
import assert from 'node:assert/strict';
import {forgetHandoff, scrollLease, readHandoff, saveHandoff} from './handoff.ts';
import {createHotCutParticipant, createStateSnapshot} from '../native/hotCut.ts';

function fixture() {
  const map = new Map();
  const store = createStateSnapshot({
    hotCutStatePut(k, v) { map.set(k, v); return true; },
    hotCutStateGet: k => map.get(k),
  });
  return {store, map};
}

const key = 'a'.repeat(32);
const state = {expanded: new Set([key, 'private message']), scroll: 377.5};

test('window scoped bounded handoff never persists visible content or restores another window', () => {
  const {store, map} = fixture();
  saveHandoff(store, 'alpha', state, 20);
  assert(![...map.values()].join('').includes('private message'));
  saveHandoff(store, 'beta', {expanded: new Set(), scroll: -2}, 21);
  assert.deepEqual(readHandoff(store, 'alpha', 22), {expanded: new Set([key]), scroll: 377.5});
  for (const name of ['gamma', 'beta', undefined]) assert.equal(readHandoff(store, name, 22).scroll, 0);
  assert.equal(readHandoff(store, 'alpha', 19).scroll, 0);
  assert.equal(readHandoff(store, 'alpha', 6020).scroll, 0);
  forgetHandoff(store, 'alpha', 24);
  assert.equal(readHandoff(store, 'alpha', 25).scroll, 0);
  assert.equal(map.size, 1);
});

test('handoff goes through the installed barrier and is discarded on a rejected native token', () => {
  const {store} = fixture();
  const seen = [];
  const gate = createHotCutParticipant({hotCutQuiesced(token, _n, _f, busy) {
    seen.push([busy, readHandoff(store, 'alpha', 20).scroll]);
    return token === 3;
  }});
  const detach = gate.onHandoff(() => saveHandoff(store, 'alpha', state, 20), () => forgetHandoff(store, 'alpha', 20));
  const lease = scrollLease(() => gate.beginGesture());
  lease.moving(); lease.moving(); gate.onQuiesce(1);
  lease.moving(); gate.onQuiesce(2);
  lease.settle(); gate.onQuiesce(0);
  assert.equal(readHandoff(store, 'alpha', 21).scroll, 0);
  lease.moving(); lease.settle(); lease.settle(); gate.onQuiesce(3);
  assert.deepEqual(seen, [[true,0],[true,0],[false,377.5],[false,377.5]]);
  assert.equal(readHandoff(store, 'alpha', 21).scroll, 377.5);
  detach();
  forgetHandoff(store, 'alpha', 21);
  gate.onQuiesce(3);
  assert.equal(readHandoff(store, 'alpha', 21).scroll, 0);
});

test('a dropped end-drag releases the barrier and undo survives only its own session', t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const gate = createHotCutParticipant(null);
  const lease = scrollLease(() => gate.beginGesture());
  lease.moving();
  t.mock.timers.tick(150);
  lease.moving();
  t.mock.timers.tick(100);
  assert.equal(gate.activeGestures, 1);
  t.mock.timers.tick(81);
  assert.equal(gate.activeGestures, 0);
  const {store} = fixture();
  saveHandoff(store, 'alpha', {...state, undoId: 'note:42'}, 20);
  assert.equal(readHandoff(store, 'alpha', 21).undoId, 'note:42');
  assert.equal(readHandoff(store, 'beta', 21).undoId, undefined);
  saveHandoff(store, 'alpha', {...state, undoId: 'private text'}, 22);
  assert.equal(readHandoff(store, 'alpha', 23).undoId, undefined);
});

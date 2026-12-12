import assert from 'node:assert/strict';
import test from 'node:test';
import {anchorAt, restoredTask, taskContinuity, taskPlaceId} from './taskContinuity.ts';
import {createHotCutParticipant, createStateSnapshot} from '../native/hotCut.ts';

const row = {origin: 'phone', id: 'run1', startedAtMs: 20};
const identity = taskPlaceId('chat1', row);

function rig() {
  const values = new Map(), drafts = new Map();
  const cells = {
    read: (key, spec) => ({value: spec.decode(values.get(key))}),
    write: (key, spec, value) => { values.set(key, spec.encode(value)); return true; },
  };
  const mirror = createStateSnapshot({
    hotCutStatePut: (key, val) => { drafts.set(key, val); return true; },
    hotCutStateGet: key => drafts.get(key),
    hotCutStateRemove: key => drafts.delete(key),
  });
  const guard = createHotCutParticipant(null);
  return {host: 'chat', identity, cells, mirror, guard, enabled: true};
}

test('restore only within an authorized list and the same conversation and run', () => {
  const saved = {open: true, identity};
  assert.equal(restoredTask(saved, 'chat1', [row]), row);
  for (const rows of [[], [row, row], [{...row, origin: 'remote'}], [{...row, startedAtMs: 21}]]) {
    assert.equal(restoredTask(saved, 'chat1', rows), null);
  }
  assert.equal(restoredTask(saved, 'chat2', [row]), null);
  assert.equal(restoredTask({...saved, open: false}, 'chat1', [row]), null);
});

test('save a separate steer mirror, anchor and pending state without reissuing an action', () => {
  const env = rig();
  const first = taskContinuity(env), leave = first.mount();
  first.updateDraft('草稿 🎯');
  first.patch({focused: true, selStart: 2, selEnd: 5, expanded: ['row2'], ...anchorAt(new Map([['a', 4], ['b', 19], ['c', 41]]), 20.25)});
  assert.equal(first.command('steer'), true);
  assert.equal(first.command('steer'), false);
  assert.equal(env.guard.canSwap('runtime'), false);
  leave();
  first.finish();
  assert.equal(env.guard.canSwap('runtime'), true);
  const restored = taskContinuity(env);
  assert.equal(restored.draft, '草稿 🎯');
  assert.equal(restored.saved.anchor, 'b');
  assert.equal(restored.saved.offset, 1.25);
  assert.equal(restored.saved.pending, 'steer');
  assert.equal(restored.saved.selEnd, 5);
  assert.deepEqual(restored.saved.expanded, ['row2']);
  assert.equal(taskContinuity({...env, identity: 'unrelated'}).draft, '');
  env.mirror.saveDraft('task-steer/chat', 'unrelated');
  assert.equal(taskContinuity(env).draft, '');
});

test('cancel, blur and unmount release holds while an unmirrored long draft still fences full reloads', () => {
  const env = rig();
  const first = taskContinuity(env), leave = first.mount();
  first.hold('editor', true); first.hold('gesture', true);
  assert.equal(env.guard.canSwap('region'), false);
  first.blur();
  assert.ok(env.guard.canSwap('runtime'));
  first.updateDraft('x'.repeat(17000));
  assert.equal(env.guard.canSwap('runtime'), false);
  first.updateDraft('ok');
  assert.ok(env.guard.canSwap('runtime'));
  first.hold('gesture', true);
  leave();
  assert.ok(env.guard.canSwap('runtime'));
});

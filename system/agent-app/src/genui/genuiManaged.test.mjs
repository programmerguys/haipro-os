import assert from 'node:assert/strict';
import test from 'node:test';
import {createManagedGenUiBridge} from './genuiManaged.ts';
import {decodeFrame} from './genuiAstCodec.ts';
import {applyFrame} from './genuiAstPatch.ts';

const id = 'livecap/task/7';
const stamp = {surfaceId: id, bindingId: 'task-9', mountEpoch: 4, renderRev: 6, leaseId: 'token-1'};
const action = {...stamp, nodeId: 'button', event: 'press', action: 'task.open', params: '{"id":"7"}'};
const tree = (disabled = false, label = '打开') => ({
  root: 'button',
  nodes: {button: {type: 'Button', props: {label, disabled, on: {press: {action: 'task.open', params: {id: '7'}}}}, children: []}},
});

function host() {
  const frames = [];
  let leases = 0;
  let live;
  let seen;
  const forget = () => { seen = {tree: {root: null, nodes: {}}, revision: 0}; };
  const native = {
    genuiAstAcquire(surface, binding, epoch) {
      assert.equal(surface, id); assert.equal(binding, 'task-9'); assert.equal(epoch, 4);
      if (live) return JSON.stringify({ok: false, code: 'LEASE_BUSY'});
      live = 'token-' + (++leases);
      forget();
      return JSON.stringify({ok: true, leaseId: live});
    },
    genuiAstManagedCommitBytes(surface, token, renderRev, bytes) {
      assert.equal(surface, id); assert.equal(token, live);
      const decoded = decodeFrame(bytes);
      assert.equal(decoded.hasSha, false);
      frames.push({renderRev, frame: decoded.frame});
      try {
        seen = applyFrame(seen.tree, seen.revision, decoded.frame);
        return JSON.stringify({ok: true, revision: seen.revision});
      } catch (e) { return JSON.stringify({ok: false, code: e.code}); }
    },
    genuiAstManagedReset(surface, token) {
      assert.equal(surface, id); assert.equal(token, live); forget();
      return '{"ok":true}';
    },
    genuiAstRelease(surface, token) {
      assert.equal(surface, id); assert.equal(token, live);
      live = undefined; forget();
      return '{"ok":true}';
    },
  };
  return {native, frames, forget, bridge: () => createManagedGenUiBridge(native, id, 'task-9', 4)};
}

test('managed surfaces reject a second writer and never downgrade to an old host', () => {
  const {bridge} = host();
  const first = bridge(), second = bridge(), snapshots = [];
  const stop = first.subscribe(() => snapshots.push(first.getLease()));
  assert.ok(first.acquire().ok);
  assert.equal(second.acquire().code, 'LEASE_BUSY');
  assert.ok(first.release().ok);
  assert.deepEqual(snapshots, ['token-1', undefined]);
  stop();
  assert.equal(second.acquire().leaseId, 'token-2');
  const fallback = createManagedGenUiBridge({genuiAstCommitBytes: () => assert.fail('unleased write')}, id, 'task-9', 4);
  assert.equal(fallback.acquire().code, 'UNSUPPORTED_HOST');
  assert.equal(fallback.render(tree(), 5).code, 'STALE_TARGET');
});

test('new business revision retires the old button even if pixels are unchanged', () => {
  const {bridge, frames} = host();
  const writer = bridge();
  writer.acquire();
  assert.ok(writer.render(tree(), 6).ok);
  assert.ok(writer.matches(stamp)); assert.ok(writer.accepts(action));
  for (const invalid of [{leaseId: 'token-2'}, {surfaceId: 'livecap/b'}, {mountEpoch: 3}, {bindingId: 'other'},
    {renderRev: 7}, {nodeId: 'other'}, {event: 'longPress'}, {action: 'task.hide'}, {params: '{"id":"10"}'}, {params: 'invalid'}]) {
    assert.equal(writer.accepts({...action, ...invalid}), false);
  }
  assert.equal(writer.render(tree(true), 6).code, 'STALE_TARGET');
  assert.equal(writer.render(tree(true), 5).code, 'STALE_TARGET');
  assert.ok(writer.render(tree(), 7).ok);
  assert.deepEqual(frames[1].frame.ops, []);
  assert.equal(writer.accepts(action), false);
  assert.ok(writer.accepts({...action, renderRev: 7}));
  assert.ok(writer.render(tree(true), 8).ok);
  assert.equal(frames[2].frame.ops[0].op, 'PATCH_PROPS');
  assert.equal(writer.accepts({...action, renderRev: 8}), false);
  writer.release();
  assert.equal(writer.matches({...stamp, renderRev: 8}), false);
});

test('lost base retries exactly one full snapshot, invalid inputs and reset do not reuse prior actions', () => {
  const {bridge, frames, forget} = host();
  const writer = bridge();
  writer.acquire();
  assert.ok(writer.render(tree(), 6).ok);
  forget();
  assert.ok(writer.render(tree(false, '回到任务'), 7).ok);
  assert.deepEqual(frames.map(e => [e.renderRev, e.frame.ops[0].op]), [[6, 'SET_ROOT'], [7, 'PATCH_PROPS'], [7, 'SET_ROOT']]);
  assert.equal(writer.render({root: null, nodes: {}}, 8).code, 'NO_ROOT');
  assert.equal(writer.revision, 7);
  assert.ok(writer.reset().ok);
  assert.equal(writer.matches({...stamp, renderRev: 7}), false);
  assert.equal(writer.render(tree(), 7).code, 'STALE_TARGET');
  assert.ok(writer.render(tree(), 8).ok);
  assert.equal(frames.at(-1).frame.ops[0].op, 'SET_ROOT');
});

test('a bad native refusal cannot be acknowledged as a stored revision', () => {
  const {bridge, native} = host();
  const writer = bridge();
  writer.acquire();
  let calls = 0;
  native.genuiAstManagedCommitBytes = () => { calls++; return '{"ok":false,"code":"STALE_BASE"}'; };
  assert.equal(writer.render(tree(), 6).code, 'STALE_BASE');
  assert.equal(calls, 1);
  assert.equal(writer.matches(stamp), false);
  native.genuiAstManagedCommitBytes = () => { throw new Error('gone'); };
  assert.equal(writer.render(tree(), 6).code, 'NATIVE_ERROR');
  assert.equal(writer.accepts(action), false);
});

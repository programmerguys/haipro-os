import test from 'node:test';
import assert from 'node:assert/strict';
import {regionTree, selectorFor} from './taskRegionModel.ts';
import {compileFrame} from '../genui/genuiAstCompiler.ts';
import {decodeFrame} from '../genui/genuiAstCodec.ts';
import {applyFrame} from '../genui/genuiAstPatch.ts';

const model = {capId: 'task.detail', revId: 'a', show: 'elapsed',
  object: {objectRef: 't-abc', runRef: 'run-abc', brokerTaskId: '12', source: 'phone',
    state: 'running', startedAt: 1000, updatedAt: 4700, progress: {done: 2, total: 4}}};

test('resolve only real source identities, not an imported row or a phone thread passed as task ID', () => {
  assert.equal(selectorFor({origin: 'imported', threadId: 'unrelated'}), null);
  assert.deepEqual(selectorFor({origin: 'phone', threadId: 't'}), {source: 'phone', threadId: 't'});
  assert.deepEqual(selectorFor({origin: 'remote', taskId: 'dg_r'}), {source: 'delegate', brokerTaskId: 'dg_r'});
});

test('the real detail tree emits a property delta; removing and reinstating a button converges exactly', () => {
  let state = {tree: {root: null, nodes: {}}, revision: 0};
  for (const show of ['elapsed','progress','compact','elapsed']) {
    const target = regionTree({...model, show}, 10000, true);
    const bytes = compileFrame(state.tree, state.revision, target).bytes;
    const frame = decodeFrame(bytes).frame;
    if (state.revision === 1) assert.deepEqual(frame.ops.map(op => op.op), ['PATCH_PROPS']);
    if (state.revision === 2) assert.ok(frame.ops.some(op => op.op === 'REMOVE_NODE'));
    if (state.revision === 3) assert.ok(frame.ops.some(op => op.op === 'UPSERT_NODE'));
    state = applyFrame(state.tree, state.revision, frame);
    assert.equal(state.tree.nodes.value.props.text, target.nodes.value.props.text);
    assert.deepEqual(state.tree.nodes.task.children, target.nodes.task.children);
    assert.equal(!!state.tree.nodes.source, show !== 'compact');
  }
});

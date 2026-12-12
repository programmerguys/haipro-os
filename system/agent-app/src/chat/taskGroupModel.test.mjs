import assert from 'node:assert/strict';
import test from 'node:test';
import {groupInScope, groupEvidence, readSourcePage, readGroups, reviseGroup, visibleThreads, evidenceValue} from './taskGroupModel.ts';

const a = {threadId: 'a', turnId: 'one', title: 'same'};
const b = {threadId: 'b', turnId: 'two', title: 'same'};
const row = {origin: 'phone', id: 'ui-a', title: 'same', threadId: 'a'};
const other = {origin: 'remote', id: 'ui-b', title: 'same', threadId: 'b'};
const group = {groupId: 'g1', generation: 3, members: [a, b], show: 'differences', evidence: [
  {key: 'cost', left: 0, right: null, equal: false}, {key: 'count', left: 2, right: 2, equal: true},
]};
const detail = {group, rootRev: 'r4'};

test('both members must be in the active owner scope before detail is fetched', async () => {
  const threads = visibleThreads([row, other]);
  assert.equal(groupInScope(group, threads), false);
  const allowed = visibleThreads([row, other], 'b');
  assert.equal(groupInScope(group, allowed), true);
  assert.equal(groupInScope({...group, members: []}, allowed), false);
  const calls = [];
  const client = async (_, args) => {
    calls.push(args);
    return args.groupId ? detail : {groups: [group]};
  };
  await assert.rejects(readGroups(client, threads, 'g1'), /STALE_TARGET/);
  assert.deepEqual(calls, [{}]);
  assert.equal((await readGroups(client, allowed, 'g1')).detail, detail);
  await assert.rejects(readGroups(async (_, args) => args.groupId ? {group: {...group, generation: 1}} : {groups: [group]}, allowed, 'g1'), /STALE_TARGET/);
});

test('comparison does not turn unknown information into equal results', () => {
  assert.deepEqual(groupEvidence(group).map(row => row.key), ['cost']);
  assert.equal(groupEvidence({...group, show: 'all'}).length, 2);
  assert.deepEqual(groupEvidence({show: 'all', decision: 'partial'}), []);
  assert.equal(evidenceValue(null), '—');
  assert.equal(evidenceValue(0), '0');
  assert.equal(evidenceValue(false), 'false');
});

test('editing and undo stay on a single group and preserve version preconditions', async () => {
  let n = 0;
  const next = () => 'r' + (++n);
  const calls = [];
  const client = async (op, args) => {
    calls.push([op, args]);
    if (op === 'plan') return {...args, planId: 'p1', planDigest: 'hash'};
    return {activation: 'committed', requestId: args.requestId, rootRev: 'r5'};
  };
  await reviseGroup(client, next, detail, 'all');
  assert.deepEqual(calls[0][1].edit, {stepId: 'view', field: 'show', value: 'all'});
  assert.deepEqual(calls[1], ['apply', {scope: 'instance', bindingId: 'g1', expectedRootRev: 'r4', expectedGeneration: 3, planId: 'p1', planDigest: 'hash', requestId: 'r2'}]);
  await reviseGroup(client, next, detail, 'undo');
  assert.deepEqual(calls[2], ['undo', {scope: 'instance', bindingId: 'g1', expectedRootRev: 'r4', expectedGeneration: 3, requestId: 'r3'}]);
  for (const change of ['retry', 'stop']) await reviseGroup(client, next, detail, change);
  assert.deepEqual(calls.map(([op]) => op), ['plan', 'apply', 'undo', 'group/retry', 'group/stop']);
  assert.deepEqual(calls[4][1], {expectedGeneration: 3, expectedRootRev: 'r4', groupId: 'g1', requestId: 'r5'});
});

test('a superseded candidate cannot be applied', async () => {
  const ops = [];
  await assert.rejects(reviseGroup(async (op, args) => {
    ops.push(op);
    return {...args, planId: 'p', planDigest: 'h', expectedGeneration: 2};
  }, () => 'r', detail, 'differences'), /PLAN_STALE/);
  assert.deepEqual(ops, ['plan']);
});

test('source drill-down uses the pinned run, digest and the exact returned page cursor', async () => {
  const digest = 'a'.repeat(64);
  const target = {groupId: 'g1', member: 1, runRef: 'run-two', digest};
  const calls = [];
  const read = async (op, args) => {
    calls.push([op, args]);
    return {source: {offset: args.offset, nextOffset: args.offset === 0 ? 4 : null, sha256: digest,
      runRef: 'run-two', text: args.offset === 0 ? '先😀段' : '第二段'}};
  };
  const first = await readSourcePage(read, target, 0);
  const second = await readSourcePage(read, target, first.nextOffset);
  assert.equal(second.nextOffset, null);
  assert.equal(second.text, '第二段');
  assert.deepEqual(calls, [['group/get', {groupId: 'g1', member: 1, offset: 0}], ['group/get', {groupId: 'g1', member: 1, offset: 4}]]);
  for (const override of [{runRef: 'newer-in-same-thread'}, {sha256: 'b'.repeat(64)}, {offset: 8}, {nextOffset: 0}]) {
    await assert.rejects(readSourcePage(async () => ({source: {...first, ...override}}), target, 0), /SOURCE_CHANGED/);
  }
  await assert.rejects(readSourcePage(read, {...target, member: 2}, 0), /STALE_TARGET/);
  await assert.rejects(readSourcePage(read, {...target, runRef: ''}, 0), /STALE_TARGET/);
  await assert.rejects(readSourcePage(read, target, -1), /STALE_TARGET/);
  await assert.rejects(readSourcePage(read, {...target, digest: undefined}, 0), /STALE_TARGET/);
  assert.equal(calls.length, 2, 'bad inputs make no broker request');
});

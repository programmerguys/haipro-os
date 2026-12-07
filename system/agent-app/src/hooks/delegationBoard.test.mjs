import test from 'node:test';
import assert from 'node:assert/strict';
import {DelegationBoard} from './delegationBoard.ts';

const T1 = 'dg_0123456789abcdef01234567', T2 = 'dg_89abcdef0123456789abcdef';
const row = (taskId, status, extra = {}) => ({taskId, status, title: 'Run', nodeId: 'mac-mini', nodeLabel: 'Mac mini', provider: 'claude',
  model: 'claude-opus-5-5', backend: 't3', startedAtMs: 1000, ...extra});

/** Manual timers: `run()` fires the next scheduled callback. */
function clock() {
  const queue = [];
  return {
    queue,
    schedule: (run, ms) => { const handle = {run, ms}; queue.push(handle); return handle; },
    cancel: handle => { const i = queue.indexOf(handle); if (i >= 0) queue.splice(i, 1); },
    async run() { const next = queue.shift(); assert.ok(next, 'a read is scheduled'); await next.run(); },
  };
}

test('reads only while an open card watches, asks the machines every few reads, stops when the run ends', async () => {
  const timers = clock();
  const calls = [];
  let answer = {tasks: [row(T1, 'running', {summary: 'step 2'})], running: 1};
  const board = new DelegationBoard(async (operation, args) => { calls.push([operation, args]); return answer; },
    {intervalMs: 6000, refreshEvery: 3, schedule: timers.schedule, cancel: timers.cancel});
  let changes = 0;
  board.subscribe(() => changes++);
  assert.equal(timers.queue.length, 0, 'no card, no reads');
  const release = board.watch(T1);
  assert.equal(timers.queue[0].ms, 0, 'the first read is immediate');
  await timers.run();
  assert.equal(board.snapshot(T1).summary, 'step 2');
  assert.equal(changes, 1);
  assert.equal(timers.queue[0].ms, 6000);
  await timers.run();
  assert.equal(changes, 1, 'an unchanged record does not re-render');
  await timers.run();
  assert.deepEqual(calls.map(([, args]) => args.refresh), [false, false, true], 'every third read refreshes from the machines');
  answer = {tasks: [row(T1, 'completed', {summary: 'All green', elapsedMs: 120_000})]};
  await timers.run();
  assert.equal(board.snapshot(T1).status, 'completed');
  assert.equal(timers.queue.length, 0, 'nothing open: reading stops by itself');
  release();
  release();
});

test('releasing the last card stops reading; inactive and failing reads keep the last state', async () => {
  const timers = clock();
  let active = false, fail = false, calls = 0;
  const board = new DelegationBoard(async () => { calls++; if (fail) throw new Error('BUSY'); return {tasks: [row(T1, 'queued')]}; },
    {active: () => active, schedule: timers.schedule, cancel: timers.cancel});
  const a = board.watch(T1), b = board.watch(T1);
  await timers.run();
  assert.equal(calls, 0, 'the app is in the background: no read');
  active = true;
  await timers.run();
  assert.equal(board.snapshot(T1).status, 'queued');
  fail = true;
  await timers.run();
  assert.equal(board.snapshot(T1).status, 'queued', 'a failed read keeps the card as it was');
  a();
  assert.equal(timers.queue.length, 1, 'another card still watches');
  b();
  assert.equal(timers.queue.length, 0);
});

test('Stop sends cancel for exactly that task and shows the closed record', async () => {
  const calls = [];
  const board = new DelegationBoard(async (operation, args) => {
    calls.push([operation, args]);
    return {task: row(T2, 'cancelled', {finishedAtMs: 9000}), card: row(T2, 'cancelled', {finishedAtMs: 9000, summary: 'cancelled on request'}),
      alreadyFinished: false};
  });
  board.apply(row(T2, 'running'));
  const closed = await board.stop(T2);
  assert.deepEqual(calls, [['cancel', {taskId: T2}]]);
  assert.equal(closed.status, 'cancelled');
  assert.equal(closed.summary, 'cancelled on request');
  const failing = new DelegationBoard(async () => { throw new Error('REMOTE_NODE_UNREACHABLE'); });
  await assert.rejects(failing.stop(T2), /REMOTE_NODE_UNREACHABLE/);
  await assert.rejects(new DelegationBoard(null).stop(T2), /DELEGATES_UNAVAILABLE/);
});

test('records from any source merge: an older row without provider keeps the card’s family', () => {
  const board = new DelegationBoard(null);
  assert.ok(board.apply(row(T1, 'running')));
  assert.ok(board.apply({taskId: T1, status: 'completed', runner: 'claude', summary: 'done'}));
  const merged = board.snapshot(T1);
  assert.deepEqual([merged.provider, merged.model, merged.backend, merged.status], ['claude', 'claude-opus-5-5', 't3', 'completed']);
  assert.equal(board.apply({taskId: 'nope'}), false);
});

test('a watched run outside the list window is read alone; an unknown one is marked missing and no longer read', async () => {
  const timers = clock();
  const calls = [];
  const board = new DelegationBoard(async (operation, args) => {
    calls.push([operation, args.taskId ?? '']);
    if (operation === 'list') return {tasks: [row(T1, 'running')]};
    if (args.taskId === T2) return {task: row(T2, 'completed', {elapsedMs: 5000}), card: row(T2, 'completed', {elapsedMs: 5000})};
    throw new Error('DELEGATE_NOT_FOUND');
  }, {schedule: timers.schedule, cancel: timers.cancel});
  const T3 = 'dg_00000000000000000000dead';
  let changes = 0;
  board.subscribe(() => changes++);
  board.watch(T1); board.watch(T2); board.watch(T3);
  await timers.run();
  assert.deepEqual(calls, [['list', ''], ['status', T2], ['status', T3]]);
  assert.equal(board.snapshot(T2).status, 'completed');
  assert.ok(board.isMissing(T3) && !board.isMissing(T1));
  assert.ok(changes >= 3);
  calls.length = 0;
  await timers.run();
  assert.deepEqual(calls, [['list', '']], 'finished and missing runs are not asked again');
});

test('failed reads back off, and a good read resets the pace', async () => {
  const timers = clock();
  let fail = true;
  const board = new DelegationBoard(async () => { if (fail) throw new Error('UNSUPPORTED_ACTION'); return {tasks: [row(T1, 'running')]}; },
    {intervalMs: 1000, schedule: timers.schedule, cancel: timers.cancel});
  board.watch(T1);
  await timers.run();
  assert.equal(timers.queue[0].ms, 2000);
  await timers.run();
  assert.equal(timers.queue[0].ms, 4000);
  for (let i = 0; i < 4; i++) await timers.run();
  assert.equal(timers.queue[0].ms, 16000, 'capped');
  fail = false;
  await timers.run();
  assert.equal(timers.queue[0].ms, 1000);
});

test('open native runs: their newest steps every other read, with a cursor; older services keep working', async () => {
  const timers = clock();
  const calls = [];
  let events = {taskId: T1, nextSeq: 4, card: row(T1, 'running', {backend: 'native', turn: 2, lastProgress: 'Bash pytest -q'})};
  const board = new DelegationBoard(async (operation, args) => {
    calls.push([operation, args]);
    if (operation === 'events') { if (events instanceof Error) throw events; return events; }
    return {tasks: [row(T1, 'running', {backend: 'native', turn: 2}), row(T2, 'running')]};
  }, {schedule: timers.schedule, cancel: timers.cancel});
  board.watch(T1);
  board.watch(T2);
  await timers.run();
  assert.deepEqual(calls.map(([op, args]) => [op, args.taskId, args.afterSeq]), [['list', undefined, undefined], ['events', T1, 0]],
    'the list, then the steps of the native run alone, from the start');
  assert.equal(board.snapshot(T1).progress, 'Bash pytest -q');
  assert.equal(board.snapshot(T1).turn, 2);
  await timers.run();
  assert.deepEqual(calls.slice(2).map(([op]) => op), ['list'], 'the read in between is the list alone');
  events = {taskId: T1, nextSeq: 4, cursorReset: true, card: row(T1, 'running', {backend: 'native', turn: 2})};
  await timers.run();
  assert.deepEqual(calls.at(-1), ['events', {taskId: T1, afterSeq: 4, limit: 50}], 'the cursor moves on');
  assert.equal(board.snapshot(T1).progress, 'Bash pytest -q', 'no new step keeps the last one');
  events = new Error('UNSUPPORTED_DELEGATE_OPERATION');
  await timers.run();
  await timers.run();
  assert.deepEqual(calls.at(-1), ['events', {taskId: T1, afterSeq: 0, limit: 50}], 'a reset cursor reads from the start');
  assert.equal(board.snapshot(T1).status, 'running', 'a failed events read changes nothing');
});

import test from 'node:test';
import assert from 'node:assert/strict';
import {RemoteTaskFeed, REMOTE_LIST_LIMIT, emptyRemoteTasks} from './remoteTaskFeed.ts';

const row = (n, fields = {}) => ({taskId: `dg_${String(n).padStart(8, '0')}abcdef`, title: `Run ${n}`, nodeId: 'mac-mini', nodeLabel: 'Mac mini',
  provider: 'claude', model: 'claude-opus-5-5', status: 'completed', startedAtMs: 1_000, finishedAtMs: 2_000, ...fields});

function harness(answers) {
  const calls = [], timers = [];
  const feed = new RemoteTaskFeed(async args => {
    calls.push(args);
    const next = answers.shift();
    if (next instanceof Error) throw next;
    return next;
  }, {schedule: (run, ms) => { timers.push({run, ms}); return timers.length; }, cancel: () => {}});
  const flush = () => new Promise(resolve => setTimeout(resolve, 0));
  const tick = async () => { const timer = timers.shift(); timer?.run(); await flush(); return timer; };
  return {feed, calls, timers, flush, tick};
}

test('opening reads the phone’s record, then asks the machines once to settle who is online', async () => {
  const {feed, calls, timers, flush, tick} = harness([
    {tasks: [row(1), row(2, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air'})]},
    {tasks: [row(1), row(2, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air'})], refreshErrors: [{nodeId: 'macbook-air'}]},
  ]);
  let changes = 0;
  feed.subscribe(() => changes++);
  feed.start();
  await flush();
  assert.deepEqual(calls[0], {limit: REMOTE_LIST_LIMIT});
  assert.deepEqual(feed.snapshot().roster.map(c => [c.number, c.nodeId, c.presence]), [[1, 'mac-mini', 'unknown'], [2, 'macbook-air', 'unknown']]);
  assert.equal(timers[0].ms, 0, 'the refresh follows at once');
  await tick();
  assert.deepEqual(calls[1], {limit: REMOTE_LIST_LIMIT, refresh: true});
  assert.equal(feed.snapshot().roster[1].presence, 'offline');
  assert.equal(timers.length, 0, 'nothing open: the feed rests');
  assert.equal(changes, 2);
});

test('while a run is open it keeps reading; a failed read keeps the last list and never throws', async () => {
  const open = row(3, {status: 'running', finishedAtMs: 0});
  const {feed, calls, timers, flush, tick} = harness([{tasks: [open]}, {tasks: [open]}, new Error('GATEWAY_UNAVAILABLE'), {tasks: [open]}]);
  const stop = feed.start();
  await flush();
  assert.equal(feed.snapshot().roster[0].presence, 'online');
  await tick();
  await tick();
  assert.equal(feed.snapshot().failed, true);
  assert.equal(feed.snapshot().delegations.length, 1, 'the last good list stays');
  assert.ok(timers.length > 0, 'and it tries again');
  stop();
  const before = calls.length;
  await tick();
  assert.equal(calls.length, before, 'stopped: a pending timer does not read again');
});

test('without a gateway the feed is empty and starting it does nothing', async () => {
  const feed = new RemoteTaskFeed(null);
  feed.start()();
  assert.equal(feed.snapshot(), emptyRemoteTasks);
});

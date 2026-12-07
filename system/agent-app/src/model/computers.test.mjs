import test from 'node:test';
import assert from 'node:assert/strict';
import {
  circledNumber, computerKind, computerRoster, effectiveFilter, filterTaskEntries, mergeTaskEntries, nodeFilter, parseRemoteList,
  remoteMatches, shortComputerName, toggleDeviceFilter,
} from './computers.ts';
import {parseDelegation} from './delegation.ts';

const id = n => `dg_${String(n).padStart(8, '0')}abcdef`;
const run = (n, fields = {}) => parseDelegation({taskId: id(n), title: `Run ${n}`, nodeId: 'mac-mini', nodeLabel: 'Mac mini', provider: 'claude',
  model: 'claude-opus-5-5', status: 'completed', startedAtMs: 1_000 * n, finishedAtMs: 1_000 * n + 500, ...fields});

test('each computer gets a device glyph from its names: laptop, server or desktop', () => {
  assert.equal(computerKind('mac-mini', 'Mac mini'), 'desktop');
  assert.equal(computerKind('macbook-air', 'MacBook Air'), 'laptop');
  assert.equal(computerKind('air', 'Air'), 'laptop');
  assert.equal(computerKind('studio', 'Mac Studio'), 'desktop');
  assert.equal(computerKind('vps', 'Build server'), 'server');
  assert.equal(computerKind('home-nas', ''), 'server');
  assert.equal(computerKind('box', 'Ubuntu box'), 'server');
  assert.equal(shortComputerName('MacBook Air'), 'Air');
  assert.equal(shortComputerName('MacBook Pro'), 'Pro');
  assert.equal(shortComputerName('Mac mini'), 'Mac mini');
  assert.equal(shortComputerName('A very long machine name'), 'A very long…');
  assert.equal(circledNumber(1), '①');
  assert.equal(circledNumber(2), '②');
  assert.equal(circledNumber(21), '21');
});

test('numbers are stable: 1 is Mac mini, 2 is MacBook Air, whatever order their runs arrive in', () => {
  const air = run(1, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air'});
  const mini = run(2);
  for (const rows of [[air, mini], [mini, air], [mini, air, run(3)]]) {
    const roster = computerRoster(rows);
    assert.deepEqual(roster.map(c => [c.number, c.nodeId, c.kind, c.shortName]), [[1, 'mac-mini', 'desktop', 'Mac mini'], [2, 'macbook-air', 'laptop', 'Air']]);
  }
  // A third machine slots in by its ID; the first two keep their numbers when it sorts after them.
  const three = computerRoster([mini, air, run(4, {nodeId: 'vps', nodeLabel: 'Build server'})]);
  assert.deepEqual(three.map(c => [c.number, c.nodeId, c.kind]), [[1, 'mac-mini', 'desktop'], [2, 'macbook-air', 'laptop'], [3, 'vps', 'server']]);
  // A run without a label still names its computer by ID; a later labelled run fills the label in.
  assert.equal(computerRoster([run(5, {nodeLabel: ''})])[0].label, 'mac-mini');
  assert.equal(computerRoster([run(5, {nodeLabel: ''}), run(6)])[0].label, 'Mac mini');
});

test('presence: open runs mean online, an unreachable refresh means offline, otherwise unknown', () => {
  const roster = computerRoster([run(1, {status: 'running', finishedAtMs: 0}), run(2, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air'})],
    [{nodeId: 'macbook-air'}]);
  assert.deepEqual(roster.map(c => [c.nodeId, c.presence, c.running]), [['mac-mini', 'online', 1], ['macbook-air', 'offline', 0]]);
  assert.equal(computerRoster([run(3)])[0].presence, 'unknown');
});

test('delegate/list answers parse defensively: bad rows and duplicates are dropped', () => {
  const parsed = parseRemoteList({tasks: [run(1), {taskId: 'nope'}, run(1), null, run(2, {nodeId: 'macbook-air'})], refreshErrors: [{nodeId: 'macbook-air', error: 'x'}, 7, {}]});
  assert.deepEqual(parsed.delegations.map(d => d.taskId), [id(1), id(2)]);
  assert.deepEqual(parsed.refreshErrors, [{nodeId: 'macbook-air'}]);
  assert.deepEqual(parseRemoteList(null), {delegations: [], refreshErrors: []});
  assert.deepEqual(parseRemoteList({tasks: 'x'}), {delegations: [], refreshErrors: []});
});

const thread = (n, at, fields = {}) => ({id: `t${n}`, title: `Task ${n}`, preview: '', updatedAt: at, activityAt: at, ...fields});

test('the phone’s Tasks and the computers’ runs merge newest first; an open run sorts as now', () => {
  const B = 1_765_000_000_000, now = B + 100_000;
  const local = [thread(1, B + 90_000), thread(2, B + 50_000)];
  const runs = [run(70, {startedAtMs: B + 60_000, finishedAtMs: B + 70_000}),
    run(10, {status: 'running', startedAtMs: B + 10_000, finishedAtMs: 0, nodeId: 'macbook-air', nodeLabel: 'MacBook Air'})];
  const roster = computerRoster(runs);
  const merged = mergeTaskEntries(local, runs, roster, now);
  assert.deepEqual(merged.map(e => e.id), [`remote:${id(10)}`, 't1', `remote:${id(70)}`, 't2']);
  const open = merged[0];
  assert.equal(open.kind, 'remote');
  assert.deepEqual([open.computer.number, open.computer.kind], [2, 'laptop'], 'each row knows its computer’s number and glyph');
  assert.equal(merged[2].computer.number, 1);
  // Equal times: this phone's Task first, then the incoming order; the same input never shuffles.
  const tie = mergeTaskEntries([thread(3, B + 70_000)], [runs[0]], roster, now);
  assert.deepEqual(tie.map(e => e.kind), ['local', 'remote']);
  // Thread times in seconds are read as such.
  assert.equal(mergeTaskEntries([thread(4, (B + 95_000) / 1000)], [runs[0]], roster, now)[0].id, 't4');
});

test('without computers the list is exactly the phone’s own, in its own order', () => {
  const local = [thread(1, 10), thread(2, 90_000), thread(3, 50)];
  assert.deepEqual(mergeTaskEntries(local, [], [], 100_000).map(e => [e.kind, e.id]), [['local', 't1'], ['local', 't2'], ['local', 't3']]);
});

test('the legend filters by device; tapping the chosen chip shows everything again', () => {
  const runs = [run(1), run(2, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air'})];
  const roster = computerRoster(runs);
  const entries = mergeTaskEntries([thread(1, 1_765_000_000_000)], runs, roster, 1_765_000_100_000);
  assert.deepEqual(filterTaskEntries(entries, 'all').map(e => e.id), entries.map(e => e.id));
  assert.deepEqual(filterTaskEntries(entries, 'local').map(e => e.id), ['t1']);
  assert.deepEqual(filterTaskEntries(entries, nodeFilter('macbook-air')).map(e => e.id), [`remote:${id(2)}`]);
  assert.deepEqual(filterTaskEntries(entries, nodeFilter('mac-mini')).map(e => e.id), [`remote:${id(1)}`]);
  assert.equal(toggleDeviceFilter('all', nodeFilter('mac-mini')), 'node:mac-mini');
  assert.equal(toggleDeviceFilter('node:mac-mini', nodeFilter('mac-mini')), 'all');
  assert.equal(toggleDeviceFilter('node:mac-mini', 'local'), 'local');
  // A computer that left the roster (or no computers at all) never strands the list empty.
  assert.equal(effectiveFilter('node:gone', roster), 'all');
  assert.equal(effectiveFilter('node:mac-mini', roster), 'node:mac-mini');
  assert.equal(effectiveFilter('local', []), 'all');
  assert.equal(effectiveFilter('local', roster), 'local');
});

test('search finds a run by title, report, machine or model, every word', () => {
  const d = run(1, {title: 'Fix the flaky test', summary: 'All green on CI'});
  assert.ok(remoteMatches(d, 'flaky'));
  assert.ok(remoteMatches(d, 'green mini'));
  assert.ok(remoteMatches(d, 'OPUS'));
  assert.ok(!remoteMatches(d, 'flaky air'));
});

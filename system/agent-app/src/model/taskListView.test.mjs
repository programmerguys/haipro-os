import test from 'node:test';
import assert from 'node:assert/strict';
import {computerRoster, nodeFilter} from './computers.ts';
import {parseDelegation} from './delegation.ts';
import {parseSessionList} from './externalSessions.ts';
import {DEFAULT_VIEW, effectiveView, extendRoster, filterEntries, isDefaultView, mergeAllEntries, sortEntries} from './taskListView.ts';

const B = 1_765_000_000_000;
const run = (n, fields = {}) => parseDelegation({taskId: `dg_${String(n).padStart(8, '0')}abcdef`, title: `Run ${n}`, nodeId: 'mac-mini', nodeLabel: 'Mac mini',
  status: 'completed', startedAtMs: B + n * 1000, finishedAtMs: B + n * 1000 + 500, ...fields});
const runs = [run(5), run(2, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air', status: 'running', finishedAtMs: 0})];
const roster = computerRoster(runs);
const local = [{id: 'p1', title: 'Phone', preview: '', updatedAt: B + 4_000}, {id: 'p2', title: 'Phone 2', preview: '', updatedAt: B + 1_000}];
const sessions = parseSessionList({sessions: [
  {nodeId: 'mac-mini', source: 'codex', sessionId: 'c1', adopted: false},
  {nodeId: 'studio', nodeLabel: 'Mac Studio', source: 't3', sessionId: 't1', adopted: true, taskId: 'dg_00000000ffffffff'},
]}).map((session, index) => ({...session, updatedAtMs: B + [4_500, 500][index]})); // the list's times, in ms
const NOW = B + 10_000;
const ids = rows => rows.map(row => row.id);

test('the default view: every device, every origin, most recent first; anything else lights the button', () => {
  assert.deepEqual(DEFAULT_VIEW, {device: 'all', origin: 'all', sort: 'recent'});
  assert.equal(isDefaultView(DEFAULT_VIEW), true);
  assert.equal(isDefaultView({...DEFAULT_VIEW, sort: 'device'}), false);
  assert.equal(isDefaultView({...DEFAULT_VIEW, origin: 'imported'}), false);
});

test('one list newest first: a running run sorts as of now, then by time across phone, runs and imported conversations', () => {
  const merged = mergeAllEntries(local, runs, sessions, roster, NOW);
  assert.deepEqual(ids(merged), [`remote:${runs[1].taskId}`, `remote:${runs[0].taskId}`, 'session:mac-mini/codex/c1', 'p1', 'p2', 'session:studio/t3/t1']);
  assert.deepEqual(ids(sortEntries(merged, 'recent', roster)), ids(merged), 'recent first is the merge order');
  assert.deepEqual(ids(mergeAllEntries(local, [], [], [], NOW)), ['p1', 'p2'], 'without computers: the phone’s own order');
});

test('filters by device and by origin', () => {
  const extended = extendRoster(roster, sessions);
  const merged = mergeAllEntries(local, runs, sessions, extended, NOW);
  assert.deepEqual(ids(filterEntries(merged, {device: 'local', origin: 'all'})), ['p1', 'p2']);
  assert.deepEqual(ids(filterEntries(merged, {device: nodeFilter('mac-mini'), origin: 'all'})), [`remote:${runs[0].taskId}`, 'session:mac-mini/codex/c1']);
  assert.deepEqual(ids(filterEntries(merged, {device: 'all', origin: 'imported'})), ['session:mac-mini/codex/c1']);
  assert.equal(filterEntries(merged, {device: 'all', origin: 'native'}).some(entry => entry.id === 'session:mac-mini/codex/c1'), false);
  assert.equal(filterEntries(merged, {device: 'all', origin: 'native'}).some(entry => entry.id === 'session:studio/t3/t1'), true, 'taken over counts as HaiPro');
});

test('running first and grouped by device', () => {
  const merged = mergeAllEntries(local, runs, sessions, roster, NOW);
  assert.deepEqual(ids(sortEntries(merged, 'running', roster, id => id === 'p2')).slice(0, 2), [`remote:${runs[1].taskId}`, 'p2']);
  const extended = extendRoster(roster, sessions);
  const grouped = sortEntries(mergeAllEntries(local, runs, sessions, extended, NOW), 'device', extended);
  assert.deepEqual(ids(grouped), ['group:local', 'p1', 'p2', 'group:mac-mini', `remote:${runs[0].taskId}`, 'session:mac-mini/codex/c1',
    'group:macbook-air', `remote:${runs[1].taskId}`, 'group:studio', 'session:studio/t3/t1']);
  assert.deepEqual(ids(sortEntries(mergeAllEntries(local, [], [], [], NOW), 'device', [])), ['p1', 'p2'], 'one device: no labels');
});

test('a computer known only by its imported conversations joins the roster, numbered by node ID like the rest', () => {
  const extended = extendRoster(roster, sessions);
  assert.deepEqual(extended.map(c => [c.nodeId, c.number, c.label, c.kind]),
    [['mac-mini', 1, 'Mac mini', 'desktop'], ['macbook-air', 2, 'MacBook Air', 'laptop'], ['studio', 3, 'Mac Studio', 'desktop']]);
  assert.deepEqual(extendRoster(roster, []), roster);
});

test('a filter that no longer has rows to show falls back', () => {
  assert.deepEqual(effectiveView({...DEFAULT_VIEW, device: nodeFilter('gone')}, roster, false), DEFAULT_VIEW);
  assert.deepEqual(effectiveView({...DEFAULT_VIEW, origin: 'imported'}, roster, false), DEFAULT_VIEW);
  assert.deepEqual(effectiveView({...DEFAULT_VIEW, device: 'local'}, [], false), DEFAULT_VIEW);
  const kept = {device: nodeFilter('mac-mini'), origin: 'imported', sort: 'running'};
  assert.equal(effectiveView(kept, roster, true), kept);
});

import test from 'node:test';
import assert from 'node:assert/strict';
import {parseDelegation} from './delegation.ts';
import {
  belongsTo, cardComputer, cardDuration, cardElapsed, cardTime, conversationDelegations, dispatchedAt, placeDelegations, providerBrand,
} from './delegationTimeline.ts';

const id = n => `dg_${String(n).padStart(8, '0')}abcdef01`;
const T0 = Date.UTC(2026, 11, 8, 9, 0);
const run = (n, fields = {}) => parseDelegation({taskId: id(n), nodeId: 'mac-mini', nodeLabel: 'Mac mini', provider: 'claude', model: 'claude-opus-5-5',
  status: 'running', ...fields});
const MAIN = {sessionId: 'thread-main', isMainChat: true};
const PROJECT = {sessionId: 'thread-proj', isMainChat: false, projectId: 'proj_0123456789abcdef'};

test('the backend contract: promptPreview (else prompt), conversationId, nodeIndex, createdAtMs, updatedAtMs, durationMs, turnCount', () => {
  const d = parseDelegation({taskId: id(1), title: 'Fix login', promptPreview: 'Fix the login redirect loop', prompt: 'ignored', nodeId: 'mac-mini',
    nodeLabel: 'Mac mini', nodeIndex: 1, provider: 'claude', model: 'claude-opus-5-5', status: 'completed', projectId: 'proj_0123456789abcdef',
    conversationId: 'thread-proj', createdAtMs: T0, updatedAtMs: T0 + 138_000, durationMs: 138_000, turnCount: 3, summary: 'done'});
  assert.equal(d.prompt, 'Fix the login redirect loop');
  assert.equal(d.conversationId, 'thread-proj');
  assert.equal(d.nodeIndex, 1);
  assert.equal(d.createdAtMs, T0);
  assert.equal(d.startedAtMs, T0, 'no startedAtMs: the dispatch time starts the clock');
  assert.equal(d.elapsedMs, 138_000);
  assert.equal(d.turn, 3);
  assert.equal(parseDelegation({taskId: id(2), prompt: 'Only prompt'}).prompt, 'Only prompt');
  assert.equal(parseDelegation({taskId: id(3)}).prompt, undefined, 'no prompt: the field stays absent');
  assert.equal(parseDelegation({taskId: id(4), provider: 't3'}).backend, 't3');
});

test('a record belongs to its conversation, else its project, else TAKU\'s single chat', () => {
  const own = run(1, {conversationId: 'thread-main'}), other = run(2, {conversationId: 'thread-x'});
  const project = run(3, {projectId: 'proj_0123456789abcdef'}), bare = run(4);
  assert.deepEqual([own, other, project, bare].map(d => belongsTo(d, MAIN)), [true, false, false, true]);
  assert.deepEqual([own, other, project, bare].map(d => belongsTo(d, PROJECT)), [false, false, true, false]);
  assert.equal(belongsTo(run(5, {conversationId: 'thread-proj', projectId: 'proj_0123456789abcdef'}), PROJECT), true);
  assert.equal(belongsTo(bare, {sessionId: 'task-1', isMainChat: false}), false, 'a Task page shows none of the unowned runs');
});

test('the conversation\'s records come oldest first by createdAtMs, else startedAtMs (never updatedAtMs), each once', () => {
  const a = run(1, {createdAtMs: T0 + 3000}), b = run(2, {startedAtMs: T0 + 1000}), c = run(3, {updatedAtMs: T0 + 2000});
  assert.deepEqual([a, b, c].map(dispatchedAt), [T0 + 3000, T0 + 1000, 0], 'a last update is not a dispatch time');
  assert.equal(dispatchedAt(run(4, {createdAtMs: T0, updatedAtMs: T0 + 86_400_000})), T0, 'touched a day later: still dispatched at T0');
  assert.deepEqual(conversationDelegations([a, b, c, a], MAIN).map(d => d.taskId), [id(3), id(2), id(1)]);
});

const row = (rowId, startedAtMs, activity = []) => ({id: rowId, activity, ...(startedAtMs ? {startedAtMs} : {})});
const startActivity = taskId => ({id: 'item', status: 'completed',
  text: `content call --method delegate/start --arg '{"provider":"claude"}'\nResult: Bundle[{result={"ok":true,"result":{"taskId":"${taskId}","status":"running"}}}]`});

test('two replies and two dispatches interleave in time; each card is its own item after the message before it', () => {
  const rows = [row('u1', T0), row('a1', T0 + 1000), row('a2', T0 + 20_000), row('u2', T0 + 60_000)];
  const first = run(1, {createdAtMs: T0 + 5000}), second = run(2, {createdAtMs: T0 + 30_000});
  const placement = placeDelegations(rows, [first, second], false);
  assert.deepEqual(placement.after.get('a1')?.map(d => d.taskId), [id(1)], 'between the two replies');
  assert.deepEqual(placement.after.get('a2')?.map(d => d.taskId), [id(2)], 'after the second reply, before the next message');
  assert.equal(placement.after.has('u1'), false);
  assert.deepEqual([...placement.placed].sort(), [id(1), id(2)]);
});

test('a reply that dispatched the task anchors its card, whatever the clocks say; no reply at all still shows it', () => {
  const rows = [row('u1', T0), row('a1', T0 + 1000, [startActivity(id(7))]), row('u2', T0 + 90_000)];
  const placement = placeDelegations(rows, [run(7, {createdAtMs: T0 + 120_000})], false);
  assert.deepEqual(placement.after.get('a1')?.map(d => d.taskId), [id(7)]);
  const silent = placeDelegations([row('u1', T0)], [run(8, {createdAtMs: T0 + 2000})], false);
  assert.deepEqual(silent.after.get('u1')?.map(d => d.taskId), [id(8)], 'a turn with no reply: the card follows the message');
});

test('older than every loaded row: first when the history is complete, left for later while older rows can load', () => {
  const rows = [row('u1', T0 + 10_000), row('a1')];
  const early = run(1, {createdAtMs: T0});
  assert.deepEqual(placeDelegations(rows, [early], false).leading.map(d => d.taskId), [id(1)]);
  const windowed = placeDelegations(rows, [early], true);
  assert.equal(windowed.leading.length, 0);
  assert.equal(windowed.placed.has(id(1)), false, 'not placed, so the reply that dispatched it (when it loads) still may show it');
  // An untimed reply reads its turn's time, so a dispatch of that turn follows the reply.
  const turned = [{...row('u1', T0 + 10_000), turnId: 't1'}, {...row('a1'), turnId: 't1'}];
  assert.deepEqual(placeDelegations(turned, [run(2, {createdAtMs: T0 + 11_000})], false).after.get('a1')?.map(d => d.taskId), [id(2)]);
  // A row never borrows an earlier turn's time: the dispatch stays after the turn it happened in.
  const later = [...turned, {...row('u2'), turnId: 't2'}, {...row('a2'), turnId: 't2'}];
  const kept = placeDelegations(later, [run(3, {createdAtMs: T0 + 11_000})], false);
  assert.deepEqual(kept.after.get('a1')?.map(d => d.taskId), [id(3)]);
  assert.equal(kept.after.has('a2'), false, 'never under the newest, untimed reply');
  // No row has a time, or the card has none: its place is unknown, so it is left out, never put under the newest row.
  const blind = placeDelegations([row('x'), row('y')], [run(4, {createdAtMs: T0})], false);
  assert.equal(blind.after.size + blind.leading.length, 0);
  const timeless = placeDelegations([row('x', T0), row('y', T0 + 1000)], [run(5)], false);
  assert.equal(timeless.after.size + timeless.leading.length, 0);
  assert.equal(timeless.placed.has(id(5)), false);
  assert.deepEqual(placeDelegations([], [run(6, {createdAtMs: T0})], false).leading.map(d => d.taskId), [id(6)]);
});

test('provider brands: Claude, Gemini, OpenAI (Codex) and T3', () => {
  assert.equal(providerBrand(run(1, {provider: 'anthropic'})), 'claude');
  assert.equal(providerBrand(run(1, {provider: 'antigravity', model: 'gemini-4-neon'})), 'gemini');
  assert.equal(providerBrand(run(1, {provider: 'openai', model: 'gpt-6.2'})), 'openai');
  assert.equal(providerBrand(run(1, {provider: 'codex'})), 'openai');
  assert.equal(providerBrand(run(1, {provider: 't3', model: ''})), 't3');
  assert.equal(providerBrand(run(1, {provider: 'auto', model: '', backend: 'cli'})), 'agent');
});

test('the computer: glyph, number and name from the record, else the roster', () => {
  assert.deepEqual(cardComputer(run(1, {nodeIndex: 1}), []), {kind: 'desktop', number: 1, label: 'Mac mini'});
  assert.deepEqual(cardComputer(run(1, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air'}), [{nodeId: 'macbook-air', label: 'MacBook Air', shortName: 'Air',
    kind: 'laptop', number: 2, presence: 'online', running: 1}]), {kind: 'laptop', number: 2, label: 'MacBook Air'});
  assert.deepEqual(cardComputer(run(1, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air'}), []), {kind: 'laptop', number: 0, label: 'MacBook Air'});
  assert.equal(cardComputer(run(1, {nodeId: '', nodeLabel: ''}), []), null);
});

test('durations read 24s, 1m 24s, 1h 02m', () => {
  assert.deepEqual([0, 999, 24_000, 84_000, 138_000, 3_725_000].map(cardDuration), ['0s', '0s', '24s', '1m 24s', '2m 18s', '1h 02m']);
});

test('a running run ticks from startedAtMs ?? createdAtMs; a finished one freezes at durationMs, else updatedAtMs minus its start', () => {
  const live = run(1, {startedAtMs: T0});
  assert.equal(cardTime(live, T0 + 24_000), '24s');
  assert.equal(cardTime(live, T0 + 84_000), '1m 24s', 'one minute later the clock has moved on');
  assert.equal(cardTime(run(2, {createdAtMs: T0}), T0 + 5000), '5s', 'no start: the dispatch time');
  assert.equal(cardTime(run(3, {status: 'queued', createdAtMs: T0}), T0), '0s', 'just queued still shows its clock');
  const done = run(4, {status: 'completed', startedAtMs: T0, durationMs: 138_000, updatedAtMs: T0 + 999_000});
  assert.equal(cardTime(done, T0 + 10_000_000), '2m 18s', 'durationMs wins, and the clock no longer moves');
  assert.equal(cardElapsed(run(5, {status: 'failed', createdAtMs: T0, updatedAtMs: T0 + 42_000}), T0 + 1e7), 42_000);
  assert.equal(cardElapsed(run(6, {status: 'cancelled', startedAtMs: T0, finishedAtMs: T0 + 7000, updatedAtMs: T0 + 9000}), 0), 7000);
  assert.equal(cardTime(run(7, {status: 'completed'}), T0), '', 'nothing known: no time');
});

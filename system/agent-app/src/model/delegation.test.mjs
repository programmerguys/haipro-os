import test from 'node:test';
import assert from 'node:assert/strict';
import {
  delegationsFromActivity, elapsedOf, formatElapsed, friendlyModel, inferProvider, isOpen, jsonObjects, mergeDelegation, normalizeProvider,
  parseDelegation, pressStop, providerName,
} from './delegation.ts';

const URI = 'content://org.agentos.assistant.open-access';
const T1 = 'dg_0123456789abcdef01234567', T2 = 'dg_89abcdef0123456789abcdef';
/** One `content call` as the agent runs it and the activity records it: the command line, then the Bundle answer. */
const startActivity = (arg, answer, id = 'turn-1/item-3') => ({id, status: 'completed',
  text: `/system/bin/sh -c 'content call --uri ${URI} --method delegate/start --arg '\\''${arg}'\\'''\nResult: Bundle[{result=${JSON.stringify({ok: true, result: answer})}}]`});

const card = (overrides = {}) => ({taskId: T1, title: 'Redesign the settings page', nodeId: 'mac-mini', nodeLabel: 'Mac mini', provider: 'claude',
  model: 'claude-fable-5-2', effort: 'max', backend: 't3', remoteThreadId: 'thread-42', status: 'running', startedAtMs: 1_000_000,
  finishedAtMs: 0, summary: '', ...overrides});

test('provider names from T3 instances, runners and models fold into three families', () => {
  assert.deepEqual(['claudeAgent', 'claude_code', 'antigravity', 'agy', 'Codex', 'auto', 'bash', 7].map(normalizeProvider),
    ['claude', 'claude', 'gemini', 'gemini', 'codex', 'auto', null, null]);
  assert.equal(inferProvider('claude', ''), 'claude');
  assert.equal(inferProvider('my-runner', 'gpt-6.2-sol'), 'codex');
  assert.equal(inferProvider('x', 'gemini-4-neon'), 'gemini');
  assert.equal(inferProvider('local-agy-wrapper', ''), 'gemini');
  assert.equal(inferProvider('', ''), 'auto');
  assert.deepEqual(providerName, {claude: 'Claude', codex: 'Codex', gemini: 'Gemini', auto: 'Agent'});
});

test('model IDs read as people say them', () => {
  const cases = {
    'claude-opus-5-5': 'Opus 5.5', 'claude-fable-5-2': 'Fable 5.2', 'claude-sonnet-5-5': 'Sonnet 5.5', 'claude-haiku-5-5': 'Haiku 5.5',
    'claude-sonnet-4-5-20250929': 'Sonnet 4.5', 'claude-3-5-sonnet-latest': 'Sonnet 3.5', 'gpt-6.2-sol': 'GPT-6.2 Sol', 'gpt-5-codex': 'GPT-5 Codex',
    'gemini-4-neon': 'Gemini 4 Neon', 'gemini-2.5-pro': 'Gemini 2.5 Pro', 'gemini-3-flash-preview': 'Gemini 3 Flash', 'o4-mini': 'o4 Mini',
    'openai/gpt-6.2-sol': 'GPT-6.2 Sol', 'house-model': 'House Model', '': '',
  };
  for (const [id, name] of Object.entries(cases)) assert.equal(friendlyModel(id), name, id);
});

test('a reply’s delegate/start becomes a card: the answer first, the call’s own arguments fill the gaps', () => {
  const arg = JSON.stringify({title: 'Redesign the settings page', prompt: 'It’s calm', provider: 'claude', model: 'claude-fable-5-2', effort: 'max',
    nodeId: 'mac-mini', notifyThreadId: 'aaaaaaaa-0000-4000-8000-0000000000a1'});
  const [delegation] = delegationsFromActivity([startActivity(arg.replace(/'/g, "'\\''"), {...card(), status: 'queued', effort: ''})]);
  assert.equal(delegation.taskId, T1);
  assert.equal(delegation.status, 'queued');
  assert.equal(delegation.effort, 'max', 'the call named the effort the older answer left out');
  assert.equal(delegation.backend, 't3');
  assert.equal(delegation.remoteThreadId, 'thread-42');
  assert.equal(delegation.nodeLabel, 'Mac mini');
  assert.equal(delegation.startedAtMs, 1_000_000);
});

test('an older answer (runner only) and several runs in one reply still read as cards', () => {
  const legacy = startActivity(JSON.stringify({title: 'Fix the flaky test', prompt: 'go', runner: 'codex', model: 'gpt-6.2-sol'}),
    {taskId: T1, status: 'running', nodeId: 'mac-mini', nodeLabel: 'Mac mini', title: 'Fix the flaky test', runner: 'codex', cwd: '/srv/work'}, 'a');
  const second = startActivity(JSON.stringify({title: 'Research', prompt: 'go', provider: 'antigravity'}),
    {...card({taskId: T2, provider: 'gemini', model: 'gemini-4-neon', backend: 'cli', remoteThreadId: ''})}, 'b');
  const unrelated = {id: 'c', status: 'completed', text: 'content call --uri x --method delegate/status --arg \'{"taskId":"dg_0123456789abcdef01234567"}\''};
  const refused = {id: 'd', status: 'failed', text: `content call --uri ${URI} --method delegate/start --arg '{}'\nResult: Bundle[{result={"ok":false,"code":"DELEGATE_NO_NODE"}}]`};
  const cards = delegationsFromActivity([legacy, second, unrelated, refused, legacy]);
  assert.deepEqual(cards.map(c => [c.taskId, c.provider, c.model, c.backend]), [[T1, 'codex', 'gpt-6.2-sol', ''], [T2, 'gemini', 'gemini-4-neon', 'cli']]);
});

test('untrusted records are cleaned: bad IDs, statuses and thread IDs never show', () => {
  assert.equal(parseDelegation({taskId: 'rt_1', status: 'running'}), null);
  assert.equal(parseDelegation({...card(), status: 'start_failed'}).status, 'failed');
  assert.equal(parseDelegation({...card(), status: 'weird'}).status, 'running');
  const dirty = parseDelegation({...card(), title: 'Fix\u0007 the\u001b test', remoteThreadId: '../../etc', model: '-rf /', provider: 'evil', runner: 'claude'});
  assert.equal(dirty.title, 'Fix  the  test');
  assert.equal(dirty.remoteThreadId, '');
  assert.equal(dirty.model, '');
  assert.equal(dirty.provider, 'claude');
  assert.deepEqual(jsonObjects('noise {not json} then {"a":{"b":1}} and {"c":"}"}'), [{a: {b: 1}}, {c: '}'}]);
});

test('a newer record wins, but a finished run never reopens and empty fields keep their value', () => {
  const running = parseDelegation(card());
  const done = parseDelegation(card({status: 'completed', finishedAtMs: 1_162_000, elapsedMs: 162_000, summary: 'Shipped', remoteThreadId: ''}));
  const merged = mergeDelegation(running, done);
  assert.equal(merged.status, 'completed');
  assert.equal(merged.remoteThreadId, 'thread-42');
  assert.equal(merged.summary, 'Shipped');
  assert.equal(mergeDelegation(merged, parseDelegation(card({status: 'running'}))).status, 'completed', 'a late refresh cannot undo the end');
  assert.equal(mergeDelegation(running, parseDelegation(card({taskId: T2, status: 'failed'}))), running, 'another task changes nothing');
});

test('the stopwatch ticks while open and freezes at the end', () => {
  const running = parseDelegation(card());
  assert.equal(formatElapsed(elapsedOf(running, 1_012_000)), '00:12');
  assert.equal(formatElapsed(elapsedOf(running, 1_155_400)), '02:35');
  assert.equal(formatElapsed(3_723_000), '1:02:03');
  assert.equal(formatElapsed(-5), '00:00');
  const done = parseDelegation(card({status: 'completed', finishedAtMs: 1_200_000, elapsedMs: 162_000}));
  assert.equal(formatElapsed(elapsedOf(done, 9_999_999)), '02:42', 'the machine’s own measure, whatever the clock says now');
  const noMeasure = parseDelegation(card({status: 'cancelled', finishedAtMs: 1_065_000}));
  assert.equal(formatElapsed(elapsedOf(noMeasure, 9_999_999)), '01:05');
  assert.ok(isOpen('queued') && isOpen('running') && !isOpen('completed'));
});

test('Stop is two taps; a failed stop offers one more', () => {
  assert.deepEqual(pressStop('idle'), {phase: 'confirm', cancel: false});
  assert.deepEqual(pressStop('confirm'), {phase: 'stopping', cancel: true});
  assert.deepEqual(pressStop('stopping'), {phase: 'stopping', cancel: false});
  assert.deepEqual(pressStop('failed'), {phase: 'stopping', cancel: true});
});

test('multi-turn native runs: turn and live progress, older records read as turn 1', () => {
  const old = parseDelegation(card());
  assert.equal(old.turn, 1, 'a record from before turns is turn 1');
  assert.equal(old.progress, '');
  const live = parseDelegation(card({backend: 'native', turn: 3, lastProgress: '  Bash pytest -q\u0007 ', status: 'running'}));
  assert.deepEqual([live.backend, live.turn, live.progress], ['native', 3, 'Bash pytest -q']);
  assert.equal(parseDelegation(card({status: 'completed', lastProgress: 'stale'})).progress, '', 'a finished turn shows no live step');
  for (const turn of [0, -1, 1.5, '2', 201, null]) assert.equal(parseDelegation(card({turn})).turn, 1, String(turn));
  assert.equal(parseDelegation(card({progress: 'x'.repeat(400)})).progress.length, 160);
});

test('a later turn reopens the card with its own clock; an earlier turn changes nothing', () => {
  const done = parseDelegation(card({backend: 'native', status: 'completed', finishedAtMs: 1_090_000, elapsedMs: 90_000, summary: 'Split it.', turn: 1}));
  const stale = mergeDelegation(done, parseDelegation(card({backend: 'native', status: 'running', turn: 1})));
  assert.equal(stale.status, 'completed', 'the same turn never reopens');
  const second = mergeDelegation(done, parseDelegation(card({backend: 'native', status: 'running', turn: 2, startedAtMs: 1_200_000,
    lastProgress: 'Edit parser.py', summary: ''})));
  assert.deepEqual([second.status, second.turn, second.startedAtMs, second.finishedAtMs, second.summary, second.progress],
    ['running', 2, 1_200_000, 0, '', 'Edit parser.py']);
  assert.equal(second.elapsedMs, undefined, 'the first turn\u2019s measure does not freeze the new clock');
  assert.equal(elapsedOf(second, 1_212_000), 12_000, 'the stopwatch restarts with the turn');
  const progressed = mergeDelegation(second, parseDelegation(card({backend: 'native', status: 'running', turn: 2, lastProgress: ''})));
  assert.equal(progressed.progress, 'Edit parser.py', 'an empty step keeps the last one');
  const back = mergeDelegation(second, done);
  assert.equal(back, second, 'a late record of turn 1 changes nothing');
  const finished = mergeDelegation(second, parseDelegation(card({backend: 'native', status: 'completed', turn: 2, elapsedMs: 30_000,
    finishedAtMs: 1_230_000, summary: 'Tests added.'})));
  assert.deepEqual([finished.status, finished.progress, finished.elapsedMs, finished.summary], ['completed', '', 30_000, 'Tests added.']);
  const unknownStart = mergeDelegation(done, parseDelegation(card({backend: 'native', status: 'running', turn: 2, startedAtMs: 0})));
  assert.equal(unknownStart.startedAtMs, 1_090_000, 'without its start, the new turn counts from the previous end');
});

test('a reply\u2019s delegate/send becomes a card for that turn', () => {
  const arg = JSON.stringify({taskId: T1, prompt: 'Now add tests', requestId: 'req-turn-two'});
  const answer = card({backend: 'native', status: 'running', turn: 2, startedAtMs: 1_200_000});
  const activity = [{id: 'turn-2/item-1', status: 'completed',
    text: `/system/bin/sh -c 'content call --uri ${URI} --method delegate/send --arg '\\''${arg}'\\'''\nResult: Bundle[{result=${JSON.stringify({ok: true, result: answer})}}]`}];
  const [sent] = delegationsFromActivity(activity);
  assert.deepEqual([sent.taskId, sent.turn, sent.backend, sent.status], [T1, 2, 'native', 'running']);
  assert.deepEqual(delegationsFromActivity([{id: 'x', status: 'completed', text: 'delegate/send failed: DELEGATE_BUSY'}]), []);
});

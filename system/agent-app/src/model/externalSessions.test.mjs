import test from 'node:test';
import assert from 'node:assert/strict';
import {
  originSource, parseAdoption, parseExternalSession, parseSessionList, parseTranscript, pendingSessions, sessionMatches, sourceName, unsupportedOperation,
} from './externalSessions.ts';
import {parseDelegation} from './delegation.ts';

test('the three tools are told apart, whatever the computer calls them; anything else gets no mark', () => {
  assert.deepEqual(['t3', 'T3 Code', 't3code', 'codex', 'Codex-CLI', 'claude', 'claude-code', 'Claude_Code'].map(originSource),
    ['t3', 't3', 't3', 'codex', 'codex', 'claude', 'claude', 'claude']);
  assert.deepEqual(['workbench', '', 7, null, 'phone'].map(originSource), [null, null, null, null, null]);
  assert.deepEqual(['t3', 'codex', 'claude'].map(sourceName), ['T3 Code', 'Codex', 'Claude Code']);
});

test('a listed conversation: untrusted fields are cleaned; adopted when it says so or names its Task', () => {
  const row = parseExternalSession({nodeId: 'mac-mini', nodeLabel: 'Mac mini', originSource: 'codex', sessionId: 'cx-1', title: 'Docker\u0007 build', updatedAt: 1_765_000_000,
    adopted: false});
  assert.deepEqual(row, {key: 'mac-mini/codex/cx-1', nodeId: 'mac-mini', nodeLabel: 'Mac mini', source: 'codex', sessionId: 'cx-1', title: 'Docker  build',
    preview: '', updatedAtMs: 1_765_000_000_000, adopted: false, taskId: '', model: ''});
  assert.equal(parseExternalSession({nodeId: 'n', provider: 'claude', id: 's', adoptedTaskId: 'dg_0123456789abcdef'}).adopted, true, 'adoptedTaskId means adopted');
  assert.equal(parseExternalSession({nodeId: 'n', provider: 'claude', id: 's', adoptedTaskId: 'dg_0123456789abcdef'}).taskId, 'dg_0123456789abcdef');
  assert.equal(parseExternalSession({nodeId: 'n', provider: 'claude', id: 's', taskId: 'dg_0123456789abcdef'}).adopted, true, 'a Task id means adopted');
  assert.equal(parseExternalSession({nodeId: 'n', provider: 'claude', id: 's', taskId: 'nope', adopted: false}).taskId, '');
  for (const bad of [{nodeId: '../x', source: 't3', sessionId: 's'}, {nodeId: 'n', source: 'other', sessionId: 's'}, {nodeId: 'n', source: 't3', sessionId: '-rf'}, null, 'x']) {
    assert.equal(parseExternalSession(bad), null);
  }
});

test('the list keeps one row per conversation and leaves archived ones out', () => {
  const rows = parseSessionList({sessions: [
    {nodeId: 'a', source: 't3', sessionId: '1', title: 'one'}, {nodeId: 'a', source: 't3', sessionId: '1', title: 'dup'},
    {nodeId: 'a', source: 'codex', sessionId: '2', archived: true}, {nodeId: 'b', source: 'claude', sessionId: '1'}, {junk: true},
  ]});
  assert.deepEqual(rows.map(row => [row.key, row.title]), [['a/t3/1', 'one'], ['b/claude/1', '']]);
  assert.deepEqual(parseSessionList(null), []);
  assert.equal(parseSessionList([{nodeId: 'a', source: 't3', sessionId: '1'}]).length, 1, 'a bare array too');
});

test('a transcript reads oldest first; unknown roles are notes; empty messages go', () => {
  const transcript = parseTranscript({title: 'T', hasMore: true, messages: [
    {seq: 3, role: 'assistant', text: 'three', timestampMs: 1_765_000_005_000}, {seq: 1, role: 'user', text: 'one', at: 1_765_000_000}, {seq: 2, role: 'tool', text: 'two'}, {seq: 4, role: 'user', text: '   '},
  ]});
  assert.deepEqual(transcript.messages.map(m => [m.seq, m.role, m.text]), [[1, 'user', 'one'], [2, 'other', 'two'], [3, 'assistant', 'three']]);
  assert.equal(transcript.messages[0].atMs, 1_765_000_000_000);
  assert.equal(transcript.messages[2].atMs, 1_765_000_005_000);
  assert.equal(transcript.hasMore, true);
  assert.deepEqual(parseTranscript('x'), {title: '', messages: [], hasMore: false});
});

test('the adopt answer names the new Task at the top or on its card; anything else is no adoption', () => {
  assert.deepEqual(parseAdoption({taskId: 'dg_0123456789abcdef', alreadyAdopted: true}), {taskId: 'dg_0123456789abcdef', card: null, alreadyAdopted: true});
  const card = {taskId: 'dg_aaaabbbbccccdddd', title: 'x', nodeId: 'mac-mini', status: 'running'};
  assert.equal(parseAdoption({card}).taskId, 'dg_aaaabbbbccccdddd');
  assert.equal(parseAdoption({card}).card.status, 'running');
  assert.equal(parseAdoption({card}).alreadyAdopted, false);
  assert.equal(parseAdoption({taskId: 'thread-1'}), null);
  assert.equal(parseAdoption(null), null);
});

test('pending rows: taken over here drops the mark at once; a Task the computers list already has stands alone', () => {
  const sessions = parseSessionList({sessions: [{nodeId: 'a', source: 't3', sessionId: '1'}, {nodeId: 'a', source: 'codex', sessionId: '2', adopted: true, taskId: 'dg_0000000011112222'}]});
  const listed = [parseDelegation({taskId: 'dg_0000000011112222', nodeId: 'a', status: 'running'})];
  assert.deepEqual(pendingSessions(sessions, listed).map(s => s.key), ['a/t3/1']);
  const adopted = pendingSessions(sessions, [], new Map([['a/t3/1', 'dg_aaaa000011112222']]));
  assert.deepEqual(adopted.map(s => [s.key, s.adopted, s.taskId]), [['a/t3/1', true, 'dg_aaaa000011112222'], ['a/codex/2', true, 'dg_0000000011112222']]);
  assert.equal(sessionMatches(sessions[0], 't3 code'), true, 'search matches the tool by name');
  assert.equal(sessionMatches(sessions[0], 'codex'), false);
});

test('an older broker’s answer is recognised as “no such operation yet”', () => {
  assert.equal(unsupportedOperation('UNSUPPORTED_DELEGATE_OPERATION'), true);
  assert.equal(unsupportedOperation('UNSUPPORTED_ACTION'), true);
  assert.equal(unsupportedOperation('GATEWAY_UNAVAILABLE'), false);
});

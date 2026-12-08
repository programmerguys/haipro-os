// The Task strip is per conversation: Single Chat, each Bot and a plain conversation show their own dispatched work only.
// Regression: a running run the HaiPro OS Bot dispatched (projectId proj_7e909e9e6aeced7d, conversationId = the Bot's
// conversation) came up in Single Chat's strip, because the device-wide delegate/list feed went in unfiltered.
import test from 'node:test';
import assert from 'node:assert/strict';
import {activeStripTasks, ownedByScope, parseProjectTasks, stripTasks} from './projects.ts';
import {parseDelegation} from './delegation.ts';
import {computerRoster} from './computers.ts';
import {conversationDelegations} from './delegationTimeline.ts';

const NOW = 1_765_000_000_000;
const MAIN = '11111111-0000-4000-8000-000000000001';
const BOT_A = 'proj_7e909e9e6aeced7d';
const BOT_A_CONV = '5aee7daa-0000-4000-8000-00000000000a';
const BOT_B = 'proj_0123456789abcdef';
const BOT_B_CONV = 'bbbbbbbb-0000-4000-8000-00000000000b';
const PLAIN = 'cccccccc-0000-4000-8000-00000000000c';

const run = (n, fields = {}) => parseDelegation({taskId: `dg_0000000${n}abcdef`, title: `Run ${n}`, nodeId: 'mac-mini', nodeLabel: 'Mac mini',
  provider: 'claude', status: 'running', startedAtMs: NOW - n * 1000, ...fields});

// The device-wide feed: every conversation's runs at once, as delegate/list returns them.
const feed = [
  run(1, {conversationId: MAIN}),                                   // Single Chat's, new fields
  run(2),                                                           // Single Chat's, an older record naming neither
  run(3, {projectId: BOT_A, conversationId: BOT_A_CONV}),           // the HaiPro OS Bot's own dispatch (the bug report)
  run(4, {projectId: BOT_A}),                                       // Bot A's, an older record with no conversation
  run(5, {projectId: BOT_B, conversationId: BOT_B_CONV}),           // another Bot's
  run(6, {conversationId: PLAIN}),                                  // a plain conversation's
  run(7, {conversationId: BOT_A_CONV}),                             // untagged, in Bot A's conversation
];
const roster = computerRoster(feed);
const ids = tasks => activeStripTasks(tasks).map(task => task.taskId ?? task.id).sort();
const tag = n => `dg_0000000${n}abcdef`;

test('ownedByScope: a Bot tag decides first, then the conversation; naming neither is an older Single Chat dispatch', () => {
  const main = {kind: 'main', threadId: MAIN};
  const botA = {kind: 'bot', projectId: BOT_A, threadId: BOT_A_CONV};
  const plain = {kind: 'conversation', threadId: PLAIN};
  const cases = [
    [{}, true, false, false],
    [{conversationId: MAIN}, true, false, false],
    [{threadId: MAIN}, true, false, false],
    [{projectId: null, conversationId: null}, true, false, false],
    [{projectId: BOT_A}, false, true, false],
    [{projectId: BOT_A, conversationId: MAIN}, false, true, false],
    [{projectId: BOT_A, conversationId: BOT_A_CONV}, false, true, false],
    [{projectId: BOT_B, conversationId: BOT_A_CONV}, false, false, false],
    [{conversationId: BOT_A_CONV}, false, true, false],
    [{threadId: BOT_A_CONV}, false, true, false],
    [{conversationId: PLAIN}, false, false, true],
    [{projectId: BOT_A, conversationId: PLAIN}, false, true, false],
  ];
  for (const [owner, inMain, inBot, inPlain] of cases) {
    assert.equal(ownedByScope(owner, main), inMain, `main ${JSON.stringify(owner)}`);
    assert.equal(ownedByScope(owner, botA), inBot, `bot A ${JSON.stringify(owner)}`);
    assert.equal(ownedByScope(owner, plain), inPlain, `plain ${JSON.stringify(owner)}`);
  }
  // Single Chat before its conversation exists: only records naming no conversation are its.
  assert.equal(ownedByScope({conversationId: MAIN}, {kind: 'main', threadId: ''}), false);
  assert.equal(ownedByScope({}, {kind: 'main', threadId: ''}), true);
  // A Bot page or plain conversation never claims a record naming nothing.
  assert.equal(ownedByScope({}, {kind: 'bot', projectId: BOT_A, threadId: ''}), false);
  assert.equal(ownedByScope({}, {kind: 'conversation', threadId: ''}), false);
});

test('Single Chat with a Bot run and its own runs going: only Single Chat\'s own runs are in its strip', () => {
  const listed = parseProjectTasks({tasks: [
    {id: 'turn-1', kind: 'local_task', title: 'Hi', prompt: 'Hi', status: 'running', startedAtMs: NOW, updatedAtMs: NOW},
    {id: tag(2), kind: 'remote_delegate', title: 'Run 2', prompt: '', status: 'running', nodeId: 'mac-mini', startedAtMs: NOW - 2000, updatedAtMs: NOW},
  ]});
  for (const project of [listed, undefined]) {
    const strip = stripTasks({...(project ? {project} : {}), delegations: feed, roster, owner: {kind: 'main', threadId: MAIN}}, NOW, 'all');
    assert.deepEqual(ids(strip), [tag(1), tag(2)], project ? 'with projects/tasks' : 'an older system: the feed alone');
  }
  assert.ok(!ids(stripTasks({delegations: feed, roster, owner: {kind: 'main', threadId: MAIN}}, NOW)).includes(tag(3)),
    'the HaiPro OS Bot\'s run never reaches Single Chat');
  // An older broker that lists another Bot's run under Single Chat: still dropped by its tag.
  const leaky = parseProjectTasks({tasks: [{id: tag(3), kind: 'remote_delegate', title: 'Run 3', prompt: '', status: 'running',
    projectId: BOT_A, startedAtMs: NOW, updatedAtMs: NOW}, {id: 'dg_00000009abcdef', kind: 'remote_delegate', title: 'Other conv', prompt: '',
    status: 'running', conversationId: PLAIN, startedAtMs: NOW, updatedAtMs: NOW}]});
  assert.deepEqual(ids(stripTasks({project: leaky, delegations: feed, roster, owner: {kind: 'main', threadId: MAIN}}, NOW)), [tag(1), tag(2)]);
});

test('Single Chat: a run the broker lists for it (a deleted Bot\'s, now Single Chat\'s) keeps its live status from the feed', () => {
  const orphan = run(8, {projectId: 'proj_ffffffffffffffff', conversationId: 'dddddddd-0000-4000-8000-00000000000d'});
  const listed = parseProjectTasks({tasks: [{id: orphan.taskId, kind: 'remote_delegate', title: 'Orphan', prompt: '', status: 'queued',
    startedAtMs: NOW - 8000, updatedAtMs: NOW}]});
  const strip = stripTasks({project: listed, delegations: [...feed, orphan], roster, owner: {kind: 'main', threadId: MAIN}}, NOW);
  assert.deepEqual(ids(strip), [tag(1), tag(2), tag(8)]);
  assert.equal(strip.find(task => task.id === tag(8)).status, 'running');
});

test('Bot A\'s page with Single Chat, Bot A and Bot B runs going: only Bot A\'s', () => {
  const listed = parseProjectTasks({tasks: [
    {id: 'turn-a', kind: 'local_task', title: 'Hi', prompt: 'Hi', status: 'running', projectId: BOT_A, startedAtMs: NOW, updatedAtMs: NOW},
    {id: tag(3), kind: 'remote_delegate', title: 'Run 3', prompt: '', status: 'running', projectId: BOT_A, startedAtMs: NOW - 3000, updatedAtMs: NOW},
  ]});
  const owner = {kind: 'bot', projectId: BOT_A, threadId: BOT_A_CONV};
  const strip = stripTasks({project: listed, delegations: feed, roster, owner}, NOW, 'all');
  // Run 4 (tagged, not yet listed) and run 7 (untagged in Bot A's conversation) belong here too.
  assert.deepEqual(ids(strip), [tag(3), tag(4), tag(7)]);
  // A wrong row in the Bot's list (another Bot's) is still dropped.
  const wrong = parseProjectTasks({tasks: [{id: tag(5), kind: 'remote_delegate', title: 'Run 5', prompt: '', status: 'running', projectId: BOT_B,
    startedAtMs: NOW, updatedAtMs: NOW}]});
  assert.ok(!ids(stripTasks({project: wrong, delegations: feed, roster, owner}, NOW)).includes(tag(5)));
  // Bot B's page sees only its own.
  assert.deepEqual(ids(stripTasks({delegations: feed, roster, owner: {kind: 'bot', projectId: BOT_B, threadId: BOT_B_CONV}}, NOW)), [tag(5)]);
  // Outside conversations not yet adopted are Single Chat's, never a Bot's.
  const session = {key: 'mac-mini/abc', sessionId: 'abc', nodeId: 'mac-mini', title: 'Old session', preview: '', updatedAtMs: NOW, adopted: false};
  assert.equal(stripTasks({imported: [session], roster, owner}, NOW, 'all').length, 0);
  assert.equal(stripTasks({imported: [session], roster, owner: {kind: 'main', threadId: MAIN}}, NOW, 'all').length, 1);
});

test('a plain conversation: exactly its own runs', () => {
  assert.deepEqual(ids(stripTasks({delegations: feed, roster, owner: {kind: 'conversation', threadId: PLAIN}}, NOW)), [tag(6)]);
});

test('the strip and the timeline cards agree on Single Chat (no card there for a run the strip drops, and vice versa)', () => {
  const strip = ids(stripTasks({delegations: feed, roster, owner: {kind: 'main', threadId: MAIN}}, NOW));
  const cards = conversationDelegations(feed, {sessionId: MAIN, isMainChat: true}).map(item => item.taskId).sort();
  assert.deepEqual(strip, cards);
});

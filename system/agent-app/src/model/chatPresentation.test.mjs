import test from 'node:test';
import assert from 'node:assert/strict';
import {chatPresentation} from './chatPresentation.ts';
import {projectSession} from './session.ts';

const request = {id: 'turn/u', turnId: 'turn', role: 'user', text: 'Check Clock', attachments: ['image'], activity: [], status: 'stopped', active: false};
const reply = {id: 'turn/after/u', turnId: 'turn', role: 'assistant', text: '', attachments: [], activity: [], status: 'stopped', active: false};

test('an empty native interruption stays with its request; task history remains intact', () => {
  const session = projectSession({thread: {id: 'clock', turns: [{id: 'turn', status: 'interrupted', items: [
    {id: 'u', type: 'userMessage', content: [{type: 'text', text: 'Check Clock'}]},
  ]}]}, native: {}, historyComplete: true});
  const nativeSnapshot = structuredClone(session.blocks);
  const chat = chatPresentation(session.blocks);
  assert.equal(chat.length, 1);
  assert.equal(chat[0].requestStopped, true);
  assert.equal(chat[0].text, 'Check Clock');
  assert.equal(chat[0].id, session.blocks[0].id);
  assert.deepEqual(session.blocks, nativeSnapshot);
  assert.equal(session.blocks.length, 2);
});

test('partial answers, tool history and attachments are never folded away', () => {
  for (const payload of [{text: 'Found Clock'}, {activity: [{id: 'tool'}]}, {attachments: ['image']},
    {parts: [{id: 'turn/reply', text: '', active: false, replyState: {phase: 'interrupted', code: 'TURN_INTERRUPTED'}}]}]) {
    const blocks = [request, {...reply, ...payload}];
    assert.deepEqual(chatPresentation(blocks), blocks);
  }
});

test('missing, unrelated or intervening requests retain a visible interruption', () => {
  for (const blocks of [[reply], [{...request, turnId: 'other'}, reply], [request, {...reply, id: 'partial', text: 'Checking'}, reply]]) {
    assert.deepEqual(chatPresentation(blocks), blocks);
  }
});

test('active, failed, completed and inconsistent states are not treated as empty interruptions', () => {
  for (const patch of [{active: true}, {status: 'failed'}, {status: 'completed'}, {status: 'running'}, {status: 'waiting'}]) {
    const blocks = [request, {...reply, ...patch}];
    assert.deepEqual(chatPresentation(blocks), blocks);
  }
  const mismatched = [{...request, status: 'completed'}, reply];
  assert.deepEqual(chatPresentation(mismatched), mismatched);
});

test('presentation does not persist a stopped caption when later native history supplies output', () => {
  const input = [request, reply];
  assert.equal(chatPresentation(input)[0].requestStopped, true);
  const refreshed = [request, {...reply, text: 'Partial response recovered'}];
  const chat = chatPresentation(refreshed);
  assert.equal(chat.length, 2);
  assert.equal(chat[0].requestStopped, undefined);
  assert.deepEqual(input, [request, reply]);
});

test('a reply stopped while thinking keeps what it thought instead of folding into its request', () => {
  const session = projectSession({thread: {id: 'clock', turns: [{id: 'turn', status: 'interrupted', items: [
    {id: 'u', type: 'userMessage', content: [{type: 'text', text: 'Check Clock'}]},
    {id: 'r', type: 'reasoning', summary: ['Looking for the Clock app'], content: []},
  ]}]}, native: {}, historyComplete: true});
  const chat = chatPresentation(session.blocks);
  assert.equal(chat.length, 2);
  assert.equal(chat[0].requestStopped, undefined);
  assert.equal(chat[1].status, 'stopped');
  assert.equal(chat[1].thinking.text, 'Looking for the Clock app');
});

test('an unconfirmed send shows its message without a failure row or a waiting reply; a refused one keeps its error', () => {
  const base = {threadId: 'thread', text: 'Still there?', action: 'sendMessage', startedAt: 1, baselineBlockIds: [], baselineTurnIds: [], state: 'failed', errorKey: 'replyFailed', error: 'Binder died'};
  const unconfirmed = chatPresentation([], [{...base, requestId: 'unconfirmed', deliveryUnconfirmed: true}]);
  assert.deepEqual(unconfirmed.map(block => [block.role, block.text]), [['user', 'Still there?']]);
  const refused = chatPresentation([], [{...base, requestId: 'refused'}]);
  assert.deepEqual(refused.map(block => block.role), ['user', 'assistant']);
  assert.equal(refused[1].responseError, 'Binder died');
  // Checking again shows the reply as pending, as for any send in flight.
  const checking = chatPresentation([], [{...base, requestId: 'checking', state: 'sending', deliveryUnconfirmed: undefined}]);
  assert.equal(checking[1].responsePending, true);
});

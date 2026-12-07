import test from 'node:test';
import assert from 'node:assert/strict';
import {acceptOptimisticReceipt, beginOptimisticSubmission, reconcileOptimisticSubmission, recoverQueuedSubmission, FIRST_RESPONSE_TIMEOUT_MS} from './optimisticChat.ts';
import {projectSession} from './session.ts';
import {chatPresentation} from './chatPresentation.ts';
import {mainReply, replyItems} from './mainReplyFixtures.mjs';

const prompt = 'Check the screen';
const user = (id = 'u', text = prompt) => ({id, type: 'userMessage', content: [{type: 'text', text}]});
const reply = (text = 'Hello') => ({id: 'a', type: 'agentMessage', text});
const session = (turns = [], extra = {}) => projectSession({thread: {id: 't', turns}, ...extra});
const turn = (items = [], status = 'inProgress', id = 'turn') => ({id, status, items});
const begin = (view = session(), extra = {}) => beginOptimisticSubmission({threadId: 't', requestId: 'r', text: prompt, action: 'sendMessage', ...extra}, view, 100);
const visible = (view, request) => chatPresentation(view.blocks, [request]);

test('queued menu handoff shows only the utterance and reconciles with its native user message', () => {
  const utterance = 'BUILD A MENU APP FOR ME';
  const queued = session([], {task: {id: '123', state: 'queued', published: true}, request: {prompt: utterance}});
  const request = recoverQueuedSubmission(queued, [], 100);
  assert.equal(visible(queued, request).find(block => block.role === 'user').text, utterance);
  assert.equal(visible(queued, begin(queued, {text: utterance}))[0].text, utterance);

  const running = session([turn([user('u', utterance)])], {
    task: {id: '123', state: 'running', published: true}, runtime: {turnId: 'turn'},
  });
  const reconciled = reconcileOptimisticSubmission(request, running, 200);
  assert.equal(reconciled.userBlockId, 'turn/u');
  assert.deepEqual(visible(running, reconciled).filter(block => block.role === 'user').map(block => block.text), [utterance]);
});

test('both rows exist before any gateway result and keep their keys through every native stage', () => {
  let request = begin();
  const keys = visible(session(), request).map(block => block.id);
  assert.deepEqual(visible(session(), request).map(block => [block.role, block.text, block.responsePending]), [
    ['user', prompt, undefined], ['assistant', '', true],
  ]);
  for (const view of [session(), session([turn()]), session([turn([user()])]),
    session([turn([user(), reply('H')])]), session([turn([user(), reply()], 'completed')])]) {
    request = reconcileOptimisticSubmission(request, view, 200);
    assert.deepEqual(visible(view, request).map(block => block.id), keys);
    assert.equal(visible(view, request).length, 2);
  }
  assert.equal(request.state, 'settled');
});

test('a tool event stops the initial loading state even before answer text', () => {
  const view = session([turn([user(), {id: 'tool', type: 'commandExecution', command: 'date', status: 'inProgress'}])]);
  const request = reconcileOptimisticSubmission(begin(), view, 200);
  const block = visible(view, request)[1];
  assert.equal(block.responsePending, false);
  assert.equal(block.activity.length, 1);
  assert.equal(request.state, 'settled');
});

test('the original deadline survives repeated queue polls and late output recovers in place', () => {
  let request = {...begin(), state: 'accepted', taskId: 'task'};
  const queued = session([], {task: {id: 'task', state: 'queued', published: true}, request: {prompt}});
  request = reconcileOptimisticSubmission(request, queued, 100 + FIRST_RESPONSE_TIMEOUT_MS - 1);
  assert.equal(visible(queued, request)[1].responsePending, true);
  request = reconcileOptimisticSubmission(request, queued, 100 + FIRST_RESPONSE_TIMEOUT_MS);
  const timedOut = visible(queued, request)[1];
  assert.equal(timedOut.responsePending, false);
  assert.equal(timedOut.responseErrorKey, 'replyTimeout');
  const streamed = session([turn([user(), reply()])]);
  request = reconcileOptimisticSubmission(request, streamed, 90_000);
  assert.equal(visible(streamed, request)[1].id, timedOut.id);
  assert.equal(visible(streamed, request)[1].responseErrorKey, undefined);
  assert.equal(visible(streamed, request)[1].text, 'Hello');
});

test('only the matching broker task fails a pending request; auth failures are terminal too', () => {
  const request = {...begin(), state: 'accepted', taskId: 'current'};
  const oldFailure = session([], {task: {id: 'old', state: 'failed', message: 'Old failure'}});
  assert.equal(reconcileOptimisticSubmission(request, oldFailure, 200).state, 'accepted');
  for (const state of ['failed', 'needs_user']) {
    const failed = session([], {task: {id: 'current', state, message: 'Check the connection'}, request: {prompt}});
    const block = visible(failed, reconcileOptimisticSubmission(request, failed, 200))[1];
    assert.equal(block.responsePending, false);
    assert.equal(block.responseError, 'Check the connection');
    assert.equal(block.status, 'failed');
  }
});

test('a coded broker failure reaches the reply row with its code, so it is shown localized (BUG-0057)', () => {
  const request = {...begin(), state: 'accepted', taskId: 'current'};
  const failed = session([], {task: {id: 'current', state: 'failed', message: 'This turn failed. Please retry.', messageCode: 'TURN_FAILED'}, request: {prompt}});
  assert.equal(failed.taskFailure.messageCode, 'TURN_FAILED');
  const block = visible(failed, reconcileOptimisticSubmission(request, failed, 200))[1];
  assert.equal(block.responseError, 'This turn failed. Please retry.');
  assert.equal(block.responseErrorCode, 'TURN_FAILED');
});

test('completed empty native output cannot leave a spinner', () => {
  const view = session([turn([user()], 'completed')]);
  const request = reconcileOptimisticSubmission(begin(), view, 200);
  assert.equal(visible(view, request)[1].responseErrorKey, 'replyFailed');
  assert.equal(visible(view, request)[1].responsePending, false);
});

test('an installed menu app card settles a reply even when there is no visible answer text', () => {
  const packageName = `org.agentos.generated.menu.m${'01'.repeat(16)}`;
  const receipt = {...reply(`taku-menu-app:${packageName}`), phase: 'final_answer'};
  const view = session([turn([user(), receipt], 'completed')]);
  const submission = reconcileOptimisticSubmission(begin(), view, 200);
  const card = visible(view, submission)[1];
  assert.equal(card.parts[0].menuAppPackage, packageName);
  assert.equal(card.responsePending, false);
  assert.equal(card.responseErrorKey, undefined);
});

test('repeated prompt matches only records after the submission baseline', () => {
  const old = turn([user('old'), reply('Earlier answer')], 'completed', 'old-turn');
  const before = session([old]);
  let request = begin(before);
  request = reconcileOptimisticSubmission(request, before, 200);
  assert.equal(request.userBlockId, undefined);
  const next = session([old, turn([user(), reply()])]);
  request = reconcileOptimisticSubmission(request, next, 300);
  assert.equal(request.userBlockId, 'turn/u');
  assert.equal(visible(next, request).length, 4);
  assert.equal(visible(next, request)[0].id, 'old-turn/old');
});

test('steering binds its new segment without replacing the earlier answer in the same turn', () => {
  const before = session([turn([user('u0', 'Original'), reply('Earlier answer')])]);
  const request = begin(before, {action: 'steer', expectedTurnId: 'turn'});
  const next = session([turn([user('u0', 'Original'), reply('Earlier answer'), user(), {id: 'a2', type: 'agentMessage', text: 'Follow-up'}])]);
  const result = visible(next, reconcileOptimisticSubmission(request, next, 200));
  assert.equal(result.length, 4);
  assert.equal(result[1].text, 'Earlier answer');
  assert.equal(result[3].id, 'optimistic/r/assistant');
  assert.equal(result[3].text, 'Follow-up');
});

test('a steer queued as the next task binds its new turn and no longer blocks the next send', () => {
  const earlier = turn([user('old-user', 'Earlier'), reply('Earlier answer')], 'completed', 'old-turn');
  const before = session([earlier]);
  const original = begin(before, {action: 'steer', expectedTurnId: 'old-turn'});
  const accepted = acceptOptimisticReceipt(original, {taskId: '123', result: {queuedAfterTurn: true}});
  assert.equal(accepted.action, 'sendMessage');
  assert.equal(accepted.expectedTurnId, undefined);
  const next = session([earlier, turn([user('new-user'), reply('Finished')], 'completed', 'new-turn')],
    {task: {id: '123', state: 'completed', published: true}, runtime: {turnId: 'new-turn'}});
  const reconciled = reconcileOptimisticSubmission(accepted, next, 200);
  assert.equal(reconciled.userBlockId, 'new-turn/new-user');
  assert.equal(reconciled.state, 'settled');
  assert.equal(visible(next, reconciled).at(-1).text, 'Finished');
});

test('a direct steer never binds a same-text message from an unrelated new turn', () => {
  const earlier = turn([user('old-user', 'Earlier'), reply('Earlier answer')], 'completed', 'old-turn');
  const original = begin(session([earlier]), {action: 'steer', expectedTurnId: 'old-turn'});
  const accepted = acceptOptimisticReceipt(original, {result: {turnId: 'old-turn'}});
  const next = session([earlier, turn([user('unrelated'), reply('Other reply')], 'completed', 'new-turn')]);
  assert.equal(reconcileOptimisticSubmission(accepted, next, 200).userBlockId, undefined);
});

test('legacy unconfirmed delivery cannot claim unrelated historical records before its receipt', () => {
  const request = {...begin(), correlationPending: true, state: 'failed'};
  const history = session([turn([user(), reply()], 'completed', 'old')]);
  const unconfirmed = reconcileOptimisticSubmission(request, history, 200);
  assert.equal(unconfirmed.userBlockId, undefined);
  assert.equal(unconfirmed.assistantBlockId, undefined);
  assert.equal(unconfirmed.state, 'failed');
  const confirmed = session([turn([user(), reply()], 'completed', 'old')],
    {task: {id: 'task', state: 'completed'}, runtime: {turnId: 'old'}});
  assert.equal(reconcileOptimisticSubmission({...request, taskId: 'task'}, confirmed, 300).state, 'settled');
});

test('definitively unsent rows never steal the native response of a later same-text request', () => {
  const failed = {...begin(), state: 'failed', nonDeliverable: true};
  const next = session([turn([user(), reply()])]);
  assert.equal(reconcileOptimisticSubmission(failed, next, 200), failed);
  const sent = reconcileOptimisticSubmission(begin(session(), {requestId: 'r2'}), next, 200);
  const blocks = chatPresentation(next.blocks, [failed, sent]);
  assert.equal(blocks.length, 4);
  assert.deepEqual(blocks.map(block => block.id), ['optimistic/r/user', 'optimistic/r/assistant', 'optimistic/r2/user', 'optimistic/r2/assistant']);
  assert.equal(blocks.find(block => block.id === 'optimistic/r2/assistant').text, 'Hello');
  assert.equal(blocks.find(block => block.id === 'optimistic/r/assistant').responseErrorKey, 'replyFailed');
  const retry = reconcileOptimisticSubmission({...failed, state: 'sending'}, next, 60_100);
  assert.equal(retry.state, 'timedOut');
  assert.equal(retry.userBlockId, undefined);
});

test('queue restoration is deduplicated against pending receipts and stale completed tasks', () => {
  const queued = session([], {task: {id: 'task', state: 'queued', published: true}, request: {prompt}});
  const recovered = recoverQueuedSubmission(queued, [], 100);
  assert.equal(recovered.text, prompt);
  assert.equal(recovered.taskId, 'task');
  assert.equal(recoverQueuedSubmission(queued, [recovered], 200), null);
  assert.equal(recoverQueuedSubmission(queued, [{...begin(), state: 'failed'}], 200), null);
  const stale = session([turn([user(), reply()], 'completed')], {task: {id: 'task', state: 'queued', published: true}, request: {prompt}, runtime: {turnId: 'turn'}});
  assert.equal(recoverQueuedSubmission(stale, [], 200), null);
});

test('an active empty native response recovered after reopening also has a bounded wait', () => {
  const view = session([turn([user()])]);
  const recovered = recoverQueuedSubmission(view, [], 100);
  assert.equal(visible(view, recovered).length, 2);
  assert.equal(recoverQueuedSubmission(view, [recovered], 200), null);
  assert.equal(reconcileOptimisticSubmission(recovered, view, 60_100).state, 'timedOut');
});

test('a temporarily empty broker resnapshot never relabels a successful answer as stopped', () => {
  const completed = session([turn([user(), reply()], 'completed')]);
  const request = reconcileOptimisticSubmission(begin(), completed, 200);
  const empty = session();
  const result = visible(empty, reconcileOptimisticSubmission(request, empty, 300));
  assert.equal(result.some(block => block.requestStopped), false);
  assert.equal(result.length, 0);
});


test('native card-only replies settle optimistic loading without losing the card', () => {
  const request = {version: 2, key: 'weather', mode: 'card', title: '', summary: '', actions: [], blocks: [
    {id: 'temperature', kind: 'text', title: '', text: '23°C', value: {type: 'text', value: null}, image: '', url: '', items: [], config: {}},
  ]};
  for (const status of ['inProgress', 'completed']) {
    const view = session([turn([user(), {id: 'card', type: 'dynamicToolCall', tool: 'taku_phone__with_state_card',
      status: 'completed', arguments: request}], status)]);
    assert.equal(view.blocks.at(-1).parts[0].card.request.key, 'weather');
    const submission = reconcileOptimisticSubmission(begin(), view, 200);
    assert.equal(submission.state, 'settled');
    assert.equal(visible(view, submission).at(-1).responsePending, false);
    assert.equal(visible(view, submission).at(-1).parts[0].card.request.key, 'weather');
  }
});

test('a primary prefix or explicit primary failure settles loading without ordinary text or a fake Matter', () => {
  for (const phase of ['streaming', 'failed', 'interrupted']) {
    const reply = mainReply('t', `primary-${phase}`, 1, phase, {readableText: ''});
    if (phase !== 'streaming') reply.card = null;
    const view = session([{...turn([user(), ...replyItems(reply)]), mainReplies: {[reply.id]: reply}}]);
    const submission = reconcileOptimisticSubmission(begin(), view, 200);
    assert.equal(submission.state, 'settled');
    assert.equal(visible(view, submission).at(-1).responsePending, false);
    const part = visible(view, submission).at(-1).parts[0];
    assert.equal(part.replyState.phase, phase);
    assert.equal(part.card?.kind, phase === 'streaming' ? 'primary' : undefined);
  }
});

test('steering while an earlier segment switches to reply-anchor never splices the steer above the earlier reply', () => {
  const tool = {id: 'tool1', type: 'commandExecution', command: 'ls', status: 'completed'};
  const before = session([turn([user('u0', 'Original'), tool])]);
  let first = reconcileOptimisticSubmission(begin(session(), {requestId: 'r0', text: 'Original'}), before, 150);
  let steer = begin(before, {requestId: 'r1', text: 'Steer follow-up', action: 'steer', expectedTurnId: 'turn'});

  const primary0 = mainReply('t', 'primary-0', 1, 'streaming', {readableText: 'First answer'});
  const midStream = session([{...turn([user('u0', 'Original'), tool, ...replyItems(primary0)]), mainReplies: {[primary0.id]: primary0}}]);

  first = reconcileOptimisticSubmission(first, midStream, 200);
  steer = reconcileOptimisticSubmission(steer, midStream, 200);
  assert.equal(first.assistantBlockId, 'turn/reply-anchor/0');
  assert.equal(steer.assistantBlockId, undefined);

  const midBlocks = chatPresentation(midStream.blocks, [first, steer]);
  assert.deepEqual(midBlocks.map(b => [b.role, b.id, b.text]), [
    ['user', 'optimistic/r0/user', 'Original'],
    ['assistant', 'optimistic/r0/assistant', 'First answer'],
    ['user', 'optimistic/r1/user', 'Steer follow-up'],
    ['assistant', 'optimistic/r1/assistant', ''],
  ]);
});

test('an unanswered earlier segment never steals the assistant reply belonging to a subsequent steered user message', () => {
  const before = session();
  const withFirst = session([turn([user('u0', 'First')])]);
  let second = begin(withFirst, {requestId: 'r1', text: 'Second', action: 'steer', expectedTurnId: 'turn'});

  // Simulate u0 having no assistant output before u1 arrived (e.g. recovered/reconnected turn history)
  const afterSteer = session([turn([user('u0', 'First'), user('u1', 'Second'), {id: 'a1', type: 'agentMessage', text: 'Second reply'}])]);
  let freshFirst = beginOptimisticSubmission({threadId: 't', requestId: 'r0-fresh', text: 'First', action: 'sendMessage'}, before, 100);
  freshFirst = reconcileOptimisticSubmission(freshFirst, afterSteer, 200);
  second = reconcileOptimisticSubmission(second, afterSteer, 200);

  assert.equal(freshFirst.assistantBlockId, undefined);
  assert.equal(second.assistantBlockId, 'turn/after/u1');
});

test('a model that is thinking has answered: a long thought never reads as an unanswered request', () => {
  const thought = {id: 'r', type: 'reasoning', summary: [], content: [], _streamCompleted: false, startedAtMs: 5000};
  const thinkingView = session([turn([user(), thought])], {native: {activeTurnId: 'turn'}});
  const keys = visible(session(), begin()).map(block => block.id);
  // Before the first reasoning record, a silent minute is still a timeout.
  const silent = session([turn([user()])], {native: {activeTurnId: 'turn'}});
  assert.equal(reconcileOptimisticSubmission(begin(), silent, 100 + FIRST_RESPONSE_TIMEOUT_MS).state, 'timedOut');
  let request = reconcileOptimisticSubmission(begin(), thinkingView, 200);
  assert.equal(request.state, 'settled');
  request = reconcileOptimisticSubmission(request, thinkingView, 100 + FIRST_RESPONSE_TIMEOUT_MS * 3);
  assert.equal(request.state, 'settled');
  const rows = visible(thinkingView, request);
  assert.deepEqual(rows.map(block => block.id), keys, 'the rows keep their keys while the model thinks');
  assert.equal(rows[1].responsePending, false);
  assert.equal(rows[1].responseErrorKey, undefined);
  assert.equal(rows[1].thinking.active, true);
  assert.equal(rows[1].status, 'running');
  // A reply that already thinks is not a queued request waiting to be recovered.
  assert.equal(recoverQueuedSubmission(thinkingView, [], 300), null);
});

test('an unconfirmed send loses that mark once a receipt or the native record settles it', () => {
  const pending = {threadId: 'thread', requestId: 'r', text: 'Hi', action: 'sendMessage', startedAt: 1, baselineBlockIds: [], baselineTurnIds: [], state: 'failed', deliveryUnconfirmed: true};
  assert.equal(acceptOptimisticReceipt(pending, {threadId: 'thread', requestId: 'r', state: 'queued', taskId: '7'}).deliveryUnconfirmed, undefined);
  const answered = reconcileOptimisticSubmission(pending, {id: 'thread', blocks: [
    {id: 'u', turnId: 't', role: 'user', text: 'Hi', attachments: [], activity: [], status: 'completed', active: false},
    {id: 'a', turnId: 't', role: 'assistant', text: 'Hello', attachments: [], activity: [], status: 'completed', active: false},
  ], turnIds: ['t']});
  assert.equal(answered.state, 'settled');
  assert.equal(answered.deliveryUnconfirmed, undefined);
});

test('a follow-up queued behind a running agy/T3 turn shows as Queued, never times out while waiting, then binds its own turn', () => {
  const running = turn([user('first-user', 'First request'), reply('Working on it')], 'inProgress', 'first-turn');
  const during = session([running], {native: {activeTurnId: 'first-turn'}});
  const followUp = 'Also set it to start at boot';
  const steer = beginOptimisticSubmission({threadId: 't', requestId: 'r2', text: followUp, action: 'steer', expectedTurnId: 'first-turn'}, during, 100);
  const queued = acceptOptimisticReceipt(steer, {state: 'accepted', taskId: '124', result: {queuedAfterTurn: true}});
  assert.equal(queued.queued, true);
  assert.equal(queued.action, 'sendMessage');

  // Shown at once: the user's message marked Queued, no second "thinking" reply under it.
  const rows = chatPresentation(during.blocks, [queued]);
  assert.deepEqual(rows.slice(-2).map(row => [row.role, row.text, row.queued]), [['assistant', 'Working on it', undefined], ['user', followUp, true]]);

  // The first turn keeps running for minutes: still Queued, not "no reply".
  const later = reconcileOptimisticSubmission(queued, during, 100 + FIRST_RESPONSE_TIMEOUT_MS * 5);
  assert.equal(later.state, 'accepted');
  assert.equal(later.errorKey, undefined);

  // A new turn of something else (here the first turn's continuation under a new id) is not claimed.
  const other = session([running, turn([reply('Another reply')], 'inProgress', 'other-turn')], {native: {activeTurnId: 'other-turn'}});
  const unclaimed = reconcileOptimisticSubmission(queued, other, 200);
  assert.equal(unclaimed.turnId, undefined);
  assert.equal(unclaimed.state, 'accepted');

  // Its own turn starts: bound to its native message, and the wait for an answer starts now.
  const started = session([turn([user('first-user', 'First request'), reply('Done')], 'completed', 'first-turn'),
    turn([user('follow-user', followUp)], 'inProgress', 'follow-turn')], {native: {activeTurnId: 'follow-turn'}});
  const startAt = 100 + FIRST_RESPONSE_TIMEOUT_MS * 6;
  const bound = reconcileOptimisticSubmission(queued, started, startAt);
  assert.equal(bound.userBlockId, 'follow-turn/follow-user');
  assert.equal(bound.startedAt, startAt);
  const boundRows = chatPresentation(started.blocks, [bound]);
  assert.equal(boundRows.filter(row => row.role === 'user' && row.text === followUp).length, 1, 'one bubble, never a duplicate');
  assert.equal(boundRows.some(row => row.queued), false, 'no longer Queued once it runs');
  assert.equal(boundRows.at(-1).responsePending, true, 'now its reply is awaited');
  assert.equal(reconcileOptimisticSubmission(bound, started, startAt + FIRST_RESPONSE_TIMEOUT_MS - 1).state, 'accepted');
});

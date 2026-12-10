import test from 'node:test';
import assert from 'node:assert/strict';
import {acceptOptimisticReceipt, beginOptimisticSubmission, carriedByRunningTurn, reconcileOptimisticSubmission, FIRST_RESPONSE_TIMEOUT_MS} from './optimisticChat.ts';
import {projectSession} from './session.ts';
import {chatPresentation, steerNote} from './chatPresentation.ts';
import {textFor} from '../i18n/index.ts';

// Live steer while a turn runs: the receipt says how the message reached the running turn (steerMode), the
// chat shows it at once with a quiet, honest note, and several steers can follow each other.
const user = (id, text) => ({id, type: 'userMessage', content: [{type: 'text', text}]});
const reply = (id, text) => ({id, type: 'agentMessage', text});
const turn = (items, status = 'inProgress', id = 'turn-a') => ({id, status, items});
const session = (turns, extra = {}) => projectSession({thread: {id: 't', turns}, ...extra});
const steer = (requestId, text, view) => beginOptimisticSubmission({threadId: 't', requestId, text, action: 'steer', expectedTurnId: 'turn-a'}, view, 100);
const running = session([turn([user('u0', 'Plan my trip'), reply('a0', 'Looking at flights')])]);

test('Codex live steer: guiding note while the running turn takes it, settled by the reply after it', () => {
  const accepted = acceptOptimisticReceipt(steer('r1', 'Only direct flights', running), {state: 'accepted', result: {turnId: 'turn-a', steerMode: 'live'}});
  assert.equal(accepted.steerMode, 'live');
  assert.equal(accepted.action, 'steer');
  assert.equal(accepted.queued, undefined);
  assert.equal(carriedByRunningTurn(accepted), true, 'a live steer never holds the next message back');
  const rows = chatPresentation(running.blocks, [accepted]);
  const mine = rows.find(row => row.role === 'user' && row.text === 'Only direct flights');
  assert.equal(steerNote(mine), 'messageGuiding');
  const taken = session([turn([user('u0', 'Plan my trip'), reply('a0', 'Looking at flights'), user('u1', 'Only direct flights'), reply('a1', 'Direct only, then')])]);
  const settled = reconcileOptimisticSubmission(accepted, taken, 200);
  assert.equal(settled.state, 'settled');
  assert.equal(steerNote(chatPresentation(taken.blocks, [settled]).find(row => row.text === 'Only direct flights')), null, 'the note goes once answered');
});

test('agy boundary steer: shown at once as guiding (switches at the next safe step), never timed out while it waits', () => {
  const accepted = acceptOptimisticReceipt(steer('r2', 'Use the blue one', running),
    {state: 'accepted', taskId: '124', result: {queuedAfterTurn: true, steerMode: 'boundary', waitingFor: ['Edit notes.md']}});
  assert.equal(accepted.steerMode, 'boundary');
  assert.equal(accepted.queued, true);
  assert.equal(accepted.action, 'sendMessage');
  assert.equal(carriedByRunningTurn(accepted), true);
  const row = chatPresentation(running.blocks, [accepted]).at(-1);
  assert.deepEqual([row.role, row.text, steerNote(row)], ['user', 'Use the blue one', 'messageGuidingNext']);
  assert.equal(reconcileOptimisticSubmission(accepted, running, 100 + FIRST_RESPONSE_TIMEOUT_MS * 3).state, 'accepted', 'a write in flight may take a while: no "no reply"');
});

test('T3 queue fallback says so honestly, with its reason', () => {
  const accepted = acceptOptimisticReceipt(steer('r3', 'Also check hotels', running),
    {state: 'accepted', taskId: '125', result: {queuedAfterTurn: true, steerMode: 'queued', steerFallbackReason: 'RUNTIME_NO_MIDTURN_INPUT'}});
  assert.equal(accepted.steerMode, 'queued');
  assert.equal(accepted.steerFallbackReason, 'RUNTIME_NO_MIDTURN_INPUT');
  assert.equal(steerNote(chatPresentation(running.blocks, [accepted]).at(-1)), 'messageQueuedNoMidTurn');
  // An older Assistant without steerMode: always the plain queued note, never "guiding".
  const legacy = acceptOptimisticReceipt(steer('r4', 'And trains', running), {state: 'accepted', taskId: '126', result: {queuedAfterTurn: true}});
  assert.equal(legacy.steerMode, 'queued');
  assert.equal(steerNote(chatPresentation(running.blocks, [legacy]).at(-1)), 'messageQueued');
  // A receipt claiming "live" for a published task is not believed: it waits for its own turn.
  const odd = acceptOptimisticReceipt(steer('r5', 'x', running), {state: 'accepted', taskId: '127', result: {queuedAfterTurn: true, steerMode: 'live'}});
  assert.equal(odd.steerMode, 'queued');
});

test('turn ended as the steer arrived: a normal new turn, no note once it starts, settled by its reply', () => {
  const accepted = acceptOptimisticReceipt(steer('r6', 'One more thing', running),
    {state: 'accepted', taskId: '128', result: {queuedAfterTurn: true, steerMode: 'newTurn', steerFallbackReason: 'TURN_ENDED'}});
  assert.equal(accepted.steerMode, 'newTurn');
  const next = session([turn([user('u0', 'Plan my trip'), reply('a0', 'Done')], 'completed'), turn([user('n', 'One more thing'), reply('nr', 'Sure')], 'completed', 'turn-b')],
    {task: {id: '128', state: 'completed', published: true}, runtime: {turnId: 'turn-b'}});
  const settled = reconcileOptimisticSubmission(accepted, next, 200);
  assert.equal(settled.userBlockId, 'turn-b/n');
  assert.equal(settled.state, 'settled');
});

test('consecutive steers: each accepted one leaves the composer free; folded ones settle by the shared reply', () => {
  const first = acceptOptimisticReceipt(steer('s1', 'first', running), {state: 'accepted', taskId: '200', result: {queuedAfterTurn: true, steerMode: 'boundary'}});
  const second = acceptOptimisticReceipt(steer('s2', 'second', running), {state: 'accepted', taskId: '201', result: {queuedAfterTurn: true, steerMode: 'boundary'}});
  assert.ok([first, second].every(carriedByRunningTurn), 'neither blocks the next send ("awaiting its native record")');
  const sending = steer('s3', 'third', running);
  assert.equal(carriedByRunningTurn(sending), false, 'a send still in flight is the one thing that waits (one IPC round trip)');
  const rows = chatPresentation(running.blocks, [first, second]);
  assert.deepEqual(rows.filter(row => row.role === 'user').map(row => row.text), ['Plan my trip', 'first', 'second'], 'shown in FIFO order');
  // The broker folds both into one continuation turn: two user messages, one reply after the last.
  const folded = session([
    turn([user('u0', 'Plan my trip'), reply('a0', 'Looking at flights')], 'completed'),
    turn([user('f1', 'first'), user('f2', 'second'), reply('fr', 'Got both')], 'completed', 'turn-b'),
  ]);
  const a = reconcileOptimisticSubmission(first, folded, 300), b = reconcileOptimisticSubmission(second, folded, 300);
  assert.equal(a.userBlockId, 'turn-b/f1');
  assert.equal(b.userBlockId, 'turn-b/f2');
  assert.equal(a.state, 'settled', 'the first is answered by the reply after the second, not failed or timed out');
  assert.equal(b.state, 'settled');
  const shown = chatPresentation(folded.blocks, [a, b]);
  assert.deepEqual(shown.map(row => [row.role, row.text]).slice(-3), [['user', 'first'], ['user', 'second'], ['assistant', 'Got both']], 'one reply, no duplicate rows');
});

test('every steer note has both languages', () => {
  for (const key of ['messageGuiding', 'messageGuidingNext', 'messageQueued', 'messageQueuedNoMidTurn']) {
    assert.ok(textFor('en')(key) && textFor('en')(key) !== key, key);
    assert.ok(textFor('zh')(key) && textFor('zh')(key) !== textFor('en')(key), key);
  }
  assert.equal(textFor('en')('messageGuiding'), 'Guiding current reply');
  assert.equal(textFor('zh')('messageGuiding'), '正在引导当前回复');
});

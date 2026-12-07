import test from 'node:test';
import assert from 'node:assert/strict';
import {
  applyTaskState, emptyTaskBoard, pinnedTaskEnters, pinnedTasks, pollDelay, retainTasks, roundTasks, sessionTaskState,
  taskState, IDLE_POLL_MS, LIVE_POLL_MS, SWEEP_EVERY,
} from './taskStatus.ts';
const ask = (threadId, key = 'q-1', options = ['Card', 'Wallet']) => ({key, method: 'phone/askUser',
  params: {threadId, turnId: 'turn-1', arguments: {question: 'Which payment method comes first?', options}}});
const read = (threadId, native = {}, task) => ({thread: {id: threadId}, statusOnly: true,
  native: {ready: true, requests: [], unsupportedRequestCount: 0, ...native}, ...(task ? {task} : {})});

test('a status-only read becomes Needs you, In progress, Done or Didn’t finish', () => {
  assert.equal(taskState(read('build', {activeTurnId: 'turn-1', requests: [ask('build')]}), 'build').status, 'needsYou');
  assert.equal(taskState(read('build', {activeTurnId: 'turn-1'}), 'build').status, 'inProgress');
  assert.equal(taskState(read('build', {}, {id: '7', state: 'queued', published: true}), 'build').status, 'inProgress');
  assert.equal(taskState(read('build', {}, {id: '7', state: 'completed', published: true}), 'build').status, 'done');
  assert.equal(taskState(read('build'), 'build').status, 'done');
  assert.equal(taskState(read('build', {}, {id: '7', state: 'failed', published: true}), 'build').status, 'failed');
  assert.equal(taskState(read('build', {}, {id: '7', state: 'needs_user', published: true}), 'build').status, 'failed');
});

test('an unpublished or stale task record never reads as work in progress', () => {
  assert.equal(taskState(read('build', {}, {id: '7', state: 'running', published: false}), 'build').status, 'done');
});

test('another thread’s request is not this Task’s question', () => {
  const state = taskState(read('build', {activeTurnId: 'turn-1', requests: [ask('design'), ask('build', 'q-2')]}), 'build');
  assert.deepEqual(state.questions.map(question => question.key), ['q-2']);
});

test('a request the chat cannot draw stops only a Task that is working', () => {
  assert.equal(taskState(read('build', {activeTurnId: 'turn-1', unsupportedRequestCount: 1}), 'build').status, 'needsYou');
  assert.equal(taskState(read('build', {unsupportedRequestCount: 1}), 'build').status, 'done');
});

test('nothing is claimed about a Task while the runtime cannot vouch for it', () => {
  assert.equal(taskState(read('build', {ready: false, activeTurnId: 'turn-1'}), 'build'), null);
  assert.equal(taskState({thread: {id: 'build'}}, 'build'), null);
  assert.equal(taskState(null, 'build'), null);
});

test('the open conversation reports the same state from its session', () => {
  const session = {ready: true, running: true, questions: [], nativeOnlyRequests: 0, taskFailure: null};
  assert.equal(sessionTaskState(session).status, 'inProgress');
  assert.equal(sessionTaskState({...session, questions: [ask('build')]}).status, 'needsYou');
  assert.equal(sessionTaskState({...session, nativeOnlyRequests: 1}).status, 'needsYou');
  assert.equal(sessionTaskState({...session, running: false, nativeOnlyRequests: 1}).status, 'done');
  assert.equal(sessionTaskState({...session, running: false, taskFailure: {taskId: '7'}}).status, 'failed');
  assert.equal(sessionTaskState({...session, running: false}).status, 'done');
  assert.equal(sessionTaskState({...session, ready: false}), null);
});

test('an unchanged read keeps the same board so nothing re-renders', () => {
  const first = applyTaskState(emptyTaskBoard, 'build', taskState(read('build', {activeTurnId: 'turn-1', requests: [ask('build')]}), 'build'));
  const again = applyTaskState(first, 'build', taskState(read('build', {activeTurnId: 'turn-1', requests: [ask('build')]}), 'build'));
  assert.equal(again, first);
  const next = applyTaskState(first, 'build', taskState(read('build', {activeTurnId: 'turn-1', requests: [ask('build', 'q-2')]}), 'build'));
  assert.notEqual(next, first);
  assert.equal(next.states.build.questions[0].key, 'q-2');
});

test('an unknown state forgets the Task instead of keeping its last capsule', () => {
  const board = applyTaskState(emptyTaskBoard, 'build', {status: 'inProgress', questions: []});
  assert.deepEqual(applyTaskState(board, 'build', null).states, {});
  assert.equal(applyTaskState(emptyTaskBoard, 'build', null), emptyTaskBoard);
});

test('the board follows live Tasks closely and only checks in otherwise', () => {
  const live = applyTaskState(emptyTaskBoard, 'build', {status: 'inProgress', questions: []});
  assert.equal(pollDelay(live, ['design', 'build']), LIVE_POLL_MS);
  assert.equal(pollDelay(live, ['design']), IDLE_POLL_MS);
  assert.equal(pollDelay(applyTaskState(emptyTaskBoard, 'build', {status: 'done', questions: []}), ['build']), IDLE_POLL_MS);
});

test('between sweeps a round reads only the Tasks at work', () => {
  const ids = ['design', 'build', 'trip'];
  const live = applyTaskState(applyTaskState(emptyTaskBoard, 'build', {status: 'needsYou', questions: []}), 'trip', {status: 'done', questions: []});
  assert.deepEqual(roundTasks(live, ids, 0), ids, 'the first round reads every followed Task');
  assert.deepEqual(roundTasks(live, ids, 1), ['build']);
  assert.deepEqual(roundTasks(live, ids, SWEEP_EVERY - 1), ['build']);
  assert.deepEqual(roundTasks(live, ids, SWEEP_EVERY), ids);
  const idle = applyTaskState(emptyTaskBoard, 'build', {status: 'done', questions: []});
  assert.deepEqual(roundTasks(idle, ids, 1), ids, 'with nothing at work every round is a sweep');
});

test('a Task that left the list cannot keep a capsule', () => {
  const board = applyTaskState(applyTaskState(emptyTaskBoard, 'build', {status: 'inProgress', questions: []}),
    'gone', {status: 'needsYou', questions: []});
  const kept = retainTasks(board, ['build']);
  assert.deepEqual(Object.keys(kept), ['states']);
  assert.deepEqual(Object.keys(kept.states), ['build']);
  assert.equal(retainTasks(kept, ['build', 'design']), kept);
});

test('every Task at work is pinned in the list’s order, working or waiting; a finished one leaves the main page', () => {
  const rows = [{id: 'design', title: 'Design a website'}, {id: 'trip', title: 'Kyoto travel plan', unread: true},
    {id: 'build', title: 'Work area'}, {id: 'old', title: 'Old', unread: true, working: true}];
  const step = {type: 'webSearch', title: 'Searching a hotel'};
  let board = emptyTaskBoard;
  board = applyTaskState(board, 'design', taskState(read('design', {activeTurnId: 't', step: {...step, tool: 'x'}}), 'design'));
  board = applyTaskState(board, 'build', {status: 'needsYou', questions: [ask('build')]});
  board = applyTaskState(board, 'trip', {status: 'done', questions: []});
  board = applyTaskState(board, 'old', {status: 'failed', questions: []});
  assert.deepEqual(pinnedTasks(rows, board).map(item => [item.thread.id, item.status, item.step?.title, item.step?.tool]),
    [['design', 'inProgress', 'Searching a hotel', 'x'], ['build', 'needsYou', undefined, undefined]],
    'the unread finished Task and the failed one are not pinned; they stay in the drawer');
  // A Task that stops waiting turns in place: its capsule does not jump past the other.
  board = applyTaskState(board, 'build', {status: 'inProgress', questions: []});
  assert.deepEqual(pinnedTasks(rows, board).map(item => [item.thread.id, item.status]), [['design', 'inProgress'], ['build', 'inProgress']]);
  assert.deepEqual(pinnedTasks(rows, emptyTaskBoard), []);
  // A new step from the next read republishes the board; the same step does not.
  const again = applyTaskState(board, 'design', taskState(read('design', {activeTurnId: 't', step: {...step, tool: 'x'}}), 'design'));
  assert.equal(again, board);
  const next = applyTaskState(board, 'design', taskState(read('design', {activeTurnId: 't', step: {type: 'fileChange'}}), 'design'));
  assert.notEqual(next, board);
  assert.deepEqual(next.states.design.step, {type: 'fileChange', tool: '', server: '', namespace: '', title: ''});
  // A finished turn carries no step.
  assert.equal(taskState(read('design', {step}), 'design').step, undefined);
});

test('the main stream carries no Task cards: no card list, no in-place answers, no done cards', async () => {
  const exported = Object.keys(await import('./taskStatus.ts'));
  for (const gone of ['taskCards', 'taskDecision', 'markAnswered', 'liveTasks', 'MAX_CARD_OPTIONS']) {
    assert.ok(!exported.includes(gone), `${gone} is gone`);
  }
  assert.deepEqual(emptyTaskBoard, {states: {}});
  const {readFile} = await import('node:fs/promises');
  const screen = await readFile(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.doesNotMatch(screen, /TaskDoneCard|<TaskCard\b|taskCards|tasks\.answer|openTaskMenu/);
  await assert.rejects(readFile(new URL('../chat/TaskCard.tsx', import.meta.url), 'utf8'), {code: 'ENOENT'});
  // v2.0: a conversation's Tasks (at work, waiting, or recently finished) show as compact capsules under the title.
  assert.match(screen, /<TopTaskStrip\b/);
  assert.match(screen, /stripTasks\(\{/);
});

test('tapping a pinned Task enters its conversation at once, with no Stop / Enter task / Ask Taku card', async () => {
  // From TAKU's page a capsule enters its Task; the conversation already open stays put.
  assert.equal(pinnedTaskEnters('trip', 'taku'), true);
  assert.equal(pinnedTaskEnters('trip', 'trip'), false);
  assert.equal(pinnedTaskEnters('', 'taku'), false);
  // The pinned state carries only what the capsule draws, so a plan update alone does not republish.
  const step = {type: 'reasoning', title: 'Planning each day'};
  const state = taskState(read('trip', {activeTurnId: 't', step, plan: {explanation: 'Why', plan: [{step: 'A', status: 'inProgress'}]}}), 'trip');
  assert.deepEqual(Object.keys(state).sort(), ['questions', 'status', 'step']);
  const board = applyTaskState(emptyTaskBoard, 'trip', state);
  assert.equal(applyTaskState(board, 'trip', taskState(read('trip', {activeTurnId: 't', step, plan: {explanation: 'Other', plan: []}}), 'trip')), board);
  // v2.0: the screen's capsule pulls the Task's run sheet up over the conversation instead of leaving it, and draws
  // no expanded card or its choices.
  const {readFile} = await import('node:fs/promises');
  const screen = await readFile(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(screen, /onOpen=\{task => \{ Keyboard\.dismiss\(\); setOpenRun\(\{task, threadId: props\.draftSessionId\}\); \}\}/);
  assert.match(screen, /<TaskRunSheet\b/);
  assert.doesNotMatch(screen, /TaskExpandedCard|task-expanded|expandedTask|askAboutTask|stopTask/);
  await assert.rejects(readFile(new URL('../chat/TaskExpandedCard.tsx', import.meta.url), 'utf8'), {code: 'ENOENT'});
});

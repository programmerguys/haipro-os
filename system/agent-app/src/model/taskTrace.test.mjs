import test from 'node:test';
import assert from 'node:assert/strict';
import {
  LIVE_TAIL, TurnClock, commandDisplayText, commandProgram, foldSummary, followTurn, formatDuration, hasTrace, initialFold, isFoldOpen,
  reasoningHeading, toggleFold, traceCounts, traceSteps, turnPresentation, visibleSteps,
} from './taskTrace.ts';
import {projectSession} from './session.ts';
import {taskTraceTextFor} from '../i18n/taskTrace.ts';
import {textFor} from '../i18n/index.ts';

const en = taskTraceTextFor('en'), zh = taskTraceTextFor('zh');
const tEn = textFor('en'), tZh = textFor('zh');

/** A Task turn as the runtime records it: reasoning, a progress message, a command, an edit, a search, the answer. */
function turnRoot({status = 'completed', answer = 'All done.', commandStatus = 'completed', times = {}} = {}) {
  return {thread: {id: 'task-1', turns: [{id: 'turn-1', status, ...times, items: [
    {id: 'u1', type: 'userMessage', content: [{type: 'text', text: 'Fix the flaky test'}]},
    {id: 'r1', type: 'reasoning', summary: ['**Reading the test**\n\nIt times out on CI.'], _streamCompleted: true},
    {id: 'p1', type: 'agentMessage', phase: 'commentary', text: 'Checking the logs now.'},
    {id: 'c1', type: 'commandExecution', command: "/bin/bash -lc 'cd app && npm test'", aggregatedOutput: '2 failing', status: commandStatus, exitCode: commandStatus === 'completed' ? 0 : undefined},
    {id: 'f1', type: 'fileChange', status: 'completed', changes: [{path: 'src/app/flaky.test.ts'}, {path: 'src/app/clock.ts'}]},
    {id: 'w1', type: 'webSearch', status: 'completed', query: 'node test timers'},
    ...(answer ? [{id: 'a1', type: 'agentMessage', phase: 'final_answer', text: answer}] : []),
  ]}]}, native: {ready: true, activeTurnId: status === 'inProgress' ? 'turn-1' : ''}};
}
const replyOf = root => projectSession(root).blocks.find(block => block.role === 'assistant');

test('commands read as a person typed them, and their program names the step', () => {
  assert.equal(commandDisplayText("/bin/bash -lc 'git status'"), 'git status');
  assert.equal(commandDisplayText('/bin/zsh -lc "ls -la"'), 'ls -la');
  assert.equal(commandDisplayText("bash -c 'echo '\\''hi'\\'''"), "echo 'hi'");
  assert.equal(commandProgram("/bin/bash -lc 'cd app && npm test'"), 'npm');
  assert.equal(commandProgram('FOO=1 sudo /usr/bin/python3 x.py'), 'python3');
  assert.equal(commandProgram(''), '');
  assert.equal(reasoningHeading('**Reading the test**\n\nbody'), 'Reading the test');
  assert.equal(reasoningHeading('Plain first line\nsecond'), 'Plain first line');
});

test('a Task reply keeps its progress messages and turn times for the trace; the answer is unchanged', () => {
  const block = replyOf(turnRoot({times: {startedAt: 1_765_000_000, completedAt: 1_765_000_024}}));
  assert.equal(block.text, 'All done.');
  assert.deepEqual(block.parts.map(part => part.text), ['All done.']);
  assert.deepEqual(block.notes, [{id: 'turn-1/p1', text: 'Checking the logs now.', after: 0}]);
  assert.equal(block.completedAtMs - block.startedAtMs, 24_000);
  // A reply that wrote no progress message carries no notes field at all, so other readers see the same block.
  const root = turnRoot();
  root.thread.turns[0].items = root.thread.turns[0].items.filter(item => item.id !== 'p1');
  assert.equal('notes' in replyOf(root), false);
  assert.equal('startedAtMs' in replyOf(root), false);
  // Without an answer the last progress message becomes the reply and leaves the trace.
  const noAnswer = replyOf(turnRoot({answer: ''}));
  assert.equal(noAnswer.text, 'Checking the logs now.');
  assert.equal(noAnswer.notes, undefined);
});

test('running: every step in order with T3-style live labels', () => {
  const block = replyOf(turnRoot({status: 'inProgress', answer: '', commandStatus: 'inProgress'}));
  assert.equal(block.active, true);
  const steps = traceSteps(block, en, tEn);
  assert.deepEqual(steps.map(step => [step.kind, step.label, step.status]), [
    ['thinking', 'Reading the test', 'completed'],
    ['note', 'Checking the logs now.', 'completed'],
    ['command', 'Running npm', 'running'],
    ['edit', 'Edited app/flaky.test.ts +1 more', 'completed'],
    ['search', 'Searched “node test timers”', 'completed'],
  ]);
  assert.equal(steps[2].detail, '$ cd app && npm test\n2 failing');
  assert.deepEqual(traceSteps(block, zh, tZh).map(step => step.label).slice(2, 5),
    ['正在运行 npm', '已修改 app/flaky.test.ts 等 2 个文件', '已搜索「node test timers」']);
  assert.ok(hasTrace(block));
});

test('finished: the steps fold into one line, t3code’s “Worked for …”', () => {
  const block = replyOf(turnRoot());
  const counts = traceCounts(block);
  assert.deepEqual(counts, {steps: 5, commands: 1, files: 2, searches: 1});
  assert.equal(foldSummary(block, counts, 24_000, en, 'en'), 'Worked for 24s · 5 steps · 2 files');
  assert.equal(foldSummary(block, counts, 24_000, zh, 'zh'), '已执行 5 步操作 · 2 个文件 · 24秒');
  assert.equal(foldSummary(block, {...counts, files: 0, steps: 8}, 24_000, zh, 'zh'), '已执行 8 步操作 · 24秒');
  assert.equal(foldSummary(block, counts, null, zh, 'zh'), '已执行 5 步操作 · 2 个文件', 'no known time: no time shown');
  assert.equal(foldSummary({status: 'stopped'}, {...counts, files: 0}, 12_000, en, 'en'), 'Stopped after 12s · 5 steps');
  assert.equal(foldSummary({status: 'failed'}, {...counts, files: 0, steps: 1}, 3_000, zh, 'zh'), '未完成 · 1 步操作');
  assert.equal(replyOf(turnRoot()).active, false);
});

test('durations follow t3code’s format', () => {
  assert.equal(formatDuration(850), '850ms');
  assert.equal(formatDuration(3_240), '3.2s');
  assert.equal(formatDuration(59_500), '1m 0s');
  assert.equal(formatDuration(24_000), '24s');
  assert.equal(formatDuration(65_000), '1m 5s');
  assert.equal(formatDuration(3_723_000), '1h 2m 3s');
  assert.equal(formatDuration(65_000, 'zh'), '1分5秒');
  assert.equal(formatDuration(3_600_000, 'zh'), '1小时');
  assert.equal(formatDuration(-5), '1ms');
});

test('the fold: open while running, folded the moment the turn ends, the user’s tap in between', () => {
  let fold = initialFold(true);
  assert.equal(isFoldOpen(fold), true, 'a running turn shows its steps');
  fold = toggleFold(fold);
  assert.equal(isFoldOpen(fold), false, 'the user may fold a running turn');
  fold = toggleFold(fold);
  assert.equal(isFoldOpen(fold), true);
  fold = followTurn(fold, false);
  assert.equal(isFoldOpen(fold), false, 'the answer arrives: the steps fold, whatever was chosen');
  assert.equal(followTurn(fold, false), fold, 'no change, same state (no re-render)');
  fold = toggleFold(fold);
  assert.equal(isFoldOpen(fold), true, 'a tap opens the finished trace for review');
  fold = toggleFold(fold);
  assert.equal(isFoldOpen(fold), false, 'and folds it again');
  assert.equal(isFoldOpen(initialFold(false)), false, 'history opens folded');
  assert.equal(isFoldOpen(followTurn(initialFold(false), true)), true, 'a new run opens');
});

test('a long live trace shows its newest steps behind “N earlier steps”', () => {
  const steps = Array.from({length: 9}, (_, i) => ({id: `s${i}`, kind: 'tool', label: `Step ${i}`, detail: '', status: 'completed'}));
  const live = visibleSteps(steps, true, false);
  assert.equal(live.hidden, 9 - LIVE_TAIL);
  assert.deepEqual(live.shown.map(step => step.id), steps.slice(-LIVE_TAIL).map(step => step.id));
  assert.equal(visibleSteps(steps, true, true).hidden, 0);
  assert.equal(visibleSteps(steps, false, false).shown.length, 9, 'a finished trace, once opened, shows every step');
});

test('turn time: the runtime’s own times win, else the phone’s clock from first seen running', () => {
  const clock = new TurnClock();
  assert.equal(clock.observe({id: 'b', active: false, startedAtMs: 1_000, completedAtMs: 25_000}, 0), 24_000);
  assert.equal(clock.observe({id: 'h', active: false}, 50_000), null, 'history the phone never saw run: no time');
  assert.equal(clock.observe({id: 'l', active: true}, 10_000), 0);
  assert.equal(clock.observe({id: 'l', active: true}, 22_000), 12_000);
  assert.equal(clock.observe({id: 'l', active: false}, 34_000), 24_000);
  assert.equal(clock.observe({id: 'l', active: false}, 99_000), 24_000, 'frozen once ended');
});

test('single chat is untouched: TAKU’s replies are always drawn as Message, only Task replies get the trace', () => {
  const block = replyOf(turnRoot());
  assert.equal(turnPresentation(true, block), 'message');
  assert.equal(turnPresentation(true, {role: 'user'}), 'message');
  assert.equal(turnPresentation(false, {role: 'user'}), 'message');
  assert.equal(turnPresentation(false, block), 'taskTurn');
});

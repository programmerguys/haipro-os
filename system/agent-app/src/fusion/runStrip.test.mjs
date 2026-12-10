// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {parseSnapshot} from './feed.ts';
import {
  ANSWER_ERROR_MS, ANSWER_TIMEOUT_MS, ASK_CLOSED, COLLAPSED_ROWS, EXPANDED_ROWS, NO_ANSWERS, RESULT_WINDOW_MS, STEP_SEGMENTS_MAX,
  allTaskRows, answerBegan, answerPhase, answerSettled, foldRows, needsAction, nextAnswerDeadline, reconcileAnswers, resultAge, resultExpiry, runRows, runSteps,
} from './runStrip.ts';

const REPO = path.resolve(import.meta.dirname, '../../../..');
const FIXTURES = path.join(REPO, 'spec/fusion/fixtures/feed');
const NOW = 1_765_339_500_000;
const MIN = 60_000;

const task = (id, state, extra = {}) => ({
  id, source: 'task', state, title: `title ${id}`, origin: {node: 'local', nodeLabel: '', agent: ''}, threadId: null,
  startedAt: NOW - 10 * MIN, updatedAt: NOW - 5 * MIN, progress: null, needs: null, result: null, ack: false, tracked: false, hidden: false, ...extra,
});
const ask = (askId, options = [{id: 'approve', label: '批准', primary: true}, {id: 'reject', label: '拒绝'}], answerable = true, text = `ask ${askId}`) =>
  ({askId, text, options, answerable});
const ids = rows => rows.map(row => row.id);

test('order: needs you (longest waiting first), running (latest started first), then one recent result', () => {
  const rows = runRows({tasks: [
    task('done-old', 'done', {updatedAt: NOW - 30 * MIN}),
    task('run-early', 'running', {startedAt: NOW - 20 * MIN}),
    task('needs-new', 'needs', {needs: ask('q2'), updatedAt: NOW - 1 * MIN}),
    task('run-late', 'running', {startedAt: NOW - 2 * MIN}),
    task('needs-old', 'needs', {needs: ask('q1'), updatedAt: NOW - 9 * MIN}),
    task('done-new', 'done', {updatedAt: NOW - 2 * MIN}),
    task('stopped', 'stopped', {updatedAt: NOW - 1 * MIN}),
  ]}, NOW);
  assert.deepEqual(ids(rows), ['needs-old', 'needs-new', 'run-late', 'run-early', 'done-new']);
  assert.deepEqual(rows.map(row => row.kind), ['needs', 'needs', 'running', 'running', 'done']);
});

test('a row never moves because another task made progress: the order ignores updatedAt for running tasks', () => {
  const tasks = [task('a', 'running', {startedAt: NOW - 3 * MIN, updatedAt: NOW - 3 * MIN}), task('b', 'running', {startedAt: NOW - 8 * MIN, updatedAt: NOW - 8 * MIN})];
  const before = ids(runRows({tasks}, NOW));
  tasks[1] = {...tasks[1], updatedAt: NOW, progress: {done: 4, total: 5}};
  assert.deepEqual(ids(runRows({tasks}, NOW)), before);
  // A new ask lands under the asks already there, so the button under a finger stays where it is.
  const asks = [task('first', 'needs', {needs: ask('q1'), updatedAt: NOW - 4 * MIN})];
  asks.push(task('second', 'needs', {needs: ask('q2'), updatedAt: NOW}));
  assert.deepEqual(ids(runRows({tasks: asks}, NOW)), ['first', 'second']);
});

test('results: only the latest one, only for an hour; failures count as results; stopped tasks never show', () => {
  const inside = task('ok', 'done', {updatedAt: NOW - RESULT_WINDOW_MS});
  const outside = task('late', 'done', {updatedAt: NOW - RESULT_WINDOW_MS - 1});
  assert.deepEqual(ids(runRows({tasks: [outside, inside]}, NOW)), ['ok']);
  assert.deepEqual(ids(runRows({tasks: [outside]}, NOW)), []);
  const failed = runRows({tasks: [task('ok', 'done', {updatedAt: NOW - 9 * MIN}), task('bad', 'failed', {updatedAt: NOW - 1 * MIN})]}, NOW);
  assert.deepEqual(failed.map(row => [row.id, row.kind, row.endedAt]), [['bad', 'failed', NOW - 1 * MIN]]);
  assert.deepEqual(runRows({tasks: [task('s', 'stopped')]}, NOW), []);
  // A clock that went back must not hide a fresh result.
  assert.deepEqual(ids(runRows({tasks: [task('future', 'done', {updatedAt: NOW + 5 * MIN})]}, NOW)), ['future']);
  assert.equal(resultExpiry(failed), NOW - 1 * MIN + RESULT_WINDOW_MS);
  assert.equal(resultExpiry([]), null);
});

test('empty: no snapshot, no tasks section and no eligible task all give no rows', () => {
  for (const snapshot of [null, undefined, {}, {tasks: []}, {tasks: [task('s', 'stopped')]}]) {
    const rows = runRows(snapshot, NOW);
    assert.deepEqual(rows, []);
    assert.deepEqual(foldRows(rows, false), {rows: [], more: 0, expandable: false});
    assert.deepEqual(foldRows(rows, true), {rows: [], more: 0, expandable: false});
  }
});

test('folding: two rows collapsed, five expanded, the rest as one count; a short strip cannot be expanded', () => {
  const rows = n => runRows({tasks: Array.from({length: n}, (_, i) => task(`t${i}`, 'running', {startedAt: NOW - i * MIN}))}, NOW);
  assert.equal(COLLAPSED_ROWS, 2);
  assert.equal(EXPANDED_ROWS, 5);
  for (const [n, collapsed, expanded, more, expandable] of [[0, 0, 0, 0, false], [1, 1, 1, 0, false], [2, 2, 2, 0, false], [3, 2, 3, 0, true], [5, 2, 5, 0, true], [8, 2, 5, 3, true]]) {
    const shut = foldRows(rows(n), false), open = foldRows(rows(n), true);
    assert.deepEqual([shut.rows.length, shut.more, shut.expandable], [collapsed, 0, expandable], `${n} collapsed`);
    assert.deepEqual([open.rows.length, open.more, open.expandable], [expanded, more, expandable], `${n} expanded`);
  }
  // The collapsed strip is the head of the expanded one: expanding never reorders what was showing.
  assert.deepEqual(ids(foldRows(rows(8), false).rows), ids(foldRows(rows(8), true).rows).slice(0, 2));
});

test('a needs row answers in place only when that is unambiguous; otherwise it opens the conversation', () => {
  const needs = (options, answerable = true) => needsAction(task('n', 'needs', {needs: ask('q', options, answerable)}));
  assert.deepEqual(needs([{id: 'approve', label: '批准', primary: true}, {id: 'reject', label: '拒绝'}]), {kind: 'answer', askId: 'q', optionId: 'approve', label: '批准'});
  assert.deepEqual(needs([{id: 'ok', label: ' OK ', primary: true}]), {kind: 'answer', askId: 'q', optionId: 'ok', label: 'OK'});
  const view = {kind: 'view', askId: 'q'};
  assert.deepEqual(needs([{id: 'a', label: 'A', primary: true}, {id: 'b', label: 'B'}, {id: 'c', label: 'C'}]), view, 'more than two options');
  assert.deepEqual(needs([{id: 'a', label: 'A', primary: true}, {id: 'b', label: 'B'}], false), view, 'the source does not allow answering here');
  assert.deepEqual(needs([{id: 'a', label: 'A'}, {id: 'b', label: 'B'}]), view, 'no primary option: never guess which one a tap means');
  assert.deepEqual(needs([{id: 'a', label: 'A', primary: true}, {id: 'b', label: 'B', primary: true}]), view, 'two primaries');
  assert.deepEqual(needs([{id: 'a', label: '  ', primary: true}]), view, 'a blank label');
  assert.deepEqual(needs([]), view);
  assert.equal(needsAction(task('r', 'running')), null);
});

test('the ask is shown in its own words, never rewritten or cut by code (red line R11)', () => {
  const words = '要把修复推送到 PR #148 吗？  ';
  const [row] = runRows({tasks: [task('n', 'needs', {title: '推送 PR #148', needs: ask('q', undefined, true, words)})]}, NOW);
  assert.equal(row.title, words.trim());
  const long = '问'.repeat(600);
  assert.equal(runRows({tasks: [task('n', 'needs', {needs: ask('q', undefined, true, long)})]}, NOW)[0].title, long);
  // A needs task without its ask (a writer of another version) reads as running, with its title.
  assert.deepEqual(runRows({tasks: [task('odd', 'needs')]}, NOW).map(r => [r.kind, r.title, r.action]), [['running', 'title odd', null]]);
});

test('steps: one segment a step up to eight, proportional beyond, the current one marked until the last is done', () => {
  assert.equal(STEP_SEGMENTS_MAX, 8);
  assert.equal(runSteps(null), null);
  assert.deepEqual(runSteps({done: 2, total: 5}), {total: 5, done: 2, current: 1});
  assert.deepEqual(runSteps({done: 0, total: 1}), {total: 1, done: 0, current: 1});
  assert.deepEqual(runSteps({done: 5, total: 5}), {total: 5, done: 5, current: 0});
  assert.deepEqual(runSteps({done: 9, total: 5}), {total: 5, done: 5, current: 0}, 'done never exceeds total');
  assert.deepEqual(runSteps({done: 10, total: 40}), {total: 8, done: 2, current: 1});
  assert.deepEqual(runSteps({done: 39, total: 40}), {total: 8, done: 7, current: 1});
  assert.deepEqual(runSteps({done: 40, total: 40}), {total: 8, done: 8, current: 0});
  for (const steps of [runSteps({done: 3, total: 7}), runSteps({done: 17, total: 31})]) assert.ok(steps.done + steps.current <= steps.total);
  assert.equal(runRows({tasks: [task('d', 'done', {progress: {done: 5, total: 5}})]}, NOW)[0].steps, null, 'a result shows when, not steps');
});

test('rows carry who runs the task as the source names it', () => {
  const [row] = runRows({tasks: [task('m', 'running', {source: 'delegate', origin: {node: 'mac-mini', nodeLabel: ' Mac mini ', agent: 'Claude'}, threadId: 'aea713fe'})]}, NOW);
  assert.deepEqual([row.node, row.agent, row.source, row.threadId], ['Mac mini', 'Claude', 'delegate', 'aea713fe']);
  assert.deepEqual([runRows({tasks: [task('p', 'running')]}, NOW)[0].node, runRows({tasks: [task('p', 'running')]}, NOW)[0].agent], ['', '']);
});

test('the shared fixtures: every valid snapshot gives rows without throwing', () => {
  for (const name of fs.readdirSync(FIXTURES).filter(file => file.startsWith('valid-') || file.startsWith('lenient-'))) {
    const snapshot = parseSnapshot(fs.readFileSync(path.join(FIXTURES, name), 'utf8'));
    const at = (snapshot.at || NOW) + 1000;
    const rows = runRows(snapshot, at);
    assert.ok(rows.length <= (snapshot.tasks?.length ?? 0), name);
    assert.ok(!rows.some(row => row.kind === 'needs' && !row.action), name);
    assert.equal(allTaskRows(snapshot).length, snapshot.tasks?.length ?? 0, name);
  }
  const full = parseSnapshot(fs.readFileSync(path.join(FIXTURES, 'valid-full.json'), 'utf8'));
  const [first] = runRows(full, full.at);
  assert.deepEqual([first.kind, first.title, first.action], ['needs', '要把修复推送到 PR #148 吗？', {kind: 'answer', askId: 'q-19', optionId: 'approve', label: '批准'}]);
});

test('an answer: sent once, held until a snapshot confirms it, and the button comes back when nothing does', () => {
  const snapshot = {tasks: [task('n', 'needs', {needs: ask('q1')})]};
  const row = runRows(snapshot, NOW)[0];
  let marks = answerBegan(NO_ANSWERS, 'n', 'q1', NOW);
  assert.equal(answerPhase(marks, row), 'busy');
  assert.equal(answerBegan(marks, 'n', 'q1', NOW + 50), marks, 'a second tap while one is out changes nothing');
  marks = answerSettled(marks, 'n', 'q1', true, undefined, NOW + 200);
  assert.equal(marks.n.phase, 'sent');
  assert.equal(answerPhase(marks, row), 'busy', 'still waiting for the snapshot');
  assert.equal(reconcileAnswers(marks, snapshot, NOW + 300), marks, 'the ask is still open: the mark stays');
  assert.equal(nextAnswerDeadline(marks), NOW + ANSWER_TIMEOUT_MS);
  // The next snapshot shows the task running: the mark is over.
  assert.deepEqual(reconcileAnswers(marks, {tasks: [task('n', 'running')]}, NOW + 900), {});
  // Nothing confirmed it in time: the button comes back (the ask is still there to answer).
  assert.deepEqual(reconcileAnswers(marks, snapshot, NOW + ANSWER_TIMEOUT_MS), {});
  assert.equal(answerPhase({}, row), 'idle');
  assert.equal(nextAnswerDeadline(NO_ANSWERS), null);
});

test('an answer that fails says so for a moment and can be given again; answered elsewhere is not a failure', () => {
  const snapshot = {tasks: [task('n', 'needs', {needs: ask('q1')})]};
  const row = runRows(snapshot, NOW)[0];
  const sending = answerBegan(NO_ANSWERS, 'n', 'q1', NOW);
  const failed = answerSettled(sending, 'n', 'q1', false, 'GATEWAY_UNAVAILABLE', NOW + 400);
  assert.deepEqual(failed.n, {askId: 'q1', phase: 'failed', at: NOW + 400, code: 'GATEWAY_UNAVAILABLE'});
  assert.equal(answerPhase(failed, row), 'failed');
  assert.equal(reconcileAnswers(failed, snapshot, NOW + 400 + ANSWER_ERROR_MS - 1), failed);
  assert.deepEqual(reconcileAnswers(failed, snapshot, NOW + 400 + ANSWER_ERROR_MS), {});
  assert.equal(answerBegan(failed, 'n', 'q1', NOW + 900).n.phase, 'sending', 'a failed answer can be sent again');
  // The notch card or the conversation answered first.
  const closed = answerSettled(sending, 'n', 'q1', false, ASK_CLOSED, NOW + 400);
  assert.equal(closed.n.phase, 'sent');
  assert.deepEqual(reconcileAnswers(closed, {tasks: [task('n', 'running')]}, NOW + 500), {});
});

test('answers never cross: a late result for an old ask, or for a task that asked again, is ignored', () => {
  const first = answerBegan(NO_ANSWERS, 'n', 'q1', NOW);
  assert.equal(answerSettled(first, 'n', 'q-other', true, undefined, NOW), first);
  assert.equal(answerSettled(first, 'other-task', 'q1', true, undefined, NOW), first);
  const sent = answerSettled(first, 'n', 'q1', true, undefined, NOW);
  assert.equal(answerSettled(sent, 'n', 'q1', false, 'LATE', NOW + 1), sent, 'a settled mark does not settle twice');
  // The task asks a new question: the old mark is over, and the new row is idle.
  const again = {tasks: [task('n', 'needs', {needs: ask('q2')})]};
  assert.deepEqual(reconcileAnswers(sent, again, NOW + 100), {});
  assert.equal(answerPhase(sent, runRows(again, NOW)[0]), 'idle');
  // Two tasks answered at once keep their own marks.
  const both = answerBegan(answerBegan(NO_ANSWERS, 'a', 'qa', NOW), 'b', 'qb', NOW + 10);
  assert.deepEqual(Object.keys(reconcileAnswers(both, {tasks: [task('a', 'needs', {needs: ask('qa')}), task('b', 'running')]}, NOW + 20)), ['a']);
  assert.deepEqual(reconcileAnswers(both, null, NOW), {}, 'without a snapshot there is no open ask');
});

test('result age: just now, minutes, hours, in both languages', () => {
  assert.equal(resultAge(NOW, NOW - 20_000, 'zh'), '刚刚');
  assert.equal(resultAge(NOW, NOW - 2 * MIN, 'zh'), '2 分钟前');
  assert.equal(resultAge(NOW, NOW - 59 * MIN, 'en'), '59 min ago');
  assert.equal(resultAge(NOW, NOW - 60 * MIN, 'zh'), '1 小时前');
  assert.equal(resultAge(NOW, NOW + 5 * MIN, 'en'), 'just now', 'a clock that went back');
});

test('every task, for the All Tasks sheet: states and devices in the sheet\'s own words', () => {
  const rows = allTaskRows({tasks: [
    task('n', 'needs', {needs: ask('q'), source: 'delegate', origin: {node: 'mac-mini', nodeLabel: 'Mac mini', agent: 'Claude'}, threadId: 't1'}),
    task('d', 'done', {updatedAt: NOW - MIN}), task('s', 'stopped'), task('f', 'failed'), task('r', 'running'),
  ]});
  assert.deepEqual(rows.map(row => row.status), ['needsYou', 'done', 'stopped', 'failed', 'running']);
  assert.deepEqual(rows[0].device, {kind: 'desktop', number: 0, label: 'Mac mini'});
  assert.deepEqual([rows[0].origin, rows[0].threadId, rows[0].model, rows[0].endedAtMs], ['remote', 't1', 'Claude', 0]);
  assert.deepEqual([rows[1].origin, rows[1].device, rows[1].endedAtMs], ['phone', undefined, NOW - MIN]);
  assert.deepEqual(allTaskRows(null), []);
});

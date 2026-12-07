import test from 'node:test';
import assert from 'node:assert/strict';
import {parseRemoteStatus, remoteCounts, remoteDuration, remoteItemStatus, remoteModel, remoteSteps} from './remoteTask.ts';
import {computerRoster} from './computers.ts';
import {taskTraceTextFor} from '../i18n/taskTrace.ts';

const T = 'dg_0123456789abcdef01234567';
const card = (fields = {}) => ({taskId: T, title: 'Fix the flaky test', nodeId: 'macbook-air', nodeLabel: 'MacBook Air', provider: 'claude',
  model: 'claude-opus-5-5', backend: 't3', remoteThreadId: 'thread-42', status: 'running', startedAtMs: 1_000, finishedAtMs: 0, summary: '', ...fields});
const zh = taskTraceTextFor('zh'), en = taskTraceTextFor('en');

test('a delegate/status answer becomes the run, its live tail and whether the machine answered', () => {
  const read = parseRemoteStatus({task: card(), card: card(), live: {status: 'running', elapsedMs: 12_000, summary: 'Reading files\nRunning tests', outputTail: 'PASS a\nFAIL b'}});
  assert.equal(read.delegation.taskId, T);
  assert.deepEqual(read.live, {status: 'running', summary: 'Reading files\nRunning tests', outputTail: 'PASS a\nFAIL b', elapsedMs: 12_000});
  assert.equal(read.unreachable, false);
  assert.equal(parseRemoteStatus({card: card(), refreshError: 'REMOTE_NODE_UNREACHABLE'}).unreachable, true);
  assert.equal(parseRemoteStatus({card: {taskId: 'bad'}}), null);
  assert.equal(parseRemoteStatus(null), null);
  // A finished run never reopens from a late read, and drops its live tail.
  const done = parseRemoteStatus({card: card({status: 'completed', finishedAtMs: 25_000, summary: 'All green.'})});
  const late = parseRemoteStatus({card: card(), live: {summary: 'x'}}, done.delegation);
  assert.equal(late.delegation.status, 'completed');
  assert.equal(late.live, null);
});

test('running: where it started, its newest progress lines and its output, live', () => {
  const read = parseRemoteStatus({card: card(), live: {summary: 'Reading files\nRunning tests', outputTail: 'PASS a', elapsedMs: 12_000}});
  const roster = computerRoster([read.delegation]);
  const steps = remoteSteps(read.delegation, read.live, roster[0], zh);
  assert.deepEqual(steps.map(step => [step.kind, step.label, step.status]), [
    ['agent', '在 MacBook Air 上开始 · Claude Opus 5.5', 'completed'],
    ['note', 'Reading files', 'completed'],
    ['note', 'Running tests', 'completed'],
    ['command', '输出', 'running'],
  ]);
  assert.equal(steps[3].detail, 'PASS a');
  assert.equal(remoteDuration(read.delegation, read.live, 99_000), 12_000, 'the machine’s own measure while it runs');
  assert.equal(remoteItemStatus(read.delegation), 'running');
  assert.equal(remoteModel(read.delegation), 'Claude Opus 5.5');
  assert.equal(remoteModel({provider: 'gemini', model: 'gemini-4-neon'}), 'Gemini 4 Neon', 'the family is not said twice');
  assert.equal(remoteModel({provider: 'codex', model: ''}), 'Codex');
  // Nothing heard yet: a live thinking step says it is at work.
  const quiet = remoteSteps(read.delegation, null, null, en);
  assert.deepEqual(quiet.map(step => [step.kind, step.status]), [['agent', 'completed'], ['thinking', 'running']]);
  assert.equal(quiet[0].label, 'Started on MacBook Air · Claude Opus 5.5');
});

test('finished: no live step is left, and the time is frozen', () => {
  const done = parseRemoteStatus({card: card({status: 'completed', finishedAtMs: 25_000, elapsedMs: 24_000, summary: 'All green.'})});
  const steps = remoteSteps(done.delegation, done.live, null, en);
  assert.ok(steps.every(step => step.status !== 'running'));
  assert.deepEqual(remoteCounts(steps), {steps: 1, commands: 0, files: 0, searches: 0});
  assert.equal(remoteDuration(done.delegation, null, 999_999), 24_000);
  assert.equal(remoteItemStatus(parseRemoteStatus({card: card({status: 'cancelled', finishedAtMs: 2_000})}).delegation), 'stopped');
  assert.equal(remoteItemStatus(parseRemoteStatus({card: card({status: 'failed', finishedAtMs: 2_000})}).delegation), 'failed');
});

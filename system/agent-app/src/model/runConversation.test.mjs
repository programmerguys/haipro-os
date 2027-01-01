import test from 'node:test';
import assert from 'node:assert/strict';
import {taskTraceTextFor} from '../i18n/taskTrace.ts';
import {runConversation, spokenRequest} from './runConversation.ts';
import {blocksFromEvents} from './taskRun.ts';

const t = taskTraceTextFor('en');
const ev = (seq, kind, data, turn = 1) => ({seq, turn, kind, data, at: 1_765_000_000_000 + seq * 1000});
const note = '\n\n(Said by voice on my phone. End with a short summary of the result in the language of this request, in plain sentences.)';
const shape = parts => parts.map(part => part.kind === 'steps' ? part.steps.map(step => step.label) : `${part.kind}: ${part.text}`);

const opening = [
  ev(1, 'user_message', {text: `Which pull requests can go in?${note}`}),
  ev(2, 'text_delta', {text: 'I will look ', itemId: 'm1'}),
  ev(3, 'text_delta', {text: 'at them.', itemId: 'm1'}),
  ev(4, 'tool_call', {id: 'c1', name: 'Bash', input: {command: 'gh pr list'}}),
  ev(5, 'tool_result', {id: 'c1', output: '#41 covers\n#42 uploads'}),
  ev(6, 'tool_call', {id: 'f1', name: 'Edit', input: {file_path: '/repo/src/upload/retry.ts'}}),
];

test('a finished run reads as a conversation: the request, the messages and the steps between them', () => {
  const view = blocksFromEvents([...opening, ev(7, 'text_delta', {text: 'Only #41 can.', itemId: 'm2'}), ev(8, 'done', {status: 'completed', summary: 'Only #41 can.'})]);
  const {request, parts} = runConversation(view, false, t, 'Only #41 can.');
  assert.equal(request, 'Which pull requests can go in?', 'without the note for the agent');
  assert.deepEqual(shape(parts), ['said: I will look at them.', ['Ran gh pr list', 'Edited upload/retry.ts'], 'said: Only #41 can.'], 'the closing summary is not said twice');
  const [, steps] = parts;
  assert.equal(steps.live, false);
  assert.deepEqual(steps.counts, {steps: 2, commands: 1, files: 1, searches: 0});
  assert.equal(steps.steps[0].detail, '$ gh pr list\n#41 covers\n#42 uploads');
});

test('a closing summary that says something else stays', () => {
  const view = blocksFromEvents([...opening, ev(7, 'done', {status: 'completed', summary: 'Merged #41.'})]);
  assert.deepEqual(shape(runConversation(view, false, t).parts).at(-1), 'said: Merged #41.');
});

test('an open run ends with what it is doing now', () => {
  const working = runConversation(blocksFromEvents(opening, [], true), true, t).parts;
  assert.equal(working.at(-1).live, true);
  assert.equal(working.at(-1).steps.at(-1).status, 'running');
  const writing = runConversation(blocksFromEvents([...opening, ev(7, 'text_delta', {text: 'Only', itemId: 'm2'})], [], true), true, t).parts;
  assert.deepEqual([writing.at(-1).kind, writing.at(-1).live], ['said', true], 'a message being written is the live part');
  const empty = runConversation({prompt: '', blocks: []}, true, t).parts;
  assert.deepEqual(shape(empty), [['Thinking']], 'nothing has happened yet');
});

test('a later request of the owner stands where it was made', () => {
  const view = blocksFromEvents([...opening, ev(7, 'text_delta', {text: 'Two can.', itemId: 'm2'}), ev(8, 'user_message', {text: 'Leave #43 out.'}, 2), ev(9, 'text_delta', {text: 'Then only #41.', itemId: 'm3'}, 2)]);
  assert.deepEqual(shape(runConversation(view, false, t).parts).slice(-3), ['said: Two can.', 'asked: Leave #43 out.', 'said: Then only #41.']);
});

test('a failed run says why, and a record without messages falls back to the report', () => {
  const failed = runConversation(blocksFromEvents([...opening, ev(7, 'done', {status: 'failed', summary: 'No space left'})]), false, t, 'No space left').parts;
  assert.deepEqual(failed.map(part => part.failed), [false, undefined, true], 'once');
  assert.equal(failed.at(-1).text, 'No space left');
  const silent = runConversation(blocksFromEvents([...opening, ev(7, 'done', {status: 'failed'})]), false, t, 'No space left').parts;
  assert.deepEqual([silent.length, silent.at(-1).text, silent.at(-1).failed], [3, 'No space left', true], 'a record without a reason takes it from the report');
  const steps = blocksFromEvents([ev(1, 'tool_call', {name: 'Bash', input: {command: 'ls'}})]);
  assert.deepEqual(shape(runConversation(steps, false, t, 'All done.').parts), [['Ran ls'], 'said: All done.']);
});

test('only the note that Taku Live adds is taken off a request', () => {
  assert.equal(spokenRequest(`Say hello${note}`), 'Say hello');
  assert.equal(spokenRequest('Keep (this note)\n\n(and this one)'), 'Keep (this note)\n\n(and this one)');
});

import test from 'node:test';
import assert from 'node:assert/strict';
import {recordAnswer} from './guided.ts';
import {bindOnboard} from './contract.ts';

test('no initial profile, only explicitly confirmed answers in order', () => {
  let current = {ok: true, revision: 0, state: {}, active: true};
  const host = bindOnboard({
    onboardRead: () => JSON.stringify(current),
    onboardSave: (revision, text) => {
      assert.equal(revision, current.revision);
      current = {...current, revision: revision + 1, state: JSON.parse(text)};
      return JSON.stringify(current);
    },
  }, () => {}, assert.fail);
  assert.equal(host.revision, 0);
  assert.deepEqual(host.initial, {});
  const a = {question: 'q1', answer: 'a1'};
  const b = {question: 'q2', answer: 'a2'};
  assert.ok(host.save(recordAnswer({}, {lastAnswer: {...a, trial: true}, inferred: 'no'})));
  assert.deepEqual(current.state, {answers: [a], lastAnswer: a});
  assert.equal(host.revision, 1);
  assert.ok(host.save(recordAnswer(current.state, {lastAnswer: b})));
  assert.equal(host.revision, 2);
  assert.deepEqual(current.state.answers, [a,b]);
  const changed = {question: 'q1', answer: 'different'};
  assert.deepEqual(recordAnswer(current.state, {lastAnswer: changed}).answers, [changed]);
  assert.deepEqual(recordAnswer(current.state, {lastAnswer: {...a,answer:'未指定'}}).answers, []);
  assert.deepEqual(current.state.answers, [a,b]);
});

test('incomplete or oversized drafts cannot trigger another generation', () => {
  for (const lastAnswer of [null, {},'x', {question:'q',answer:' '}, {question:'q',answer:'a'.repeat(421)}]) {
    assert.equal(recordAnswer({}, {lastAnswer}), null);
  }
});

import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {bindOnboard} from './contract.ts';

function store() {
  let snapshot = {ok: true, active: true, revision: 1, state: {}};
  let enters = 0;
  const mismatch = JSON.stringify({ok: false, code: 'REVISION_CONFLICT'});
  return {
    onboardRead: () => JSON.stringify(snapshot),
    onboardSave(id, json) {
      if (!snapshot.active || id !== snapshot.revision) return mismatch;
      snapshot = {...snapshot, revision: id + 1, state: JSON.parse(json)};
      return this.onboardRead();
    },
    async onboardEnter(id) {
      enters++;
      if (id !== snapshot.revision) return mismatch;
      snapshot.active = false;
      return this.onboardRead();
    },
    count: () => enters,
  };
}

test('whole-screen replacement can change the state shape while retaining earlier answers', () => {
  const repo = store();
  const before = bindOnboard(repo, () => {}, assert.fail);
  assert.ok(before.save({topics: ['rain', 'light']}));
  const after = bindOnboard(repo, () => {}, assert.fail);
  assert.deepEqual(after.initial, {topics: ['rain', 'light']});
  assert.ok(after.save({...after.initial, sunset: {minute: 54, offset: -2}}));
  assert.deepEqual(JSON.parse(repo.onboardRead()).state, {topics: ['rain', 'light'], sunset: {minute: 54, offset: -2}});
});

test('a stale surface reads the new state rather than overwriting the current answer', () => {
  const repo = store(), changes = [], errors = [];
  const stale = bindOnboard(repo, x => changes.push(x), e => errors.push(e));
  repo.onboardSave(1, '{"from":"owner"}');
  assert.equal(stale.save({from: 'old'}), false);
  assert.deepEqual(errors, ['REVISION_CONFLICT']);
  assert.deepEqual(changes, [{from: 'owner'}]);
  assert.equal(stale.save({from: 'retry'}), true);
});

test('entry is explicit, once only and race-safe, even with no questionnaire', async () => {
  const repo = store();
  const handle = bindOnboard(repo, () => {}, assert.fail);
  assert.equal(repo.count(), 0);
  await Promise.all([handle.enter(),handle.enter()]);
  assert.equal(repo.count(), 1);
  assert.equal(handle.save({late: true}), false);
  assert.throws(() => bindOnboard(repo, () => {}, assert.fail));
});

test('malformed or unavailable storage never creates a replacement profile', () => {
  for (const raw of ['', '{"ok":false}', '{"ok":true,"revision":0,"active":true,"state":[]}']) {
    assert.throws(() => bindOnboard({onboardRead: () => raw}, () => {}, assert.fail));
  }
});

test('Home renders setup via its existing hot root without a second registration or web surface', () => {
  const read = p => readFileSync(new URL(p, import.meta.url), 'utf8');
  assert.doesNotMatch(read('../../index.ts'), /registerComponent\(.+Onboard/);
  assert.match(read('../livehome/LiveHomeRoot.tsx'), /<OnboardSurface /);
  assert.doesNotMatch(read('OnboardSurface.tsx') + read('Onboard.tsx'), /\bWebView\b|data-choice|data-step|<iframe/);
});

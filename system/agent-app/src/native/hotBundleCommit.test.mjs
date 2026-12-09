import assert from 'node:assert/strict';
import test from 'node:test';
import {createFirstFrameReporter} from './hotBundleCommit.ts';

test('the first frame is reported to native exactly once per runtime', () => {
  let calls = 0;
  const report = createFirstFrameReporter({hotBundleCommitReady: () => { calls += 1; return '{}'; }});
  assert.equal(report(), true);
  assert.equal(report(), false);
  assert.equal(report(), false);
  assert.equal(calls, 1);
});

test('a missing native module (web, gallery, old APK) is a silent no-op', () => {
  assert.equal(createFirstFrameReporter(null)(), false);
  assert.equal(createFirstFrameReporter(undefined)(), false);
  assert.equal(createFirstFrameReporter({})(), false);
});

test('a throwing native call never breaks the render that reported it', () => {
  let calls = 0;
  const report = createFirstFrameReporter({hotBundleCommitReady: () => { calls += 1; throw new Error('native gone'); }});
  assert.equal(report(), true);
  assert.equal(report(), false);
  assert.equal(calls, 1);
});

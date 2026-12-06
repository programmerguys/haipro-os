import test from 'node:test';
import assert from 'node:assert/strict';
import {createRecoveryTracker, failurePlacement, recoveryPlan} from './gatewayRecovery.ts';

test('the gateway counts as back on the first successful read after failures, once', () => {
  const tracker = createRecoveryTracker();
  assert.equal(tracker.read(true), false, 'healthy from the start is not a recovery');
  assert.equal(tracker.read(false), false);
  assert.equal(tracker.read(false), false);
  assert.equal(tracker.read(true), true, 'back after the Assistant restarted');
  assert.equal(tracker.read(true), false, 'reported once');
});

test('a new broker epoch is a restart; the first epoch and repeats are not', () => {
  const tracker = createRecoveryTracker();
  assert.equal(tracker.epoch(''), false);
  assert.equal(tracker.epoch('epoch-1'), false, 'the first epoch seen');
  assert.equal(tracker.epoch('epoch-1'), false);
  assert.equal(tracker.epoch(undefined), false);
  assert.equal(tracker.epoch('epoch-2'), true, 'the broker restarted');
});

test('recovery re-opens a conversation whose draft failed to load, else re-checks a pending send', () => {
  assert.deepEqual(recoveryPlan({pendingRequestId: 'r1', draftFailed: true}), {reopen: true, recheckDelivery: false});
  assert.deepEqual(recoveryPlan({pendingRequestId: 'r1', draftFailed: false}), {reopen: false, recheckDelivery: true});
  assert.deepEqual(recoveryPlan({pendingRequestId: null, draftFailed: false}), {reopen: false, recheckDelivery: false});
});

test('a send whose request stays pending is reported by its card alone; refusals keep the banner', () => {
  assert.equal(failurePlacement({deliveryAttempted: true, notSubmitted: false}), 'pendingCard');
  assert.equal(failurePlacement({deliveryAttempted: true, notSubmitted: true}), 'banner');
  assert.equal(failurePlacement({deliveryAttempted: false, notSubmitted: false}), 'banner');
});

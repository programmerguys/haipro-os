import assert from 'node:assert/strict';
import test from 'node:test';
import {bounded, clock, readElapsed} from './time.ts';

test('time labels carry seconds into minutes and reject invalid input', () => {
  assert.deepEqual([0, 5, 60, 90, 3600, NaN, -5].map(clock), ['00:00','00:05','01:00','01:30','60:00','00:00','00:00']);
});
test('elapsed preserves sub-second precision across pause, idle, resume, and delayed ticks', () => {
  const frozen = readElapsed(0, 750, 5000, 90);
  assert.equal(frozen, 4.25);
  assert.equal(readElapsed(frozen, null, 60_000, 90), frozen);
  assert.equal(readElapsed(frozen, 72_000, 82_750, 90), 15);
  assert.equal(readElapsed(15, 20, 500_000, 90), 90);
  assert.equal(readElapsed(15, 20, 0, 90), 15);
  assert.equal(bounded(98, 90),90);
  assert.equal(bounded(1, NaN),0);
});

import assert from 'node:assert/strict';
import test from 'node:test';
import {
  createMockOverlayWindow, createOverlayWindow, createRegionLease, EMPTY_OVERLAY_STATUS, installOverlayFaultGuard,
  MAX_REGIONS, OVERLAY_COMPONENT, sanitizeRegions,
} from './OverlayWindowBridge.ts';

const panel = {id: 'panel', x: 16, y: 32, w: 328, h: 480};

function fakeTimers() {
  const live = new Map();
  let next = 1;
  return {
    setInterval: (fn, ms) => { const id = next++; live.set(id, {fn, ms}); return id; },
    clearInterval: id => { live.delete(id); },
    tick() { for (const {fn} of [...live.values()]) fn(); },
    get count() { return live.size; },
  };
}

test('a missing module is inert: no claim, pass-through status, nothing throws', async () => {
  for (const native of [null, undefined, {}]) {
    const overlay = createOverlayWindow(native);
    assert.equal(overlay.available(), false);
    assert.equal(overlay.setTouchableRegions([panel]).code, 'OVERLAY_UNAVAILABLE');
    assert.equal(overlay.renew().ok, false);
    assert.equal(overlay.clearRegions(), false);
    assert.equal(overlay.reportFault('x'), false);
    assert.deepEqual(overlay.status(), EMPTY_OVERLAY_STATUS);
    assert.deepEqual(await overlay.show(), EMPTY_OVERLAY_STATUS);
  }
});

test('regions are checked in JS with native rules; a bad list clears the old claim instead of keeping it', () => {
  assert.deepEqual(sanitizeRegions([panel]), [panel]);
  for (const bad of [
    [{...panel, w: 0}], [{...panel, x: Number.NaN}], [panel, panel], [{...panel, id: ''}], [{...panel, id: 'x'.repeat(65)}],
    [null], Array.from({length: MAX_REGIONS + 1}, (_, i) => ({...panel, id: `r${i}`})),
  ]) assert.equal(sanitizeRegions(bad), null, JSON.stringify(bad).slice(0, 60));
  const calls = [];
  const overlay = createOverlayWindow({
    setTouchableRegions: (regions, lease) => { calls.push(['set', regions, lease]); return {ok: true, regions: regions.length, leaseMs: 3000}; },
    clearRegions: () => { calls.push(['clear']); return true; },
  });
  assert.equal(overlay.setTouchableRegions([panel], 2000).ok, true);
  assert.equal(overlay.setTouchableRegions([{...panel, h: -1}]).code, 'REGION_BAD_INPUT');
  assert.deepEqual(calls, [['set', [panel], 2000], ['clear']]);
});

test('show asks for the control-center root with JSON props', async () => {
  let seen = null;
  const overlay = createOverlayWindow({show: async (component, props) => { seen = [component, props]; return {shown: true, mode: 'passThrough', fidelity: 'systemAlert', trusted: true, regionApi: true}; }});
  const status = await overlay.show({from: 'statusBar'});
  assert.deepEqual(seen, [OVERLAY_COMPONENT, '{"from":"statusBar"}']);
  assert.equal(status.shown, true);
  assert.equal(status.mode, 'passThrough');
  assert.equal(status.regionApi, true);
});

test('a lease renews while JS is alive and the claim survives', () => {
  let now = 0;
  const overlay = createMockOverlayWindow(() => now);
  const timers = fakeTimers();
  const lease = createRegionLease(overlay, {leaseMs: 3000, timers});
  assert.equal(lease.claim([panel]).ok, true);
  assert.equal(timers.count, 1);
  for (let i = 0; i < 10; i++) { now += 1000; timers.tick(); }
  assert.deepEqual(overlay.claimed(), [panel]);
});

test('a stalled JS thread loses the claim at the deadline without any JS call (native watchdog)', () => {
  let now = 0;
  const overlay = createMockOverlayWindow(() => now);
  const lease = createRegionLease(overlay, {leaseMs: 3000, timers: fakeTimers()});
  lease.claim([panel]);
  now += 3000; // no ticks: the JS thread was blocked
  assert.deepEqual(overlay.claimed(), []);
  assert.deepEqual(overlay.releases, ['leaseExpired']);
});

test('a thread that recovers from a stall claims the same rectangles again once', () => {
  let now = 0;
  const overlay = createMockOverlayWindow(() => now);
  const timers = fakeTimers();
  const lease = createRegionLease(overlay, {leaseMs: 3000, timers});
  lease.claim([panel]);
  now += 5000;
  timers.tick();
  assert.deepEqual(overlay.claimed(), [panel]);
});

test('an empty claim, release and dispose all stop renewing and pass through', () => {
  const overlay = createMockOverlayWindow(() => 0);
  const timers = fakeTimers();
  const lease = createRegionLease(overlay, {timers});
  lease.claim([panel]);
  lease.claim([]);
  assert.equal(timers.count, 0);
  assert.deepEqual(overlay.claimed(), []);
  lease.claim([panel]);
  lease.release();
  assert.equal(timers.count, 0);
  lease.claim([panel]);
  lease.dispose();
  assert.deepEqual(overlay.claimed(), []);
  assert.equal(lease.claim([panel]).code, 'LEASE_DISPOSED');
  assert.deepEqual(overlay.claimed(), []);
});

test('a JS fault releases the claim before the previous global handler runs', () => {
  const overlay = createMockOverlayWindow(() => 0);
  const order = [];
  let handler = (error, fatal) => { order.push(['previous', overlay.claimed().length, fatal]); };
  const errorUtils = {getGlobalHandler: () => handler, setGlobalHandler: h => { handler = h; }};
  const undo = installOverlayFaultGuard(overlay, errorUtils);
  overlay.setTouchableRegions([panel]);
  handler(new TypeError('boom'), true);
  assert.deepEqual(overlay.faults, ['fatal:TypeError']);
  assert.deepEqual(order, [['previous', 0, true]]);
  undo();
  handler(new Error('later'));
  assert.equal(overlay.faults.length, 1);
  assert.doesNotThrow(() => installOverlayFaultGuard(overlay, null)());
});

test('a native throw is an answer, not an exception', () => {
  const overlay = createOverlayWindow({
    setTouchableRegions: () => { throw new Error('bridge'); },
    renew: () => 'nonsense',
    status: () => { throw new Error('x'); },
  });
  assert.equal(overlay.setTouchableRegions([panel]).code, 'OVERLAY_CALL_FAILED');
  assert.equal(overlay.renew().code, 'OVERLAY_BAD_ANSWER');
  assert.equal(overlay.status().error, 'callFailed');
});

test('a window that keeps dropping the claim is re-claimed once, not in a loop', () => {
  let sets = 0;
  const overlay = createOverlayWindow({
    setTouchableRegions: regions => { sets++; return {ok: true, regions: regions.length, leaseMs: 3000}; },
    renew: () => ({ok: false, code: 'REGION_NOT_CLAIMED'}),
    clearRegions: () => true,
  });
  const timers = fakeTimers();
  const lease = createRegionLease(overlay, {timers});
  lease.claim([panel]);
  for (let i = 0; i < 5; i++) timers.tick();
  assert.equal(sets, 2);
  assert.equal(timers.count, 0);
});

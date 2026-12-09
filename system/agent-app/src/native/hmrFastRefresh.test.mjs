import assert from 'node:assert/strict';
import test from 'node:test';
import {createImmediateReactRefresh} from './hmrFastRefresh.ts';
import {createHmrProbe} from './hmrProbe.ts';

class FakeHMRClient {
  constructor(enabled = true) {
    this._enabled = enabled;
    this.events = [];
  }
  isEnabled() {
    return this._enabled;
  }
  emit(event, body) {
    this.events.push({event, body});
    return true;
  }
}

test('update-done immediately calls performReactRefresh without waiting for 30ms timer', () => {
  let pending = 1;
  const calls = [];
  const g = {
    __ReactRefresh: {
      performReactRefresh() {
        calls.push(pending);
        if (pending === 0) return null;
        pending = 0;
        return {updated: 1};
      },
    },
  };

  class Client extends FakeHMRClient {}
  const client = new Client(true);
  const handle = createImmediateReactRefresh({global: g, hmrClientPrototype: Client.prototype});
  assert.ok(handle);

  client.emit('update-start', {isInitialUpdate: false});
  client.emit('update', {isInitialUpdate: false});
  assert.equal(calls.length, 0);

  client.emit('update-done', {changeId: 'c1'});
  assert.deepEqual(calls, [1]);
  assert.equal(handle.getFlushes(), 1);
  assert.equal(client.events.at(-1).event, 'update-done');

  // Trailing 30 ms timer from metro-runtime is a safe no-op returning null.
  assert.equal(g.__ReactRefresh.performReactRefresh(), null);
  handle.uninstall();
});

test('does not trigger refresh when HMR client is disabled', () => {
  let calls = 0;
  const g = {__ReactRefresh: {performReactRefresh: () => { calls += 1; }}};
  class Client extends FakeHMRClient {}
  const client = new Client(false);
  const handle = createImmediateReactRefresh({global: g, hmrClientPrototype: Client.prototype});
  assert.ok(handle);

  client.emit('update-done', {});
  assert.equal(calls, 0);
  assert.equal(handle.getFlushes(), 0);
  handle.uninstall();
});

test('integrates with hmrProbe: immediate refresh records 1 sample and trailing 30ms no-op records none', () => {
  let clock = 0;
  let pending = 0;
  const frames = [];
  const g = {
    __d: () => { pending += 1; },
    __ReactRefresh: {
      performReactRefresh() {
        if (pending === 0) return null;
        pending = 0;
        clock += 3;
        return {updated: 1};
      },
    },
  };
  class Client extends FakeHMRClient {}
  const client = new Client(true);

  const probe = createHmrProbe({
    global: g,
    now: () => clock,
    requestAnimationFrame: cb => frames.push(cb),
  });
  const fast = createImmediateReactRefresh({global: g, hmrClientPrototype: Client.prototype});
  assert.ok(probe && fast);

  // Module arrives, update-done flushes immediately (0ms wait).
  g.__d(() => {}, 1, [], 'src/A.tsx', {1: []});
  client.emit('update-done', {});
  clock += 5;
  frames.splice(0).forEach(cb => cb());

  // 30 ms later, metro-runtime's timer fires a no-op performReactRefresh() returning null.
  clock += 30;
  g.__ReactRefresh.performReactRefresh();
  frames.splice(0).forEach(cb => cb());

  assert.equal(probe.samples.length, 1);
  assert.deepEqual(probe.samples[0], {seq: 1, modules: 1, commitMs: 3, frameMs: 8, refreshMs: 3});

  fast.uninstall();
  probe.uninstall();
});

test('idempotent install, respects Metro global prefix, and uninstall restores prototype.emit', () => {
  let calls = 0;
  const g = {
    __METRO_GLOBAL_PREFIX__: 'haipro',
    haipro__ReactRefresh: {performReactRefresh: () => { calls += 1; }},
  };
  class Client extends FakeHMRClient {}
  const originalEmit = Client.prototype.emit;
  const handle = createImmediateReactRefresh({global: g, hmrClientPrototype: Client.prototype});
  assert.equal(createImmediateReactRefresh({global: g, hmrClientPrototype: Client.prototype}), handle);

  const client = new Client(true);
  client.emit('update-done');
  assert.equal(calls, 1);

  handle.uninstall();
  assert.equal(Client.prototype.emit, originalEmit);
  client.emit('update-done');
  assert.equal(calls, 1);
});

test('no-op when HMRClient prototype or ReactRefresh is absent (production/web)', () => {
  assert.equal(createImmediateReactRefresh({global: {}, hmrClientPrototype: null}), null);
  assert.equal(createImmediateReactRefresh({global: {}, hmrClientPrototype: FakeHMRClient.prototype}), null);
});

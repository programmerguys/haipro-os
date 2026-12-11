import assert from 'node:assert/strict';
import test from 'node:test';
import {
  createMockSystemControl, createSystemControl, decodeQuickState, decodeToggleResult, EMPTY_QUICK_STATE, QUICK_STATE_EVENT,
} from './SystemControlBridge.ts';

test('a missing module reads an empty, unavailable state and every write answers unavailable', () => {
  for (const native of [null, undefined, {}]) {
    const sys = createSystemControl(native);
    assert.equal(sys.available(), false);
    assert.deepEqual(sys.getQuickState(), EMPTY_QUICK_STATE);
    assert.equal(sys.toggle('wifi').status, 'unavailable');
    assert.equal(sys.setBrightness(0.5).status, 'unavailable');
    assert.equal(sys.setVolume('media', 0.5).status, 'unavailable');
    assert.equal(sys.openSettings('android.settings.WIFI_SETTINGS'), false);
    const off = sys.onQuickStateChanged(() => assert.fail('no events without a module'));
    off();
  }
});

test('native state is decoded field by field; junk becomes null, never a guess', () => {
  const state = decodeQuickState({
    wifi: true, bluetooth: 'yes', flashlight: null, dnd: false, airplane: 1,
    brightness: 1.7, autoBrightness: true, volume: {media: 0.25, ring: Number.NaN},
    battery: {level: 0.5, charging: 'no'}, pending: ['wifi', 'nfc'], timedOut: 'wifi', degraded: ['bluetooth:SecurityException', 3],
  });
  assert.equal(state.available, true);
  assert.equal(state.wifi, true);
  assert.equal(state.bluetooth, null);
  assert.equal(state.airplane, null);
  assert.equal(state.brightness, 1);
  assert.deepEqual(state.volume, {media: 0.25, ring: null});
  assert.equal(state.battery, null);
  assert.deepEqual(state.pending, ['wifi']);
  assert.deepEqual(state.timedOut, []);
  assert.deepEqual(state.degraded, ['bluetooth:SecurityException']);
  for (const raw of [null, 'x', 42, []]) assert.deepEqual(decodeQuickState(raw), {...EMPTY_QUICK_STATE, available: true});
});

test('writes reach native with the right arguments; values are clamped and bad ones never leave JS', () => {
  const seen = [];
  const native = {
    getQuickState: () => ({wifi: false}),
    toggle: (key, value) => { seen.push(['toggle', key, value]); return {status: 'pending', key, value: true}; },
    setBrightness: v => { seen.push(['brightness', v]); return {status: 'applied', key: 'brightness', value: v}; },
    setVolume: (s, v) => { seen.push(['volume', s, v]); return {status: 'needsUser', key: `volume.${s}`, settingsAction: 'android.settings.SOUND_SETTINGS', reason: 'x'}; },
  };
  const sys = createSystemControl(native);
  assert.deepEqual(sys.toggle('wifi'), {ok: true, status: 'pending', key: 'wifi', value: true, settingsAction: null, reason: null});
  sys.toggle('dnd', false);
  assert.equal(sys.setBrightness(4).value, 1);
  const volume = sys.setVolume('ring', -2);
  assert.equal(volume.ok, false);
  assert.equal(volume.settingsAction, 'android.settings.SOUND_SETTINGS');
  assert.equal(sys.toggle('nfc').status, 'invalid');
  assert.equal(sys.setVolume('alarm', 0.5).status, 'invalid');
  assert.equal(sys.setBrightness(Number.NaN).status, 'invalid');
  assert.deepEqual(seen, [['toggle', 'wifi', null], ['toggle', 'dnd', false], ['brightness', 1], ['volume', 'ring', 0]]);
});

test('a native throw or a malformed answer is an answer, not an exception', () => {
  const sys = createSystemControl({
    getQuickState: () => { throw new Error('gone'); },
    toggle: () => { throw new Error('gone'); },
    setBrightness: () => 'nonsense',
  });
  assert.deepEqual(sys.getQuickState(), {...EMPTY_QUICK_STATE, available: true});
  assert.equal(sys.toggle('wifi').status, 'unsupported');
  assert.deepEqual(decodeToggleResult({status: 'maybe'}, 'wifi'), {ok: false, status: 'unsupported', key: 'wifi', reason: 'badAnswer'});
  assert.equal(sys.setBrightness(0.5).reason, 'badAnswer');
});

test('change events are decoded and the subscription is removable', () => {
  const listeners = new Map();
  let removed = 0;
  const sys = createSystemControl({
    getQuickState: () => ({}),
    addListener: (event, fn) => { listeners.set(event, fn); return {remove: () => { removed++; }}; },
  });
  const states = [];
  const off = sys.onQuickStateChanged(s => states.push(s));
  listeners.get(QUICK_STATE_EVENT)({wifi: true, pending: ['wifi']});
  assert.equal(states[0].wifi, true);
  assert.deepEqual(states[0].pending, ['wifi']);
  off();
  assert.equal(removed, 1);
});

test('the mock applies writes at once and fires listeners', () => {
  const sys = createMockSystemControl({wifi: false});
  const seen = [];
  const off = sys.onQuickStateChanged(s => seen.push(s.wifi));
  assert.equal(sys.toggle('wifi').value, true);
  assert.equal(sys.getQuickState().wifi, true);
  sys.setVolume('media', 2);
  assert.equal(sys.getQuickState().volume.media, 1);
  off();
  sys.toggle('wifi');
  assert.deepEqual(seen, [true, true]);
});

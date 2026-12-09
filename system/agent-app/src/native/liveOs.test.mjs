import assert from 'node:assert/strict';
import test from 'node:test';
import {
  createLiveOs, decodeAnswer, LIVEOS_BAD_ANSWER, LIVEOS_BAD_ARGS, LIVEOS_CALL_FAILED, LIVEOS_UNAVAILABLE,
} from './liveOs.ts';

test('a missing native module (web, gallery, older APK) answers LIVEOS_UNAVAILABLE and never throws', async () => {
  for (const native of [null, undefined, {}]) {
    const liveOs = createLiveOs(native);
    assert.equal(liveOs.available(), false);
    assert.deepEqual(liveOs.call('state.get', {key: 'draft'}), {ok: false, code: LIVEOS_UNAVAILABLE});
    assert.deepEqual(await liveOs.callAsync('state.get'), {ok: false, code: LIVEOS_UNAVAILABLE});
  }
});

test('name and JSON arguments reach native unchanged; the answer is decoded', async () => {
  const seen = [];
  const native = {
    liveOsCall: (name, json) => { seen.push(['sync', name, json]); return '{"ok":true,"value":"hi"}'; },
    liveOsCallAsync: async (name, json) => { seen.push(['async', name, json]); return '{"value":2}'; },
  };
  const liveOs = createLiveOs(native);
  assert.equal(liveOs.available(), true);
  assert.deepEqual(liveOs.call('state.get', {key: 'draft', maxVersion: 3}), {ok: true, value: 'hi'});
  assert.deepEqual(await liveOs.callAsync('state.dump'), {ok: true, value: 2});
  assert.deepEqual(seen, [['sync', 'state.get', '{"key":"draft","maxVersion":3}'], ['async', 'state.dump', '{}']]);
});

test('a native failure keeps its code; throws and junk become fixed codes', async () => {
  assert.deepEqual(createLiveOs({liveOsCall: () => '{"ok":false,"code":"LIVEOS_UNKNOWN_CALL"}'}).call('policy.x'),
    {ok: false, code: 'LIVEOS_UNKNOWN_CALL'});
  assert.deepEqual(createLiveOs({liveOsCall: () => { throw new Error('native gone'); }}).call('a'), {ok: false, code: LIVEOS_CALL_FAILED});
  assert.deepEqual(await createLiveOs({liveOsCallAsync: async () => { throw new Error('x'); }}).callAsync('a'), {ok: false, code: LIVEOS_CALL_FAILED});
  for (const raw of [undefined, 42, '', 'not json', '[1]', 'null', '"text"']) {
    assert.deepEqual(decodeAnswer(raw), {ok: false, code: LIVEOS_BAD_ANSWER}, String(raw));
  }
  assert.deepEqual(decodeAnswer('{"ok":false}'), {ok: false, code: LIVEOS_CALL_FAILED});
});

test('arguments that cannot be serialized never reach native', () => {
  let calls = 0;
  const liveOs = createLiveOs({liveOsCall: () => { calls += 1; return '{}'; }});
  const cyclic = {}; cyclic.self = cyclic;
  assert.deepEqual(liveOs.call('state.put', cyclic), {ok: false, code: LIVEOS_BAD_ARGS});
  assert.deepEqual(liveOs.call('state.put', {n: 1n}), {ok: false, code: LIVEOS_BAD_ARGS});
  assert.equal(calls, 0);
});

test('only the sync or only the async function: the other path answers LIVEOS_UNAVAILABLE', async () => {
  const syncOnly = createLiveOs({liveOsCall: () => '{"ok":true}'});
  assert.deepEqual(await syncOnly.callAsync('a'), {ok: false, code: LIVEOS_UNAVAILABLE});
  const asyncOnly = createLiveOs({liveOsCallAsync: async () => '{"ok":true}'});
  assert.equal(asyncOnly.available(), true);
  assert.deepEqual(asyncOnly.call('a'), {ok: false, code: LIVEOS_UNAVAILABLE});
});

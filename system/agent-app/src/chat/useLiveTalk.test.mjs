import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {setImmediate as nextTurn} from 'node:timers/promises';

const runtime = {current: null, native: null};
globalThis[Symbol.for('taku.live-talk.lifecycle-test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.live-talk.lifecycle-test')];\n${source}`)}`;
const hookUrl = new URL('./useLiveTalk.ts', import.meta.url).href;
const react = mock(`
  export const useRef = initial => runtime.current.ref(initial);
  export const useState = initial => runtime.current.state(initial);
  export const useCallback = (callback, dependencies) => runtime.current.memo(callback, dependencies);
  export const useEffect = (effect, dependencies) => runtime.current.effect(effect, dependencies);
`);
const expo = mock('export const requireOptionalNativeModule = () => new Proxy({}, {get: (_target, key) => runtime.native[key]});');
registerHooks({resolve(specifier, context, nextResolve) {
  if (context.parentURL === hookUrl && specifier === 'react') return {url: react, shortCircuit: true};
  if (context.parentURL === hookUrl && specifier === 'expo') return {url: expo, shortCircuit: true};
  return nextResolve(specifier, context);
}});
const {useLiveTalk, getLiveProvider, setLiveProvider, engineLabel, nextVisionMode, otherFacing, taskHint, DEFAULT_CALL_VISION, DEFAULT_LIVE_PROVIDER} = await import('./useLiveTalk.ts');
const same = (a, b) => a.length === b.length && a.every((value, index) => Object.is(value, b[index]));
let sequence = 0;
const snapshot = (threadId, active = true, revision = ++sequence, sessionId = 'live-1') => ({liveTalk: {
  sessionId, sequence: revision, threadId, lifecycle: active ? 'active' : 'closed', provider: 'fal-grok', muted: false,
  capturing: true, levels: [], playback: {state: 'stopped'}, input: null, output: null, task: null, error: null,
}});

function environment(t, threadId = '', extra = {}, options = {}) {
  const actions = [], selected = [], listeners = new Set(), visionListeners = new Set();
  let current = snapshot(null, false), initialResolve;
  const initial = new Promise(resolve => { initialResolve = resolve; });
  runtime.native = {
    liveState: () => initial,
    liveAction: async (method, params) => { actions.push([method, JSON.parse(params)]); return '{"ok":true}'; },
    addListener: (event, listener) => {
      const set = event === 'onLiveVision' ? visionListeners : listeners;
      set.add(listener); return {remove: () => set.delete(listener)};
    },
    ...extra,
  };
  const select = id => { selected.push(id); host.threadId = id; host.dirty = true; };
  const host = {
    threadId, loading: false, slots: [], queued: [], index: 0, dirty: true, result: null,
    ref(initialValue) { return this.slots[this.index++] ??= {current: initialValue}; },
    state(initialValue) {
      const index = this.index++;
      const slot = this.slots[index] ??= {value: initialValue, set: value => { slot.value = value; this.dirty = true; }};
      return [slot.value, slot.set];
    },
    memo(value, dependencies) {
      const index = this.index++, previous = this.slots[index];
      if (previous && same(previous.dependencies, dependencies)) return previous.value;
      this.slots[index] = {value, dependencies}; return value;
    },
    effect(effect, dependencies) {
      const index = this.index++, previous = this.slots[index];
      if (previous && same(previous.dependencies, dependencies)) return;
      const slot = this.slots[index] = {dependencies, cleanup: previous?.cleanup};
      this.queued.push(() => { slot.cleanup?.(); slot.cleanup = effect(); });
    },
    render: function useLiveTalkRender() {
      this.index = 0; this.dirty = false; runtime.current = this;
      this.result = useLiveTalk(this.threadId, this.loading, select, options);
      runtime.current = null;
      for (const effect of this.queued.splice(0)) effect();
    },
    remove() { for (const slot of this.slots) slot.cleanup?.(); },
  };
  host.render(); t.after(() => host.remove());
  return {
    host, actions, selected, listeners, visionListeners,
    emitVision(value) { for (const listener of visionListeners) listener({json: JSON.stringify(value)}); },
    emit(value) { current = value; for (const listener of listeners) listener({json: JSON.stringify(current)}); },
    initial(value) { initialResolve(JSON.stringify(value)); },
    async settle() {
      for (let i = 0; i < 10; i++) { await nextTurn(); if (!host.dirty) return; host.render(); }
      assert.fail('Live Talk hook did not settle');
    },
  };
}

test('empty chat survives null thread and adopts its first lazily created conversation without stopping', async t => {
  const env = environment(t);
  await env.host.result.start();
  const connecting = snapshot(null);
  env.emit({liveTalk: {...connecting.liveTalk, lifecycle: 'connecting', provider: null}}); await env.settle();
  assert.equal(env.host.result.active, true);
  assert.equal(env.host.result.state.provider, null);
  assert.deepEqual(env.actions, [['assistant/live-start', {threadId: ''}]]);
  const connected = snapshot('first-thread');
  env.emit({liveTalk: {...connected.liveTalk, provider: 'gemini-live'}}); await env.settle();
  assert.equal(env.host.result.state.provider, 'gemini-live');
  assert.deepEqual(env.selected, ['first-thread']);
  assert.equal(env.host.result.active, true);
  assert.equal(env.actions.length, 1);
});

test('mounted old chat cannot cancel or redirect the native Keep talking handoff', async t => {
  const env = environment(t, 'old-thread');
  env.emit(snapshot(null)); await env.settle();
  env.emit(snapshot('new-thread')); await env.settle();
  assert.deepEqual(env.actions, []);
  assert.deepEqual(env.selected, []);
  // Native onOpenThread arrives after the 820ms transition.
  env.host.threadId = 'new-thread'; env.host.render(); await env.settle();
  assert.equal(env.host.result.active, true);
  assert.deepEqual(env.actions, []);
});

test('explicit stop ends Live Talk while unmount only removes its subscription', async t => {
  const env = environment(t, 'current');
  env.emit(snapshot('current')); await env.settle();
  env.host.result.stop(); await env.settle();
  assert.deepEqual(env.actions, [['assistant/live-stop', {sessionId: 'live-1'}]]);
  env.host.remove(); await env.settle();
  assert.equal(env.listeners.size, 0);
  assert.equal(env.actions.length, 1);
});

test('delayed initial state cannot overwrite a native handoff event', async t => {
  const env = environment(t, 'old');
  const initial = snapshot('old', false);
  env.emit(snapshot('new')); await env.settle();
  env.initial(initial); await env.settle();
  assert.equal(env.host.result.state.threadId, 'new');
  assert.equal(env.host.result.active, false);
  assert.deepEqual(env.actions, []);
});

test('inactive and loading empty chats do not adopt stale conversations', async t => {
  const env = environment(t);
  env.emit(snapshot('old', false)); await env.settle();
  assert.deepEqual(env.selected, []);
  env.host.loading = true; env.host.render();
  env.emit(snapshot('new')); await env.settle();
  assert.deepEqual(env.selected, []);
  env.host.loading = false; env.host.render(); await env.settle();
  assert.deepEqual(env.selected, ['new']);
});

test('switching away from an owned conversation stops only that conversation', async t => {
  const env = environment(t, 'current');
  env.emit(snapshot('current')); await env.settle();
  await env.host.result.toggleMic();
  env.host.threadId = 'next'; env.host.render(); await env.settle();
  assert.equal(env.host.result.active, false);
  assert.deepEqual(env.actions, [['assistant/live-set-mic', {sessionId: 'live-1', muted: true}], ['assistant/live-stop', {sessionId: 'live-1'}]]);
});

test('a late closed snapshot cannot overwrite a newer session', async t => {
  const env = environment(t, 'current');
  const previous = snapshot('current', false, undefined, 'old');
  env.emit(snapshot('current', true, undefined, 'new')); await env.settle();
  env.emit(previous); await env.settle();
  env.host.result.stop(); await env.settle();
  assert.deepEqual(env.actions, [['assistant/live-stop', {sessionId: 'new'}]]);
});

// ---- Live Talk vision (camera / screen / voice only) and the Live 4 / FAL engine switch ----

function visionNative(calls, overrides = {}) {
  return {
    setVisionMode: async (sessionId, mode, facing) => {
      calls.push([sessionId, mode, facing]);
      return JSON.stringify({mode, facing, sessionId: mode === 'off' ? sessionId : sessionId, frames: 0, dropped: 0, error: null, transport: true, backend: 'ok'});
    },
    liveVisionState: async () => JSON.stringify({mode: 'off', facing: 'back', sessionId: null}),
    ...overrides,
  };
}

test('the call button opens Live Talk with the back camera once the session exists', async t => {
  const calls = [], asked = [];
  const env = environment(t, 'current', visionNative(calls), {requestCamera: async () => { asked.push('camera'); return true; }});
  assert.deepEqual(DEFAULT_CALL_VISION, {mode: 'camera', facing: 'back'});
  const started = env.host.result.start(DEFAULT_CALL_VISION);
  env.emit(snapshot('current')); await env.settle();
  await started; await env.settle();
  assert.deepEqual(env.actions, [['assistant/live-start', {threadId: 'current'}]]);
  assert.deepEqual(calls, [['live-1', 'camera', 'back']]);
  assert.deepEqual(asked, ['camera']);
  assert.equal(env.host.result.vision.mode, 'camera');
  assert.equal(env.host.result.vision.facing, 'back');
});

test('a plain start (reconnect) never turns the camera on', async t => {
  const calls = [];
  const env = environment(t, 'current', visionNative(calls));
  await env.host.result.start();
  env.emit(snapshot('current')); await env.settle();
  assert.deepEqual(calls, []);
  assert.equal(env.host.result.vision.mode, 'off');
});

test('starting while a call is already open still applies the default camera', async t => {
  const calls = [];
  const env = environment(t, 'current', visionNative(calls));
  env.emit(snapshot('current')); await env.settle();
  await env.host.result.start(DEFAULT_CALL_VISION); await env.settle();
  assert.deepEqual(calls, [['live-1', 'camera', 'back']]);
});

test('a refused camera permission keeps the call voice only and says why', async t => {
  const calls = [];
  const env = environment(t, 'current', visionNative(calls), {requestCamera: async () => false});
  env.emit(snapshot('current')); await env.settle();
  const result = await env.host.result.setVisionMode('camera'); await env.settle();
  assert.deepEqual(calls, []);
  assert.equal(result.mode, 'off');
  assert.equal(env.host.result.vision.error, 'CAMERA_PERMISSION');
});

test('flip, screen and voice only each reach native with the current session', async t => {
  const calls = [];
  const env = environment(t, 'current', visionNative(calls));
  env.emit(snapshot('current')); await env.settle();
  await env.host.result.setVisionMode('camera', 'back'); await env.settle();
  await env.host.result.flipCamera(); await env.settle();
  assert.equal(env.host.result.vision.facing, 'front');
  await env.host.result.flipCamera(); await env.settle();
  await env.host.result.setVisionMode('screen'); await env.settle();
  assert.equal(env.host.result.vision.mode, 'screen');
  await env.host.result.setVisionMode('off'); await env.settle();
  assert.deepEqual(calls, [
    ['live-1', 'camera', 'back'], ['live-1', 'camera', 'front'], ['live-1', 'camera', 'back'],
    ['live-1', 'screen', 'back'], ['live-1', 'off', 'back'],
  ]);
  assert.equal(env.host.result.vision.mode, 'off');
});

test('native vision events update the sheet and a closed call shows no stale camera', async t => {
  const calls = [];
  const env = environment(t, 'current', visionNative(calls));
  env.emit(snapshot('current')); await env.settle();
  env.emitVision({mode: 'screen', facing: 'back', sessionId: 'live-1', frames: 3, dropped: 0, error: null, transport: true}); await env.settle();
  assert.equal(env.host.result.vision.mode, 'screen');
  assert.equal(env.host.result.vision.frames, 3);
  env.emit(snapshot('current', false)); await env.settle();
  assert.equal(env.host.result.active, false);
  assert.equal(env.host.result.vision.mode, 'off');
  assert.equal(env.visionListeners.size, 1);
  env.host.remove();
  assert.equal(env.visionListeners.size, 0);
});

test('vision of another session is never shown for the current call', async t => {
  const env = environment(t, 'current', visionNative([]));
  env.emit(snapshot('current')); await env.settle();
  env.emitVision({mode: 'camera', facing: 'front', sessionId: 'old-session'}); await env.settle();
  assert.equal(env.host.result.vision.mode, 'off');
  assert.equal(env.host.result.vision.facing, 'front');
});

test('an older native build without vision degrades to voice only without throwing', async t => {
  const env = environment(t, 'current');
  env.emit(snapshot('current')); await env.settle();
  assert.equal(env.host.result.vision.supported, false);
  const result = await env.host.result.setVisionMode('camera'); await env.settle();
  assert.equal(result.mode, 'off');
  assert.equal(result.supported, false);
  assert.equal(env.visionListeners.size, 0);
});

test('engine switch: Gemini Live 4 by default, FAL AI on request, older builds fall back', async t => {
  const env = environment(t, 'current');
  assert.deepEqual(await getLiveProvider(), {provider: DEFAULT_LIVE_PROVIDER, source: 'default'});
  await assert.rejects(setLiveProvider('fal-grok'), error => error.code === 'PROVIDER_UNSUPPORTED');
  const chosen = [];
  runtime.native.getLiveProvider = async () => JSON.stringify({provider: 'gemini-live', source: 'assistant'});
  runtime.native.setLiveProvider = async provider => { chosen.push(provider); return JSON.stringify({provider, source: 'audio'}); };
  assert.deepEqual(await getLiveProvider(), {provider: 'gemini-live', source: 'assistant'});
  assert.deepEqual(await setLiveProvider('fal-grok'), {provider: 'fal-grok', source: 'audio'});
  assert.deepEqual(chosen, ['fal-grok']);
  await assert.rejects(setLiveProvider('openai-realtime'), /Unknown Live Talk provider/);
  runtime.native.getLiveProvider = async () => JSON.stringify({provider: 'mystery'});
  assert.equal((await getLiveProvider()).provider, 'gemini-live');
  void env;
});

test('call sheet helpers: engine badge names, flip, mode cycle and task pill', () => {
  assert.equal(engineLabel('gemini-live'), 'Gemini Live 4');
  assert.equal(engineLabel('fal-grok'), 'FAL AI');
  assert.equal(engineLabel(null), null);
  assert.equal(otherFacing('back'), 'front');
  assert.equal(otherFacing('front'), 'back');
  assert.deepEqual(['camera', 'screen', 'off'].map(nextVisionMode), ['screen', 'off', 'camera']);
  assert.equal(taskHint(null), null);
  assert.deepEqual(taskHint({state: 'running'}), {state: 'running', busy: true});
  assert.deepEqual(taskHint({state: 'submitting'}), {state: 'submitting', busy: true});
  assert.deepEqual(taskHint({state: 'completed'}), {state: 'completed', busy: false});
  assert.deepEqual(taskHint({state: 'needs_user'}), {state: 'needs_user', busy: false});
});

test('a refused screen share keeps the current mode and reports the refusal', async t => {
  const calls = [];
  const env = environment(t, 'current', visionNative(calls, {
    setVisionMode: async (sessionId, mode, facing) => {
      calls.push([sessionId, mode, facing]);
      if (mode === 'screen') throw Object.assign(new Error('denied'), {code: 'SCREEN_DENIED'});
      return JSON.stringify({mode, facing, sessionId, transport: true, backend: 'ok'});
    },
  }));
  env.emit(snapshot('current')); await env.settle();
  await env.host.result.setVisionMode('camera'); await env.settle();
  await env.host.result.setVisionMode('screen'); await env.settle();
  assert.equal(env.host.result.vision.mode, 'camera');
  assert.equal(env.host.result.vision.error, 'SCREEN_DENIED');
});

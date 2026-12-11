import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';

// The card hook with React's effect host and the native bridge replaced; everything else is real.
const runtime = {current: null, sequence: 0, calls: [], callAgent: null, subscribeMatter: () => ({remove() {}})};
globalThis[Symbol.for('taku.genui.hook-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.genui.hook-test')];";
const mock = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const mocks = new Map([
  ['react', mock(`export const useMemo = compute => compute();
    export const useEffect = (effect, dependencies) => runtime.current.effect(effect, dependencies);
    export const useLayoutEffect = useEffect;`)],
  ['zustand', mock('export const useStore = (store, select) => select(store.getState());')],
  ['react-native', mock(`export const AppState = {currentState: 'active', addEventListener() { return {remove() {}}; }};`)],
  ['@react-native-async-storage/async-storage', mock(`export default {getItem: async () => null, setItem: async () => {},
    removeItem: async () => {}, getAllKeys: async () => [], multiRemove: async () => {}};`)],
  ['../native/agent', mock(`export const callAgent = (...args) => runtime.callAgent(...args);
    export const newRequestId = () => \`request-\${++runtime.sequence}\`;
    export const subscribeMatter = (...args) => runtime.subscribeMatter(...args);
    export class AgentGatewayError extends Error { constructor(message, code = 'GATEWAY_UNAVAILABLE') { super(message); this.code = code; } }`)],
]);
const hookOnly = new Set(['react', 'zustand']);
const hookUrl = new URL('./useGenUi.ts', import.meta.url).href;
registerHooks({resolve(specifier, context, nextResolve) {
  if (mocks.has(specifier) && (!hookOnly.has(specifier) || context.parentURL === hookUrl))
    return {url: mocks.get(specifier), shortCircuit: true};
  if (specifier.startsWith('.') && !/\.[a-z]+$/.test(specifier)) return nextResolve(`${specifier}.ts`, context);
  return nextResolve(specifier, context);
}});

const {useGenUiCard, needsJevSetup} = await import('./useGenUi.ts');

const {mainReply, matterSnapshot, primary} = await import('../model/mainReplyFixtures.mjs');

const settle = () => new Promise(resolve => setTimeout(resolve, 20));

function mount(threadId, presentation) {
  const mounted = {
    slots: [], queued: [], index: 0, result: null, presentation,
    effect(effect, dependencies) {
      const index = this.index++, previous = this.slots[index];
      if (previous && dependencies.every((value, at) => Object.is(value, previous.dependencies[at]))) return;
      this.slots[index] = {dependencies, cleanup: previous?.cleanup};
      this.queued.push(() => {
        this.slots[index].cleanup?.();
        this.slots[index].cleanup = effect();
      });
    },
    Render(nextPresentation) {
      if (nextPresentation) this.presentation = nextPresentation;
      this.index = 0;
      runtime.current = this;
      this.result = useGenUiCard(threadId, this.presentation, true);
      runtime.current = null;
      for (const run of this.queued.splice(0)) run();
      return this;
    },
    unmount() { for (const slot of this.slots) slot.cleanup?.(); },
  };
  return mounted.Render();
}

function nativeCalls(reply, {cardView} = {}) {
  runtime.calls = [];
  runtime.callAgent = async (method, params) => {
    runtime.calls.push([method, params]);
    if (method === 'readMatter') return {snapshot: matterSnapshot(reply, 2, {
      cardView: {matterId: `${reply.provenance.threadId}/${reply.key}`, uiRevision: 1, ui: cardView ?? {}}})};
    return {};
  };
}

test('only a Jev that was never set up asks for its setup page; one switched off is respected', () => {
  assert.equal(needsJevSetup('jev-jev_not_configured'), true);
  for (const other of ['', 'jev-jev_disabled', 'jev-timeout', 'jev-gateway_unavailable', 'llm-jev_not_configured', 'invalid-layout'])
    assert.equal(needsJevSetup(other), false, other);
});

test('a streaming card waits for native completion before loading its saved state', async () => {
  const streaming = mainReply('completion-thread', 'completion-card', 1, 'streaming');
  runtime.calls = [];
  runtime.callAgent = async () => { throw Object.assign(new Error('not admitted'), {code: 'MATTER_UNAVAILABLE'}); };
  const mounted = mount('completion-thread', primary(streaming));
  await settle();
  mounted.Render();
  assert.equal(mounted.result.hydrated, false);
  assert.equal(mounted.result.hydrationError, '');
  const completed = mainReply('completion-thread', 'completion-card', 2, 'completed');
  nativeCalls(completed);
  mounted.Render(primary(completed));
  mounted.Render();
  await settle();
  mounted.Render();
  assert.equal(mounted.result.hydrated, true);
  assert.equal(mounted.result.hydrationError, '');
  mounted.unmount();
});

test('a finished reply whose card cannot be read for another reason reports it and offers Retry', async () => {
  const reply = mainReply('denied-thread', 'denied-card', 1, 'completed');
  runtime.calls = [];
  runtime.callAgent = async () => { throw Object.assign(new Error('lease revoked'), {code: 'LEASE_REVOKED'}); };
  const mounted = mount('denied-thread', primary(reply));
  await settle();
  mounted.Render();
  assert.equal(mounted.result.hydrated, false);
  assert.equal(mounted.result.hydrationError, 'LEASE_REVOKED', 'only a not-yet-projected record is retried quietly');
  nativeCalls(reply);
  await mounted.result.retry();
  mounted.Render();
  assert.equal(mounted.result.hydrated, true);
  assert.equal(mounted.result.hydrationError, '');
  mounted.unmount();
});

test('a finished reply whose card record is missing shows no error and loads it quietly once it appears', async t => {
  t.mock.timers.enable({apis: ['setTimeout']});
  const reply = mainReply('quiet-thread', 'quiet-card', 1, 'completed');
  runtime.calls = [];
  runtime.callAgent = async () => { throw Object.assign(new Error('not projected yet'), {code: 'MATTER_UNAVAILABLE'}); };
  const mounted = mount('quiet-thread', primary(reply));
  for (let i = 0; i < 5; i++) await Promise.resolve();
  await new Promise(resolve => setImmediate(resolve));
  mounted.Render();
  assert.equal(mounted.result.hydrated, false);
  assert.equal(mounted.result.hydrationError, '', 'the complete reply is not reported as a failed load');
  nativeCalls(reply);
  t.mock.timers.tick(1000);
  for (let i = 0; i < 5; i++) await new Promise(resolve => setImmediate(resolve));
  mounted.Render();
  assert.equal(mounted.result.hydrated, true);
  assert.equal(mounted.result.hydrationError, '');
  mounted.unmount();
});

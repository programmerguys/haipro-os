import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';

const runtime = {current: null};
globalThis[Symbol.for('taku.controller.route-test')] = runtime;
const mock = source => `data:text/javascript,${encodeURIComponent(`const runtime = globalThis[Symbol.for('taku.controller.route-test')];\n${source}`)}`;
const mocks = new Map([
  ['react', mock(`export const useState = initial => runtime.current.state(initial);
    export const useRef = initial => runtime.current.ref(initial);
    export const useMemo = (compute, dependencies) => runtime.current.memo(compute, dependencies);
    export const useCallback = (callback, dependencies) => runtime.current.memo(() => callback, dependencies);
    export const useEffect = (effect, dependencies) => runtime.current.effect(effect, dependencies);`)],
  ['react-native', mock(`export const AppState = {currentState: 'active', addEventListener() {return {remove() {}};}};
    export const BackHandler = {addEventListener() {return {remove() {}};}};`)],
  ['expo-localization', mock(`export const useLocales = () => [{languageCode: 'en'}];`)],
  ['../native/composerPicker', mock(`export const pickComposerAttachment = async () => null;
    export const onComposerAttachment = listener => {
      runtime.attachmentListeners.add(listener);
      return {remove() {runtime.attachmentListeners.delete(listener);}};
    };`)],
  ['@react-native-async-storage/async-storage', mock(`export default {
    getItem: async key => runtime.storage.get(key) || null, // as the library: an empty string reads back as null
    getAllKeys: async () => [...runtime.storage.keys()],
    setItem: async (key, value) => {runtime.storage.set(key, value);},
    removeItem: async key => {runtime.events.push(['remove', key]); runtime.storage.delete(key);},
  };`)],
  ['../native/agent', mock(`export const callAgent = (...args) => runtime.callAgent(...args);
    export const newRequestId = () => runtime.editId?.() ?? 'request-' + ++runtime.sequence;
    export const launchThreadId = () => runtime.threadId;
    export const onOpenThread = listener => {runtime.openListeners.add(listener); return {remove() {runtime.openListeners.delete(listener);}};};
    export const selectConversation = id => {runtime.selections.push(id || null); runtime.threadId = id || '';};
    export const setHandoffCandidate = report => {runtime.handoffs.push(report.threadId || null); runtime.sending = report.sending;};
    export const subscribeSession = () => ({remove() {}});
    export const watchConversationVisible = listener => {
      runtime.visibilityListeners.add(listener); listener(runtime.conversationStarted);
      return {remove() {runtime.visibilityListeners.delete(listener);}};
    };
    export const closeAgent = async () => {runtime.closes++;};
    export class AgentGatewayError extends Error {constructor(message, code = 'GATEWAY_UNAVAILABLE') {super(message); this.code = code;}};`)],
]);
const hookUrl = new URL('./useAgentController.ts', import.meta.url).href;
registerHooks({resolve(specifier, context, nextResolve) {
  if (mocks.has(specifier) && (specifier !== 'react' || context.parentURL === hookUrl))
    return {url: mocks.get(specifier), shortCircuit: true};
  if (specifier.startsWith('.') && !/\.[a-z]+$/.test(specifier)) return nextResolve(`${specifier}.ts`, context);
  return nextResolve(specifier, context);
}});
const {useAgentController} = await import('./useAgentController.ts');

const pendingKey = id => `taku.agent.pending.v1.${id}`;
const draftKey = id => `taku.agent.draft.v1.${id}`;
const accepted = args => ({threadId: 'thread-a', requestId: args.requestId, state: 'queued'});
const deferred = () => {let resolve; const promise = new Promise(yes => {resolve = yes;}); return {promise, resolve};};

function reset(t) {
  Object.assign(runtime, {sequence: 0, storage: new Map(), drafts: new Map(), receipts: new Map(),
    events: [], calls: [], lookups: [], completed: [], handoffs: [], selections: [], closes: 0, conversationStarted: true, visibilityListeners: new Set(), openListeners: new Set(), attachmentListeners: new Set(), threadId: 'thread-a',
    mounts: [], receipt: async args => accepted(args)});
  runtime.callAgent = async (action, params = {}) => {
    const threadId = params.threadId;
    const snapshot = () => runtime.drafts.get(threadId) || {threadId, revision: '', text: '', attachments: []};
    if (action === 'composer/read') return snapshot();
    if (action === 'composer/write' || action === 'composer/import') {
      const next = {...snapshot(), text: params.text, revision: `draft-${++runtime.sequence}`};
      runtime.drafts.set(threadId, next);
      return next;
    }
    if (action === 'composer/preserveDraft') {
      const current = snapshot();
      const recovery = current.recovery ?? [];
      const next = recovery.some(item => item.id === params.recoveryId) ? current : {...current, recovery: [...recovery,
        {id: params.recoveryId, text: params.text, status: 'saved-draft', attachments: []}]};
      runtime.drafts.set(threadId, next);
      return next;
    }
    if (action === 'composer/plugin/add' || action === 'composer/plugin/remove') {
      const current = snapshot();
      assert.equal(params.expectedRevision, current.revision);
      const others = (current.plugins ?? []).filter(plugin => plugin.id !== params.pluginId);
      const plugins = action === 'composer/plugin/add' ? [...others, {id: params.pluginId, name: params.pluginId.toUpperCase()}] : others;
      const next = {...current, plugins, revision: `draft-${++runtime.sequence}`};
      runtime.drafts.set(threadId, next);
      return next;
    }
    if (action === 'composer/submit') {
      const args = {...params, text: snapshot().text};
      assert.equal(params.revision, snapshot().revision);
      runtime.calls.push(args);
      const receipt = await runtime.receipt(args);
      runtime.receipts.set(args.requestId, receipt);
      if (receipt.state === 'queued') {
        runtime.completed.push({...args, threadId: receipt.threadId});
        if (snapshot().revision === params.revision) runtime.drafts.set(threadId, {...snapshot(), text: '', revision: `draft-${++runtime.sequence}`});
      }
      return receipt;
    }
    if (action === 'composer/receipt') {
      runtime.lookups.push(params);
      if (params.action) return runtime.receipt(params);
      return runtime.receipts.get(params.requestId) || {threadId, requestId: params.requestId, state: 'missing'};
    }
    if (action === 'composer/settle') return runtime.receipts.get(params.requestId) || {threadId, requestId: params.requestId, state: 'missing'};
    if (action === 'createThread') { runtime.events.push(['createThread']); return {thread: {id: 'thread-new'}}; }
    if (action === 'composer/move') {
      const moved = {...snapshot(), threadId: params.targetThreadId, revision: `draft-${++runtime.sequence}`};
      runtime.drafts.delete(threadId); runtime.drafts.set(params.targetThreadId, moved);
      return moved;
    }
    if (action === 'listThreads') return {threads: [{id: 'thread-a'}, {id: 'thread-b'}]};
    if (action === 'readSession') return {native: {ready: true}, historyComplete: true,
      thread: {id: params.threadId, turns: runtime.completed.filter(item => item.threadId === params.threadId).map(item => ({
        id: `turn-${item.requestId}`, status: 'completed', items: [
          {id: `user-${item.requestId}`, type: 'userMessage', content: [{type: 'text', text: item.text}]},
          {id: `answer-${item.requestId}`, type: 'agentMessage', text: 'Completed'},
        ],
      }))}};
    return {};
  };
  t.after(() => {for (const mounted of runtime.mounts) mounted.unmount();});
}

function mount(options) {
  const host = {
    slots: [], queued: [], index: 0, dirty: true, active: true, result: null,
    state(initial) {
      const at = this.index++;
      if (!this.slots[at]) this.slots[at] = {value: typeof initial === 'function' ? initial() : initial};
      const slot = this.slots[at];
      return [slot.value, next => {
        const value = typeof next === 'function' ? next(slot.value) : next;
        if (!Object.is(value, slot.value)) {slot.value = value; this.dirty = true;}
      }];
    },
    ref(initial) {
      const at = this.index++;
      if (!this.slots[at]) this.slots[at] = {current: initial};
      return this.slots[at];
    },
    memo(compute, dependencies) {
      const at = this.index++, previous = this.slots[at];
      if (!previous || dependencies.some((value, i) => !Object.is(value, previous.dependencies[i])))
        this.slots[at] = {value: compute(), dependencies};
      return this.slots[at].value;
    },
    effect(effect, dependencies) {
      const at = this.index++, previous = this.slots[at];
      if (previous && dependencies.every((value, i) => Object.is(value, previous.dependencies[i]))) return;
      this.slots[at] = {dependencies, cleanup: previous?.cleanup};
      this.queued.push(() => {this.slots[at].cleanup?.(); this.slots[at].cleanup = effect();});
    },
    Render() {
      this.index = 0; this.dirty = false; runtime.current = this;
      this.result = useAgentController(options); runtime.current = null;
      for (const effect of this.queued.splice(0)) effect();
    },
    unmount() {
      if (!this.active) return;
      this.active = false;
      for (const slot of this.slots) slot.cleanup?.();
    },
  };
  runtime.mounts.push(host);
  host.Render();
  return host;
}

async function flush(host) {
  for (let i = 0; i < 20; i++) {
    await new Promise(resolve => setImmediate(resolve));
    if (host.active && host.dirty) host.Render();
  }
}
async function send(host, text) {
  assert.equal(host.result.onDraftChange(text), true);
  await flush(host);
  host.result.onSend();
  await flush(host);
}
test('a send in flight names its conversation for the island handoff, and an idle one clears it', async t => {
  reset(t);
  const gate = deferred(); runtime.receipt = () => gate.promise;
  const host = mount(); await flush(host);
  assert.equal(runtime.handoffs.at(-1), null);
  assert.equal(host.result.onDraftChange('Plan the trip'), true); await flush(host);
  host.result.onSend(); await flush(host);
  assert.equal(runtime.handoffs.at(-1), 'thread-a');
  assert.equal(runtime.sending, true, 'native knows a send is in flight');
  gate.resolve(accepted(runtime.calls[0])); await flush(host);
  runtime.completed.push({threadId: 'thread-a', requestId: runtime.calls[0].requestId, text: 'Plan the trip'});
  host.result.onRefresh(); await flush(host);
  assert.equal(runtime.handoffs.at(-1), null);
  assert.equal(runtime.sending, false);
  host.unmount();
  assert.equal(runtime.handoffs.at(-1), null);
});

test('New task creates a separate conversation without changing TAKU', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const host = mount(); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  host.result.onCreateTaskThread(); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.isMainChat], ['thread-a', 'thread-new', false]);
  assert.equal(runtime.threadId, 'thread-new', 'native selection follows');
});

test('New task during a send opens once the send ends instead of being dropped', async t => {
  reset(t);
  const gate = deferred(); runtime.receipt = () => gate.promise;
  const host = mount(); await flush(host);
  assert.equal(host.result.onDraftChange('Plan the trip'), true); await flush(host);
  host.result.onSend(); await flush(host);
  host.result.onCreateTaskThread(); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a', 'the send keeps its conversation until it is delivered');
  assert.equal(runtime.events.some(([name]) => name === 'createThread'), false);
  gate.resolve(accepted(runtime.calls[0])); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-new');
  assert.equal(runtime.threadId, 'thread-new');
});

test('every outside open is counted, reopening the selected conversation included', async t => {
  reset(t);
  const host = mount(); await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  assert.equal(host.result.externalOpens, 0);
  // The island card reopens the conversation that is already selected: no thread change to watch.
  runtime.threadId = 'thread-a';
  for (const listener of runtime.openListeners) listener('thread-a');
  await flush(host);
  assert.equal(host.result.draftSessionId, 'thread-a');
  assert.equal(host.result.externalOpens, 1);
  // A refused route still asks the chat to come forward and show its error.
  for (const listener of runtime.openListeners) listener('thread-a', new Error('Conversation unavailable'));
  await flush(host);
  assert.equal(host.result.externalOpens, 2);
});

test('an unresolved legacy draft stays out of the composer until its receipt confirms failure', async t => {
  reset(t);
  const pending = {threadId: 'thread-a', requestId: 'legacy-send', text: 'Unconfirmed draft', action: 'sendMessage'};
  runtime.storage.set(pendingKey(pending.threadId), JSON.stringify(pending));
  runtime.storage.set(draftKey(pending.threadId), pending.text);
  runtime.receipt = async () => ({...pending, state: 'missing'});
  const host = mount(); await flush(host);
  assert.equal(host.result.draft, '');
  runtime.receipt = async () => ({...pending, state: 'notSent', code: 'MODEL_UNAVAILABLE'});
  host.result.onRetrySubmission(); await flush(host);
  assert.equal(host.result.draft, pending.text);
  assert.equal(runtime.storage.has(pendingKey(pending.threadId)), false);
  assert.deepEqual(runtime.calls, []);
});

for (const matches of [true, false]) {
  test(`unconfirmed delivery uses gateway text only for the same request (matches=${matches})`, async t => {
    reset(t);
    const pending = {threadId: 'thread-a', action: 'sendMessage', requestId: 'old-id', draftRevision: 'r1',
      text: 'Ask\n\n[taku.menu-context/1]\nlegacy OCR', attachmentIds: ['photo'], baselineTurnIds: ['prior-turn']};
    runtime.storage.set(pendingKey('thread-a'), JSON.stringify(pending));
    runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'r1', text: '', attachments: [],
      pendingReceipts: [{...pending, revision: 'r1', text: 'Ask', requestId: matches ? 'old-id' : 'other-id'}]});
    runtime.receipts.set('old-id', {threadId: 'thread-a', requestId: 'old-id', state: 'deliveryUnknown'});
    const host = mount(); await flush(host);
    const expected = matches ? 'Ask' : pending.text;
    assert.deepEqual(host.result.pendingSubmission, {...pending, text: expected});
    assert.equal(host.result.optimisticSubmissions.find(item => item.requestId === 'old-id').text, expected);
  });
}

test('an accepted legacy receipt preserves a different follow-up draft', async t => {
  reset(t);
  const pending = {threadId: 'thread-a', requestId: 'legacy-send', text: 'Already delivered', action: 'sendMessage'};
  const followup = 'A new unsent edit';
  runtime.storage.set(pendingKey(pending.threadId), JSON.stringify(pending));
  runtime.storage.set(draftKey(pending.threadId), followup);
  const host = mount(); await flush(host);
  assert.equal(host.result.draft, followup);
  assert.deepEqual(runtime.calls, []);
});

test('an archived unconfirmed message survives an interrupted migration without a resend', async t => {
  reset(t);
  const requestId = '85036b24-6662-4b42-9da2-de71f7a30d04';
  const key = `taku.agent.unconfirmed.v1.thread-a.${requestId}`;
  const text = 'Keep the unconfirmed message after upgrading';
  runtime.storage.set(key, JSON.stringify({threadId: 'thread-a', requestId, text}));
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    const result = await gateway(action, params);
    if (action === 'composer/preserveDraft') throw new Error('Reply was lost after persistence');
    return result;
  };
  const first = mount(); await flush(first);
  assert.equal(runtime.storage.has(key), true);
  first.unmount();
  runtime.callAgent = gateway;
  const restored = mount(); await flush(restored);
  assert.equal(runtime.storage.has(key), false);
  assert.deepEqual(runtime.drafts.get('thread-a')?.recovery.map(item => [item.id, item.text]), [[requestId, text]]);
  assert.deepEqual(runtime.calls, []);
});

test('a recovered attachment event reloads the current saved draft and unsubscribes on unmount', async t => {
  reset(t);
  const host = mount(); await flush(host);
  const attachment = {id: 'photo-a', name: 'Photo.jpg', mime: 'image/jpeg', size: 1234};
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'after-picker', text: 'Saved caption', attachments: [attachment]});
  assert.equal(runtime.attachmentListeners.size, 1);
  for (const listener of runtime.attachmentListeners) listener('thread-a');
  await flush(host);
  assert.equal(host.result.draft, 'Saved caption');
  assert.equal(host.result.draftRevision, 'after-picker');
  assert.deepEqual(host.result.attachments, [attachment]);
  host.unmount();
  assert.equal(runtime.attachmentListeners.size, 0);
});

test('while the draft could not be restored, draft actions keep its error and do nothing (BUG-0058)', async t => {
  reset(t);
  const callAgent = runtime.callAgent, actions = [];
  let readFails = true;
  runtime.callAgent = async (action, params) => {
    actions.push(action);
    if (action === 'composer/read' && readFails) throw Object.assign(new Error('Agent restarted'), {code: 'RUNTIME_UNAVAILABLE'});
    return callAgent(action, params);
  };
  const host = mount(); await flush(host);
  const restoreError = host.result.error;
  assert.match(restoreError, /draft could not be restored/);
  assert.equal(host.result.draftReady, false);
  for (const act of [() => host.result.onRestoreFailedTask('task-1'), () => host.result.onSend()]) {
    act(); await flush(host);
    assert.equal(host.result.error, restoreError, 'the restore error stays instead of uncovering an older one');
    assert.equal(host.result.busy, false);
  }
  assert.ok(!actions.includes('composer/restoreTask') && !actions.includes('composer/submit'), actions.join());
  readFails = false;
  host.result.onRefresh(); await flush(host);
  assert.equal(host.result.draftReady, true);
  assert.equal(host.result.error, '');
});

test('an attachment event for another conversation does not reload the selected draft', async t => {
  reset(t);
  const host = mount(); await flush(host);
  const reads = [];
  const callAgent = runtime.callAgent;
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/read') reads.push(params.threadId);
    return callAgent(action, params);
  };
  for (const listener of runtime.attachmentListeners) listener('thread-b');
  await flush(host);
  assert.deepEqual(reads, []);
  assert.equal(host.result.draft, '');
  assert.deepEqual(host.result.attachments, []);
});

test('a refusal before reservation reports not sent whatever its code and keeps the draft', async t => {
  reset(t);
  const {AgentGatewayError} = await import('../native/agent');
  runtime.receipt = async () => {throw new AgentGatewayError('Busy', 'BUSY');};
  const host = mount(); await flush(host);
  await send(host, 'Send while busy');
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
  assert.equal(host.result.draft, 'Send while busy');
  runtime.receipt = async args => accepted(args);
  await send(host, 'Send while busy');
  assert.equal(runtime.completed.length, 1);
  assert.notEqual(runtime.calls[0].requestId, runtime.calls[1].requestId);
});

test('a transport failure before reservation stays unconfirmed and retry resubmits the same request', async t => {
  reset(t);
  const {AgentGatewayError} = await import('../native/agent');
  runtime.receipt = async () => {throw new AgentGatewayError('Timed out', 'GATEWAY_UNAVAILABLE');};
  const host = mount(); await flush(host);
  await send(host, 'Send over a flaky link');
  const stored = JSON.parse(runtime.storage.get(pendingKey('thread-a')));
  runtime.receipt = async args => accepted(args);
  host.result.onRetrySubmission(); await flush(host);
  assert.deepEqual(runtime.calls.map(call => call.requestId), [stored.requestId, stored.requestId]);
  assert.equal(runtime.completed.length, 1);
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
});

const {chatPresentation} = await import('../model/chatPresentation.ts');
/** Message rows that say the reply failed (the error line under a message). */
const errorRows = host => chatPresentation([], host.result.optimisticSubmissions).filter(block => block.responseError || block.responseErrorKey);

test('an unconfirmed send is reported once, by its pending card: no banner and no error under the message', async t => {
  reset(t);
  const {AgentGatewayError} = await import('../native/agent');
  runtime.receipt = async () => {throw new AgentGatewayError('Binder died', 'GATEWAY_UNAVAILABLE');};
  const host = mount(); await flush(host);
  await send(host, 'Are you still there?');
  assert.equal(host.result.pendingSubmission?.text, 'Are you still there?', 'the pending card shows');
  assert.equal(host.result.error, '', 'no banner repeats it');
  assert.deepEqual(errorRows(host), [], 'no error row under the message repeats it');
  const rows = chatPresentation([], host.result.optimisticSubmissions);
  assert.deepEqual(rows.map(row => row.role), ['user'], 'the message itself stays, without a waiting reply');
  assert.equal(host.result.busy, false, 'Check delivery is tappable again');
});

test('a pending send found at restart shows only its card, not also a banner', async t => {
  reset(t);
  const {AgentGatewayError} = await import('../native/agent');
  runtime.storage.set(pendingKey('thread-a'), JSON.stringify({threadId: 'thread-a', requestId: 'request-old', text: 'Before the update', action: 'sendMessage', attachmentIds: []}));
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'composer/receipt') throw new AgentGatewayError('Assistant restarting', 'GATEWAY_UNAVAILABLE');
    return gateway(action, params);
  };
  const host = mount(); await flush(host);
  assert.equal(host.result.pendingSubmission?.requestId, 'request-old');
  assert.equal(host.result.error, '');
  assert.deepEqual(errorRows(host), []);
});

test('when the gateway comes back after an Assistant restart, the pending send is checked again by itself', async t => {
  reset(t);
  t.mock.timers.enable({apis: ['setTimeout']});
  const {AgentGatewayError} = await import('../native/agent');
  let down = true;
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params = {}) => {
    if (down && ['readSession', 'composer/submit', 'composer/receipt'].includes(action)) throw new AgentGatewayError('Assistant restarting', 'GATEWAY_UNAVAILABLE');
    return gateway(action, params);
  };
  const host = mount(); await flush(host);
  await send(host, 'Follow-up during the update');
  const stored = JSON.parse(runtime.storage.get(pendingKey('thread-a')));
  assert.ok(host.result.pendingSubmission, 'unconfirmed while the Assistant is down');
  down = false;
  // The next conversation read (2.5 s after a failure) succeeds: the gateway is back.
  t.mock.timers.tick(2500); await flush(host);
  t.mock.timers.tick(10); await flush(host);
  assert.equal(host.result.pendingSubmission, null, 'the card went without a tap');
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false, 'its pending record is settled');
  assert.deepEqual(runtime.calls.map(call => call.requestId), [stored.requestId], 'sent once, under the original request ID');
  assert.equal(host.result.busy, false);
  assert.equal(host.result.error, '');
});

test('a send the Assistant never finished publishing before it restarted comes back as a draft, said once', async t => {
  reset(t);
  runtime.receipt = async args => ({threadId: 'thread-a', requestId: args.requestId, state: 'notSent', code: 'DELIVERY_INTERRUPTED'});
  const host = mount(); await flush(host);
  await send(host, 'Lost in the restart');
  assert.equal(host.result.pendingSubmission, null, 'no pending card: it was definitely not sent');
  assert.equal(runtime.storage.has(pendingKey('thread-a')), false);
  assert.match(host.result.error, /restarted before this message was sent/);
  assert.equal(host.result.draft, 'Lost in the restart', 'the draft is back for a resend');
});

const primaryKey = 'taku.agent.primaryThread.v1';
/** The chat opened by itself (no island route), with a gateway that can create a thread. */
function plainChat(t) {
  reset(t);
  runtime.threadId = '';
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'createThread') return {thread: {id: 'thread-new'}};
    if (action === 'composer/move') {
      const source = runtime.drafts.get(params.threadId) || {threadId: params.threadId, revision: '', text: '', attachments: []};
      const moved = {...source, threadId: params.targetThreadId, revision: `draft-${++runtime.sequence}`};
      runtime.drafts.delete(params.threadId);
      runtime.drafts.set(params.targetThreadId, moved);
      return moved;
    }
    return gateway(action, params);
  };
}

test('TAKU carries on in a new conversation: the old one becomes a Task and the first message claims the new thread', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const host = mount(); await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.isMainChat], ['thread-a', 'thread-a', true]);
  host.result.onStartMainAfresh('Plan my week');
  await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.isMainChat], ['', '', true]);
  assert.equal(host.result.draft, 'Plan my week', 'the request that failed comes along as a draft');
  assert.equal(runtime.storage.get(primaryKey), 'none', 'recorded, so a restart does not promote a Task');
  assert.equal(runtime.calls.length, 0, 'nothing is sent for the user');
  host.result.onSend();
  await flush(host);
  assert.deepEqual([runtime.calls.at(-1).threadId, runtime.calls.at(-1).text], ['thread-new', 'Plan my week']);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.isMainChat], ['thread-new', 'thread-new', true]);
  assert.equal(runtime.storage.get(primaryKey), 'thread-new');
  assert.equal(runtime.threadId, 'thread-new', 'native follows the created conversation');
});

test('a draft already waiting in the new conversation is kept', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  runtime.drafts.set('', {threadId: '', revision: 'draft-kept', text: 'Already here', attachments: []});
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh('Plan my week');
  await flush(host);
  assert.equal(host.result.draft, 'Already here');
  assert.equal(runtime.drafts.get('').text, 'Already here');
});

for (const [kind, content] of Object.entries({
  text: {text: 'Already here'},
  photo: {attachments: [{id: 'other-photo', name: 'Other.jpg', mime: 'image/jpeg', size: 12}]},
  plugin: {plugins: [{id: 'weather', name: 'Weather'}]},
})) {
  test(`Continue afresh leaves a failed attachment task for an existing ${kind} draft`, async t => {
    plainChat(t);
    runtime.storage.set(primaryKey, 'thread-a');
    const draft = {threadId: '', revision: 'saved', text: '', attachments: [], plugins: [], ...content};
    runtime.drafts.set('', draft);
    const gateway = runtime.callAgent;
    let restores = 0;
    runtime.callAgent = async (action, params = {}) => {
      if (action === 'composer/restoreTask') { restores++; throw new Error('DRAFT_NOT_EMPTY'); }
      const result = await gateway(action, params);
      if (action === 'readSession') return {...result, request: {prompt: 'Try again', hasAttachments: true}, task: {id: '123', state: 'failed'}};
      return result;
    };
    const host = mount(); await flush(host);
    host.result.onStartMainAfresh('Try again', '123'); await flush(host);
    assert.equal(restores, 0);
    assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.error], ['', '', '']);
    assert.equal(host.result.draft, draft.text);
    assert.deepEqual(runtime.drafts.get(''), draft);
    assert.equal(runtime.storage.get(primaryKey), 'none');
  });
}

test('a text-only failed request keeps a plugin-only draft in the new conversation', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const plugin = {id: 'weather', name: 'Weather'};
  runtime.drafts.set('', {threadId: '', revision: 'plugin-only', text: '', attachments: [], plugins: [plugin]});
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh('Carry this text'); await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.draft], ['', '']);
  assert.deepEqual(runtime.drafts.get('').plugins, [plugin]);
});

test('Continue afresh keeps a failed menu photo and its hidden OCR through editing and sending', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const prompt = 'BUILD A MENU APP';
  const photo = {id: 'menu-photo', name: 'menu.jpg', mime: 'image/jpeg', size: 42};
  const gateway = runtime.callAgent;
  runtime.receipt = async ({threadId, requestId}) => ({threadId, requestId, state: 'queued'});
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'readSession' && params.threadId === 'thread-a') {
      return {...await gateway(action, params), request: {prompt, hasAttachments: true}, task: {id: '123', state: 'failed'}};
    }
    if (action === 'composer/restoreTask') {
      assert.deepEqual(params, {threadId: 'thread-a', expectedRevision: '', taskId: '123', afresh: true});
      const stored = {threadId: '', revision: 'restored', text: prompt, attachments: [photo]};
      runtime.drafts.set('', stored);
      return stored;
    }
    return gateway(action, params);
  };
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh(host.result.session.taskFailure.prompt, '123'); await flush(host);
  assert.equal(host.result.draftSessionId, '');
  assert.equal(host.result.draft, prompt);
  assert.deepEqual(host.result.attachments, [photo]);
  host.result.onDraftChange('Build an ordering app'); await flush(host);
  assert.equal(host.result.draft, 'Build an ordering app');
  host.result.onSend(); await flush(host);
  assert.equal(runtime.calls.at(-1).threadId, 'thread-new');
  assert.equal(runtime.calls.at(-1).text, 'Build an ordering app');
  assert.deepEqual(runtime.calls.at(-1).attachmentIds, [photo.id]);
});

test('while TAKU has no thread, a Task stays a Task and going back opens the empty conversation', async t => {
  plainChat(t);
  runtime.storage.set(primaryKey, 'thread-a');
  const host = mount(); await flush(host);
  host.result.onStartMainAfresh();
  await flush(host);
  host.result.onSelectThread('thread-b');
  await flush(host);
  assert.deepEqual([host.result.draftSessionId, host.result.isMainChat], ['thread-b', false]);
  host.result.onSelectMainChat();
  await flush(host);
  assert.deepEqual([host.result.primaryThreadId, host.result.draftSessionId, host.result.isMainChat], ['', '', true]);
  host.unmount();
  // After a restart TAKU is still on its empty conversation.
  const restarted = mount(); await flush(restarted);
  assert.deepEqual([restarted.result.primaryThreadId, restarted.result.draftSessionId, restarted.result.isMainChat], ['', '', true]);
});

test('plugins attached with @ live in the native draft and ride with the submission', async t => {
  reset(t);
  const host = mount(); await flush(host);
  assert.equal(host.result.onDraftChange('Design a launch card'), true); await flush(host);
  host.result.onAddPlugin('figma'); await flush(host);
  host.result.onAddPlugin('notion'); await flush(host);
  host.result.onRemovePlugin('notion'); await flush(host);
  assert.deepEqual(host.result.plugins, [{id: 'figma', name: 'FIGMA'}]);
  assert.equal(host.result.draft, 'Design a launch card');
  host.result.onSend(); await flush(host);
  assert.equal(runtime.calls.length, 1);
  assert.deepEqual(runtime.calls[0].pluginIds, ['figma']);
  assert.equal(runtime.calls[0].text, 'Design a launch card');
});

test('a message without plugins sends no plugin ids', async t => {
  reset(t);
  const host = mount(); await flush(host);
  await send(host, 'Plain request');
  assert.equal(runtime.calls.length, 1);
  assert.equal('pluginIds' in runtime.calls[0], false);
  assert.deepEqual(host.result.plugins, []);
});

/** The conversation is mid-turn (agy or T3 is running tools): readSession reports its active turn. */
function midTurn(t) {
  reset(t);
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'readSession') return {native: {ready: true, activeTurnId: 'turn-running'}, historyComplete: true,
      thread: {id: params.threadId, turns: [{id: 'turn-running', status: 'inProgress', items: [
        {id: 'u-1', type: 'userMessage', content: [{type: 'text', text: 'Install the dev tools'}]},
        {id: 'a-1', type: 'agentMessage', text: 'Working'},
      ]}]}};
    return gateway(action, params);
  };
  // The Assistant queues a steer the runtime cannot take as the conversation's next task (accepted at once).
  let task = 200;
  runtime.receipt = async args => {
    runtime.drafts.set(args.threadId, {...runtime.drafts.get(args.threadId), text: '', revision: `draft-${++runtime.sequence}`});
    return {threadId: args.threadId, requestId: args.requestId, state: 'accepted', taskId: String(++task), result: {queuedAfterTurn: true}};
  };
}

test('a message sent while Taku works empties the composer at once and joins the conversation as Queued: no card, no banner', async t => {
  midTurn(t);
  const gate = deferred(), queue = runtime.receipt;
  runtime.receipt = async args => { await gate.promise; return queue(args); };
  const host = mount(); await flush(host);
  await send(host, 'Also set it to start at boot');
  assert.equal(runtime.calls[0].action, 'steer');
  assert.equal(runtime.calls[0].expectedTurnId, 'turn-running');
  assert.equal(host.result.draft, '', 'the composer is empty while the receipt is on its way');
  gate.resolve(); await flush(host);
  assert.equal(host.result.draft, '');
  assert.equal(host.result.error, '', 'no banner');
  assert.equal(host.result.pendingSubmission, null, 'no Delivery not confirmed card');
  const rows = chatPresentation(host.result.session.blocks, host.result.optimisticSubmissions);
  const mine = rows.filter(row => row.role === 'user' && row.text === 'Also set it to start at boot');
  assert.equal(mine.length, 1, 'one bubble');
  assert.equal(mine[0].queued, true, 'marked Queued');
  assert.equal(rows.at(-1).text, 'Also set it to start at boot', 'no waiting reply drawn under a queued message');

  // A second follow-up queues behind the first instead of being refused as "awaiting its native record".
  await send(host, 'And log the output');
  assert.equal(runtime.calls.length, 2);
  assert.equal(host.result.error, '');
  assert.equal(host.result.draft, '');
  assert.deepEqual(chatPresentation(host.result.session.blocks, host.result.optimisticSubmissions).filter(row => row.queued).map(row => row.text),
    ['Also set it to start at boot', 'And log the output']);
});

test('a follow-up the gateway could not confirm stays in its bubble, not also in the composer', async t => {
  midTurn(t);
  const {AgentGatewayError} = await import('../native/agent');
  runtime.receipt = async () => {throw new AgentGatewayError('Binder died', 'GATEWAY_UNAVAILABLE');};
  const host = mount(); await flush(host);
  await send(host, 'Also set it to start at boot');
  assert.equal(host.result.draft, '');
  assert.equal(host.result.error, '');
  assert.equal(host.result.pendingSubmission?.text, 'Also set it to start at boot');
  const rows = chatPresentation(host.result.session.blocks, host.result.optimisticSubmissions);
  assert.equal(rows.filter(row => row.role === 'user' && row.text === 'Also set it to start at boot').length, 1);
  assert.ok(rows.some(row => row.id === `optimistic/${host.result.pendingSubmission.requestId}/user`), 'its bubble is shown, so the screen uses the one-line status');
});

test('a follow-up the runtime refused comes back to the composer, said once', async t => {
  midTurn(t);
  runtime.receipt = async args => ({threadId: args.threadId, requestId: args.requestId, state: 'notSent', code: 'SOURCE_THREAD_NOT_FOUND'});
  const host = mount(); await flush(host);
  await send(host, 'Also set it to start at boot');
  assert.equal(host.result.draft, 'Also set it to start at boot');
  assert.equal(host.result.pendingSubmission, null);
  assert.notEqual(host.result.error, '');
});

test('reopening the already-loaded thread refreshes silently without clearing session or draft', async t => {
  reset(t);
  const host = mount(); await flush(host);
  assert.equal(host.result.onDraftChange('Unfinished reply'), true);
  await flush(host);
  assert.equal(host.result.session?.id, 'thread-a');
  const revisionBefore = host.result.draftRevision;
  const keyBefore = host.result.conversationKey;

  const readGate = deferred();
  let readCalls = 0;
  let draftReads = 0;
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'composer/read') draftReads++;
    if (action === 'readSession') {
      readCalls++;
      await readGate.promise;
    }
    return gateway(action, params);
  };

  // Native onOpenThread fires again for the same thread (e.g. returning from a sub-page or island tap).
  for (const listener of runtime.openListeners) listener('thread-a');
  host.Render();
  assert.equal(host.result.externalOpens, 1, 'outside open is still counted');
  assert.equal(host.result.session?.id, 'thread-a', 'session stays mounted during silent refresh');
  assert.equal(host.result.loading, false, 'no loading flash');
  assert.equal(host.result.draft, 'Unfinished reply', 'draft stays untouched');
  assert.equal(host.result.draftRevision, revisionBefore, 'draft revision is not cleared');
  assert.equal(host.result.conversationKey, keyBefore, 'conversationKey stays stable so scroll position is preserved');
  assert.equal(draftReads, 0, 'composer/read is not needlessly re-invoked');

  runtime.completed.push({threadId: 'thread-a', requestId: 'bg-turn', text: 'Arrived while away'});
  readGate.resolve();
  await flush(host);
  assert.ok(readCalls >= 1, 'silent refresh triggers readSession');
  assert.equal(host.result.session?.blocks.some(b => b.text === 'Arrived while away'), true, 'fresh turns merge in');
  assert.equal(host.result.draft, 'Unfinished reply', 'draft survives the silent refresh');
});

test('re-selecting the already-loaded thread via onSelectThread also refreshes silently without clearing session or draft', async t => {
  reset(t);
  const host = mount(); await flush(host);
  assert.equal(host.result.onDraftChange('Keep my draft'), true);
  await flush(host);
  const keyBefore = host.result.conversationKey;

  const readGate = deferred();
  let readCalls = 0;
  const gateway = runtime.callAgent;
  runtime.callAgent = async (action, params = {}) => {
    if (action === 'readSession') {
      readCalls++;
      await readGate.promise;
    }
    return gateway(action, params);
  };

  host.result.onSelectThread('thread-a');
  host.Render();
  assert.equal(host.result.session?.id, 'thread-a', 'session is not cleared');
  assert.equal(host.result.loading, false, 'no loading flash');
  assert.equal(host.result.draft, 'Keep my draft', 'draft is not cleared');
  assert.equal(host.result.conversationKey, keyBefore, 'conversationKey stays stable');

  readGate.resolve();
  await flush(host);
  assert.ok(readCalls >= 1, 'silent refresh still reads the latest session');
});

// Taku Home's -1 page runs a second controller on the same React host (src/hooks/agentSurface.ts).
test('the -1 page controller opens TAKU and never takes the conversation Activity\'s route, hand-off or window', async t => {
  reset(t);
  // The Activity was launched for thread-a; TAKU's own conversation is thread-b.
  runtime.storage.set(primaryKey, 'thread-b');
  const page = mount({surface: 'minusOne'}); await flush(page);
  assert.equal(page.result.draftSessionId, 'thread-b', 'the launch route belongs to the Activity');
  assert.equal(page.result.isMainChat, true);
  assert.equal(runtime.openListeners.size, 0, 'outside opens go to the Activity only');
  await send(page, 'Plan my day');
  assert.deepEqual([runtime.calls.at(-1).threadId, runtime.calls.at(-1).text], ['thread-b', 'Plan my day']);
  page.result.onSelectThread('thread-a'); await flush(page);
  assert.equal(page.result.draftSessionId, 'thread-a');
  page.result.onClose(); await flush(page);
  page.unmount();
  assert.deepEqual(runtime.selections, [], 'the native selection stays the Activity\'s');
  assert.deepEqual(runtime.handoffs, [], 'the island hand-off slot stays the Activity\'s');
  assert.equal(runtime.closes, 0, 'nothing closes the conversation Activity');
  assert.equal(runtime.storage.has('taku.agent.selected.v1'), false);
});

test('the -1 page counts as on screen while the conversation Activity is stopped', async t => {
  reset(t);
  runtime.storage.set(primaryKey, 'thread-b');
  runtime.conversationStarted = true;
  const page = mount({surface: 'minusOne'}); await flush(page);
  const activity = mount(); await flush(activity);
  assert.deepEqual([page.result.visible, activity.result.visible], [false, true]);
  for (const listener of runtime.visibilityListeners) listener(false);
  await flush(page); await flush(activity);
  assert.deepEqual([page.result.visible, activity.result.visible], [true, false]);
});

// Device regression (Pixel 9): each surface keeps its own ComposerDraft for the same thread. A draft changed on one
// surface made the other surface's next keystroke hit DRAFT_REVISION_CONFLICT: the text was parked in recovery and
// the composer snapped back, so on the -1 page typed text "could not be deleted" and deleted text came back.
test('a draft changed in the conversation Activity is what the -1 page edits when it comes back on screen', async t => {
  reset(t);
  runtime.storage.set(primaryKey, 'thread-b');
  runtime.conversationStarted = false; // Home in front: the -1 page is on screen
  runtime.threadId = ''; // no launch route: the Activity opens TAKU's conversation too
  const page = mount({surface: 'minusOne'}); await flush(page);
  const activity = mount(); await flush(activity);
  assert.deepEqual([page.result.visible, activity.result.visible], [true, false]);
  assert.deepEqual([page.result.draftSessionId, activity.result.draftSessionId], ['thread-b', 'thread-b']);

  assert.equal(page.result.onDraftChange('想'), true); await flush(page);
  assert.equal(runtime.drafts.get('thread-b').text, '想');

  // The user opens the conversation Activity: it shows the -1 page's text and deletes it there.
  for (const listener of runtime.visibilityListeners) listener(true);
  await flush(page); await flush(activity);
  assert.equal(activity.result.draft, '想', 'the Activity picks up the text typed on the -1 page');
  assert.equal(activity.result.onDraftChange(''), true); await flush(activity);
  assert.equal(runtime.drafts.get('thread-b').text, '');

  // Back on Home: the -1 page shows the emptied draft, not its stale '想'.
  for (const listener of runtime.visibilityListeners) listener(false);
  await flush(page); await flush(activity);
  assert.equal(page.result.draft, '', 'the deleted draft does not come back on the -1 page');

  // Typing there now saves cleanly: no conflict, no recovery card, no snap back.
  assert.equal(page.result.onDraftChange('想想'), true); await flush(page);
  assert.equal(page.result.draft, '想想');
  assert.equal(runtime.drafts.get('thread-b').text, '想想');
  assert.equal(page.result.error, '', 'no "saved draft changed elsewhere" banner');
  assert.deepEqual(runtime.drafts.get('thread-b').recovery ?? [], [], 'nothing parked in recovery');
});

test('-1 composer lifecycle: type (pinyin and ASCII), backspace char by char to "", re-enter, and nothing resurrects', async t => {
  reset(t);
  runtime.storage.set(primaryKey, 'thread-b');
  runtime.conversationStarted = false;
  let page = mount({surface: 'minusOne'}); await flush(page);
  for (const text of ['n', 'ni', '你', '你好', '你好 a', '你好 ab']) { assert.equal(page.result.onDraftChange(text), true); await flush(page); }
  assert.equal(runtime.drafts.get('thread-b').text, '你好 ab');
  for (const text of ['你好 a', '你好 ', '你好', '你', '']) {
    assert.equal(page.result.onDraftChange(text), true, `the delete to ${JSON.stringify(text)} is accepted`);
    await flush(page);
    assert.equal(page.result.draft, text, 'the composer shows exactly what is left');
  }
  assert.equal(runtime.drafts.get('thread-b').text, '', 'deleting to empty saves an empty draft');
  assert.equal(page.result.error, '');

  // Swipe away and back with the conversation Activity in between, then a fresh -1 surface (reload / re-entry).
  for (const listener of runtime.visibilityListeners) listener(true);
  await flush(page);
  for (const listener of runtime.visibilityListeners) listener(false);
  await flush(page);
  assert.equal(page.result.draft, '');
  page.unmount();
  page = mount({surface: 'minusOne'}); await flush(page);
  assert.equal(page.result.draft, '', 'the old draft never comes back after re-entry');
});

test('a refresh never overwrites text typed on this surface that is still being saved', async t => {
  reset(t);
  runtime.storage.set(primaryKey, 'thread-b');
  runtime.conversationStarted = false;
  const page = mount({surface: 'minusOne'}); await flush(page);
  const gate = deferred();
  const call = runtime.callAgent;
  runtime.callAgent = async (action, params) => { if (action === 'composer/write') await gate.promise; return call(action, params); };
  assert.equal(page.result.onDraftChange('abc'), true);
  for (const listener of runtime.visibilityListeners) listener(true);
  for (const listener of runtime.visibilityListeners) listener(false);
  await flush(page);
  assert.equal(page.result.draft, 'abc', 'the pending edit stays on screen while the page comes back');
  gate.resolve(); await flush(page);
  assert.equal(runtime.drafts.get('thread-b').text, 'abc');
  assert.equal(page.result.draft, 'abc');
});

const {createStateSnapshot} = await import('../native/hotCut.ts');
const {createChatHotCutKeeper} = await import('../chat/chatHotCutKeeper.ts');
const {stateHandles} = await import('../state/stateHandles.ts');
const {ComposerDraft} = await import('./composerDraft.ts');
const {AgentGatewayError} = await import('../native/agent');

function checkpoints(t) {
  reset(t);
  let counter = 0;
  runtime.editId = () => '24c24fc5-ed02-4442-bf50-' + String(++counter).padStart(12, '0');
  const store = new Map();
  const snapshot = createStateSnapshot({
    hotCutStateGet: k => store.get(k) ?? null,
    hotCutStatePut: (k, v) => { store.set(k, v); return true; },
    hotCutStateRemove: k => store.delete(k),
  });
  function reload() {
    const keeper = createChatHotCutKeeper(snapshot, {enabled: true});
    stateHandles.installDrafts(keeper);
    return keeper;
  }
  t.after(() => { stateHandles.installDrafts(null); delete runtime.editId; });
  return {reload, store, snapshot};
}

test('an acknowledged GUI draft cannot overwrite a later external clear or replacement on restart', async t => {
  const {reload, store, snapshot} = checkpoints(t);
  reload();
  let host = mount(); await flush(host);
  assert.equal(host.result.onDraftChange('prior'), true);
  await flush(host);
  host.unmount();
  assert.equal(store.size, 0, 'confirmed edit retired');
  snapshot.saveDraft('thread-a', 'stale text from an earlier release');
  for (const text of ['', 'external text']) {
    const current = runtime.drafts.get('thread-a');
    const external = await runtime.callAgent('composer/write', {threadId: 'thread-a', revision: current.revision, text});
    reload();
    host = mount(); await flush(host);
    assert.equal(host.result.draft, text);
    assert.equal(host.result.draftRevision, external.revision, 'no third write from the renderer');
    host.unmount();
  }
});

test('a cut before writeback can replay an unfinished edit or a real delete using its exact base', async t => {
  const {reload, store} = checkpoints(t);
  const call = runtime.callAgent;
  const writes = [];
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/write') {
      assert.equal(params.revision, runtime.drafts.get('thread-a')?.revision ?? '');
      writes.push(params.text);
    }
    return call(action, params);
  };
  let slot = new ComposerDraft('thread-a', 'minusOne', reload());
  await slot.restore();
  for (const text of ['未完成 🌙  ', '']) {
    slot.setText(text);
    assert.equal(store.size, 1, 'checkpoint precedes async flush');
    const keeper = reload();
    slot = new ComposerDraft('thread-a', 'conversation', keeper);
    const other = new ComposerDraft('thread-a', 'minusOne', keeper);
    await Promise.all([slot.restore(), other.restore()]);
    assert.deepEqual([slot.text, other.text], [text, text]);
    assert.equal(store.size, 0);
  }
  assert.deepEqual(writes, ['未完成 🌙  ', '']);
  assert.equal(runtime.calls.length, 0, 'never send on recovery');
});

test('a delayed acknowledgement rebases a newer pending edit without clearing it', async t => {
  const {reload, store} = checkpoints(t);
  const slot = new ComposerDraft('thread-a', 'conversation', reload());
  await slot.restore();
  const call = runtime.callAgent;
  const first = deferred(), unblock = deferred();
  runtime.callAgent = async (action, params) => {
    if (action !== 'composer/write') return call(action, params);
    if (params.text === 'A') { first.resolve(); await unblock.promise; return call(action, params); }
    throw new AgentGatewayError('runtime gone');
  };
  slot.setText('A');
  const saving = slot.flush();
  await first.promise;
  slot.setText('AB');
  unblock.resolve();
  await assert.rejects(saving, /runtime gone/);
  assert.equal(store.size, 1);
  assert.equal(runtime.drafts.get('thread-a').text, 'A');
  runtime.callAgent = call;
  const reopened = new ComposerDraft('thread-a', 'minusOne', reload());
  await reopened.restore();
  assert.equal(reopened.text, 'AB');
  assert.equal(store.size, 0);
});

test('recovery loses a CAS race to an external writer and preserves the pending text separately', async t => {
  const {reload, store} = checkpoints(t);
  const slot = new ComposerDraft('thread-a', 'conversation', reload());
  await slot.restore();
  slot.setText('unsaved');
  const call = runtime.callAgent;
  let attempts = 0;
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/write') {
      attempts++;
      await call(action, {...params, text: 'authoritative'});
      throw new AgentGatewayError('changed', 'DRAFT_REVISION_CONFLICT');
    }
    return call(action, params);
  };
  const newer = new ComposerDraft('thread-a', 'minusOne', reload());
  await newer.restore();
  assert.equal(newer.text, 'authoritative');
  assert.deepEqual(newer.snapshot.recovery.map(e => e.text), ['unsaved']);
  assert.equal(attempts, 1);
  assert.equal(store.size, 0);
});

test('newer cleared, changed or pending values are never overwritten by a stale checkpoint', async t => {
  const {reload, store} = checkpoints(t);
  const base = {threadId: 'thread-a', text: 'other', revision: 'r2', attachments: []};
  for (const current of [{...base, text: ''}, base, {...base, revision: 'r1', pendingReceipts: [
    {threadId: 'thread-a', requestId: 'sending', action: 'sendMessage', revision: 'r1', attachmentIds: [], text: 'other'},
  ]}]) {
    runtime.drafts.set('thread-a', {...base, revision: 'r1'});
    const original = new ComposerDraft('thread-a', 'conversation', reload());
    await original.restore();
    original.setText('local');
    runtime.drafts.set('thread-a', current);
    const reopened = new ComposerDraft('thread-a', 'minusOne', reload());
    await reopened.restore();
    assert.equal(reopened.text, current.text);
    assert.equal(reopened.snapshot.revision, current.revision);
    assert.deepEqual(reopened.snapshot.recovery.map(e => e.text), ['local']);
    assert.equal(store.size, 0);
  }
});

test('two pending surfaces on one base restore the last edit and keep the earlier one for recovery', async t => {
  const {reload, store} = checkpoints(t);
  for (const latest of ['conversation', 'minusOne']) {
    const keeper = reload();
    runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'current', text: 'initial', attachments: []});
    const earlier = new ComposerDraft('thread-a', latest === 'conversation' ? 'minusOne' : 'conversation', keeper);
    const later = new ComposerDraft('thread-a', latest, keeper);
    await Promise.all([earlier.restore(), later.restore()]);
    earlier.setText('first');
    later.setText('last');
    assert.equal(store.size, 2);
    const recovered = new ComposerDraft('thread-a', 'conversation', reload());
    await recovered.restore();
    assert.equal(recovered.text, 'last');
    assert.deepEqual(recovered.snapshot.recovery.map(e => e.text), ['first']);
    assert.equal(store.size, 0);
  }
});

test('typing during deferred conflict preservation cannot adopt the other writer’s revision after a cut', async t => {
  const {reload} = checkpoints(t);
  const from = {threadId: 'thread-a', revision: 'r0', text: '', attachments: []};
  runtime.drafts.set('thread-a', from);
  const writer = new ComposerDraft('thread-a', 'conversation', reload());
  await writer.restore();
  const call = runtime.callAgent;
  const archiving = deferred(), unblock = deferred();
  const attempts = [];
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/write') {
      attempts.push(params.revision);
      if (params.revision === 'r0') {
        runtime.drafts.set('thread-a', {...from, text: 'B', revision: 'r1'});
        throw new AgentGatewayError('changed', 'DRAFT_REVISION_CONFLICT');
      }
    }
    if (action === 'composer/preserveDraft' && params.text === 'A') {
      archiving.resolve();
      await unblock.promise;
    }
    return call(action, params);
  };
  writer.setText('A');
  const first = assert.rejects(writer.flush(), e => e.code === 'DRAFT_REVISION_CONFLICT');
  await archiving.promise;
  writer.setText('AB');
  const restored = new ComposerDraft('thread-a', 'minusOne', reload());
  try {
    await restored.restore();
    assert.equal(restored.text, 'B');
    assert.equal(restored.snapshot.revision, 'r1');
    assert.deepEqual(restored.snapshot.recovery.map(e => e.text), ['AB']);
  } finally {
    unblock.resolve();
    await first;
  }
  assert.deepEqual(attempts, ['r0'], 'stale input never gains r1');
  assert.equal(runtime.drafts.get('thread-a').text, 'B');
});

test('a failed oversized save survives controller remount until the exact edit is durably acknowledged', async t => {
  const {snapshot} = checkpoints(t);
  let holds = 0;
  const keeper = createChatHotCutKeeper(snapshot,
    {enabled: true, holdUnsaved() { holds++; return () => { holds--; }; }});
  runtime.drafts.set('thread-a', {threadId: 'thread-a', revision: 'r0', text: 'original', attachments: []});
  const slot = new ComposerDraft('thread-a', 'minusOne', keeper);
  await slot.restore();
  const call = runtime.callAgent;
  const attempted = [], large = '星'.repeat(8600);
  let blocked = true;
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/write') {
      attempted.push([params.revision, params.text === large]);
      if (blocked) throw new AgentGatewayError('interrupted');
    }
    return call(action, params);
  };
  slot.setText(large);
  await assert.rejects(slot.flush(), /interrupted/);
  assert.equal(holds, 1);
  const remount = new ComposerDraft('thread-a', 'conversation', keeper);
  await assert.rejects(remount.restore(), /interrupted/);
  assert.equal(holds, 1);
  blocked = false;
  await Promise.all([remount.restore(), new ComposerDraft('thread-a', 'minusOne', keeper).restore()]);
  assert.equal(remount.text, large);
  assert.equal(runtime.drafts.get('thread-a').text, large);
  assert.deepEqual(attempted, Array(3).fill(['r0', true]), 'a single retry per failed attempt');
  assert.equal(holds, 0);
  assert.equal(runtime.calls.length, 0);
});

test('ABA cannot write the same text back after another surface sends and clears it', async t => {
  const {reload, store} = checkpoints(t);
  const keeper = reload();
  const a = new ComposerDraft('thread-a', 'minusOne', keeper);
  const b = new ComposerDraft('thread-a', 'conversation', keeper);
  await Promise.all([a.restore(), b.restore()]);
  const call = runtime.callAgent, attempts = [];
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/write') {
      attempts.push(params.revision);
      if (params.revision !== (runtime.drafts.get(params.threadId)?.revision ?? ''))
        throw new AgentGatewayError('conflict', 'DRAFT_REVISION_CONFLICT');
    }
    return call(action, params);
  };
  a.setText('x');
  b.setText('x');
  const saved = await b.flush();
  await call('composer/submit', {threadId: 'thread-a', revision: saved.revision, requestId: 'sent'});
  const empty = runtime.drafts.get('thread-a');
  assert.equal(empty.text, '');
  await assert.rejects(a.flush(), e => e.code === 'DRAFT_REVISION_CONFLICT');
  assert.deepEqual(attempts, ['', '']);
  assert.equal(runtime.drafts.get('thread-a').text, '');
  assert.equal(runtime.drafts.get('thread-a').revision, empty.revision);
  assert.equal(store.size, 0);
  assert.equal(runtime.calls.length, 1);
});

test('edits during a local attachment mutation rebase onto its confirmed revision and keep attachments', async t => {
  const {reload} = checkpoints(t);
  const writer = new ComposerDraft('thread-a', 'conversation', reload());
  await writer.restore();
  const picker = deferred(), selection = deferred();
  const attachment = {id: 'file-1', name: 'first', mime: 'text/plain', size: 10};
  const picking = writer.mutate(async before => {
    picker.resolve();
    await selection.promise;
    const after = {...before, revision: 'attached', attachments: [attachment]};
    runtime.drafts.set('thread-a', after);
    return after;
  });
  await picker.promise;
  writer.setText('caption');
  selection.resolve();
  await picking;
  const reopened = new ComposerDraft('thread-a', 'minusOne', reload());
  await reopened.restore();
  assert.equal(reopened.text, 'caption');
  assert.deepEqual(reopened.snapshot.attachments, [attachment]);
});

test('a just-reserved pending send atomically rejects a recovery write even without a revision change', async t => {
  const {reload, store} = checkpoints(t);
  const initial = {threadId: 'thread-a', revision: 'shared', text: 'sending', attachments: []};
  runtime.drafts.set('thread-a', initial);
  const slot = new ComposerDraft('thread-a', 'conversation', reload());
  await slot.restore();
  slot.setText('new pending edit');
  const pending = {threadId: 'thread-a', requestId: 'locked', action: 'sendMessage',
    revision: initial.revision, attachmentIds: [], text: initial.text};
  const call = runtime.callAgent;
  let attempts = 0;
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/write') {
      attempts++;
      runtime.drafts.set('thread-a', {...initial, pendingReceipts: [pending]});
      if (params.requireNoPending === true) throw new AgentGatewayError('reserved', 'DRAFT_REVISION_CONFLICT');
    }
    return call(action, params);
  };
  const reopened = new ComposerDraft('thread-a', 'minusOne', reload());
  await reopened.restore();
  assert.equal(attempts, 1);
  assert.equal(reopened.text, initial.text);
  assert.equal(reopened.snapshot.revision, initial.revision);
  assert.equal(reopened.snapshot.pending?.requestId, pending.requestId);
  assert.deepEqual(reopened.snapshot.recovery.map(e => e.text), ['new pending edit']);
  assert.equal(runtime.calls.length, 0);
  assert.equal(store.size, 0);
  runtime.callAgent = async (action, params) => {
    if (action === 'composer/write') assert.equal('requireNoPending' in params, false, 'normal writes stay compatible');
    return call(action, params);
  };
  runtime.drafts.set('thread-a', initial);
  const ordinary = new ComposerDraft('thread-a', 'conversation', reload());
  await ordinary.restore();
  ordinary.setText('normal');
  await ordinary.flush();
  assert.equal(ordinary.snapshot.text, 'normal');
});

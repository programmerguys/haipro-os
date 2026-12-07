import test from 'node:test';
import assert from 'node:assert/strict';
import {AdoptionRejected, ExternalSessionFeed, SessionsUnsupported, externalSessionClient} from './externalSessions.ts';
import {ImportedConversation} from './importedConversation.ts';
import {parseExternalSession} from '../model/externalSessions.ts';

const gatewayError = code => Object.assign(new Error(code), {code});
const session = parseExternalSession({nodeId: 'mac-mini', nodeLabel: 'Mac mini', originSource: 'codex', sessionId: 'cx-1', title: 'Docker build', adopted: false});
const TASK = 'dg_0123456789abcdef';
const flush = () => new Promise(resolve => setImmediate(resolve));

/** A gateway that answers each operation from [answers] (a value, an Error to throw, or a function of args) and logs the calls. */
function gateway(answers) {
  const calls = [];
  const call = async (operation, args) => {
    calls.push([operation, args]);
    const answer = answers[operation];
    const value = typeof answer === 'function' ? answer(args) : answer;
    if (value instanceof Error) throw value;
    return value;
  };
  return {calls, client: externalSessionClient(call)};
}

test('the client speaks the delegates gateway: sessions_list, sessions_read, adopt (with the first message), send', async () => {
  const {calls, client} = gateway({
    sessions_list: {sessions: [{nodeId: 'mac-mini', originSource: 'codex', sessionId: 'cx-1', title: 'Docker build'}]},
    sessions_read: {messages: [{seq: 1, role: 'user', text: 'Why so slow?'}, {seq: 2, role: 'assistant', text: 'Cache is off.'}]},
    adopt: {taskId: TASK},
    send: {},
  });
  assert.deepEqual((await client.list()).map(row => row.key), ['mac-mini/codex/cx-1']);
  assert.equal((await client.read(session)).messages.length, 2);
  assert.deepEqual(await client.adopt(session, 'Turn it on'), {taskId: TASK, card: null, alreadyAdopted: false});
  await client.send(TASK, 'And run it again');
  assert.deepEqual(calls, [
    ['sessions_list', {limit: 30}],
    ['sessions_read', {nodeId: 'mac-mini', source: 'codex', sessionId: 'cx-1', limit: 50}],
    ['adopt', {nodeId: 'mac-mini', source: 'codex', sourceSessionId: 'cx-1', prompt: 'Turn it on'}],
    ['send', {taskId: TASK, prompt: 'And run it again'}],
  ]);
});

test('an older broker (no such operation) becomes SessionsUnsupported; an adopt answer without a Task is a rejection', async () => {
  const old = gateway({sessions_list: gatewayError('UNSUPPORTED_DELEGATE_OPERATION'), adopt: gatewayError('UNSUPPORTED_DELEGATE_OPERATION')});
  await assert.rejects(old.client.list(), SessionsUnsupported);
  await assert.rejects(old.client.adopt(session, 'x'), SessionsUnsupported);
  const odd = gateway({adopt: {ok: true}, send: {accepted: false}, sessions_read: gatewayError('GATEWAY_UNAVAILABLE')});
  await assert.rejects(odd.client.adopt(session, 'x'), AdoptionRejected);
  await assert.rejects(odd.client.send(TASK, 'x'), AdoptionRejected);
  await assert.rejects(odd.client.read(session), error => error.code === 'GATEWAY_UNAVAILABLE', 'other errors pass through');
});

test('the feed reads remote sessions once on start; an older broker leaves it empty for good', async () => {
  const rows = {sessions: [{nodeId: 'mac-mini', source: 't3', sessionId: 's1'}]};
  const {calls, client} = gateway({sessions_list: rows});
  const feed = new ExternalSessionFeed(client);
  let heard = 0;
  feed.subscribe(() => heard++);
  const stop = feed.start();
  await flush(); await flush();
  assert.deepEqual(calls, [['sessions_list', {limit: 30}]]);
  assert.equal(feed.snapshot().sessions.length, 1);
  feed.markAdopted('mac-mini/t3/s1', TASK);
  assert.equal(feed.snapshot().adoptedHere.get('mac-mini/t3/s1'), TASK);
  assert.ok(heard >= 2);
  stop();
  const old = new ExternalSessionFeed(gateway({sessions_list: gatewayError('UNSUPPORTED_DELEGATE_OPERATION')}).client);
  old.start();
  await flush(); await flush();
  assert.deepEqual([old.snapshot().sessions.length, old.snapshot().supported], [0, false]);
});

test('sending in an imported conversation adopts it: banner phase goes imported → adopting → native, the history stays', async () => {
  let release;
  const {calls, client} = gateway({
    sessions_read: {messages: [{seq: 1, role: 'user', text: 'Why so slow?'}, {seq: 2, role: 'assistant', text: 'Cache is off.'}]},
    adopt: () => new Promise(resolve => { release = () => resolve({taskId: TASK}); }),
    send: {},
  });
  const adopted = [];
  const conversation = new ImportedConversation(session, client, (key, taskId) => adopted.push([key, taskId]));
  const phases = [];
  conversation.subscribe(() => phases.push(conversation.snapshot().phase));
  assert.equal(conversation.snapshot().phase, 'imported');
  await conversation.load();
  assert.deepEqual(conversation.snapshot().transcript.messages.map(m => m.text), ['Why so slow?', 'Cache is off.']);
  const sending = conversation.send('  Turn it on  ');
  assert.equal(conversation.snapshot().phase, 'adopting');
  assert.deepEqual(conversation.snapshot().outgoing, [{id: 'out-1', text: 'Turn it on', status: 'sending'}]);
  assert.equal(await conversation.send('second while adopting'), false, 'one message at a time while it is taken over');
  release();
  assert.equal(await sending, true);
  assert.deepEqual(adopted, [['mac-mini/codex/cx-1', TASK]], 'the sidebar hears of it at once');
  const state = conversation.snapshot();
  assert.deepEqual([state.phase, state.taskId, state.outgoing[0].status], ['native', TASK, 'sent']);
  assert.equal(state.transcript.messages.length, 2, 'the imported history is kept');
  // Later messages go to the HaiPro Task.
  assert.equal(await conversation.send('Run it again'), true);
  assert.deepEqual(calls.filter(([op]) => op === 'adopt' || op === 'send'), [
    ['adopt', {nodeId: 'mac-mini', source: 'codex', sourceSessionId: 'cx-1', prompt: 'Turn it on'}],
    ['send', {taskId: TASK, prompt: 'Run it again'}],
  ]);
  assert.deepEqual(phases.filter((phase, i) => phase !== phases[i - 1]), ['imported', 'adopting', 'native']);
});

test('when the bridge says alreadyAdopted, the conversation switches to native and forwards the message via send', async () => {
  const {calls, client} = gateway({
    adopt: {taskId: TASK, alreadyAdopted: true},
    send: {taskId: TASK, status: 'running'},
  });
  const conversation = new ImportedConversation(session, client);
  assert.equal(await conversation.send('Follow up'), true);
  assert.deepEqual([conversation.snapshot().phase, conversation.snapshot().taskId, conversation.snapshot().outgoing[0].status], ['native', TASK, 'sent']);
  assert.deepEqual(calls, [
    ['adopt', {nodeId: 'mac-mini', source: 'codex', sourceSessionId: 'cx-1', prompt: 'Follow up'}],
    ['send', {taskId: TASK, prompt: 'Follow up'}],
  ]);
});

test('a failed takeover hands the message back; an older broker keeps the history readable and says so', async () => {
  const flaky = new ImportedConversation(session, gateway({adopt: gatewayError('GATEWAY_UNAVAILABLE')}).client);
  assert.equal(await flaky.send('Turn it on'), false);
  assert.deepEqual([flaky.snapshot().phase, flaky.snapshot().notice, flaky.snapshot().outgoing.length], ['imported', 'adoptFailed', 0]);
  assert.equal(flaky.takeReturned(), 'Turn it on');
  assert.equal(flaky.snapshot().returned, '');
  const old = new ImportedConversation(session, gateway({adopt: gatewayError('UNSUPPORTED_DELEGATE_OPERATION'), sessions_read: {messages: [{seq: 1, role: 'user', text: 'hi'}]}}).client);
  await old.load();
  assert.equal(await old.send('Turn it on'), false);
  assert.deepEqual([old.snapshot().phase, old.snapshot().notice, old.snapshot().returned], ['unsupported', '', 'Turn it on']);
  assert.equal(old.snapshot().transcript.messages.length, 1);
  // Already adopted (opened again from the list): it starts as a HaiPro Task.
  const again = new ImportedConversation({...session, adopted: true, taskId: TASK}, gateway({}).client);
  assert.deepEqual([again.snapshot().phase, again.snapshot().taskId], ['native', TASK]);
});

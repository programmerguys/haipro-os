import test from 'node:test';
import assert from 'node:assert/strict';
import {blocksFromEvents, blocksFromSession, blocksFromTranscript, liveBlockId, reconcileSteers, toolKind, withSteer} from './taskRun.ts';
import {projectSession} from './session.ts';
import {taskTraceTextFor} from '../i18n/taskTrace.ts';
import {TaskRunFeed} from '../hooks/taskRunFeed.ts';

const ev = (seq, kind, data, turn = 1) => ({seq, turn, kind, data, at: 1_765_000_000_000 + seq * 1000});

test('tool names read as command, file, search or tool', () => {
  assert.deepEqual(['Bash', 'Edit', 'Write', 'apply_patch', 'Grep', 'Read', 'WebSearch', 'mcp__x'].map(toolKind),
    ['command', 'file', 'file', 'file', 'search', 'search', 'search', 'tool']);
});

test('delegated events: prompt on top, blocks in order, a new turn opens with a steer block and the work flows on below it', () => {
  const view = blocksFromEvents([
    ev(1, 'prompt', {text: 'Fix the flaky checkout test'}),
    ev(2, 'reasoning', {text: 'Reading the failing test'}),
    ev(3, 'tool_call', {name: 'Bash', input: JSON.stringify({command: "/bin/bash -lc 'npm test -- checkout'"})}),
    ev(4, 'tool_result', {output: 'Tests: 1 failed'}),
    ev(5, 'tool_call', {name: 'Edit', input: {file_path: 'src/checkout/clock.ts'}}),
    ev(6, 'done', {status: 'completed', summary: 'Uses fake timers now.'}),
    ev(7, 'prompt', {text: 'Also run the whole suite'}, 2),
    ev(8, 'tool_call', {name: 'Bash', input: {command: 'npm test'}}, 2),
    ev(9, 'text_delta', {text: 'Running the '}, 2),
    ev(10, 'text_delta', {text: 'suite now'}, 2),
  ], [], true);
  assert.equal(view.prompt, 'Fix the flaky checkout test');
  assert.deepEqual(view.blocks.map(block => block.kind), ['thinking', 'command', 'file', 'result', 'steer', 'command', 'result']);
  const [thinking, command, , done, steer, , live] = view.blocks;
  assert.equal(thinking.status, 'done');
  assert.equal(command.title, 'Bash npm test -- checkout');
  assert.match(command.detail, /Tests: 1 failed/);
  assert.equal(done.title, 'Uses fake timers now.');
  assert.deepEqual([steer.kind, steer.text], ['steer', 'Also run the whole suite']);
  assert.deepEqual([live.detail, live.status], ['Running the suite now', 'running']);
  assert.equal(liveBlockId(view, true), live.id, 'the block being written carries the cursor');
  assert.equal(liveBlockId(view, false), null);
  // Finished: nothing stays running.
  assert.ok(blocksFromEvents([ev(1, 'text_delta', {text: 'x'})]).blocks.every(block => block.status !== 'running'));
});

test('a steer sent from the sheet shows at once as pending, then takes its place when the run starts the next turn', () => {
  const sent = [{kind: 'steer', id: 'sent-1', text: 'Use the staging DB', atMs: 5, pending: true}];
  const before = blocksFromEvents([ev(1, 'tool_call', {name: 'Bash', input: 'ls'})], sent, true);
  assert.deepEqual(before.blocks.map(block => [block.kind, block.pending ?? false]), [['command', false], ['steer', true]]);
  const after = blocksFromEvents([ev(1, 'tool_call', {name: 'Bash', input: 'ls'}), ev(2, 'tool_call', {name: 'Grep', input: {pattern: 'DB_URL'}}, 2)], sent, true);
  assert.deepEqual(after.blocks.map(block => block.kind), ['command', 'steer', 'search']);
  assert.equal(after.blocks[1].text, 'Use the staging DB');
  assert.equal(after.blocks[1].pending, undefined);
});

test('a phone Task: first request is the prompt, a later message a steer, the replies’ steps and answers the blocks', () => {
  const session = projectSession({thread: {id: 't', turns: [
    {id: 'turn-1', status: 'completed', items: [
      {id: 'u1', type: 'userMessage', content: [{type: 'text', text: 'Plan the Kyoto trip'}]},
      {id: 'c1', type: 'commandExecution', command: "/bin/bash -lc 'curl hotels'", aggregatedOutput: '4 hotels', status: 'completed', exitCode: 0},
      {id: 'a1', type: 'agentMessage', phase: 'final_answer', text: 'Four hotels fit.'},
    ]},
    {id: 'turn-2', status: 'inProgress', items: [
      {id: 'u2', type: 'userMessage', content: [{type: 'text', text: 'Only ryokans please'}]},
      {id: 'w2', type: 'webSearch', query: 'kyoto ryokan', status: 'inProgress'},
    ]},
  ]}, native: {ready: true, activeTurnId: 'turn-2'}});
  const view = blocksFromSession(session.blocks, taskTraceTextFor('en'), key => key);
  assert.equal(view.prompt, 'Plan the Kyoto trip');
  assert.deepEqual(view.blocks.map(block => block.kind), ['command', 'result', 'steer', 'search']);
  assert.equal(view.blocks[2].text, 'Only ryokans please');
  assert.equal(view.blocks[3].status, 'running');
  // A steer sent from the sheet stays pending until the conversation shows it.
  assert.equal(reconcileSteers(view, [{kind: 'steer', id: 's', text: 'Only ryokans please', atMs: 1}]), view);
  assert.equal(reconcileSteers(view, [{kind: 'steer', id: 's', text: 'Budget 300', atMs: 1}]).blocks.at(-1).text, 'Budget 300');
  assert.equal(withSteer(view, '  ', 1, 'x'), view);
});

test('an imported transcript: the owner’s first message is the prompt, later ones steers', () => {
  const view = blocksFromTranscript([{seq: 1, role: 'user', text: 'Why is CI slow?', atMs: 1}, {seq: 2, role: 'assistant', text: 'Layer cache is off.', atMs: 2},
    {seq: 3, role: 'user', text: 'Turn it on', atMs: 3}]);
  assert.equal(view.prompt, 'Why is CI slow?');
  assert.deepEqual(view.blocks.map(block => block.kind), ['result', 'steer']);
});

test('the run feed: a delegated run reads its events, a steer shows at once and is sent with `delegates send`; a refusal takes it back', async () => {
  const calls = [];
  let refuse = null;
  const fake = {
    delegates: async (operation, args) => {
      calls.push([operation, args]);
      if (operation === 'send' && refuse) throw Object.assign(new Error(refuse), {code: refuse});
      if (operation === 'events') return {events: [ev(1, 'prompt', {text: 'Redesign settings'}), ev(2, 'tool_call', {name: 'Read', input: {file_path: 'a.tsx'}})],
        nextSeq: 2, card: {taskId: 'dg_00000001abcdef', status: 'running', startedAtMs: 1}};
      return {accepted: true};
    },
    readSession: async () => ({}), steerThread: async () => ({}), interruptThread: async () => ({}), readTranscript: async () => ({messages: []}),
  };
  const timers = [];
  const feed = new TaskRunFeed({id: 'dg_00000001abcdef', origin: 'remote', title: 'Redesign', prompt: '', status: 'running', startedAtMs: 1, endedAtMs: 0,
    taskId: 'dg_00000001abcdef'}, fake, {t: taskTraceTextFor('en'), translate: key => key}, {schedule: run => { timers.push(run); return timers.length; }, cancel() {}});
  const stop = feed.start();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(feed.snapshot().view.prompt, 'Redesign settings');
  assert.deepEqual(calls[0], ['events', {taskId: 'dg_00000001abcdef', afterSeq: 0, limit: 200}]);
  assert.equal(timers.length, 1, 'an open run keeps reading');
  await feed.steer('Keep the old colours');
  assert.deepEqual(calls.at(-1), ['send', {taskId: 'dg_00000001abcdef', prompt: 'Keep the old colours'}]);
  assert.deepEqual(feed.snapshot().view.blocks.map(block => [block.kind, block.pending ?? false]), [['search', false], ['steer', true]]);
  refuse = 'DELEGATE_BUSY';
  await assert.rejects(feed.steer('Another'), {code: 'DELEGATE_BUSY'});
  assert.deepEqual(feed.snapshot().view.blocks.filter(block => block.kind === 'steer').map(block => block.text), ['Keep the old colours'], 'the refused one is taken back');
  await feed.stop();
  assert.deepEqual(calls.at(-1), ['cancel', {taskId: 'dg_00000001abcdef'}]);
  stop();
});

test('the run feed: reads top-level prompt, steer events and recorded steers from RemoteDelegateManager events', async () => {
  const fake = {
    delegates: async operation => {
      if (operation === 'events') return {
        prompt: 'Audit the checkout service',
        steers: [{kind: 'steer', turn: 2, text: 'Focus on retries only', timestampMs: 1_765_000_005_000}],
        events: [
          ev(1, 'tool_call', {name: 'Read', input: {file_path: 'checkout.ts'}}, 1),
          ev(2, 'done', {status: 'completed', summary: 'Checked checkout.ts'}, 1),
          {seq: 3, turn: 2, kind: 'steer', local: true, data: {text: 'Focus on retries only', timestampMs: 1_765_000_005_000}, at: 1_765_000_005_000},
          ev(3, 'tool_call', {name: 'Grep', input: {pattern: 'retry'}}, 2),
        ],
        nextSeq: 3, card: {taskId: 'dg_00000002abcdef', status: 'running', startedAtMs: 1},
      };
      return {accepted: true};
    },
    readSession: async () => ({}), steerThread: async () => ({}), interruptThread: async () => ({}), readTranscript: async () => ({messages: []}),
  };
  const feed = new TaskRunFeed({id: 'dg_00000002abcdef', origin: 'remote', title: 'Audit', prompt: '', status: 'running', startedAtMs: 1, endedAtMs: 0,
    taskId: 'dg_00000002abcdef'}, fake, {t: taskTraceTextFor('en'), translate: key => key}, {schedule: () => 1, cancel() {}});
  const stop = feed.start();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(feed.snapshot().view.prompt, 'Audit the checkout service');
  assert.deepEqual(feed.snapshot().view.blocks.map(b => b.kind), ['search', 'result', 'steer', 'search']);
  assert.equal(feed.snapshot().view.blocks[2].text, 'Focus on retries only');
  stop();
});

test('the run feed: a phone Task steers its own conversation (steer while it runs)', async () => {
  const steered = [];
  const feed = new TaskRunFeed({id: 't', origin: 'phone', title: 'Trip', prompt: '', status: 'running', startedAtMs: 1, endedAtMs: 0, threadId: 't'}, {
    delegates: async () => ({}),
    readSession: async () => ({thread: {id: 't', turns: [{id: 'turn-1', status: 'inProgress', items: [{id: 'u', type: 'userMessage', content: [{type: 'text', text: 'Plan it'}]}]}]},
      native: {ready: true, activeTurnId: 'turn-1'}}),
    steerThread: async (...args) => { steered.push(args); }, interruptThread: async () => ({}), readTranscript: async () => ({messages: []}),
  }, {t: taskTraceTextFor('en'), translate: key => key}, {schedule: () => 1, cancel() {}});
  const stop = feed.start();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(feed.snapshot().view.prompt, 'Plan it');
  await feed.steer('Two nights only');
  assert.deepEqual(steered, [['t', 'Two nights only', 'turn-1']]);
  assert.equal(feed.snapshot().view.blocks.at(-1).text, 'Two nights only');
  stop();
});

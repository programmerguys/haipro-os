import test from 'node:test';
import assert from 'node:assert/strict';
import {blocksFromEvents, blocksFromSession, blocksFromTranscript, liveBlockId, promptLooksLong, reconcileSteers, toolKind, withSteer} from './taskRun.ts';
import {projectSession} from './session.ts';
import {taskTraceTextFor} from '../i18n/taskTrace.ts';
import {FAIL_AFTER, TaskRunFeed} from '../hooks/taskRunFeed.ts';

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

test('a T3-backed run: text per activity item, results land on the call they name', () => {
  const view = blocksFromEvents([
    ev(1, 'user_message', {text: 'Ship the fix', itemId: 'u1'}),
    ev(2, 'reasoning', {text: 'Looking at', itemId: 'r1'}),
    ev(3, 'reasoning', {text: 'Second thought', itemId: 'r2'}),
    ev(4, 'reasoning', {text: ' the test', itemId: 'r1'}),
    ev(5, 'tool_call', {id: 'c1', name: 'Bash', input: {command: 'npm test'}}),
    ev(6, 'tool_call', {id: 'a1', name: 'Agent', input: {description: 'Study the logs'}}),
    ev(7, 'tool_result', {id: 'c1', output: '1 failing', isError: true}),
    ev(8, 'text_delta', {text: 'Fixed.', itemId: 'm1'}),
    ev(9, 'text_delta', {text: 'Pushed.', itemId: 'm2'}),
  ], [], true);
  assert.equal(view.prompt, 'Ship the fix');
  assert.deepEqual(view.blocks.map(block => [block.kind, block.title, block.status]), [
    ['thinking', 'Looking at the test', 'done'], ['thinking', 'Second thought', 'done'], ['command', 'Bash npm test', 'failed'],
    ['tool', 'Agent Study the logs', 'done'], ['result', 'Fixed.', 'done'], ['result', 'Pushed.', 'running'],
  ]);
  assert.match(view.blocks[2].detail, /1 failing/, 'the result reached its own command, not the later Agent block');
});

test('a long prompt folds past four lines (wide characters count twice)', () => {
  assert.equal(promptLooksLong('Fix the flaky test'), false);
  assert.equal(promptLooksLong('one\ntwo\nthree\nfour'), false);
  assert.equal(promptLooksLong('one\ntwo\nthree\nfour\nfive'), true);
  assert.equal(promptLooksLong('x'.repeat(44 * 4)), false);
  assert.equal(promptLooksLong('x'.repeat(44 * 4 + 1)), true);
  assert.equal(promptLooksLong('确认 CI 全绿合入 PR、更新 Mac bridge 并正式 OTA 推上 Pixel 9 验真。'.repeat(3)), true);
  assert.equal(promptLooksLong('修一下登录页'), false);
});

const runningTask = id => ({id, origin: 'remote', title: 'Live', prompt: 'Do it', status: 'running', startedAtMs: 1, endedAtMs: 0, taskId: id});
const noOther = {readSession: async () => ({}), steerThread: async () => ({}), interruptThread: async () => ({}), readTranscript: async () => ({messages: []})};
const tick = () => new Promise(resolve => setImmediate(resolve));

test('the run feed streams: each poll appends from the cursor; a dropped read keeps every block and retries quietly', async () => {
  const answers = [
    {events: [], nextSeq: 0, card: {status: 'running'}},
    {events: [ev(1, 'reasoning', {text: 'Reading', itemId: 'r1'})], nextSeq: 1, card: {status: 'running'}},
    new Error('GATEWAY_TIMEOUT'),
    {events: [ev(2, 'reasoning', {text: ' the code', itemId: 'r1'}), ev(3, 'tool_call', {id: 'c1', name: 'Bash', input: {command: 'ls'}})], nextSeq: 3, card: {status: 'running'}},
  ];
  const asked = [];
  const fake = {...noOther, delegates: async (operation, args) => {
    asked.push(args.afterSeq);
    const next = answers.shift();
    if (next instanceof Error) throw next;
    return next;
  }};
  const timers = [];
  const feed = new TaskRunFeed(runningTask('dg_00000003abcdef'), fake, {t: taskTraceTextFor('en'), translate: key => key},
    {schedule: run => { timers.push(run); return timers.length; }, cancel() {}});
  const stop = feed.start();
  await tick();
  assert.deepEqual([feed.snapshot().waiting, feed.snapshot().failed, feed.snapshot().loading], [true, false, false], 'open and empty: waiting');
  timers.shift()(); await tick();
  assert.deepEqual(feed.snapshot().view.blocks.map(block => block.title), ['Reading']);
  assert.equal(feed.snapshot().waiting, false);
  timers.shift()(); await tick();
  assert.deepEqual(feed.snapshot().view.blocks.map(block => block.title), ['Reading'], 'a failed read keeps what was shown');
  assert.equal(feed.snapshot().failed, false, 'and says nothing');
  assert.equal(timers.length, 1, 'it tries again at the next tick');
  timers.shift()(); await tick();
  assert.deepEqual(feed.snapshot().view.blocks.map(block => [block.kind, block.title]), [['thinking', 'Reading the code'], ['command', 'Bash ls']]);
  assert.deepEqual(asked, [0, 0, 1, 1], 'every read starts at the last seen seq');
  stop();
});

test('the run feed: nothing readable after a few tries says so; an older bridge refusing T3 runs ends there too', async () => {
  let reads = 0;
  const fake = {...noOther, delegates: async () => { reads += 1; throw Object.assign(new Error('DELEGATE_NOT_NATIVE'), {code: 'DELEGATE_NOT_NATIVE'}); }};
  const timers = [];
  const feed = new TaskRunFeed(runningTask('dg_00000004abcdef'), fake, {t: taskTraceTextFor('en'), translate: key => key},
    {schedule: run => { timers.push(run); return timers.length; }, cancel() {}});
  const stop = feed.start();
  await tick();
  assert.deepEqual([feed.snapshot().failed, feed.snapshot().loading], [false, true], 'one miss: still reading');
  for (let i = 1; i < FAIL_AFTER; i++) { timers.shift()(); await tick(); }
  assert.equal(reads, FAIL_AFTER);
  assert.deepEqual([feed.snapshot().failed, feed.snapshot().loading, feed.snapshot().waiting], [true, false, false]);
  stop();
});

test('the run feed: a finished run whose first read fails is read again a few times, then left alone', async () => {
  let reads = 0;
  const fake = {...noOther, delegates: async () => {
    reads += 1;
    if (reads === 1) throw new Error('NETWORK');
    return {events: [ev(1, 'done', {status: 'completed', summary: 'All good'})], nextSeq: 1, card: {status: 'completed'}};
  }};
  const timers = [];
  const feed = new TaskRunFeed({...runningTask('dg_00000005abcdef'), status: 'done'}, fake, {t: taskTraceTextFor('en'), translate: key => key},
    {schedule: run => { timers.push(run); return timers.length; }, cancel() {}});
  const stop = feed.start();
  await tick();
  assert.equal(timers.length, 1);
  timers.shift()(); await tick();
  assert.deepEqual(feed.snapshot().view.blocks.map(block => block.title), ['All good']);
  assert.equal(timers.length, 0, 'a finished run is not polled once read');
  stop();
});

test('a long finished run is read to its end, page after page', async () => {
  const pages = [];
  const fake = {...noOther, delegates: async (operation, args) => {
    assert.equal(operation, 'events');
    pages.push(args.afterSeq);
    const from = args.afterSeq + 1, to = Math.min(from + args.limit - 1, 450);
    return {events: Array.from({length: to - from + 1}, (_, i) => ev(from + i, 'tool_call', {name: 'Bash', input: {command: `echo ${from + i}`}})),
      nextSeq: to, lastSeq: 450, card: {taskId: 'dg_00000006abcdef', nodeId: 'mac', provider: 'codex', title: 'Count', status: 'completed', startedAtMs: 1}};
  }};
  const timers = [];
  const feed = new TaskRunFeed(runningTask('dg_00000006abcdef'), fake, {t: taskTraceTextFor('en'), translate: key => key},
    {schedule: run => { timers.push(run); return timers.length; }, cancel() {}});
  const stop = feed.start();
  await tick(); await tick();
  assert.deepEqual(pages, [0, 200, 400]);
  assert.equal(feed.snapshot().view.blocks.length, 450);
  assert.equal(timers.length, 0, 'nothing is left to read');
  stop();
});

test('a step keeps its whole command and its output apart', () => {
  const command = `printf '%s' ${'x'.repeat(500)}`;
  const [block] = blocksFromEvents([ev(1, 'tool_call', {name: 'Bash', input: {command}}), ev(2, 'tool_result', {output: 'one\ntwo'})]).blocks;
  assert.equal(block.subject, command);
  assert.equal(block.output, 'one\ntwo');
});

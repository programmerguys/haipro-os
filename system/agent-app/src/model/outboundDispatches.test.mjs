import test from 'node:test';
import assert from 'node:assert/strict';
import {extractOutboundDispatches, findTargetMessage} from './outboundDispatches.ts';

const URI = 'content://org.agentos.assistant.open-access';

const contentCall = (id, method, argObj, answerObj, status = 'completed') => {
  const arg = JSON.stringify(argObj).replace(/'/g, `'\\''`);
  return {
    id,
    type: 'commandExecution',
    titleKey: 'command',
    name: '',
    status,
    text: `/system/bin/sh -c 'content call --uri ${URI} --method ${method} --arg '\\''${arg}'\\'''\nResult: Bundle[{result=${JSON.stringify(answerObj)}}]`,
  };
};

const PROJECTS = [
  {id: 'proj_tomorrowsee00001', name: 'TomorrowSee', icon: 'rocket', conversationId: 'conv-tomorrowsee'},
  {id: 'proj_research000002', name: 'Research Bot', icon: 'book', conversationId: 'conv-research'},
  {id: 'proj_current0000003', name: 'Current Bot', icon: 'code', conversationId: 'conv-current'},
];

const THREADS = [
  {id: 'conv-tomorrowsee', title: 'TomorrowSee'},
  {id: 'conv-plain', title: 'Trip Planning'},
];

test('extracts a single local sessions/send dispatch and resolves Bot name and icon', () => {
  const activity = [
    contentCall(
      'act-1',
      'sessions/send',
      {sessionId: 'conv-tomorrowsee', text: '帮我调研一下明天发布会的竞品动态'},
      {ok: true, result: {scope: 'local', provider: 'phone', sessionId: 'conv-tomorrowsee', sent: true, queued: true, taskId: 'task-101', busy: false, chars: 16}},
    ),
  ];

  const dispatches = extractOutboundDispatches(activity, {
    currentConversationId: 'conv-main',
    projects: PROJECTS,
    threads: THREADS,
    sentAtMs: 1_700_000_000_000,
  });

  assert.equal(dispatches.length, 1);
  assert.deepEqual(dispatches[0], {
    id: 'task-101',
    activityId: 'act-1',
    method: 'sessions/send',
    targetProjectId: 'proj_tomorrowsee00001',
    targetConversationId: 'conv-tomorrowsee',
    targetName: 'TomorrowSee',
    targetIcon: 'rocket',
    messageText: '帮我调研一下明天发布会的竞品动态',
    previewText: '帮我调研一下明天发布会的竞品动态',
    taskId: 'task-101',
    sentAtMs: 1_700_000_000_000,
  });
});

test('extracts multiple outbound dispatches across different Bots and sessions/create with prompt', () => {
  const activity = [
    contentCall(
      'act-1',
      'sessions/send',
      {sessionId: 'conv-tomorrowsee', text: 'Check release notes'},
      {ok: true, result: {scope: 'local', provider: 'phone', sessionId: 'conv-tomorrowsee', sent: true, queued: true, taskId: 'task-201'}},
    ),
    contentCall(
      'act-2',
      'sessions/send',
      {sessionId: 'conv-research', text: 'Compare pricing tiers'},
      {ok: true, result: {scope: 'local', provider: 'phone', sessionId: 'conv-research', sent: true, queued: true, taskId: 'task-202'}},
    ),
    contentCall(
      'act-3',
      'sessions/create',
      {title: 'Flight Watch', prompt: 'Monitor Tokyo flights for Friday'},
      {ok: true, result: {scope: 'local', provider: 'phone', sessionId: 'conv-new-1', created: true, title: 'Flight Watch', queued: true, taskId: 'task-203'}},
    ),
  ];

  const dispatches = extractOutboundDispatches(activity, {
    currentConversationId: 'conv-main',
    projects: PROJECTS,
    threads: THREADS,
  });

  assert.equal(dispatches.length, 3);
  assert.deepEqual(dispatches.map(d => [d.targetName, d.targetConversationId, d.messageText]), [
    ['TomorrowSee', 'conv-tomorrowsee', 'Check release notes'],
    ['Research Bot', 'conv-research', 'Compare pricing tiers'],
    ['Flight Watch', 'conv-new-1', 'Monitor Tokyo flights for Friday'],
  ]);
});

test('preserves two distinct messages sent to the same Bot in one turn', () => {
  const activity = [
    contentCall(
      'act-1',
      'sessions/send',
      {sessionId: 'conv-tomorrowsee', text: 'First task'},
      {ok: true, result: {scope: 'local', sessionId: 'conv-tomorrowsee', sent: true, queued: true, taskId: 'task-a'}},
    ),
    contentCall(
      'act-2',
      'sessions/send',
      {sessionId: 'conv-tomorrowsee', text: 'Second task'},
      {ok: true, result: {scope: 'local', sessionId: 'conv-tomorrowsee', sent: true, queued: true, taskId: 'task-b'}},
    ),
  ];

  const dispatches = extractOutboundDispatches(activity, {
    currentConversationId: 'conv-main',
    projects: PROJECTS,
  });

  assert.equal(dispatches.length, 2);
  assert.deepEqual(dispatches.map(d => d.messageText), ['First task', 'Second task']);
});

test('excludes dispatches targeting the current conversation or current project', () => {
  const activity = [
    contentCall(
      'act-self-conv',
      'sessions/send',
      {sessionId: 'conv-current', text: 'Self message'},
      {ok: true, result: {scope: 'local', sessionId: 'conv-current', sent: true, queued: true, taskId: 'task-self'}},
    ),
    contentCall(
      'act-other',
      'sessions/send',
      {sessionId: 'conv-plain', text: 'Other thread message'},
      {ok: true, result: {scope: 'local', sessionId: 'conv-plain', sent: true, queued: true, taskId: 'task-other'}},
    ),
  ];

  const dispatches = extractOutboundDispatches(activity, {
    currentConversationId: 'conv-current',
    currentProjectId: 'proj_current0000003',
    projects: PROJECTS,
    threads: THREADS,
  });

  assert.equal(dispatches.length, 1);
  assert.equal(dispatches[0].targetConversationId, 'conv-plain');
  assert.equal(dispatches[0].targetName, 'Trip Planning');
});

test('ignores failed, stopped, remote-only, empty-create, and unrelated tool calls without false positives', () => {
  const activity = [
    // Failed status
    contentCall(
      'act-fail-status',
      'sessions/send',
      {sessionId: 'conv-tomorrowsee', text: 'Should fail'},
      {ok: true, result: {scope: 'local', sessionId: 'conv-tomorrowsee', sent: true, queued: true, taskId: 'task-f1'}},
      'failed',
    ),
    // Broker rejected ok:false
    contentCall(
      'act-rejected',
      'sessions/send',
      {sessionId: 'conv-tomorrowsee', text: 'Backlog full'},
      {ok: false, code: 'SESSIONS_SEND_BACKLOG'},
    ),
    // Remote Mac session (not jumpable inside phone conversation list)
    contentCall(
      'act-remote',
      'sessions/send',
      {scope: 'remote', provider: 'codex', sessionId: '019a-mini-1', text: 'Run tests on Mac'},
      {ok: true, result: {scope: 'remote', provider: 'codex', sessionId: '019a-mini-1', sent: true, accepted: true}},
    ),
    // sessions/create without prompt
    contentCall(
      'act-create-empty',
      'sessions/create',
      {title: 'Empty Room'},
      {ok: true, result: {scope: 'local', sessionId: 'conv-empty', created: true, queued: false}},
    ),
    // Normal sessions/list and sessions/read
    contentCall(
      'act-list',
      'sessions/list',
      {scope: 'local'},
      {ok: true, result: {sessions: [{sessionId: 'conv-tomorrowsee', title: 'TomorrowSee'}]}},
    ),
    contentCall(
      'act-read',
      'sessions/read',
      {sessionId: 'conv-tomorrowsee'},
      {ok: true, result: {messages: [{role: 'user', text: 'hi'}]}},
    ),
    // Normal delegate/start
    contentCall(
      'act-delegate',
      'delegate/start',
      {title: 'Fix bug', prompt: 'Fix the test'},
      {ok: true, result: {taskId: 'dg_0123456789abcdef', status: 'running'}},
    ),
    // Shell command merely grepping for sessions/send in source code
    {
      id: 'act-grep',
      type: 'commandExecution',
      titleKey: 'command',
      name: '',
      status: 'completed',
      text: `rg "sessions/send" system/assistant\n{"ok":true,"result":{"sessionId":"conv-tomorrowsee","sent":true,"text":"fake"}}`,
    },
  ];

  const dispatches = extractOutboundDispatches(activity, {
    currentConversationId: 'conv-main',
    projects: PROJECTS,
    threads: THREADS,
  });

  assert.deepEqual(dispatches, []);
});

test('supports projects/send and MCP-style tool calls with explicit messageId', () => {
  const activity = [
    {
      id: 'act-mcp',
      type: 'mcpToolCall',
      titleKey: 'tool',
      name: 'projects/send',
      status: 'completed',
      text: `{"projectId":"proj_tomorrowsee00001","text":"请汇总今天的数据"}\n{"ok":true,"result":{"projectId":"proj_tomorrowsee00001","conversationId":"conv-tomorrowsee","messageId":"msg-999","sent":true}}`,
    },
  ];

  const dispatches = extractOutboundDispatches(activity, {
    currentConversationId: 'conv-main',
    projects: PROJECTS,
  });

  assert.equal(dispatches.length, 1);
  assert.equal(dispatches[0].targetConversationId, 'conv-tomorrowsee');
  assert.equal(dispatches[0].targetName, 'TomorrowSee');
  assert.equal(dispatches[0].targetMessageId, 'msg-999');
});

test('findTargetMessage matches by targetMessageId, taskId, exact text with time window, and prefix fallback', () => {
  const blocks = [
    {id: 'u1', turnId: 't1', role: 'user', text: '帮我查一下竞品', parts: [], startedAtMs: 100_000},
    {id: 'a1', turnId: 't1', role: 'assistant', text: '好的，我查一下', parts: [{id: 'p1'}], startedAtMs: 101_000},
    {id: 'u2', turnId: 'task-777', role: 'user', text: '帮我查一下竞品', parts: [], startedAtMs: 500_000},
    {id: 'u3', turnId: 't3', role: 'user', text: '这是一段很长的跨会话任务指令，包含了多个步骤和验收标准，用来测试前缀匹配逻辑', parts: [], startedAtMs: 900_000},
  ];

  // 1. targetMessageId wins
  assert.deepEqual(
    findTargetMessage(blocks, {targetMessageId: 'u1', taskId: 'task-777', messageText: 'anything'}),
    {index: 0, blockId: 'u1', strategy: 'messageId'},
  );

  // 2. taskId match
  assert.deepEqual(
    findTargetMessage(blocks, {taskId: 'task-777', messageText: 'other'}),
    {index: 2, blockId: 'u2', strategy: 'taskId'},
  );

  // 3. Exact text disambiguated by sentAtMs window
  assert.deepEqual(
    findTargetMessage(blocks, {messageText: '  帮我查一下竞品  ', sentAtMs: 99_500}),
    {index: 0, blockId: 'u1', strategy: 'exactText'},
  );
  assert.deepEqual(
    findTargetMessage(blocks, {messageText: '帮我查一下竞品', sentAtMs: 498_000}),
    {index: 2, blockId: 'u2', strategy: 'exactText'},
  );
  // Without sentAtMs, picks the most recent matching user message
  assert.deepEqual(
    findTargetMessage(blocks, {messageText: '帮我查一下竞品'}),
    {index: 2, blockId: 'u2', strategy: 'exactText'},
  );

  // 4. Prefix fallback (never matches assistant text)
  assert.deepEqual(
    findTargetMessage(blocks, {messageText: '这是一段很长的跨会话任务指令，包含了多个步骤和验收标准'}),
    {index: 3, blockId: 'u3', strategy: 'prefixText'},
  );
  assert.equal(
    findTargetMessage(blocks, {messageText: '好的，我查一下'}),
    null,
  );
});

import test from 'node:test';
import assert from 'node:assert/strict';
import {parseProject} from '../model/projects.ts';
import {botAvatarExpression, botRowPresentation} from './botRowState.ts';

const NOW = 1_765_000_000_000;

const baseProject = (overrides = {}) => parseProject({
  id: 'bot-1',
  name: 'TomorrowSee',
  icon: 'rocket',
  conversationId: 'conv-1',
  defaultCwd: '/Users/haipro/workspace/tomorrowsee-product',
  archived: false,
  runningTaskCount: 0,
  createdAtMs: NOW - 600_000,
  updatedAtMs: NOW - 60_000,
  ...overrides,
});

test('botAvatarExpression maps unified moods and aliases cleanly', () => {
  assert.equal(botAvatarExpression(undefined), 'idle');
  assert.equal(botAvatarExpression('idle'), 'idle');
  assert.equal(botAvatarExpression('thinking'), 'thinking');
  assert.equal(botAvatarExpression('reading'), 'reading');
  assert.equal(botAvatarExpression('browsing'), 'searching');
  assert.equal(botAvatarExpression('working'), 'running');
  assert.equal(botAvatarExpression('error'), 'confused');
  assert.equal(botAvatarExpression('unknown-value'), 'idle');
});

test('never falls back to defaultCwd or systemPrompt when there are no chat messages', () => {
  const prompt = '你是 HaiPro OS 项目的专属 Bot (Supervisor)，负责跟进发版和 Issue。';
  const zh = botRowPresentation({project: baseProject({systemPrompt: prompt}), language: 'zh'});
  assert.equal(zh.working, false);
  assert.equal(zh.mood, 'idle');
  assert.equal(zh.subtitle, '还没有消息');
  assert.equal(zh.subtitleTone, 'empty');
  assert.doesNotMatch(zh.subtitle, /tomorrowsee-product|\/Users\/|Supervisor|专属 Bot/);

  // Even if a system prompt or context envelope leaks into preview/latestSummary, never render it.
  const leaked = botRowPresentation({
    project: baseProject({systemPrompt: prompt, latestSummary: prompt}),
    thread: {id: 'conv-1', title: 'HaiPro OS', preview: '<haipro_project_context>\nname: HaiPro OS', updatedAt: NOW - 1000},
    language: 'zh',
  });
  assert.equal(leaked.subtitle, '还没有消息');
  assert.equal(leaked.subtitleTone, 'empty');

  const en = botRowPresentation({project: baseProject({systemPrompt: prompt}), language: 'en'});
  assert.equal(en.subtitle, 'No messages yet');
  assert.equal(en.subtitleTone, 'empty');
});

test('idle Bot shows latest message preview from broker or newer thread', () => {
  const fromBroker = botRowPresentation({
    project: baseProject({lastMessagePreview: '已整理好今天的产品日报', lastMessageAt: NOW - 10_000}),
    language: 'zh',
  });
  assert.equal(fromBroker.working, false);
  assert.equal(fromBroker.mood, 'idle');
  assert.equal(fromBroker.subtitle, '已整理好今天的产品日报');
  assert.equal(fromBroker.subtitleTone, 'message');

  const fromThread = botRowPresentation({
    project: baseProject({lastMessagePreview: '旧消息', lastMessageAt: NOW - 60_000}),
    thread: {id: 'conv-1', title: 'TomorrowSee', preview: 'hi', lastReplyText: '刚刚更新完 PR 了', updatedAt: NOW - 5_000, activityAt: NOW - 5_000},
    language: 'zh',
  });
  assert.equal(fromThread.subtitle, '刚刚更新完 PR 了');
  assert.equal(fromThread.timestampMs, NOW - 5_000);
});

test('working Bot renders live activity status and animated mood from broker, taskState, or liveMood', () => {
  const computer = botRowPresentation({
    project: baseProject({runningTaskCount: 1, activeActivity: 'computer', lastMessagePreview: '旧消息'}),
    language: 'zh',
  });
  assert.equal(computer.working, true);
  assert.equal(computer.mood, 'computer');
  assert.equal(computer.subtitle, '正在操作电脑…');
  assert.equal(computer.subtitleTone, 'active');

  const browsing = botRowPresentation({
    project: baseProject({runningTaskCount: 1, activeActivity: 'browsing'}),
    language: 'en',
  });
  assert.equal(browsing.mood, 'searching');
  assert.equal(browsing.subtitle, 'Using browser…');

  const readingStep = botRowPresentation({
    project: baseProject(),
    taskState: {status: 'inProgress', questions: [], step: {type: 'mcpToolCall', tool: 'read_file', server: 'agy', namespace: '', title: ''}},
    language: 'zh',
  });
  assert.equal(readingStep.working, true);
  assert.equal(readingStep.mood, 'reading');
  assert.equal(readingStep.subtitle, '正在查看文件…');

  const liveFile = botRowPresentation({
    project: baseProject(),
    liveMood: {expression: 'reading', line: 'read', subject: 'App.tsx'},
    language: 'zh',
  });
  assert.equal(liveFile.working, true);
  assert.equal(liveFile.mood, 'reading');
  assert.equal(liveFile.subtitle, '正在查看 App.tsx…');

  const waiting = botRowPresentation({
    project: baseProject(),
    taskState: {status: 'needsYou', questions: []},
    language: 'zh',
  });
  assert.equal(waiting.working, true);
  assert.equal(waiting.mood, 'noticing');
  assert.equal(waiting.subtitle, '等你处理…');
});

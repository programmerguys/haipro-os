import test from 'node:test';
import assert from 'node:assert/strict';
import {languageFor, languageFromLocales} from '../i18n/index.ts';
import {projectsTextFor} from '../i18n/projects.ts';
import {taskTraceTextFor} from '../i18n/taskTrace.ts';
import {systemAiTextFor} from '../i18n/systemAi.ts';
import {assistantScreensTextFor} from '../i18n/assistantScreens.ts';
import {chatText} from '../chat/chatText.ts';
import {formatSeparator} from '../chat/chatTimestamp.ts';
import {shortDuration} from './projects.ts';
import {cardDuration} from './delegationTimeline.ts';
import {accountsSummary, connectionChoices, connectionWarnings} from './assistantConnection.ts';

test('languageFromLocales resolves zh/en from languageTag with languageCode fallback', () => {
  assert.equal(languageFor('zh-CN'), 'zh');
  assert.equal(languageFor('zh-Hans-CN'), 'zh');
  assert.equal(languageFor('en-US'), 'en');
  assert.equal(languageFromLocales([{languageTag: 'zh-Hans-CN', languageCode: 'zh'}]), 'zh');
  assert.equal(languageFromLocales([{languageTag: '', languageCode: 'zh'}]), 'zh');
  assert.equal(languageFromLocales([{languageTag: 'en-US', languageCode: 'en'}]), 'en');
  assert.equal(languageFromLocales([]), 'en');
  assert.equal(languageFromLocales(null), 'en');
});

test('chat, projects, trace and timestamp copy switch cleanly between en and zh without mixed labels', () => {
  const ctEn = chatText('en');
  const ctZh = chatText('zh');
  assert.equal(ctEn('liveTalk'), 'Live Talk');
  assert.equal(ctZh('liveTalk'), '实时通话');
  assert.equal(ctZh('liveReconnect'), '重新连接');
  assert.equal(ctZh('panels'), '面板');
  assert.equal(ctZh('plugins'), '插件');
  assert.equal(ctEn('screens'), 'Screens');
  assert.equal(ctZh('screens'), '屏幕');
  assert.equal(ctZh('searchPlaceholder'), '搜索…');
  assert.equal(ctZh('messageTaku'), '给 TAKU 发消息…');
  assert.equal(ctZh('replyInTask'), '在此任务中回复…');

  const ptEn = projectsTextFor('en');
  const ptZh = projectsTextFor('zh');
  assert.equal(ptEn.allTasks, 'All Tasks');
  assert.equal(ptZh.allTasks, '全部任务');
  assert.equal(ptZh.allTasksCount, '{open} 个运行中 · 共 {count} 个');
  assert.equal(ptZh.thisPhone, '本机');
  assert.equal(ptZh.statusDone, '已完成');
  assert.equal(ptZh.singleChat, '主对话');
  assert.equal(ptZh.prompt, '任务指令');
  assert.equal(ptZh.steerLabel, '↳ 中途补充指令');
  assert.equal(ptZh.steerPlaceholder, '中途补充指令…');
  assert.ok(!/Single Chat|PROMPT|Steer/.test(ptZh.singleChat + ptZh.prompt + ptZh.steerLabel + ptZh.steerPlaceholder));

  assert.equal(shortDuration(19_000, 'en'), '19s');
  assert.equal(shortDuration(19_000, 'zh'), '19秒');
  assert.equal(shortDuration(120_000, 'zh'), '2分');
  assert.equal(shortDuration(3_900_000, 'zh'), '1小时05分');

  assert.equal(cardDuration(84_000, 'en'), '1m 24s');
  assert.equal(cardDuration(84_000, 'zh'), '1分24秒');

  const now = new Date(2026, 11, 8, 12, 45).getTime();
  const at = new Date(2026, 11, 8, 12, 39).getTime();
  assert.equal(formatSeparator(at, now, 'en', true), 'Today 12:39');
  assert.equal(formatSeparator(at, now, 'zh', true), '今天 12:39');

  const ttEn = taskTraceTextFor('en');
  const ttZh = taskTraceTextFor('zh');
  assert.equal(ttEn.worked, 'Worked for {duration} · {steps}');
  assert.match(ttZh.worked, /^已执行/);
});

test('systemAi, assistantConnection, and assistantScreens cover all zh and en keys', () => {
  const aiEn = systemAiTextFor('en');
  const aiZh = systemAiTextFor('zh');
  assert.equal(aiEn('accountAndConnection'), 'Account and connection');
  assert.equal(aiZh('accountAndConnection'), '账号与连接');
  assert.equal(aiZh('liveEngineTitle'), '实时通话引擎');
  assert.equal(aiZh('appsAndFeatures'), '应用与功能');
  assert.equal(aiZh('recentCalls'), '最近调用');

  assert.match(accountsSummary(true, 'zh'), /已登录/);
  assert.match(accountsSummary(false, 'zh'), /使用 Google 登录/);
  const choicesZh = connectionChoices({model: '', agy: {installed: false}}, 'zh');
  assert.match(choicesZh[0].sub, /尚未安装/);
  const warnZh = connectionWarnings({model: 'missing', agy: {installed: true, state: 'ready', models: [{id: 'gemini-4'}]}}, 'zh');
  assert.match(warnZh[0], /暂不可用/);

  const screenEn = assistantScreensTextFor('en');
  const screenZh = assistantScreensTextFor('zh');
  assert.equal(screenEn.taskDetails, 'Task details');
  assert.equal(screenZh.taskDetails, '任务详情');
  assert.equal(screenZh.assistantManagement, '助手管理');
  assert.equal(screenZh.acceptSuggestion, '采纳建议');
  for (const key of Object.keys(screenEn)) {
    assert.ok(screenZh[key].length > 0, `zh.${key} must be non-empty`);
  }
});

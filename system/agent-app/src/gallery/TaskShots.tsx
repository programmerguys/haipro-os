/**
 * Inspired by pingdotgg/t3code (MIT License): the work log's live steps and its "Worked for …" fold.
 *
 * Tasks in the browser gallery (`/components?tasks=all`, `&theme=light`, `&sample=zh`): the sidebar's computer
 * legend over a mixed Task list, a Task turn while it runs, the same turn folded and opened once its answer is in,
 * and a computer's Task page. Real components on sample records; nothing here reaches a phone or a computer.
 */
import React, {useEffect, useState} from 'react';
import {ScrollView, StyleSheet, Text, View} from 'react-native';
import {AssistantBubble} from '../chat/ChatSurfaces';
import {ComputerLegend, RemoteTaskRow} from '../chat/TaskDevices';
import {TaskTrace, TraceView} from '../chat/TaskTrace';
import {applyChatAppearance, chatColors, chatMetrics, chatType, themedStyles} from '../chat/chatTheme';
import {RemoteTaskBody, RemoteTaskHeader} from '../components/RemoteTaskScreen';
import {taskTraceTextFor} from '../i18n/taskTrace';
import {textFor, type TextKey} from '../i18n';
import {computerRoster, filterTaskEntries, mergeTaskEntries, toggleDeviceFilter, type DeviceFilter} from '../model/computers';
import {parseDelegation, type Delegation} from '../model/delegation';
import {parseRemoteStatus} from '../model/remoteTask';
import {projectSession} from '../model/session';
import {traceCounts, traceSteps} from '../model/taskTrace';
import {DeviceIcon} from '../chat/TaskGlyphs';

type SampleLanguage = 'en' | 'zh';
const NOW = Date.UTC(2026, 11, 7, 9, 30);

const copy = {
  en: {request: 'Fix the flaky checkout test', answer: 'The test waited on a real clock. It now uses fake timers; the suite passes 20 times in a row.',
    note: 'Checking the CI logs first.', heading: '**Reading the failing test**\n\nIt times out only on CI.', local: 'Plan the weekend trip',
    localReply: 'Booked the 9:10 train', runs: ['Redesign the settings page', 'Nightly dependency audit', 'Benchmark the image pipeline']},
  zh: {request: '修一下结账页那个不稳定的测试', answer: '这个测试依赖真实时钟。已改用假定时器，整套测试连续 20 次通过。', note: '先看一下 CI 日志。',
    heading: '**阅读失败的测试**\n\n只在 CI 上超时。', local: '规划周末出行', localReply: '已订 9:10 的火车', runs: ['重做设置页', '夜间依赖审计', '图片管线压测']},
};

function sampleTurn(language: SampleLanguage, status: 'inProgress' | 'completed') {
  const text = copy[language];
  const running = status === 'inProgress';
  return projectSession({thread: {id: 'task-sample', turns: [{id: 'turn-sample', status, items: [
    {id: 'u', type: 'userMessage', content: [{type: 'text', text: text.request}]},
    {id: 'r', type: 'reasoning', summary: [text.heading], _streamCompleted: true},
    {id: 'p', type: 'agentMessage', phase: 'commentary', text: text.note},
    {id: 'c1', type: 'commandExecution', command: "/bin/bash -lc 'gh run view --log-failed'", aggregatedOutput: 'checkout.test.ts › times out after 5000 ms', status: 'completed', exitCode: 0},
    {id: 'w', type: 'webSearch', query: 'jest fake timers async', status: 'completed'},
    {id: 'f', type: 'fileChange', status: 'completed', changes: [{path: 'src/checkout/checkout.test.ts'}, {path: 'src/checkout/clock.ts'}]},
    {id: 'c2', type: 'commandExecution', command: "/bin/bash -lc 'npm test -- checkout'", aggregatedOutput: running ? '' : 'Tests: 42 passed', status: running ? 'inProgress' : 'completed', exitCode: running ? undefined : 0},
    ...(running ? [] : [{id: 'a', type: 'agentMessage', phase: 'final_answer', text: text.answer}]),
  ]}]}, native: {ready: true, activeTurnId: running ? 'turn-sample' : ''}}).blocks;
}

const run = (n: number, fields: Record<string, unknown>): Delegation => parseDelegation({taskId: `dg_${String(n).padStart(8, '0')}c0ffee`,
  nodeId: 'mac-mini', nodeLabel: 'Mac mini', provider: 'claude', model: 'claude-opus-5-5', status: 'completed', startedAtMs: NOW - n * 600_000,
  finishedAtMs: NOW - n * 600_000 + 240_000, summary: 'All checks green.', ...fields}) as Delegation;

function Section({title, children}: {title: string; children: React.ReactNode}) {
  return <View style={styles.section}>
    <Text accessibilityRole="header" style={[chatType.bodySm(), styles.sectionTitle]}>{title}</Text>
    {children}
  </View>;
}

/** `?tasks=all`: every Task surface on sample records. */
export function TaskShot({language, theme}: {language: SampleLanguage; theme: 'dark' | 'light'}) {
  // The chat palette is global; the shot sets it once, before its first styles are read.
  useState(() => applyChatAppearance(theme));
  const [now, setNow] = useState(NOW);
  useEffect(() => {
    const timer = setInterval(() => setNow(value => value + 1000), 1000);
    return () => clearInterval(timer);
  }, []);
  const text = copy[language];
  const t = taskTraceTextFor(language);
  const translate = (key: string) => textFor(language)(key as TextKey);
  const runs = [
    run(1, {title: text.runs[0], status: 'running', finishedAtMs: 0, startedAtMs: NOW - 155_000, summary: ''}),
    run(3, {title: text.runs[1], nodeId: 'macbook-air', nodeLabel: 'MacBook Air', provider: 'codex', model: 'gpt-6.2-sol'}),
    run(9, {title: text.runs[2], nodeId: 'build-vps', nodeLabel: 'Build server', provider: 'gemini', model: 'gemini-4-neon', status: 'failed', summary: 'Out of disk space.'}),
  ];
  const roster = computerRoster(runs, [{nodeId: 'build-vps'}]);
  const [filter, setFilter] = useState<DeviceFilter>('all');
  const computerOf = (delegation: Delegation) => roster.find(computer => computer.nodeId === delegation.nodeId) ?? null;
  const local = [{id: 'local-1', title: text.local, preview: text.local, lastUserText: text.localReply, updatedAt: NOW - 1_200_000, activityAt: NOW - 1_200_000}];
  const entries = filterTaskEntries(mergeTaskEntries(local, runs, roster, NOW), filter);
  const [live] = sampleTurn(language, 'inProgress').filter(block => block.role === 'assistant');
  const [done] = sampleTurn(language, 'completed').filter(block => block.role === 'assistant');
  const remoteLive = parseRemoteStatus({card: runs[0], live: {status: 'running', elapsedMs: 155_000, summary: language === 'zh' ? '读取设置页组件\n改写布局' : 'Reading the settings components\nRewriting the layout', outputTail: 'vite v6 building…\n✓ 214 modules transformed'}});
  const remoteDone = parseRemoteStatus({card: runs[1]});
  return <ScrollView style={styles.page} contentContainerStyle={styles.stream}>
    <Section title="Sidebar · computer legend + mixed Task list">
      <View style={styles.sidebar}>
        <Text style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>{language === 'zh' ? '任务' : 'Tasks'}</Text>
        <ComputerLegend roster={roster} filter={filter} onFilter={next => setFilter(toggleDeviceFilter(filter, next))} language={language}/>
        {entries.map(entry => entry.kind === 'remote'
          ? <RemoteTaskRow key={entry.id} delegation={entry.delegation} computer={entry.computer} language={language} now={NOW} onPress={() => {}}/>
          : <View key={entry.id} style={styles.localRow}>
            <View style={styles.localLine}><DeviceIcon kind="phone" size={15} color={chatColors.textPlaceholder}/>
              <Text numberOfLines={1} style={[chatType.bodyLg(language === 'zh'), styles.primary, styles.grow]}>{entry.thread.title}</Text></View>
            <Text numberOfLines={1} style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>{entry.thread.lastUserText}</Text>
          </View>)}
      </View>
    </Section>
    <Section title="Task turn · running (live steps)">
      {live && <TaskTrace block={live} language={language} now={now}/>}
    </Section>
    <Section title="Task turn · finished (folded above the answer)">
      {done && <TaskTrace block={{...done, startedAtMs: NOW - 24_000, completedAtMs: NOW}} language={language}/>}
      {done && <AssistantBubble><Text style={[chatType.bodyLg(language === 'zh'), styles.primary]}>{text.answer}</Text></AssistantBubble>}
    </Section>
    <Section title="Task turn · finished, opened for review">
      {done && <TraceView id="opened" steps={traceSteps(done, t, translate)} counts={traceCounts(done)} active={false} status="completed"
        durationMs={24_000} language={language} defaultOpen/>}
    </Section>
    <Section title="Computer Task page · running">
      {remoteLive && <RemoteTaskHeader read={remoteLive} computer={computerOf(runs[0])} language={language} now={now}/>}
      {remoteLive && <RemoteTaskBody read={remoteLive} computer={computerOf(runs[0])} language={language} now={now}/>}
    </Section>
    <Section title="Computer Task page · done">
      {remoteDone && <RemoteTaskHeader read={remoteDone} computer={computerOf(runs[1])} language={language} now={NOW}/>}
      {remoteDone && <RemoteTaskBody read={remoteDone} computer={computerOf(runs[1])} language={language} now={NOW}/>}
    </Section>
  </ScrollView>;
}

const styles = themedStyles(() => StyleSheet.create({
  page: {flex: 1, backgroundColor: chatColors.backdropFallback},
  stream: {paddingHorizontal: chatMetrics.side, paddingTop: 20, paddingBottom: 48, gap: 28, maxWidth: 440, width: '100%', alignSelf: 'center'},
  section: {gap: 10},
  sectionTitle: {color: chatColors.textPlaceholder, textTransform: 'uppercase', letterSpacing: 0.6},
  sidebar: {gap: 8},
  localRow: {paddingHorizontal: 8, paddingVertical: 12, gap: 4},
  localLine: {flexDirection: 'row', alignItems: 'center', gap: 8},
  primary: {color: chatColors.textPrimary},
  tertiary: {color: chatColors.textTertiary},
  grow: {flex: 1},
}));

/**
 * The v2.0 workspace in the browser gallery (`/components?projects=all`, `&theme=light`, `&sample=zh`): the sidebar
 * with Single Chat and Projects, the new-project form, a conversation with its Task strip under the title, and the
 * Task run sheet pulled up over it (prompt block, run blocks with the live one streaming, a steer block across the
 * middle). Real components on sample records; nothing here reaches a phone or a computer.
 */
import React, {useState} from 'react';
import {ScrollView, StyleSheet, Text, View} from 'react-native';
import {AssistantBubble} from '../chat/ChatSurfaces';
import {ChatSidebar} from '../chat/ChatSidebar';
import {TOP_STRIP_HEIGHT, TopTaskStrip} from '../chat/TopTaskStrip';
import {TaskRunSheet} from '../chat/TaskRunSheet';
import {applyChatAppearance, chatColors, chatMetrics, chatType, themedStyles} from '../chat/chatTheme';
import {computerRoster} from '../model/computers';
import {parseDelegation, type Delegation} from '../model/delegation';
import {parseProjectList, stripTasks} from '../model/projects';
import type {TaskRunView} from '../model/taskRun';

type SampleLanguage = 'en' | 'zh';
const NOW = Date.UTC(2026, 11, 8, 9, 30);
const noop = () => {};
const PHONE = {width: 390, height: 844};

const copy = {
  en: {projects: ['Checkout redesign', 'Docs site', 'Nightly data jobs'], summaries: ['Tests green on Mac mini; PR ready for review', 'Search index rebuilt', ''],
    runs: ['Redesign settings', 'Audit dependencies', 'Fix flaky test'], local: 'Plan the weekend',
    prompt: 'Redesign the settings page: group the toggles by topic, keep the current colours, and make sure the page still passes the a11y checks.',
    thinking: 'Reading the settings components', thinkingDetail: 'Three files hold the layout: SettingsPage.tsx, ToggleRow.tsx and theme.ts. The toggles are one flat list today.',
    search: 'Grep "ToggleRow" in src/', searchDetail: 'src/settings/SettingsPage.tsx:41\nsrc/settings/ToggleRow.tsx:3\nsrc/account/Privacy.tsx:88',
    command: 'Bash npm test -- settings', commandDetail: '$ npm test -- settings\nPASS settings/SettingsPage.test.tsx (12 tests)\nTests: 12 passed',
    steer: 'Also add a dark-mode toggle to the header, defaulting to the system setting.',
    file: 'Edit src/settings/Header.tsx', fileDetail: 'src/settings/Header.tsx\nsrc/settings/theme.ts',
    live: 'Adding the dark-mode toggle', liveDetail: 'Adding the dark-mode toggle to the header. It reads the system setting first, then',
    chat: 'Mac mini is reworking the settings page; I’ll tell you when the PR is up.',
    longPrompt: 'Confirm CI is green and merge PR #63 (branch feat/sessions-read-no-truncation). Then update the Mac bridge from main: back up the installed '
      + 'haipro-node-bridge.py, copy the new one in, restart the LaunchAgent and check the log for errors. After that, build the release APKs, sign them with '
      + 'the OTA key, publish the manifest and push it to the Pixel 9; wait for its report, then verify on the phone that a long Task opens on its live steps '
      + 'and that nothing in the header or the sidebar moved.'},
  zh: {projects: ['结账页改版', '文档站', '夜间数据任务'], summaries: ['Mac mini 上测试全绿，PR 待评审', '搜索索引已重建', ''],
    runs: ['重做设置页', '依赖审计', '修复不稳定测试'], local: '规划周末出行',
    prompt: '重做设置页：按主题给开关分组，保持现有配色，并确保页面仍能通过无障碍检查。',
    thinking: '阅读设置页组件', thinkingDetail: '布局分布在三个文件：SettingsPage.tsx、ToggleRow.tsx 和 theme.ts。目前所有开关是一个平铺列表。',
    search: 'Grep "ToggleRow" in src/', searchDetail: 'src/settings/SettingsPage.tsx:41\nsrc/settings/ToggleRow.tsx:3\nsrc/account/Privacy.tsx:88',
    command: 'Bash npm test -- settings', commandDetail: '$ npm test -- settings\nPASS settings/SettingsPage.test.tsx (12 tests)\nTests: 12 passed',
    steer: '顺便在顶栏加一个深色模式开关，默认跟随系统。',
    file: 'Edit src/settings/Header.tsx', fileDetail: 'src/settings/Header.tsx\nsrc/settings/theme.ts',
    live: '正在添加深色模式开关', liveDetail: '正在把深色模式开关加到顶栏。先读取系统设置，然后',
    chat: 'Mac mini 正在重做设置页，PR 提好后我告诉你。',
    longPrompt: '确认 PR #63（分支 feat/sessions-read-no-truncation）CI 全绿后合入。然后从 main 更新 Mac 上的 bridge：先备份已安装的 haipro-node-bridge.py，'
      + '拷入新版本，重启 LaunchAgent，并检查日志没有报错。接着构建 release APK，用 OTA 密钥签名，发布 manifest 并推送到 Pixel 9；等它回报后，在手机上确认'
      + '打开一个长指令的任务时第一眼就能看到实时执行块，顶栏和侧边栏都没有变化。'},
};

const run = (n: number, fields: Record<string, unknown>): Delegation => parseDelegation({taskId: `dg_${String(n).padStart(8, '0')}c0ffee`,
  nodeId: 'mac-mini', nodeLabel: 'Mac mini', provider: 'claude', model: 'claude-opus-5-5', status: 'completed', startedAtMs: NOW - n * 600_000,
  finishedAtMs: NOW - n * 600_000 + 240_000, summary: '', ...fields}) as Delegation;

function Section({title, children}: {title: string; children: React.ReactNode}) {
  return <View style={styles.section}>
    <Text accessibilityRole="header" style={[chatType.bodySm(), styles.sectionTitle]}>{title}</Text>
    {children}
  </View>;
}

/** `?projects=all`: the v2.0 workspace on sample records. */
export function ProjectShot({language, theme}: {language: SampleLanguage; theme: 'dark' | 'light'}) {
  // The chat palette is global; the shot sets it once, before its first styles are read.
  useState(() => applyChatAppearance(theme));
  const text = copy[language];
  const projects = parseProjectList({projects: text.projects.map((name, index) => ({id: `p${index}`, name, icon: ['code', 'bolt', 'flask'][index],
    conversationId: `conv-${index}`, archived: false, runningTaskCount: [2, 0, 1][index], latestSummary: text.summaries[index],
    createdAtMs: NOW - 9e7, updatedAtMs: NOW - [60_000, 7_200_000, 86_400_000 * 2][index]}))});
  const runs = [
    run(1, {title: text.runs[0], status: 'running', finishedAtMs: 0, startedAtMs: NOW - 155_000}),
    run(3, {title: text.runs[1], nodeId: 'macbook-air', nodeLabel: 'MacBook Air', provider: 'codex', model: 'gpt-6.2-sol'}),
    run(5, {title: text.runs[2], status: 'failed'}),
  ];
  const roster = computerRoster(runs);
  // A background run dispatched on this phone (no computer, so no device mark) waits on the owner beside the computers' runs.
  const strip = stripTasks({project: [{id: 'dg_local00000001', kind: 'delegate', title: text.local, prompt: text.local, status: 'needsYou',
    startedAtMs: NOW - 42_000, updatedAtMs: NOW - 42_000}], delegations: runs, roster}, NOW);
  const view: TaskRunView = {prompt: text.prompt, blocks: [
    {kind: 'thinking', id: 'b1', title: text.thinking, detail: text.thinkingDetail, status: 'done'},
    {kind: 'search', id: 'b2', title: text.search, detail: text.searchDetail, status: 'done'},
    {kind: 'command', id: 'b3', title: text.command, detail: text.commandDetail, status: 'done'},
    {kind: 'steer', id: 's1', text: text.steer, atMs: NOW - 70_000},
    {kind: 'file', id: 'b4', title: text.file, detail: text.fileDetail, status: 'done'},
    {kind: 'result', id: 'b5', title: text.live, detail: text.liveDetail, status: 'running'},
  ]};
  const sidebar = (testID: string, create = false) => <View testID={testID} style={[styles.phone, {height: 720}]}>
    <ChatSidebar language={language} threads={[]} threadId="main" primaryThreadId="main" isMainChat now={NOW} insets={{top: 0, bottom: 0}} imeBottom={0}
      projects={{list: projects, computers: roster, initialCreate: create}}
      actions={{openMainChat: noop, openProject: noop, createProject: async () => projects[0], openSettings: noop, openPanels: noop, openPlugins: noop, openScreens: noop, close: noop}}/>
  </View>;
  const conversation = (testID: string, sheet: boolean, sheetView: TaskRunView = view) => <View testID={testID} style={[styles.phone, {height: PHONE.height}]}>
    <View style={styles.titleRow}><Text style={[chatType.bodyXlMedium(), styles.primary]}>TAKU</Text></View>
    <TopTaskStrip tasks={strip} language={language} now={NOW} top={chatMetrics.header} onOpen={noop}/>
    <View style={[styles.conversation, {paddingTop: chatMetrics.header + TOP_STRIP_HEIGHT + 12}]}>
      <AssistantBubble><Text style={[chatType.bodyLg(language === 'zh'), styles.primary]}>{text.chat}</Text></AssistantBubble>
    </View>
    {sheet && <TaskRunSheet task={strip[1]} view={sheetView} language={language} now={NOW} hostHeight={PHONE.height} bottomInset={16}
      onSteer={async () => {}} onStop={async () => {}} onClose={noop} initialExpanded={['b3']}/>}
  </View>;
  return <ScrollView style={styles.page} contentContainerStyle={styles.stream}>
    <Section title="v2.0 · Original sidebar: Taku Bot on top, the Bots in the Tasks' place">{sidebar('shot-workspace-sidebar')}</Section>
    <Section title="v2.0 · New Bot (+): name, face, who it is; computer and folder folded away">{sidebar('shot-new-project', true)}</Section>
    <Section title="v2.0 · Task strip under the title">{conversation('shot-task-strip', false)}</Section>
    <Section title="v2.0 · Task run sheet: prompt block, run blocks, steer block, live block">{conversation('shot-task-sheet', true)}</Section>
    <Section title="v2.0 · Task run sheet: a long prompt folds to four lines; nothing recorded yet, waiting for output">
      {conversation('shot-task-sheet-long', true, {prompt: text.longPrompt, blocks: []})}</Section>
    <Section title="v2.0 · Task run sheet: a long prompt folded above the live steps">
      {conversation('shot-task-sheet-long-live', true, {...view, prompt: text.longPrompt})}</Section>
  </ScrollView>;
}

const styles = themedStyles(() => StyleSheet.create({
  page: {flex: 1, backgroundColor: chatColors.backdropFallback},
  stream: {paddingHorizontal: chatMetrics.side, paddingTop: 20, paddingBottom: 48, gap: 28, maxWidth: 440, width: '100%', alignSelf: 'center'},
  section: {gap: 10},
  sectionTitle: {color: chatColors.textPlaceholder, textTransform: 'uppercase', letterSpacing: 0.6},
  phone: {width: '100%', maxWidth: PHONE.width, alignSelf: 'center', borderRadius: 28, overflow: 'hidden', backgroundColor: chatColors.backdropFallback,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  titleRow: {position: 'absolute', top: 0, left: 0, right: 0, height: chatMetrics.header, alignItems: 'center', justifyContent: 'center'},
  conversation: {paddingHorizontal: chatMetrics.side, gap: 12},
  primary: {color: chatColors.textPrimary},
}));

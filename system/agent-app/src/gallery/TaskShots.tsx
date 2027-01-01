/**
 * Inspired by pingdotgg/t3code (MIT License): the work log's live steps and its "Worked for …" fold.
 *
 * Tasks in the browser gallery (`/components?tasks=all`, `&theme=light`, `&sample=zh`): the restrained sidebar (no
 * legend row; a filter button left of New task, its panel, the small device glyphs and the imported conversations'
 * tool marks), an imported conversation's page before, during and after it is taken over, a Task turn while it runs
 * and folded once its answer is in, and a computer's Task page. Real components on sample records; nothing here
 * reaches a phone or a computer.
 */
import React, {useEffect, useState} from 'react';
import {ScrollView, StyleSheet, Text, View} from 'react-native';
import {AssistantBubble} from '../chat/ChatSurfaces';
import {ChatSidebar} from '../chat/ChatSidebar';
import {AdoptedTurn, ImportedBanner, ImportedComposer, ImportedHistory} from '../chat/ImportedSession';
import {TaskTrace, TraceView} from '../chat/TaskTrace';
import {applyChatAppearance, chatColors, chatMetrics, chatType, themedStyles} from '../chat/chatTheme';
import {PendingTask, RemoteTaskBody, RemoteTaskConversation, RemoteTaskHeader} from '../components/RemoteTaskScreen';
import {taskTraceTextFor} from '../i18n/taskTrace';
import {textFor, type TextKey} from '../i18n';
import {computerRoster} from '../model/computers';
import {parseSessionList, parseTranscript, type ExternalSession} from '../model/externalSessions';
import {extendRoster, type TaskListView} from '../model/taskListView';
import {parseDelegation, type Delegation} from '../model/delegation';
import {parseRemoteStatus} from '../model/remoteTask';
import {projectSession} from '../model/session';
import {blocksFromEvents} from '../model/taskRun';
import {traceCounts, traceSteps} from '../model/taskTrace';

type SampleLanguage = 'en' | 'zh';
const NOW = Date.UTC(2026, 11, 7, 9, 30);
const noop = () => {};

const copy = {
  en: {request: 'Fix the flaky checkout test', answer: 'The test waited on a real clock. It now uses fake timers; the suite passes 20 times in a row.',
    note: 'Checking the CI logs first.', heading: '**Reading the failing test**\n\nIt times out only on CI.', local: 'Plan the weekend trip',
    localReply: 'Booked the 9:10 train', runs: ['Redesign the settings page', 'Nightly dependency audit', 'Benchmark the image pipeline'],
    imported: ['Migrate the auth middleware', 'Why is the Docker build slow?', 'Refactor the payment webhooks'],
    previews: ['Next: move session checks into the edge layer', 'Layer caching is off in CI', 'Split the handler per provider'],
    history: ['Why does the Docker build take 9 minutes in CI?', 'Two causes: the build context ships node_modules (1.2 GB), and layer caching is off because the runner starts clean. A .dockerignore and the registry cache bring it to about 2 minutes.',
      'Do the .dockerignore first.', 'Added .dockerignore (node_modules, .git, dist). The context is now 38 MB; the build took 4m 10s.'],
    voice: ['Look through the open pull requests of the photo app and tell me which ones can be merged today', 'I will check the open pull requests first, then their test results.',
      'Two of them are green. I am reading the third, whose upload test fails.', 'Two can be merged today:\n\n- **#41** shows the album covers sooner\n- **#43** fixes the date filter\n\n**#42** has to wait: its upload test fails on slow networks.',
      'Leave #43 out, it changes too much.', 'Then only **#41** goes in today.', 'Codex stopped: the computer ran out of disk space.'],
    next: 'Now turn on the registry cache and run it again.', adoptedReport: 'Registry cache on (type=registry, mode=max). Cold build 4m 02s, warm build 1m 48s.'},
  zh: {request: '修一下结账页那个不稳定的测试', answer: '这个测试依赖真实时钟。已改用假定时器，整套测试连续 20 次通过。', note: '先看一下 CI 日志。',
    heading: '**阅读失败的测试**\n\n只在 CI 上超时。', local: '规划周末出行', localReply: '已订 9:10 的火车', runs: ['重做设置页', '夜间依赖审计', '图片管线压测'],
    imported: ['迁移鉴权中间件', 'Docker 构建为什么这么慢？', '重构支付回调'], previews: ['下一步：把会话校验挪到边缘层', 'CI 上没开层缓存', '按渠道拆分处理器'],
    history: ['CI 上 Docker 构建为什么要 9 分钟？', '两个原因：构建上下文带上了 node_modules（1.2 GB），而且每次都是全新 runner，层缓存没生效。加 .dockerignore 并启用镜像仓库缓存，大约能降到 2 分钟。',
      '先加 .dockerignore。', '已添加 .dockerignore（node_modules、.git、dist）。上下文降到 38 MB，构建用时 4 分 10 秒。'],
    voice: ['帮我看看相册应用还没合并的 PR，告诉我今天哪几个可以合', '我先看还开着的 PR，再看它们的测试结果。', '有两个全部通过。第三个的上传测试失败，我正在看原因。',
      '今天可以合两个：\n\n- **#41** 相册封面加载更快\n- **#43** 修好了日期筛选\n\n**#42** 要再等等，它的上传测试在慢网络下会失败。', '#43 先不合，改动太大。', '那今天只合 **#41**。',
      'Codex 中断了：电脑磁盘空间不足。'],
    next: '现在把镜像仓库缓存打开，再跑一次。', adoptedReport: '已启用镜像仓库缓存（type=registry, mode=max）。冷构建 4 分 02 秒，热构建 1 分 48 秒。'},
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

/** A run's record as a computer's bridge sends it, up to [stage]. The text is invented. */
function sampleRecord(language: SampleLanguage, stage: 'running' | 'done' | 'failed') {
  const say = copy[language].voice;
  const events: [string, Record<string, unknown>][] = [
    ['user_message', {text: `${say[0]}\n\n(Said by voice on my phone. End with a short summary of the result in the language of this request, in plain sentences.)`}],
    ['text_delta', {text: say[1], itemId: 'm1'}],
    ['tool_call', {id: 'c1', name: 'Bash', input: {command: 'gh pr list --state open --json number,title'}}],
    ['tool_result', {id: 'c1', output: '#41  Show album covers sooner\n#42  Retry failed uploads\n#43  Fix the date filter'}],
    ['tool_call', {id: 'c2', name: 'Bash', input: {command: 'gh pr checks 41 && gh pr checks 43'}}],
    ['tool_result', {id: 'c2', output: 'build  pass\ntest   pass\nlint   pass'}],
    ['text_delta', {text: say[2], itemId: 'm2'}],
    ['reasoning', {text: '**Reading the failing test**', itemId: 'r1'}],
    ['tool_call', {id: 'c3', name: 'Bash', input: {command: 'gh run view --log-failed'}}],
    ...(stage === 'running' ? [] : [['tool_result', {id: 'c3', isError: stage === 'failed', output: stage === 'failed' ? 'No space left on device'
      : Array.from({length: 40}, (_, line) => `upload.test.ts:${line + 12}  retry ${line + 1} after ${(line + 1) * 250} ms`).join('\n')}]] as [string, Record<string, unknown>][]),
    ...(stage === 'done' ? [['tool_call', {id: 'f1', name: 'Edit', input: {file_path: 'src/upload/upload.test.ts'}}], ['text_delta', {text: say[3], itemId: 'm3'}],
      ['user_message', {text: say[4]}], ['text_delta', {text: say[5], itemId: 'm4'}], ['done', {status: 'completed', summary: say[5]}]] as [string, Record<string, unknown>][] : []),
    ...(stage === 'failed' ? [['done', {status: 'failed', summary: say[6]}]] as [string, Record<string, unknown>][] : []),
  ];
  let turn = 1;
  return blocksFromEvents(events.map(([kind, data], index) => ({seq: index + 1, turn: kind === 'user_message' && index ? ++turn : turn, kind, data, at: NOW - 155_000 + index * 9000})), [], stage === 'running');
}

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
  const sessions = parseSessionList({sessions: [
    {nodeId: 'mac-mini', nodeLabel: 'Mac mini', originSource: 'codex', sessionId: 'cx-1', title: text.imported[1], preview: text.previews[1], updatedAt: NOW - 300_000, adopted: false},
    {nodeId: 'macbook-air', nodeLabel: 'MacBook Air', originSource: 't3', sessionId: 't3-1', title: text.imported[0], preview: text.previews[0], updatedAt: NOW - 2_400_000, adopted: false},
    {nodeId: 'mac-mini', nodeLabel: 'Mac mini', originSource: 'claude-code', sessionId: 'cc-1', title: text.imported[2], preview: text.previews[2], updatedAt: NOW - 7_200_000, adopted: false},
  ]});
  const roster = extendRoster(computerRoster(runs, [{nodeId: 'build-vps'}]), sessions);
  const computerOf = (delegation: Delegation) => roster.find(computer => computer.nodeId === delegation.nodeId) ?? null;
  const local = [{id: 'local-1', title: text.local, preview: text.local, lastUserText: text.localReply, updatedAt: NOW - 1_200_000, activityAt: NOW - 1_200_000}];
  const [live] = sampleTurn(language, 'inProgress').filter(block => block.role === 'assistant');
  const [done] = sampleTurn(language, 'completed').filter(block => block.role === 'assistant');
  const remoteLive = parseRemoteStatus({card: runs[0], live: {status: 'running', elapsedMs: 155_000, summary: language === 'zh' ? '读取设置页组件\n改写布局' : 'Reading the settings components\nRewriting the layout', outputTail: 'vite v6 building…\n✓ 214 modules transformed'}});
  const remoteDone = parseRemoteStatus({card: runs[1]});
  const voiced = (['running', 'done', 'failed'] as const).map(stage => ({stage, view: sampleRecord(language, stage), read: parseRemoteStatus({
    card: run(1, {taskId: 'dg_0123456789ab', title: text.voice[0], provider: 'codex', model: 'gpt-6.2-sol', status: stage === 'done' ? 'completed' : stage, startedAtMs: NOW - 155_000,
      finishedAtMs: stage === 'running' ? 0 : NOW, summary: stage === 'running' ? '' : text.voice[stage === 'failed' ? 6 : 5]}),
    ...(stage === 'running' ? {live: {status: 'running', elapsedMs: 155_000, summary: '', outputTail: ''}} : {})})}));
  const sidebar = (testID: string, view?: TaskListView, panel = false) => <View testID={testID} style={styles.sidebar}>
    <ChatSidebar language={language} threads={[{id: 'main', title: 'TAKU', preview: '', updatedAt: NOW}, ...local]} threadId="main" primaryThreadId="main" isMainChat
      remote={{delegations: runs, roster}} imported={{sessions}} initialView={view} initialFilterOpen={panel} insets={{top: 0, bottom: 0}} imeBottom={0}
      actions={{openThread: noop, openMainChat: noop, newChat: noop, openSettings: noop, openPlugins: noop, openScreens: noop, close: noop, openRemoteTask: noop, openImported: noop}}/>
  </View>;
  const imported = sessions[0];
  const transcript = parseTranscript({messages: text.history.map((line, index) => ({seq: index + 1, role: index % 2 ? 'assistant' : 'user', text: line}))});
  const adoptedRun = parseRemoteStatus({card: run(0, {taskId: 'dg_00000000ad0b7ed0', title: text.next, provider: 'codex', model: 'gpt-6.2-sol', summary: text.adoptedReport,
    startedAtMs: NOW - 128_000, finishedAtMs: NOW})});
  const adoptingRun = parseRemoteStatus({card: run(0, {taskId: 'dg_00000000ad0b7ed1', title: text.next, provider: 'codex', model: 'gpt-6.2-sol', status: 'running', finishedAtMs: 0,
    startedAtMs: NOW - 42_000, summary: ''}), live: {status: 'running', elapsedMs: 42_000, summary: language === 'zh' ? '读取导入的记录\n修改 CI 工作流' : 'Reading the imported history\nEditing the CI workflow', outputTail: ''}});
  const page = (testID: string, session: ExternalSession, phase: 'imported' | 'adopting' | 'native' | 'unsupported', extra: React.ReactNode = null) =>
    <View testID={testID} style={styles.pageShot}>
      <Text numberOfLines={1} style={[chatType.headingMd(language === 'zh'), styles.primary, styles.pageTitle]}>{session.title}</Text>
      <ImportedBanner session={session} computer={roster.find(computer => computer.nodeId === session.nodeId) ?? null} phase={phase} language={language}/>
      <ImportedHistory messages={transcript.messages} hasMore={false} outgoing={phase === 'imported' || phase === 'unsupported' ? [] : [{id: 'o1', text: text.next, status: phase === 'adopting' ? 'sending' : 'sent'}]} language={language}/>
      {extra}
      <ImportedComposer value={phase === 'imported' ? text.next : ''} onChange={noop} onSend={noop} phase={phase} notice="" language={language}/>
    </View>;
  return <ScrollView style={styles.page} contentContainerStyle={styles.stream}>
    <Section title="Sidebar · restrained: no legend row, filter left of New task, imported tool marks">
      {sidebar('shot-sidebar')}
    </Section>
    <Section title="Sidebar · filter & sort panel open (the device legend lives here)">
      {sidebar('shot-sidebar-panel', {device: 'node:mac-mini', origin: 'all', sort: 'recent'}, true)}
    </Section>
    <Section title="Imported conversation · not yet taken over (banner + composer)">
      {page('shot-imported', imported, 'imported')}
    </Section>
    <Section title="Imported conversation · first message sent, importing">
      {page('shot-adopting', imported, 'adopting', adoptingRun && <AdoptedTurn read={adoptingRun} computer={roster[0]} language={language} now={now}/>)}
    </Section>
    <Section title="Imported conversation · now a HaiPro Task (banner gone, turn folded)">
      {page('shot-native', imported, 'native', adoptedRun && <AdoptedTurn read={adoptedRun} computer={roster[0]} language={language} now={NOW}/>)}
    </Section>
    <Section title="Imported conversation · older system cannot take it over">
      {page('shot-unsupported', sessions[2], 'unsupported')}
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
    {voiced.map(({stage, view, read}) => read && <Section key={stage} title={`Computer Task page · whole conversation, ${stage}`}>
      <View testID={`shot-conversation-${stage}`} style={styles.pageShot}>
        <RemoteTaskHeader read={read} computer={computerOf(read.delegation)} language={language} now={now}/>
        <RemoteTaskConversation read={read} view={view} language={language} now={now}/>
      </View>
    </Section>)}
    <Section title="Computer Task page · still being handed over">
      <View testID="shot-conversation-pending" style={styles.pageShot}><PendingTask title={text.voice[0]} waited={false} language={language}/></View>
    </Section>
    <Section title="Computer Task page · without a readable record, running">
      {remoteLive && <RemoteTaskHeader read={remoteLive} computer={computerOf(runs[0])} language={language} now={now}/>}
      {remoteLive && <RemoteTaskBody read={remoteLive} computer={computerOf(runs[0])} language={language} now={now}/>}
    </Section>
    <Section title="Computer Task page · without a readable record, done">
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
  sidebar: {height: 900, marginHorizontal: -chatMetrics.side, borderRadius: 20, overflow: 'hidden', backgroundColor: chatColors.backdropFallback},
  pageShot: {gap: 14, padding: 16, borderRadius: 20, backgroundColor: chatColors.backdropFallback, borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  pageTitle: {textAlign: 'center'},
  primary: {color: chatColors.textPrimary},
  tertiary: {color: chatColors.textTertiary},
  grow: {flex: 1},
}));

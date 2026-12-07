/**
 * Standalone delegation cards in the browser gallery (`/components?delegations=all`, `&theme=light`, `&sample=zh`):
 * a conversation where TAKU dispatches work twice around two replies (each dispatch its own card between messages),
 * then the card catalogue: Claude Opus 5.5 running on ① Mac mini, Gemini 4 Neon done on ② MacBook Air, a long prompt
 * cut at three lines, a card without a title, a failed GPT run and a queued T3 one. A tap on a card pulls up the run
 * sheet, as in the app. Real components on sample records; nothing here reaches a phone or a computer.
 */
import React, {useState} from 'react';
import {ScrollView, StyleSheet, Text, View} from 'react-native';
import {AssistantBubble} from '../chat/ChatSurfaces';
import {StandaloneDelegationCardView} from '../chat/StandaloneDelegationCard';
import {TaskRunSheet} from '../chat/TaskRunSheet';
import {applyChatAppearance, chatColors, chatMetrics, chatType, themedStyles} from '../chat/chatTheme';
import {computerRoster} from '../model/computers';
import {parseDelegation, type Delegation} from '../model/delegation';
import {cardComputer} from '../model/delegationTimeline';
import {stripFromDelegation} from '../model/projects';

type SampleLanguage = 'en' | 'zh';
const NOW = Date.UTC(2026, 11, 8, 9, 30);
const PHONE = {width: 390, height: 844};

const copy = {
  en: {ask: 'Can you get the settings redesign going on the Mac mini, and have the Air check the docs build?',
    reply1: 'On it: the Mac mini takes the settings page.', reply2: 'And the MacBook Air is checking the docs build.',
    title1: 'Redesign the settings page',
    prompt1: 'Redesign the settings page: group the toggles by topic, keep the current colours, make sure the page still passes the a11y checks, then open a PR against main with screenshots of both themes and a short summary of every change you made and why.',
    prompt2: 'Run the docs build and fix any broken links it reports.',
    title3: 'Fix the flaky checkout test', prompt3: 'checkout.spec.ts fails about one run in five on CI. Find out why and make it deterministic.',
    prompt4: 'Summarise the open PRs on the docs site.', progress: 'Bash npm test -- settings'},
  zh: {ask: '让 Mac mini 开始重做设置页，再让 Air 检查一下文档站构建？',
    reply1: '好的，设置页交给 Mac mini。', reply2: '文档站构建交给 MacBook Air 检查。',
    title1: '重做设置页',
    prompt1: '重做设置页：按主题给开关分组，保持现有配色，确保页面仍能通过无障碍检查，然后向 main 提一个 PR，附上深浅两套主题的截图，并简要说明每一处改动以及改动的原因，方便评审快速看懂。',
    prompt2: '跑一遍文档站构建，修掉它报出的所有失效链接。',
    title3: '修复不稳定的结账测试', prompt3: 'checkout.spec.ts 在 CI 上大约五次挂一次。查明原因并让它稳定。',
    prompt4: '汇总文档站当前所有待合并的 PR。', progress: 'Bash npm test -- settings'},
};

const record = (n: number, fields: Record<string, unknown>): Delegation => parseDelegation({taskId: `dg_${String(n).padStart(8, '0')}c0ffee`,
  nodeId: 'mac-mini', nodeLabel: 'Mac mini', nodeIndex: 1, provider: 'claude', model: 'claude-opus-5-5', status: 'running', ...fields}) as Delegation;

function Section({title, children}: {title: string; children: React.ReactNode}) {
  return <View style={styles.section}>
    <Text accessibilityRole="header" style={[chatType.bodySm(), styles.sectionTitle]}>{title}</Text>
    {children}
  </View>;
}

/** `?delegations=all`: standalone delegation cards on sample records. */
export function DelegationShot({language, theme}: {language: SampleLanguage; theme: 'dark' | 'light'}) {
  useState(() => applyChatAppearance(theme));
  const text = copy[language];
  const [open, setOpen] = useState<Delegation | null>(null);
  const claude = record(1, {title: text.title1, promptPreview: text.prompt1, createdAtMs: NOW - 84_000, startedAtMs: NOW - 84_000, lastProgress: text.progress});
  const gemini = record(2, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air', nodeIndex: 2, provider: 'antigravity', model: 'gemini-4-neon',
    promptPreview: text.prompt2, status: 'completed', createdAtMs: NOW - 200_000, durationMs: 138_000});
  const gpt = record(3, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air', nodeIndex: 2, provider: 'openai', model: 'gpt-6.2', title: text.title3,
    promptPreview: text.prompt3, status: 'failed', createdAtMs: NOW - 900_000, updatedAtMs: NOW - 858_000, turnCount: 2});
  const t3 = record(4, {provider: 't3', model: '', promptPreview: text.prompt4, status: 'queued', createdAtMs: NOW - 3000});
  const all = [claude, gemini, gpt, t3];
  const roster = computerRoster(all);
  const card = (delegation: Delegation) => <StandaloneDelegationCardView key={delegation.taskId} delegation={delegation}
    computer={cardComputer(delegation, roster)} language={language} now={NOW} onOpen={setOpen}/>;
  const zh = language === 'zh';
  return <ScrollView style={styles.page} contentContainerStyle={styles.stream}>
    <Section title="Standalone delegation · in the timeline between two replies">
      <View testID="shot-delegation-timeline" style={[styles.phone, styles.timeline]}>
        <View style={styles.user}><Text style={[chatType.bodyLg(zh), styles.userText]}>{text.ask}</Text></View>
        <AssistantBubble><Text style={[chatType.bodyLg(zh), styles.primary]}>{text.reply1}</Text></AssistantBubble>
        {card(claude)}
        <AssistantBubble><Text style={[chatType.bodyLg(zh), styles.primary]}>{text.reply2}</Text></AssistantBubble>
        {card(gemini)}
      </View>
    </Section>
    <Section title="Standalone delegation · catalogue (running, done, failed, queued; with and without title)">
      <View testID="shot-delegation-cards" style={styles.cards}>{all.map(card)}</View>
    </Section>
    {open && <View style={[styles.sheetHost, {height: PHONE.height}]}>
      <TaskRunSheet task={{...stripFromDelegation(open, roster), prompt: open.prompt ?? ''}} view={{prompt: open.prompt ?? '', blocks: []}} language={language}
        now={NOW} hostHeight={PHONE.height} bottomInset={16} onSteer={async () => {}} onClose={() => setOpen(null)}/>
    </View>}
  </ScrollView>;
}

const styles = themedStyles(() => StyleSheet.create({
  page: {flex: 1, backgroundColor: chatColors.backdropFallback},
  stream: {paddingHorizontal: chatMetrics.side, paddingTop: 20, paddingBottom: 48, gap: 28, maxWidth: 440, width: '100%', alignSelf: 'center'},
  section: {gap: 10},
  sectionTitle: {color: chatColors.textPlaceholder, textTransform: 'uppercase', letterSpacing: 0.6},
  phone: {width: '100%', maxWidth: PHONE.width, alignSelf: 'center', borderRadius: 28, overflow: 'hidden', backgroundColor: chatColors.backdropFallback,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  timeline: {paddingHorizontal: chatMetrics.side, paddingVertical: 20, gap: chatMetrics.itemGap},
  user: {alignSelf: 'flex-end', maxWidth: '85%', borderRadius: 20, paddingHorizontal: 14, paddingVertical: 10, backgroundColor: chatColors.bubble},
  userText: {color: chatColors.userText},
  primary: {color: chatColors.textPrimary},
  cards: {gap: 12},
  sheetHost: {position: 'absolute', left: 0, right: 0, top: 0},
}));

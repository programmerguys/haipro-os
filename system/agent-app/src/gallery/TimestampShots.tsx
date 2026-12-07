/**
 * The conversation's time lines in the browser gallery (`/components?timestamps=all`, `&theme=light`, `&sample=zh`):
 * a week of sample messages with their iMessage-style lines (a new day, a gap of five minutes or more, the
 * conversation's first message), the same rows slid left to show each message's minute, and a live list to drag.
 * The real separator and reveal components on sample rows; the bubbles are plain stand-ins.
 */
import React, {useState} from 'react';
import {Animated, ScrollView, StyleSheet, Text, View} from 'react-native';
import {AssistantBubble} from '../chat/ChatSurfaces';
import {MessageTimeSeparator, TimeRevealProvider, TimeRevealRow, useTimeReveal} from '../chat/MessageTimeSeparator';
import {applyChatAppearance, chatColors, chatMetrics, chatType, themedStyles} from '../chat/chatTheme';
import {rowTimes, TIME_REVEAL_WIDTH, timeSeparators, type TimedRow} from '../chat/chatTimestamp';

type SampleLanguage = 'en' | 'zh';
/** Tuesday 8 Dec 2026, 15:00 on the viewer's clock, so the lines read the same in every time zone. */
const NOW = new Date(2026, 11, 8, 15, 0).getTime();
const at = (month: number, day: number, hour: number, minute: number, year = 2026) => new Date(year, month - 1, day, hour, minute).getTime();

const copy: Record<SampleLanguage, [string, string][]> = {
  en: [['Remind me what we decided about the venue?', 'The rooftop on Hanover St, 40 seats, deposit due Friday.'],
    ['Book the train to Hangzhou for Saturday morning', 'Booked the 9:10, seat 7F. The ticket is in your Wallet.'],
    ['Any word from the landlord?', 'Not yet. I will nudge them at 6 if nothing comes in.'],
    ['Summarise the design review notes', 'Three changes: tighter header, quieter timestamps, one accent colour.'],
    ['And the action items?', 'Jev owns the header, you own the copy pass, both due Thursday.'],
    ['Draft a reply to Mei', 'Here is a short one: "Thursday works — see you at 3."'],
    ['Send it', 'Sent.']],
  zh: [['场地最后定的是哪儿来着？', '汉诺威街的屋顶露台，40 个座位，周五前付定金。'],
    ['帮我订周六上午去杭州的火车', '已订 9:10 那班，7F 座，车票在钱包里。'],
    ['房东回消息了吗？', '还没有。6 点还没回的话我再提醒一次。'],
    ['总结一下设计评审的要点', '三处改动：标题栏收紧、时间戳更克制、只留一个强调色。'],
    ['待办呢？', 'Jev 负责标题栏，你负责文案，周四前都要完成。'],
    ['帮我给 Mei 回一条', '简短版：“周四可以，3 点见。”'],
    ['发吧', '已发送。']],
};
/** When each exchange happened: last year, last week, this week, yesterday, and today with a gap and a quick follow-up. */
const moments = [at(12, 30, 18, 5, 2025), at(11, 28, 10, 30), at(12, 6, 19, 20), at(12, 7, 22, 40), at(12, 8, 9, 2), at(12, 8, 14, 31), at(12, 8, 14, 33)];

interface SampleRow extends TimedRow {text: string}

function sampleRows(language: SampleLanguage): SampleRow[] {
  return copy[language].flatMap(([ask, answer], index) => {
    const turnId = `t${index}`, started = moments[index];
    return [{id: `${turnId}/u`, turnId, role: 'user' as const, text: ask},
      {id: `${turnId}/a`, turnId, role: 'assistant' as const, text: answer, startedAtMs: started, completedAtMs: started + 40_000}];
  });
}

function Conversation({rows, language}: {rows: SampleRow[]; language: SampleLanguage}) {
  const times = rowTimes(rows, NOW);
  const separators = timeSeparators(rows, NOW);
  const zh = language === 'zh';
  return <View style={styles.list}>{rows.map((row, index) => {
    const bubble = row.role === 'user'
      ? <View style={styles.userWrap}><View style={styles.userBubble}><Text style={[chatType.bodyLg(zh), styles.userText]}>{row.text}</Text></View></View>
      : <AssistantBubble><Text style={chatType.bodyLg(zh)}>{row.text}</Text></AssistantBubble>;
    const separator = separators.get(row.id);
    return <View key={row.id}>
      {separator && <MessageTimeSeparator atMs={separator.atMs} nowMs={NOW} withDay={separator.withDay} language={language} testID={`shot-separator-${row.id}`}/>}
      <TimeRevealRow atMs={times[index]}>{bubble}</TimeRevealRow>
    </View>;
  })}</View>;
}

function Section({title, children}: {title: string; children: React.ReactNode}) {
  return <View style={styles.section}><Text style={[chatType.bodySm(), styles.sectionTitle]}>{title}</Text>{children}</View>;
}

export function TimestampShot({language, theme}: {language: SampleLanguage; theme: 'dark' | 'light'}) {
  // The chat palette is global; the shot sets it once, before its first styles are read.
  useState(() => applyChatAppearance(theme));
  const [revealed] = useState(() => new Animated.Value(-TIME_REVEAL_WIDTH));
  const live = useTimeReveal();
  const rows = sampleRows(language);
  return <ScrollView style={styles.page} contentContainerStyle={styles.stream}>
    <Section title="Time lines · first message, new day, 5-minute gap (none between 14:31 and 14:33)">
      <View testID="shot-timestamps" style={styles.frame}><Conversation rows={rows} language={language}/></View>
    </Section>
    <Section title="Slid left · each message's minute at the right edge">
      <View testID="shot-timestamps-revealed" style={styles.frame}>
        <TimeRevealProvider offset={revealed}><Conversation rows={rows.slice(-6)} language={language}/></TimeRevealProvider>
      </View>
    </Section>
    <Section title="Live · drag left, let go and it springs back">
      <View testID="shot-timestamps-live" style={styles.frame} {...live.panHandlers}>
        <TimeRevealProvider offset={live.offset}><Conversation rows={rows.slice(-4)} language={language}/></TimeRevealProvider>
      </View>
    </Section>
  </ScrollView>;
}

const styles = themedStyles(() => StyleSheet.create({
  page: {flex: 1, backgroundColor: chatColors.backdropFallback},
  stream: {paddingHorizontal: chatMetrics.side, paddingTop: 20, paddingBottom: 48, gap: 28, maxWidth: 440, width: '100%', alignSelf: 'center'},
  section: {gap: 10},
  sectionTitle: {color: chatColors.textPlaceholder, textTransform: 'uppercase', letterSpacing: 0.6},
  frame: {paddingHorizontal: chatMetrics.side, paddingVertical: 16, borderRadius: 20, overflow: 'hidden', backgroundColor: chatColors.backdropFallback,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.hairline},
  list: {gap: chatMetrics.replyGap},
  userWrap: {alignItems: 'flex-end', paddingLeft: chatMetrics.bubbleMinInset},
  userBubble: {backgroundColor: chatColors.bubble, padding: 8, borderRadius: 16, borderBottomRightRadius: 4},
  userText: {color: chatColors.userText},
}));

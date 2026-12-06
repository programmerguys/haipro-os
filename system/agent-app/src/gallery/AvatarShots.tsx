/**
 * `?avatar=all` (`&lang=zh` for Chinese lines): Taku Bot's twelve expressions side by side, each at
 * the sidebar's 80 dp and the title row's 40 dp, with the first-person line its bubble would show.
 * `?avatar=<expression>` shows one, as the chat's title row draws it. `?avatar=sidebar-<expression>`
 * shows the title row above the sidebar, both fed one takuFace result as AgentChatScreen feeds them,
 * so the two can be compared at a glance. Sample moods only.
 */
import React from 'react';
import {ScrollView, StyleSheet, Text, View} from 'react-native';
import {AvatarBubble} from '../chat/AvatarBubble';
import {AVATAR_EXPRESSIONS, avatarLineText, takuFace, type AvatarExpression, type AvatarMood} from '../chat/avatarExpression';
import {ChatSidebar} from '../chat/ChatSidebar';
import {chatColors, chatType, themedStyles} from '../chat/chatTheme';
import {TakuBotAvatar} from '../chat/TakuBotAvatar';
import type {Language} from '../i18n';

const SAMPLE: Record<AvatarExpression, AvatarMood> = {
  idle: {expression: 'idle'},
  thinking: {expression: 'thinking', line: 'think'},
  reading: {expression: 'reading', line: 'read', subject: 'app.ts'},
  writing: {expression: 'writing', line: 'write'},
  running: {expression: 'running', line: 'run'},
  phone: {expression: 'phone', line: 'phone'},
  computer: {expression: 'computer', line: 'delegate'},
  searching: {expression: 'searching', line: 'search'},
  recalling: {expression: 'recalling', line: 'recall'},
  noticing: {expression: 'noticing', line: 'notice'},
  happy: {expression: 'happy', line: 'done'},
  confused: {expression: 'confused', line: 'stuck'},
};

const noop = () => {};
/** The title row and the sidebar side by side, as AgentChatScreen draws them from one face. */
function PairShot({expression, language}: {expression: AvatarExpression; language: Language}) {
  const state = expression === 'idle' || expression === 'happy' || expression === 'confused' ? 'idle' : 'working';
  const mood = takuFace(state, SAMPLE[expression]);
  const line = avatarLineText(mood, language);
  return <View style={styles.page}>
    <View style={styles.pairTitle}>
      <TakuBotAvatar state={state} expression={mood.expression} size={40} badge={false}/>
      <AvatarBubble mood={mood} language={language} top={50}/>
    </View>
    <View style={styles.pairSidebar}>
      <ChatSidebar language={language} threads={[]} threadId="main" primaryThreadId="main" isMainChat mainState={state} mainMood={mood} mainLine={line}
        insets={{top: 0, bottom: 0}} imeBottom={0}
        actions={{openThread: noop, openMainChat: noop, newChat: noop, openSettings: noop, openPanels: noop, openPlugins: noop, close: noop}}/>
    </View>
  </View>;
}

export function AvatarShot({expression, language}: {expression: string; language: Language}) {
  const paired = expression.startsWith('sidebar-') ? expression.slice('sidebar-'.length) : '';
  if ((AVATAR_EXPRESSIONS as readonly string[]).includes(paired)) return <PairShot expression={paired as AvatarExpression} language={language}/>;
  const one = (AVATAR_EXPRESSIONS as readonly string[]).includes(expression) ? expression as AvatarExpression : null;
  if (one) return <View style={styles.titleRow}>
    <TakuBotAvatar state="working" expression={one} size={40} badge={false}/>
    <AvatarBubble mood={SAMPLE[one]} language={language} top={50}/>
  </View>;
  return <ScrollView style={styles.page} contentContainerStyle={styles.grid}>
    {AVATAR_EXPRESSIONS.map(name => <View key={name} testID={`avatar-shot-${name}`} style={styles.cell}>
      <View style={styles.faces}>
        <TakuBotAvatar state="idle" expression={name} size={80} badge={false}/>
        <TakuBotAvatar state="idle" expression={name} size={40} badge={false}/>
      </View>
      <Text style={[chatType.bodySmMedium(), styles.name]}>{name}</Text>
      <View style={styles.bubbleSlot}><AvatarBubble mood={SAMPLE[name]} language={language} top={0} side={0}/></View>
    </View>)}
  </ScrollView>;
}

const styles = themedStyles(() => StyleSheet.create({
  page: {flex: 1, backgroundColor: chatColors.backdropFallback},
  grid: {flexDirection: 'row', flexWrap: 'wrap', gap: 16, padding: 16},
  cell: {width: 200, alignItems: 'center', gap: 8, paddingVertical: 12},
  faces: {flexDirection: 'row', alignItems: 'flex-end', gap: 12},
  name: {color: chatColors.textTertiary},
  bubbleSlot: {height: 36, alignSelf: 'stretch'},
  titleRow: {flex: 1, alignItems: 'center', paddingTop: 8, backgroundColor: chatColors.backdropFallback},
  pairTitle: {height: 96, alignItems: 'center', paddingTop: 8},
  pairSidebar: {flex: 1, borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: chatColors.hairline},
}));

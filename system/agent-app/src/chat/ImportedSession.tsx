/**
 * Inspired by pingdotgg/t3code (MIT License): once taken over, the conversation's HaiPro turn draws its live steps and
 * folds them above the answer, as every Task turn does.
 *
 * The pieces of an imported conversation's page (components/ImportedSessionScreen wires them): the note under the
 * title while it is not yet a HaiPro conversation, its history as two-sided bubbles, the HaiPro turn after it is
 * taken over, and the composer. Free of routing and native modules, so the gallery and the tests draw them as they are.
 */
import React from 'react';
import {Pressable, StyleSheet, Text, TextInput, View} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {circledNumber, type Computer} from '../model/computers';
import {isOpen} from '../model/delegation';
import {sourceName, type ExternalSession, type ImportedMessage} from '../model/externalSessions';
import {remoteCounts, remoteDuration, remoteItemStatus, remoteSteps, type RemoteRead} from '../model/remoteTask';
import type {ImportPhase, Notice, Outgoing} from '../hooks/importedConversation';
import {fill, taskTraceTextFor} from '../i18n/taskTrace';
import {taskListTextFor} from '../i18n/taskList';
import {containsChinese} from '../theme';
import {AssistantBubble, GlassRim} from './ChatSurfaces';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {OriginIcon} from './TaskGlyphs';
import {TraceView} from './TaskTrace';

type Language = 'en' | 'zh';

/** "Mac mini" as the note names it: with its number when the phone numbers computers (`① Mac mini`). */
const deviceName = (session: ExternalSession, computer: Computer | null) =>
  computer ? `${circledNumber(computer.number)} ${computer.label}` : session.nodeLabel;

/** The note's words for a phase; '' once the conversation is HaiPro's. */
export function bannerText(phase: ImportPhase, session: ExternalSession, computer: Computer | null, language: Language): string {
  const t = taskListTextFor(language);
  const values = {source: sourceName(session.source), device: deviceName(session, computer)};
  return phase === 'native' ? '' : fill(phase === 'adopting' ? t.bannerAdopting : phase === 'unsupported' ? t.bannerUnsupported : t.banner, values);
}

/** The note under the title: the tool's mark and one or two lines of secondary ink on a faint fill. Gone once taken over. */
export function ImportedBanner({session, computer, phase, language}: {session: ExternalSession; computer: Computer | null; phase: ImportPhase; language: Language}) {
  const text = bannerText(phase, session, computer, language);
  if (!text) return null;
  return <View testID="imported-banner" accessibilityRole="summary" accessibilityLiveRegion="polite" style={styles.banner}>
    <View style={styles.bannerMark}><OriginIcon source={session.source} size={14} color={chatColors.textSecondary} testID={`imported-banner-${session.source}`}/></View>
    <Text style={[chatType.bodySm(language === 'zh'), styles.bannerText]}>{text}</Text>
  </View>;
}

/** The imported history, oldest first, then what the owner wrote here. */
export function ImportedHistory({messages, hasMore, outgoing, language}: {messages: readonly ImportedMessage[]; hasMore: boolean; outgoing: readonly Outgoing[]; language: Language}) {
  const t = taskListTextFor(language);
  return <View testID="imported-history" style={styles.history}>
    {hasMore && <Text style={[chatType.bodySm(language === 'zh'), styles.quiet, styles.center]}>{t.earlierOmitted}</Text>}
    {messages.map(message => message.role === 'user'
      ? <UserBubble key={`m${message.seq}`} testID={`imported-user-${message.seq}`} text={message.text}/>
      : message.role === 'assistant'
        ? <AssistantBubble key={`m${message.seq}`}>
          <Text testID={`imported-assistant-${message.seq}`} selectable style={[chatType.bodyLg(containsChinese(message.text)), styles.primary]}>{message.text}</Text>
        </AssistantBubble>
        : <Text key={`m${message.seq}`} testID={`imported-other-${message.seq}`} selectable style={[chatType.bodySm(containsChinese(message.text)), styles.quiet, styles.center]}>{message.text}</Text>)}
    {outgoing.map(item => <UserBubble key={item.id} testID={`outgoing-${item.id}`} text={item.text} pending={item.status === 'sending'}/>)}
  </View>;
}

export function UserBubble({text, testID, pending = false}: {text: string; testID: string; pending?: boolean}) {
  return <View testID={testID} style={[styles.user, pending && styles.pending]}>
    <Text selectable style={[chatType.bodyLg(containsChinese(text)), styles.userText]}>{text}</Text>
  </View>;
}

/** The HaiPro turn after the takeover: its steps live (folded once done) and its report. */
export function AdoptedTurn({read, computer, language, now}: {read: RemoteRead; computer: Computer | null; language: Language; now: number}) {
  const t = taskTraceTextFor(language);
  const {delegation, live} = read;
  const steps = remoteSteps(delegation, live, computer, t);
  const open = isOpen(delegation.status);
  return <View testID="adopted-turn" style={styles.turn}>
    <TraceView id={delegation.taskId} steps={steps} counts={remoteCounts(steps)} active={open} status={remoteItemStatus(delegation)}
      durationMs={remoteDuration(delegation, live, now)} language={language}/>
    {!open && !!delegation.summary && <AssistantBubble>
      <Text testID="adopted-report" selectable style={[chatType.bodyLg(containsChinese(delegation.summary)), styles.primary]}>{delegation.summary}</Text>
    </AssistantBubble>}
  </View>;
}

/** The composer: one glass field and a round send button; its placeholder says the first message moves the conversation over. */
export function ImportedComposer({value, onChange, onSend, phase, notice, language}: {
  value: string; onChange: (text: string) => void; onSend: () => void; phase: ImportPhase; notice: Notice; language: Language;
}) {
  const t = taskListTextFor(language);
  const busy = phase === 'adopting';
  const ready = !!value.trim() && !busy;
  return <View style={styles.composerWrap}>
    {!!notice && <Text testID="imported-notice" accessibilityLiveRegion="polite" style={[chatType.bodySm(language === 'zh'), styles.notice]}>{t[notice]}</Text>}
    <View style={styles.composer}>
      <GlassRim radius={24}/>
      <TextInput testID="imported-input" value={value} onChangeText={onChange} multiline editable={!busy}
        placeholder={phase === 'native' ? t.composerNative : t.composer} placeholderTextColor={chatColors.placeholder} accessibilityLabel={phase === 'native' ? t.composerNative : t.composer}
        style={[chatType.bodyLg(containsChinese(value)), styles.primary, styles.input]}/>
      <Pressable testID="imported-send" accessibilityRole="button" accessibilityLabel={t.send} accessibilityState={{disabled: !ready, busy}} disabled={!ready}
        onPress={onSend} hitSlop={6} style={({pressed}) => [styles.send, !ready && styles.sendOff, pressed && styles.pressedOpacity]}>
        <Svg width={18} height={18} viewBox="0 0 24 24" accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
          <Path d="M12 19V5M6 11l6-6 6 6" stroke={ready ? chatColors.textOnInverse : chatColors.textPlaceholder} strokeWidth={2.2} strokeLinecap="round" strokeLinejoin="round" fill="none"/>
        </Svg>
      </Pressable>
    </View>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  banner: {flexDirection: 'row', alignItems: 'flex-start', gap: 8, paddingHorizontal: 12, paddingVertical: 10, borderRadius: 12,
    backgroundColor: chatColors.fillControl},
  bannerMark: {paddingTop: 1},
  bannerText: {flex: 1, color: chatColors.textSecondary},
  history: {gap: 12},
  user: {alignSelf: 'flex-end', maxWidth: '85%', backgroundColor: chatColors.bubble, paddingHorizontal: 12, paddingVertical: 8, borderRadius: 16, borderBottomRightRadius: 4},
  pending: {opacity: 0.6},
  userText: {color: chatColors.userText},
  turn: {gap: 12},
  composerWrap: {gap: 6},
  composer: {flexDirection: 'row', alignItems: 'flex-end', gap: 8, minHeight: 48, paddingLeft: 16, paddingRight: 6, paddingVertical: 6, borderRadius: 24,
    backgroundColor: chatColors.glass},
  input: {flex: 1, maxHeight: 132, paddingVertical: 6},
  send: {width: 36, height: 36, borderRadius: 18, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.send},
  sendOff: {backgroundColor: chatColors.fillControl},
  notice: {color: chatColors.statusFailed, paddingHorizontal: 12},
  pressedOpacity: {opacity: 0.7},
  primary: {color: chatColors.textPrimary},
  quiet: {color: chatColors.textPlaceholder},
  center: {textAlign: 'center', alignSelf: 'center'},
}));

/**
 * A proposal of the event bus in the conversation's stream: an event wants to start a turn here,
 * and nothing runs until the user says so. The card names the source that woke it, says what the
 * event carried in the event's own words (plain text, never instructions), and offers Confirm,
 * Dismiss and Later. Confirm and Dismiss are the bus's own `confirm` and `decline`; Later only
 * folds the card on this device until it is due again. After a Confirm the card follows the
 * queued job until its reply is in the conversation. It shares the Task card's shell and status
 * words, so both read as one family in the stream.
 */
import React, {useEffect, useState} from 'react';
import {Animated, Platform, Pressable, StyleSheet, Text, View} from 'react-native';
import * as Haptics from 'expo-haptics';
import {chatColors, chatMotion, chatType, themedStyles} from './chatTheme';
import {chatText} from './chatText';
import {EventSourceIcon} from './EventSourceIcon';
import {eventRecordHint} from './eventSource';
import {proactiveTextFor} from '../i18n/proactive';
import {clip, isSnoozed, localClock, type ProposalView} from '../model/proactiveEvents';
import {containsChinese} from '../theme';

/** A proposal that closes within this long says when. */
const CLOSING_SOON_MS = 2 * 3_600_000;

export interface ProposalCardProps {
  language: 'en' | 'zh';
  view: ProposalView;
  /** The conversation it would wake, when that is not the page it shows on; '' on that conversation's own page. */
  conversation: string;
  now: number;
  /** Resolve false when the bus did not take the choice; the card then says so and stays open. */
  onConfirm: () => Promise<boolean>;
  onDismiss: () => Promise<boolean>;
  /** Folds the card until later; false when it closes too soon to come back to. */
  onLater: () => boolean;
  /** Unfolds a folded card. */
  onShow: () => void;
  /** Removes the card of a run that failed. */
  onClear: () => void;
  /** Opens the conversation it runs in, once it runs there; absent on that conversation's own page. */
  onView?: () => void;
  /** Opens the Proactivity page. */
  onManage?: () => void;
}

export function ProposalCard({language, view, conversation, now, onConfirm, onDismiss, onLater, onShow, onClear, onView, onManage}: ProposalCardProps) {
  const t = proactiveTextFor(language), ct = chatText(language);
  const zh = language === 'zh';
  const source = t.source(view.binding.source);
  const content = t.content(view, now);
  const [settle] = useState(() => new Animated.Value(1));
  // The status word and the actions change together; a short fade carries the eye across.
  useEffect(() => {
    settle.setValue(0.35);
    Animated.timing(settle, {toValue: 1, duration: chatMotion.colorMs, useNativeDriver: true}).start();
  }, [settle, view.phase]);
  // "Later" had no room left before the proposal closes: said once, on the card it was asked for.
  const [tooLate, setTooLate] = useState(false);

  if (isSnoozed(view, now)) {
    const until = t('laterAt', {time: localClock(view.snoozedUntil)});
    return <Pressable testID={`proposal-fold-${view.taskId}`} accessibilityRole="button" accessibilityLabel={`${source}. ${content.title}. ${until}. ${t('showNow')}`}
      onPress={onShow} style={({pressed}) => [styles.fold, pressed && styles.pressed]}>
      <EventSourceIcon {...eventRecordHint(view.events[0], view.binding.source)} size={16}/>
      <Text numberOfLines={1} style={[chatType.bodyMdMedium(containsChinese(content.title)), styles.foldTitle]}>{content.title}</Text>
      <Text numberOfLines={1} style={[chatType.bodyMd(zh), styles.foldTime]}>{until}</Text>
    </Pressable>;
  }

  const sending = view.phase === 'confirming' || view.phase === 'declining';
  const working = view.phase === 'queued' || view.phase === 'running';
  const status = view.phase === 'failed' ? {text: t('cardFailed'), color: chatColors.textError}
    : working ? {text: ct('inProgress'), color: chatColors.statusProgress} : {text: ct('needsYou'), color: chatColors.statusAttention};
  const facts = [conversation ? t('inConversation', {name: clip(conversation, 40)}) : '', ...content.facts].filter(Boolean).join(' · ');
  // Sentences follow each other with a space in English and directly in Chinese.
  const closing = view.phase === 'open' && view.expiresAt - now < CLOSING_SOON_MS ? t('closesAt', {time: localClock(view.expiresAt)}) : '';
  const note = view.phase === 'failed' ? clip(view.message, 200)
    : working ? t('cardQueued') : [t(view.binding.permissionMode === 'ask' ? 'cardAsk' : 'cardReadOnly'), closing].filter(Boolean).join(zh ? '' : ' ');
  const confirm = () => {
    if (sending) return;
    if (Platform.OS === 'android') void Haptics.performAndroidHapticsAsync(Haptics.AndroidHaptics.Confirm).catch(() => {});
    void onConfirm();
  };
  const later = () => { if (!onLater()) setTooLate(true); };

  return <View testID={`proposal-card-${view.taskId}`} style={styles.card}>
    <View style={styles.head}>
      <Pressable testID={`proposal-source-${view.taskId}`} accessibilityRole="button" accessibilityLabel={`${source}. ${t('manage')}`} disabled={!onManage} onPress={onManage} hitSlop={8}
        style={({pressed}) => [styles.badge, pressed && styles.pressed]}>
        <View style={styles.disc}><EventSourceIcon {...eventRecordHint(view.events[0], view.binding.source)} size={16}/></View>
        <Text numberOfLines={1} style={[chatType.bodyMdMedium(containsChinese(source)), styles.source]}>{source}</Text>
      </Pressable>
      <Text accessibilityLiveRegion="polite" numberOfLines={1} style={[chatType.bodyMd(zh), styles.status, {color: status.color}]}>{status.text}</Text>
    </View>
    <Animated.View style={[styles.text, {opacity: settle}]}>
      <Text accessibilityRole="header" numberOfLines={2} style={[chatType.bodyXlMedium(containsChinese(content.title)), styles.title]}>{content.title}</Text>
      {content.lines.map((line, index) => <Text key={index} numberOfLines={content.lines.length > 1 ? 1 : 4} style={[chatType.bodyLg(containsChinese(line)), styles.body]}>{line}</Text>)}
      {!!facts && <Text numberOfLines={2} style={[chatType.bodyMd(containsChinese(facts)), styles.facts]}>{facts}</Text>}
    </Animated.View>
    {!!note && <Text style={[chatType.bodyMd(containsChinese(note)), styles.note]}>{note}</Text>}
    {(view.refused !== '' || tooLate) && <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(zh), styles.refused]}>
      {view.refused !== '' ? t('cardRefused') : t('closesAt', {time: localClock(view.expiresAt)})}</Text>}
    <View style={styles.actions}>
      {(view.phase === 'open' || sending) && <>
        <Pressable testID={`proposal-confirm-${view.taskId}`} accessibilityRole="button" accessibilityLabel={`${t('confirm')}: ${content.title}`}
          accessibilityState={{disabled: sending, busy: view.phase === 'confirming'}} disabled={sending} onPress={confirm}
          style={({pressed}) => [styles.pill, styles.primary, view.phase === 'declining' && styles.idle, pressed && styles.pressed]}>
          <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), styles.primaryText]}>{t('confirm')}</Text>
        </Pressable>
        <Pressable testID={`proposal-dismiss-${view.taskId}`} accessibilityRole="button" accessibilityLabel={`${t('dismiss')}: ${content.title}`}
          accessibilityState={{disabled: sending, busy: view.phase === 'declining'}} disabled={sending} onPress={() => { void onDismiss(); }}
          style={({pressed}) => [styles.pill, view.phase === 'declining' && styles.chosen, view.phase === 'confirming' && styles.idle, pressed && styles.pressed]}>
          <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), styles.pillText, view.phase === 'declining' && styles.chosenText]}>{t('dismiss')}</Text>
        </Pressable>
        <Pressable testID={`proposal-later-${view.taskId}`} accessibilityRole="button" accessibilityLabel={`${t('later')}: ${content.title}`}
          accessibilityState={{disabled: sending || tooLate}} disabled={sending || tooLate} onPress={later}
          style={({pressed}) => [styles.pill, (sending || tooLate) && styles.idle, pressed && styles.pressed]}>
          <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), styles.pillText]}>{t('later')}</Text>
        </Pressable>
      </>}
      {view.phase === 'failed' && <Pressable testID={`proposal-clear-${view.taskId}`} accessibilityRole="button" accessibilityLabel={t('dismiss')} onPress={onClear}
        style={({pressed}) => [styles.pill, pressed && styles.pressed]}>
        <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), styles.pillText]}>{t('dismiss')}</Text>
      </Pressable>}
      {onView && (working || view.phase === 'failed') && <Pressable testID={`proposal-view-${view.taskId}`} accessibilityRole="button"
        accessibilityLabel={`${ct('viewTask')}: ${conversation}`} onPress={onView} style={({pressed}) => [styles.pill, pressed && styles.pressed]}>
        <Text numberOfLines={1} style={[chatType.bodyMdMedium(zh), styles.pillText]}>{ct('viewTask')}</Text>
      </Pressable>}
    </View>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  // The Task card's shell: 24 dp corners, one hairline outline, 20 dp padding.
  card: {borderRadius: 24, borderWidth: StyleSheet.hairlineWidth * 2, borderColor: chatColors.cardOutline,
    backgroundColor: chatColors.assistantBubble, paddingHorizontal: 20, paddingTop: 16, paddingBottom: 22, gap: 14},
  head: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 12},
  // The source badge: its glyph on a 28 dp disc, then its name. It is what tells this card from a Task's.
  badge: {flexDirection: 'row', alignItems: 'center', gap: 8, flexShrink: 1, minHeight: 28},
  disc: {width: 28, height: 28, borderRadius: 14, alignItems: 'center', justifyContent: 'center', backgroundColor: chatColors.fillControl},
  source: {color: chatColors.textPrimary, fontSize: 13, lineHeight: 18, flexShrink: 1},
  status: {fontSize: 13, lineHeight: 18},
  text: {gap: 6},
  title: {color: chatColors.textPrimary, lineHeight: 24},
  body: {color: chatColors.textSecondary},
  facts: {color: chatColors.textTertiary, fontSize: 13, lineHeight: 18},
  note: {color: chatColors.textTertiary, fontSize: 13, lineHeight: 18},
  refused: {color: chatColors.textError},
  actions: {flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 4},
  pill: {height: 38, borderRadius: 19, paddingHorizontal: 16, alignItems: 'center', justifyContent: 'center', maxWidth: '100%',
    backgroundColor: chatColors.fillControl},
  // The one filled action of the card.
  primary: {backgroundColor: chatColors.pill},
  primaryText: {color: chatColors.pillText},
  pillText: {color: chatColors.textPrimary},
  chosen: {backgroundColor: chatColors.chosen},
  chosenText: {color: chatColors.onChosen},
  idle: {opacity: 0.4},
  pressed: {opacity: 0.7},
  fold: {height: 38, borderRadius: 19, paddingHorizontal: 14, flexDirection: 'row', alignItems: 'center', gap: 8, alignSelf: 'flex-start', maxWidth: '100%',
    backgroundColor: chatColors.assistantBubble},
  foldTitle: {color: chatColors.textPrimary, fontSize: 13, lineHeight: 18, flexShrink: 1},
  foldTime: {color: chatColors.textTertiary, fontSize: 13, lineHeight: 18},
}));

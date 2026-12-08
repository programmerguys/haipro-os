/**
 * Where an event woke the conversation. The turn the event bus starts opens with the task
 * service's fixed text, which names the binding and its event IDs; nobody typed it, so the stream
 * shows what woke TAKU here as a quiet marker instead of a bubble on the user's side. The events
 * themselves stay with the model and with the reply that follows.
 */
import React from 'react';
import {StyleSheet, Text, View} from 'react-native';
import {EventSourceIcon} from './EventSourceIcon';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {eventSourceName, resolveEventSource, wakeSourceHint} from './eventSource';
import {proactiveTextFor} from '../i18n/proactive';
import {clip, type WakeFrame} from '../model/proactiveEvents';
import {containsChinese} from '../theme';

export function EventWakeMarker({frame, language}: {frame: WakeFrame; language: 'en' | 'zh'}) {
  const t = proactiveTextFor(language);
  // The app or event behind the wake: a Bot trigger's first event (WeChat behind a notification rule), a perception
  // tag in the label, or the binding's source. Sources the Proactivity copy does not name take this table's name.
  const kind = resolveEventSource(wakeSourceHint(frame));
  const named = t.source(frame.source) !== frame.source;
  const lead = frame.wait !== 'none' || (named && frame.origin !== 'bot') ? t.wake(frame) : t('wokenBy', {source: eventSourceName(kind, language)});
  const detail = clip(frame.label, 48) || (frame.events > 1 ? t.plural('eventsOne', 'events', frame.events) : '');
  const text = [lead, detail].filter(Boolean).join(' · ');
  return <View testID={`event-wake-${frame.bindingId}`} accessible accessibilityRole="text" accessibilityLabel={text} style={styles.row}>
    <View style={styles.marker}>
      <EventSourceIcon kind={kind} size={14}/>
      <Text numberOfLines={1} style={[chatType.bodySm(containsChinese(text)), styles.text]}>{text}</Text>
    </View>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  // Centred: it is neither side's message.
  row: {alignItems: 'center'},
  marker: {flexDirection: 'row', alignItems: 'center', gap: 6, height: 28, borderRadius: 14, paddingHorizontal: 12, maxWidth: '100%',
    backgroundColor: chatColors.assistantBubble},
  text: {color: chatColors.textTertiary, flexShrink: 1},
}));

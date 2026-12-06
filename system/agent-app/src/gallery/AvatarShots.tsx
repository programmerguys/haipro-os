/**
 * `?avatar=all` (`&lang=zh` for Chinese lines): Taku Bot's twelve expressions side by side, each at
 * the sidebar's 80 dp and the title row's 40 dp, with the first-person line its bubble would show.
 * `?avatar=<expression>` shows one, as the chat's title row draws it. Sample moods only.
 */
import React from 'react';
import {ScrollView, StyleSheet, Text, View} from 'react-native';
import {AvatarBubble} from '../chat/AvatarBubble';
import {AVATAR_EXPRESSIONS, type AvatarExpression, type AvatarMood} from '../chat/avatarExpression';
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

export function AvatarShot({expression, language}: {expression: string; language: Language}) {
  const one = (AVATAR_EXPRESSIONS as readonly string[]).includes(expression) ? expression as AvatarExpression : null;
  if (one) return <View style={styles.titleRow}>
    <TakuBotAvatar state="working" expression={one} size={40} badge={false}/>
    <AvatarBubble mood={SAMPLE[one]} language={language} top={56}/>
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
  bubbleSlot: {height: 30, alignSelf: 'stretch'},
  titleRow: {flex: 1, alignItems: 'center', paddingTop: 8, backgroundColor: chatColors.backdropFallback},
}));

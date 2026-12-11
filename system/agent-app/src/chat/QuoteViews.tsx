/**
 * Quoting an earlier item (long press → Quote), as WeChat and iMessage show it: the composer holds a
 * one-line preview of what the next message replies to, removable with ×; once sent, the message
 * carries the same line under its bubble so the reply's subject stays visible. Both read the quote
 * the native draft (and then the message's runtime note) holds.
 */
import React from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import {ChromeIcon} from './ChromeIcon';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {chatText} from './chatText';
import {containsChinese} from '../theme';
import type {ComposerQuote} from '../hooks/composerDraft';

type Language = 'en' | 'zh';
type Quoted = Pick<ComposerQuote, 'kind' | 'text' | 'title'>;

/** Who or what is quoted: "You", "Taku", or the task's or card's title. */
export function quoteSource(quote: Quoted, language: Language): string {
  const t = chatText(language);
  if (quote.kind === 'message') return t('quoteYou');
  if (quote.kind === 'reply') return t('quoteTaku');
  return quote.title || (quote.kind === 'task' ? t('task') : t('quoteCard'));
}

/** "Source: text" on one line, whitespace folded, as both previews show it. */
export function quoteLine(quote: Quoted, language: Language): string {
  const separator = language === 'zh' ? '：' : ': ';
  return `${quoteSource(quote, language)}${separator}${quote.text.replace(/\s+/g, ' ').trim()}`;
}

/** The composer's preview of what the next message replies to; × removes the quote. */
export function QuoteChip({quote, language, disabled, onRemove}: {quote: ComposerQuote; language: Language; disabled?: boolean; onRemove: () => void}) {
  const t = chatText(language);
  const line = quoteLine(quote, language);
  return <View testID="composer-quote" accessible accessibilityLabel={`${t('quotedLabel')} ${line}`} style={styles.chip}>
    <View style={styles.bar}/>
    <Text numberOfLines={2} style={[chatType.bodyMd(language === 'zh' || containsChinese(line)), styles.chipText]}>{line}</Text>
    <Pressable testID="composer-quote-remove" accessibilityRole="button" accessibilityLabel={t('removeQuote')} disabled={disabled} hitSlop={8}
      onPress={onRemove} style={({pressed}) => [styles.remove, pressed && styles.pressed]}>
      <ChromeIcon name="closeSmall" size={8} color="#FFFFFF"/>
    </Pressable>
  </View>;
}

/** Under a sent message: the item it replied to, as a muted line in its own rounded box. */
export function SentQuote({quote, language}: {quote: Quoted; language: Language}) {
  const t = chatText(language);
  const line = quoteLine(quote, language);
  return <View accessible accessibilityLabel={`${t('quotedLabel')} ${line}`} style={styles.sent}>
    <Text numberOfLines={2} style={[chatType.bodySm(language === 'zh' || containsChinese(line)), styles.sentText]}>{line}</Text>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  chip: {flexDirection: 'row', alignItems: 'center', gap: 8, borderRadius: 16, backgroundColor: chatColors.fillControl, paddingLeft: 10, paddingRight: 8, paddingVertical: 8},
  bar: {alignSelf: 'stretch', width: 2, borderRadius: 1, backgroundColor: chatColors.textTertiary},
  chipText: {flex: 1, color: chatColors.textTertiary},
  // The chip's close disc.
  remove: {width: 18, height: 18, borderRadius: 9, alignItems: 'center', justifyContent: 'center', backgroundColor: 'rgba(0,0,0,0.48)'},
  sent: {alignSelf: 'flex-end', maxWidth: '85%', marginTop: 6, borderRadius: 12, backgroundColor: chatColors.fillControl, paddingHorizontal: 12, paddingVertical: 8},
  sentText: {color: chatColors.textTertiary},
  pressed: {opacity: 0.6},
}));

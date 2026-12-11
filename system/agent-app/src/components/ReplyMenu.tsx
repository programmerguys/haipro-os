/**
 * Long press on a chat item, as iMessage's context menu: the screen dims under a 24 % black overlay
 * while the list behind blurs (by the host's EdgeBlur), the item lifts in place, and a glass menu
 * opens 8 dp below it (above when it would not fit), on the item's side — right for the user's own
 * messages. Quote puts the item in the composer as what the next message replies to; Copy puts its
 * text on the clipboard; Select shows the same text selectable, all selected, with the system
 * handles and toolbar. The item can be a message, a Taku reply, a task card or a generated card.
 */
import React, {useEffect, useState, type ReactNode} from 'react';
import {Animated, BackHandler, Platform, Pressable, ScrollView, StyleSheet, Text, TextInput, ToastAndroid} from 'react-native';
import * as Clipboard from 'expo-clipboard';
import {GlassMenu, type MenuItem} from '../chat/ChatOverlays';
import {chatColors, chatType, themedStyles} from '../chat/chatTheme';
import {chatText} from '../chat/chatText';
import {containsChinese} from '../theme';
import type {ComposerQuote} from '../hooks/composerDraft';

/** A long-pressed item, its text and where it sits in the window (dp). */
export type ReplyMenuTarget = {
  id: string; threadId: string; text: string; x: number; y: number; width: number; height: number;
  kind: ComposerQuote['kind'];
  /** A task's or card's name, shown over its text and kept with the quote. */
  title?: string;
};

type Props = {
  target: ReplyMenuTarget;
  language: 'en' | 'zh';
  /** The free band between the title row and the composer (window dp). */
  top: number;
  bottom: number;
  screenWidth: number;
  renderMarkdown?: (text: string, active: boolean, itemId: string) => ReactNode;
  onQuote: (target: ReplyMenuTarget) => void;
  onClose: () => void;
};

const PAD = 12, GAP = 8, MENU_WIDTH = 182;
/** GlassMenu: 8 dp padding, 40 dp rows, 4 dp apart. */
const menuHeight = (rows: number) => 16 + rows * 40 + (rows - 1) * 4;

export function ReplyMenu({target, language, top, bottom, screenWidth, renderMarkdown, onQuote, onClose}: Props) {
  const t = chatText(language);
  const [selecting, setSelecting] = useState(false);
  const [selection, setSelection] = useState({start: 0, end: target.text.length});
  const [shown] = useState(() => new Animated.Value(0));
  useEffect(() => { Animated.timing(shown, {toValue: 1, duration: 220, useNativeDriver: true}).start(); }, [shown]);
  useEffect(() => {
    const back = BackHandler.addEventListener('hardwareBackPress', () => { onClose(); return true; });
    return () => back.remove();
  }, [onClose]);

  const copy = (text: string) => {
    void Clipboard.setStringAsync(text).then(() => {
      if (Platform.OS === 'android') ToastAndroid.show(t('copied'), ToastAndroid.SHORT);
    });
    onClose();
  };
  const items: MenuItem[] = selecting
    ? [{key: 'copy', label: t('copy'), icon: 'copy', onPress: () => copy(target.text.slice(selection.start, selection.end) || target.text)},
      {key: 'done', label: t('done'), icon: 'close', onPress: onClose}]
    : [{key: 'quote', label: t('quote'), icon: 'quote', onPress: () => { onClose(); onQuote(target); }},
      {key: 'copy', label: t('copy'), icon: 'copy', onPress: () => copy(target.text)},
      {key: 'select', label: t('select'), icon: 'selectText', onPress: () => setSelecting(true)}];
  const menu = menuHeight(items.length);

  // The item keeps its place inside the free band, with room for the menu; a long one scrolls inside.
  const mine = target.kind === 'message';
  const height = Math.min(target.height + PAD * 2, Math.max(120, bottom - top - menu - GAP * 3));
  const minTop = top + GAP;
  const preferred = Math.min(Math.max(target.y - PAD, minTop), Math.max(minTop, bottom - GAP - height));
  const below = preferred + height + GAP + menu <= bottom - GAP;
  const above = preferred - GAP - menu >= minTop;
  // Neither side fits: the item moves up until the menu fits below it.
  const cardTop = below || above ? preferred : Math.max(minTop, bottom - GAP - menu - GAP - height);
  const menuTop = below || !above ? cardTop + height + GAP : cardTop - GAP - menu;
  const width = Math.min(screenWidth - 32, target.width + PAD * 2);
  const left = Math.min(Math.max(16, target.x - PAD), screenWidth - 16 - width);
  const menuLeft = mine ? Math.max(16, left + width - MENU_WIDTH) : Math.min(left, screenWidth - 16 - MENU_WIDTH);

  const chinese = containsChinese(target.text);
  const body = selecting
    ? <TextInput testID="reply-select-text" value={target.text} onChangeText={() => {}} multiline autoFocus showSoftInputOnFocus={false} caretHidden
        selection={selection} onSelectionChange={event => setSelection(event.nativeEvent.selection)} scrollEnabled
        style={[chatType.bodyLg(chinese), mine ? styles.mineText : styles.replyText, styles.select, {maxHeight: height - PAD * 2}]}/>
    : <ScrollView style={{maxHeight: height - PAD * 2}} showsVerticalScrollIndicator={false}>
        {!!target.title && <Text style={[chatType.bodyLgMedium(containsChinese(target.title)), styles.title]}>{target.title}</Text>}
        {target.kind === 'reply' && renderMarkdown ? renderMarkdown(target.text, false, `${target.id}/menu`)
          : <Text style={[chatType.bodyLg(chinese), mine ? styles.mineText : styles.replyText]}>{target.text}</Text>}
      </ScrollView>;

  return <Animated.View style={[StyleSheet.absoluteFill, {opacity: shown}]}>
    <Pressable testID="reply-menu-overlay" accessibilityRole="button" accessibilityLabel={t('done')} onPress={onClose} style={styles.overlay}/>
    <Animated.View style={[styles.card, mine && styles.mine, {top: cardTop, left, width, maxHeight: height},
      {transform: [{scale: shown.interpolate({inputRange: [0, 1], outputRange: [0.98, 1]})}]}]}>
      {body}
    </Animated.View>
    <Animated.View style={[styles.menu, {top: menuTop, left: menuLeft},
      {transform: [{scale: shown.interpolate({inputRange: [0, 1], outputRange: [0.92, 1]})}]}]}>
      <GlassMenu testID="reply-menu" items={items}/>
    </Animated.View>
  </Animated.View>;
}

const styles = themedStyles(() => StyleSheet.create({
  // Figma 0-3 "Overlay": Content/400 (24 % black); the blur behind is the host's EdgeBlur.
  overlay: {...StyleSheet.absoluteFill, backgroundColor: 'rgba(0,0,0,0.24)'},
  card: {position: 'absolute', backgroundColor: chatColors.surfaceRaised, borderRadius: 24, padding: PAD, overflow: 'hidden'},
  mine: {backgroundColor: chatColors.bubble},
  title: {color: chatColors.textPrimary, marginBottom: 4},
  replyText: {color: chatColors.textSecondary},
  mineText: {color: chatColors.userText},
  select: {padding: 0, margin: 0, textAlignVertical: 'top'},
  menu: {position: 'absolute', width: MENU_WIDTH},
}));

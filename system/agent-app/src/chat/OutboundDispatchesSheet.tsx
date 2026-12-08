/**
 * Outbound cross-session message UI:
 * - OutboundPaperplaneButton: restrained Apple-style paperplane micro-button anchored outside the
 *   bottom-right corner of an assistant reply bubble when that turn sent >= 1 messages to other
 *   Bots/conversations.
 * - OutboundDispatchesSheet: clean bottom sheet listing every cross-session message sent in that
 *   turn, tapping any row jumps to the target Bot conversation and scrolls to the sent message.
 * - JumpHighlightRow: gentle, zero-layout-shift pulse highlight on the landed message row.
 */
import React, {useEffect, useState, type ReactNode} from 'react';
import {Animated, Easing, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import Svg, {Path} from 'react-native-svg';
import {RoundButton} from './ChatOverlays';
import {chatColors, chatMetrics, chatType, getChatAppearance, themedStyles} from './chatTheme';
import {useMotionAllowed} from './useMotionAllowed';
import {containsChinese} from '../theme';
import type {OutboundDispatch} from '../model/outboundDispatches';
import type {ProjectIcon} from '../model/projects';

type Language = 'en' | 'zh';

/** Maximum share of host height for the outbound dispatches sheet. */
export const OUTBOUND_SHEET_MAX_SHARE = 0.62;

/** Soft accent palette for target Bot badges (dark and light variants). */
const BADGE_TONES_DARK: readonly {bg: string; fg: string}[] = [
  {bg: 'rgba(181,208,238,0.18)', fg: '#B5D0EE'},
  {bg: 'rgba(143,209,158,0.18)', fg: '#8FD19E'},
  {bg: 'rgba(224,138,104,0.18)', fg: '#E08A68'},
  {bg: 'rgba(142,155,255,0.18)', fg: '#A7B1FF'},
  {bg: 'rgba(244,194,117,0.18)', fg: '#F4C275'},
  {bg: 'rgba(76,195,176,0.18)', fg: '#4CC3B0'},
];

const BADGE_TONES_LIGHT: readonly {bg: string; fg: string}[] = [
  {bg: 'rgba(63,97,137,0.12)', fg: '#3F6189'},
  {bg: 'rgba(46,125,70,0.12)', fg: '#2E7D46'},
  {bg: 'rgba(180,83,47,0.12)', fg: '#B4532F'},
  {bg: 'rgba(68,82,201,0.12)', fg: '#4452C9'},
  {bg: 'rgba(138,80,8,0.12)', fg: '#8A5008'},
  {bg: 'rgba(14,122,106,0.12)', fg: '#0E7A6A'},
];

const ICON_TONE_INDEX: Partial<Record<ProjectIcon, number>> = {
  folder: 0,
  code: 5,
  rocket: 2,
  book: 3,
  chart: 1,
  bolt: 4,
  flask: 3,
  globe: 0,
};

function badgeToneFor(name: string, icon?: ProjectIcon): {bg: string; fg: string} {
  const palette = getChatAppearance() === 'light' ? BADGE_TONES_LIGHT : BADGE_TONES_DARK;
  if (icon && ICON_TONE_INDEX[icon] !== undefined) return palette[ICON_TONE_INDEX[icon]! % palette.length];
  let hash = 0;
  for (let i = 0; i < name.length; i++) hash = (hash * 31 + name.charCodeAt(i)) >>> 0;
  return palette[hash % palette.length];
}

function initialFor(name: string): string {
  const trimmed = name.trim();
  if (!trimmed) return 'B';
  return Array.from(trimmed)[0]?.toUpperCase() || 'B';
}

export function PaperplaneGlyph({size = 13, color = chatColors.textSecondary}: {size?: number; color?: string}) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <Path d="M21 3L10 14M21 3L14.5 21L10 14M21 3L3 9.5L10 14"
      fill="none" stroke={color} strokeWidth={1.85} strokeLinecap="round" strokeLinejoin="round"/>
  </Svg>;
}

function ChevronRightGlyph({size = 14, color = chatColors.textTertiary}: {size?: number; color?: string}) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    <Path d="M9.5 6.5L15 12L9.5 17.5" fill="none" stroke={color} strokeWidth={1.9} strokeLinecap="round" strokeLinejoin="round"/>
  </Svg>;
}

/**
 * Restrained paperplane button mounted outside the bottom-right corner of an assistant reply bubble.
 * Shows only the icon for 1 dispatch, or a compact pill with the count for multiple dispatches.
 */
export function OutboundPaperplaneButton({count, language, testID, onPress}: {
  count: number;
  language: Language;
  testID?: string;
  onPress: () => void;
}) {
  if (count <= 0) return null;
  const label = language === 'zh'
    ? `本轮发出 ${count} 条跨会话消息，点击查看`
    : `${count} outbound ${count === 1 ? 'message' : 'messages'} sent, tap to view`;
  return <Pressable testID={testID} accessibilityRole="button" accessibilityLabel={label}
    hitSlop={8} onPress={onPress}
    style={({pressed}) => [styles.paperplaneBtn, count > 1 && styles.paperplanePill, pressed && styles.pressed]}>
    <PaperplaneGlyph size={13} color={chatColors.textSecondary}/>
    {count > 1 && <Text allowFontScaling={false} style={styles.paperplaneCount}>{count > 99 ? '99+' : String(count)}</Text>}
  </Pressable>;
}

/**
 * Bottom sheet listing all cross-session messages dispatched during an assistant turn.
 */
export function OutboundDispatchesSheet({dispatches, language, hostHeight, bottomInset, onSelect, onClose}: {
  dispatches: readonly OutboundDispatch[];
  language: Language;
  hostHeight: number;
  bottomInset: number;
  onSelect: (dispatch: OutboundDispatch) => void;
  onClose: () => void;
}) {
  const zh = language === 'zh';
  const motion = useMotionAllowed();
  const maxHeight = Math.max(240, Math.round(hostHeight * OUTBOUND_SHEET_MAX_SHARE));
  const [rise] = useState(() => new Animated.Value(motion ? 1 : 0));

  useEffect(() => {
    Animated.timing(rise, {
      toValue: 0,
      duration: motion ? 240 : 0,
      easing: Easing.bezier(0.22, 1, 0.36, 1),
      useNativeDriver: true,
    }).start();
  }, [rise, motion]);

  const title = zh ? '本轮外发消息' : 'Outbound Messages';
  const subtitle = zh
    ? `已发往其他会话 · 共 ${dispatches.length} 条`
    : dispatches.length === 1
      ? 'Sent to another conversation · 1 message'
      : `Sent to other conversations · ${dispatches.length} messages`;
  const closeLabel = zh ? '关闭' : 'Close';

  return <View style={StyleSheet.absoluteFill} pointerEvents="box-none">
    <Pressable testID="outbound-dispatches-scrim" accessibilityLabel={closeLabel} onPress={onClose}
      style={[StyleSheet.absoluteFill, styles.scrim]}/>
    <Animated.View testID="outbound-dispatches-sheet" accessibilityViewIsModal
      style={[styles.sheet, {maxHeight, transform: [{translateY: rise.interpolate({inputRange: [0, 1], outputRange: [0, maxHeight]})}]}]}>
      <View style={styles.grabberRow}><View style={styles.grabber}/></View>
      <View style={styles.head}>
        <View style={styles.headTitleRow}>
          <View style={styles.headIconWrap}><PaperplaneGlyph size={15} color={chatColors.textPrimary}/></View>
          <View style={styles.grow}>
            <Text accessibilityRole="header" style={[chatType.bodyLgMedium(zh), styles.primary]}>{title}</Text>
            <Text testID="outbound-dispatches-subtitle" style={[chatType.bodySm(zh), styles.tertiary]}>{subtitle}</Text>
          </View>
        </View>
        <RoundButton icon="close" iconSize={16} size={36} label={closeLabel} testID="outbound-dispatches-close" onPress={onClose}/>
      </View>
      <ScrollView testID="outbound-dispatches-list" style={styles.list}
        contentContainerStyle={[styles.rows, {paddingBottom: bottomInset + 16}]}>
        {dispatches.map(item => {
          const tone = badgeToneFor(item.targetName, item.targetIcon);
          const a11y = zh
            ? `跳转到 ${item.targetName}：${item.previewText}`
            : `Jump to ${item.targetName}: ${item.previewText}`;
          return <Pressable key={item.id} testID={`outbound-dispatch-row-${item.id}`}
            accessibilityRole="button" accessibilityLabel={a11y}
            onPress={() => onSelect(item)}
            style={({pressed}) => [styles.row, pressed && styles.rowPressed]}>
            <View style={[styles.badge, {backgroundColor: tone.bg}]}>
              <Text allowFontScaling={false} style={[styles.badgeText, {color: tone.fg}]}>{initialFor(item.targetName)}</Text>
            </View>
            <View style={styles.grow}>
              <Text numberOfLines={1} style={[chatType.bodyMdMedium(containsChinese(item.targetName)), styles.primary]}>
                {item.targetName}
              </Text>
              <Text numberOfLines={2} ellipsizeMode="tail"
                style={[chatType.bodySm(containsChinese(item.previewText)), styles.secondary, styles.preview]}>
                {item.previewText}
              </Text>
            </View>
            <View style={styles.chevron}><ChevronRightGlyph size={15} color={chatColors.textTertiary}/></View>
          </Pressable>;
        })}
      </ScrollView>
    </Animated.View>
  </View>;
}

/**
 * Gentle, brief highlight overlay around a message row after jumping to it from an outbound dispatch.
 * Uses an absolute-positioned overlay so there is zero layout shift.
 */
export function JumpHighlightRow({highlighted, testID, children}: {
  highlighted: boolean;
  testID?: string;
  children: ReactNode;
}) {
  const motion = useMotionAllowed();
  const [opacity] = useState(() => new Animated.Value(0));

  useEffect(() => {
    if (!highlighted) {
      opacity.setValue(0);
      return;
    }
    if (!motion) {
      opacity.setValue(0.22);
      return;
    }
    opacity.setValue(0);
    const anim = Animated.sequence([
      Animated.timing(opacity, {toValue: 0.24, duration: 220, easing: Easing.out(Easing.quad), useNativeDriver: true}),
      Animated.delay(900),
      Animated.timing(opacity, {toValue: 0, duration: 650, easing: Easing.inOut(Easing.quad), useNativeDriver: true}),
    ]);
    anim.start();
    return () => anim.stop();
  }, [highlighted, motion, opacity]);

  return <View style={styles.highlightWrap}>
    {highlighted && <Animated.View pointerEvents="none" testID={testID} style={[styles.highlightOverlay, {opacity}]}/>}
    {children}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  paperplaneBtn: {
    width: 26,
    height: 26,
    borderRadius: 13,
    flexShrink: 0,
    backgroundColor: chatColors.fillControl,
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: chatColors.cardOutline,
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    marginBottom: 2,
  },
  paperplanePill: {
    width: undefined,
    minWidth: 38,
    paddingHorizontal: 7,
    gap: 3,
  },
  paperplaneCount: {
    fontSize: 11,
    lineHeight: 13,
    fontWeight: '600',
    color: chatColors.textSecondary,
  },
  scrim: {backgroundColor: chatColors.scrim},
  sheet: {
    position: 'absolute',
    left: 0,
    right: 0,
    bottom: 0,
    borderTopLeftRadius: 24,
    borderTopRightRadius: 24,
    overflow: 'hidden',
    backgroundColor: chatColors.popover,
    borderWidth: StyleSheet.hairlineWidth,
    borderBottomWidth: 0,
    borderColor: chatColors.hairline,
  },
  grabberRow: {alignItems: 'center', paddingTop: 8, paddingBottom: 4},
  grabber: {width: 36, height: 4, borderRadius: 2, backgroundColor: chatColors.hairline},
  head: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 12,
    paddingHorizontal: chatMetrics.side + 4,
    paddingTop: 4,
    paddingBottom: 12,
    borderBottomWidth: StyleSheet.hairlineWidth,
    borderBottomColor: chatColors.hairline,
  },
  headTitleRow: {flex: 1, minWidth: 0, flexDirection: 'row', alignItems: 'center', gap: 10},
  headIconWrap: {
    width: 32,
    height: 32,
    borderRadius: 16,
    backgroundColor: chatColors.fillControl,
    alignItems: 'center',
    justifyContent: 'center',
  },
  list: {flexGrow: 0},
  rows: {paddingHorizontal: chatMetrics.side, paddingTop: 10, gap: 6},
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    paddingVertical: 11,
    paddingHorizontal: 12,
    borderRadius: 14,
    backgroundColor: chatColors.fillControl,
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: chatColors.cardOutline,
  },
  rowPressed: {opacity: 0.72},
  badge: {
    width: 34,
    height: 34,
    borderRadius: 17,
    alignItems: 'center',
    justifyContent: 'center',
  },
  badgeText: {fontSize: 14, fontWeight: '600'},
  preview: {marginTop: 2},
  chevron: {paddingLeft: 2, alignItems: 'center', justifyContent: 'center'},
  pressed: {opacity: 0.65},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textSecondary},
  tertiary: {color: chatColors.textTertiary},
  grow: {flex: 1, minWidth: 0},
  highlightWrap: {position: 'relative'},
  highlightOverlay: {
    position: 'absolute',
    top: -4,
    bottom: -4,
    left: -6,
    right: -6,
    borderRadius: 16,
    backgroundColor: chatColors.statusProgress,
  },
}));

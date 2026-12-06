import React, {useEffect, useState} from 'react';
import {Animated, Easing, StyleSheet, Text, View} from 'react-native';
import type {Language} from '../i18n';
import type {MessageBlock} from '../model/session';
import {avatarLineText, createMoodDriver, IDLE, liveMood, type AvatarMood} from './avatarExpression';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {containsChinese} from '../theme';
import {useMotionAllowed} from './useMotionAllowed';

/**
 * TAKU's mood from its open conversation: the newest reply's live work while the turn runs, a short
 * smile (or a puzzled look) as it ends, then idle. Quick tools are held MIN_DWELL_MS each, so a
 * burst of reads doesn't flicker the face.
 */
export function useAvatarMood({running, blocks}: {running: boolean; blocks: readonly MessageBlock[]}): AvatarMood {
  let reply: MessageBlock | undefined, wokenByEvent = false;
  for (let i = blocks.length - 1; i >= 0; i--) {
    const block = blocks[i];
    if (!reply && block.role === 'assistant') reply = block;
    if (block.role === 'user') { wokenByEvent = !!block.eventWake; break; }
  }
  const live = liveMood({running, reply, wokenByEvent});
  const outcome = reply?.status;
  const [mood, setMood] = useState<AvatarMood>(() => live ?? IDLE);
  const [driver] = useState(() => createMoodDriver(live, setMood, {now: Date.now, setTimer: (run, ms) => setTimeout(run, ms),
    clearTimer: timer => clearTimeout(timer as ReturnType<typeof setTimeout>)}));
  const liveKey = live ? `${live.expression}/${live.line ?? ''}/${live.subject ?? ''}` : '';
  // `live` is keyed by liveKey: a new object with the same face and words is no change.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useEffect(() => driver.update(live, outcome), [driver, liveKey, outcome]);
  useEffect(() => () => driver.dispose(), [driver]);
  return mood;
}

/** The bubble's gap under [top], its own height, and the air under it before the conversation starts. */
export const AVATAR_BUBBLE_GAP = 6;
export const AVATAR_BUBBLE_HEIGHT = 28;
/** How far the conversation starts lower while the bubble shows, so the two never overlap. */
export const AVATAR_BUBBLE_ROOM = AVATAR_BUBBLE_GAP + AVATAR_BUBBLE_HEIGHT + 8;

/**
 * The first-person line under Taku Bot's face in the title row ("I'm reading app.ts"): one compact
 * line on a solid capsule (the chat's raised surface, hairline edge), fading and lifting in, folding
 * away when TAKU is idle. The capsule is opaque and drawn above the conversation, which starts
 * [AVATAR_BUBBLE_ROOM] lower while it shows, so a message never reads through or under it. It never
 * takes touches, so nothing under it is blocked. [top] is the edge it hangs from (the title row, or
 * the Task strip under it).
 */
export function AvatarBubble({mood, language, top, side = 72}: {mood: AvatarMood; language: Language; top: number; side?: number}) {
  const moving = useMotionAllowed();
  const text = avatarLineText(mood, language);
  // The last words stay on the bubble while it fades out.
  const [shown, setShown] = useState(text);
  if (text && text !== shown) setShown(text);
  const [fade] = useState(() => new Animated.Value(text ? 1 : 0));
  useEffect(() => {
    const to = text ? 1 : 0;
    if (!moving) { fade.setValue(to); return; }
    const run = Animated.timing(fade, {toValue: to, duration: text ? 220 : 320, easing: Easing.out(Easing.cubic), useNativeDriver: true});
    run.start();
    return () => run.stop();
  }, [fade, text, moving]);
  if (!shown) return null;
  return <Animated.View testID="avatar-bubble" pointerEvents="none" importantForAccessibility={text ? 'auto' : 'no-hide-descendants'}
    accessibilityElementsHidden={!text} style={[styles.wrap, {top: top + AVATAR_BUBBLE_GAP, paddingHorizontal: side, opacity: fade,
    transform: [{translateY: fade.interpolate({inputRange: [0, 1], outputRange: [-4, 0]})}, {scale: fade.interpolate({inputRange: [0, 1], outputRange: [0.96, 1]})}]}]}>
    <AvatarLineCapsule text={shown} testID="avatar-bubble-text"/>
  </Animated.View>;
}

/**
 * The capsule that carries Taku's first-person line: one compact line on the chat's raised surface
 * with a hairline edge. The title row's AvatarBubble animates it in and out; the sidebar's Taku Bot
 * row shows it in place under the face, so the line looks the same wherever Taku says it.
 */
export function AvatarLineCapsule({text, testID}: {text: string; testID?: string}) {
  return <View style={styles.bubble}>
    <Text testID={testID} numberOfLines={1} style={[chatType.bodySm(containsChinese(text)), styles.text]}>{text}</Text>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  // 72 dp clear of each edge: the title-row buttons (16 dp gutter + 40 dp) and a little air.
  wrap: {position: 'absolute', left: 0, right: 0, alignItems: 'center', zIndex: 2, elevation: 2},
  bubble: {flexDirection: 'row', alignItems: 'center', maxWidth: '100%', height: AVATAR_BUBBLE_HEIGHT, paddingHorizontal: 12,
    borderRadius: AVATAR_BUBBLE_HEIGHT / 2, backgroundColor: chatColors.avatarBubble,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.avatarBubbleEdge},
  text: {flexShrink: 1, color: chatColors.textSecondary},
}));

import React, {useEffect, useState} from 'react';
import {StyleSheet, Text, View} from 'react-native';
import type {MessageBlock} from '../model/session';
import {createMoodDriver, IDLE, liveMood, type AvatarMood} from './avatarExpression';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {containsChinese} from '../theme';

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

/** The capsule's height (the sidebar's Taku Bot row reserves it under the face). */
export const AVATAR_BUBBLE_HEIGHT = 28;

/**
 * The capsule that carries Taku's first-person line: one compact line on the chat's raised surface
 * with a hairline edge. The sidebar's Taku Bot row shows it in place under the face; the title row says a
 * shorter word or two beside its face instead (chat/TakuHeaderFace), on the same surface.
 */
export function AvatarLineCapsule({text, testID}: {text: string; testID?: string}) {
  return <View style={styles.bubble}>
    <Text testID={testID} numberOfLines={1} style={[chatType.bodySm(containsChinese(text)), styles.text]}>{text}</Text>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  bubble: {flexDirection: 'row', alignItems: 'center', maxWidth: '100%', height: AVATAR_BUBBLE_HEIGHT, paddingHorizontal: 12,
    borderRadius: AVATAR_BUBBLE_HEIGHT / 2, backgroundColor: chatColors.avatarBubble,
    borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.avatarBubbleEdge},
  text: {flexShrink: 1, color: chatColors.textSecondary},
}));

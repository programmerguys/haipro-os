/**
 * The conversation's sense of time, iMessage-style (rules and text in `chatTimestamp.ts`):
 *
 * - [MessageTimeSeparator]: a quiet centred line ("Yesterday 22:40") above the message that opens a new stretch of
 *   time. No box, no rule; 11 dp, tabular digits, the chat's placeholder tone in either appearance.
 * - [useTimeReveal] + [TimeRevealRow]: slide the list to the left and every message moves aside to show its own
 *   minute at the right edge; let go and it springs back. Nothing shows at rest. Only a clearly sideways, leftward
 *   move starts it, so vertical scrolling, taps and long presses keep working.
 *
 * They wrap the list's rows from outside: the rows' own components are not changed.
 */
import React, {createContext, useContext, useMemo, useState, type ReactNode} from 'react';
import {Animated, PanResponder, StyleSheet, Text, View, type GestureResponderHandlers} from 'react-native';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {formatClock, formatSeparator, isRevealGesture, revealOffset, TIME_REVEAL_MAX, TIME_REVEAL_WIDTH, type TimeLanguage} from './chatTimestamp';

export function MessageTimeSeparator({atMs, nowMs, language, withDay = false, testID}: {
  atMs: number; nowMs: number; language: TimeLanguage; withDay?: boolean; testID?: string;
}) {
  const text = formatSeparator(atMs, nowMs, language, withDay);
  return <View style={styles.separator} testID={testID} accessible accessibilityRole="text" accessibilityLabel={text}>
    <Text style={[chatType.bodySm(language === 'zh'), styles.separatorText]} numberOfLines={1}>{text}</Text>
  </View>;
}

const RevealContext = createContext<Animated.Value | null>(null);

/** The slide back to rest, on the JS driver (see [useTimeReveal]). */
export const TIME_REVEAL_SETTLE = {toValue: 0, useNativeDriver: false, speed: 18, bounciness: 4} as const;

/**
 * The slide's shared offset and the touch handlers that drive it; spread [panHandlers] on a view around the list.
 *
 * Rest is 0, and every path back to rest ends there exactly:
 * - The finger drives the offset with `setValue` on the JS thread, so the settle spring runs on the JS driver too.
 *   One driver keeps one truth: a native-driven spring leaves the JS value at the last finger position until its end
 *   event arrives, and any row that renders in that window (a streaming reply re-renders rows constantly) commits
 *   that stale offset to its view after the native animation has finished, stranding the conversation off-screen.
 * - When the spring completes, the value is set to 0 outright; [reset] snaps to rest from outside (the list calls it
 *   when a vertical drag starts, which a slide can never coexist with).
 */
export function useTimeReveal(): {offset: Animated.Value; panHandlers: GestureResponderHandlers; reset: () => void} {
  const [offset] = useState(() => new Animated.Value(0));
  const reveal = useMemo(() => {
    const settle = () => Animated.spring(offset, TIME_REVEAL_SETTLE).start(({finished}) => { if (finished) offset.setValue(0); });
    const reset = () => { offset.stopAnimation(); offset.setValue(0); };
    const panHandlers = PanResponder.create({
      onMoveShouldSetPanResponder: (_event, gesture) => isRevealGesture(gesture.dx, gesture.dy),
      onPanResponderGrant: () => offset.stopAnimation(),
      onPanResponderMove: (_event, gesture) => offset.setValue(revealOffset(gesture.dx)),
      // Once sideways, the slide finishes as one gesture (the list does not take it back mid-way).
      onPanResponderTerminationRequest: () => false,
      onPanResponderRelease: settle,
      onPanResponderTerminate: settle,
    }).panHandlers;
    return {panHandlers, reset};
  }, [offset]);
  return {offset, ...reveal};
}

export function TimeRevealProvider({offset, children}: {offset: Animated.Value; children: ReactNode}) {
  return <RevealContext.Provider value={offset}>{children}</RevealContext.Provider>;
}

/** One row that moves with the slide, its minute waiting just past the right edge. */
export function TimeRevealRow({atMs, testID, children}: {atMs: number | undefined; testID?: string; children: ReactNode}) {
  const offset = useContext(RevealContext);
  if (!offset) return <>{children}</>;
  const opacity = offset.interpolate({inputRange: [-TIME_REVEAL_WIDTH, -8, 0], outputRange: [1, 0, 0], extrapolate: 'clamp'});
  // The clamp repeats revealOffset's bound at the view, so no value — whatever drives it — slides a row further.
  const translateX = offset.interpolate({inputRange: [-TIME_REVEAL_MAX, 0], outputRange: [-TIME_REVEAL_MAX, 0], extrapolate: 'clamp'});
  return <Animated.View style={{transform: [{translateX}]}}>
    {children}
    {atMs !== undefined && <Animated.Text testID={testID} pointerEvents="none" importantForAccessibility="no"
      style={[styles.clock, {opacity}]} numberOfLines={1}>{formatClock(atMs)}</Animated.Text>}
  </Animated.View>;
}

const styles = themedStyles(() => StyleSheet.create({
  separator: {alignItems: 'center', paddingTop: 4, paddingBottom: 10},
  separatorText: {fontSize: 11, lineHeight: 14, letterSpacing: 0, color: chatColors.textPlaceholder, fontVariant: ['tabular-nums']},
  clock: {position: 'absolute', top: 10, right: -TIME_REVEAL_WIDTH, width: TIME_REVEAL_WIDTH, textAlign: 'center',
    fontSize: 11, lineHeight: 14, color: chatColors.textPlaceholder, fontVariant: ['tabular-nums'], fontFamily: 'TakuBody'},
}));

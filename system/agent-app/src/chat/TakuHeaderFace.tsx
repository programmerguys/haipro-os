/**
 * Taku Bot in the chat's title row on TAKU: the 40 dp face, the prop it holds while it works (a book, a pen, a `>_`…,
 * chat/TakuProp) tucked into one lower corner, and its short line (「想一下…」) floating beside the face on the other
 * side, with a small tail pointing at it. The line takes no row of its own: it lives in the gap between the face and
 * the title row's buttons, alternating sides as new lines come (headerFace `bubbleSide`), always on a side where it
 * fits, one line, shortened with an ellipsis rather than ever touching a button. Nothing here takes touches.
 */
import React, {useEffect, useState} from 'react';
import {Animated, Easing, StyleSheet, Text, View} from 'react-native';
import type {Language} from '../i18n';
import type {AvatarMood} from './avatarExpression';
import {chatColors, chatType, themedStyles} from './chatTheme';
import {
  BUBBLE_FACE_GAP, BUBBLE_PADDING, bubbleRoom, bubbleSide, HEADER_BUBBLE_HEIGHT, HEADER_FACE, headerLineText, PROP_OVERHANG,
  propGaze, propLean, takuPropFor, type FaceSide,
} from './headerFace';
import {TakuBotAvatar, type TakuBotState} from './TakuBotAvatar';
import {PROP_DISC, TakuPropView} from './TakuProp';
import {containsChinese} from '../theme';
import {useMotionAllowed} from './useMotionAllowed';

const TAIL = 7;

export function TakuHeaderFace({state, mood, language, screenWidth, side, rightButtons, fontScale = 1}: {
  state: TakuBotState;
  mood: AvatarMood;
  language: Language;
  /** The window's width and the title row's side padding (dp), for the room on each side of the face. */
  screenWidth: number;
  side: number;
  /** How many 40 dp buttons the title row has on its right (the All Tasks button and Collapse: 2). */
  rightButtons: number;
  fontScale?: number;
}) {
  const moving = useMotionAllowed();
  const text = headerLineText(mood, language);
  // Each new line is counted, so the side changes with it; the last words stay while the line fades out.
  const [line, setLine] = useState({text, seq: text ? 1 : 0});
  if (text && text !== line.text) setLine({text, seq: line.seq + 1});
  const shown = line.text;
  const room = bubbleRoom(screenWidth, side, rightButtons);
  const bubbleOn: FaceSide = shown ? bubbleSide(line.seq, shown, room, fontScale) : 'left';
  const propOn: FaceSide = bubbleOn === 'left' ? 'right' : 'left';
  const prop = takuPropFor(mood);
  const [fade] = useState(() => new Animated.Value(text ? 1 : 0));
  useEffect(() => {
    const target = text ? 1 : 0;
    if (!moving) { fade.setValue(target); return; }
    const run = Animated.timing(fade, {toValue: target, duration: text ? 220 : 320, easing: Easing.out(Easing.cubic), useNativeDriver: true});
    run.start();
    return () => run.stop();
  }, [fade, text, moving]);
  const toward = bubbleOn === 'left' ? 1 : -1;
  const lean = propLean(prop, propOn);
  const sparkles = prop === 'sparkles';
  const corner = HEADER_FACE - PROP_DISC + PROP_OVERHANG;
  return <View testID="taku-header-face" style={styles.face}>
    <View style={lean ? {transform: [{rotate: `${lean}deg`}]} : undefined}>
      <TakuBotAvatar state={state} expression={mood.expression} size={HEADER_FACE} badge={false} gazeBias={propGaze(prop, propOn)}/>
    </View>
    {prop && <TakuPropView key={`${prop}/${propOn}`} prop={prop}
      style={{top: sparkles ? 2 - PROP_OVERHANG : corner - 2, [propOn]: -PROP_OVERHANG}}/>}
    {!!shown && <Animated.View testID={`taku-header-bubble-${bubbleOn}`} pointerEvents="none"
      style={[styles.bubbleWrap, bubbleOn === 'left' ? {right: HEADER_FACE + BUBBLE_FACE_GAP} : {left: HEADER_FACE + BUBBLE_FACE_GAP},
        {maxWidth: room[bubbleOn], opacity: fade, transform: [{translateX: fade.interpolate({inputRange: [0, 1], outputRange: [toward * 4, 0]})},
          {scale: fade.interpolate({inputRange: [0, 1], outputRange: [0.94, 1]})}]}]}>
      <View style={[styles.tail, bubbleOn === 'left' ? {right: -TAIL / 2 + 1} : {left: -TAIL / 2 + 1}]}/>
      <View style={styles.bubble}>
        <Text testID="taku-header-bubble-text" numberOfLines={1} ellipsizeMode="tail" style={[chatType.bodySm(containsChinese(shown)), styles.text]}>{shown}</Text>
      </View>
    </Animated.View>}
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  face: {width: HEADER_FACE, height: HEADER_FACE},
  bubbleWrap: {position: 'absolute', top: (HEADER_FACE - HEADER_BUBBLE_HEIGHT) / 2, height: HEADER_BUBBLE_HEIGHT, justifyContent: 'center', zIndex: 2, elevation: 2},
  bubble: {flexDirection: 'row', alignItems: 'center', height: HEADER_BUBBLE_HEIGHT, paddingHorizontal: BUBBLE_PADDING, borderRadius: HEADER_BUBBLE_HEIGHT / 2,
    backgroundColor: chatColors.avatarBubble, borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.avatarBubbleEdge},
  // A small diamond of the same surface under the capsule's face-side end: the tail pointing at Taku.
  tail: {position: 'absolute', top: (HEADER_BUBBLE_HEIGHT - TAIL) / 2, width: TAIL, height: TAIL, borderRadius: 1.5, transform: [{rotate: '45deg'}],
    backgroundColor: chatColors.avatarBubble, borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.avatarBubbleEdge},
  text: {flexShrink: 1, color: chatColors.textSecondary},
}));

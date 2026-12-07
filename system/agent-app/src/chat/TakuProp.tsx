/**
 * The small prop Taku Bot holds beside its face in the title row (headerFace `takuPropFor`): an open book whose page
 * turns, a pen scribbling, a `>_` with a blinking cursor, a lens sweeping, thought dots rising, a turning gear, a
 * pulsing bolt, two twinkling sparkles. One ink on a small solid disc (the line's own surface), so it reads over
 * the face and the glass alike in both appearances; every motion runs on the native driver and stops when motion
 * is reduced.
 */
import React, {useEffect, useState} from 'react';
import {Animated, Easing, StyleSheet, View} from 'react-native';
import Svg, {Circle, Path, Rect} from 'react-native-svg';
import {chatColors, themedStyles} from './chatTheme';
import {PROP_SIZE, type TakuProp} from './headerFace';
import {useMotionAllowed} from './useMotionAllowed';

const hidden = {accessibilityElementsHidden: true, importantForAccessibility: 'no-hide-descendants' as const};
/** The disc around the glyph. */
export const PROP_DISC = PROP_SIZE + 4;

const loopOf = (steps: Animated.CompositeAnimation[]) => Animated.loop(Animated.sequence(steps));
const to = (v: Animated.Value, toValue: number, duration: number, easing: (t: number) => number = Easing.inOut(Easing.sin)) =>
  Animated.timing(v, {toValue, duration, easing, useNativeDriver: true});

/** The motion of each prop, as one 0…1 (or 0…n) value driven in a loop. */
function motionFor(prop: TakuProp, v: Animated.Value): Animated.CompositeAnimation {
  switch (prop) {
    // A page turns every couple of seconds while the eyes read along.
    case 'book': return loopOf([Animated.delay(1400), to(v, 1, 420), Animated.delay(60), to(v, 0, 1)]);
    // Quick little strokes, a breath between words.
    case 'pen': return loopOf([to(v, 1, 180), to(v, -1, 220), to(v, 1, 200), to(v, 0, 160), Animated.delay(520)]);
    case 'terminal': return loopOf([to(v, 0, 1), Animated.delay(480), to(v, 1, 1), Animated.delay(480)]);
    case 'magnifier': return loopOf([to(v, 1, 700), to(v, -1, 900), to(v, 0, 500)]);
    case 'thought': return loopOf([to(v, 3, 1500, Easing.linear), Animated.delay(500), to(v, 0, 1)]);
    case 'gear': return Animated.loop(to(v, 1, 3200, Easing.linear));
    case 'bolt': return loopOf([to(v, 1, 260), to(v, 0, 520), Animated.delay(700)]);
    // Two twinkles, then the sparkles rest lit.
    case 'sparkles': return Animated.sequence([to(v, 1, 260), to(v, 0.3, 260), to(v, 1, 260), to(v, 0.3, 260), to(v, 1, 300)]);
  }
}

export function TakuPropView({prop, style}: {prop: TakuProp; style?: object}) {
  const moving = useMotionAllowed();
  const [v] = useState(() => new Animated.Value(0));
  useEffect(() => {
    // Without motion each prop rests in a readable pose: a lit cursor, every thought dot, the sparkles shown.
    const rest = prop === 'terminal' || prop === 'sparkles' ? 1 : prop === 'thought' ? 3 : 0;
    if (!moving) { v.setValue(rest); return; }
    v.setValue(0);
    const run = motionFor(prop, v);
    run.start();
    return () => run.stop();
  }, [prop, v, moving]);
  const ink = chatColors.textSecondary;
  return <View testID={`taku-prop-${prop}`} pointerEvents="none" {...hidden} style={[styles.disc, style]}>
    <PropGlyph prop={prop} v={v} ink={ink}/>
  </View>;
}

const line = (ink: string) => ({stroke: ink, strokeWidth: 1.9, strokeLinecap: 'round' as const, strokeLinejoin: 'round' as const, fill: 'none'});

function PropGlyph({prop, v, ink}: {prop: TakuProp; v: Animated.Value; ink: string}) {
  const s = PROP_SIZE;
  const svg = (children: React.ReactNode) => <Svg width={s} height={s} viewBox="0 0 24 24">{children}</Svg>;
  switch (prop) {
    case 'book': return <View style={styles.box}>
      {svg(<><Path d="M12 6.5C10 5 6.8 4.6 3.5 5.2v13c3.3-.6 6.5-.2 8.5 1.3 2-1.5 5.2-1.9 8.5-1.3v-13C17.2 4.6 14 5 12 6.5Zm0 0v13" {...line(ink)}/>
        <Path d="M6 9h3.5M6 12h3.5" {...line(ink)} strokeWidth={1.4}/></>)}
      {/* The page that turns: the right leaf folding over the spine. */}
      <Animated.View style={[styles.leaf, {transform: [{scaleX: v.interpolate({inputRange: [0, 0.5, 1], outputRange: [1, 0.08, -1]})}]}]}>
        <Svg width={s / 2} height={s} viewBox="12 0 12 24"><Path d="M14.5 9h3.5M14.5 12h3.5" {...line(ink)} strokeWidth={1.4}/></Svg>
      </Animated.View>
    </View>;
    case 'pen': return <View style={styles.box}>
      {svg(<Path d="M4 20.5c2-1.2 3.2-.2 4.6-1" {...line(ink)} strokeWidth={1.4}/>)}
      <Animated.View style={[StyleSheet.absoluteFill, {transform: [{translateX: v.interpolate({inputRange: [-1, 1], outputRange: [-1.6, 1.6]})},
        {rotate: v.interpolate({inputRange: [-1, 1], outputRange: ['-8deg', '8deg']})}]}]}>
        {svg(<Path d="M8 17l1-3.6L17.8 4.6a1.8 1.8 0 0 1 2.6 2.6L11.6 16 8 17ZM15.8 6.6l2.6 2.6" {...line(ink)}/>)}
      </Animated.View>
    </View>;
    case 'terminal': return <View style={styles.box}>
      {svg(<><Rect x={3} y={4.5} width={18} height={15} rx={3} {...line(ink)}/><Path d="M7 10l2.6 2.4L7 14.8" {...line(ink)}/></>)}
      <Animated.View testID="taku-prop-cursor" style={[styles.cursor, {backgroundColor: ink, opacity: v}]}/>
    </View>;
    case 'magnifier': return <Animated.View style={[styles.box, {transform: [{translateX: v.interpolate({inputRange: [-1, 1], outputRange: [-2.4, 2.4]})},
      {rotate: v.interpolate({inputRange: [-1, 1], outputRange: ['-10deg', '10deg']})}]}]}>
      {svg(<><Circle cx={10.5} cy={10.5} r={5.5} {...line(ink)}/><Path d="M19.5 19.5l-4.8-4.8" {...line(ink)}/></>)}
    </Animated.View>;
    case 'thought': return <View style={styles.box}>
      {[0, 1, 2].map(i => <Animated.View key={i} style={[styles.dot, {backgroundColor: ink, width: 3 + i * 1.5, height: 3 + i * 1.5, borderRadius: 3,
        left: 2 + i * 4, top: 11 - i * 4, opacity: v.interpolate({inputRange: [i, i + 0.6, 3], outputRange: [0.15, 1, 1], extrapolate: 'clamp'})}]}/>)}
    </View>;
    case 'gear': return <Animated.View style={[styles.box, {transform: [{rotate: v.interpolate({inputRange: [0, 1], outputRange: ['0deg', '360deg']})}]}]}>
      {svg(<><Circle cx={12} cy={12} r={3} {...line(ink)}/>
        <Path d="M12 3.5v2.6M12 17.9v2.6M3.5 12h2.6M17.9 12h2.6M6 6l1.8 1.8M16.2 16.2 18 18M6 18l1.8-1.8M16.2 7.8 18 6" {...line(ink)}/>
        <Circle cx={12} cy={12} r={6.2} {...line(ink)}/></>)}
    </Animated.View>;
    case 'bolt': return <Animated.View style={[styles.box, {opacity: v.interpolate({inputRange: [0, 1], outputRange: [0.55, 1]}),
      transform: [{scale: v.interpolate({inputRange: [0, 1], outputRange: [0.92, 1.08]})}]}]}>
      {svg(<Path d="M13.5 3 5.5 13.5H12L10.5 21l8-10.5H12L13.5 3Z" {...line(ink)}/>)}
    </Animated.View>;
    case 'sparkles': return <View style={styles.box}>
      <Animated.View style={[StyleSheet.absoluteFill, {opacity: v, transform: [{scale: v.interpolate({inputRange: [0, 1], outputRange: [0.5, 1]})}]}]}>
        {svg(<Path d="M9 3.5c.6 3.4 2 4.8 5.4 5.4-3.4.6-4.8 2-5.4 5.4-.6-3.4-2-4.8-5.4-5.4C7 8.3 8.4 6.9 9 3.5Z" fill={ink}/>)}
      </Animated.View>
      <Animated.View style={[StyleSheet.absoluteFill, {opacity: v.interpolate({inputRange: [0, 0.3, 1], outputRange: [0, 1, 0.7]}),
        transform: [{scale: v.interpolate({inputRange: [0, 1], outputRange: [1, 0.7]})}]}]}>
        {svg(<Path d="M17 12.5c.4 2.2 1.3 3.1 3.5 3.5-2.2.4-3.1 1.3-3.5 3.5-.4-2.2-1.3-3.1-3.5-3.5 2.2-.4 3.1-1.3 3.5-3.5Z" fill={ink}/>)}
      </Animated.View>
    </View>;
  }
}

const styles = themedStyles(() => StyleSheet.create({
  // The line's own solid surface and hairline edge, so the prop belongs with it and reads over the face.
  disc: {position: 'absolute', width: PROP_DISC, height: PROP_DISC, borderRadius: PROP_DISC / 2, alignItems: 'center', justifyContent: 'center',
    backgroundColor: chatColors.avatarBubble, borderWidth: StyleSheet.hairlineWidth, borderColor: chatColors.avatarBubbleEdge, zIndex: 3, elevation: 3},
  box: {width: PROP_SIZE, height: PROP_SIZE},
  leaf: {position: 'absolute', left: PROP_SIZE / 2, top: 0, width: PROP_SIZE / 2, height: PROP_SIZE, transformOrigin: 'left center'},
  cursor: {position: 'absolute', left: PROP_SIZE * 0.5, top: PROP_SIZE * 0.6, width: PROP_SIZE * 0.24, height: 1.6, borderRadius: 1},
  dot: {position: 'absolute'},
}));

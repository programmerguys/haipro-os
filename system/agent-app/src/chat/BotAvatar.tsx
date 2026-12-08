/**
 * A Bot's face: Taku Bot's own rounded-square face and two upright bean eyes (TakuBotAvatar, Figma 1725:3040),
 * in one soft colour with one small accessory per Bot.
 *
 * When idle, the face stays quietly still with its resting bean eyes. When active (thinking, reading, writing,
 * searching/browsing, operating the computer/phone, running commands, etc.), the bean eyes adopt the unified
 * FACE_POSES expression and gently animate on the native driver — no text bubbles, no corner badges or dots.
 *
 * The gateway keeps a Bot's look in the project's `icon` field, so the eight looks reuse the eight icon names it has
 * always accepted (model/projects PROJECT_ICONS): an older client still draws its glyph, and nothing new is stored.
 */
import React, {useEffect, useMemo, useRef, useState} from 'react';
import {Animated, Easing, StyleSheet, View} from 'react-native';
import Svg, {Circle, Path, Rect} from 'react-native-svg';
import type {ProjectIcon} from '../model/projects';
import {
  BLINK, blinkGap, EYE_GAP, EYE_HEIGHT, EYE_LID_HEIGHT, EYE_WIDTH, FACE_POSES, FACE_SIZE,
  motionPlanFor, POSE_SPRING, scaledRigLayout, type FacePose, type MotionEasing, type MotionStep,
} from './avatarFace';
import {botAvatarExpression, type BotAvatarMood} from './botRowState';
import {useMotionAllowed} from './useMotionAllowed';

export type {BotAvatarMood};
export {botAvatarExpression};

export type BotAccessory = 'sparkle' | 'glasses' | 'antenna' | 'beret' | 'shades' | 'headphones' | 'cap' | 'sprout';

/** One look: the face's soft colour, its coordinated outline stroke, the deeper accent its accessory wears, and the accessory. */
export interface BotLook {face: string; border: string; accent: string; accessory: BotAccessory}

/** The eight looks, in the order the new-Bot form offers them (warm amber first, the default `folder`). */
export const BOT_LOOKS: Record<ProjectIcon, BotLook> = {
  folder: {face: '#FFD98E', border: '#D99E38', accent: '#D98C1F', accessory: 'sparkle'},
  code: {face: '#BBD2F2', border: '#6A91C4', accent: '#466DA3', accessory: 'glasses'},
  rocket: {face: '#FFC2A8', border: '#DE7F58', accent: '#E86230', accessory: 'antenna'},
  book: {face: '#D0C2F2', border: '#8E78C9', accent: '#755CC0', accessory: 'beret'},
  chart: {face: '#CBD1DA', border: '#828B99', accent: '#636B78', accessory: 'shades'},
  bolt: {face: '#B2E3CE', border: '#4DA684', accent: '#2A8F6A', accessory: 'headphones'},
  flask: {face: '#F6BCCB', border: '#D46E88', accent: '#CC4E6D', accessory: 'cap'},
  globe: {face: '#D2DFB0', border: '#829E4E', accent: '#678535', accessory: 'sprout'},
};

/** Face rounded-square outline stroke width (in 48-unit viewBox) so every avatar edge stays crisp on light, dark, and selected rows. */
const FACE_STROKE_WIDTH = 1.35;

/** Taku's eye ink (chatColors.botInk), the same in both appearances: the faces are light in both. */
const INK = '#1B1B1B';
const LID = EYE_LID_HEIGHT;
const easingFor = (kind: MotionEasing = 'inOutSine') => {
  const e = Easing as Partial<typeof Easing> | undefined;
  if (kind === 'outQuad') return e?.out && e?.quad ? e.out(e.quad) : (t: number) => t;
  return e?.inOut && e?.sin ? e.inOut(e.sin) : (t: number) => t;
};

type Value = Animated.Value;
const val = (n: number) => new Animated.Value(n);
const go = (v: Value, toValue: number, duration: number, easing = easingFor()) =>
  Animated.timing(v, {toValue, duration, easing, useNativeDriver: true});
const rest = (ms: number) => Animated.delay(ms);

interface BotRig {
  gx: Value; gy: Value; scale: Value; tilt: Value;
  lOpen: Value; lTop: Value; lBottom: Value; rOpen: Value; rTop: Value; rBottom: Value;
  mx: Value; my: Value; ms: Value; mt: Value;
  blink: Value;
}

function rigFor(pose: FacePose): BotRig {
  return {
    gx: val(pose.gaze.x), gy: val(pose.gaze.y), scale: val(pose.scale), tilt: val(pose.tilt),
    lOpen: val(pose.left.open), lTop: val(pose.left.lidTop), lBottom: val(pose.left.lidBottom),
    rOpen: val(pose.right.open), rTop: val(pose.right.lidTop), rBottom: val(pose.right.lidBottom),
    mx: val(0), my: val(0), ms: val(0), mt: val(0), blink: val(1),
  };
}

const targets = (rig: BotRig, pose: FacePose): [Value, number][] => [
  [rig.gx, pose.gaze.x], [rig.gy, pose.gaze.y], [rig.scale, pose.scale], [rig.tilt, pose.tilt],
  [rig.lOpen, pose.left.open], [rig.lTop, pose.left.lidTop], [rig.lBottom, pose.left.lidBottom],
  [rig.rOpen, pose.right.open], [rig.rTop, pose.right.lidTop], [rig.rBottom, pose.right.lidBottom],
];

function stepAnimation(rig: BotRig, step: MotionStep): Animated.CompositeAnimation {
  if (step.type === 'rest') return rest(step.duration);
  const easing = easingFor(step.easing);
  const anims: Animated.CompositeAnimation[] = [];
  if (step.mx !== undefined) anims.push(go(rig.mx, step.mx, step.duration, easing));
  if (step.my !== undefined) anims.push(go(rig.my, step.my, step.duration, easing));
  if (step.ms !== undefined) anims.push(go(rig.ms, step.ms, step.duration, easing));
  if (step.mt !== undefined) anims.push(go(rig.mt, step.mt, step.duration, easing));
  return anims.length === 1 ? anims[0] : Animated.parallel(anims);
}

function motionFor(rig: BotRig, pose: FacePose): Animated.CompositeAnimation {
  const plan = motionPlanFor(pose.motion);
  const sequence = Animated.sequence(plan.steps.map(step => stepAnimation(rig, step)));
  return plan.loop ? Animated.loop(sequence) : sequence;
}

function AccessorySvg({look, size}: {look: BotLook; size: number}) {
  const a = look.accessory;
  return <Svg width={size} height={size} viewBox="0 0 48 48" style={StyleSheet.absoluteFill} pointerEvents="none">
    {a === 'sparkle' && <><Path d="M39 3.5c.5 2.6 1.4 3.5 4 4-2.6.5-3.5 1.4-4 4-.5-2.6-1.4-3.5-4-4 2.6-.5 3.5-1.4 4-4Z" fill={look.accent}/>
      <Circle cx={44} cy={14} r={1.2} fill={look.accent}/></>}
    {a === 'glasses' && <><Rect x={18.4} y={17.2} width={7} height={12} rx={3} stroke={look.accent} strokeWidth={1.4} fill="none"/>
      <Rect x={25.6} y={17.2} width={7} height={12} rx={3} stroke={look.accent} strokeWidth={1.4} fill="none"/>
      <Path d="M18.4 20.4H14.6M32.6 20.4h1.8" stroke={look.accent} strokeWidth={1.4} strokeLinecap="round"/></>}
    {a === 'antenna' && <><Path d="M24 8V3.8" stroke={look.accent} strokeWidth={1.8} strokeLinecap="round"/><Circle cx={24} cy={3} r={2.2} fill={look.accent}/></>}
    {a === 'beret' && <><Path d="M9.5 13.2C10.4 7 21 4.6 30 5.6c5.4.6 8.6 3 8.4 6.1-.1 1.4-1.3 2-3.2 2.2-7.4.6-17.4.7-23.6.3-1.4-.1-2.2-.4-2.1-1Z" fill={look.accent}/>
      <Path d="M23.5 5.4l.4-2.4" stroke={look.accent} strokeWidth={1.8} strokeLinecap="round"/></>}
    {a === 'shades' && <><Path d="M14.5 20.2h19a1.2 1.2 0 0 1 1.2 1.3l-.4 3.1a3.4 3.4 0 0 1-3.4 2.9h-3.2a3.4 3.4 0 0 1-3.2-2.3l-.5-1.4-.5 1.4a3.4 3.4 0 0 1-3.2 2.3h-3.2a3.4 3.4 0 0 1-3.4-2.9l-.4-3.1a1.2 1.2 0 0 1 1.2-1.3Z" fill={INK}/>
      <Path d="M16.8 22.4h2.6M27.8 22.4h2.6" stroke={look.face} strokeWidth={1.2} strokeLinecap="round" opacity={0.7}/></>}
    {a === 'headphones' && <><Rect x={5.6} y={21} width={5.6} height={10} rx={2.8} fill={look.accent}/><Rect x={36.8} y={21} width={5.6} height={10} rx={2.8} fill={look.accent}/></>}
    {a === 'cap' && <><Path d="M9.6 15.5C9.8 8.4 15.6 5 24 5s14.2 3.4 14.4 10.5Z" fill={look.accent}/>
      <Rect x={30} y={13.4} width={14} height={3.2} rx={1.6} fill={look.accent}/><Circle cx={24} cy={5.2} r={1.3} fill={look.face}/></>}
    {a === 'sprout' && <><Path d="M24 8.5V4.5" stroke={look.accent} strokeWidth={1.6} strokeLinecap="round"/>
      <Path d="M24 5.2C23.6 2.2 20.6.9 17.8 1.6c.4 2.8 3 4.4 6.2 3.6ZM24 4.6c.6-2.6 3.4-3.6 5.8-2.8-.6 2.4-3.2 3.6-5.8 2.8Z" fill={look.accent}/></>}
  </Svg>;
}

/**
 * [size] dp square. The face is the middle 32 of a 48 unit box, so the accessory may run past it (an antenna above,
 * the headphones' cups at the sides) without the face changing size from one Bot to the next.
 */
export function BotAvatar({icon, size = 40, mood = 'idle', testID}: {
  icon: ProjectIcon; size?: number; mood?: BotAvatarMood; testID?: string;
}) {
  const look = BOT_LOOKS[icon] ?? BOT_LOOKS.folder;
  const a = look.accessory;
  const hidden = a === 'shades';
  const expression = botAvatarExpression(mood);
  const active = expression !== 'idle';
  const moving = useMotionAllowed();
  const pose = useMemo(() => FACE_POSES[expression], [expression]);
  const [rig] = useState(() => rigFor(pose));
  const blinkTimer = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(() => {
    const micro = [rig.mx, rig.my, rig.ms, rig.mt];
    if (!active || !moving) {
      for (const [v, to] of targets(rig, pose)) v.setValue(to);
      for (const v of micro) v.setValue(0);
      return;
    }
    const settle = Animated.parallel(
      targets(rig, pose).map(([v, toValue]) => Animated.spring(v, {toValue, ...POSE_SPRING, useNativeDriver: true})),
    );
    const loop = Animated.sequence([
      Animated.parallel(micro.map(v => go(v, 0, 180))),
      rest(40),
      motionFor(rig, pose),
    ]);
    settle.start();
    loop.start();
    return () => { settle.stop(); loop.stop(); };
  }, [rig, pose, active, moving]);

  useEffect(() => {
    rig.blink.setValue(1);
    if (!active || !moving || !pose.blink || hidden) return;
    let alive = true;
    const once = () => [go(rig.blink, BLINK.closed, BLINK.close, Easing.in(Easing.quad)), go(rig.blink, 1, BLINK.open, Easing.out(Easing.quad))];
    const schedule = () => {
      blinkTimer.current = setTimeout(() => {
        if (!alive) return;
        const steps = Math.random() < BLINK.double ? [...once(), rest(90), ...once()] : once();
        Animated.sequence(steps).start(() => { if (alive) schedule(); });
      }, blinkGap(Math.random()));
    };
    schedule();
    return () => { alive = false; if (blinkTimer.current) clearTimeout(blinkTimer.current); rig.blink.setValue(1); };
  }, [rig, pose.blink, active, moving, hidden]);

  const id = testID ?? `bot-avatar-${a}`;

  // Idle: quiet, still bean eyes drawn directly in one SVG (zero animation overhead in long Bot lists).
  if (!active) {
    return <Svg testID={id} width={size} height={size} viewBox="0 0 48 48">
      {a === 'headphones' && <Path d="M9 25v-3a15 15 0 0 1 30 0v3" stroke={look.accent} strokeWidth={2.4} strokeLinecap="round" fill="none"/>}
      <Rect x={8} y={8} width={32} height={32} rx={9.6} fill={look.face} stroke={look.border} strokeWidth={FACE_STROKE_WIDTH}/>
      {!hidden && <><Rect x={19.9} y={18.6} width={4} height={9.6} rx={2} fill={INK}/><Rect x={27.1} y={18.6} width={4} height={9.6} rx={2} fill={INK}/></>}
      {a === 'sparkle' && <><Path d="M39 3.5c.5 2.6 1.4 3.5 4 4-2.6.5-3.5 1.4-4 4-.5-2.6-1.4-3.5-4-4 2.6-.5 3.5-1.4 4-4Z" fill={look.accent}/>
        <Circle cx={44} cy={14} r={1.2} fill={look.accent}/></>}
      {a === 'glasses' && <><Rect x={18.4} y={17.2} width={7} height={12} rx={3} stroke={look.accent} strokeWidth={1.4} fill="none"/>
        <Rect x={25.6} y={17.2} width={7} height={12} rx={3} stroke={look.accent} strokeWidth={1.4} fill="none"/>
        <Path d="M18.4 20.4H14.6M32.6 20.4h1.8" stroke={look.accent} strokeWidth={1.4} strokeLinecap="round"/></>}
      {a === 'antenna' && <><Path d="M24 8V3.8" stroke={look.accent} strokeWidth={1.8} strokeLinecap="round"/><Circle cx={24} cy={3} r={2.2} fill={look.accent}/></>}
      {a === 'beret' && <><Path d="M9.5 13.2C10.4 7 21 4.6 30 5.6c5.4.6 8.6 3 8.4 6.1-.1 1.4-1.3 2-3.2 2.2-7.4.6-17.4.7-23.6.3-1.4-.1-2.2-.4-2.1-1Z" fill={look.accent}/>
        <Path d="M23.5 5.4l.4-2.4" stroke={look.accent} strokeWidth={1.8} strokeLinecap="round"/></>}
      {a === 'shades' && <><Path d="M14.5 20.2h19a1.2 1.2 0 0 1 1.2 1.3l-.4 3.1a3.4 3.4 0 0 1-3.4 2.9h-3.2a3.4 3.4 0 0 1-3.2-2.3l-.5-1.4-.5 1.4a3.4 3.4 0 0 1-3.2 2.3h-3.2a3.4 3.4 0 0 1-3.4-2.9l-.4-3.1a1.2 1.2 0 0 1 1.2-1.3Z" fill={INK}/>
        <Path d="M16.8 22.4h2.6M27.8 22.4h2.6" stroke={look.face} strokeWidth={1.2} strokeLinecap="round" opacity={0.7}/></>}
      {a === 'headphones' && <><Rect x={5.6} y={21} width={5.6} height={10} rx={2.8} fill={look.accent}/><Rect x={36.8} y={21} width={5.6} height={10} rx={2.8} fill={look.accent}/></>}
      {a === 'cap' && <><Path d="M9.6 15.5C9.8 8.4 15.6 5 24 5s14.2 3.4 14.4 10.5Z" fill={look.accent}/>
        <Rect x={30} y={13.4} width={14} height={3.2} rx={1.6} fill={look.accent}/><Circle cx={24} cy={5.2} r={1.3} fill={look.face}/></>}
      {a === 'sprout' && <><Path d="M24 8.5V4.5" stroke={look.accent} strokeWidth={1.6} strokeLinecap="round"/>
        <Path d="M24 5.2C23.6 2.2 20.6.9 17.8 1.6c.4 2.8 3 4.4 6.2 3.6ZM24 4.6c.6-2.6 3.4-3.6 5.8-2.8-.6 2.4-3.2 3.6-5.8 2.8Z" fill={look.accent}/></>}
    </Svg>;
  }

  // Active: the 32x32 face in the 48x48 box carries the animated 80x80 Taku eye rig scaled around its centre.
  const inset = (size * 8) / 48;
  const faceSize = (size * 32) / 48;
  const faceRadius = (faceSize * 9.6) / 32;
  const {offset: rigOffset, scale: eyeScale} = scaledRigLayout(faceSize);

  const eye = (open: Value, top: Value, bottom: Value) => (
    <Animated.View style={[styles.eye, {transform: [{scaleY: Animated.multiply(open, rig.blink)}]}]}>
      <View style={styles.ink}/>
      <Animated.View style={[styles.lidTop, {backgroundColor: look.face, transform: [{translateY: top.interpolate({inputRange: [0, 1], outputRange: [-LID, 0]})}]}]}/>
      <Animated.View style={[styles.lidBottom, {backgroundColor: look.face, transform: [{translateY: bottom.interpolate({inputRange: [0, 1], outputRange: [LID, 0]})}]}]}/>
    </Animated.View>
  );

  // Shades hide the eyes, so give the face + shades a subtle rhythmic motion when working.
  const shadesTransform = hidden ? [{
    translateY: Animated.multiply(rig.my, 0.25),
  }, {
    scale: Animated.add(rig.scale, rig.ms),
  }, {
    rotate: Animated.add(rig.tilt, rig.mt).interpolate({inputRange: [-180, 180], outputRange: ['-180deg', '180deg']}),
  }] : undefined;

  return <Animated.View testID={id} style={[{width: size, height: size}, shadesTransform && {transform: shadesTransform}]}>
    <Svg width={size} height={size} viewBox="0 0 48 48" style={StyleSheet.absoluteFill} pointerEvents="none">
      {a === 'headphones' && <Path d="M9 25v-3a15 15 0 0 1 30 0v3" stroke={look.accent} strokeWidth={2.4} strokeLinecap="round" fill="none"/>}
      <Rect x={8} y={8} width={32} height={32} rx={9.6} fill={look.face} stroke={look.border} strokeWidth={FACE_STROKE_WIDTH}/>
    </Svg>
    {!hidden && <View testID={`bot-avatar-mood-${expression}`} pointerEvents="none"
      style={{position: 'absolute', left: inset, top: inset, width: faceSize, height: faceSize, borderRadius: faceRadius, overflow: 'hidden'}}>
      <View style={[styles.rigBox, {left: rigOffset, top: rigOffset, transform: [{scale: eyeScale}]}]}>
        <Animated.View style={[styles.eyes, {transform: [
          {translateX: Animated.add(rig.gx, rig.mx)},
          {translateY: Animated.add(rig.gy, rig.my)},
          {scale: Animated.add(rig.scale, rig.ms)},
          {rotate: Animated.add(rig.tilt, rig.mt).interpolate({inputRange: [-180, 180], outputRange: ['-180deg', '180deg']})},
        ]}]}>
          {eye(rig.lOpen, rig.lTop, rig.lBottom)}
          {eye(rig.rOpen, rig.rTop, rig.rBottom)}
        </Animated.View>
      </View>
    </View>}
    {hidden && <View testID={`bot-avatar-mood-${expression}`} pointerEvents="none" style={styles.hiddenMarker}/>}
    <Svg width={size} height={size} viewBox="0 0 48 48" style={StyleSheet.absoluteFill} pointerEvents="none">
      <Rect x={8} y={8} width={32} height={32} rx={9.6} fill="none" stroke={look.border} strokeWidth={FACE_STROKE_WIDTH}/>
    </Svg>
    <AccessorySvg look={look} size={size}/>
  </Animated.View>;
}

const styles = StyleSheet.create({
  rigBox: {position: 'absolute', width: FACE_SIZE, height: FACE_SIZE, alignItems: 'center', justifyContent: 'center'},
  eyes: {flexDirection: 'row', gap: EYE_GAP},
  eye: {width: EYE_WIDTH, height: EYE_HEIGHT},
  ink: {position: 'absolute', left: 0, top: 0, right: 0, bottom: 0, borderRadius: 5, backgroundColor: INK},
  lidTop: {position: 'absolute', left: -3, top: -1, width: 16, height: LID},
  lidBottom: {position: 'absolute', left: -4, top: -1, width: 18, height: LID, borderTopLeftRadius: 9, borderTopRightRadius: 9},
  hiddenMarker: {position: 'absolute', width: 0, height: 0},
});

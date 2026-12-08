import React, {useEffect, useMemo, useRef, useState} from 'react';
import {Animated, Easing, StyleSheet, View} from 'react-native';
import {expressionForBotState, type AvatarExpression} from './avatarExpression';
import {
  BLINK, blinkGap, EYE_GAP, EYE_HEIGHT, EYE_LID_HEIGHT, EYE_WIDTH, FACE_POSES, FACE_RADIUS, FACE_SIZE,
  motionPlanFor, POSE_SPRING, scaledRigLayout, type FacePose, type MotionEasing, type MotionStep,
} from './avatarFace';
import {ChromeIcon} from './ChromeIcon';
import {chatColors, themedStyles} from './chatTheme';
import {useMotionAllowed} from './useMotionAllowed';
import {WorkingDots} from './WorkingDots';

/**
 * What the main conversation is doing, as Taku Bot shows it at the top of the sidebar:
 * - `working`: a turn is running (0-0 1725:3040): the eyes look down at the work, a dark badge
 *   carries the nine-dot loader;
 * - `message`: a reply the user has not read yet (0-1 1725:2951): wide eyes look up toward the
 *   orange chat badge (`noticing`);
 * - `idle`: nothing to report: the familiar upward gaze, without a badge.
 *
 * The coarse state only picks the badge and a fallback face; hosts pass [expression] from
 * takuFace (avatarExpression), the one mapping the title row and the sidebar share.
 */
export type TakuBotState = 'idle' | 'working' | 'message';

type Value = Animated.Value;
const value = (n: number) => new Animated.Value(n);
/** Every pose number the face animates, one Animated.Value each (all on the native driver). */
interface Rig {
  gx: Value; gy: Value; scale: Value; tilt: Value;
  lOpen: Value; lTop: Value; lBottom: Value; rOpen: Value; rTop: Value; rBottom: Value;
  /** The expression's own small loop, added on top of the pose. */
  mx: Value; my: Value; ms: Value; mt: Value;
  blink: Value;
}
function rigFor(pose: FacePose): Rig {
  return {gx: value(pose.gaze.x), gy: value(pose.gaze.y), scale: value(pose.scale), tilt: value(pose.tilt),
    lOpen: value(pose.left.open), lTop: value(pose.left.lidTop), lBottom: value(pose.left.lidBottom),
    rOpen: value(pose.right.open), rTop: value(pose.right.lidTop), rBottom: value(pose.right.lidBottom),
    mx: value(0), my: value(0), ms: value(0), mt: value(0), blink: value(1)};
}
const targets = (rig: Rig, pose: FacePose): [Value, number][] => [
  [rig.gx, pose.gaze.x], [rig.gy, pose.gaze.y], [rig.scale, pose.scale], [rig.tilt, pose.tilt],
  [rig.lOpen, pose.left.open], [rig.lTop, pose.left.lidTop], [rig.lBottom, pose.left.lidBottom],
  [rig.rOpen, pose.right.open], [rig.rTop, pose.right.lidTop], [rig.rBottom, pose.right.lidBottom],
];

const LID = EYE_LID_HEIGHT;
const easingFor = (kind: MotionEasing = 'inOutSine') => {
  const e = Easing as Partial<typeof Easing> | undefined;
  if (kind === 'outQuad') return e?.out && e?.quad ? e.out(e.quad) : (t: number) => t;
  return e?.inOut && e?.sin ? e.inOut(e.sin) : (t: number) => t;
};
const go = (v: Value, toValue: number, duration: number, easing = easingFor()) =>
  Animated.timing(v, {toValue, duration, easing, useNativeDriver: true});
const rest = (ms: number) => Animated.delay(ms);

/** Runs a unit-typed MotionPlan from avatarFace so TakuBotAvatar and BotAvatar stay in lockstep. */
function stepAnimation(rig: Rig, step: MotionStep): Animated.CompositeAnimation {
  if (step.type === 'rest') return rest(step.duration);
  const easing = easingFor(step.easing);
  const anims: Animated.CompositeAnimation[] = [];
  if (step.mx !== undefined) anims.push(go(rig.mx, step.mx, step.duration, easing));
  if (step.my !== undefined) anims.push(go(rig.my, step.my, step.duration, easing));
  if (step.ms !== undefined) anims.push(go(rig.ms, step.ms, step.duration, easing));
  if (step.mt !== undefined) anims.push(go(rig.mt, step.mt, step.duration, easing));
  return anims.length === 1 ? anims[0] : Animated.parallel(anims);
}

function motionFor(rig: Rig, pose: FacePose): Animated.CompositeAnimation {
  const plan = motionPlanFor(pose.motion);
  const sequence = Animated.sequence(plan.steps.map(step => stepAnimation(rig, step)));
  return plan.loop ? Animated.loop(sequence) : sequence;
}

/**
 * The Taku Bot face (Figma 1725:3040), 80 dp unless [size] scales it whole. [expression] (one of
 * the twelve in avatarFace) sets how the two eyes look, open and move; without it the coarse
 * [state] chooses (working looks down at the work). Expressions spring into one another, blinks
 * and the small loops run on the native driver, and all of it stops when motion is reduced or the
 * app is in the background. [badge] off drops the working / message disc (the chat's title row). [gazeBias]
 * (dp on the 80 dp face) turns the eyes toward something beside the face: the title row's prop (a book, a pen).
 */
export function TakuBotAvatar({state, expression, size = 80, badge = true, gazeBias}: {state: TakuBotState; expression?: AvatarExpression; size?: number;
  badge?: boolean; gazeBias?: {x: number; y: number}}) {
  const moving = useMotionAllowed();
  const face = expression ?? expressionForBotState(state);
  const bx = gazeBias?.x ?? 0, by = gazeBias?.y ?? 0;
  const pose = useMemo(() => {
    const base = FACE_POSES[face];
    return bx || by ? {...base, gaze: {x: base.gaze.x + bx, y: base.gaze.y + by}} : base;
  }, [face, bx, by]);
  const [rig] = useState(() => rigFor(pose));
  const blinkTimer = useRef<ReturnType<typeof setTimeout> | null>(null);

  // The pose: a soft spring from wherever the eyes are now; the loop starts once the old one has let go.
  useEffect(() => {
    const micro = [rig.mx, rig.my, rig.ms, rig.mt];
    if (!moving) {
      for (const [v, to] of targets(rig, pose)) v.setValue(to);
      for (const v of micro) v.setValue(0);
      return;
    }
    const settle = Animated.parallel(
      targets(rig, pose).map(([v, toValue]) => Animated.spring(v, {toValue, ...POSE_SPRING, useNativeDriver: true})),
    );
    const loop = Animated.sequence([
      Animated.parallel(micro.map(v => go(v, 0, 200))),
      rest(60),
      motionFor(rig, pose),
    ]);
    settle.start();
    loop.start();
    return () => { settle.stop(); loop.stop(); };
  }, [rig, pose, moving]);

  // Natural blinks, every few seconds, sometimes twice.
  useEffect(() => {
    rig.blink.setValue(1);
    if (!moving || !pose.blink) return;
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
  }, [rig, pose.blink, moving]);

  const eye = (open: Value, top: Value, bottom: Value) => <Animated.View style={[styles.eye, {transform: [{scaleY: Animated.multiply(open, rig.blink)}]}]}>
    <View style={styles.ink}/>
    <Animated.View style={[styles.lidTop, {transform: [{translateY: top.interpolate({inputRange: [0, 1], outputRange: [-LID, 0]})}]}]}/>
    <Animated.View style={[styles.lidBottom, {transform: [{translateY: bottom.interpolate({inputRange: [0, 1], outputRange: [LID, 0]})}]}]}/>
  </Animated.View>;
  const drawn = <View style={styles.face}>
    <View style={styles.clip}>
    <Animated.View testID={`taku-bot-face-${face}`} style={[styles.eyes, {transform: [
      {translateX: Animated.add(rig.gx, rig.mx)}, {translateY: Animated.add(rig.gy, rig.my)},
      {scale: Animated.add(rig.scale, rig.ms)},
      {rotate: Animated.add(rig.tilt, rig.mt).interpolate({inputRange: [-180, 180], outputRange: ['-180deg', '180deg']})},
    ]}]}>
      {eye(rig.lOpen, rig.lTop, rig.lBottom)}
      {eye(rig.rOpen, rig.rTop, rig.rBottom)}
    </Animated.View>
    </View>
    {badge && state !== 'idle' && <View testID={`taku-bot-${state}`} style={[styles.badge, state === 'working' ? styles.working : styles.message]}>
      {state === 'working' ? <WorkingDots size={12} color="#FFFFFF"/> : <ChromeIcon name="botMessage" size={12} color="#FFFFFF"/>}
    </View>}
  </View>;
  if (size === FACE_SIZE) return drawn;
  // Smaller faces are the same 80×80 drawing scaled around its centre so eyes and gaze keep exact proportions on Android/iOS/Web.
  const {offset, scale} = scaledRigLayout(size);
  return <View style={{width: size, height: size}}>
    <View style={{position: 'absolute', left: offset, top: offset, width: FACE_SIZE, height: FACE_SIZE, transform: [{scale}]}}>
      {drawn}
    </View>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  face: {width: FACE_SIZE, height: FACE_SIZE, borderRadius: FACE_RADIUS, backgroundColor: chatColors.botFace,
    borderWidth: 1.5, borderColor: chatColors.botBorder, alignItems: 'center', justifyContent: 'center'},
  eyes: {flexDirection: 'row', gap: EYE_GAP},
  // The eyes and their lids stay inside the face's rounded square; the badge may run past it.
  clip: {position: 'absolute', left: 0, top: 0, right: 0, bottom: 0, borderRadius: FACE_RADIUS - 1.5, overflow: 'hidden', alignItems: 'center', justifyContent: 'center'},
  eye: {width: EYE_WIDTH, height: EYE_HEIGHT},
  ink: {position: 'absolute', left: 0, top: 0, right: 0, bottom: 0, borderRadius: 5, backgroundColor: chatColors.botInk},
  // Lids are the face's own colour laid over the ink, so a lidded eye is simply less ink. They are
  // wider than the eye and start 1 dp past it, so no hairline of ink shows around them. The upper
  // lid comes down level (a narrowed, focused look); the lower one rises with an arched
  // top, which cuts the eye into a crescent: the smile of `happy`.
  lidTop: {position: 'absolute', left: -3, top: -1, width: 16, height: LID, backgroundColor: chatColors.botFace},
  lidBottom: {position: 'absolute', left: -4, top: -1, width: 18, height: LID, borderTopLeftRadius: 9, borderTopRightRadius: 9, backgroundColor: chatColors.botFace},
  // 0-1 1725:2955 / 0-0 1725:3044: a 24 dp disc at (58, 58) whose 4 dp Content/800 ring is drawn
  // OUTSIDE it (strokeAlign OUTSIDE), so the badge is 32 dp across from (54, 54) and runs 6 dp past
  // the face's corner. A React Native border is drawn inside the box, hence the 32 dp box (issue #131 V04:
  // a 24 dp box left only a 16 dp disc).
  badge: {position: 'absolute', left: 54, top: 54, width: 32, height: 32, borderRadius: 16, borderWidth: 4,
    borderColor: chatColors.botRing, alignItems: 'center', justifyContent: 'center', overflow: 'hidden'},
  working: {backgroundColor: chatColors.botInk},
  message: {backgroundColor: chatColors.brand},
}));

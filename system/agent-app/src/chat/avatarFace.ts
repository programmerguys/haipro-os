/**
 * The geometry of Taku Bot's twelve expressions (TakuBotAvatar and BotAvatar), on the 80 dp face of
 * Figma 1725:3040: two 10 × 24 dp ink capsules, 8 dp apart. Nothing is added to the drawing; every
 * expression is the same two eyes moved, opened, lidded and tilted:
 *
 * - `gaze`: where the pair looks, as an offset from the face's centre (dp);
 * - `open`: each eye's height against its resting 24 dp (blinks dip to ~0.1);
 * - `lidTop` / `lidBottom`: how far a face-coloured lid covers the eye from above / below (0–1). A
 *   lower lid with an arched top turns the eye into a crescent: the smile of `happy`, the slight
 *   confidence of `computer`;
 * - `scale`, `tilt`: the pair as a whole (breathing, a puzzled head tilt in degrees);
 * - `motion`: the small loop that keeps the expression alive (`motionPlanFor`), `blink`: whether
 *   it blinks on its own now and then.
 *
 * Pure data, shared by TakuBotAvatar, BotAvatar, tests and the gallery.
 */
import type {AvatarExpression} from './avatarExpression.ts';

/** Canonical 80 dp face and resting bean-eye geometry (Figma 1725:3040). */
export const FACE_SIZE = 80;
export const FACE_RADIUS = 24;
export const EYE_WIDTH = 10;
export const EYE_HEIGHT = 24;
export const EYE_GAP = 8;
/** A lid's height: the eye's 24 dp plus 1 dp past each end. */
export const EYE_LID_HEIGHT = 26;

export interface EyePose {open: number; lidTop: number; lidBottom: number}
export type FaceMotion = 'glance' | 'breathe' | 'scan' | 'nod' | 'pulse' | 'hop' | 'sweep' | 'drift' | 'dart' | 'bob' | 'wobble';
export interface FacePose {
  gaze: {x: number; y: number};
  scale: number;
  tilt: number;
  left: EyePose;
  right: EyePose;
  motion: FaceMotion;
  blink: boolean;
}

export type MotionEasing = 'inOutSine' | 'outQuad';
export type MotionStep =
  | {type: 'rest'; duration: number}
  | {type: 'to'; duration: number; easing?: MotionEasing; mx?: number; my?: number; ms?: number; mt?: number};

export interface MotionPlan {
  loop: boolean;
  steps: MotionStep[];
}

const eye = (open = 1, lidTop = 0, lidBottom = 0): EyePose => ({open, lidTop, lidBottom});
const both = (e: EyePose) => ({left: e, right: e});

/** The original 0-1 gaze (1725:2952): up and right, toward where the chat badge would be. */
export const LOOKING_UP = {x: 11, y: -8};

export const FACE_POSES: Record<AvatarExpression, FacePose> = {
  // Waiting: the familiar upward glance, a blink now and then, an occasional look around.
  idle: {gaze: LOOKING_UP, scale: 1, tilt: 0, ...both(eye()), motion: 'glance', blink: true},
  // Thinking: eyes calmly lifted, unhurried pondering gaze shift with a whisper-soft breath and natural blinks.
  thinking: {gaze: {x: 2, y: -9}, scale: 1, tilt: 0, ...both(eye(1, 0.06)), motion: 'breathe', blink: true},
  // Reading: level, lids a touch lower, calmly tracking across a line.
  reading: {gaze: {x: 0, y: 2}, scale: 1, tilt: 0, ...both(eye(1, 0.18)), motion: 'scan', blink: true},
  // Writing: down at the work as 0-0 looks (1725:3040), narrowed, nodding to a quiet rhythm.
  writing: {gaze: {x: -10, y: 2}, scale: 1, tilt: 0, ...both(eye(1, 0.28, 0.08)), motion: 'nod', blink: true},
  // Running a command: straight ahead, focused from both lids, a calm steady pulse with natural blinks.
  running: {gaze: {x: 0, y: 0}, scale: 0.97, tilt: 0, ...both(eye(0.94, 0.2, 0.16)), motion: 'pulse', blink: true},
  // Using the phone: looking down at the screen in hand, gentle unhurried glances.
  phone: {gaze: {x: -2, y: 8}, scale: 1, tilt: 0, ...both(eye(0.96, 0.1)), motion: 'hop', blink: true},
  // Working the computer: up and to the right, a confident lift from below.
  computer: {gaze: {x: 10, y: -6}, scale: 1, tilt: 0, ...both(eye(1, 0, 0.26)), motion: 'drift', blink: true},
  // Searching: opened gently wide, thoughtfully scanning side to side.
  searching: {gaze: {x: 0, y: -2}, scale: 1.01, tilt: 0, ...both(eye(1.06)), motion: 'sweep', blink: true},
  // Recalling: up and to the left, where memories are, drifting slowly.
  recalling: {gaze: {x: -10, y: -10}, scale: 1, tilt: 0, ...both(eye(1, 0.12)), motion: 'drift', blink: true},
  // Noticing: a bright open look and a quick glance toward the new thing.
  noticing: {gaze: {x: 7, y: -4}, scale: 1.02, tilt: 0, ...both(eye(1.08)), motion: 'dart', blink: false},
  // Happy: crescent smiling eyes, a gentle lift.
  happy: {gaze: {x: 0, y: -3}, scale: 1.02, tilt: 0, ...both(eye(0.92, 0, 0.56)), motion: 'bob', blink: false},
  // Confused: one brow up, one eye narrowed, head tilted with a gentle shake.
  confused: {gaze: {x: 2, y: -3}, scale: 1, tilt: -6, left: eye(1.05), right: eye(0.74, 0.3), motion: 'wobble', blink: false},
};

/** Durations for the expression's own loop (ms), and its restrained primary amplitude. */
export const MOTION: Record<FaceMotion, {period: number; amount: number}> = {
  glance: {period: 5200, amount: 4},
  breathe: {period: 4200, amount: 3},
  scan: {period: 2400, amount: 4.5},
  nod: {period: 1500, amount: 1.6},
  pulse: {period: 2200, amount: 0.025},
  hop: {period: 2200, amount: 2},
  sweep: {period: 2800, amount: 4.5},
  drift: {period: 3600, amount: 2.2},
  dart: {period: 320, amount: 4.5},
  bob: {period: 920, amount: 1.4},
  wobble: {period: 960, amount: 2.2},
};

const to = (duration: number, delta: {mx?: number; my?: number; ms?: number; mt?: number; easing?: MotionEasing}): MotionStep => ({
  type: 'to',
  duration: Math.round(duration),
  ...delta,
});
const rest = (duration: number): MotionStep => ({type: 'rest', duration: Math.round(duration)});

/**
 * Unit-typed, seamless micro-motion plan shared by TakuBotAvatar and BotAvatar.
 * Every looping motion starts and ends at {mx: 0, my: 0, ms: 0, mt: 0} with smooth easing so
 * there are never sudden jumps, bounce glitches, or scale-unit mix-ups.
 */
export function motionPlanFor(motion: FaceMotion): MotionPlan {
  const {period: p, amount: a} = MOTION[motion];
  switch (motion) {
    case 'glance':
      return {
        loop: true,
        steps: [
          rest(p * 0.36),
          to(420, {mx: -a * 1.8}),
          rest(p * 0.16),
          to(440, {mx: 0}),
          rest(p * 0.28),
          to(520, {mx: a * 0.4, my: -a * 0.35}),
          to(520, {mx: 0, my: 0}),
        ],
      };
    // Thinking: calm, unhurried pondering gaze shift with a micro head-tilt and whisper-soft breath.
    case 'breathe':
      return {
        loop: true,
        steps: [
          to(p * 0.24, {mx: a, my: -a * 0.35, mt: 2.2, ms: 0.022}),
          rest(p * 0.14),
          to(p * 0.28, {mx: -a * 0.85, my: -a * 0.15, mt: -1.8, ms: 0}),
          rest(p * 0.14),
          to(p * 0.2, {mx: 0, my: 0, mt: 0, ms: 0}),
          rest(p * 0.1),
        ],
      };
    case 'pulse':
      return {
        loop: true,
        steps: [
          to(p * 0.35, {ms: -a, my: -0.8}),
          to(p * 0.35, {ms: 0, my: 0}),
          rest(p * 0.3),
        ],
      };
    // Reading: smooth, calm eye tracking across a line and cleanly back to centre.
    case 'scan':
      return {
        loop: true,
        steps: [
          to(p * 0.2, {mx: -a}),
          to(p * 0.46, {mx: a}),
          rest(p * 0.12),
          to(p * 0.22, {mx: 0}),
        ],
      };
    case 'nod':
      return {
        loop: true,
        steps: [
          to(p * 0.32, {my: a}),
          to(p * 0.32, {my: 0}),
          rest(p * 0.36),
        ],
      };
    // Phone: gentle unhurried glance down and slightly aside, without cartoonish bounce.
    case 'hop':
      return {
        loop: true,
        steps: [
          to(p * 0.22, {my: -a * 0.6}),
          to(p * 0.24, {my: 0}),
          rest(p * 0.16),
          to(p * 0.18, {mx: a * 0.9}),
          rest(p * 0.2),
          to(p * 0.2, {mx: 0}),
        ],
      };
    case 'sweep':
      return {
        loop: true,
        steps: [
          to(p * 0.26, {mx: -a}),
          rest(p * 0.12),
          to(p * 0.32, {mx: a}),
          rest(p * 0.12),
          to(p * 0.18, {mx: 0}),
        ],
      };
    case 'drift':
      return {
        loop: true,
        steps: [
          to(p / 4, {mx: a, my: -a * 0.45}),
          to(p / 4, {mx: 0, my: 0}),
          to(p / 4, {mx: -a * 0.6, my: a * 0.3}),
          to(p / 4, {mx: 0, my: 0}),
        ],
      };
    // Noticing: one quick look toward the new thing and back, then still.
    case 'dart':
      return {
        loop: false,
        steps: [
          to(p * 0.5, {mx: a, easing: 'outQuad'}),
          rest(180),
          to(p * 1.4, {mx: 0}),
        ],
      };
    // Happy: two small gentle lifts, then a held smile.
    case 'bob':
      return {
        loop: false,
        steps: [
          to(p * 0.25, {my: -a}),
          to(p * 0.25, {my: 0}),
          to(p * 0.25, {my: -a * 0.6}),
          to(p * 0.25, {my: 0}),
        ],
      };
    case 'wobble':
      return {
        loop: true,
        steps: [
          to(p * 0.28, {mt: -a}),
          to(p * 0.38, {mt: a}),
          to(p * 0.34, {mt: 0}),
          rest(1800),
        ],
      };
  }
}

/**
 * Centres an 80×80 face rig inside a [containerSize]×[containerSize] box so `transform: [{scale}]`
 * scales cleanly around the default centre origin without relying on `transformOrigin: 'top left'`.
 */
export function scaledRigLayout(containerSize: number): {offset: number; scale: number} {
  return {offset: (containerSize - FACE_SIZE) / 2, scale: containerSize / FACE_SIZE};
}

/** The transition between two expressions: a soft, well-damped spring, never a jump or rubbery overshoot. */
export const POSE_SPRING = {damping: 20, stiffness: 170, mass: 1} as const;
/** Natural blinks: one every 2.6–6 s, sometimes a double; 70 ms closing, 120 ms opening. */
export const BLINK = {minGap: 2600, maxGap: 6000, close: 70, open: 120, closed: 0.1, double: 0.18} as const;

/** The next blink's wait (ms) from a uniform [random] in 0–1, so tests can pin it. */
export function blinkGap(random: number): number {
  const r = Math.min(1, Math.max(0, random));
  return Math.round(BLINK.minGap + r * (BLINK.maxGap - BLINK.minGap));
}

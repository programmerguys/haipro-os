/**
 * The geometry of Taku Bot's twelve expressions (TakuBotAvatar), on the 80 dp face of Figma 1725:3040:
 * two 10 × 24 dp ink capsules, 8 dp apart. Nothing is added to the drawing; every expression is
 * the same two eyes moved, opened, lidded and tilted:
 *
 * - `gaze`: where the pair looks, as an offset from the face's centre (dp);
 * - `open`: each eye's height against its resting 24 dp (blinks dip to ~0.1);
 * - `lidTop` / `lidBottom`: how far a face-coloured lid covers the eye from above / below (0–1). A
 *   lower lid with an arched top turns the eye into a crescent: the smile of `happy`, the slight
 *   confidence of `computer`;
 * - `scale`, `tilt`: the pair as a whole (breathing, a puzzled head tilt in degrees);
 * - `motion`: the small loop that keeps the expression alive (see TakuBotAvatar), `blink`: whether
 *   it blinks on its own now and then.
 *
 * Pure data, for tests and for the gallery.
 */
import type {AvatarExpression} from './avatarExpression.ts';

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

const eye = (open = 1, lidTop = 0, lidBottom = 0): EyePose => ({open, lidTop, lidBottom});
const both = (e: EyePose) => ({left: e, right: e});

/** The original 0-1 gaze (1725:2952): up and right, toward where the chat badge would be. */
export const LOOKING_UP = {x: 11, y: -8};

export const FACE_POSES: Record<AvatarExpression, FacePose> = {
  // Waiting: the familiar upward glance, a blink now and then, an occasional look around.
  idle: {gaze: LOOKING_UP, scale: 1, tilt: 0, ...both(eye()), motion: 'glance', blink: true},
  // Thinking: eyes lifted, a slow breath.
  thinking: {gaze: {x: 3, y: -11}, scale: 1, tilt: 0, ...both(eye(1, 0.08)), motion: 'breathe', blink: true},
  // Reading: level, lids a touch lower, scanning line by line.
  reading: {gaze: {x: 0, y: 2}, scale: 1, tilt: 0, ...both(eye(1, 0.18)), motion: 'scan', blink: true},
  // Writing: down at the work as 0-0 looks (1725:3040), narrowed, nodding to its own rhythm.
  writing: {gaze: {x: -10, y: 2}, scale: 1, tilt: 0, ...both(eye(1, 0.28, 0.08)), motion: 'nod', blink: true},
  // Running a command: straight ahead, focused from both lids, a steady pulse.
  running: {gaze: {x: 0, y: 0}, scale: 0.97, tilt: 0, ...both(eye(0.94, 0.2, 0.16)), motion: 'pulse', blink: false},
  // Using the phone: looking down at the screen in hand, light little hops.
  phone: {gaze: {x: -2, y: 8}, scale: 1, tilt: 0, ...both(eye(0.96, 0.1)), motion: 'hop', blink: true},
  // Working the computer: up and to the right, a confident lift from below.
  computer: {gaze: {x: 10, y: -6}, scale: 1, tilt: 0, ...both(eye(1, 0, 0.26)), motion: 'drift', blink: true},
  // Searching: opened wide, sweeping side to side.
  searching: {gaze: {x: 0, y: -2}, scale: 1.02, tilt: 0, ...both(eye(1.08)), motion: 'sweep', blink: false},
  // Recalling: up and to the left, where memories are, drifting slowly.
  recalling: {gaze: {x: -10, y: -10}, scale: 1, tilt: 0, ...both(eye(1, 0.12)), motion: 'drift', blink: true},
  // Noticing: a bright open look and a quick glance toward the new thing.
  noticing: {gaze: {x: 7, y: -4}, scale: 1.04, tilt: 0, ...both(eye(1.14)), motion: 'dart', blink: false},
  // Happy: crescent smiling eyes, a little lift.
  happy: {gaze: {x: 0, y: -3}, scale: 1.04, tilt: 0, ...both(eye(0.92, 0, 0.56)), motion: 'bob', blink: false},
  // Confused: one brow up, one eye narrowed, head tilted with a small shake.
  confused: {gaze: {x: 2, y: -3}, scale: 1, tilt: -6, left: eye(1.06), right: eye(0.72, 0.3), motion: 'wobble', blink: false},
};

/** Durations for the expression's own loop (ms), and its amplitude in dp / degrees / scale. */
export const MOTION: Record<FaceMotion, {period: number; amount: number}> = {
  glance: {period: 5200, amount: 4},
  breathe: {period: 2600, amount: 0.035},
  scan: {period: 1400, amount: 7},
  nod: {period: 700, amount: 1.6},
  pulse: {period: 1200, amount: 0.035},
  hop: {period: 900, amount: 2.5},
  sweep: {period: 1800, amount: 10},
  drift: {period: 3600, amount: 2.5},
  dart: {period: 260, amount: 5},
  bob: {period: 900, amount: 1.5},
  wobble: {period: 520, amount: 3},
};

/** The transition between two expressions: a soft spring, never a jump. */
export const POSE_SPRING = {damping: 16, stiffness: 170, mass: 1} as const;
/** Natural blinks: one every 2.6–6 s, sometimes a double; 70 ms closing, 120 ms opening. */
export const BLINK = {minGap: 2600, maxGap: 6000, close: 70, open: 120, closed: 0.1, double: 0.18} as const;

/** The next blink's wait (ms) from a uniform [random] in 0–1, so tests can pin it. */
export function blinkGap(random: number): number {
  const r = Math.min(1, Math.max(0, random));
  return Math.round(BLINK.minGap + r * (BLINK.maxGap - BLINK.minGap));
}

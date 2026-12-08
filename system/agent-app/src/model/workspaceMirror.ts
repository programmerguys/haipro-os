import type {ManagedWorkspace, WorkspaceLease} from './workspaces';

export const MIRROR_TAP_MAX_DISTANCE_PX = 18;
export const MIRROR_TAP_MAX_DURATION_MS = 500;
export const MIRROR_SWIPE_MIN_DURATION_MS = 150;
export const MIRROR_SWIPE_MAX_DURATION_MS = 1200;
export const ANDROID_KEYCODE_BACK = 4;

export interface MirrorPoint {
  x: number;
  y: number;
}

export interface MirrorSize {
  width: number;
  height: number;
}

export type MirrorTapInput = {type: 'tap'; x: number; y: number};
export type MirrorSwipeInput = {
  type: 'swipe';
  fromX: number;
  fromY: number;
  toX: number;
  toY: number;
  durationMs: number;
};
export type MirrorKeyInput = {type: 'key'; keyCode: number};
export type MirrorInputCommand = MirrorTapInput | MirrorSwipeInput | MirrorKeyInput;

export type MirrorFrameState = 'connecting' | 'connected' | 'interrupted';

/** High-level control state shown in the in-app mirror header and driving the bottom bar. */
export type MirrorControlState = 'running' | 'takeover' | 'paused';

/**
 * Minimal lease + metadata needed to open the in-app mirror modal from either
 * `/workspaces` (`ManagedWorkspace`) or a chat `WorkspaceCard` (`WorkspaceView`).
 */
export interface MirrorTarget extends WorkspaceLease {
  allocationId?: string;
  packageName?: string;
  appLabel?: string;
  taskTitle?: string;
  label?: string;
  status?: string;
  controlOwner?: string;
  controlRevision?: number;
  stopping?: boolean;
  resumeRequired?: boolean;
  admitted?: boolean;
}

/**
 * Maps a touch coordinate in the `FIT_CENTER` mirror view to real background-screen pixel coordinates.
 * Returns `null` if the touch lands in the letterbox/pillarbox margin or if dimensions are invalid.
 */
export function mapMirrorTouchToFrame(
  view: MirrorSize,
  frame: MirrorSize,
  touch: MirrorPoint,
): MirrorPoint | null {
  if (
    !Number.isFinite(view.width) || !Number.isFinite(view.height)
    || !Number.isFinite(frame.width) || !Number.isFinite(frame.height)
    || !Number.isFinite(touch.x) || !Number.isFinite(touch.y)
    || view.width <= 0 || view.height <= 0 || frame.width <= 0 || frame.height <= 0
  ) {
    return null;
  }
  const scale = Math.min(view.width / frame.width, view.height / frame.height);
  if (scale <= 0) return null;
  const left = (view.width - frame.width * scale) / 2;
  const top = (view.height - frame.height * scale) / 2;
  const x = (touch.x - left) / scale;
  const y = (touch.y - top) / scale;
  if (x < 0 || y < 0 || x >= frame.width || y >= frame.height) return null;
  return {x, y};
}

/**
 * Classifies a down→up gesture in frame pixel coordinates as either a `tap` or `swipe`,
 * using the same thresholds as `MirrorActivity.kt` and `WorkspaceMirrorView.kt`.
 */
export function classifyMirrorGesture(
  down: MirrorPoint,
  up: MirrorPoint,
  durationMs: number,
): MirrorTapInput | MirrorSwipeInput {
  const safeDuration = Number.isFinite(durationMs) ? Math.max(0, durationMs) : 0;
  const distance = Math.hypot(up.x - down.x, up.y - down.y);
  if (distance < MIRROR_TAP_MAX_DISTANCE_PX && safeDuration < MIRROR_TAP_MAX_DURATION_MS) {
    return {
      type: 'tap',
      x: Math.round(up.x),
      y: Math.round(up.y),
    };
  }
  return {
    type: 'swipe',
    fromX: Math.round(down.x),
    fromY: Math.round(down.y),
    toX: Math.round(up.x),
    toY: Math.round(up.y),
    durationMs: Math.round(Math.max(MIRROR_SWIPE_MIN_DURATION_MS, Math.min(MIRROR_SWIPE_MAX_DURATION_MS, safeDuration))),
  };
}

/** Parses and validates a native `onMirrorInput` payload before sending to `workspaces/input`. */
export function parseMirrorInputEvent(raw: unknown): MirrorTapInput | MirrorSwipeInput | null {
  if (!raw || typeof raw !== 'object') return null;
  const event = raw as Record<string, unknown>;
  if (event.type === 'tap') {
    const x = Number(event.x);
    const y = Number(event.y);
    if (!Number.isFinite(x) || !Number.isFinite(y)) return null;
    return {type: 'tap', x: Math.round(x), y: Math.round(y)};
  }
  if (event.type === 'swipe') {
    const fromX = Number(event.fromX);
    const fromY = Number(event.fromY);
    const toX = Number(event.toX);
    const toY = Number(event.toY);
    const durationMs = Number(event.durationMs);
    if (
      !Number.isFinite(fromX) || !Number.isFinite(fromY)
      || !Number.isFinite(toX) || !Number.isFinite(toY)
      || !Number.isFinite(durationMs)
    ) {
      return null;
    }
    return {
      type: 'swipe',
      fromX: Math.round(fromX),
      fromY: Math.round(fromY),
      toX: Math.round(toX),
      toY: Math.round(toY),
      durationMs: Math.round(Math.max(MIRROR_SWIPE_MIN_DURATION_MS, Math.min(MIRROR_SWIPE_MAX_DURATION_MS, durationMs))),
    };
  }
  return null;
}

export function mirrorControlState(screen: Pick<MirrorTarget, 'controlOwner' | 'status' | 'resumeRequired' | 'stopping'> | null | undefined): MirrorControlState {
  if (!screen) return 'running';
  if (screen.controlOwner === 'user') return 'takeover';
  if (
    screen.controlOwner === 'paused'
    || screen.status === 'cleanup_failed'
    || screen.status === 'awaiting_resume'
    || screen.resumeRequired === true
  ) {
    return 'paused';
  }
  return 'running';
}

export function isMirrorInteractive(
  screen: Pick<MirrorTarget, 'controlOwner' | 'controlRevision' | 'stopping'> | null | undefined,
  busy: boolean,
): boolean {
  if (!screen || busy || screen.stopping) return false;
  return screen.controlOwner === 'user' && typeof screen.controlRevision === 'number' && screen.controlRevision >= 0;
}

export function mirrorNeedsReturn(
  screen: Pick<MirrorTarget, 'controlOwner' | 'resumeRequired' | 'status'> | null | undefined,
): boolean {
  if (!screen) return false;
  return screen.controlOwner === 'user'
    || screen.controlOwner === 'paused'
    || screen.resumeRequired === true
    || screen.status === 'awaiting_resume';
}

export function mirrorTitle(screen: Pick<MirrorTarget, 'appLabel' | 'taskTitle' | 'label' | 'packageName'>, fallback: string): string {
  return screen.appLabel || screen.taskTitle || screen.label || screen.packageName || fallback;
}

export function mirrorSubtitle(screen: Pick<MirrorTarget, 'appLabel' | 'taskTitle' | 'label' | 'packageName'>): string {
  const title = screen.appLabel || screen.packageName || '';
  const detail = screen.taskTitle || screen.label || '';
  if (detail && detail !== title) return detail;
  return '';
}

export function mergeMirrorScreen(base: MirrorTarget, live: ManagedWorkspace | undefined): MirrorTarget {
  if (!live) return base;
  return {
    ...base,
    ...live,
  };
}

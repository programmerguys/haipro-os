/**
 * JS half of the L2 hot cut (docs/HOT_RELOAD_EXECUTION_CONTRACT.md, M1.3). Pure logic — no React,
 * React Native or Expo import — so node tests can drive it; src/native/hotCutInstall.ts wires it up.
 *
 * Animation barrier (red line 3): native asks `onHotCutQuiesce {token}` before every cut.
 * - no gesture and nothing animating → answer in the same JS turn (skip, ~0–2 ms);
 * - animations running → stop every tracked animation (RN `Animated` drivers are tracked automatically
 *   by instrumentAnimated; Reanimated shared values / frame callbacks register their own cancel, e.g.
 *   `trackAnimation(() => cancelAnimation(sv))`), wait DRAIN_FRAMES frames so the UI thread has no
 *   callback left that points into this runtime, then answer (drained, 1–2 frames);
 * - a gesture in flight → answer busy; native postpones the cut.
 * Native refuses on its own if no answer arrives, so a stuck or missing participant never cuts blind.
 *
 * State snapshot: one small value per key (draft per session, scroll offset per surface, current
 * session id) in the native mmap store (HotCutStateSnapshot.kt); never a transcript or a big JSON.
 */

export type HotCutNative = {
  hotCutListen?: () => boolean;
  hotCutQuiesced?: (token: number, cancelled: number, frames: number, busy: boolean) => boolean;
  hotCutStatePut?: (key: string, value: string) => boolean;
  hotCutStateGet?: (key: string) => string | null | undefined;
  hotCutStateRemove?: (key: string) => boolean;
  addListener?: (event: string, listener: (event: {token: number}) => void) => {remove: () => void};
};

export const QUIESCE_EVENT = 'onHotCutQuiesce';
/** Frames to wait after cancelling, so frame callbacks scheduled before the cancel have run out. */
export const DRAIN_FRAMES = 2;
/** Mirrors HotCutStateSnapshot.MAX_VALUE_BYTES. */
export const MAX_VALUE_BYTES = 16 * 1024;

type Options = {
  requestFrame?: (callback: () => void) => unknown;
  /**
   * Called in the quiesce turn before a non-busy answer is sent, i.e. before native can reload this
   * runtime. Participants that own something native must keep across the reload arm it here (the voice
   * hold, src/native/voiceHotCut.ts). Never called for a busy answer.
   */
  prepare?: (token: number) => void;
  /** Called when native turned the non-busy answer down (too late, superseded): no reload follows. */
  abort?: (token: number) => void;
};

export function createHotCutParticipant(native: HotCutNative | null | undefined, options: Options = {}) {
  const requestFrame = options.requestFrame ?? ((callback: () => void) => requestAnimationFrame(callback));
  const {prepare, abort} = options;
  const animations = new Set<{cancel: () => void}>();
  let gestures = 0;

  function answer(token: number, cancelled: number, frames: number, busy: boolean) {
    let accepted: boolean | undefined;
    try { accepted = native?.hotCutQuiesced?.(token, cancelled, frames, busy); } catch { accepted = false; }
    if (!busy && accepted === false) { try { abort?.(token); } catch {} }
  }
  function ready(token: number) {
    try { prepare?.(token); } catch {}
  }

  return {
    /** Tracks one running animation until the returned function is called (it ended on its own). */
    trackAnimation(cancel: () => void): () => void {
      const handle = {cancel};
      animations.add(handle);
      return () => { animations.delete(handle); };
    },
    /** Marks a gesture in flight until the returned function is called. */
    beginGesture(): () => void {
      gestures += 1;
      let ended = false;
      return () => {
        if (ended) return;
        ended = true;
        gestures -= 1;
      };
    },
    get activeAnimations() { return animations.size; },
    get activeGestures() { return gestures; },
    onQuiesce(token: number) {
      if (gestures > 0) return answer(token, 0, 0, true);
      ready(token);
      if (animations.size === 0) return answer(token, 0, 0, false);
      const running = [...animations];
      animations.clear();
      let cancelled = 0;
      for (const handle of running) {
        try { handle.cancel(); cancelled += 1; } catch {}
      }
      let frames = 0;
      const tick = () => {
        frames += 1;
        if (frames >= DRAIN_FRAMES) answer(token, cancelled, frames, false);
        else requestFrame(tick);
      };
      requestFrame(tick);
    },
    /** Subscribes to native's quiesce requests; returns the unsubscribe function. */
    listen(): () => void {
      if (typeof native?.addListener !== 'function' || typeof native.hotCutListen !== 'function') return () => {};
      const subscription = native.addListener(QUIESCE_EVENT, (event) => this.onQuiesce(Number(event?.token)));
      try { native.hotCutListen(); } catch {}
      return () => subscription.remove();
    },
  };
}

export type HotCutParticipant = ReturnType<typeof createHotCutParticipant>;

type AnimationLike = {start?: (callback?: (result: unknown) => void) => void; stop?: () => void};
type AnimatedLike = Record<string, unknown>;
const INSTRUMENTED = '__haiproHotCut';

/**
 * Wraps React Native's Animated drivers (`timing`, `spring`, `decay`, `loop`) so every started
 * animation is tracked from `start()` until its end callback, and can be stopped by the barrier.
 * Composites (`sequence`, `parallel`, …) start their children through the wrapped drivers, so stopping
 * the leaves stops them too. Idempotent; returns false when already instrumented.
 */
export function instrumentAnimated(Animated: AnimatedLike, participant: HotCutParticipant): boolean {
  if (Animated[INSTRUMENTED]) return false;
  for (const name of ['timing', 'spring', 'decay', 'loop']) {
    const original = Animated[name];
    if (typeof original !== 'function') continue;
    Animated[name] = function instrumented(this: unknown, ...args: unknown[]) {
      const animation = (original as (...a: unknown[]) => AnimationLike).apply(this, args);
      if (!animation || typeof animation.start !== 'function') return animation;
      const start = animation.start;
      animation.start = function trackedStart(this: unknown, callback?: (result: unknown) => void) {
        const untrack = participant.trackAnimation(() => animation.stop?.());
        return start.call(this, (result: unknown) => {
          untrack();
          callback?.(result);
        });
      };
      return animation;
    };
  }
  Object.defineProperty(Animated, INSTRUMENTED, {value: true});
  return true;
}

function utf8Length(text: string): number {
  let bytes = 0;
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if (code < 0x80) bytes += 1;
    else if (code < 0x800) bytes += 2;
    else if (code >= 0xd800 && code < 0xdc00) { bytes += 4; i += 1; } else bytes += 3;
  }
  return bytes;
}

/** Key schema shared with HotCutStateSnapshot.kt. */
export const stateKeys = {
  draft: (sessionId: string) => `draft/${sessionId}`,
  scroll: (surfaceId: string) => `scroll/${surfaceId}`,
  currentSession: 'session/current',
};

/**
 * Fine-grained snapshot client. Every call is a no-op returning false/null while hot bundles are off
 * (native has no store) or when a value is over MAX_VALUE_BYTES — a long draft is skipped rather than
 * turning one keystroke into a large write.
 */
export function createStateSnapshot(native: HotCutNative | null | undefined) {
  const put = (key: string, value: string): boolean => {
    if (typeof native?.hotCutStatePut !== 'function' || utf8Length(value) > MAX_VALUE_BYTES) return false;
    try { return native.hotCutStatePut(key, value) === true; } catch { return false; }
  };
  const get = (key: string): string | null => {
    if (typeof native?.hotCutStateGet !== 'function') return null;
    try { return native.hotCutStateGet(key) ?? null; } catch { return null; }
  };
  const remove = (key: string) => { try { native?.hotCutStateRemove?.(key); } catch {} };
  return {
    saveDraft: (sessionId: string, text: string) => (text ? put(stateKeys.draft(sessionId), text) : (remove(stateKeys.draft(sessionId)), true)),
    restoreDraft: (sessionId: string) => get(stateKeys.draft(sessionId)),
    saveScroll: (surfaceId: string, offset: number) => Number.isFinite(offset) && put(stateKeys.scroll(surfaceId), String(Math.round(offset * 10) / 10)),
    restoreScroll: (surfaceId: string) => {
      const value = get(stateKeys.scroll(surfaceId));
      const offset = value === null ? NaN : Number(value);
      return Number.isFinite(offset) ? offset : null;
    },
    saveCurrentSession: (sessionId: string) => put(stateKeys.currentSession, sessionId),
    restoreCurrentSession: () => get(stateKeys.currentSession),
  };
}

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
 * - a gesture in flight → answer busy; native postpones the cut. A gesture or a new animation that
 *   starts during the drain also turns the answer into busy (red line 3 holds until the answer);
 * - `prepare` (e.g. the AudioIoShim voice hold) runs only right before a non-busy answer;
 * - a request that reaches JS after its `deadline` (native already refused on timeout) cancels
 *   nothing: the user's animations are not killed for a cut that will not happen.
 * Native refuses on its own if no answer arrives, so a stuck or missing participant never cuts blind.
 *
 * State snapshot: one small value per key (draft per session, scroll offset per surface, current
 * session id) in the native mmap store (HotCutStateSnapshot.kt); never a transcript or a big JSON.
 */

export type HotCutNative = {
  hotCutListen?: () => boolean;
  hotCutInputBusy?: (active: boolean) => boolean;
  hotCutQuiesced?: (token: number, cancelled: number, frames: number, busy: boolean) => boolean;
  hotCutStatePut?: (key: string, value: string) => boolean;
  hotCutStateGet?: (key: string) => string | null | undefined;
  hotCutStateRemove?: (key: string) => boolean;
  addListener?: (event: string, listener: (event: {token: number; deadline?: number}) => void) => {remove: () => void};
};

export const QUIESCE_EVENT = 'onHotCutQuiesce';
/** Frames to wait after cancelling, so frame callbacks scheduled before the cancel have run out. */
export const DRAIN_FRAMES = 2;
/** Mirrors HotCutStateSnapshot.MAX_VALUE_BYTES. */
export const MAX_VALUE_BYTES = 16 * 1024;

type Options = {
  requestFrame?: (callback: () => void) => unknown;
  /** Wall clock for the quiesce `deadline` (same clock as native's `System.currentTimeMillis`). */
  now?: () => number;
  /**
   * Called right before a non-busy answer is sent, i.e. before native can reload this runtime — after
   * the deadline check and, when animations were drained, after the drain and its re-check, so it never
   * runs for a request native already gave up on or for an answer that turned busy. Participants that
   * own something native must keep across the reload arm it here (the voice hold,
   * src/native/voiceHotCut.ts). Never called for a busy answer.
   */
  prepare?: (token: number) => void;
  /** Called when native turned the non-busy answer down (too late, superseded): no reload follows. */
  abort?: (token: number) => void;
};

export function createHotCutParticipant(native: HotCutNative | null | undefined, options: Options = {}) {
  const requestFrame = options.requestFrame ?? ((callback: () => void) => requestAnimationFrame(callback));
  const now = options.now ?? (() => Date.now());
  const {prepare, abort} = options;
  const animations = new Set<{cancel: () => void}>();
  const holds = {gesture: 0, editor: 0, command: 0};
  const listeners = new Set<() => void>();
  const busy = () => holds.gesture + holds.editor + holds.command > 0;
  const notifySafety = () => {
    try { native?.hotCutInputBusy?.(busy()); } catch { /* older APK: the JS barrier still checks the holds */ }
    for (const fn of listeners) { try { fn(); } catch { /* independent regions */ } }
  };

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
    beginGesture(kind: keyof typeof holds = 'gesture'): () => void {
      holds[kind]++;
      notifySafety();
      let ended = false;
      return () => {
        if (ended) return;
        ended = true;
        holds[kind]--;
        notifySafety();
      };
    },
    get activeAnimations() { return animations.size; },
    get activeGestures() { return holds.gesture; },
    /** Never shift a pressed target. Unrelated regions may still update while text is composed. */
    canSwap(target: 'region' | 'editor' | 'runtime') { return target === 'region' ? holds.gesture === 0 : !busy(); },
    subscribeSafety(fn: () => void) {
      listeners.add(fn);
      return () => { listeners.delete(fn); };
    },
    /**
     * [deadline] is native's wall-clock refusal time (`System.currentTimeMillis`, same clock as
     * `Date.now()`); past it the barrier has already given up, so nothing is cancelled.
     */
    onQuiesce(token: number, deadline?: number) {
      if (typeof deadline === 'number' && Number.isFinite(deadline) && now() > deadline) return answer(token, 0, 0, true);
      if (busy()) return answer(token, 0, 0, true);
      if (animations.size === 0) {
        ready(token);
        return answer(token, 0, 0, false);
      }
      const running = [...animations];
      animations.clear();
      let cancelled = 0;
      for (const handle of running) {
        try { handle.cancel(); cancelled += 1; } catch {}
      }
      let frames = 0;
      const tick = () => {
        frames += 1;
        if (frames < DRAIN_FRAMES) return void requestFrame(tick);
        // Red line 3 holds until the answer: a gesture or an animation that started during the drain
        // makes this moment unsafe after all. Those new animations are left running; native postpones,
        // and nothing was armed for a reload that will not come (prepare runs only when it is clear).
        const blocked = busy() || animations.size > 0 || (typeof deadline === 'number' && now() > deadline);
        if (!blocked) ready(token);
        answer(token, cancelled, frames, blocked);
      };
      requestFrame(tick);
    },
    /** Subscribes to native's quiesce requests; returns the unsubscribe function. */
    listen(): () => void {
      if (typeof native?.addListener !== 'function' || typeof native.hotCutListen !== 'function') return () => {};
      const subscription = native.addListener(QUIESCE_EVENT, (event) => {
        const deadline = event?.deadline === undefined ? undefined : Number(event.deadline);
        this.onQuiesce(Number(event?.token), deadline);
      });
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
        try {
          return start.call(this, (result: unknown) => {
            untrack();
            callback?.(result);
          });
        } catch (error) {
          // A start() that throws never calls back: untrack now or the barrier sees it forever.
          untrack();
          throw error;
        }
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

const DRAFT_MARK = '\u0001';
const DRAFT_STAMP = /^\u0001(\d+)\u0001/;

/** Stored form of a draft: `\u0001<savedAt ms>\u0001<text>` (the stamp is a generation, see below). */
export function encodeDraft(text: string, savedAt: number): string {
  return `${DRAFT_MARK}${Math.max(0, Math.floor(savedAt))}${DRAFT_MARK}${text}`;
}

/** `{text, savedAt}` of a stored draft; a value without a stamp (older writer) has savedAt null. */
export function decodeDraft(value: string): {text: string; savedAt: number | null} {
  const match = DRAFT_STAMP.exec(value);
  return match ? {text: value.slice(match[0].length), savedAt: Number(match[1])} : {text: value, savedAt: null};
}

/**
 * Fine-grained snapshot client. Every call is a no-op returning false/null while hot bundles are off
 * (native has no store) or when a value is over MAX_VALUE_BYTES — a long draft is skipped rather than
 * turning one keystroke into a large write.
 *
 * Drafts carry a strictly increasing save stamp. A draft that grows past the limit removes the stored
 * one (otherwise the last short version would come back after a reload, silently losing everything typed
 * since), and `restoreDraft(id, {notBefore})` refuses a stored draft older than what the caller already
 * knows — so a stale value that survived a failed remove can never be resurrected over newer text.
 *
 * Any other value over the limit (a scroll position) is not written either, and its older value is
 * removed for the same reason.
 */
export function createStateSnapshot(native: HotCutNative | null | undefined, options: {now?: () => number} = {}) {
  const now = options.now ?? (() => Date.now());
  let lastStamp = 0;
  const stamp = () => (lastStamp = Math.max(lastStamp + 1, now()));
  const put = (key: string, value: string): boolean => {
    if (typeof native?.hotCutStatePut !== 'function') return false;
    if (utf8Length(value) > MAX_VALUE_BYTES) { remove(key); return false; }
    try { return native.hotCutStatePut(key, value) === true; } catch { return false; }
  };
  const get = (key: string): string | null => {
    if (typeof native?.hotCutStateGet !== 'function') return null;
    try { return native.hotCutStateGet(key) ?? null; } catch { return null; }
  };
  const remove = (key: string) => { try { native?.hotCutStateRemove?.(key); } catch {} };
  return {
    saveDraft: (sessionId: string, text: string): boolean => {
      const key = stateKeys.draft(sessionId);
      if (!text) return (remove(key), true);
      const value = encodeDraft(text, stamp());
      if (utf8Length(value) > MAX_VALUE_BYTES) return (remove(key), false);
      return put(key, value);
    },
    restoreDraft: (sessionId: string, {notBefore}: {notBefore?: number} = {}): string | null => {
      const value = get(stateKeys.draft(sessionId));
      if (value === null) return null;
      const {text, savedAt} = decodeDraft(value);
      if (notBefore !== undefined && (savedAt === null || savedAt < notBefore)) return null;
      return text;
    },
    /** When the stored draft of [sessionId] was saved (ms), or null. */
    draftSavedAt: (sessionId: string): number | null => {
      const value = get(stateKeys.draft(sessionId));
      return value === null ? null : decodeDraft(value).savedAt;
    },
    saveScroll: (surfaceId: string, offset: number) => Number.isFinite(offset) && put(stateKeys.scroll(surfaceId), String(Math.round(offset * 10) / 10)),
    restoreScroll: (surfaceId: string) => {
      const value = get(stateKeys.scroll(surfaceId));
      const offset = value === null ? NaN : Number(value);
      return Number.isFinite(offset) ? offset : null;
    },
    saveCurrentSession: (sessionId: string) => put(stateKeys.currentSession, sessionId),
    restoreCurrentSession: () => get(stateKeys.currentSession),
    /** A structured scroll position (anchor row + offset) as one small JSON value under `scroll/<surface>`. */
    savePosition: (surfaceId: string, position: unknown) => {
      let json: string;
      try { json = JSON.stringify(position); } catch { return false; }
      return typeof json === 'string' && put(stateKeys.scroll(surfaceId), json);
    },
    restorePosition: (surfaceId: string): unknown => {
      const value = get(stateKeys.scroll(surfaceId));
      if (value === null) return null;
      try { return JSON.parse(value); } catch { return null; }
    },
  };
}

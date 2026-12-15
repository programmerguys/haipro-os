import {useCallback, useEffect, useRef, useState} from 'react';
import {requireOptionalNativeModule} from 'expo';

type Caption = {text: string; final: boolean};
export type LiveTalkState = {
  sessionId: string;
  sequence: number;
  generation: number;
  threadId: string | null;
  lifecycle: 'connecting' | 'active' | 'disconnected' | 'closed' | 'failed';
  provider: string | null;
  muted: boolean;
  capturing: boolean;
  speech: boolean;
  playback: {state: 'speaking' | 'stopped' | 'interrupted'; responseId: string | null};
  input: (Caption & {itemId: string}) | null;
  output: (Caption & {responseId: string; source: 'generated'}) | null;
  levels: number[];
  task: {requestId: string | null; taskId: string | null; turnId: string | null; state: string; version: number; error: string | null} | null;
  error: string | null;
  /** The provider's own words for `error` (WebSocket close code/reason, HTTP status, network cause); never a key. */
  errorDetail?: string | null;
  /** The setup target that fixes `error`: `fal` for a fal key, `gemini` for a Gemini Live key in Taku Audio. */
  setup?: 'fal' | 'gemini' | null;
};

/** What Live Talk looks at: the camera, the screen (≤1 fps), or nothing (voice only). */
export type VisionMode = 'off' | 'camera' | 'screen';
export type CameraFacing = 'front' | 'back';
export type LiveProvider = 'gemini-live' | 'fal-grok';
export const LIVE_PROVIDERS: readonly LiveProvider[] = ['gemini-live', 'fal-grok'];
export const DEFAULT_LIVE_PROVIDER: LiveProvider = 'gemini-live';
/** A call opened from the chat's call button looks through the back camera first (Doubao-style). */
export const DEFAULT_CALL_VISION: {mode: VisionMode; facing: CameraFacing} = {mode: 'camera', facing: 'back'};

export type LiveVisionState = {
  mode: VisionMode;
  facing: CameraFacing;
  sessionId: string | null;
  frames: number;
  dropped: number;
  error: string | null;
  /** Whether the Live Talk session accepts frames (false on an assistant without vision). */
  transport: boolean;
  /** The assistant's answer to `assistant/live-set-vision`; `unsupported` on older assistants. */
  backend?: 'ok' | 'unsupported' | 'failed';
  /** False when this build has no native vision (an older APK under a newer bundle). */
  supported: boolean;
};
export type LiveProviderState = {provider: LiveProvider; source: 'assistant' | 'audio' | 'default'};

export const OFF_VISION: LiveVisionState = {
  mode: 'off', facing: 'back', sessionId: null, frames: 0, dropped: 0, error: null, transport: false, supported: true,
};

/** The engine badge shown in the call sheet; null until the engine has answered. */
export function engineLabel(provider: string | null | undefined): string | null {
  if (provider === 'gemini-live') return 'Gemini Live 4';
  if (provider === 'fal-grok') return 'FAL AI';
  return null;
}

export function isLiveProvider(value: unknown): value is LiveProvider {
  return typeof value === 'string' && (LIVE_PROVIDERS as readonly string[]).includes(value);
}

export function otherFacing(facing: CameraFacing): CameraFacing {
  return facing === 'back' ? 'front' : 'back';
}

/**
 * The single mode control's cycle: camera → screen → voice only → camera. One button keeps the
 * sheet to four controls (mute, flip, mode, hang up); the menu next to it names each mode.
 */
export function nextVisionMode(mode: VisionMode): VisionMode {
  return mode === 'camera' ? 'screen' : mode === 'screen' ? 'off' : 'camera';
}

/** Task states after which a call-dispatched task no longer needs the call's attention. */
const SETTLED_TASK = new Set(['completed', 'failed', 'cancelled', 'notSent', 'needs_user', 'blocked', 'unverified']);
/** The light pill for a task the call dispatched: busy while it runs, settled once it is done. */
export function taskHint(task: LiveTalkState['task']): {state: string; busy: boolean} | null {
  if (!task?.state) return null;
  return {state: task.state, busy: !SETTLED_TASK.has(task.state)};
}

function parseVision(json: string | null | undefined, supported = true): LiveVisionState {
  try {
    const raw = JSON.parse(json || '{}');
    const mode: VisionMode = raw.mode === 'camera' || raw.mode === 'screen' ? raw.mode : 'off';
    return {
      mode, facing: raw.facing === 'front' ? 'front' : 'back', sessionId: typeof raw.sessionId === 'string' ? raw.sessionId : null,
      frames: Number(raw.frames) || 0, dropped: Number(raw.dropped) || 0, error: typeof raw.error === 'string' ? raw.error : null,
      transport: raw.transport === true, supported,
      ...(raw.backend === 'ok' || raw.backend === 'unsupported' || raw.backend === 'failed' ? {backend: raw.backend} : {}),
    };
  } catch {
    return {...OFF_VISION, supported};
  }
}

function parseProvider(json: string | null | undefined): LiveProviderState {
  try {
    const raw = JSON.parse(json || '{}');
    const source = raw.source === 'assistant' || raw.source === 'audio' ? raw.source : 'default';
    return {provider: isLiveProvider(raw.provider) ? raw.provider : DEFAULT_LIVE_PROVIDER, source};
  } catch {
    return {provider: DEFAULT_LIVE_PROVIDER, source: 'default'};
  }
}

type Snapshot = {liveTalk: LiveTalkState | null};
type Bridge = {
  liveState(): Promise<string>;
  liveAction(method: string, params: string): Promise<string>;
  addListener(event: 'onLiveTalk' | 'onLiveVision', listener: (event: {json: string}) => void): {remove(): void};
  setVisionMode?(sessionId: string, mode: VisionMode, facing: CameraFacing | null): Promise<string>;
  liveVisionState?(): Promise<string>;
  getLiveProvider?(): Promise<string>;
  setLiveProvider?(provider: LiveProvider): Promise<string>;
};
const native = requireOptionalNativeModule<Bridge>('TakuVoice');
/** An older APK under a newer bundle has Live Talk but no native vision. */
const hasVisionNative = () => typeof native?.setVisionMode === 'function';

export type LiveTalkOptions = {
  /** Asks for the camera permission; false keeps the call voice-only. */
  requestCamera?: () => Promise<boolean>;
};

/**
 * Determines whether an incoming Live Talk snapshot should replace [previous].
 * Checks `sessionId` and `generation` alongside `sequence` so a reconnect or new
 * session that resets `sequence` is accepted instead of silently dropping events (CE-09),
 * while stale snapshots from older generations or previous sessions are still rejected.
 */
export function shouldAcceptLiveSnapshot(
  previous: LiveTalkState | null,
  next: LiveTalkState | null | undefined,
  seenSessions?: ReadonlySet<string>,
): next is LiveTalkState {
  if (!next) return false;
  if (!previous) return true;
  const prevGen = typeof previous.generation === 'number' ? previous.generation : 0;
  const nextGen = typeof next.generation === 'number' ? next.generation : 0;
  if (next.sessionId === previous.sessionId) {
    if (nextGen < prevGen) return false;
    if (nextGen > prevGen) return true;
    return next.sequence > previous.sequence;
  }
  if (nextGen < prevGen) return false;
  if (nextGen > prevGen) return true;
  if (seenSessions?.has(next.sessionId)) return false;
  if (next.lifecycle === 'closed' && previous.lifecycle !== 'closed' && next.sequence <= previous.sequence) return false;
  return true;
}

export function useLiveTalk(threadId: string, loading: boolean, selectThread: (id: string) => void, options: LiveTalkOptions = {}) {
  const [state, setState] = useState<LiveTalkState | null>(null);
  const [vision, setVisionState] = useState<LiveVisionState>({...OFF_VISION, supported: hasVisionNative()});
  /** The last vision put on screen, for callbacks that build on it (never read during render). */
  const visionNow = useRef(vision);
  const setVision = useCallback((next: LiveVisionState) => { visionNow.current = next; setVisionState(next); }, []);
  const latest = useRef<LiveTalkState | null>(null);
  const seenSessions = useRef<Set<string>>(new Set());
  const previousThread = useRef(threadId);
  const currentThread = useRef(threadId);
  useEffect(() => { currentThread.current = threadId; }, [threadId]);
  /** Tracks a `live-start` whose caller switched away before the session snapshot arrived. */
  const abandonedStart = useRef<{threadId: string} | null>(null);
  const stopSessionRef = useRef<(sessionId: string) => void>(() => {});
  /** The vision a just-started call should open with, applied once its session id is known. */
  const pendingVision = useRef<{mode: VisionMode; facing: CameraFacing} | null>(null);
  const requestCamera = options.requestCamera;
  const accept = useCallback((snapshot: Snapshot) => {
    const next = snapshot?.liveTalk;
    if (!shouldAcceptLiveSnapshot(latest.current, next, seenSessions.current)) return;
    if (latest.current && latest.current.sessionId !== next.sessionId) {
      seenSessions.current.add(latest.current.sessionId);
    }
    latest.current = next;
    setState(next);
    const abandoned = abandonedStart.current;
    if (
      abandoned &&
      next.lifecycle !== 'closed' &&
      currentThread.current !== abandoned.threadId &&
      currentThread.current !== (next.threadId ?? '') &&
      (!abandoned.threadId || next.threadId === abandoned.threadId || next.threadId === null)
    ) {
      abandonedStart.current = null;
      pendingVision.current = null;
      stopSessionRef.current(next.sessionId);
    }
  }, []);
  const action = useCallback(async (method: string, params: object): Promise<Snapshot | undefined> => {
    if (!native) throw new Error('Live Talk is not available');
    const response = JSON.parse(await native.liveAction(method, JSON.stringify(params)));
    if (!response?.ok) throw Object.assign(new Error(response?.message || 'Live Talk did not respond'), {code: response?.code});
    accept(response.result);
    return response.result as Snapshot | undefined;
  }, [accept]);
  const stopSession = useCallback((sessionId: string) => {
    void action('assistant/live-stop', {sessionId}).catch(() => {});
  }, [action]);
  useEffect(() => { stopSessionRef.current = stopSession; }, [stopSession]);
  useEffect(() => {
    if (!native) return;
    let mounted = true;
    const subscription = native.addListener('onLiveTalk', event => accept(JSON.parse(event.json)));
    void native.liveState().then(json => { if (mounted) accept(JSON.parse(json)); }).catch(() => {});
    return () => { mounted = false; subscription.remove(); };
  }, [accept]);
  useEffect(() => {
    if (!native?.setVisionMode) return;
    let mounted = true;
    const subscription = native.addListener('onLiveVision', event => setVision(parseVision(event.json)));
    void native.liveVisionState?.().then(json => { if (mounted) setVision(parseVision(json)); }).catch(() => {});
    return () => { mounted = false; subscription.remove(); };
  }, [setVision]);
  const open = !!state && state.lifecycle !== 'closed';
  useEffect(() => {
    if (!loading && !threadId && open && state?.threadId) selectThread(state.threadId);
  }, [loading, open, state?.threadId, threadId, selectThread]);
  useEffect(() => {
    const previous = previousThread.current;
    previousThread.current = threadId;
    if (open && previous !== threadId && state && (state.threadId ?? '') === previous) stopSession(state.sessionId);
  }, [threadId, open, state, stopSession]);
  const active = open && (!threadId || state?.threadId === threadId);
  const sessionId = active ? state?.sessionId ?? null : null;

  const applyVision = useCallback(async (session: string, mode: VisionMode, facing: CameraFacing | null): Promise<LiveVisionState> => {
    if (!native?.setVisionMode) {
      const unsupported = {...OFF_VISION, supported: false};
      setVision(unsupported);
      return unsupported;
    }
    if (mode === 'camera' && requestCamera && !(await requestCamera())) {
      const denied = {...OFF_VISION, facing: facing ?? 'back', sessionId: session, error: 'CAMERA_PERMISSION'};
      setVision(denied);
      return denied;
    }
    let next: LiveVisionState;
    try {
      next = parseVision(await native.setVisionMode(session, mode, facing));
    } catch (failure) {
      // Consent refused, call ended, camera busy: keep what runs now and show why the switch failed.
      const code = (failure as {code?: string})?.code ?? 'VISION_UNAVAILABLE';
      const kept = {...visionNow.current, sessionId: visionNow.current.sessionId ?? session, error: code};
      setVision(kept);
      return kept;
    }
    setVision(next);
    return next;
  }, [requestCamera, setVision]);
  useEffect(() => {
    const wanted = pendingVision.current;
    if (!wanted || !sessionId) return;
    pendingVision.current = null;
    void applyVision(sessionId, wanted.mode, wanted.facing).catch(() => {});
  }, [sessionId, applyVision]);

  const start = useCallback(async (initial: {mode: VisionMode; facing: CameraFacing} | null = null) => {
    const startThreadId = threadId;
    abandonedStart.current = null;
    pendingVision.current = initial;
    let result: Snapshot | undefined;
    try {
      result = await action('assistant/live-start', {threadId: startThreadId});
    } catch (error) {
      pendingVision.current = null;
      throw error;
    }
    const session = result?.liveTalk ?? latest.current;
    const switchedAway =
      currentThread.current !== startThreadId &&
      !(startThreadId === '' && session?.threadId && currentThread.current === session.threadId);
    if (switchedAway) {
      pendingVision.current = null;
      if (
        session &&
        session.lifecycle !== 'closed' &&
        (!startThreadId || session.threadId === startThreadId || session.threadId === null)
      ) {
        stopSession(session.sessionId);
      } else {
        abandonedStart.current = {threadId: startThreadId};
      }
      return;
    }
    // A call that was already open answers with its existing session id, which no effect sees change.
    const wanted = pendingVision.current;
    if (wanted && session && session.lifecycle !== 'closed') {
      pendingVision.current = null;
      await applyVision(session.sessionId, wanted.mode, wanted.facing).catch(() => {});
    }
  }, [action, threadId, applyVision, stopSession]);
  const setVisionMode = useCallback((mode: VisionMode, facing?: CameraFacing) => {
    if (!sessionId) return Promise.resolve(vision);
    return applyVision(sessionId, mode, facing ?? vision.facing);
  }, [sessionId, applyVision, vision]);
  // The native side stops the camera and screen with the call; a view of another session is stale.
  const current = sessionId && (vision.sessionId === null || vision.sessionId === sessionId)
    ? vision : {...OFF_VISION, facing: vision.facing, supported: vision.supported};
  return {
    state, active, vision: current,
    start,
    stop: () => { if (active && state) stopSession(state.sessionId); },
    toggleMic: () => state && active
      ? action('assistant/live-set-mic', {sessionId: state.sessionId, muted: !state.muted}) : Promise.resolve(),
    setVisionMode,
    flipCamera: () => setVisionMode('camera', otherFacing(vision.facing)),
  };
}

/** Reads the Live Talk engine choice; `assistant/live-provider` first, Taku Audio's setting on older assistants. */
export async function getLiveProvider(): Promise<LiveProviderState> {
  if (!native?.getLiveProvider) return {provider: DEFAULT_LIVE_PROVIDER, source: 'default'};
  return parseProvider(await native.getLiveProvider());
}

/** Switches the Live Talk engine for the next call (a running call keeps its engine). */
export async function setLiveProvider(provider: LiveProvider): Promise<LiveProviderState> {
  if (!isLiveProvider(provider)) throw new Error(`Unknown Live Talk provider ${String(provider)}`);
  if (!native?.setLiveProvider) throw Object.assign(new Error('This build cannot switch the Live Talk engine'), {code: 'PROVIDER_UNSUPPORTED'});
  return parseProvider(await native.setLiveProvider(provider));
}

/** The settings row's state: the current engine, a pending switch, and the last failure. */
export function useLiveProvider() {
  const [value, setValue] = useState<LiveProviderState | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const mounted = useRef(true);
  const refresh = useCallback(() => getLiveProvider().then(
    next => { if (mounted.current) { setValue(next); setError(null); } },
    failure => { if (mounted.current) setError((failure as {code?: string})?.code ?? 'PROVIDER_UNAVAILABLE'); },
  ), []);
  useEffect(() => {
    mounted.current = true;
    void getLiveProvider().then(
      next => { if (mounted.current) setValue(next); },
      failure => { if (mounted.current) setError((failure as {code?: string})?.code ?? 'PROVIDER_UNAVAILABLE'); },
    );
    return () => { mounted.current = false; };
  }, []);
  const choose = useCallback(async (provider: LiveProvider) => {
    setBusy(true);
    try {
      const next = await setLiveProvider(provider);
      if (mounted.current) { setValue(next); setError(null); }
    } catch (failure) {
      if (mounted.current) setError((failure as {code?: string})?.code ?? 'PROVIDER_UNAVAILABLE');
    } finally {
      if (mounted.current) setBusy(false);
    }
  }, []);
  return {provider: value?.provider ?? null, source: value?.source ?? null, busy, error, choose, refresh};
}

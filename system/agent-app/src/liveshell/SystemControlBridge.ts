/**
 * The live shell's quick settings on the JS side (Wave 2B). Native: `TakuSystemControl`
 * (modules/taku-agent liveshell/control/SystemControlBridgeModule.kt, state machine QuickSwitchboard.kt).
 *
 * Pure: no React or Expo import, so node tests drive it; liveShellNative.ts binds it to the real module. Nothing here
 * throws. A missing module (web, gallery, an older APK) reads as an empty state with `available: false` and every
 * write answers `{ok: false, status: 'unavailable'}`; native answers are decoded defensively, a field that is not
 * what it should be reads as `null` (unknown), never as a guess.
 */
export const QUICK_KEYS = ['wifi', 'bluetooth', 'flashlight', 'dnd', 'airplane'] as const;
export type QuickKey = (typeof QUICK_KEYS)[number];
export const VOLUME_STREAMS = ['media', 'ring'] as const;
export type VolumeStream = (typeof VOLUME_STREAMS)[number];

export type QuickState = {
  available: boolean;
  wifi: boolean | null;
  bluetooth: boolean | null;
  flashlight: boolean | null;
  dnd: boolean | null;
  airplane: boolean | null;
  /** 0–1. */
  brightness: number | null;
  autoBrightness: boolean | null;
  /** 0–1 each. */
  volume: Record<VolumeStream, number | null>;
  battery: {level: number; charging: boolean} | null;
  /** Switches written but not yet shown by the platform; the state above already shows their target. */
  pending: QuickKey[];
  timedOut: QuickKey[];
  /** `<field>:<reason>` for every field native could not read. */
  degraded: string[];
};

export type ToggleStatus = 'applied' | 'pending' | 'needsUser' | 'denied' | 'unsupported' | 'invalid' | 'unavailable';
export type ToggleResult = {
  ok: boolean;
  status: ToggleStatus;
  key: string;
  value?: unknown;
  /** The Settings screen that does it by hand; pass it to `openSettings`. */
  settingsAction?: string | null;
  reason?: string | null;
};

type Subscription = {remove(): void};
export type SystemControlNative = {
  getQuickState?: () => unknown;
  toggle?: (key: string, value: boolean | null) => unknown;
  setBrightness?: (value: number) => unknown;
  setVolume?: (stream: string, value: number) => unknown;
  openSettings?: (action: string) => unknown;
  addListener?: (event: string, listener: (payload: unknown) => void) => Subscription;
};

export type SystemControl = {
  available(): boolean;
  getQuickState(): QuickState;
  /** `value` omitted flips the current value. */
  toggle(key: QuickKey, value?: boolean): ToggleResult;
  setBrightness(value: number): ToggleResult;
  setVolume(stream: VolumeStream, value: number): ToggleResult;
  openSettings(action: string): boolean;
  /** Fires with a full, decoded state whenever something visible changed; returns the unsubscribe. */
  onQuickStateChanged(listener: (state: QuickState) => void): () => void;
};

export const QUICK_STATE_EVENT = 'onQuickStateChanged';
const STATUSES: readonly ToggleStatus[] = ['applied', 'pending', 'needsUser', 'denied', 'unsupported', 'invalid', 'unavailable'];

export const EMPTY_QUICK_STATE: QuickState = Object.freeze({
  available: false, wifi: null, bluetooth: null, flashlight: null, dnd: null, airplane: null,
  brightness: null, autoBrightness: null, volume: Object.freeze({media: null, ring: null}), battery: null,
  pending: [], timedOut: [], degraded: [],
}) as QuickState;

const isRecord = (value: unknown): value is Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value);
const bool = (value: unknown): boolean | null => (typeof value === 'boolean' ? value : null);
const unit = (value: unknown): number | null =>
  typeof value === 'number' && Number.isFinite(value) ? Math.min(1, Math.max(0, value)) : null;
const keys = (value: unknown): QuickKey[] =>
  Array.isArray(value) ? value.filter((k): k is QuickKey => (QUICK_KEYS as readonly unknown[]).includes(k)) : [];
const strings = (value: unknown): string[] => (Array.isArray(value) ? value.filter((s): s is string => typeof s === 'string') : []);

/** Decodes whatever native answered into a QuickState; junk becomes the empty (unknown) state. */
export function decodeQuickState(raw: unknown, available = true): QuickState {
  if (!isRecord(raw)) return {...EMPTY_QUICK_STATE, available};
  const volume = isRecord(raw.volume) ? raw.volume : {};
  const battery = isRecord(raw.battery) && unit(raw.battery.level) !== null && typeof raw.battery.charging === 'boolean'
    ? {level: unit(raw.battery.level) as number, charging: raw.battery.charging}
    : null;
  return {
    available,
    wifi: bool(raw.wifi), bluetooth: bool(raw.bluetooth), flashlight: bool(raw.flashlight), dnd: bool(raw.dnd), airplane: bool(raw.airplane),
    brightness: unit(raw.brightness), autoBrightness: bool(raw.autoBrightness),
    volume: {media: unit(volume.media), ring: unit(volume.ring)},
    battery,
    pending: keys(raw.pending), timedOut: keys(raw.timedOut), degraded: strings(raw.degraded),
  };
}

export function decodeToggleResult(raw: unknown, key: string): ToggleResult {
  if (!isRecord(raw) || !STATUSES.includes(raw.status as ToggleStatus)) {
    return {ok: false, status: 'unsupported', key, reason: 'badAnswer'};
  }
  const status = raw.status as ToggleStatus;
  return {
    ok: status === 'applied' || status === 'pending',
    status,
    key: typeof raw.key === 'string' ? raw.key : key,
    value: raw.value,
    settingsAction: typeof raw.settingsAction === 'string' ? raw.settingsAction : null,
    reason: typeof raw.reason === 'string' ? raw.reason : null,
  };
}

const unavailable = (key: string): ToggleResult => ({ok: false, status: 'unavailable', key});
const invalid = (key: string, reason: string): ToggleResult => ({ok: false, status: 'invalid', key, reason});

export function createSystemControl(native: SystemControlNative | null | undefined): SystemControl {
  const call = <T>(fn: (() => T) | undefined, fallback: T): T => {
    if (!fn) return fallback;
    try { return fn(); } catch { return fallback; }
  };
  return {
    available: () => typeof native?.getQuickState === 'function',
    getQuickState() {
      const get = native?.getQuickState;
      if (typeof get !== 'function') return {...EMPTY_QUICK_STATE};
      return call(() => decodeQuickState(get.call(native)), {...EMPTY_QUICK_STATE, available: true});
    },
    toggle(key, value) {
      if (!(QUICK_KEYS as readonly string[]).includes(key)) return invalid(key, 'unknownKey');
      const fn = native?.toggle;
      if (typeof fn !== 'function') return unavailable(key);
      return call(() => decodeToggleResult(fn.call(native, key, typeof value === 'boolean' ? value : null), key),
        {ok: false, status: 'unsupported', key, reason: 'threw'});
    },
    setBrightness(value) {
      if (!Number.isFinite(value)) return invalid('brightness', 'notFinite');
      const fn = native?.setBrightness;
      if (typeof fn !== 'function') return unavailable('brightness');
      return call(() => decodeToggleResult(fn.call(native, Math.min(1, Math.max(0, value))), 'brightness'),
        {ok: false, status: 'unsupported', key: 'brightness', reason: 'threw'});
    },
    setVolume(stream, value) {
      const key = `volume.${stream}`;
      if (!(VOLUME_STREAMS as readonly string[]).includes(stream)) return invalid(key, 'unknownStream');
      if (!Number.isFinite(value)) return invalid(key, 'notFinite');
      const fn = native?.setVolume;
      if (typeof fn !== 'function') return unavailable(key);
      return call(() => decodeToggleResult(fn.call(native, stream, Math.min(1, Math.max(0, value))), key),
        {ok: false, status: 'unsupported', key, reason: 'threw'});
    },
    openSettings(action) {
      const fn = native?.openSettings;
      if (typeof fn !== 'function' || typeof action !== 'string' || !action) return false;
      return call(() => fn.call(native, action) === true, false);
    },
    onQuickStateChanged(listener) {
      const add = native?.addListener;
      if (typeof add !== 'function') return () => {};
      const subscription = call(() => add.call(native, QUICK_STATE_EVENT, (payload: unknown) => listener(decodeQuickState(payload))), null);
      return () => { try { subscription?.remove(); } catch { /* already gone with the module */ } };
    },
  };
}

/**
 * An in-memory SystemControl for tests, the web gallery and design work: every write applies at once and fires
 * the change listeners, like a phone whose platform never refuses.
 */
export function createMockSystemControl(initial: Partial<QuickState> = {}): SystemControl & {state: QuickState} {
  const listeners = new Set<(state: QuickState) => void>();
  const mock = {
    state: {
      ...EMPTY_QUICK_STATE, available: true, wifi: true, bluetooth: false, flashlight: false, dnd: false, airplane: false,
      brightness: 0.6, autoBrightness: false, volume: {media: 0.5, ring: 0.7}, battery: {level: 0.8, charging: false},
      ...initial,
    } as QuickState,
    available: () => true,
    getQuickState: () => ({...mock.state}),
    toggle(key: QuickKey, value?: boolean): ToggleResult {
      if (!(QUICK_KEYS as readonly string[]).includes(key)) return invalid(key, 'unknownKey');
      const next = typeof value === 'boolean' ? value : !mock.state[key];
      mock.state = {...mock.state, [key]: next};
      emit();
      return {ok: true, status: 'applied', key, value: next};
    },
    setBrightness(value: number): ToggleResult {
      if (!Number.isFinite(value)) return invalid('brightness', 'notFinite');
      mock.state = {...mock.state, brightness: Math.min(1, Math.max(0, value))};
      emit();
      return {ok: true, status: 'applied', key: 'brightness', value: mock.state.brightness};
    },
    setVolume(stream: VolumeStream, value: number): ToggleResult {
      const key = `volume.${stream}`;
      if (!(VOLUME_STREAMS as readonly string[]).includes(stream)) return invalid(key, 'unknownStream');
      if (!Number.isFinite(value)) return invalid(key, 'notFinite');
      mock.state = {...mock.state, volume: {...mock.state.volume, [stream]: Math.min(1, Math.max(0, value))}};
      emit();
      return {ok: true, status: 'applied', key, value: mock.state.volume[stream]};
    },
    openSettings: () => false,
    onQuickStateChanged(listener: (state: QuickState) => void) {
      listeners.add(listener);
      return () => { listeners.delete(listener); };
    },
  };
  const emit = () => { for (const listener of [...listeners]) listener({...mock.state}); };
  return mock;
}

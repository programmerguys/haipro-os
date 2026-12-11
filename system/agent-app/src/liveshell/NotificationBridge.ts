/**
 * The live shell's notification shade on the JS side (Wave 2B). Native: `TakuNotifications`
 * (modules/taku-agent liveshell/notif/: NotificationBridgeCore.kt + LiveNotificationListenerService.kt).
 *
 * Pure: no React or Expo import (liveShellNative.ts binds it). Never throws. Without notification access the
 * snapshot is empty with `permissionGranted: false` (offer `openPermissionSettings()`); without the module
 * (web, gallery, an older APK) it is empty with `available: false`. `onChanged` only says "something changed":
 * re-read `listActive()`.
 */
export type LiveNotification = {
  key: string;
  packageName: string;
  appLabel: string | null;
  title: string | null;
  text: string | null;
  subText: string | null;
  /** ms since the epoch. */
  postTime: number;
  category: string | null;
  channelId: string | null;
  groupKey: string | null;
  groupSummary: boolean;
  ongoing: boolean;
  clearable: boolean;
  openable: boolean;
  replyable: boolean;
  actions: {title: string; replyable: boolean}[];
};

export type NotificationSnapshot = {
  available: boolean;
  permissionGranted: boolean;
  connected: boolean;
  notifications: LiveNotification[];
};

export type NotifCode =
  | 'NOTIF_PERMISSION' | 'NOTIF_DISCONNECTED' | 'NOTIF_NOT_FOUND' | 'NOTIF_NOT_OPENABLE' | 'NOTIF_NOT_CLEARABLE'
  | 'NOTIF_NO_REPLY' | 'NOTIF_BAD_TEXT' | 'NOTIF_FAILED' | 'NOTIF_UNAVAILABLE';
export type NotifAnswer = {ok: true; code: null} | {ok: false; code: NotifCode | string};

type Subscription = {remove(): void};
export type NotificationNative = {
  listActive?: () => unknown;
  open?: (key: string) => unknown;
  dismiss?: (key: string) => unknown;
  reply?: (key: string, text: string) => unknown;
  permissionGranted?: () => unknown;
  openPermissionSettings?: () => unknown;
  addListener?: (event: string, listener: (payload: unknown) => void) => Subscription;
};

export type NotificationBridge = {
  available(): boolean;
  listActive(): NotificationSnapshot;
  open(key: string): NotifAnswer;
  dismiss(key: string): NotifAnswer;
  reply(key: string, text: string): NotifAnswer;
  permissionGranted(): boolean;
  openPermissionSettings(): boolean;
  onChanged(listener: () => void): () => void;
};

export const NOTIF_CHANGED_EVENT = 'onChanged';
export const MAX_REPLY_CHARS = 4000;
export const EMPTY_SNAPSHOT: NotificationSnapshot = Object.freeze({available: false, permissionGranted: false, connected: false, notifications: []}) as NotificationSnapshot;

const isRecord = (value: unknown): value is Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value);
const text = (value: unknown): string | null => (typeof value === 'string' ? value : null);
const flag = (value: unknown): boolean => value === true;

export function decodeNotification(raw: unknown): LiveNotification | null {
  if (!isRecord(raw) || typeof raw.key !== 'string' || !raw.key || typeof raw.packageName !== 'string') return null;
  const actions = Array.isArray(raw.actions)
    ? raw.actions.filter(isRecord).map(a => ({title: typeof a.title === 'string' ? a.title : '', replyable: flag(a.replyable)}))
    : [];
  return {
    key: raw.key,
    packageName: raw.packageName,
    appLabel: text(raw.appLabel), title: text(raw.title), text: text(raw.text), subText: text(raw.subText),
    postTime: typeof raw.postTime === 'number' && Number.isFinite(raw.postTime) ? raw.postTime : 0,
    category: text(raw.category), channelId: text(raw.channelId), groupKey: text(raw.groupKey),
    groupSummary: flag(raw.groupSummary), ongoing: flag(raw.ongoing), clearable: flag(raw.clearable),
    openable: flag(raw.openable), replyable: flag(raw.replyable), actions,
  };
}

export function decodeSnapshot(raw: unknown): NotificationSnapshot {
  if (!isRecord(raw)) return {...EMPTY_SNAPSHOT, available: true};
  const granted = raw.permissionGranted === true;
  const list = granted && Array.isArray(raw.notifications) ? raw.notifications : [];
  return {
    available: true,
    permissionGranted: granted,
    connected: raw.connected === true,
    notifications: list.map(decodeNotification).filter((n): n is LiveNotification => n !== null),
  };
}

export function decodeAnswer(raw: unknown): NotifAnswer {
  if (isRecord(raw) && raw.ok === true) return {ok: true, code: null};
  return {ok: false, code: isRecord(raw) && typeof raw.code === 'string' && raw.code ? raw.code : 'NOTIF_FAILED'};
}

const fail = (code: NotifCode): NotifAnswer => ({ok: false, code});

export function createNotificationBridge(native: NotificationNative | null | undefined): NotificationBridge {
  const act = (name: 'open' | 'dismiss', key: string): NotifAnswer => {
    const fn = native?.[name];
    if (typeof fn !== 'function') return fail('NOTIF_UNAVAILABLE');
    if (typeof key !== 'string' || !key) return fail('NOTIF_NOT_FOUND');
    try { return decodeAnswer(fn.call(native, key)); } catch { return fail('NOTIF_FAILED'); }
  };
  return {
    available: () => typeof native?.listActive === 'function',
    listActive() {
      const fn = native?.listActive;
      if (typeof fn !== 'function') return {...EMPTY_SNAPSHOT};
      try { return decodeSnapshot(fn.call(native)); } catch { return {...EMPTY_SNAPSHOT, available: true}; }
    },
    open: key => act('open', key),
    dismiss: key => act('dismiss', key),
    reply(key, body) {
      const fn = native?.reply;
      if (typeof fn !== 'function') return fail('NOTIF_UNAVAILABLE');
      const trimmed = typeof body === 'string' ? body.trim() : '';
      if (!trimmed || trimmed.length > MAX_REPLY_CHARS) return fail('NOTIF_BAD_TEXT');
      if (typeof key !== 'string' || !key) return fail('NOTIF_NOT_FOUND');
      try { return decodeAnswer(fn.call(native, key, trimmed)); } catch { return fail('NOTIF_FAILED'); }
    },
    permissionGranted() {
      const fn = native?.permissionGranted;
      if (typeof fn !== 'function') return false;
      try { return fn.call(native) === true; } catch { return false; }
    },
    openPermissionSettings() {
      const fn = native?.openPermissionSettings;
      if (typeof fn !== 'function') return false;
      try { return fn.call(native) === true; } catch { return false; }
    },
    onChanged(listener) {
      const add = native?.addListener;
      if (typeof add !== 'function') return () => {};
      let subscription: Subscription | null = null;
      try { subscription = add.call(native, NOTIF_CHANGED_EVENT, () => listener()); } catch { return () => {}; }
      return () => { try { subscription?.remove(); } catch { /* module already gone */ } };
    },
  };
}

/** An in-memory bridge for tests and the gallery: actions apply to the list and fire `onChanged`. */
export function createMockNotificationBridge(
  notifications: LiveNotification[] = [], options: {permissionGranted?: boolean} = {},
): NotificationBridge & {notifications: LiveNotification[]; replies: {key: string; text: string}[]; opened: string[]} {
  const listeners = new Set<() => void>();
  const granted = options.permissionGranted ?? true;
  const emit = () => { for (const listener of [...listeners]) listener(); };
  const find = (key: string) => mock.notifications.find(n => n.key === key);
  const mock = {
    notifications: [...notifications],
    replies: [] as {key: string; text: string}[],
    opened: [] as string[],
    available: () => true,
    listActive: (): NotificationSnapshot => granted
      ? {available: true, permissionGranted: true, connected: true, notifications: [...mock.notifications]}
      : {available: true, permissionGranted: false, connected: false, notifications: []},
    open(key: string): NotifAnswer {
      if (!granted) return fail('NOTIF_PERMISSION');
      const n = find(key);
      if (!n) return fail('NOTIF_NOT_FOUND');
      if (!n.openable) return fail('NOTIF_NOT_OPENABLE');
      mock.opened.push(key);
      return {ok: true, code: null};
    },
    dismiss(key: string): NotifAnswer {
      if (!granted) return fail('NOTIF_PERMISSION');
      const n = find(key);
      if (!n) return fail('NOTIF_NOT_FOUND');
      if (!n.clearable) return fail('NOTIF_NOT_CLEARABLE');
      mock.notifications = mock.notifications.filter(x => x.key !== key);
      emit();
      return {ok: true, code: null};
    },
    reply(key: string, body: string): NotifAnswer {
      if (!granted) return fail('NOTIF_PERMISSION');
      const trimmed = body.trim();
      if (!trimmed || trimmed.length > MAX_REPLY_CHARS) return fail('NOTIF_BAD_TEXT');
      const n = find(key);
      if (!n) return fail('NOTIF_NOT_FOUND');
      if (!n.replyable) return fail('NOTIF_NO_REPLY');
      mock.replies.push({key, text: trimmed});
      return {ok: true, code: null};
    },
    permissionGranted: () => granted,
    openPermissionSettings: () => false,
    onChanged(listener: () => void) {
      listeners.add(listener);
      return () => { listeners.delete(listener); };
    },
  };
  return mock;
}

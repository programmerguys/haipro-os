/**
 * What the control-center skeleton shows, without React (LiveControlCenterRoot.tsx renders it). The visual design
 * comes later; this file fixes the behaviour: which tiles, what an unknown value looks like, how a step moves a
 * level, and what a write answer asks the shell to do next.
 */
import type {Language} from '../i18n';
import type {LiveNotification} from './NotificationBridge.ts';
import {QUICK_KEYS, type QuickKey, type QuickState, type ToggleResult} from './SystemControlBridge.ts';

const COPY = {
  en: {
    wifi: 'Wi-Fi', bluetooth: 'Bluetooth', flashlight: 'Flashlight', dnd: 'Do Not Disturb', airplane: 'Airplane mode',
    brightness: 'Brightness', media: 'Media volume', ring: 'Ring volume', battery: 'Battery', charging: 'charging',
    on: 'On', off: 'Off', unknown: 'Unavailable', working: 'Turning…',
    notifications: 'Notifications', noNotifications: 'No notifications', allowAccess: 'Allow notification access',
    close: 'Close', dismiss: 'Dismiss', lower: 'Lower', raise: 'Raise',
  },
  zh: {
    wifi: 'Wi-Fi', bluetooth: '蓝牙', flashlight: '手电筒', dnd: '勿扰', airplane: '飞行模式',
    brightness: '亮度', media: '媒体音量', ring: '铃声音量', battery: '电量', charging: '充电中',
    on: '开', off: '关', unknown: '不可用', working: '切换中…',
    notifications: '通知', noNotifications: '没有通知', allowAccess: '允许读取通知',
    close: '关闭', dismiss: '移除', lower: '调低', raise: '调高',
  },
} as const;
export type ControlCopy = Record<keyof (typeof COPY)['en'], string>;
export const controlCopy = (language: Language): ControlCopy => COPY[language] ?? COPY.en;

export type QuickTile = {key: QuickKey; label: string; on: boolean | null; pending: boolean; status: string};

export function quickTiles(state: QuickState, copy: ControlCopy): QuickTile[] {
  return QUICK_KEYS.map(key => {
    const on = state[key];
    const pending = state.pending.includes(key);
    const status = pending ? copy.working : on === null ? copy.unknown : on ? copy.on : copy.off;
    return {key, label: copy[key], on, pending, status};
  });
}

/** `42%`, or the copy's unknown word for a value native could not read. */
export const percent = (value: number | null, copy: ControlCopy): string =>
  value === null ? copy.unknown : `${Math.round(value * 100)}%`;

/** One step of a level (0–1) control; null (unknown) stays null so a tap never writes a guess. */
export function step(value: number | null, delta: number): number | null {
  if (value === null || !Number.isFinite(value)) return null;
  return Math.round(Math.min(1, Math.max(0, value + delta)) * 100) / 100;
}

/**
 * What the shell does after a write: `settings` opens the screen native named (and the overlay gets out of its
 * way), `none` leaves everything as it is (the state event shows the result).
 */
export function followUp(result: ToggleResult): {kind: 'none'} | {kind: 'settings'; action: string} {
  if ((result.status === 'needsUser' || result.status === 'denied') && result.settingsAction) {
    return {kind: 'settings', action: result.settingsAction};
  }
  return {kind: 'none'};
}

/** The shade's rows: group summaries carry no content of their own, so they are left out. */
export const visibleNotifications = (list: readonly LiveNotification[], max = 20): LiveNotification[] =>
  list.filter(n => !n.groupSummary && (n.title || n.text)).slice(0, max);

/** Space kept between the status bar and the panel (dp). */
export const PANEL_GAP = 16;
/** The panel's top before the status bar height is known: clear of a tall (cutout) status bar. */
export const PANEL_MIN_TOP = 48;

/**
 * The panel's top edge (dp) for a status bar of [statusBarDp] (RN's `StatusBar.currentHeight`). The overlay window
 * lays out under the status bar, and SystemUI's status bar window sits above it and takes every touch on its own
 * strip (173 px on the reference phone): a panel starting inside that strip has a Close link nobody can press.
 */
export function panelTop(statusBarDp: number | null | undefined): number {
  const bar = typeof statusBarDp === 'number' && Number.isFinite(statusBarDp) && statusBarDp > 0 ? statusBarDp : 0;
  return Math.max(PANEL_MIN_TOP, Math.ceil(bar + PANEL_GAP));
}

/**
 * What the open control center claims (dp): the whole window, like the system shade, so a tap beside the panel
 * closes it instead of reaching the app beneath. The lease still releases everything if JS stalls or faults.
 * Nothing until the window size is known.
 */
export function controlCenterRegions(width: number, height: number): {id: string; x: number; y: number; w: number; h: number}[] {
  if (!(width > 0) || !(height > 0)) return [];
  return [{id: 'scrim', x: 0, y: 0, w: width, h: height}];
}

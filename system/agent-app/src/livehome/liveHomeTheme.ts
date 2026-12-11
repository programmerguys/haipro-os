/**
 * The live desktop's look and words. Colours are the design system's ink, paper and Ember (../theme),
 * at the alphas the native Home uses for content over a wallpaper; type is the app's own families.
 * Light only, like the native desktop: ink text over the wallpaper, white glass for raised surfaces.
 */
import type {TextStyle} from 'react-native';
import {colors, containsChinese} from '../theme';
import type {Language} from '../i18n';

const INK = '27,27,27';
const ink = (alpha: number) => `rgba(${INK},${alpha})`;
const paper = (alpha: number) => `rgba(255,255,255,${alpha})`;

export const tone = {
  ink: colors.ink,
  /** Text and icons over the wallpaper or glass, by emphasis (the native Content/900…/200 steps). */
  ink80: ink(0.8), ink64: ink(0.64), ink48: ink(0.48), ink24: ink(0.24), ink12: ink(0.12), ink08: ink(0.08), ink04: ink(0.04),
  paper: colors.white,
  /** Glass fills, densest first: menus, cards, the dock, quiet controls. */
  glassSolid: paper(1), glassCard: paper(0.93), glassDock: paper(0.62), glassQuiet: paper(0.46),
  rim: paper(0.9),
  /** The focused card: ink glass, like the capsule's thumb and Home's island. Text on it is paper. */
  inkGlass: ink(0.92), onInk: paper(0.96), onInk48: paper(0.48), onInk24: paper(0.24), onInk12: paper(0.12),
  /** The one accent: "look here" (the focus mark, the active letter). Never a fill for a button. */
  ember: colors.brand,
  danger: colors.error,
  scrim: ink(0.14),
  /** A soft light behind ink text so it holds on a mid-tone wallpaper (the native textGlow). */
  halo: paper(0.5),
} as const;

export const radius = {tile: 0.28, card: 28, dock: 28, menu: 22, pill: 999} as const;

/** Shadows as CSS box-shadow strings (the form the app already ships: fusion/page/pageLayout.ts). */
export const shadow = {
  card: `inset 0px 1px 0px 0px ${paper(0.9)}, 0px 1px 2px 0px ${ink(0.06)}, 0px 14px 32px 0px ${ink(0.12)}`,
  focus: `inset 0px 1px 0px 0px ${paper(0.14)}, 0px 2px 4px 0px ${ink(0.12)}, 0px 24px 48px 0px ${ink(0.28)}`,
  dock: `inset 0px 1px 0px 0px ${paper(0.85)}, 0px 1px 2px 0px ${ink(0.06)}, 0px 16px 36px 0px ${ink(0.14)}`,
  menu: `inset 0px 1px 0px 0px ${paper(1)}, 0px 2px 6px 0px ${ink(0.08)}, 0px 24px 56px 0px ${ink(0.22)}`,
  pill: `inset 0px 1px 0px 0px ${paper(0.8)}, 0px 1px 2px 0px ${ink(0.06)}, 0px 6px 16px 0px ${ink(0.08)}`,
  thumb: `0px 1px 2px 0px ${ink(0.3)}`,
  // The faint light rim keeps a dark icon's edge on the ink card; over the wallpaper it does not show.
  tile: `0px 0px 0px 1px ${paper(0.14)}, 0px 1px 2px 0px ${ink(0.1)}, 0px 8px 18px 0px ${ink(0.16)}`,
} as const;

/** Spring settings shared by presses, menus and the mode switch (native driver, analytic at any refresh rate). */
export const motion = {
  press: {stiffness: 520, damping: 32, mass: 0.6},
  pop: {stiffness: 380, damping: 30, mass: 0.8},
  mode: {stiffness: 150, damping: 22, mass: 1},
  settle: {stiffness: 230, damping: 27, mass: 1},
  seek: {stiffness: 110, damping: 21, mass: 1},
} as const;

const haloed = {textShadowColor: tone.halo, textShadowRadius: 6, textShadowOffset: {width: 0, height: 1}} as const;

/** Type roles. `label` picks the Chinese family for Chinese text (it has no Latin tracking). */
export const type = {
  clock: {fontFamily: 'TakuDisplay', fontSize: 68, lineHeight: 70, letterSpacing: -2.4, color: tone.ink, includeFontPadding: false, fontVariant: ['tabular-nums'], ...haloed},
  period: {fontFamily: 'TakuBodyMedium', fontSize: 11, lineHeight: 14, letterSpacing: 1.2, color: tone.ink64, includeFontPadding: false, ...haloed},
  meta: {fontFamily: 'TakuBodyMedium', fontSize: 11, lineHeight: 14, letterSpacing: 1.6, color: tone.ink64, includeFontPadding: false, textTransform: 'uppercase', ...haloed},
  mono: {fontFamily: 'TakuCode', fontSize: 10, lineHeight: 13, letterSpacing: 0.4, color: tone.ink48, includeFontPadding: false},
  display: {fontFamily: 'TakuDisplay', fontSize: 30, lineHeight: 33, letterSpacing: -0.9, color: tone.ink, includeFontPadding: false, ...haloed},
} as const satisfies Record<string, TextStyle>;

export function label(text: string, size = 12, medium = false): TextStyle {
  const chinese = containsChinese(text);
  return {
    fontFamily: chinese ? (medium ? 'TakuChineseMedium' : 'TakuChinese') : medium ? 'TakuBodyMedium' : 'TakuBody',
    fontSize: size, lineHeight: Math.round(size * 1.34), letterSpacing: chinese ? 0 : -size / 100, color: tone.ink, includeFontPadding: false,
  };
}

const plural = (count: number, one: string, many: string) => `${count} ${count === 1 ? one : many}`;
/** A name set into a Chinese sentence: a Latin or digit edge gets the customary space against the Chinese beside it. */
const within = (before: string, name: string, after: string) =>
  `${before}${before && /^[A-Za-z0-9]/.test(name) ? ' ' : ''}${name}${after && /[A-Za-z0-9]$/.test(name) ? ' ' : ''}${after}`;

export const copy = {
  en: {
    native: 'Native', nativeHint: 'Switch Home back to the native desktop',
    grid: 'Grid desktop', deck: 'Spatial desktop',
    search: (count: number) => `Search ${plural(count, 'app', 'apps')}`, clear: 'Clear search',
    empty: 'No apps yet', noMatch: (query: string) => `Nothing matches “${query}”`,
    failed: (name: string) => `Couldn’t open ${name}`,
    info: 'App info', uninstall: 'Uninstall', dockAdd: 'Add to Dock', dockRemove: 'Remove from Dock', dockFull: 'Dock is full',
    systemApp: (name: string) => `${name} is a system app and can’t be uninstalled`,
    uninstallFailed: (name: string) => `Couldn’t uninstall ${name}`, infoFailed: (name: string) => `Couldn’t open app info for ${name}`,
    dock: 'Dock', letters: 'Jump to a letter', menu: (name: string) => `Actions for ${name}`,
    close: 'Close',
  },
  zh: {
    native: '原生', nativeHint: '把桌面切回原生桌面',
    grid: '平面桌面', deck: '空间桌面',
    search: (count: number) => `搜索 ${count} 个应用`, clear: '清除搜索',
    empty: '还没有应用', noMatch: (query: string) => `没有找到“${query}”`,
    failed: (name: string) => within('无法打开', name, ''),
    info: '应用信息', uninstall: '卸载', dockAdd: '添加到 Dock', dockRemove: '从 Dock 移除', dockFull: 'Dock 已满',
    systemApp: (name: string) => within('', name, '是系统应用，无法卸载'),
    uninstallFailed: (name: string) => within('无法卸载', name, ''), infoFailed: (name: string) => within('无法打开', name, '的应用信息'),
    dock: 'Dock', letters: '按首字母定位', menu: (name: string) => within('', name, '的操作'),
    close: '关闭',
  },
} as const satisfies Record<Language, unknown>;

export type LiveHomeCopy = (typeof copy)[Language];

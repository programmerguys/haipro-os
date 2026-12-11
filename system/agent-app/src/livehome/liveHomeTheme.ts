/**
 * The live desktop's look and words: the stock Taku Home desktop's own tokens (modules/taku-home …/home/
 * design/Tokens.kt and Theme.kt), by the names used there, and its menu strings (launcher_strings.xml
 * under res/values and res/values-zh). Light only, like the stock desktop. livehome.test.mjs holds the
 * values against that source.
 */
import type {TextStyle} from 'react-native';
import type {Language} from '../i18n';

const content = (alpha: number) => `rgba(0,0,0,${alpha})`;
const surface = (alpha: number) => `rgba(255,255,255,${alpha})`;

export const tone = {
  /** Content/900: menu rows, a folder's name. */
  textPrimary: content(0.92),
  /** Content/800: icon labels. */
  textSecondary: content(0.8),
  /** Surface/600: app and folder plates. */
  plate: surface(0.48),
  /** Surface/400: the 1 dp rim of glyph and folder plates. */
  rim: surface(0.24),
  /**
   * Menus and an opened folder: Surface/900 over Main/Canvas, as one opaque colour. The stock ones
   * lay Surface/900 over a blur of what is behind them; this page cannot sample Home's scene, and a
   * see-through card would show the icons under it sharp.
   */
  card: '#FDFDFD',
  /** The backplate of a folder's miniatures. */
  miniPlate: '#FFFFFF',
  /** Content/400: the dimming behind an opened folder. */
  scrim: content(0.24),
  /** The lighter dimming behind a long-press menu. */
  scrimLight: content(0.12),
  /** What a pressed menu row is darkened by (the stock rows' press indication). */
  pressed: content(0.3),
  destructive: '#CF343E',
} as const;

/** Hanken Grotesk and Space Grotesk at the stock sizes; tracking is −1 % of the size. */
export const type = {
  /** Body/Regular/sm: icon labels. */
  bodySm: {fontFamily: 'TakuBody', fontSize: 12, lineHeight: 15.6, letterSpacing: -0.12, includeFontPadding: false},
  /** Body/Regular/lg: menu rows. */
  bodyLg: {fontFamily: 'TakuBody', fontSize: 16, lineHeight: 24, letterSpacing: -0.16, includeFontPadding: false},
  /** Heading/xl: an opened folder's name. */
  headingXl: {fontFamily: 'TakuDisplay', fontSize: 24, lineHeight: 25.2, letterSpacing: -0.24, includeFontPadding: false},
} as const satisfies Record<string, TextStyle>;

/** The menu's 12 dp elevation, as a box shadow. */
export const shadow = {menu: '0px 6px 20px 0px rgba(0,0,0,0.16), 0px 1px 4px 0px rgba(0,0,0,0.08)'} as const;

/** `TakuMotion.appear`: a spring of damping ratio 0.8 and stiffness 400, for the native driver. */
export const motion = {appear: {stiffness: 400, damping: 32, mass: 1}} as const;

/** How long a press is held before it is a long press, ms: Android's own default. */
export const LONG_PRESS_MS = 400;

/** A name set into a Chinese sentence: a Latin or digit edge gets the customary space against the Chinese beside it. */
const within = (before: string, name: string, after: string) =>
  `${before}${before && /^[A-Za-z0-9]/.test(name) ? ' ' : ''}${name}${after && /[A-Za-z0-9]$/.test(name) ? ' ' : ''}${after}`;

export const copy = {
  en: {
    appInfo: 'App Info', uninstall: 'Uninstall App', ungroup: 'Ungroup Folder', useNative: 'Use Native Home Screen',
    close: 'Close', folder: (name: string) => `Folder ${name}`,
    openFailed: (name: string) => `Could not open ${name}.`,
    systemApp: (name: string) => `${name} is a system app and can’t be uninstalled.`,
    uninstallFailed: (name: string) => `Could not uninstall ${name}.`,
  },
  zh: {
    appInfo: '应用信息', uninstall: '卸载 App', ungroup: '解散文件夹', useNative: '切回原生主屏幕',
    close: '关闭', folder: (name: string) => within('文件夹', name, ''),
    openFailed: (name: string) => `无法打开 ${name}。`,
    systemApp: (name: string) => within('', name, '是系统应用，无法卸载。'),
    uninstallFailed: (name: string) => within('无法卸载', name, '。'),
  },
} as const satisfies Record<Language, unknown>;

export type LiveHomeCopy = (typeof copy)[Language];

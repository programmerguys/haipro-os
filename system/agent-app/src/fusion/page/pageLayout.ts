// SPDX-License-Identifier: Apache-2.0
/**
 * The Fusion -1 page's geometry and type as plain functions (Fusion contract §2.2–§2.4, board CSS `.m1*`): where the
 * header sits, where the chat may start under it, which font a run of text takes, how the dot-matrix numerals are
 * laid out. Every number comes from `fusionTokens` except the few the tokens do not carry, which are named here with
 * the board rule they come from. Pure logic, no React or Expo import, so node tests pin it.
 */
import {fusionColors, fusionLineHeight, fusionTokens, type FusionColorName, type FusionTheme, type FusionTypeName} from '../tokens.ts';

const size = fusionTokens.size;

/** Used when Android reports no status bar height (not attached yet, off-device); the -1 chat uses the same value. */
export const FALLBACK_STATUS_BAR = 32;
/** Board `.m1-body{padding-top:6px}`: the tab's content starts this far under the gap below the tabs. */
export const BODY_TOP = 6;
/** Board `.m1-h{padding:6px 4px 12px}`: the Apps and Saved page heads. */
export const HEAD_PADDING = {top: 6, side: 4, bottom: 12} as const;
/** Board `.srch{margin-bottom:10px}`, `.nb{margin-bottom:8px}`, `.set,.met{margin-bottom:10px}`. */
export const SAVED_SEARCH_GAP = 10;
export const SAVED_ROW_GAP = 8;
export const SETTINGS_BLOCK_GAP = 10;
/** Board `.set h6{padding:14px 0 4px}` and `.set-r{gap:12px;padding:8px 0}`. */
export const SETTINGS_HEAD_PADDING = {top: 14, bottom: 4} as const;
export const SETTINGS_ROW = {gap: 12, paddingY: 8} as const;
/** Board `.sw2::after{left:4px;top:4px}` → on: `left:20px`. */
export const SWITCH_KNOB_INSET = 4;
/** Board `.appc b{padding-top:18px}`, `.appc.new{gap:8px}`, `.nb small{margin-top:4px}`, `.met b{margin-top:10px;gap:5px}`. */
export const APP_TITLE_TOP = 18;
export const APP_MAKE_GAP = 8;
export const SAVED_META_TOP = 4;
export const METRIC_VALUE = {top: 10, gap: 5} as const;
/**
 * How far the unit's line box reaches below the numerals' baseline (the last dot row's lower edge): the 12 sp unit's
 * share of its line under its own baseline, measured against frame d4 so "次" sits where the board's does.
 */
export const METRIC_UNIT_BELOW = 4.5;
/** Board `.st{gap:6px}`, `.run-r p small{margin-right:6px}`, `.run-r .btn{height:32px;padding:0 14px}`. */
export const STATE_DOT_GAP = 6;
export const RUN_BUTTON = {height: 32, paddingX: 14} as const;

export const finitePositive = (value: unknown): value is number => typeof value === 'number' && Number.isFinite(value) && value > 0;

/** The page's top padding: the status bar plus 2 dp (contract §2.4 "顶部内边距 = 状态栏高 + 2"). */
export function pageTop(statusBarHeight: number | null | undefined): number {
  return Math.round(finitePositive(statusBarHeight) ? statusBarHeight : FALLBACK_STATUS_BAR) + size.page.topExtra;
}

/** The run strip's height for [rows] task rows (and the "N more" line): nothing at all without rows. */
export function stripHeight(rows: number, more: boolean = false): number {
  const lines = Math.max(0, rows) + (more && rows > 0 ? 1 : 0);
  return lines === 0 ? 0 : size.runStrip.paddingY * 2 + lines * size.runStrip.rowMinHeight;
}

export const TABS_HEIGHT = size.tabs.padding * 2 + size.tabs.height;

/**
 * How far a tab segment's touch area reaches past what is drawn: the trough's own padding above and below, so a 36 dp
 * segment is touched over 44 dp (`size.minTouch`). No left or right: the next segment is only `size.tabs.gap` away.
 */
export const TAB_HIT_SLOP: {top: number; bottom: number} = {top: size.tabs.padding, bottom: size.tabs.padding};

/**
 * The header's bottom edge (window dp) for a strip of [rows] rows, as the tokens lay it out. The page uses it for
 * its first frame, before `onLayout` has measured the real header (a larger font scale makes rows taller), so the chat
 * does not start at one height and jump to another.
 */
export function estimateHeaderBottom(top: number, rows: number, more: boolean = false): number {
  const strip = stripHeight(rows, more);
  return top + (strip > 0 ? strip + size.page.gap : 0) + TABS_HEIGHT;
}

/** Where a tab's body starts: the page gap under the header. */
export const bodyTop = (headerBottom: number): number => headerBottom + size.page.gap;

/** `ChatHost.topInset` for the bare chat: the first message starts where any other tab's content would. */
export const chatTopInset = (headerBottom: number): number => bodyTop(headerBottom) + BODY_TOP;

// ---------------------------------------------------------------- colour

export type Rgba = {r: number; g: number; b: number; a: number};

/** `#RRGGBB` or `rgba(r,g,b,a)` (the two forms the tokens and the chat theme use) → channels, or null. */
export function parseColor(value: string): Rgba | null {
  const hex = /^#([0-9a-f]{2})([0-9a-f]{2})([0-9a-f]{2})$/i.exec(value.trim());
  if (hex) return {r: parseInt(hex[1], 16), g: parseInt(hex[2], 16), b: parseInt(hex[3], 16), a: 1};
  const rgba = /^rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*(0|1|0?\.\d+|1\.0+)\s*)?\)$/i.exec(value.trim());
  if (!rgba) return null;
  const [r, g, b] = [rgba[1], rgba[2], rgba[3]].map(Number);
  if (r > 255 || g > 255 || b > 255) return null;
  return {r, g, b, a: rgba[4] === undefined ? 1 : Number(rgba[4])};
}

const hex2 = (channel: number) => Math.max(0, Math.min(255, Math.round(channel))).toString(16).padStart(2, '0').toUpperCase();

/**
 * The colour to paint under the chat so that the chat's own readability tint over it comes out as the page colour.
 * The -1 chat lays a translucent tint over whatever is behind it (it was made for Home's blurred wallpaper). With
 * the page colour itself behind it the chat tab would be darker (or lighter) than the other three; this solves
 * `under·(1−a) + tint·a = page` for `under`. A tint this cannot undo (opaque, or needing a channel out of range by
 * more than rounding) leaves the page colour as it is.
 */
export function underChatColor(page: string, tint: string): string {
  const target = parseColor(page), over = parseColor(tint);
  if (!target || !over || target.a !== 1 || !(over.a >= 0 && over.a < 1)) return page;
  const solve = (want: number, cover: number) => (want - cover * over.a) / (1 - over.a);
  const channels = [solve(target.r, over.r), solve(target.g, over.g), solve(target.b, over.b)];
  if (channels.some(value => value < -0.5 || value > 255.5)) return page;
  return `#${channels.map(hex2).join('')}`;
}

/** What the tint leaves of [under]: the colour the eye gets (for tests and for the shots). */
export function composite(under: string, tint: string): string | null {
  const base = parseColor(under), over = parseColor(tint);
  if (!base || !over) return null;
  const mix = (b: number, o: number) => b * (1 - over.a) + o * over.a;
  return `#${[mix(base.r, over.r), mix(base.g, over.g), mix(base.b, over.b)].map(hex2).join('')}`;
}

/**
 * Light or dark for the -1 page: policy port `fusion.appearance.params.minusOne` (`chat`, the default, follows the
 * chat's own appearance setting so the page is never half light and half dark), the same rule as Home's
 * FusionAppearance.resolve. [policy] is the `fusion.appearance` Live-OS answer, absent on a runtime without it.
 */
export function resolvePageTheme(chat: 'light' | 'dark', policy?: Record<string, unknown> | null): FusionTheme {
  switch (policy?.minusOne) {
    case 'light': return 'light';
    case 'dark': return 'dark';
    case 'system': return policy.systemDark === true ? 'dark' : policy.systemDark === false ? 'light' : chat;
    default: return chat;
  }
}

type Shadow = {x: number; y: number; blur: number; spread: number; color: string};

/** A token shadow list as a `boxShadow` string; [inset] rings (a fresh saved row, the "make one" tile) go first. */
export function boxShadow(layers: readonly Shadow[], inset?: {width: number; color: string}): string {
  const outer = layers.map(layer => `${layer.x}px ${layer.y}px ${layer.blur}px ${layer.spread}px ${layer.color}`);
  return [...(inset ? [`inset 0px 0px 0px ${inset.width}px ${inset.color}`] : []), ...outer].join(', ');
}

export const cardShadow = (theme: FusionTheme): string => boxShadow(fusionTokens.shadow[theme].card);

/** The six soft colours an app card may take, in the board's order; a card keeps its colour by its place in the list. */
export const APP_TONES: readonly FusionColorName[] = ['sand', 'sage', 'mist', 'lavender', 'peach', 'rose'];
export const appTone = (index: number): FusionColorName => APP_TONES[((index % APP_TONES.length) + APP_TONES.length) % APP_TONES.length];

// ---------------------------------------------------------------- type

/** The app's font aliases (src/theme/useTakuFonts.ts) for the token families; Chinese has 400 and 500 only. */
const FONT = {
  body: {latin: {400: 'TakuBody', 500: 'TakuBodyMedium'}, cjk: {400: 'TakuChinese', 500: 'TakuChineseMedium'}},
  display: {latin: {400: 'TakuDisplay', 500: 'TakuDisplay'}, cjk: {400: 'TakuChinese', 500: 'TakuChineseMedium'}},
} as const;

export type Script = 'latin' | 'cjk';
export interface TypeStyle {fontFamily: string; fontSize: number; lineHeight: number; letterSpacing: number}

/**
 * A type token as a text style for one script. Latin tracks −1 % and Chinese 0 (contract §2.3); a token with its own
 * tracking (the small caps-like heads) uses that for both.
 */
export function typeStyle(name: FusionTypeName, script: Script): TypeStyle {
  const spec = fusionTokens.type[name] as {size: number; weight: number; family: string; letterSpacing?: number};
  const family = spec.family === 'display' ? FONT.display : FONT.body;
  const weight = spec.weight >= 500 ? 500 : 400;
  const tracking = spec.letterSpacing ?? (script === 'latin' ? fusionTokens.type.family.latinLetterSpacing : 0);
  return {fontFamily: family[script][weight], fontSize: spec.size, lineHeight: fusionLineHeight(name), letterSpacing: Math.round(tracking * spec.size * 1000) / 1000};
}

/**
 * Which characters the Latin fonts draw. The same ranges as the board's `unicode-range` for Hanken and Space
 * Grotesk: everything up to U+2E7F except the dash, the curly quotes and the ellipsis, which Chinese text sets in
 * the Chinese font so they sit at its height and width.
 */
export function isLatin(codePoint: number): boolean {
  return codePoint <= 0x2013 || (codePoint >= 0x2015 && codePoint <= 0x2017) || (codePoint >= 0x201a && codePoint <= 0x201b)
    || (codePoint >= 0x201e && codePoint <= 0x2025) || (codePoint >= 0x2027 && codePoint <= 0x2e7f);
}

export interface TextRun {script: Script; text: string}

/** [text] as runs of one script each, in order; whitespace stays with the run before it. */
export function splitRuns(text: string): TextRun[] {
  const runs: TextRun[] = [];
  for (const char of text) {
    const script: Script = isLatin(char.codePointAt(0) as number) ? 'latin' : 'cjk';
    const last = runs[runs.length - 1];
    // A space between two Chinese runs is set in the Chinese font too: it is that script's space the eye expects.
    if (last && (last.script === script || /^\s$/.test(char))) last.text += char;
    else runs.push({script, text: char});
  }
  return runs;
}

// ---------------------------------------------------------------- dot-matrix numerals

/**
 * Digits on a 5 × 7 dot matrix, the common character-display shapes (rows top to bottom, `#` lit). The metric
 * numerals are drawn from this table as square dots, so they need no font in the APK and ship with a hot push; the
 * board sets them in Doto, which the app does not bundle (FM-0b).
 */
export const LCD_GLYPHS: Readonly<Record<string, readonly string[]>> = {
  '0': ['.###.', '#...#', '#..##', '#.#.#', '##..#', '#...#', '.###.'],
  '1': ['..#..', '.##..', '..#..', '..#..', '..#..', '..#..', '.###.'],
  '2': ['.###.', '#...#', '....#', '...#.', '..#..', '.#...', '#####'],
  '3': ['#####', '...#.', '..#..', '...#.', '....#', '#...#', '.###.'],
  '4': ['...#.', '..##.', '.#.#.', '#..#.', '#####', '...#.', '...#.'],
  '5': ['#####', '#....', '####.', '....#', '....#', '#...#', '.###.'],
  '6': ['..##.', '.#...', '#....', '####.', '#...#', '#...#', '.###.'],
  '7': ['#####', '....#', '...#.', '..#..', '.#...', '.#...', '.#...'],
  '8': ['.###.', '#...#', '#...#', '.###.', '#...#', '#...#', '.###.'],
  '9': ['.###.', '#...#', '#...#', '.####', '....#', '...#.', '.##..'],
};
export const LCD_COLUMNS = 5;
export const LCD_ROWS = 7;

export interface LcdLayout {
  /** The box the numeral occupies: one line of the type token. */
  width: number; height: number;
  /** The digits' bottom edge from the box top: where a unit beside the numeral rests its baseline. */
  baseline: number;
  dot: number;
  dots: {x: number; y: number}[];
}

/**
 * Lays [text] out at font size [size] as the board's numerals sit in their line: a cell every size/10; a digit
 * advances six cells less the 1 % tracking (five lit columns and one of space, a monospaced numeral's 0.6 em); the
 * digits are seven cells high and start an eighth of the size down. Characters without a glyph take a digit's
 * advance and stay empty.
 */
export function lcdLayout(text: string, fontSize: number): LcdLayout {
  const cell = fontSize / 10;
  const advance = (LCD_COLUMNS + 1) * cell + fusionTokens.type.family.latinLetterSpacing * fontSize;
  const top = fontSize * 0.125;
  const dots: {x: number; y: number}[] = [];
  const chars = [...text];
  chars.forEach((char, index) => {
    const glyph = LCD_GLYPHS[char];
    if (!glyph) return;
    glyph.forEach((row, y) => {
      for (let x = 0; x < LCD_COLUMNS; x += 1) if (row[x] === '#') dots.push({x: index * advance + x * cell, y: top + y * cell});
    });
  });
  return {width: chars.length * advance, height: fontSize, baseline: top + LCD_ROWS * cell, dot: cell * 0.9, dots};
}

/** A count as the tiles show it: whole, never negative, capped so a runaway number cannot break the tile. */
export function metricText(value: number): string {
  const whole = Number.isFinite(value) ? Math.max(0, Math.floor(value)) : 0;
  return whole > 9999 ? '9999' : String(whole);
}

export {fusionColors, fusionTokens};
export type {FusionColorName, FusionTheme, FusionTypeName};

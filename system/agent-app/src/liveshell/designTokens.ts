/**
 * The Living OS design guardrail: the Taku OS tokens an Agent's live UI (`liveui/*`) uses by default, so a surface
 * written in seconds still looks like the system. Minimal on purpose: three surfaces (pure black, warm white, glass
 * grey), a type ladder, an 8 pt grid, a few radii, high-contrast text and the safe-area margins.
 *
 * Use it through [themeFor]: one call gives the colours for a background *and* the status bar icon style that stays
 * readable on it (`TakuHomeBridge.setStatusBarStyle`, src/livehome/HomeBridge.ts). A pure black desktop with the
 * stock dark icons would hide the clock and signal bars; `themeFor('black').statusBar` is `light`.
 *
 * Values follow the stock Taku Home tokens (modules/taku-home …/home/design/Tokens.kt, src/livehome/liveHomeTheme.ts)
 * where those exist. Pure: no React or Expo import, so node tests hold it.
 */
export type SurfaceName = 'black' | 'warm' | 'glass';
export type StatusBarStyle = 'light' | 'dark';

/** The three surfaces a live surface is built from. */
export const surface = {
  /** OLED black: the live desktop, the lock canvas, the island capsule. */
  black: '#000000',
  /** Warm white paper: cards and sheets on light screens. */
  warm: '#F7F5F0',
  /** Frosted grey glass over a wallpaper or over black: chips, controls, the expanded island. */
  glass: 'rgba(44,44,46,0.72)',
} as const satisfies Record<SurfaceName, string>;

/** High-contrast text on each surface: primary ≥ 15:1, secondary ≥ 7:1, tertiary ≥ 4.5:1 (WCAG AA). */
export const text = {
  onDark: {primary: '#FFFFFF', secondary: 'rgba(255,255,255,0.72)', tertiary: 'rgba(255,255,255,0.56)'},
  onLight: {primary: 'rgba(0,0,0,0.92)', secondary: 'rgba(0,0,0,0.68)', tertiary: 'rgba(0,0,0,0.56)'},
} as const;

/** Accents, used sparingly: one per screen, never as body text. */
export const accent = {live: '#34C759', warn: '#FF9F0A', alert: '#FF453A', info: '#0A84FF'} as const;

/** The type ladder (dp). Display numbers use the display face; everything else the body face. */
export const type = {
  caption: {fontSize: 12, lineHeight: 16, fontFamily: 'TakuBody'},
  body: {fontSize: 15, lineHeight: 20, fontFamily: 'TakuBody'},
  bodyLg: {fontSize: 17, lineHeight: 24, fontFamily: 'TakuBody'},
  title: {fontSize: 22, lineHeight: 28, fontFamily: 'TakuDisplay'},
  headline: {fontSize: 34, lineHeight: 40, fontFamily: 'TakuDisplay'},
  display: {fontSize: 64, lineHeight: 68, fontFamily: 'TakuDisplay'},
} as const;

/** The 8 pt grid; [space] gives any multiple. */
export const GRID = 8;
export const space = (steps: number): number => Math.round(steps * 2) / 2 * GRID;
export const spacing = {xs: 4, sm: 8, md: 16, lg: 24, xl: 32, xxl: 48} as const;

export const radius = {sm: 8, md: 16, lg: 24, card: 28, pill: 999} as const;

/** Minimum touch target and the gutters a live surface keeps from the screen edges. */
export const touch = 48;
export const safeArea = {
  /** Side gutter. */
  side: 16,
  /** Clear of the status bar (24 dp on a Pixel 9) and the camera cutout. */
  top: 48,
  /** Clear of the gesture bar and the AI entry strip Home draws over its desktop pages. */
  bottom: 150,
} as const;

/**
 * The island capsule's geometry in band coordinates (src/liveshell/LiveIslandRoot.tsx; the band is 240 dp,
 * LiveIslandLauncher.kt, and native starts it at the status bar's bottom edge, so `top` is the gap below the status bar).
 */
export const island = {
  top: 6,
  compact: {height: 38, minWidth: 132, maxWidth: 284},
  expanded: {maxHeight: 220, side: 14},
  band: 240,
} as const;

/**
 * Flagship obsidian material tokens for the floating live island: deep obsidian surfaces with an inner specular
 * hairline rim and layered elevation shadows that read cleanly over both light and pure-black desktops.
 */
export const islandSurface = {
  compactBg: '#0A0A0D',
  expandedBg: '#0D0D11',
  rim: 'rgba(255,255,255,0.14)',
  specularTop: 'rgba(255,255,255,0.12)',
  divider: 'rgba(255,255,255,0.10)',
  track: 'rgba(255,255,255,0.11)',
  handle: 'rgba(255,255,255,0.20)',
  shadowCompact: '0px 8px 22px 0px rgba(0,0,0,0.44), 0px 2px 6px 0px rgba(0,0,0,0.28)',
  shadowExpanded: '0px 16px 36px 0px rgba(0,0,0,0.54), 0px 4px 12px 0px rgba(0,0,0,0.32)',
} as const;

export type LiveTheme = {
  background: string;
  text: {primary: string; secondary: string; tertiary: string};
  /** The status bar icon style that stays readable on [background]. */
  statusBar: StatusBarStyle;
  dark: boolean;
};

/** Colours and the matching status bar style for a surface (or any `#RRGGBB` background). */
export function themeFor(background: SurfaceName | string): LiveTheme {
  const color = background in surface ? surface[background as SurfaceName] : background;
  const dark = isDark(color);
  return {background: color, text: dark ? text.onDark : text.onLight, statusBar: dark ? 'light' : 'dark', dark};
}

/** True when white text reads better than black on [color] (`#RGB`, `#RRGGBB` or `rgba(r,g,b,a)` over black). */
export function isDark(color: string): boolean {
  const rgb = parseColor(color);
  if (!rgb) return true;
  const [r, g, b] = rgb.map(channel => {
    const c = channel / 255;
    return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
  });
  const luminance = 0.2126 * r + 0.7152 * g + 0.0722 * b;
  // Contrast with white vs with black: white wins below ~0.179.
  return luminance < 0.179;
}

function parseColor(color: string): [number, number, number] | null {
  const hex = /^#([0-9a-f]{3}|[0-9a-f]{6})$/i.exec(color.trim());
  if (hex) {
    const h = hex[1].length === 3 ? hex[1].split('').map(c => c + c).join('') : hex[1];
    return [0, 2, 4].map(i => parseInt(h.slice(i, i + 2), 16)) as [number, number, number];
  }
  const rgba = /^rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*(?:,\s*([\d.]+)\s*)?\)$/i.exec(color.trim());
  if (!rgba) return null;
  const alpha = rgba[4] === undefined ? 1 : Math.min(1, Math.max(0, Number(rgba[4])));
  // Translucent colours are judged over black (the live shell's base).
  return [rgba[1], rgba[2], rgba[3]].map(v => Math.round(Number(v) * alpha)) as [number, number, number];
}

/** WCAG contrast ratio between two opaque colours; for tests and for an Agent checking its own palette. */
export function contrast(a: string, b: string): number {
  const lum = (color: string) => {
    const rgb = parseColor(color) ?? [0, 0, 0];
    const [r, g, b2] = rgb.map(channel => { const c = channel / 255; return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4; });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b2;
  };
  const [hi, lo] = [lum(a), lum(b)].sort((x, y) => y - x);
  return (hi + 0.05) / (lo + 0.05);
}

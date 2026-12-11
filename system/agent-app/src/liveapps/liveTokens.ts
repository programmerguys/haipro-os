/**
 * Design tokens shared by the lock canvas and the live system tools: three monochrome looks the user
 * (or a hot bundle) can swap without touching layout code.
 *
 *  - swiss: paper white, ink black, one signal red — grid-first, big grotesk numerals.
 *  - eink:  warm grey paper, soft black, no accent colour and no motion — reads like a Kindle.
 *  - noir:  near-black concrete, bone white, a cold steel accent — architectural night mode.
 *
 * Pure data (no React Native import), so tests pin contrast and completeness.
 */
import type {LockTheme} from './LockCanvasBridge.ts';

export interface LiveTokens {
  name: LockTheme;
  page: string;
  surface: string;
  ink: string;
  secondary: string;
  hairline: string;
  accent: string;
  /** Text drawn on `accent`. */
  onAccent: string;
  danger: string;
  /** Big numerals (clock, calculator display). */
  displayWeight: '200' | '300' | '400' | '600';
  radius: number;
  /** E-ink: no animated transitions and no per-second ticking on the lock canvas. */
  reduceMotion: boolean;
  statusBar: 'light-content' | 'dark-content';
}

export const LIVE_TOKENS: Readonly<Record<LockTheme, LiveTokens>> = {
  swiss: {
    name: 'swiss', page: '#FFFFFF', surface: '#F2F2F0', ink: '#0A0A0A', secondary: '#5C5C5C', hairline: '#D9D9D6',
    accent: '#E6301F', onAccent: '#FFFFFF', danger: '#C8261A', displayWeight: '600', radius: 2, reduceMotion: false, statusBar: 'dark-content',
  },
  eink: {
    name: 'eink', page: '#E9E7E1', surface: '#DEDBD3', ink: '#1C1C1A', secondary: '#55544F', hairline: '#B9B6AD',
    accent: '#1C1C1A', onAccent: '#E9E7E1', danger: '#1C1C1A', displayWeight: '400', radius: 0, reduceMotion: true, statusBar: 'dark-content',
  },
  noir: {
    name: 'noir', page: '#0B0C0D', surface: '#16181A', ink: '#EDEBE6', secondary: '#9A9C9E', hairline: '#2A2D30',
    accent: '#8FA6B8', onAccent: '#0B0C0D', danger: '#E0705F', displayWeight: '200', radius: 4, reduceMotion: false, statusBar: 'light-content',
  },
};

export const tokensFor = (theme: unknown): LiveTokens =>
  typeof theme === 'string' && Object.prototype.hasOwnProperty.call(LIVE_TOKENS, theme) ? LIVE_TOKENS[theme as LockTheme] : LIVE_TOKENS.swiss;

/** WCAG relative-luminance contrast ratio of two #RRGGBB colours. */
export function contrast(a: string, b: string): number {
  const lum = (hex: string) => {
    const [r, g, bl] = [1, 3, 5].map(i => parseInt(hex.slice(i, i + 2), 16) / 255).map(c => c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4);
    return 0.2126 * r + 0.7152 * g + 0.0722 * bl;
  };
  const [hi, lo] = [lum(a), lum(b)].sort((x, y) => y - x);
  return (hi + 0.05) / (lo + 0.05);
}

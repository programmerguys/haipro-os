/**
 * The icon of an event source: which app or event woke a Bot or TAKU, the same in the Bot settings' Event
 * Triggers and on the chat's wake markers.
 *
 * Two tiers, one 16-unit grid, the visual language of the Markdown inline entity icons (PR #87):
 *  - Apps (WeChat, Lark, Slack…) are a small rounded brand tile with a white mark, so they read as the app at
 *    14 dp. GitHub keeps its bare mark, dark on light and light on dark, as in the inline chips.
 *  - Event sources (notification, calendar, webhook, delegate…) are 1.35-stroke line glyphs in a muted tone of
 *    their own, tuned per theme.
 * Decorative: the label next to it carries the meaning, so screen readers skip it.
 */
import React, {memo} from 'react';
import Svg, {Path, Rect} from 'react-native-svg';
import {getChatAppearance, themed, useChatAppearance} from './chatTheme';
import {isBrandSource, resolveEventSource, type BrandSource, type EventSourceHint, type EventSourceKind, type GlyphSource} from './eventSource';

/**
 * One drawn piece. `stroke`/`fill` take the kind's colour (the tile's mark colour on a brand), `cut` fills
 * with the tile colour (eyes, separations), and `color` pins a fixed colour (Slack's four).
 */
export interface IconShape {d: string; mode: 'stroke' | 'fill' | 'cut' | 'fillCut'; color?: string; width?: number; opacity?: number}

const circle = (cx: number, cy: number, r: number) => `M${cx - r} ${cy}a${r} ${r} 0 1 0 ${2 * r} 0a${r} ${r} 0 1 0 ${-2 * r} 0Z`;
const ellipse = (cx: number, cy: number, rx: number, ry: number) => `M${cx - rx} ${cy}a${rx} ${ry} 0 1 0 ${2 * rx} 0a${rx} ${ry} 0 1 0 ${-2 * rx} 0Z`;

export const GITHUB_MARK =
  'M8 1.25C4.27 1.25 1.25 4.27 1.25 8C1.25 10.99 3.19 13.52 5.87 14.41C6.21 14.47 6.33 14.26 6.33 14.08C6.33 13.92 6.32 13.38 6.32 12.8C4.45 13.21 4.05 12 4.05 12C3.74 11.22 3.3 11.01 3.3 11.01C2.69 10.59 3.35 10.6 3.35 10.6C4.03 10.65 4.38 11.3 4.38 11.3C4.98 12.33 5.96 12.03 6.35 11.86C6.41 11.42 6.58 11.12 6.78 10.95C5.28 10.78 3.71 10.2 3.71 7.62C3.71 6.89 3.97 6.29 4.4 5.82C4.33 5.65 4.1 4.97 4.46 4.05C4.46 4.05 5.03 3.87 6.32 4.74C6.86 4.59 7.43 4.52 8 4.52C8.57 4.52 9.14 4.59 9.68 4.74C10.97 3.87 11.54 4.05 11.54 4.05C11.9 4.97 11.67 5.65 11.6 5.82C12.03 6.29 12.29 6.89 12.29 7.62C12.29 10.21 10.72 10.78 9.21 10.95C9.46 11.16 9.68 11.57 9.68 12.21C9.68 13.12 9.67 13.85 9.67 14.08C9.67 14.26 9.79 14.48 10.14 14.41C12.81 13.52 14.75 10.99 14.75 8C14.75 4.27 11.73 1.25 8 1.25Z';

/** WeChat and WeCom share the two bubbles; the tile colour tells them apart. */
const BUBBLES: IconShape[] = [
  {d: `${ellipse(6.5, 6.6, 3.9, 3.25)}M4.3 8.9L3.7 10.75L5.9 9.7Z`, mode: 'fill'},
  {d: ellipse(10.2, 9.65, 3.05, 2.55), mode: 'fillCut', width: 0.9},
  {d: 'M11.9 11.65L12.65 13.05L10.85 12.15Z', mode: 'fill'},
  {d: `${circle(5.2, 5.95, 0.55)}${circle(7.8, 5.95, 0.55)}${circle(9.3, 9.25, 0.45)}${circle(11.1, 9.25, 0.45)}`, mode: 'cut'},
];

export const BRAND_SHAPES: Record<BrandSource, IconShape[]> = {
  github: [{d: GITHUB_MARK, mode: 'fill'}],
  wechat: BUBBLES,
  wecom: BUBBLES,
  lark: [
    {d: 'M4.4 3.9H9.2C9.7 3.9 10.1 4.15 10.35 4.55L11.65 6.65L8.4 8.25Z', mode: 'fill', opacity: 0.78},
    {d: 'M2.9 6.9L7.3 10.1C8.4 10.9 9.9 11 11.1 10.3L13.6 8.9C12.7 11.3 10.4 12.6 8 12.6C6 12.6 4.2 11.6 3.2 9.9Z', mode: 'fill'},
    {d: 'M8.9 8.75L11.95 7.2C12.6 6.85 13.35 6.9 13.95 7.3L11 9.45C10.3 9.8 9.5 9.55 8.9 8.75Z', mode: 'fill', opacity: 0.9},
  ],
  slack: [
    {d: 'M3.9 6.4H8.6', mode: 'stroke', color: '#36C5F0', width: 1.8}, {d: circle(6.4, 3.9, 0.9), mode: 'fill', color: '#36C5F0'},
    {d: 'M9.6 3.9V8.6', mode: 'stroke', color: '#2EB67D', width: 1.8}, {d: circle(12.1, 6.4, 0.9), mode: 'fill', color: '#2EB67D'},
    {d: 'M7.4 9.6H12.1', mode: 'stroke', color: '#ECB22E', width: 1.8}, {d: circle(9.6, 12.1, 0.9), mode: 'fill', color: '#ECB22E'},
    {d: 'M6.4 7.4V12.1', mode: 'stroke', color: '#E01E5A', width: 1.8}, {d: circle(3.9, 9.6, 0.9), mode: 'fill', color: '#E01E5A'},
  ],
  telegram: [{d: 'M3.2 7.7L12.3 4.1C12.8 3.9 13.2 4.3 13.1 4.8L11.6 11.8C11.5 12.3 11 12.5 10.6 12.2L8.1 10.4L6.9 11.6C6.7 11.8 6.4 11.7 6.4 11.4L6.5 9.4L11.1 5.3L5.4 8.8L3.3 8.2C2.9 8.1 2.9 7.8 3.2 7.7Z', mode: 'fill'}],
  whatsapp: [
    {d: `${circle(8.1, 7.8, 4.35)}`, mode: 'stroke', width: 1.25},
    {d: 'M4.75 10.45L3.85 12.55L6.05 11.85', mode: 'stroke', width: 1.25},
    {d: 'M6.4 5.9C6.6 5.7 6.9 5.7 7 5.95L7.45 7C7.5 7.15 7.45 7.3 7.35 7.4L7.05 7.7C7.4 8.4 7.95 8.95 8.65 9.3L8.95 9C9.05 8.9 9.2 8.85 9.35 8.9L10.4 9.35C10.65 9.45 10.65 9.75 10.45 9.95C10 10.45 9.4 10.6 8.8 10.35C7.6 9.85 6.6 8.85 6.05 7.65C5.8 7.05 5.95 6.4 6.4 5.9Z', mode: 'fill'},
  ],
  dingtalk: [{d: 'M4 4.6C6.6 5.5 9.6 5.9 12.4 5.6C12.7 5.6 12.8 5.9 12.6 6.1L10.4 8.4H12L7.6 12.4L8.5 9.6H6.9L7.7 8.2C6.2 7.6 4.9 6.6 3.8 5.2C3.6 4.9 3.7 4.5 4 4.6Z', mode: 'fill'}],
  qq: [
    {d: 'M8 2.9C6.2 2.9 5 4.3 5 6.1V6.9C4.3 7.8 3.7 9 3.7 10C3.7 10.6 4 10.8 4.5 10.3L5 9.8C5.2 10.6 5.7 11.3 6.3 11.8C5.6 12.1 5.3 12.5 5.6 12.8C6 13.2 7 13 8 12.8C9 13 10 13.2 10.4 12.8C10.7 12.5 10.4 12.1 9.7 11.8C10.3 11.3 10.8 10.6 11 9.8L11.5 10.3C12 10.8 12.3 10.6 12.3 10C12.3 9 11.7 7.8 11 6.9V6.1C11 4.3 9.8 2.9 8 2.9Z', mode: 'fill'},
    {d: `${circle(7.1, 5.6, 0.5)}${circle(8.9, 5.6, 0.5)}`, mode: 'cut'},
    {d: 'M5.35 8.05C7.1 8.8 8.9 8.8 10.65 8.05', mode: 'stroke', color: '#F5222D', width: 0.95},
  ],
  gmail: [
    {d: 'M3.5 4.75H12.5C12.92 4.75 13.25 5.08 13.25 5.5V11.25H2.75V5.5C2.75 5.08 3.08 4.75 3.5 4.75Z', mode: 'stroke', width: 1.25},
    {d: 'M3 5.2L8 9L13 5.2', mode: 'stroke', width: 1.25},
  ],
  imessage: [{d: `${ellipse(8, 7.6, 4.7, 3.85)}M4.9 10.2C4.8 11.2 4.3 12 3.6 12.5C4.9 12.5 6 12 6.7 11.2Z`, mode: 'fill'}],
};

export const GLYPH_SHAPES: Record<GlyphSource, IconShape[]> = {
  notification: [{d: 'M8 2.2C5.9 2.2 4.4 3.8 4.4 5.9V8.5L3.2 10.6C3 10.95 3.25 11.4 3.65 11.4H12.35C12.75 11.4 13 10.95 12.8 10.6L11.6 8.5V5.9C11.6 3.8 10.1 2.2 8 2.2ZM6.5 13.2C6.85 13.75 7.4 14 8 14C8.6 14 9.15 13.75 9.5 13.2', mode: 'stroke'}],
  calendar: [
    {d: 'M3.75 3.5H12.25C12.94 3.5 13.5 4.06 13.5 4.75V12.25C13.5 12.94 12.94 13.5 12.25 13.5H3.75C3.06 13.5 2.5 12.94 2.5 12.25V4.75C2.5 4.06 3.06 3.5 3.75 3.5ZM2.5 6.6H13.5M5.5 2.2V4.6M10.5 2.2V4.6', mode: 'stroke'},
    {d: circle(5.6, 9.4, 0.8), mode: 'fill'},
  ],
  webhook: [
    {d: `${circle(8, 4.1, 1.55)}${circle(4.1, 11.3, 1.55)}${circle(11.9, 11.3, 1.55)}`, mode: 'stroke'},
    {d: 'M6.75 5.15C5.3 6.3 4.7 8.1 5.05 9.85M5.75 11.95C7.2 12.85 8.85 12.85 10.25 11.95M9.25 5.15C10.7 6.3 11.3 8.1 10.95 9.85', mode: 'stroke'},
  ],
  delegate: [{d: 'M3 3.25H10C10.55 3.25 11 3.7 11 4.25V8.75C11 9.3 10.55 9.75 10 9.75H3C2.45 9.75 2 9.3 2 8.75V4.25C2 3.7 2.45 3.25 3 3.25ZM4.75 12.25H8.25M6.5 9.75V12.25M10.4 12.6L14 9M11.1 9H14V11.9', mode: 'stroke'}],
  custom: [
    {d: 'M7.4 2.4L8.6 6.5L12.7 7.7L8.6 8.9L7.4 13L6.2 8.9L2.1 7.7L6.2 6.5Z', mode: 'stroke'},
    {d: 'M12.6 1.9L13.05 3.15L14.3 3.6L13.05 4.05L12.6 5.3L12.15 4.05L10.9 3.6L12.15 3.15Z', mode: 'fill'},
  ],
  mail: [{d: 'M3.25 3.75H12.75C13.44 3.75 14 4.31 14 5V11C14 11.69 13.44 12.25 12.75 12.25H3.25C2.56 12.25 2 11.69 2 11V5C2 4.31 2.56 3.75 3.25 3.75ZM2.4 4.6L8 8.75L13.6 4.6', mode: 'stroke'}],
  sms: [
    {d: 'M3.25 3H12.75C13.44 3 14 3.56 14 4.25V10C14 10.69 13.44 11.25 12.75 11.25H6.6L4 13.3V11.25H3.25C2.56 11.25 2 10.69 2 10V4.25C2 3.56 2.56 3 3.25 3Z', mode: 'stroke'},
    {d: `${circle(5.4, 7.1, 0.7)}${circle(8, 7.1, 0.7)}${circle(10.6, 7.1, 0.7)}`, mode: 'fill'},
  ],
  call: [{d: 'M5.1 2.5L6.6 2.8C6.95 2.85 7.2 3.15 7.2 3.5L7.35 5.6C7.37 5.9 7.2 6.2 6.9 6.3L5.9 6.75C6.6 8.3 7.7 9.4 9.25 10.1L9.7 9.1C9.8 8.8 10.1 8.63 10.4 8.65L12.5 8.8C12.85 8.8 13.15 9.05 13.2 9.4L13.5 10.9C13.6 11.5 13.2 12.1 12.6 12.2C7.7 13 3 8.3 3.8 3.4C3.9 2.8 4.5 2.4 5.1 2.5Z', mode: 'stroke'}],
  location: [{d: `M8 14C8 14 12.5 9.9 12.5 6.5C12.5 4 10.5 2 8 2C5.5 2 3.5 4 3.5 6.5C3.5 9.9 8 14 8 14Z${circle(8, 6.5, 1.6)}`, mode: 'stroke'}],
  motion: [{d: 'M1.8 8.4H4.6L6.2 4.2L9.2 12L10.9 7.4L11.8 8.4H14.2', mode: 'stroke'}],
  device: [{d: 'M5.25 1.75H10.75C11.44 1.75 12 2.31 12 3V13C12 13.69 11.44 14.25 10.75 14.25H5.25C4.56 14.25 4 13.69 4 13V3C4 2.31 4.56 1.75 5.25 1.75ZM7 12H9', mode: 'stroke'}],
  mac: [{d: 'M3.75 3.5H12.25C12.8 3.5 13.25 3.95 13.25 4.5V10.25H2.75V4.5C2.75 3.95 3.2 3.5 3.75 3.5ZM1.5 12.4H14.5M2.75 10.25L1.5 12.4M13.25 10.25L14.5 12.4', mode: 'stroke'}],
  ambient: [
    {d: 'M5.2 5.6C4 6.9 4 9.1 5.2 10.4M10.8 5.6C12 6.9 12 9.1 10.8 10.4M3.2 3.8C1.1 6.1 1.1 9.9 3.2 12.2M12.8 3.8C14.9 6.1 14.9 9.9 12.8 12.2', mode: 'stroke'},
    {d: circle(8, 8, 1.3), mode: 'fill'},
  ],
  schedule: [{d: `${circle(8, 8, 5.75)}M8 4.9V8L10.2 9.4`, mode: 'stroke'}],
  memory: [{d: 'M6 11.2H10M6.5 13.3H9.5M8 2.3C5.6 2.3 3.9 4.1 3.9 6.3C3.9 7.7 4.6 8.8 5.6 9.5C5.9 9.7 6 10 6 10.3V11.2H10V10.3C10 10 10.1 9.7 10.4 9.5C11.4 8.8 12.1 7.7 12.1 6.3C12.1 4.1 10.4 2.3 8 2.3Z', mode: 'stroke'}],
  thread: [{d: 'M8 2.6C11.1 2.6 13.6 4.7 13.6 7.3C13.6 9.9 11.1 12 8 12C7.3 12 6.6 11.9 6 11.7L3.2 13.1L3.9 10.7C2.9 9.8 2.4 8.6 2.4 7.3C2.4 4.7 4.9 2.6 8 2.6Z', mode: 'stroke'}],
  generic: [{d: 'M8.9 1.9L3.6 9H7.6L7.1 14.1L12.4 7H8.4Z', mode: 'stroke'}],
};

interface SourcePalette {
  /** Brand tile colours; `null` draws the bare mark (GitHub). */
  tile: Record<BrandSource, string | null>;
  /** The mark on a tile, and GitHub's bare mark. */
  mark: Record<BrandSource, string>;
  /** A hairline around tiles where the tile is darker than the surface. */
  rim: string | null;
  glyph: Record<GlyphSource, string>;
}

const WHITE = '#FFFFFF';
const whiteMarks = (github: string): Record<BrandSource, string> => ({
  github, wechat: WHITE, wecom: WHITE, lark: WHITE, slack: WHITE, telegram: WHITE, whatsapp: WHITE, dingtalk: WHITE, qq: WHITE, gmail: WHITE, imessage: WHITE,
});

export const sourcePalette = themed<SourcePalette>(() => getChatAppearance() === 'dark'
  ? {
      tile: {github: null, wechat: '#07B55A', wecom: '#2B8FF0', lark: '#4C80FF', slack: '#5B1E5C', telegram: '#2AABEE', whatsapp: '#22C35E',
        dingtalk: '#3B8CFF', qq: '#1EB8F0', gmail: '#EF5A4C', imessage: '#30D158'},
      mark: whiteMarks('rgba(240,246,252,0.88)'),
      rim: 'rgba(255,255,255,0.14)',
      glyph: {notification: '#FBBF24', calendar: '#F87171', webhook: '#C084FC', delegate: '#38BDF8', custom: '#F472B6', mail: '#60A5FA',
        sms: '#4ADE80', call: '#4ADE80', location: '#34D399', motion: '#FB923C', device: '#94A3B8', mac: '#A1A1AA', ambient: '#2DD4BF',
        schedule: '#818CF8', memory: '#FACC15', thread: '#94A3B8', generic: '#A1A1AA'},
    }
  : {
      tile: {github: null, wechat: '#07C160', wecom: '#0082EF', lark: '#3370FF', slack: '#4A154B', telegram: '#229ED9', whatsapp: '#25D366',
        dingtalk: '#1677FF', qq: '#12B7F5', gmail: '#EA4335', imessage: '#34C759'},
      mark: whiteMarks('#1F2328'),
      rim: null,
      glyph: {notification: '#B45309', calendar: '#DC2626', webhook: '#7C3AED', delegate: '#0284C7', custom: '#DB2777', mail: '#2563EB',
        sms: '#16A34A', call: '#16A34A', location: '#059669', motion: '#EA580C', device: '#475569', mac: '#52525B', ambient: '#0D9488',
        schedule: '#4F46E5', memory: '#CA8A04', thread: '#475569', generic: '#71717A'},
    });

export interface EventSourceIconProps extends EventSourceHint {
  /** A resolved kind; when absent, [source], [appPackage] and [label] are resolved (eventSource.resolveEventSource). */
  kind?: EventSourceKind;
  size?: number;
  /** Draw a line glyph in this colour instead of its tone (brands keep theirs). */
  color?: string;
  testID?: string;
}

export const EventSourceIcon = memo(function EventSourceIcon({kind, source, appPackage, label, size = 14, color, testID}: EventSourceIconProps) {
  // Memoized: subscribe to the appearance so a theme switch repaints the tile and tones.
  useChatAppearance();
  const resolved = kind ?? resolveEventSource({source, appPackage, label});
  const brand = isBrandSource(resolved);
  const tile = brand ? sourcePalette.tile[resolved] : null;
  const ink = brand ? sourcePalette.mark[resolved] : color ?? sourcePalette.glyph[resolved];
  const shapes = brand ? BRAND_SHAPES[resolved] : GLYPH_SHAPES[resolved];
  const cut = tile ?? 'transparent';
  return <Svg testID={testID ?? `event-source-icon-${resolved}`} width={size} height={size} viewBox="0 0 16 16"
    accessibilityElementsHidden importantForAccessibility="no-hide-descendants">
    {tile && <Rect x={0.5} y={0.5} width={15} height={15} rx={3.75} fill={tile}
      {...(sourcePalette.rim ? {stroke: sourcePalette.rim, strokeWidth: 0.75} : {})}/>}
    {shapes.map((shape, i) => {
      const own = shape.color ?? ink;
      const common = {d: shape.d, ...(shape.opacity !== undefined ? {opacity: shape.opacity} : {})};
      switch (shape.mode) {
        case 'stroke':
          return <Path key={i} {...common} fill="none" stroke={own} strokeWidth={shape.width ?? 1.35} strokeLinecap="round" strokeLinejoin="round"/>;
        case 'fill':
          return <Path key={i} {...common} fill={own}/>;
        case 'cut':
          return <Path key={i} {...common} fill={cut}/>;
        case 'fillCut':
          return <Path key={i} {...common} fill={own} stroke={cut} strokeWidth={shape.width ?? 0.9}/>;
      }
    })}
  </Svg>;
});

/**
 * Colours of a status line (FeedStatus) for the surface it sits on. Feed cards are light, but a
 * reply's own status lines in the chat ("Reply updates stopped…", "Reply is arriving…") sit straight
 * on the chat background, which is dark by default: the feed's dark text on a 4 % black fill was
 * nearly invisible there. Each appearance gets semantic pairs that read on its background, with
 * errors in the same error hues as the chat (Material error / on-error-container). Free of React.
 */
export type StatusState = 'info' | 'pending' | 'error' | 'review';
export type StatusAppearance = 'light' | 'dark';
export interface StatusPalette {text: string; icon: string; background: string}

const PALETTES: Record<StatusAppearance, {neutral: StatusPalette; error: StatusPalette}> = {
  light: {
    neutral: {text: 'rgba(0,0,0,0.8)', icon: 'rgba(0,0,0,0.8)', background: 'rgba(0,0,0,0.04)'},
    error: {text: '#8C1D18', icon: '#B3261E', background: '#F9DEDC'},
  },
  dark: {
    neutral: {text: 'rgba(255,255,255,0.86)', icon: 'rgba(255,255,255,0.86)', background: 'rgba(255,255,255,0.08)'},
    error: {text: '#FFDAD6', icon: '#FFB4AB', background: '#402322'},
  },
};

export function statusPalette(state: StatusState, appearance: StatusAppearance = 'light'): StatusPalette {
  const palette = PALETTES[appearance] ?? PALETTES.light;
  return state === 'error' || state === 'review' ? palette.error : palette.neutral;
}

/** Backgrounds the chat can show behind a status line, per appearance (fallback and brightest frost). */
export const CHAT_BACKDROPS: Record<StatusAppearance, readonly string[]> = {
  light: ['#E3E3E3', '#FFFFFF'],
  dark: ['#121212', '#1F1F1F'],
};

type Rgba = [number, number, number, number];

function parse(color: string): Rgba {
  const hex = /^#([0-9a-f]{6})$/i.exec(color);
  if (hex) {
    const n = parseInt(hex[1], 16);
    return [(n >> 16) & 255, (n >> 8) & 255, n & 255, 1];
  }
  const rgba = /^rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*(?:,\s*([\d.]+)\s*)?\)$/i.exec(color);
  if (rgba) return [Number(rgba[1]), Number(rgba[2]), Number(rgba[3]), rgba[4] === undefined ? 1 : Number(rgba[4])];
  throw new Error(`Unsupported colour ${color}`);
}

/** [top] drawn over the opaque [bottom]. */
export function composite(top: string, bottom: string): string {
  const [r, g, b, a] = parse(top), [R, G, B] = parse(bottom);
  const mix = (x: number, y: number) => Math.round(x * a + y * (1 - a));
  return `rgba(${mix(r, R)},${mix(g, G)},${mix(b, B)},1)`;
}

function luminance(color: string): number {
  const [r, g, b] = parse(color).slice(0, 3).map(v => {
    const c = v / 255;
    return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

/** WCAG contrast of [text] on [background] (both drawn over the opaque [backdrop]). */
export function contrast(text: string, background: string, backdrop: string): number {
  const ground = composite(background, backdrop);
  const ink = composite(text, ground);
  const [l1, l2] = [luminance(ink), luminance(ground)].sort((x, y) => y - x);
  return (l1 + 0.05) / (l2 + 0.05);
}

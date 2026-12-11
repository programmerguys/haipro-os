/**
 * Text contrast for feed specs (BUG-0064). Feed cards sit on a light glass surface, and the
 * `surface-*` fills are translucent white meant for dark panels and photos, so a card that puts
 * white `inverse` text on `surface-900` draws white on white. Containers pass down what they
 * paint behind their children; text whose tone would vanish on it uses the matching tone of the
 * other family. Photos (`Cover`, media cards) are left as authored: only the author knows them.
 */
import type {Fill, Tone} from './tokens';

export type Backdrop = 'light' | 'dark' | 'photo';

/** What a container with [fill] paints behind its children, given what it sits on. */
export function backdropFor(fill: Fill | undefined, parent: Backdrop): Backdrop {
  if (fill === 'foreground') return 'dark';
  // White, or white at 80 % or more: light whatever lies beneath.
  if (fill === 'white' || fill === 'surface-900' || fill === 'surface-800') return 'light';
  // Translucent tints keep the backdrop they sit on.
  return parent;
}

const ON_LIGHT: Partial<Record<Tone, Tone>> = {inverse: 'primary', inverseStrong: 'primary', inverseSoft: 'secondary', inverseMuted: 'tertiary'};
const ON_DARK: Partial<Record<Tone, Tone>> = {primary: 'inverse', foreground: 'inverse', secondary: 'inverseSoft', tertiary: 'inverseMuted', muted: 'inverseMuted'};

/** A tone that stays readable on [backdrop]; accents (brand, green, link) are kept. Text defaults to primary. */
export function readableTone(tone: Tone | undefined, backdrop: Backdrop): Tone {
  const requested = tone ?? 'primary';
  if (backdrop === 'light') return ON_LIGHT[requested] ?? requested;
  if (backdrop === 'dark') return ON_DARK[requested] ?? requested;
  return requested;
}

/** Only bundled monochrome glyphs have known colours; photos and app artwork are untouched. */
export function readableIconAsset(src: string, backdrop: Backdrop): string {
  if (backdrop !== 'light') return src;
  const variants: Record<string, string> = {
    'asset:feed/icons/sparkle-white.svg': 'asset:feed/icons/sparkle-dark.svg',
    'asset:feed/icons/lightning-white.svg': 'asset:feed/icons/lightning-dark.svg',
    'asset:feed/icons/play-white.svg': 'asset:feed/icons/play-dark.svg',
  };
  return variants[src] ?? src;
}

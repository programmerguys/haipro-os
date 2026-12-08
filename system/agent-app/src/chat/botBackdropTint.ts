/**
 * Translucent ambient gradient tints for Bot conversations, keyed 1:1 to the eight Bot avatar looks
 * (chat/BotAvatar `BOT_LOOKS` / model/projects `PROJECT_ICONS`).
 *
 * TAKU's own Single Chat passes `null` and keeps the original frosted backdrop untouched. Entering a
 * Bot conversation overlays an airy, diagonal translucent wash derived from that Bot's face & accent
 * hue—finely calibrated per appearance so the underlying cross-window frost stays luminous and text
 * & bubble contrast stay well above WCAG AA.
 *
 * Free of React and React Native so it runs directly in plain Node tests.
 */

export const BOT_TINT_KEYS = ['amber', 'blue', 'coral', 'lavender', 'silver', 'mint', 'pink', 'sage'] as const;
export type BotTintKey = typeof BOT_TINT_KEYS[number];

export type BackdropAppearance = 'dark' | 'light';

export interface BotBackdropStop {
  readonly offset: number;
  readonly color: string;
  readonly opacity: number;
}

export interface BotBackdropGradient {
  readonly key: BotTintKey;
  readonly appearance: BackdropAppearance;
  readonly x1: string;
  readonly y1: string;
  readonly x2: string;
  readonly y2: string;
  readonly stops: readonly [BotBackdropStop, BotBackdropStop, BotBackdropStop];
}

export interface BotTintSource {
  readonly id?: string | null;
  readonly icon?: string | null;
  readonly avatar?: string | null;
  readonly color?: string | null;
}

/** Maps the eight gateway `ProjectIcon` look names to their semantic tint keys. */
export const ICON_TO_TINT = {
  folder: 'amber',
  code: 'blue',
  rocket: 'coral',
  book: 'lavender',
  chart: 'silver',
  bolt: 'mint',
  flask: 'pink',
  globe: 'sage',
} as const satisfies Record<string, BotTintKey>;

const KEY_ALIASES: Readonly<Record<string, BotTintKey>> = {
  amber: 'amber',
  blue: 'blue',
  coral: 'coral',
  lavender: 'lavender',
  silver: 'silver',
  mint: 'mint',
  pink: 'pink',
  sage: 'sage',
  ...ICON_TO_TINT,
};

/** Gentle upper-left skylight angle, aligned with GlassRim's light direction. */
const GRADIENT_ANGLE = {x1: '15%', y1: '0%', x2: '85%', y2: '100%'} as const;

const makeGradient = (
  key: BotTintKey,
  appearance: BackdropAppearance,
  stops: readonly [BotBackdropStop, BotBackdropStop, BotBackdropStop],
): BotBackdropGradient => ({key, appearance, ...GRADIENT_ANGLE, stops});

/**
 * 1:1 light & dark translucent gradient scales for the eight Bot avatar hues.
 *
 * Dark: low-alpha atmospheric washes (<= 0.22 at top, tapering to 0.02 at the composer) over the
 * 88 % black frosted window backdrop, preserving white text & glass contrast.
 * Light: luminous pastel washes (<= 0.30 at top, tapering to 0.04) derived from BotAvatar's soft
 * face tones over the frosted light canvas, staying crisp and never turning muddy.
 */
export const BOT_BACKDROP_TINTS: Readonly<Record<BotTintKey, Readonly<Record<BackdropAppearance, BotBackdropGradient>>>> = {
  amber: {
    dark: makeGradient('amber', 'dark', [
      {offset: 0, color: '#E39A2D', opacity: 0.20},
      {offset: 0.48, color: '#C67F24', opacity: 0.08},
      {offset: 1, color: '#8C5A1C', opacity: 0.02},
    ]),
    light: makeGradient('amber', 'light', [
      {offset: 0, color: '#FFCF78', opacity: 0.30},
      {offset: 0.5, color: '#FFE3B0', opacity: 0.14},
      {offset: 1, color: '#FFF0D4', opacity: 0.04},
    ]),
  },
  blue: {
    dark: makeGradient('blue', 'dark', [
      {offset: 0, color: '#5B87C4', opacity: 0.22},
      {offset: 0.48, color: '#3F6294', opacity: 0.09},
      {offset: 1, color: '#2B4366', opacity: 0.02},
    ]),
    light: makeGradient('blue', 'light', [
      {offset: 0, color: '#9FC0EC', opacity: 0.30},
      {offset: 0.5, color: '#C7DCF5', opacity: 0.14},
      {offset: 1, color: '#E3EEFA', opacity: 0.04},
    ]),
  },
  coral: {
    dark: makeGradient('coral', 'dark', [
      {offset: 0, color: '#E86E42', opacity: 0.20},
      {offset: 0.48, color: '#BA5232', opacity: 0.08},
      {offset: 1, color: '#7D3824', opacity: 0.02},
    ]),
    light: makeGradient('coral', 'light', [
      {offset: 0, color: '#FFAD8A', opacity: 0.28},
      {offset: 0.5, color: '#FFD0BC', opacity: 0.13},
      {offset: 1, color: '#FFE6DC', opacity: 0.04},
    ]),
  },
  lavender: {
    dark: makeGradient('lavender', 'dark', [
      {offset: 0, color: '#8A72D1', opacity: 0.22},
      {offset: 0.48, color: '#634F9E', opacity: 0.09},
      {offset: 1, color: '#41346B', opacity: 0.02},
    ]),
    light: makeGradient('lavender', 'light', [
      {offset: 0, color: '#BFAEEB', opacity: 0.30},
      {offset: 0.5, color: '#DCD2F5', opacity: 0.14},
      {offset: 1, color: '#EDE8FA', opacity: 0.04},
    ]),
  },
  silver: {
    dark: makeGradient('silver', 'dark', [
      {offset: 0, color: '#9CA4B2', opacity: 0.18},
      {offset: 0.48, color: '#747C8A', opacity: 0.08},
      {offset: 1, color: '#4C525C', opacity: 0.02},
    ]),
    light: makeGradient('silver', 'light', [
      {offset: 0, color: '#B8C0CC', opacity: 0.28},
      {offset: 0.5, color: '#D4DAE3', opacity: 0.13},
      {offset: 1, color: '#E8ECF2', opacity: 0.04},
    ]),
  },
  mint: {
    dark: makeGradient('mint', 'dark', [
      {offset: 0, color: '#36A37B', opacity: 0.20},
      {offset: 0.48, color: '#25785A', opacity: 0.08},
      {offset: 1, color: '#194F3C', opacity: 0.02},
    ]),
    light: makeGradient('mint', 'light', [
      {offset: 0, color: '#8FD9BC', opacity: 0.28},
      {offset: 0.5, color: '#C0EBDA', opacity: 0.13},
      {offset: 1, color: '#DFF5EC', opacity: 0.04},
    ]),
  },
  pink: {
    dark: makeGradient('pink', 'dark', [
      {offset: 0, color: '#D9627F', opacity: 0.20},
      {offset: 0.48, color: '#A6455E', opacity: 0.08},
      {offset: 1, color: '#6E2E3F', opacity: 0.02},
    ]),
    light: makeGradient('pink', 'light', [
      {offset: 0, color: '#F2A7B9', opacity: 0.28},
      {offset: 0.5, color: '#F8CDD7', opacity: 0.13},
      {offset: 1, color: '#FCE4EA', opacity: 0.04},
    ]),
  },
  sage: {
    dark: makeGradient('sage', 'dark', [
      {offset: 0, color: '#7E9E46', opacity: 0.20},
      {offset: 0.48, color: '#5C7532', opacity: 0.08},
      {offset: 1, color: '#3E4F22', opacity: 0.02},
    ]),
    light: makeGradient('sage', 'light', [
      {offset: 0, color: '#BDD188', opacity: 0.28},
      {offset: 0.5, color: '#DCE6BC', opacity: 0.13},
      {offset: 1, color: '#EDF2DC', opacity: 0.04},
    ]),
  },
};

function parseTintAlias(raw: string | null | undefined): BotTintKey | null {
  if (typeof raw !== 'string') return null;
  const normalized = raw.trim().toLowerCase();
  return normalized ? KEY_ALIASES[normalized] ?? null : null;
}

/** Deterministic FNV-1a 32-bit hash so a Bot without an explicit look keeps a stable hue. */
function hashTintKey(id: string): BotTintKey {
  let hash = 0x811c9dc5;
  for (let i = 0; i < id.length; i += 1) {
    hash ^= id.charCodeAt(i);
    hash = Math.imul(hash, 0x01000193);
  }
  return BOT_TINT_KEYS[(hash >>> 0) % BOT_TINT_KEYS.length];
}

/**
 * Resolves a Bot's tint key from explicit `color` / `avatar` / `icon` fields, falling back to a
 * deterministic hash of `id` (or `'amber'`, matching `BOT_LOOKS.folder`, when `id` is absent).
 * Returns `null` for `null` / `undefined` (Single Chat / TAKU), keeping the default backdrop.
 */
export function resolveBotTintKey(source: BotTintSource | null | undefined): BotTintKey | null {
  if (source == null) return null;
  const explicit = parseTintAlias(source.color) ?? parseTintAlias(source.avatar) ?? parseTintAlias(source.icon);
  if (explicit) return explicit;
  const id = typeof source.id === 'string' ? source.id.trim() : '';
  return id ? hashTintKey(id) : 'amber';
}

/**
 * Returns the translucent gradient for [source] under [appearance], or `null` when [source] is
 * `null` / `undefined` (TAKU Single Chat stays on the original default translucent backdrop).
 */
export function botBackdropGradient(
  source: BotTintSource | null | undefined,
  appearance: BackdropAppearance,
): BotBackdropGradient | null {
  const key = resolveBotTintKey(source);
  return key ? BOT_BACKDROP_TINTS[key][appearance] : null;
}

/**
 * Figma "Taku Mobile OS" roles: dark translucent Taku Home, chat and Live Talk.
 * The legacy light palette preserves native Tokens.kt / Theme.kt values for light controls.
 *
 * The chat has two backgrounds (Taku AI settings → Appearance, `Settings.Secure`
 * `taku_chat_appearance`): Dark (Figma 300:661, the default) and Light (the earlier light chat).
 * [chatColors] and [chatBlur] always read the active one, and [themedStyles] builds each sheet per
 * appearance, so screens keep their usual `chatColors.x` / `styles.x` and follow a switch on their
 * next render (the chat remounts on a switch; see AgentScreen).
 */
import {useSyncExternalStore} from 'react';
import type {TextStyle} from 'react-native';

const content = (a: number) => `rgba(0,0,0,${a})`;
const surface = (a: number) => `rgba(255,255,255,${a})`;

export const homeColors = {
  textPrimary: content(0.92), textSecondary: content(0.8), textTertiary: content(0.64), textPlaceholder: content(0.48),
  textError: '#B3261E', textOnInverse: '#FFFFFF',
  icon: '#1B1B1B', iconOnInverse: '#FFFFFF', iconDisabled: content(0.16),
  bubble: content(0.06), composer: surface(0.92), chip: '#FFFFFF', placeholder: content(0.36),
  surfaceRaised: surface(0.8), surfaceGlass: surface(0.48), fillControl: content(0.08), hairline: content(0.08),
  inverse: '#1B1B1B', send: '#FF5A1F', shadow: content(0.16),
  /**
   * Taku Bot (sidebar 0-0 1725:3040): a Main/Surface/Secondary face with Main/Foreground eyes; its
   * badge is cut from the face by a Content/800 ring, Main/Foreground while working and Main/Brand
   * for a new message.
   */
  botFace: '#F1F1F3', botBorder: content(0.14), botInk: '#1B1B1B', botRing: content(0.8), brand: '#FF5A1F',
  /** Floating chrome (title-row buttons, composer menus); the light chat keeps its white glass. */
  glass: surface(0.8),
  /** Chat Polish 2-x / 3-x: current row, dialog scrim, field inset, primary pill and destructive text. */
  selection: content(0.06), scrim: content(0.48), fieldInset: content(0.06),
  pill: '#1B1B1B', pillText: '#FFFFFF', destructive: '#D7263D',
  /** Under the window blur (Surface/400) and the opaque fallback (Main/Canvas). */
  backdropTint: surface(0.24), backdropFallback: '#E3E3E3',
  /** Surface/400 as the window's #AARRGGBB tint under the system blur. */
  backdropTintArgb: '#3DFFFFFF',
};

/**
 * Figma 300:661 / 297:433, "Single Chat Flow" 1725:1971 / 1725:5440. The backdrop is the design's
 * "backdrop blur" layer: Content/900 (92 % black) over a moderate blur (GLASS frost 24, σ 12; the
 * earlier frames' render fit σ 12–16). A lighter tint over a far heavier blur averaged bright
 * wallpapers into flat grey.
 */
const dark = {
  ...homeColors,
  textPrimary: surface(0.92), textSecondary: surface(0.8), textTertiary: surface(0.64), textPlaceholder: surface(0.48),
  textError: '#FFB4AB', icon: '#FFFFFF', iconDisabled: surface(0.16),
  bubble: surface(0.8), assistantBubble: surface(0.06), userText: content(0.8),
  // Chat Polish 1-0: title-row buttons, the composer and its menus share one #202020 / 64 % glass.
  composer: 'rgba(32,32,32,0.64)', glass: 'rgba(32,32,32,0.64)', chip: surface(0.08), placeholder: surface(0.36),
  // 2-1 current row Surface/100; 3-1-2 / 3-3 overlay Content/800; 1-2 field Content/500; white pill; #FF4856.
  selection: surface(0.06), scrim: content(0.8), fieldInset: content(0.36), pill: '#FFFFFF', pillText: '#1B1B1B', destructive: '#FF4856',
  surfaceRaised: '#262626', surfaceGlass: surface(0.08), fillControl: surface(0.08), hairline: surface(0.16),
  // One native tint over the existing cross-window blur, never another opaque React layer.
  // 88 % rather than the design's Content/900 (92 %): a trial so a little more of what lies behind
  // shows through the frost (#E0 = 224/255).
  backdropTint: content(0.88), backdropTintArgb: '#E0000000', backdropFallback: '#121212',
  errorSurface: '#402322',
  /** Stop: a solid Main/Surface/Default disc with a Main/Foreground square, clear on the dark glass. */
  stopFill: '#FFFFFF', stopGlyph: '#1B1B1B',
  /** Reaction badge (300:682): Surface/50 glass inside a 2 dp Content/900 ring that cuts it from the bubble. */
  reactionFill: surface(0.04), reactionRing: content(0.92),
  /**
   * Task status (Zile's Single Chat wireframe, sampled from its frames): amber where a Task waits
   * for the user, blue-grey while it works. The only two hues the chat adds; a finished Task is
   * plain tertiary text.
   */
  statusAttention: '#F4C275', statusProgress: '#B5D0EE',
  /** The Task card's outline. */
  cardOutline: surface(0.1),
  /** The choice being sent from a Task card: the user bubble's own pair. */
  chosen: surface(0.8), onChosen: content(0.8),
  /**
   * Taku Bot's first-person bubble under the title: solid, never glass, so the conversation never
   * reads through it; the raised surface of the title row's own theme with a hairline edge.
   */
  avatarBubble: '#262626', avatarBubbleEdge: surface(0.16),
  /** Small floating panels (the Task list's filter): solid like the bubble, so the list never reads through. */
  popover: '#242424',
  /**
   * Delegation cards: one restrained mark colour per agent family (warm terracotta for Claude, cool
   * teal for Codex, indigo for Gemini), used only for the small mark and never for text, plus the
   * two finished states. A cancelled run is plain tertiary.
   */
  markClaude: '#E08A68', markCodex: '#4CC3B0', markGemini: '#8E9BFF', statusDone: '#8FD19E', statusFailed: '#FFB4AB',
};

export type ChatColors = typeof dark;

/**
 * The earlier light chat (taku-os-legacy vela/TAKU-new-UI b8a1368c92): Surface/400 over the window
 * blur, Main/Canvas where the device cannot blur, dark text. Its user bubble is Content/100 with
 * Content/800 text; replies, now in bubbles, sit on Surface/600 glass.
 */
const light: ChatColors = {
  ...homeColors,
  bubble: content(0.06), assistantBubble: surface(0.48), userText: content(0.8),
  errorSurface: '#F9DEDC',
  /** On the light background the stop disc inverts: Main/Foreground with a white square. */
  stopFill: '#1B1B1B', stopGlyph: '#FFFFFF',
  /** On the light background the ring is the light canvas and the badge a white glass. */
  reactionFill: surface(0.8), reactionRing: '#E3E3E3',
  /** The same two statuses, deepened to read on the light canvas. */
  statusAttention: '#8A5008', statusProgress: '#3F6189',
  cardOutline: content(0.08), scrim: content(0.32),
  chosen: '#1B1B1B', onChosen: '#FFFFFF',
  avatarBubble: '#FFFFFF', avatarBubbleEdge: content(0.12),
  popover: '#FFFFFF',
  /** The same marks and states, deepened to read on the light canvas. */
  markClaude: '#B4532F', markCodex: '#0E7A6A', markGemini: '#4452C9', statusDone: '#2E7D46', statusFailed: '#B3261E',
};

export type ChatAppearance = 'dark' | 'light';
const palettes: Record<ChatAppearance, ChatColors> = {dark, light};

let active: ChatAppearance = 'dark';
const listeners = new Set<() => void>();

export const getChatAppearance = (): ChatAppearance => active;

/** Applies [next] to every chat surface; the stored setting is changed through native/chatAppearance. */
export function applyChatAppearance(next: ChatAppearance): void {
  if (next === active) return;
  active = next;
  for (const listener of listeners) listener();
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}

/** The active appearance; re-renders the caller when it changes. */
export const useChatAppearance = (): ChatAppearance => useSyncExternalStore(subscribe, getChatAppearance);

/** A read-only view whose properties always come from the active appearance's value. */
function live<T extends object>(pick: () => T): T {
  return new Proxy({} as T, {
    get: (_, key) => (pick() as Record<PropertyKey, unknown>)[key],
    has: (_, key) => key in pick(),
    ownKeys: () => Reflect.ownKeys(pick()),
    getOwnPropertyDescriptor: (_, key) => {
      const value = (pick() as Record<PropertyKey, unknown>)[key];
      return value === undefined && !(key in pick()) ? undefined : {value, enumerable: true, configurable: true, writable: false};
    },
  });
}

/** The active appearance's palette. */
export const chatColors: ChatColors = live(() => palettes[active]);

/**
 * A value derived from [chatColors] (a style sheet, a colour map), built once per appearance on
 * first use and read through like the plain object.
 */
export function themed<T extends object>(build: () => T): T {
  const built: Partial<Record<ChatAppearance, T>> = {};
  return live(() => built[active] ??= build());
}

/** `StyleSheet.create` for chat surfaces: one sheet per appearance, the active one read through. */
export const themedStyles = themed;

/**
 * 2-1 blur σ (dp; Figma blur R = 2σ) for the active background: the chat window's system backdrop
 * blur, the only blur over what lies behind the chat, the list's progressive edge blur, the
 * list blur under the long-press menu (0-3 Overlay, backdrop-blur 4) and the conversation behind
 * the composer's "+" menu (1-1 1725:2101, GLASS frost 24).
 */
export const chatBlur = live(() => blurs[active]);
const blurs: Record<ChatAppearance, {backdropSigma: number; edgeSigma: number; chromeSigma: number; menuSigma: number; glassSigma: number}> = {
  // Dark: the "backdrop blur" layer's GLASS frost of 24 ("Single Chat Flow" 1-0 1725:1971, side
  // task 1725:5440), σ 12. What lies behind stays faintly legible under the 88 % tint; σ 16
  // averaged it into an even, solid-looking black.
  // 1725:5516 / 5684: progressive R48 at the chrome, distinct from body frost R24.
  dark: {backdropSigma: 12, edgeSigma: 12, chromeSigma: 24, menuSigma: 4, glassSigma: 12},
  // Light: the earlier light chat's Backdrop Blur/3xl (R128), a frosted white; the chrome edges
  // blur as strongly as Dark's (R48), so text under the title row and composer stays out of the way.
  light: {backdropSigma: 64, edgeSigma: 12, chromeSigma: 24, menuSigma: 4, glassSigma: 12},
};

/**
 * The main conversation's name, wherever it is a title or a destination: the chat's title row, the
 * drawer and the composer. A Task shows its own title instead. Running text still says "Taku".
 */
export const chatTitle = 'TAKU';

/**
 * Figma 2-1 geometry (dp); `strip` is the room the pinned Task row takes under the title: the
 * conversation starts 80 dp below the title row (1-0 1725:1974; 60 dp capsules, 20 dp below).
 */
export const chatMetrics = {side: 16, header: 64, itemGap: 24, replyGap: 12, composerBottom: 40, bubbleMinInset: 48, bubblePadding: 8, composerMax: 380, strip: 80};

/** The reply bubble's widest outer width on a [windowWidth] dp screen: both list gutters and the 48 dp opposite inset. */
export function assistantBubbleMaxWidth(windowWidth: number): number {
  return Math.max(0, windowWidth - chatMetrics.side * 2 - chatMetrics.bubbleMinInset);
}

/** The widest content (Markdown, inline chips) a reply bubble can hold: its widest outer width less its padding. */
export function assistantBubbleContentWidth(windowWidth: number): number {
  return Math.max(0, assistantBubbleMaxWidth(windowWidth) - chatMetrics.bubblePadding * 2);
}

/** Motion: the sidebar's push in and out (the drawer's curve, kept quick) and the shared press fade. */
export const chatMotion = {drawerMs: 280, drawerCloseMs: 220, drawerEase: [0.22, 1, 0.36, 1] as const, colorMs: 200};

type Weight = 'regular' | 'medium';
const latin = {regular: 'TakuBody', medium: 'TakuBodyMedium'};
const han = {regular: 'TakuChinese', medium: 'TakuChineseMedium'};

/** Taku type scale (Theme.kt): size, line-height multiplier, -1% tracking. */
function style(size: number, line: number, weight: Weight, chinese: boolean): TextStyle {
  return {fontFamily: (chinese ? han : latin)[weight], fontSize: size, lineHeight: Math.round(size * line * 10) / 10,
    letterSpacing: chinese ? 0 : -size / 100, includeFontPadding: false, color: chatColors.textPrimary};
}

/** Space Grotesk headings: md 16 (0 %), xl 24 (−1 %), 2xl 32 (−2 %); line height 1.05. */
function heading(size: number, tracking: number, chinese: boolean): TextStyle {
  return {fontFamily: chinese ? han.regular : 'TakuDisplay', fontSize: size, lineHeight: Math.round(size * 1.05 * 10) / 10,
    letterSpacing: chinese ? 0 : -size * tracking, includeFontPadding: false, color: chatColors.textPrimary};
}

export const chatType = {
  headingMd: (chinese = false) => heading(16, 0, chinese),
  headingXl: (chinese = false) => heading(24, 0.01, chinese),
  heading2xl: (chinese = false) => heading(32, 0.02, chinese),
  headingLg: (chinese = false): TextStyle => ({...style(20, 1.05, 'regular', chinese), fontFamily: chinese ? han.regular : 'TakuDisplay'}),
  bodyXl: (chinese = false) => style(18, 1.55, 'regular', chinese),
  bodyXlMedium: (chinese = false) => style(18, 1.55, 'medium', chinese),
  bodyLg: (chinese = false) => style(16, 1.5, 'regular', chinese),
  bodyLgMedium: (chinese = false) => style(16, 1.5, 'medium', chinese),
  bodyMd: (chinese = false) => style(14, 1.42, 'regular', chinese),
  bodyMdMedium: (chinese = false) => style(14, 1.42, 'medium', chinese),
  bodySm: (chinese = false) => style(12, 1.3, 'regular', chinese),
  bodySmMedium: (chinese = false) => style(12, 1.3, 'medium', chinese),
};

export const homeType = Object.fromEntries(Object.entries(chatType).map(([key, fn]) => [key, (chinese = false) => ({...fn(chinese), color: homeColors.textPrimary})])) as typeof chatType;

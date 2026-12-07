/**
 * Taku Bot's face in the chat's title row, as pure data for TakuHeaderFace (and its tests):
 *
 * - the short line it says beside its face (「想一下…」, "On it…"): the sidebar keeps the full first-person
 *   sentence (avatarLineText); the title row only has the gap between its face and its buttons, so it says
 *   a word or two, never a file name;
 * - which side of the face that line sits on: alternating, pseudo-randomly, each time a new line appears,
 *   but always the side where it fits (the right gap is narrower: the All Tasks button sits there);
 * - the small prop beside the face that shows what it is doing (a book while it reads, a pen while it
 *   writes, a `>_` while it runs a command…), tucked into the face's lower corner on the side away from
 *   the line, so the two never meet.
 */
import type {Language} from '../i18n/index.ts';
import type {AvatarLine, AvatarMood} from './avatarExpression.ts';

/** The title row's short lines: at most 5 characters in Chinese, 10 in English, so they fit beside the face. */
export const HEADER_LINES: Record<Language, Record<AvatarLine, string>> = {
  zh: {
    read: '翻翻看', write: '改一改', note: '记一下', run: '在跑了', phone: '点点看', computer: '电脑上', delegate: '交给Mac',
    delegateCheck: '问问Mac', search: '在查了', recall: '回想下', notice: '咦？', think: '想一下…', tidy: '理一理', check: '看一遍',
    helper: '找帮手', tool: '稍等下', done: '搞定！', stuck: '嗯…',
  },
  en: {
    read: 'Reading…', write: 'Editing…', note: 'Noting…', run: 'On it…', phone: 'Tapping…', computer: 'On the Mac', delegate: 'To the Mac',
    delegateCheck: 'Asking Mac', search: 'Checking…', recall: 'Hmm…', notice: 'Oh?', think: 'Thinking…', tidy: 'Tidying…', check: 'Checking…',
    helper: 'Helper…', tool: 'One sec…', done: 'Done!', stuck: 'Hmm…',
  },
};

/** The short line beside the title-row face, or '' when the face says nothing (idle, or its words are streaming). */
export function headerLineText(mood: AvatarMood, language: Language): string {
  return mood.line ? HEADER_LINES[language][mood.line] : '';
}

export type FaceSide = 'left' | 'right';

/** The title row's geometry (dp): the face is centred, a 40 dp button on the left, [rightButtons] of them on the right. */
export const HEADER_FACE = 40;
export const HEADER_BUTTON = 40;
export const HEADER_BUTTON_GAP = 8;
/** Between the face and its line (the line's little tail lives here), and between the line and a button. */
export const BUBBLE_FACE_GAP = 8;
export const BUBBLE_BUTTON_GAP = 6;
export const BUBBLE_PADDING = 8;
/** The line's capsule height: well inside the 64 dp row, centred on the face. */
export const HEADER_BUBBLE_HEIGHT = 24;

/** How wide the line may be on each side of the face, for a screen [width] with [rightButtons] on the right. */
export function bubbleRoom(width: number, side: number, rightButtons: number): Record<FaceSide, number> {
  const half = width / 2 - HEADER_FACE / 2 - BUBBLE_FACE_GAP - BUBBLE_BUTTON_GAP;
  const buttons = (count: number) => side + count * HEADER_BUTTON + Math.max(0, count - 1) * HEADER_BUTTON_GAP;
  return {left: Math.max(0, Math.floor(half - buttons(1))), right: Math.max(0, Math.floor(half - buttons(rightButtons)))};
}

/** A cautious estimate of the capsule's width for [text] at 12 sp ([fontScale] for the phone's text size). */
export function estimateBubbleWidth(text: string, fontScale = 1): number {
  let units = 0;
  for (const char of text) units += /[　-鿿＀-￯]/.test(char) ? 12.5 : /[A-Z]/.test(char) ? 8 : 6.6;
  return Math.ceil(units * fontScale + BUBBLE_PADDING * 2);
}

/** A small integer hash, so the side looks random but the same line in the same turn always lands in the same place. */
function hash(value: string): number {
  let h = 2166136261;
  for (let i = 0; i < value.length; i++) h = Math.imul(h ^ value.charCodeAt(i), 16777619);
  return h >>> 0;
}

/**
 * Which side of the face the [seq]th line ([text]) sits on: pseudo-random (alternating more often than not),
 * but the side it fits on when only one does, and the roomier one when neither does (it is then shortened
 * with an ellipsis).
 */
export function bubbleSide(seq: number, text: string, room: Record<FaceSide, number>, fontScale = 1): FaceSide {
  const wanted: FaceSide = hash(`${seq}:${text}`) % 3 === 0 ? (seq % 2 ? 'left' : 'right') : (seq % 2 ? 'right' : 'left');
  const width = estimateBubbleWidth(text, fontScale);
  const fits = (side: FaceSide) => width <= room[side];
  if (fits(wanted)) return wanted;
  const other: FaceSide = wanted === 'left' ? 'right' : 'left';
  if (fits(other)) return other;
  return room.left >= room.right ? 'left' : 'right';
}

// ---- The prop ------------------------------------------------------------------------------------

/** What Taku holds beside its face while it works. */
export type TakuProp = 'book' | 'pen' | 'terminal' | 'magnifier' | 'thought' | 'gear' | 'bolt' | 'sparkles';
export const TAKU_PROPS: readonly TakuProp[] = ['book', 'pen', 'terminal', 'magnifier', 'thought', 'gear', 'bolt', 'sparkles'];

/**
 * The prop for a mood, or null (idle, noticing, confused: the eyes say it). A generic tool call shows the gear
 * even though its face is `running`; recalling past chats leafs through the book.
 */
export function takuPropFor(mood: AvatarMood): TakuProp | null {
  if (mood.line === 'tool' || mood.line === 'helper') return 'gear';
  switch (mood.expression) {
    case 'reading': case 'recalling': return 'book';
    case 'writing': return 'pen';
    case 'running': return 'terminal';
    case 'searching': return 'magnifier';
    case 'thinking': return 'thought';
    case 'computer': return 'gear';
    case 'phone': return 'bolt';
    case 'happy': return 'sparkles';
    default: return null;
  }
}

/** The prop's own size and how far it runs past the face's corner (dp): inside the 64 dp row, clear of the line. */
export const PROP_SIZE = 16;
export const PROP_OVERHANG = 7;

/**
 * Where the eyes look while holding [prop] on [side] (an offset added to the pose's gaze, dp on the 80 dp face):
 * down at the book or the pen, toward the terminal or the lens; the thought, the gear and the sparkles keep the pose.
 */
export function propGaze(prop: TakuProp | null, side: FaceSide): {x: number; y: number} {
  const toward = side === 'left' ? -1 : 1;
  switch (prop) {
    case 'book': return {x: toward * 5, y: 6};
    case 'pen': return {x: toward * 6 + 10, y: 4};
    case 'terminal': return {x: toward * 4, y: 3};
    case 'magnifier': return {x: toward * 3, y: 0};
    default: return {x: 0, y: 0};
  }
}

/** The face leans a few degrees toward a pen or a book, as one does over work in hand. */
export function propLean(prop: TakuProp | null, side: FaceSide): number {
  const toward = side === 'left' ? -1 : 1;
  return prop === 'pen' ? toward * 6 : prop === 'book' ? toward * 3 : 0;
}

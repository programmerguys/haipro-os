/**
 * Taku Bot's face in the chat's title row, as pure data for TakuHeaderFace (and its tests):
 *
 * - the short line it says beside its face (「我想一下…」, "Let me think…"): the sidebar keeps the full
 *   first-person sentence (avatarLineText); the title row sits in the gap between its face and its buttons,
 *   wrapping across up to two compact lines so natural phrasing fits without clipping to a single character;
 * - which side of the face that line sits on: alternating, pseudo-randomly, each time a new line appears,
 *   but always the side where it fits within two lines (the right gap is narrower: the All Tasks button sits there);
 * - the small prop beside the face that shows what it is doing (a book while it reads, a pen while it
 *   writes, a `>_` while it runs a command…), tucked into the face's lower corner on the side away from
 *   the line, so the two never meet.
 */
import type {Language} from '../i18n/index.ts';
import type {AvatarLine, AvatarMood} from './avatarExpression.ts';

/** The title row's short lines: natural 4–8 Chinese chars (or compact English), fitting comfortably in 1–2 lines. */
export const HEADER_LINES: Record<Language, Record<AvatarLine, string>> = {
  zh: {
    read: '正在翻文件看…', write: '正在帮你改代码…', note: '帮你记一下…', run: '跑个命令试试', phone: '在手机上点点看',
    computer: '在电脑上处理中', delegate: '交给 Mac 去跑了', delegateCheck: '问问 Mac 进度…', search: '在帮你找资料…',
    recall: '让我想想之前…', notice: '咦，收到新消息', think: '我想一下…', tidy: '先帮你理一理…', check: '查一下代码马上好',
    helper: '叫个帮手一起看', tool: '正在处理稍等下', done: '快搞定了！', stuck: '嗯…有点卡住了',
  },
  en: {
    read: 'Reading files…', write: 'Editing code…', note: 'Taking a note…', run: 'Running a check…', phone: 'Tapping on phone…',
    computer: 'Working on Mac…', delegate: 'Sent to the Mac', delegateCheck: 'Checking Mac…', search: 'Looking it up…',
    recall: 'Thinking back…', notice: 'Oh, new update', think: 'Let me think…', tidy: 'Tidying this up…', check: 'Checking code…',
    helper: 'Calling a helper…', tool: 'One moment…', done: 'All done!', stuck: 'Hmm, stuck…',
  },
};

/** The short line beside the title-row face, or '' when the face says nothing (idle, or its words are streaming). */
export function headerLineText(mood: AvatarMood, language: Language): string {
  return mood.line ? HEADER_LINES[language][mood.line] : '';
}

export type FaceSide = 'left' | 'right';

/** The title row's geometry (dp): 64 dp tall, face centred, one 40 dp button on the left, [rightButtons] on the right. */
export const HEADER_ROW_HEIGHT = 64;
export const HEADER_FACE = 40;
export const HEADER_BUTTON = 40;
export const HEADER_BUTTON_GAP = 8;
/** Compact gaps between the face, its bubble and the buttons so both sides stay roomy without touching. */
export const BUBBLE_FACE_GAP = 5;
export const BUBBLE_BUTTON_GAP = 3;
export const BUBBLE_PADDING = 8;
export const BUBBLE_PADDING_Y = 4;
/** Compact 2-line bubble typography & chrome: 1 line ~24 dp, 2 lines ~36 dp, always inside the 64 dp title row. */
export const HEADER_BUBBLE_FONT_SIZE = 11;
export const HEADER_BUBBLE_LINE_HEIGHT = 14;
export const HEADER_BUBBLE_MAX_LINES = 2;
export const HEADER_BUBBLE_MIN_HEIGHT = 24;
export const HEADER_BUBBLE_RADIUS = 12;
export const HEADER_BUBBLE_HEIGHT = HEADER_BUBBLE_MIN_HEIGHT;

/** How wide the line may be on each side of the face, for a screen [width] with [rightButtons] on the right. */
export function bubbleRoom(width: number, side: number, rightButtons: number): Record<FaceSide, number> {
  const half = width / 2 - HEADER_FACE / 2 - BUBBLE_FACE_GAP - BUBBLE_BUTTON_GAP;
  const buttons = (count: number) => side + count * HEADER_BUTTON + Math.max(0, count - 1) * HEADER_BUTTON_GAP;
  return {left: Math.max(0, Math.floor(half - buttons(1))), right: Math.max(0, Math.floor(half - buttons(rightButtons)))};
}

/** A cautious estimate of [text]'s single-line advance width at 11 sp ([fontScale] for the phone's text size). */
export function estimateTextWidth(text: string, fontScale = 1): number {
  let units = 0;
  for (const char of text) {
    units += /[\u3000-\u9FFF\uFF00-\uFFEF]/.test(char) ? 11.5
      : char === '…' ? 11
      : /[A-Z]/.test(char) ? 7.5
      : 6.2;
  }
  return Math.ceil(units * fontScale);
}

/** A cautious estimate of the bubble's single-line width for [text] at 11 sp ([fontScale] for the phone's text size). */
export function estimateBubbleWidth(text: string, fontScale = 1): number {
  return estimateTextWidth(text, fontScale) + BUBBLE_PADDING * 2;
}

/**
 * Whether [text] fits cleanly inside a bubble of [roomWidth] dp across up to [maxLines] lines without
 * ellipsizing: accounts for horizontal padding, border, line-wrap slack and unbreakable Latin words.
 */
export function fitsInBubble(text: string, roomWidth: number, fontScale = 1, maxLines = HEADER_BUBBLE_MAX_LINES): boolean {
  const inner = roomWidth - BUBBLE_PADDING * 2 - 2;
  if (inner <= 0) return false;
  const textWidth = estimateTextWidth(text, fontScale);
  if (textWidth <= inner) return true;
  if (maxLines <= 1) return false;
  // Require room for at least ~2 CJK characters per line so wrapped text never stacks into single-char columns.
  if (inner < Math.ceil(23 * fontScale)) return false;
  // An unbreakable Latin/ASCII token wider than one line would still truncate even with two lines.
  for (const word of text.match(/[A-Za-z0-9'’.-]+…?/g) ?? []) {
    if (estimateTextWidth(word, fontScale) > inner) return false;
  }
  return textWidth <= inner * maxLines * 0.85;
}

/** A small integer hash, so the side looks random but the same line in the same turn always lands in the same place. */
function hash(value: string): number {
  let h = 2166136261;
  for (let i = 0; i < value.length; i++) h = Math.imul(h ^ value.charCodeAt(i), 16777619);
  return h >>> 0;
}

/**
 * Which side of the face the [seq]th line ([text]) sits on: pseudo-random (alternating more often than not),
 * always choosing a side where [text] fits within two lines, and the roomier one when neither does.
 */
export function bubbleSide(seq: number, text: string, room: Record<FaceSide, number>, fontScale = 1): FaceSide {
  const wanted: FaceSide = hash(`${seq}:${text}`) % 3 === 0 ? (seq % 2 ? 'left' : 'right') : (seq % 2 ? 'right' : 'left');
  const fits = (side: FaceSide) => fitsInBubble(text, room[side], fontScale);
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

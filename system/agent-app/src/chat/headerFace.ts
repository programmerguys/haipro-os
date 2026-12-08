/**
 * Taku Bot's face in the chat's title row, as pure data for TakuHeaderFace (and its tests):
 *
 * - the short line it says beside its face (「正在思考…」, "Thinking…"): the sidebar keeps the full
 *   first-person sentence (avatarLineText); the title row sits in the gap between its face and its buttons,
 *   wrapping across up to two compact lines so natural phrasing fits without clipping to a single character;
 * - which side of the face that line sits on: alternating, pseudo-randomly, each time a new line appears,
 *   always choosing a side where it fits within two lines (with one button on each side, both gaps are symmetric).
 *
 * The face itself stays clean and unornamented (no corner discs, thought bubbles, or floating stickers);
 * thinking and working states are carried purely by the bean eyes' restrained intrinsic motion plus this
 * concise status capsule beside it.
 */
import type {Language} from '../i18n/index.ts';
import type {AvatarLine, AvatarMood} from './avatarExpression.ts';

/** The title row's short lines: calm, restrained 4–9 Chinese chars (or compact English), fitting in 1–2 lines. */
export const HEADER_LINES: Record<Language, Record<AvatarLine, string>> = {
  zh: {
    read: '正在看文件…', write: '正在改代码…', note: '正在记下来…', run: '正在运行命令…', phone: '正在操作手机…',
    computer: '正在电脑上处理…', delegate: '正在派任务…', delegateCheck: '正在查任务进度…', search: '正在查资料…',
    recall: '正在翻记录…', notice: '收到新消息', think: '正在思考…', tidy: '正在整理思路…', check: '正在查项目…',
    helper: '正在协同处理…', tool: '正在处理…', done: '已处理好', stuck: '遇到点问题，再看看',
  },
  en: {
    read: 'Reading files…', write: 'Editing code…', note: 'Taking a note…', run: 'Running command…', phone: 'Using phone…',
    computer: 'Working on Mac…', delegate: 'Dispatching task…', delegateCheck: 'Checking progress…', search: 'Looking it up…',
    recall: 'Checking history…', notice: 'New update', think: 'Thinking…', tidy: 'Organizing…', check: 'Checking project…',
    helper: 'Coordinating…', tool: 'Working on it…', done: 'All set', stuck: 'Hit a snag…',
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

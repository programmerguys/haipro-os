/**
 * When the conversation says what time it is, iMessage-style: a quiet centred line above a message, never a stamp
 * on every bubble. A line opens the conversation's first timed message, a new calendar day, and any message that
 * comes five minutes or more after the one before it. Each message's own minute stays out of sight until the user
 * slides the list to the left (`MessageTimeSeparator.tsx`).
 *
 * Pure data and text, so it is tested without a renderer. All calendar arithmetic is in the device's local time.
 */

/** A gap this long (or longer) between two messages opens a new time line. */
export const TIME_GAP_MS = 5 * 60_000;

export type TimeLanguage = 'zh' | 'en';

/** The fields of a chat row this module reads (a `MessageBlock` / `ChatMessageBlock` fits). */
export interface TimedRow {
  id: string;
  turnId?: string;
  role?: 'user' | 'assistant';
  startedAtMs?: number;
  completedAtMs?: number;
}

const OPTIMISTIC = 'optimistic/';
const valid = (ms: number | undefined): ms is number => typeof ms === 'number' && Number.isFinite(ms) && ms > 0;

/**
 * Each row's moment, or undefined when nothing says when it happened. A user message is its turn's start (the
 * runtime puts the turn's times on the reply, so a user row reads them from a reply of the same turn); a reply is
 * when it landed, or when its turn began while it still runs. A message just sent and not yet confirmed by the
 * runtime (`optimistic/…`) is [nowMs].
 */
export function rowTimes(rows: readonly TimedRow[], nowMs: number): (number | undefined)[] {
  const turnStart = new Map<string, number>();
  for (const row of rows) if (row.turnId && valid(row.startedAtMs) && !turnStart.has(row.turnId)) turnStart.set(row.turnId, row.startedAtMs);
  return rows.map(row => {
    if (row.role === 'user') {
      const own = valid(row.startedAtMs) ? row.startedAtMs : row.turnId ? turnStart.get(row.turnId) : undefined;
      if (valid(own)) return own;
    } else {
      if (valid(row.completedAtMs)) return row.completedAtMs;
      if (valid(row.startedAtMs)) return row.startedAtMs;
    }
    return row.id.startsWith(OPTIMISTIC) ? nowMs : undefined;
  });
}

/** One time line: the row it sits above, its moment, and whether it names the day even when that day is today. */
export interface TimeSeparator {
  atMs: number;
  /** The conversation's first line, or the first of a new day: "Today 03:15" rather than a bare "03:15". */
  withDay: boolean;
}

const dayKey = (ms: number) => {
  const d = new Date(ms);
  return d.getFullYear() * 10_000 + d.getMonth() * 100 + d.getDate();
};

/**
 * The rows that open a time line, by row id. Rows without a moment never open one and do not reset the gap, so a
 * line is never drawn twice for the same moment. Rows out of order (a clock moved back) never open a gap line.
 */
export function timeSeparators(rows: readonly TimedRow[], nowMs: number): Map<string, TimeSeparator> {
  const times = rowTimes(rows, nowMs);
  const result = new Map<string, TimeSeparator>();
  let previous: number | undefined;
  rows.forEach((row, index) => {
    const at = times[index];
    if (at === undefined) return;
    if (previous === undefined) result.set(row.id, {atMs: at, withDay: true});
    else if (dayKey(at) !== dayKey(previous)) result.set(row.id, {atMs: at, withDay: true});
    else if (at - previous >= TIME_GAP_MS) result.set(row.id, {atMs: at, withDay: false});
    previous = previous === undefined ? at : Math.max(previous, at);
  });
  return result;
}

const pad = (n: number) => String(n).padStart(2, '0');

/** A message's own minute, 24-hour `HH:mm`, as the slide-to-reveal column shows it. */
export function formatClock(atMs: number): string {
  const d = new Date(atMs);
  return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

const WEEKDAY = {zh: ['周日', '周一', '周二', '周三', '周四', '周五', '周六'], en: ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat']};
const MONTH_EN = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** Whole calendar days from [atMs] to [nowMs] (0 today, 1 yesterday; negative in the future), DST-proof. */
function daysAgo(atMs: number, nowMs: number): number {
  const at = new Date(atMs), now = new Date(nowMs);
  return Math.round((Date.UTC(now.getFullYear(), now.getMonth(), now.getDate()) - Date.UTC(at.getFullYear(), at.getMonth(), at.getDate())) / 86_400_000);
}

/**
 * A time line's text: `03:15` today (`今天 03:15` / `Today 03:15` when [withDay]), `昨天 22:40` / `Yesterday 22:40`,
 * `周日 19:20` / `Sun 19:20` within the last week, then `12月5日 14:20` / `Dec 5, 14:20`, with the year when it is
 * not this year's (`2025年12月5日 14:20` / `Dec 5, 2025, 14:20`).
 */
export function formatSeparator(atMs: number, nowMs: number, language: TimeLanguage, withDay = false): string {
  const clock = formatClock(atMs);
  const zh = language === 'zh';
  const days = daysAgo(atMs, nowMs);
  if (days === 0) return withDay ? `${zh ? '今天' : 'Today'} ${clock}` : clock;
  if (days === 1) return `${zh ? '昨天' : 'Yesterday'} ${clock}`;
  const at = new Date(atMs);
  if (days > 1 && days < 7) return `${WEEKDAY[language][at.getDay()]} ${clock}`;
  const sameYear = at.getFullYear() === new Date(nowMs).getFullYear();
  if (zh) return `${sameYear ? '' : `${at.getFullYear()}年`}${at.getMonth() + 1}月${at.getDate()}日 ${clock}`;
  return `${MONTH_EN[at.getMonth()]} ${at.getDate()}, ${sameYear ? '' : `${at.getFullYear()}, `}${clock}`;
}

/** How far the list slides left to show each message's minute (dp), and how far a finger must go before it does. */
export const TIME_REVEAL_WIDTH = 56;
export const TIME_REVEAL_SLOP = 12;

/**
 * Whether a finger's move is the slide-to-reveal gesture: leftward, past the slop, and clearly more sideways than
 * up or down, so vertical scrolling and taps keep working.
 */
export function isRevealGesture(dx: number, dy: number): boolean {
  return dx <= -TIME_REVEAL_SLOP && Math.abs(dx) > Math.abs(dy) * 2;
}

/** How far past the minute column the rows may be pulled before they stop: a short, firm rubber band. */
export const TIME_REVEAL_OVERSHOOT = 12;
/** The rows' furthest slide in either direction: the minute column plus its overshoot, never more. */
export const TIME_REVEAL_MAX = TIME_REVEAL_WIDTH + TIME_REVEAL_OVERSHOOT;

/**
 * The slide's offset for a finger at [dx]: follows the finger up to the column's width, then resists and stops at
 * [TIME_REVEAL_MAX]. The bound is hard: a long drag (or a bad touch sample) must never carry the whole conversation
 * off the screen's left edge — an unbounded rubber band moved it ~100 dp on a 300 dp swipe.
 */
export function revealOffset(dx: number): number {
  if (!Number.isFinite(dx) || dx >= 0) return 0;
  const over = -dx - TIME_REVEAL_WIDTH;
  return over <= 0 ? dx : -(TIME_REVEAL_WIDTH + Math.min(over * 0.2, TIME_REVEAL_OVERSHOOT));
}

/**
 * The live desktop's masthead clock: what the big time and the date line say, and when they next
 * change. Pure and table-driven (no Intl), so it reads the same on every engine and node tests pin it.
 */
export type ClockLanguage = 'en' | 'zh';

export interface ClockText {
  hours: string;
  minutes: string;
  /** AM/PM (上午/下午) on a 12-hour clock, empty on a 24-hour one. */
  period: string;
  /** "Friday · December 11" / "12月11日 · 星期五". */
  date: string;
}

const WEEKDAYS = {
  en: ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'],
  zh: ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'],
} as const;
const MONTHS = ['January', 'February', 'March', 'April', 'May', 'June', 'July', 'August', 'September', 'October', 'November', 'December'] as const;

const two = (value: number): string => (value < 10 ? '0' : '') + value;

export function clockText(now: Date, language: ClockLanguage, hour24: boolean): ClockText {
  const hour = now.getHours();
  const hours = hour24 ? two(hour) : String(hour % 12 === 0 ? 12 : hour % 12);
  const period = hour24 ? '' : language === 'zh' ? (hour < 12 ? '上午' : '下午') : (hour < 12 ? 'AM' : 'PM');
  const weekday = WEEKDAYS[language][now.getDay()];
  const date = language === 'zh'
    ? `${now.getMonth() + 1}月${now.getDate()}日 · ${weekday}`
    : `${weekday} · ${MONTHS[now.getMonth()]} ${now.getDate()}`;
  return {hours, minutes: two(now.getMinutes()), period, date};
}

/** Milliseconds until the minute turns, plus a hair so the tick lands inside the new minute. */
export function msToNextMinute(now: Date): number {
  return 60_000 - (now.getSeconds() * 1000 + now.getMilliseconds()) + 40;
}

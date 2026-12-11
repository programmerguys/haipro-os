/**
 * Clock state for the live Clock tool and the lock canvas: stopwatch, countdown timer, world clock,
 * and the lock screen's time/date lines. Pure reducers over an explicit `now`, so node tests drive
 * time, and the state is plain JSON anchored to wall-clock timestamps: a running stopwatch or timer
 * survives a 500ms hot swap (the page re-reads the saved state and keeps counting from the anchor).
 */

export interface Stopwatch {running: boolean; startedAt: number; accumulated: number; laps: number[]}
export interface Countdown {durationMs: number; endsAt: number | null; remainingMs: number}
export interface ClockState {version: 1; stopwatch: Stopwatch; countdown: Countdown; zones: string[]}

export const COUNTDOWN_MAX_MS = 24 * 3600_000;
export const LAPS_MAX = 99;
export const ZONES_MAX = 8;
export const DEFAULT_ZONES = ['Asia/Shanghai', 'Europe/London', 'America/New_York'];

export const initialStopwatch = (): Stopwatch => ({running: false, startedAt: 0, accumulated: 0, laps: []});
export const initialCountdown = (durationMs = 5 * 60_000): Countdown => ({durationMs, endsAt: null, remainingMs: durationMs});
export const initialClockState = (): ClockState => ({version: 1, stopwatch: initialStopwatch(), countdown: initialCountdown(), zones: [...DEFAULT_ZONES]});

// ---- Stopwatch -----------------------------------------------------------------------------

/** Elapsed ms; never negative even if the wall clock was set back. */
export const elapsed = (s: Stopwatch, now: number): number => Math.max(0, s.accumulated + (s.running ? Math.max(0, now - s.startedAt) : 0));
export const startStopwatch = (s: Stopwatch, now: number): Stopwatch => s.running ? s : {...s, running: true, startedAt: now};
export const pauseStopwatch = (s: Stopwatch, now: number): Stopwatch => s.running ? {...s, running: false, accumulated: elapsed(s, now), startedAt: 0} : s;
export const resetStopwatch = (): Stopwatch => initialStopwatch();
/** Records the total elapsed at this moment (newest first). */
export const lapStopwatch = (s: Stopwatch, now: number): Stopwatch => s.running ? {...s, laps: [elapsed(s, now), ...s.laps].slice(0, LAPS_MAX)} : s;
/** Split times of each lap (newest first). */
export const lapSplits = (laps: readonly number[]): number[] => laps.map((total, i) => total - (laps[i + 1] ?? 0));

// ---- Countdown -----------------------------------------------------------------------------

export const remaining = (c: Countdown, now: number): number => c.endsAt === null ? c.remainingMs : Math.max(0, c.endsAt - now);
export const isCountdownDone = (c: Countdown, now: number): boolean => c.endsAt !== null && now >= c.endsAt;
export function setCountdown(c: Countdown, durationMs: number): Countdown {
  if (c.endsAt !== null) return c; // can't change a running timer
  const d = Math.round(Math.min(COUNTDOWN_MAX_MS, Math.max(0, Number.isFinite(durationMs) ? durationMs : 0)) / 1000) * 1000;
  return {durationMs: d, endsAt: null, remainingMs: d};
}
export const startCountdown = (c: Countdown, now: number): Countdown => c.endsAt !== null || c.remainingMs <= 0 ? c : {...c, endsAt: now + c.remainingMs};
export const pauseCountdown = (c: Countdown, now: number): Countdown => c.endsAt === null ? c : {...c, endsAt: null, remainingMs: remaining(c, now)};
export const resetCountdown = (c: Countdown): Countdown => initialCountdown(c.durationMs);

// ---- Formatting ----------------------------------------------------------------------------

const pad = (n: number, width = 2) => String(Math.floor(n)).padStart(width, '0');

/** `mm:ss.cc` under an hour, `h:mm:ss(.cc)` above. */
export function formatDuration(ms: number, centis = true): string {
  const total = Math.max(0, Number.isFinite(ms) ? ms : 0);
  const h = Math.floor(total / 3600_000), m = Math.floor(total / 60_000) % 60, s = Math.floor(total / 1000) % 60, cs = Math.floor(total / 10) % 100;
  const tail = centis ? `.${pad(cs)}` : '';
  return h > 0 ? `${h}:${pad(m)}:${pad(s)}${tail}` : `${pad(m)}:${pad(s)}${tail}`;
}

/** Countdowns round up so "00:01" shows until the very end and "00:00" means done. */
export const formatCountdown = (ms: number): string => formatDuration(Math.ceil(Math.max(0, ms) / 1000) * 1000, false);

// ---- World clock ---------------------------------------------------------------------------

/** Standard offsets (minutes) used only when this runtime's Intl has no time-zone data. */
const FALLBACK_OFFSETS: Record<string, number> = {
  UTC: 0, 'Asia/Shanghai': 480, 'Asia/Tokyo': 540, 'Asia/Singapore': 480, 'Asia/Kolkata': 330, 'Europe/London': 0, 'Europe/Paris': 60,
  'Europe/Berlin': 60, 'America/New_York': -300, 'America/Los_Angeles': -480, 'Australia/Sydney': 600,
};
export const WORLD_ZONES = Object.keys(FALLBACK_OFFSETS);

export interface ZoneTime {zone: string; city: string; hhmm: string; dayOffset: -1 | 0 | 1}

export const zoneCity = (zone: string) => (zone.split('/').pop() ?? zone).replace(/_/g, ' ');

/** The wall time in `zone` at `now` and whether it's yesterday/tomorrow relative to `local`. */
export function zoneTime(now: number, zone: string, localZoneOffsetMin = -new Date(now).getTimezoneOffset()): ZoneTime {
  let hh: number | null = null, mm = 0, offsetDay = 0;
  try {
    const parts = new Intl.DateTimeFormat('en-US', {timeZone: zone, hour: '2-digit', minute: '2-digit', day: '2-digit', month: '2-digit', year: 'numeric', hourCycle: 'h23'}).formatToParts(new Date(now));
    const get = (type: string) => Number(parts.find(p => p.type === type)?.value);
    hh = get('hour') % 24; mm = get('minute');
    const there = Date.UTC(get('year'), get('month') - 1, get('day'));
    const local = new Date(now + localZoneOffsetMin * 60_000);
    const here = Date.UTC(local.getUTCFullYear(), local.getUTCMonth(), local.getUTCDate());
    offsetDay = Math.round((there - here) / 86_400_000);
    if (!Number.isFinite(hh) || !Number.isFinite(mm) || !Number.isFinite(offsetDay)) hh = null;
  } catch { hh = null; }
  if (hh === null) {
    const offset = FALLBACK_OFFSETS[zone] ?? 0;
    const there = new Date(now + offset * 60_000), local = new Date(now + localZoneOffsetMin * 60_000);
    hh = there.getUTCHours(); mm = there.getUTCMinutes();
    offsetDay = Math.round((Date.UTC(there.getUTCFullYear(), there.getUTCMonth(), there.getUTCDate()) - Date.UTC(local.getUTCFullYear(), local.getUTCMonth(), local.getUTCDate())) / 86_400_000);
  }
  return {zone, city: zoneCity(zone), hhmm: `${pad(hh)}:${pad(mm)}`, dayOffset: Math.max(-1, Math.min(1, offsetDay)) as -1 | 0 | 1};
}

// ---- Lock screen lines ---------------------------------------------------------------------

const WEEKDAYS = {en: ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'], zh: ['周日', '周一', '周二', '周三', '周四', '周五', '周六']};
const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** Big time and the date line, from a local Date. Deterministic (no Intl), so it renders the same everywhere. */
export function lockLines(date: Date, language: 'en' | 'zh', hour12 = false): {time: string; date: string} {
  const h = date.getHours();
  const shown = hour12 ? (h % 12 || 12) : h;
  const time = `${hour12 ? String(shown) : pad(shown)}:${pad(date.getMinutes())}`;
  const day = WEEKDAYS[language][date.getDay()];
  const line = language === 'zh'
    ? `${date.getMonth() + 1}月${date.getDate()}日 ${day}`
    : `${day}, ${MONTHS[date.getMonth()]} ${date.getDate()}`;
  return {time, date: line};
}

/** How far up (dp) a drag must travel to count as the lock canvas's "swipe up". */
export const SWIPE_UP_DISTANCE = 60;
/** Upward by at least SWIPE_UP_DISTANCE and more vertical than horizontal. */
export const isSwipeUp = (dx: number, dy: number): boolean => dy <= -SWIPE_UP_DISTANCE && Math.abs(dy) > Math.abs(dx) * 1.5;

/** Milliseconds until the next minute boundary (+ a small margin), for a minute-accurate ticker. */
export const msToNextMinute = (now: number): number => 60_000 - (now % 60_000) + 20;

// ---- Persistence ---------------------------------------------------------------------------

const finite = (v: unknown, fallback = 0) => typeof v === 'number' && Number.isFinite(v) && v >= 0 ? v : fallback;

/** Restores saved state; anything malformed falls back to defaults field by field. */
export function restoreClockState(raw: unknown): ClockState {
  let value: unknown = raw;
  if (typeof raw === 'string') { try { value = JSON.parse(raw); } catch { value = null; } }
  const base = initialClockState();
  if (typeof value !== 'object' || value === null) return base;
  const v = value as Record<string, unknown>;
  const sw = (v.stopwatch ?? {}) as Record<string, unknown>;
  const cd = (v.countdown ?? {}) as Record<string, unknown>;
  const running = sw.running === true && finite(sw.startedAt) > 0;
  const durationMs = Math.min(COUNTDOWN_MAX_MS, finite(cd.durationMs, base.countdown.durationMs));
  const endsAt = typeof cd.endsAt === 'number' && Number.isFinite(cd.endsAt) && cd.endsAt > 0 ? cd.endsAt : null;
  const zones = Array.isArray(v.zones) ? v.zones.filter((z): z is string => typeof z === 'string' && /^[A-Za-z_]+(\/[A-Za-z_]+){0,2}$/.test(z)).slice(0, ZONES_MAX) : base.zones;
  return {
    version: 1,
    stopwatch: {
      running, startedAt: running ? finite(sw.startedAt) : 0, accumulated: finite(sw.accumulated),
      laps: Array.isArray(sw.laps) ? sw.laps.filter((l): l is number => typeof l === 'number' && Number.isFinite(l) && l >= 0).slice(0, LAPS_MAX) : [],
    },
    countdown: {durationMs, endsAt, remainingMs: Math.min(durationMs, finite(cd.remainingMs, durationMs))},
    zones,
  };
}

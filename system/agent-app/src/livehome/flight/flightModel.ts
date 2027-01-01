// SPDX-License-Identifier: Apache-2.0
/**
 * What the flight card says, worked out from a `Flight` (./flightData.ts): pure, so node tests hold it, and with no
 * clock of its own. Anything that cannot be known (an airport that is not in the table, an unannounced gate) is left off
 * the card or drawn as a dash; nothing is guessed.
 */
import type {Language} from '../../i18n';
import type {Flight} from './flightData';

type Names = Readonly<Record<Language, string>>;

/** Airports by IATA code: names, and hours ahead of UTC. Only places without daylight saving, so one number is exact. */
const AIRPORTS: Readonly<Record<string, Names & {utc: number}>> = {
  PVG: {zh: '上海浦东', en: 'Shanghai', utc: 8}, SHA: {zh: '上海虹桥', en: 'Shanghai', utc: 8},
  PEK: {zh: '北京首都', en: 'Beijing', utc: 8}, PKX: {zh: '北京大兴', en: 'Beijing', utc: 8},
  CAN: {zh: '广州白云', en: 'Guangzhou', utc: 8}, SZX: {zh: '深圳宝安', en: 'Shenzhen', utc: 8},
  HGH: {zh: '杭州萧山', en: 'Hangzhou', utc: 8}, TFU: {zh: '成都天府', en: 'Chengdu', utc: 8}, CKG: {zh: '重庆江北', en: 'Chongqing', utc: 8},
  XIY: {zh: '西安咸阳', en: 'Xi’an', utc: 8}, NKG: {zh: '南京禄口', en: 'Nanjing', utc: 8}, WUH: {zh: '武汉天河', en: 'Wuhan', utc: 8},
  XMN: {zh: '厦门高崎', en: 'Xiamen', utc: 8}, TAO: {zh: '青岛胶东', en: 'Qingdao', utc: 8}, KMG: {zh: '昆明长水', en: 'Kunming', utc: 8},
  CSX: {zh: '长沙黄花', en: 'Changsha', utc: 8}, SYX: {zh: '三亚凤凰', en: 'Sanya', utc: 8},
  HKG: {zh: '香港', en: 'Hong Kong', utc: 8}, TPE: {zh: '台北桃园', en: 'Taipei', utc: 8}, SIN: {zh: '新加坡', en: 'Singapore', utc: 8},
  HND: {zh: '东京羽田', en: 'Tokyo', utc: 9}, NRT: {zh: '东京成田', en: 'Tokyo', utc: 9}, KIX: {zh: '大阪关西', en: 'Osaka', utc: 9},
  NGO: {zh: '名古屋', en: 'Nagoya', utc: 9}, FUK: {zh: '福冈', en: 'Fukuoka', utc: 9}, CTS: {zh: '札幌', en: 'Sapporo', utc: 9},
  ICN: {zh: '首尔仁川', en: 'Seoul', utc: 9}, GMP: {zh: '首尔金浦', en: 'Seoul', utc: 9}, BKK: {zh: '曼谷', en: 'Bangkok', utc: 7},
};

/** Airlines by the first two characters of the flight number. */
const AIRLINES: Readonly<Record<string, Names>> = {
  NH: {zh: '全日空', en: 'ANA'}, JL: {zh: '日本航空', en: 'Japan Airlines'}, MM: {zh: '乐桃航空', en: 'Peach'},
  MU: {zh: '东方航空', en: 'China Eastern'}, FM: {zh: '上海航空', en: 'Shanghai Airlines'}, HO: {zh: '吉祥航空', en: 'Juneyao Air'},
  CA: {zh: '中国国航', en: 'Air China'}, CZ: {zh: '南方航空', en: 'China Southern'}, HU: {zh: '海南航空', en: 'Hainan Airlines'},
  '9C': {zh: '春秋航空', en: 'Spring Airlines'}, ZH: {zh: '深圳航空', en: 'Shenzhen Airlines'}, SQ: {zh: '新加坡航空', en: 'Singapore Airlines'},
  CX: {zh: '国泰航空', en: 'Cathay Pacific'}, KE: {zh: '大韩航空', en: 'Korean Air'},
};

const MINUTE = 60_000, HOUR = 60 * MINUTE, DAY = 24 * HOUR;
/** When the order gives no boarding time: international boarding usually opens about this long before departure. */
export const BOARDING_LEAD_MINUTES = 30;

const DATE = /^(\d{4})-(\d{2})-(\d{2})$/;
const TIME = /^([01]\d|2[0-3]):([0-5]\d)$/;

/** The fields a live write may carry, and what each must look like to be taken. */
const FIELDS = {
  code: (value: string) => /^[A-Z0-9]{2}\s?\d{1,4}$/.test(value),
  date: (value: string) => dayAt(value) !== null,
  from: (value: string) => /^[A-Z]{3}$/.test(value),
  to: (value: string) => /^[A-Z]{3}$/.test(value),
  departs: (value: string) => TIME.test(value),
  arrives: (value: string) => TIME.test(value),
  boards: (value: string) => value === '' || TIME.test(value),
  // As long as real ones get (T2, H105); anything longer would run into the countdown.
  terminal: (value: string) => /^[A-Z0-9]{0,3}$/.test(value),
  gate: (value: string) => /^[A-Z0-9]{0,4}$/.test(value),
  language: (value: string) => value === 'auto' || value === 'zh' || value === 'en',
} as const satisfies Partial<Record<keyof Flight, (value: string) => boolean>>;

/** UTC midnight of `YYYY-MM-DD`, or null when there is no such day. */
function dayAt(date: string): number | null {
  const match = DATE.exec(date);
  if (!match) return null;
  const [year, month, day] = match.slice(1).map(Number);
  const at = Date.UTC(year, month - 1, day);
  const back = new Date(at);
  return back.getUTCMonth() === month - 1 && back.getUTCDate() === day ? at : null;
}

const minutesOf = (time: string): number => {
  const match = TIME.exec(time);
  return match ? Number(match[1]) * 60 + Number(match[2]) : 0;
};
const two = (value: number): string => String(value).padStart(2, '0');

/** `base` with every well-formed field of a live write laid over it. A malformed field is skipped, the rest still count. */
export function withLive(base: Flight, live: unknown): Flight {
  if (live === null || typeof live !== 'object' || Array.isArray(live)) return base;
  const given = live as Record<string, unknown>;
  const next: Record<string, unknown> = {...base};
  for (const [name, fits] of Object.entries(FIELDS)) {
    const value = given[name];
    if (typeof value !== 'string') continue;
    const clean = name === 'language' ? value.trim() : value.trim().toUpperCase();
    if (fits(clean)) next[name] = clean;
  }
  if (typeof given.show === 'boolean') next.show = given.show;
  return next as unknown as Flight;
}

const WEEKDAYS = {
  zh: ['周日', '周一', '周二', '周三', '周四', '周五', '周六'],
  en: ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'],
} as const;
const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'] as const;

const NEXT_DAY = {zh: '次日', en: 'Next day'} as const;

export interface Stop {code: string; time: string; /** The city, after `次日` when it is reached the day after. */ place: string}
export interface FlightFacts {
  code: string;
  airline: string | null;
  /** `12月19日 周六`, `Sat, Dec 19`. */
  date: string;
  from: Stop;
  to: Stop;
  /** `2小时40分`, `2h 40m`; null when an airport's time zone is not known. */
  duration: string | null;
  boards: string;
  terminal: string | null;
  gate: string | null;
  /** Epoch ms. Countdowns run to these, so the phone's own time zone never matters. */
  boardsAt: number;
  departsAt: number;
}

/** The card's facts in one language, or null when the flight cannot be placed in time (a bad date or time). */
export function flightFacts(flight: Flight, language: Language): FlightFacts | null {
  const day = dayAt(flight.date);
  if (day === null || !TIME.test(flight.departs) || !TIME.test(flight.arrives)) return null;
  const from = AIRPORTS[flight.from], to = AIRPORTS[flight.to];
  // An airport outside the table departs in the phone's own time: the owner is standing in it when it matters.
  const ahead = from ? from.utc * HOUR : -new Date(day + minutesOf(flight.departs) * MINUTE).getTimezoneOffset() * MINUTE;
  const departsAt = day + minutesOf(flight.departs) * MINUTE - ahead;
  const boardsAt = boarding(flight, departsAt);

  let nights = 0, duration: string | null = null;
  if (to) {
    // The arrival is the first time the clock at `to` shows `arrives` after take-off.
    const sameDay = day + minutesOf(flight.arrives) * MINUTE - to.utc * HOUR;
    nights = Math.floor((departsAt - sameDay) / DAY) + 1;
    const minutes = Math.round((sameDay + nights * DAY - departsAt) / MINUTE);
    const hours = Math.floor(minutes / 60), rest = minutes % 60;
    duration = language === 'zh' ? `${hours ? `${hours}小时` : ''}${rest ? `${rest}分` : ''}` : `${hours ? `${hours}h` : ''}${hours && rest ? ' ' : ''}${rest ? `${rest}m` : ''}`;
  }

  const date = new Date(day);
  const weekday = WEEKDAYS[language][date.getUTCDay()];
  const local = new Date(boardsAt + ahead);
  return {
    code: flight.code.replace(/\s/g, ''),
    airline: AIRLINES[flight.code.slice(0, 2)]?.[language] ?? null,
    date: language === 'zh' ? `${date.getUTCMonth() + 1}月${date.getUTCDate()}日 ${weekday}` : `${weekday}, ${MONTHS[date.getUTCMonth()]} ${date.getUTCDate()}`,
    from: {code: flight.from, time: flight.departs, place: from?.[language] ?? ''},
    to: {code: flight.to, time: flight.arrives, place: [nights > 0 ? NEXT_DAY[language] : '', to?.[language] ?? ''].filter(Boolean).join(' · ')},
    duration,
    boards: `${two(local.getUTCHours())}:${two(local.getUTCMinutes())}`,
    terminal: flight.terminal || null,
    gate: flight.gate || null,
    boardsAt, departsAt,
  };
}

/** Boarding: the given time, on the evening before when it is later than departure; else the usual lead. */
function boarding(flight: Flight, departsAt: number): number {
  if (!TIME.test(flight.boards)) return departsAt - BOARDING_LEAD_MINUTES * MINUTE;
  const lead = (minutesOf(flight.departs) - minutesOf(flight.boards) + 24 * 60) % (24 * 60);
  return departsAt - lead * MINUTE;
}

export type Phase = 'ahead' | 'boarding' | 'gone';
export interface CountPart {value: string; unit: string}
export interface Countdown {
  phase: Phase;
  /** Number-and-unit pairs, largest first: three, or two inside the last hour. Empty once the flight has left. */
  parts: CountPart[];
}

const UNITS = {
  zh: {day: '天', hour: '小时', minute: '分', second: '秒'},
  en: {day: 'd', hour: 'h', minute: 'm', second: 's'},
} as const;

/**
 * The countdown at `now`: to boarding, then (while boarding) to departure, then none. By timetable only: the card has
 * no live flight status, so it never says that the aircraft left or landed.
 */
export function countdownAt(facts: Pick<FlightFacts, 'boardsAt' | 'departsAt'>, now: number, language: Language): Countdown {
  const phase: Phase = now < facts.boardsAt ? 'ahead' : now < facts.departsAt ? 'boarding' : 'gone';
  if (phase === 'gone') return {phase, parts: []};
  const left = Math.ceil(((phase === 'ahead' ? facts.boardsAt : facts.departsAt) - now) / 1000);
  const hours = Math.floor(left / 3600), minutes = Math.floor(left / 60) % 60, seconds = left % 60;
  const unit = UNITS[language];
  // Hours read better than "1 day 1 hour" until there are two whole days.
  if (hours >= 48) {
    return {phase, parts: [{value: String(Math.floor(hours / 24)), unit: unit.day}, {value: String(hours % 24), unit: unit.hour}, {value: two(minutes), unit: unit.minute}]};
  }
  const tail = [{value: two(minutes), unit: unit.minute}, {value: two(seconds), unit: unit.second}];
  return {phase, parts: hours > 0 ? [{value: String(hours), unit: unit.hour}, ...tail] : tail};
}

export const words = {
  zh: {
    boards: (at: string) => `距 ${at} 登机`, departs: (at: string) => `正在登机 · 距 ${at} 起飞`, arrives: '计划到达', terminal: '航站楼', gate: '登机口',
    summary: (f: FlightFacts) => `${f.airline ?? ''}${f.code}，${f.date}，${f.from.place || f.from.code} ${f.from.time} 到 ${f.to.place || f.to.code} ${f.to.time}，${f.boards} 登机，航站楼 ${f.terminal ?? '未公布'}，登机口 ${f.gate ?? '未公布'}`,
  },
  en: {
    boards: (at: string) => `Boards at ${at}`, departs: (at: string) => `Boarding · departs ${at}`, arrives: 'Due to arrive', terminal: 'Terminal', gate: 'Gate',
    summary: (f: FlightFacts) => `${f.airline ? `${f.airline} ` : ''}${f.code}, ${f.date}, ${f.from.place || f.from.code} ${f.from.time} to ${f.to.place || f.to.code} ${f.to.time}, boards at ${f.boards}, terminal ${f.terminal ?? 'not announced'}, gate ${f.gate ?? 'not announced'}`,
  },
} as const satisfies Record<Language, unknown>;

/**
 * A line as runs of one script each, so Chinese is set in the Chinese face and digits and Latin in the Latin one, with
 * a thin gap where they touch (the design system's mixed-text rule; React Native does neither by itself).
 */
export function runsOf(text: string): {text: string; han: boolean; gap: boolean}[] {
  const runs = text.match(/[\u3000-\u303f\u3400-\u9fff\uff00-\uffef]+|[^\u3000-\u303f\u3400-\u9fff\uff00-\uffef]+/g) ?? [];
  return runs.map((run, at) => ({
    text: run, han: /[\u3000-\u303f\u3400-\u9fff\uff00-\uffef]/.test(run), gap: at > 0 && !/\s$/.test(runs[at - 1]) && !/^\s/.test(run),
  }));
}

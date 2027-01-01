// SPDX-License-Identifier: Apache-2.0
/**
 * The trip the desktop's flight card shows. This block is the only place its facts live in code.
 *
 * To change it on the phone without touching code, write the same fields to the live data topic `home.flight`
 * (any of them; the rest keep the values below). It shows in about a second and survives a restart:
 *
 *   node scripts/flight-card.mjs code=NH968 date=2026-12-19 departs=02:35 arrives=06:15 terminal=T2 gate=D71
 *
 * Everything that follows from these (airline and city names, the weekday, the flight time, the countdown) is worked
 * out from them in ./flightModel.ts, so a change here never leaves an old fact beside a new one.
 */
export interface Flight {
  /** `false` takes the card off the desktop; the icons move back up to where the stock desktop has them. */
  show: boolean;
  /** 航班号 */
  code: string;
  /** 起飞日期, `YYYY-MM-DD`, in the departure airport's own time. */
  date: string;
  /** 出发机场三字码 */
  from: string;
  /** 到达机场三字码 */
  to: string;
  /** 起飞时间, `HH:mm`, local to `from`. */
  departs: string;
  /** 到达时间, `HH:mm`, local to `to`. */
  arrives: string;
  /** 登机时间, `HH:mm`, local to `from`. Empty: 30 minutes before departure. */
  boards: string;
  /** 航站楼 */
  terminal: string;
  /** 登机口. Empty: shown as not announced yet. */
  gate: string;
  /** The card's language: the phone's own (`auto`), or always one. */
  language: 'auto' | 'zh' | 'en';
}

/**
 * PLACEHOLDERS until the owner's own order is filled in. NH968's times and terminal are its public winter timetable
 * (02:35 from Pudong T2, 06:15 at Haneda); the gate is the one it used on 2026-12-06, and changes by the day.
 */
export const FLIGHT: Flight = {
  show: true,
  code: 'NH968',
  date: '2026-12-19',
  from: 'PVG',
  to: 'HND',
  departs: '02:35',
  arrives: '06:15',
  boards: '',
  terminal: 'T2',
  gate: 'D71',
  language: 'zh',
};

/**
 * The live data topic that overrides the block above. Its own, not `trip.flight`: Live Lab's one-tap demos write that
 * one (with other fields) and clear it when a scene ends, which would change or empty the card mid-demo.
 */
export const FLIGHT_TOPIC = 'home.flight';

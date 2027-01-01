import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {FLIGHT, FLIGHT_TOPIC} from './flight/flightData.ts';
import {BOARDING_LEAD_MINUTES, countdownAt, flightFacts, runsOf, withLive, words} from './flight/flightModel.ts';
import {FLIGHT_SKY} from './flight/flightSky.ts';

const here = dirname(fileURLToPath(import.meta.url));
const read = file => readFileSync(join(here, file), 'utf8');
const card = read('flight/FlightCard.tsx');
const root = read('LiveHomeRoot.tsx');

/** A fixed flight, so these do not move when the owner's own trip is filled in. */
const NH968 = {...FLIGHT, show: true, code: 'NH968', date: '2026-12-19', from: 'PVG', to: 'HND', departs: '02:35', arrives: '06:15', boards: '', terminal: 'T2', gate: 'D71', language: 'zh'};
const at = text => Date.parse(text);
const reading = count => count.parts.map(part => part.value + part.unit).join('');

test('the flight in the code is a whole one: it can be shown in both languages as it stands', () => {
  for (const language of ['zh', 'en']) {
    const facts = flightFacts(FLIGHT, language);
    assert.ok(facts, 'a date and times that exist');
    assert.ok(facts.airline && facts.duration && facts.from.place && facts.to.place, 'its airline and airports are known');
    assert.ok(facts.boardsAt < facts.departsAt);
  }
});

test('everything else on the card follows from the fields: names, weekday, flight time across time zones', () => {
  const zh = flightFacts(NH968, 'zh'), en = flightFacts(NH968, 'en');
  assert.deepEqual([zh.airline, zh.date, zh.from.place, zh.to.place, zh.duration], ['全日空', '12月19日 周六', '上海浦东', '东京羽田', '2小时40分']);
  assert.deepEqual([en.airline, en.date, en.from.place, en.to.place, en.duration], ['ANA', 'Sat, Dec 19', 'Shanghai', 'Tokyo', '2h 40m']);
  // Another flight number brings its own airline, with nothing else to remember to change.
  assert.equal(flightFacts({...NH968, code: 'MU523'}, 'zh').airline, '东方航空');
  assert.equal(flightFacts({...NH968, code: 'XX1'}, 'zh').airline, null);
  assert.equal(flightFacts({...NH968, departs: '09:00', arrives: '11:00', to: 'SHA'}, 'en').duration, '2h');
});

test('countdowns run to moments in time, whatever zone the phone is in', () => {
  const facts = flightFacts(NH968, 'zh');
  assert.equal(facts.departsAt, at('2026-12-19T02:35:00+08:00'));
  assert.equal(facts.departsAt - facts.boardsAt, BOARDING_LEAD_MINUTES * 60_000);
  assert.equal(facts.boards, '02:05');
  assert.equal(flightFacts({...NH968, from: 'HND', to: 'PVG'}, 'zh').departsAt, at('2026-12-19T02:35:00+09:00'));
  const given = flightFacts({...NH968, boards: '01:50'}, 'zh');
  assert.deepEqual([given.boards, given.boardsAt], ['01:50', at('2026-12-19T01:50:00+08:00')]);
  // Boarding before midnight for a departure after it.
  assert.equal(flightFacts({...NH968, departs: '00:10', boards: '23:35'}, 'zh').boardsAt, at('2026-12-18T23:35:00+08:00'));
});

test('an arrival after midnight says so; an airport the table does not have costs only what depends on it', () => {
  const night = {...NH968, departs: '22:40', arrives: '02:25'};
  assert.deepEqual([flightFacts(night, 'zh').to.place, flightFacts(night, 'zh').duration], ['次日 · 东京羽田', '2小时45分']);
  assert.equal(flightFacts(night, 'en').to.place, 'Next day · Tokyo');
  const far = flightFacts({...NH968, to: 'SFO'}, 'zh');
  assert.deepEqual([far.to.code, far.to.place, far.duration, far.from.place], ['SFO', '', null, '上海浦东']);
  assert.equal(flightFacts({...NH968, gate: ''}, 'zh').gate, null);
  for (const bad of [{date: '2026-02-30'}, {date: 'tomorrow'}, {departs: '25:00'}, {arrives: ''}]) assert.equal(flightFacts({...NH968, ...bad}, 'zh'), null);
});

test('the countdown: to boarding, then to departure, then the arrival time; it never claims the aircraft has left', () => {
  const facts = flightFacts(NH968, 'zh');
  const say = (text, language = 'zh') => { const count = countdownAt(facts, at(text), language); return [count.phase, reading(count)]; };
  assert.deepEqual(say('2026-12-18T10:32:17+08:00'), ['ahead', '15小时32分43秒']);
  assert.deepEqual(say('2026-12-18T10:32:17+08:00', 'en'), ['ahead', '15h32m43s']);
  // Two digits in every place but the first, so a tick never moves what is beside it.
  assert.deepEqual(say('2026-12-19T01:00:55+08:00'), ['ahead', '1小时04分05秒']);
  assert.deepEqual(say('2026-12-19T01:20:17+08:00'), ['ahead', '44分43秒']);
  assert.deepEqual(say('2026-12-17T02:05:01+08:00'), ['ahead', '47小时59分59秒']);
  assert.deepEqual(say('2026-12-17T02:05:00+08:00'), ['ahead', '2天0小时00分']);
  assert.deepEqual(say('2026-12-19T02:04:59.200+08:00'), ['ahead', '00分01秒']);
  assert.deepEqual(say('2026-12-19T02:05:00+08:00'), ['boarding', '30分00秒']);
  assert.deepEqual(say('2026-12-19T02:35:00+08:00'), ['gone', '']);
  assert.equal(words.zh.boards('02:05'), '距 02:05 登机');
  for (const language of ['zh', 'en']) assert.match(words[language].summary(facts), /NH968.*02:35.*06:15.*02:05.*T2.*D71/);
});

test('a live write changes only well-formed fields, on a topic no demo writes', () => {
  // Live Lab's demos write `trip.flight` and clear it when their scene ends.
  assert.equal(FLIGHT_TOPIC, 'home.flight');
  const moved = withLive(NH968, {code: ' mu523 ', gate: 'h105', date: '2026-12-31', show: false, seat: '32A'});
  assert.deepEqual([moved.code, moved.gate, moved.date, moved.show, moved.departs], ['MU523', 'H105', '2026-12-31', false, '02:35']);
  assert.ok(!('seat' in moved));
  assert.deepEqual(withLive(NH968, {code: 'flight', date: '12/19', departs: '9:30', from: 'HND 东京羽田', gate: 'D171B', terminal: '四号航站楼', boards: 5, language: 'fr', show: 'no'}), NH968);
  for (const nothing of [null, undefined, 'NH968', [], 3]) assert.equal(withLive(NH968, nothing), NH968);
});

test('mixed lines are set by script, with a gap only where Chinese and Latin touch without a space', () => {
  assert.deepEqual(runsOf('12月19日 周六').map(run => [run.text, run.han, run.gap]),
    [['12', false, false], ['月', true, true], ['19', false, true], ['日', true, true], [' ', false, false], ['周六', true, false]]);
  assert.deepEqual(runsOf('距 02:05 登机').map(run => run.gap), [false, false, false]);
  assert.deepEqual(runsOf(''), []);
});

test('the card stands on the desktop by itself: one hook, its own boundary, off with one field, no image the APK lacks', () => {
  assert.equal(root.match(/HomeFlight/g).length, 2, 'the import and the header, nothing else');
  assert.match(root, /header=\{<HomeFlight pageWidth=\{size\.width\} language=\{language\}\/>\}/);
  assert.match(card, /return <FlightBoundary><LiveFlight \{\.\.\.props\}\/><\/FlightBoundary>;/);
  assert.match(card, /if \(!flight\.show \|\| !facts\) return null;/);
  assert.match(FLIGHT_SKY, /^data:image\/jpeg;base64,\/9j\/[A-Za-z0-9+/]+=*$/);
  assert.doesNotMatch(card, /require\(|asset:/);
  // A browser and the phone take `100%` of a padded box differently, so an off-device shot would not show the gap.
  assert.doesNotMatch(card, /'100%'/);
});

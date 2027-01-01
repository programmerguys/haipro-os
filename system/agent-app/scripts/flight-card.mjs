#!/usr/bin/env node
/**
 * Change the flight on the phone's desktop card: about a second, no build and no hot push.
 *
 *   node scripts/flight-card.mjs                                            # what the card shows now
 *   node scripts/flight-card.mjs code=NH968 date=2026-12-19 gate=D71        # change these, keep the rest
 *   node scripts/flight-card.mjs reset                                      # back to src/livehome/flight/flightData.ts
 *
 * Fields: code, date (YYYY-MM-DD), from, to (airport codes), departs, arrives, boards (HH:mm, each local to its own
 * airport; boards= empty means 30 minutes before departure), terminal, gate (empty: not announced), language
 * (zh, en, auto), show (true, false). `--serial S`, else $ANDROID_SERIAL, else 192.168.1.10:5555.
 *
 * It writes the live data topic `home.flight` through Taku's open-access provider, which answers the adb shell as it is
 * (no root), then reads it back and prints the card. A field that is not well formed stops it before anything is sent.
 */
import childProcess from 'node:child_process';
import {fileURLToPath} from 'node:url';

// Node notes that the .ts files below have no module type; that is the app's package.json, not news to the person running this.
process.removeAllListeners('warning');
const {FLIGHT, FLIGHT_TOPIC} = await import('../src/livehome/flight/flightData.ts');
const {countdownAt, flightFacts, withLive} = await import('../src/livehome/flight/flightModel.ts');

const PROVIDER = 'content://org.agentos.assistant.open-access';
const SHAPES = {
  code: '航班号，如 NH968', date: '日期，如 2026-12-19', from: '出发机场三字码，如 PVG', to: '到达机场三字码，如 HND',
  departs: '起飞时间，如 02:35', arrives: '到达时间，如 06:15', boards: '登机时间，如 02:05；留空为起飞前 30 分钟',
  terminal: '航站楼，最多 3 个字母或数字，如 T2', gate: '登机口，最多 4 个字母或数字，如 D71', language: 'zh、en 或 auto', show: 'true 或 false',
};

/** `['code=nh968', 'show=false']` → `{code: 'NH968', show: false}`. Throws, in words, on the first field the card would not take. */
export function parseFields(pairs) {
  const fields = {};
  for (const pair of pairs) {
    const split = pair.indexOf('=');
    const name = split < 0 ? pair : pair.slice(0, split), raw = split < 0 ? '' : pair.slice(split + 1);
    if (split < 0 || !(name in SHAPES)) throw new Error(`不认识「${pair}」。可以改的有：${Object.keys(SHAPES).join('、')}，写成 名称=值`);
    const value = name === 'show' ? {true: true, false: false}[raw] : raw;
    // The card's own check decides: laid over two different flights, a value it takes comes out of both.
    const taken = [{...FLIGHT, [name]: null}].map(base => withLive(base, {[name]: value})[name])[0];
    if (value === undefined || taken === null) throw new Error(`${name}=${raw} 格式不对。${name}：${SHAPES[name]}`);
    fields[name] = taken;
  }
  return fields;
}

/**
 * The fields to send: the ones already on the phone with the new ones over them. A new departure time drops a boarding
 * time given for the old one, so a countdown never runs to a moment that belongs to another departure.
 */
export function merge(current, fields) {
  const next = {...current, ...fields};
  if ('departs' in fields && !('boards' in fields)) next.boards = '';
  return next;
}

/** The provider's answer inside `Result: Bundle[{result=…}]`. */
export function parseAnswer(output) {
  const start = output.indexOf('{result='), end = output.lastIndexOf('}]');
  if (start < 0 || end < 0) throw new Error(`手机没有返回结果：${output.trim().slice(0, 300) || '空'}`);
  const envelope = JSON.parse(output.slice(start + '{result='.length, end));
  const result = envelope.result ?? envelope;
  if (envelope.ok === false || result.ok === false) throw new Error(`手机拒绝了：${result.code ?? envelope.code ?? envelope.error ?? JSON.stringify(envelope).slice(0, 200)}`);
  return result;
}

/** What the card now says, on two lines. */
export function describe(flight, now) {
  if (!flight.show) return '卡片已收起（show=false）';
  const facts = flightFacts(flight, 'zh');
  if (!facts) return '日期或时间不完整，卡片不会显示';
  const count = countdownAt(facts, now, 'zh');
  const left = count.phase === 'gone' ? '已过起飞时间，卡片显示计划到达时间' : `${count.phase === 'ahead' ? '距登机' : '正在登机，距起飞'} ${count.parts.map(p => p.value + p.unit).join('')}`;
  return `${facts.code} ${facts.airline ?? ''}  ${facts.date}  ${facts.from.place || facts.from.code} ${facts.from.time} → ${facts.to.place || facts.to.code} ${facts.to.time}${facts.duration ? `（${facts.duration}）` : ''}\n` +
    `${facts.boards} 登机  航站楼 ${facts.terminal ?? '—'}  登机口 ${facts.gate ?? '—'}  ${left}`;
}

function phone(serial) {
  const adb = (...args) => childProcess.spawnSync('adb', ['-s', serial, ...args], {encoding: 'utf8', timeout: 20_000});
  if (!/^device/.test(adb('get-state').stdout ?? '')) {
    if (serial.includes(':')) childProcess.spawnSync('adb', ['connect', serial], {encoding: 'utf8', timeout: 10_000});
    if (!/^device/.test(adb('get-state').stdout ?? '')) throw new Error(`连不上手机 ${serial}。确认手机和电脑在同一个网络，或用 --serial 指定`);
  }
  return (method, body) => {
    // Only letters, digits and `:-.` pass the field checks, so single quotes hold the body.
    const run = adb('shell', `content call --uri ${PROVIDER} --method ${method} --arg '${JSON.stringify(body)}'`);
    return parseAnswer(`${run.stdout ?? ''}${run.stderr ?? ''}`);
  };
}

function main() {
  const args = process.argv.slice(2);
  let serial = process.env.ANDROID_SERIAL || '192.168.1.10:5555';
  const flag = args.indexOf('--serial');
  if (flag >= 0) [, serial] = args.splice(flag, 2);
  if (args.includes('--help') || args.includes('-h')) {
    console.log(Object.entries(SHAPES).map(([name, shape]) => `${name.padEnd(9)} ${shape}`).join('\n'));
    return;
  }
  const reset = args[0] === 'reset';
  const fields = reset ? {} : parseFields(args);
  const call = phone(serial);
  const stored = () => call('livedata/get', {topic: FLIGHT_TOPIC}).entry?.value ?? {};
  if (reset) call('livedata/clear', {topic: FLIGHT_TOPIC});
  const before = stored();
  if (Object.keys(fields).length) {
    const was = withLive(FLIGHT, before), next = merge(before, fields);
    call('livedata/set', {topic: FLIGHT_TOPIC, value: next});
    const missing = Object.entries(next).filter(([name, value]) => stored()[name] !== value).map(([name]) => name);
    if (missing.length) throw new Error(`写入后读回不一致：${missing.join('、')}`);
    const now = withLive(FLIGHT, next);
    if ((now.code !== was.code || now.date !== was.date) && !('gate' in fields) && now.gate) console.log(`注意：登机口 ${now.gate} 是上一个航班的。新的加 gate=，还没公布就写 gate=`);
  }
  console.log(describe(withLive(FLIGHT, stored()), Date.now()));
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try { main(); } catch (error) { console.error(error.message); process.exitCode = 1; }
}

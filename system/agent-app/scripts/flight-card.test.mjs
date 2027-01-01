import assert from 'node:assert/strict';
import test from 'node:test';
import {describe, merge, parseAnswer, parseFields} from './flight-card.mjs';
import {FLIGHT} from '../src/livehome/flight/flightData.ts';

test('fields are checked by the card itself before anything is sent', () => {
  assert.deepEqual(parseFields(['code=nh968', 'date=2026-12-19', 'gate=', 'show=false', 'boards=']), {code: 'NH968', date: '2026-12-19', gate: '', show: false, boards: ''});
  for (const bad of ['date=12-19', 'departs=9:30', 'gate=D171B', 'show=no', 'code=', 'seat=32A', 'NH968', "gate=';x"]) assert.throws(() => parseFields([bad]), /格式不对|不认识/, bad);
});

test('a new departure time drops the old boarding time; other fields stay', () => {
  const current = {code: 'NH968', boards: '01:50', gate: 'D71'};
  assert.deepEqual(merge(current, {departs: '09:30'}), {code: 'NH968', boards: '', gate: 'D71', departs: '09:30'});
  assert.deepEqual(merge(current, {departs: '09:30', boards: '08:55'}), {code: 'NH968', boards: '08:55', gate: 'D71', departs: '09:30'});
  assert.deepEqual(merge(current, {gate: 'D80'}), {code: 'NH968', boards: '01:50', gate: 'D80'});
});

test('the provider’s answer is read out of the Bundle print, and a refusal is an error', () => {
  assert.deepEqual(parseAnswer('Result: Bundle[{result={"ok":true,"result":{"ok":true,"topic":"home.flight","entry":null}}}]\n').entry, null);
  assert.throws(() => parseAnswer('Result: Bundle[{result={"ok":true,"result":{"ok":false,"code":"BAD_TOPIC"}}}]'), /BAD_TOPIC/);
  assert.throws(() => parseAnswer('Error while accessing provider'), /没有返回结果/);
});

test('it says what the card shows', () => {
  const flight = {...FLIGHT, show: true, code: 'NH968', date: '2026-12-19', from: 'PVG', to: 'HND', departs: '02:35', arrives: '06:15', boards: '', terminal: 'T2', gate: ''};
  const said = describe(flight, Date.parse('2026-12-18T10:32:17+08:00'));
  assert.match(said, /NH968 全日空 {2}12月19日 周六 {2}上海浦东 02:35 → 东京羽田 06:15（2小时40分）/);
  assert.match(said, /02:05 登机 {2}航站楼 T2 {2}登机口 — {2}距登机 15小时32分43秒/);
  assert.match(describe({...flight, show: false}, 0), /已收起/);
});

// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {createLiveOs} from '../native/liveOs.ts';
import {createStateCells} from '../native/stateCells.ts';
import {CELLS, DAY, keys} from '../state/restoreContract.ts';
import {
  ARRIVAL_FRESH_MS, ARRIVAL_WAIT, ARRIVAL_WAIT_MS, INITIAL_PAGE, TABS, createPageStore, isTab, parseArrival, reducePage, watchArrivals,
} from './pageState.ts';

const REPO = path.resolve(import.meta.dirname, '../../../..');

/** The native StateCells calls, in memory: what `live_state/agent.kv` answers. */
function memoryCells(now = () => 1_000) {
  const store = new Map();
  const calls = [];
  const native = {
    liveOsCall(name, argsJson) {
      const args = JSON.parse(argsJson);
      calls.push([name, args]);
      if (name === 'state.put') { store.set(args.key, {version: args.version, json: args.json, writtenAt: now()}); return JSON.stringify({ok: true}); }
      if (name === 'state.get') {
        const held = store.get(args.key);
        return JSON.stringify(held ? {ok: true, found: true, ...held} : {ok: true, found: false, reason: 'ABSENT'});
      }
      return JSON.stringify({ok: false, code: 'LIVEOS_UNKNOWN_CALL'});
    },
  };
  return {cells: createStateCells(createLiveOs(native), {now}), store, calls};
}

test('the page starts on the chat with the strip collapsed, and the tabs are the cell\'s four', () => {
  assert.deepEqual(INITIAL_PAGE, {tab: 'chat', stripOpen: false});
  assert.deepEqual([...TABS], ['chat', 'apps', 'saved', 'settings']);
  const spec = JSON.parse(fs.readFileSync(path.join(REPO, 'spec/live-state/cells.json'), 'utf8')).cells.find(cell => cell.type === 'fusion.page');
  assert.equal(spec.key, keys.fusionPage);
  assert.equal(spec.ttlMs, DAY);
  for (const tab of TABS) assert.ok(spec.content.includes(tab), tab);
  assert.ok(isTab('saved') && !isTab('feed') && !isTab(null) && !isTab(2));
});

test('reducer: a tab, the strip, and what stays the same returns the same object', () => {
  const start = INITIAL_PAGE;
  assert.deepEqual(reducePage(start, {type: 'tab', tab: 'saved'}), {tab: 'saved', stripOpen: false});
  assert.equal(reducePage(start, {type: 'tab', tab: 'chat'}), start);
  assert.equal(reducePage(start, {type: 'tab', tab: 'feed'}), start, 'an unknown tab is ignored');
  assert.deepEqual(reducePage(start, {type: 'strip'}), {tab: 'chat', stripOpen: true});
  assert.deepEqual(reducePage({tab: 'apps', stripOpen: true}, {type: 'strip'}), {tab: 'apps', stripOpen: false});
  assert.equal(reducePage(start, {type: 'strip', open: false}), start);
  // Switching tabs keeps the strip as it was.
  assert.deepEqual(reducePage({tab: 'chat', stripOpen: true}, {type: 'tab', tab: 'settings'}), {tab: 'settings', stripOpen: true});
});

test('an arrival opens the asked tab and may expand the strip, and never collapses it', () => {
  assert.deepEqual(reducePage(INITIAL_PAGE, {type: 'arrive', tab: 'chat', expandStrip: true}), {tab: 'chat', stripOpen: true});
  assert.deepEqual(reducePage({tab: 'saved', stripOpen: false}, {type: 'arrive', tab: null, expandStrip: true}), {tab: 'saved', stripOpen: true});
  assert.deepEqual(reducePage({tab: 'saved', stripOpen: true}, {type: 'arrive', tab: 'chat', expandStrip: false}), {tab: 'chat', stripOpen: true});
  const same = {tab: 'apps', stripOpen: false};
  assert.equal(reducePage(same, {type: 'arrive', tab: 'nowhere'}), same);
});

test('save and restore: the tab and the strip survive a new generation through the fusion.page cell', () => {
  const {cells, store, calls} = memoryCells();
  const first = createPageStore(cells);
  assert.deepEqual(first.get(), INITIAL_PAGE, 'nothing stored yet');
  first.dispatch({type: 'tab', tab: 'settings'});
  first.dispatch({type: 'strip'});
  assert.deepEqual(JSON.parse(store.get(keys.fusionPage).json), {tab: 'settings', stripOpen: true});
  assert.equal(store.get(keys.fusionPage).version, CELLS.fusionPage.version);
  // A hot cut, a rollback or a kill -9: new code, same cell.
  const second = createPageStore(cells);
  assert.deepEqual(second.get(), {tab: 'settings', stripOpen: true});
  // Only a change is written.
  const writes = () => calls.filter(([name]) => name === 'state.put').length;
  const before = writes();
  second.dispatch({type: 'tab', tab: 'settings'});
  second.dispatch({type: 'strip', open: true});
  assert.equal(writes(), before);
  second.dispatch({type: 'tab', tab: 'chat'});
  assert.equal(writes(), before + 1);
});

test('restore refuses what it cannot trust: an expired cell, a tab this code does not know, a store that fails', () => {
  let now = 1_000;
  const {cells, store} = memoryCells(() => now);
  createPageStore(cells).dispatch({type: 'tab', tab: 'apps'});
  now += DAY + 1;
  assert.deepEqual(createPageStore(cells).get(), INITIAL_PAGE, 'a day-old place is not where the user is');
  store.set(keys.fusionPage, {version: 1, json: JSON.stringify({tab: 'feed', stripOpen: true}), writtenAt: now});
  assert.deepEqual(createPageStore(cells).get(), INITIAL_PAGE);
  store.set(keys.fusionPage, {version: 1, json: '{broken', writtenAt: now});
  assert.deepEqual(createPageStore(cells).get(), INITIAL_PAGE);
  // No StateCells at all (web, the gallery, an older APK): the page still works, in memory.
  const memory = createPageStore(null);
  assert.deepEqual(memory.dispatch({type: 'tab', tab: 'saved'}), {tab: 'saved', stripOpen: false});
  const failing = createPageStore(createStateCells(null));
  assert.deepEqual(failing.dispatch({type: 'strip'}), {tab: 'chat', stripOpen: true}, 'a failed write costs the restore, never the page');
});

test('listeners hear every change once, and a throwing listener does not stop the others', () => {
  const store = createPageStore(null);
  const heard = [];
  const off = store.subscribe(() => heard.push(store.get().tab));
  store.subscribe(() => { throw new Error('listener'); });
  store.dispatch({type: 'tab', tab: 'apps'});
  store.dispatch({type: 'tab', tab: 'apps'});
  store.dispatch({type: 'tab', tab: 'chat'});
  assert.deepEqual(heard, ['apps', 'chat']);
  off();
  store.dispatch({type: 'tab', tab: 'saved'});
  assert.deepEqual(heard, ['apps', 'chat']);
});

test('arrival answers: read strictly, never thrown on', () => {
  assert.deepEqual(parseArrival({ok: true, arrival: {sequence: 3, tab: 'chat', expandStrip: true, ageMs: 40}}), {sequence: 3, tab: 'chat', expandStrip: true, ageMs: 40});
  assert.deepEqual(parseArrival({ok: true, arrival: {sequence: 4, tab: 'feed'}}), {sequence: 4, tab: null, expandStrip: false, ageMs: Infinity});
  for (const bad of [{ok: false, code: 'X'}, {ok: true}, {ok: true, arrival: null}, {ok: true, arrival: []}, {ok: true, arrival: {sequence: -1}}, {ok: true, arrival: {sequence: '3'}}]) {
    assert.equal(parseArrival(bad), null);
  }
});

const tick = () => new Promise(resolve => setImmediate(resolve));

test('arrivals: a runtime without the call costs one question and then nothing', async () => {
  const asked = [];
  const stop = watchArrivals({callAsync: async (name, args) => { asked.push([name, args]); return {ok: false, code: 'LIVEOS_UNKNOWN_CALL'}; }}, () => assert.fail('nothing to apply'));
  await tick(); await tick();
  assert.deepEqual(asked, [[ARRIVAL_WAIT, {after: -1, timeoutMs: 0}]]);
  stop();
});

test('arrivals: a stale one found at mount is skipped, a fresh one and every later one is applied', async () => {
  const run = async first => {
    const answers = [first, {ok: true, arrival: {sequence: 8, tab: 'chat', expandStrip: true, ageMs: 0}}];
    const asked = [], applied = [];
    let stop = () => {};
    await new Promise(resolve => {
      stop = watchArrivals({callAsync: async (_name, args) => {
        asked.push(args);
        if (answers.length) return answers.shift();
        resolve();
        return new Promise(() => {});
      }}, arrival => applied.push(arrival.sequence));
    });
    stop();
    return {asked, applied};
  };
  const stale = await run({ok: true, arrival: {sequence: 7, tab: 'chat', expandStrip: true, ageMs: ARRIVAL_FRESH_MS + 1}});
  assert.deepEqual(stale.applied, [8], 'a reload never replays an old "expand"');
  assert.deepEqual(stale.asked, [{after: -1, timeoutMs: 0}, {after: 7, timeoutMs: ARRIVAL_WAIT_MS}, {after: 8, timeoutMs: ARRIVAL_WAIT_MS}]);
  const fresh = await run({ok: true, arrival: {sequence: 7, tab: 'chat', expandStrip: true, ageMs: 120}});
  assert.deepEqual(fresh.applied, [7, 8], 'the page was started by that very request');
  const none = await run({ok: true, arrival: null});
  assert.deepEqual(none.applied, [8]);
  assert.deepEqual(none.asked[1], {after: -1, timeoutMs: ARRIVAL_WAIT_MS});
});

test('arrivals: failures pause before asking again, an empty wait that did not wait pauses too, stop ends the loop', async () => {
  const sleeps = [];
  let calls = 0, clock = 0;
  let stop = () => {};
  await new Promise(resolve => {
    stop = watchArrivals({callAsync: async () => {
      calls += 1;
      if (calls === 1) return {ok: true, arrival: null};
      if (calls === 2) return {ok: false, code: 'LIVEOS_CALL_FAILED'};
      if (calls === 3) return {ok: true, arrival: null, timedOut: true}; // came back at once: no wait happened
      if (calls === 4) { clock += 25_000; return {ok: true, arrival: null, timedOut: true}; } // a real, empty wait
      resolve();
      return new Promise(() => {});
    }}, () => {}, {retryMs: 700, sleep: async ms => { sleeps.push(ms); }, now: () => clock});
  });
  stop();
  assert.deepEqual(sleeps, [700, 700], 'one for the failure, one for the wait that did not wait; none after a real wait');
  // Stopped while a wait is out: its answer is dropped.
  const applied = [];
  let release = () => {};
  const halt = watchArrivals({callAsync: () => new Promise(resolve => { release = resolve; })}, arrival => applied.push(arrival));
  await tick();
  halt();
  release({ok: true, arrival: {sequence: 1, tab: 'chat', expandStrip: true, ageMs: 0}});
  await tick(); await tick();
  assert.deepEqual(applied, []);
});

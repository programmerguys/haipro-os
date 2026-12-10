// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {createLiveOs} from '../native/liveOs.ts';
import {createFeed, parseSnapshot, replaces} from './feed.ts';

const REPO = path.resolve(import.meta.dirname, '../../../..');
const FIXTURES = path.join(REPO, 'spec/fusion/fixtures/feed');
const snap = (seq, boot = 'b1', extra = {}) => ({schema: 'haipro.fusion-feed/1', seq, at: 1, boot, ...extra});

test('every shared fixture parses as its name says, and parsing never throws', () => {
  const files = fs.readdirSync(FIXTURES).filter(name => name.endsWith('.json')).sort();
  assert.ok(files.length >= 12);
  for (const name of files) {
    const text = fs.readFileSync(path.join(FIXTURES, name), 'utf8');
    const parsed = parseSnapshot(text);
    // lenient-*: schema-invalid only by keys a newer writer added; readers ignore them.
    if (name.startsWith('valid-') || name.startsWith('lenient-')) assert.ok(parsed, name);
    else assert.equal(parsed, null, name);
  }
  for (const junk of [undefined, null, 0, '', '{', [], 'null', {seq: 1}]) assert.equal(parseSnapshot(junk), null);
});

test('the full fixture keeps every field it carries', () => {
  const full = parseSnapshot(fs.readFileSync(path.join(FIXTURES, 'valid-full.json'), 'utf8'));
  assert.equal(full.seq, 1287);
  assert.equal(full.tasks[0].needs.options[0].primary, true);
  assert.equal(full.fleet.nodes[0].agents.length, 2);
  assert.deepEqual(full.sidekey, {down: false, downAt: 0, upAt: 0, edge: 311});
  // An empty broker (FM-0: no group) answers only the header.
  assert.deepEqual(parseSnapshot(snap(1)), {seq: 1, at: 1, boot: 'b1'});
});

test('unknown keys from a newer writer are ignored, known ones still checked', () => {
  const lenient = parseSnapshot(fs.readFileSync(path.join(FIXTURES, 'lenient-unknown-nested-fields.json'), 'utf8'));
  const full = parseSnapshot(fs.readFileSync(path.join(FIXTURES, 'valid-full.json'), 'utf8'));
  assert.deepEqual(lenient, full);
  assert.equal(parseSnapshot(snap(1, 'b1', {counts: {running: 1, needs: 0, done: 0, later: 'x'}})).counts.running, 1);
  assert.equal(parseSnapshot(snap(1, 'b1', {counts: {running: 1, needs: 0}})), null, 'a missing known key still fails');
  assert.equal(parseSnapshot(snap(1, 'b1', {counts: {running: -1, needs: 0, done: 0}})), null);
});

test('the reader rule: a larger seq, or another boot', () => {
  assert.equal(replaces(null, snap(0)), true);
  assert.equal(replaces(parseSnapshot(snap(5)), parseSnapshot(snap(5))), false);
  assert.equal(replaces(parseSnapshot(snap(5)), parseSnapshot(snap(4))), false);
  assert.equal(replaces(parseSnapshot(snap(5)), parseSnapshot(snap(6))), true);
  assert.equal(replaces(parseSnapshot(snap(900, 'old')), parseSnapshot(snap(1, 'new'))), true);
});

/** A native stand-in for liveOsCallAsync('fusion.feed.wait'): answers from a queue, records requests. */
function nativeFeed(answers) {
  const requests = [];
  return {
    requests,
    native: {
      liveOsCallAsync: async (name, json) => {
        requests.push([name, JSON.parse(json)]);
        const next = answers.shift();
        if (next === undefined) return new Promise(() => {}); // the next wait never returns
        return JSON.stringify(next);
      },
    },
  };
}

test('watch long-polls with afterSeq and boot, drops stale snapshots and follows a broker restart', async () => {
  const {native, requests} = nativeFeed([
    {ok: true, snapshot: snap(3)},
    {ok: true, snapshot: snap(3)},
    {ok: true, snapshot: snap(2)},
    {ok: true, snapshot: snap(1, 'b2')},
  ]);
  const feed = createFeed(createLiveOs(native), {sleep: async () => {}});
  const seen = [];
  const watcher = feed.watch(s => seen.push(`${s.boot}:${s.seq}`));
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.deepEqual(seen, ['b1:3', 'b2:1']);
  assert.equal(feed.read().seq, 1);
  assert.deepEqual(requests[0], ['fusion.feed.wait', {afterSeq: -1, timeoutMs: 25000}]);
  assert.deepEqual(requests[1], ['fusion.feed.wait', {afterSeq: 3, timeoutMs: 25000, boot: 'b1'}]);
  watcher.remove();
});

test('no native feed stops the loop; a failing wait retries after a pause', async () => {
  const absent = nativeFeed([{ok: false, code: 'LIVEOS_UNKNOWN_CALL'}]);
  createFeed(createLiveOs(absent.native)).watch(() => assert.fail('nothing to see'));
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.equal(absent.requests.length, 1, 'stopped after the first answer');

  const pauses = [];
  const flaky = nativeFeed([{ok: false, code: 'LIVEOS_CALL_FAILED'}, {ok: true, snapshot: 'not a snapshot'}, {ok: true, snapshot: snap(7)}]);
  const feed = createFeed(createLiveOs(flaky.native), {retryMs: 123, sleep: async ms => { pauses.push(ms); }});
  const seen = [];
  const watcher = feed.watch(s => seen.push(s.seq));
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.deepEqual(pauses, [123]);
  assert.deepEqual(seen, [7]);
  watcher.remove();
});

test('the JS operation list is the gateway list and the broker action table', () => {
  const actions = fs.readFileSync(path.join(import.meta.dirname, 'actions.ts'), 'utf8');
  const js = [...actions.slice(actions.indexOf('FUSION_OPERATIONS = ['), actions.indexOf('] as const')).matchAll(/'([a-z/]+)'/g)].map(m => m[1]);
  const kotlin = fs.readFileSync(path.join(REPO, 'system/assistant/src/org/agentos/assistant/AgentGatewayProtocol.kt'), 'utf8');
  const start = kotlin.indexOf('FUSION_OPERATIONS: Set<String> = java.util.Set.of(');
  const block = kotlin.slice(start, kotlin.indexOf(')', start + 'FUSION_OPERATIONS: Set<String> = java.util.Set.of('.length));
  const gateway = [...block.matchAll(/"([a-z/]+)"/g)].map(m => m[1]);
  const java = fs.readFileSync(path.join(REPO, 'system/assistant/broker/org/agentos/lab/LiveOsFamilies.java'), 'utf8');
  const broker = [...java.matchAll(/"fusion\/([a-z/]+)"/g)].map(m => m[1]).filter(name => name !== '');
  assert.equal(js.length, 35);
  assert.deepEqual([...js].sort(), [...gateway].sort());
  assert.deepEqual([...js].sort(), [...new Set(broker)].sort());
});

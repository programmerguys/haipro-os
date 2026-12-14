import test from 'node:test';
import assert from 'node:assert/strict';
import {orderLinkedProjects, readLiveOrder} from './liveThreadOrder.ts';
import {parseProjectList} from './projects.ts';
import {projectThreads} from './session.ts';

const receipt = Object.freeze({revision: 'ed'.repeat(32), activation: '22f63770-cbd6-432e-88ce-a55981758e34'});
const bot = (id, overrides = {}) => Object.freeze({id, name: id, conversationId: 'thread-' + id, pinned: false, ...overrides});
const directory = (...ids) => Object.freeze(ids.map(id => Object.freeze({id: 'thread-' + id})));
const order = (input, rows, proof = receipt) => orderLinkedProjects(input, rows, proof, 'thread-main');

test('only an exact native receipt on the list response enables projection', () => {
  const native = {data: [], liveOrder: {...receipt}, source: 'app-server'};
  const parsed = readLiveOrder(native);
  assert.deepEqual(parsed, receipt);
  native.liveOrder.revision = 'changed';
  assert.deepEqual(parsed, receipt, 'the parsed value does not alias the gateway payload');
  for (const reply of [undefined, null, 1, [], {}, receipt, {data: [{liveOrder: receipt}]},
    {result: {liveOrder: receipt}}, Object.create({liveOrder: receipt})]) {
    assert.equal(readLiveOrder(reply), undefined);
  }
  const invalid = [null, false, [], 'receipt', {}, {revision: receipt.revision}, {activation: receipt.activation},
    {...receipt, id: 'extra'}, Object.assign(Object.create({activation: receipt.activation}), {revision: receipt.revision, ignored: 0}),
    ...[42, null, 'builtin', 'f'.repeat(63), 'f'.repeat(65), 'g'.repeat(64), receipt.revision.toUpperCase(),
      receipt.revision + '\n'].map(revision => ({...receipt, revision})),
    ...[null, 88, '', 'x', receipt.activation.toUpperCase(), receipt.activation.replaceAll('-', ''),
      receipt.activation + ' '].map(activation => ({...receipt, activation}))];
  const bots = [bot('a'), bot('b')];
  for (const proof of invalid) {
    assert.equal(readLiveOrder({liveOrder: proof}), undefined);
    assert.equal(order(bots, directory('b', 'a'), proof), bots, 'a caller cannot skip receipt validation');
  }
});

test('the same raw reply drives the real parsed thread list and unpinned Bot slots', () => {
  const input = parseProjectList({projects: [bot('a', {updatedAtMs: 50}), bot('b', {updatedAtMs: 20}),
    bot('p', {updatedAtMs: 10, pinned: true}), bot('removed', {archived: true})]});
  assert.deepEqual(input.map(row => row.id), ['p', 'a', 'b']);
  const raw = {data: directory('main', 'b', 'a', 'p'), source: 'app-server', liveOrder: receipt};
  const rows = projectThreads(raw);
  assert.deepEqual(order(input, rows, readLiveOrder(raw)), [input[0], input[2], input[1]]);
  const restored = {...raw};
  delete restored.liveOrder;
  assert.equal(orderLinkedProjects(input, projectThreads(restored), readLiveOrder(restored), 'thread-main'), input);
});

test('pins, unbound projects, a main conversation and unavailable rows keep their exact slots', () => {
  const first = bot('p1', {pinned: true}), second = bot('p2', {pinned: true});
  const a = bot('a', {name: 'same'}), b = bot('b', {name: 'same'}), c = bot('c', {local: true});
  const missing = bot('absent'), local = bot('new', {local: true, conversationId: ''});
  const main = bot('main'), archived = bot('archived', {archived: true});
  const input = Object.freeze([first, second, a, missing, b, local, main, archived, c]);
  const result = order(input, directory('p2', 'main', 'b', 'outside', 'c', 'a', 'p1', 'archived'));
  const expected = [first, second, b, missing, c, local, main, archived, a];
  assert.notEqual(result, input);
  expected.forEach((project, index) => assert.equal(result[index], project));
  assert.deepEqual(input, [first, second, a, missing, b, local, main, archived, c]);
  assert.equal(order(result, directory('b', 'c', 'a')), result);
});

test('ambiguous IDs block all of their bindings without freezing unrelated rows', () => {
  const a = bot('a'), b = bot('b');
  const first = bot('same', {conversationId: 'thread-other'}), duplicate = bot('same');
  const busy = bot('busy', {pinned: true}), duplicateLink = bot('different', {conversationId: 'thread-busy'});
  const unknown = bot('unavailable', {conversationId: '  '}), repeated = bot('repeated');
  const input = [busy, a, duplicateLink, duplicate, first, repeated, unknown, b];
  const rows = [...directory('b', 'other', 'repeated', 'busy', 'same', 'a', 'repeated', 'repeated'), {id: '  '}];
  const result = order(input, rows);
  assert.deepEqual(result, [busy, b, duplicateLink, duplicate, first, repeated, unknown, a]);
  assert.equal(new Set(result).size, input.length);
});

test('a native reply or a no-op always preserves list identity, including the 128-row boundary', () => {
  const input = [bot('a'), bot('b')];
  assert.equal(orderLinkedProjects(input, directory('b', 'a'), undefined, ''), input);
  assert.equal(order(input, directory()), input);
  assert.equal(order(input, directory('a', 'b')), input);
  assert.equal(order(input, directory('outside', 'a')), input);
  const rows = directory('b', 'a', ...Array.from({length: 126}, (_, i) => 'unused-' + i));
  assert.deepEqual(orderLinkedProjects(input, rows, receipt, ''), [input[1], input[0]]);
  assert.equal(order(input, [...rows, {id: 'overflow'}]), input);
});

test('all six directory orders preserve identity and original default order across rollback and undo', () => {
  const input = Object.freeze([bot('a'), bot('b'), bot('c')]);
  for (const keys of ['abc', 'acb', 'bac', 'bca', 'cab', 'cba']) {
    const rows = directory(...keys);
    const result = order(input, rows);
    assert.equal(result.map(p => p.id).join(''), keys);
    assert.equal(order(result, rows), result);
    assert.equal(order(order(input, directory('c', 'a', 'b')), rows).map(p => p.id).join(''), keys);
    assert.equal(orderLinkedProjects(input, rows, undefined, ''), input);
  }
  assert.equal(input.map(row => row.id).join(''), 'abc');
});

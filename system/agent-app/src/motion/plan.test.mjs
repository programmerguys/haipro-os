import assert from 'node:assert/strict';
import test from 'node:test';
import {planMotion} from './plan.ts';

const node = (id, changes) => Object.freeze({
  id, scope: 'user/issuer/lease-7', objectId: 'object-1', surface: 'list', field: id,
  x: 20, y: 40, width: 80, height: 60, visual: 'first', ...changes,
});

function inert(step, reason) {
  assert.deepEqual(step, {
    id: step.id, fromIds: [], kind: 'immediate', reason, durationMs: 0,
    dx: 0, dy: 0, scaleX: 1, scaleY: 1, fade: false, primary: false,
  });
}

test('stable identity ignores code and event changes, tiny layout noise, and array index', () => {
  const a = node('a'), b = node('b');
  const steps = planMotion([a, b], [b, {...a, y: 40.01, onClick: () => 7, revision: 99}]);
  assert.deepEqual(steps.map(s => [s.id, s.fromIds, s.kind, s.reason, s.durationMs, s.primary]), [
    ['b', ['b'], 'keep', 'id', 0, false], ['a', ['a'], 'keep', 'id', 0, false],
  ]);
});

test('local content update fades just the new field with no speculative trend', () => {
  const a = node('a', {visual: '15'}), b = node('b');
  const [stay, update] = planMotion([a, b], [b, {...a, visual: '25'}], {focus: 'b'});
  assert.equal(stay.primary, false);
  assert.deepEqual(update, {
    id: 'a', fromIds: ['a'], kind: 'replace', reason: 'id', durationMs: 160,
    dx: 0, dy: 0, scaleX: 1, scaleY: 1, fade: true, primary: true,
  });
});

test('center compensation reaches both old edges, siblings share the clock with exactly one lead', () => {
  const a = node('a'), b = node('b', {y: 100});
  const [main, sibling] = planMotion([a, b], [{...a, x: 0, y: 60, width: 160, height: 120, visual: 2}, {...b, y: 180}], {
    focus: 'b', layoutMs: 1234,
  });
  assert.deepEqual(main, {
    id: 'a', fromIds: ['a'], kind: 'resize', reason: 'id', durationMs: 350,
    dx: -20, dy: -50, scaleX: 0.5, scaleY: 0.5, fade: true, primary: false,
  });
  assert.deepEqual(sibling, {
    id: 'b', fromIds: ['b'], kind: 'move', reason: 'id', durationMs: 350,
    dx: 0, dy: -80, scaleX: 1, scaleY: 1, fade: false, primary: true,
  });
});

test('retarget from actual intermediate coordinates instead of a stale endpoint', () => {
  const a = node('a');
  assert.equal(planMotion([a], [{...a, x: 80}])[0].dx, -60);
  const [back] = planMotion([{...a, x: 56}], [a], {layoutMs: -1});
  assert.equal(back.dx, 36);
  assert.equal(back.durationMs, 120);
});

test('role can survive a renamed projection, cross-surface movement requires explicit host consent', () => {
  const a = node('a'), b = {...a, id: 'new', y: 180}, other = {...b, surface: 'detail'};
  const [rename] = planMotion([a], [b]);
  assert.equal(rename.reason, 'field');
  assert.equal(rename.dy, -140);
  inert(planMotion([a], [other])[0], 'denied');
  inert(planMotion([a], [other], {links: [{from: 'a', to: 'new'}]})[0], 'denied');
  inert(planMotion([a], [other], {allowTransfer() { throw new Error('stale lease'); }})[0], 'denied');
  const steps = planMotion([a], [other], {allowTransfer: (from, to) => from === a && to === other});
  assert.equal(steps.length, 1);
  assert.equal(steps[0].kind, 'transfer');
  assert.deepEqual(steps[0].fromIds, ['a']);
});

test('a split must be valid as a whole, including authorizations and missing branches', () => {
  const a = node('a'), b = node('b'), c = node('c', {surface: 'detail'});
  const links = [{from: 'a', to: 'b'}, {from: 'a', to: 'c'}];
  inert(planMotion([a], [b], {links})[0], 'ambiguous');
  const [first, second, removed] = planMotion([a], [b, c], {links});
  inert(first, 'ambiguous');
  inert(second, 'denied');
  assert.equal(removed.kind, 'remove');
  const partial = [...links, {from: 'd', to: 'c'}];
  const mixed = planMotion([a, node('d')], [b, c], {links: partial, allowTransfer: () => true});
  for (const step of mixed.slice(0, 2)) inert(step, 'ambiguous');
});

test('center compensation reconstructs unequal old bounds for a full permutation, including offscreen coordinates', () => {
  const before = Array.from({length: 127}, (_, i) => node(String(i), {
    x: 120 - i * 8, y: i * 56, width: 32 + i, height: 24 + i % 31,
  }));
  const after = before.map((_, i) => ({
    ...before[i * 31 % before.length], x: 40, y: 20 + 64 * i, width: 210 - i, height: 72,
  }));
  const steps = planMotion(before, after, {focus: '33'});
  assert.deepEqual(steps.filter(step => step.primary).map(step => step.id), ['33']);
  for (const [i, step] of steps.entries()) {
    const next = after[i], old = before[Number(next.id)];
    const w = next.width * step.scaleX, h = next.height * step.scaleY;
    assert.ok(Math.abs(old.x - (next.x + step.dx + (next.width - w) / 2)) < 1e-6);
    assert.ok(Math.abs(old.y - (next.y + step.dy + (next.height - h) / 2)) < 1e-6);
    assert.ok(Math.abs(old.width - w) < 1e-6);
    assert.ok(Math.abs(old.height - h) < 1e-6);
    assert.deepEqual(step.fromIds, [next.id]);
  }
});

test('identical text and geometry do not associate unrelated subjects, even with an explicit link', () => {
  const a = node('a'), b = {...a, objectId: 'object-2'};
  const [unrelated] = planMotion([a], [b]);
  assert.equal(unrelated.reason, 'unrelated');
  assert.deepEqual(unrelated.fromIds, []);
  inert(planMotion([a], [b], {links: [{from: 'a', to: 'a'}], allowTransfer: () => true})[0], 'denied');
  const [add, remove] = planMotion([a], [{...b, id: 'new'}]);
  assert.equal(add.kind, 'insert');
  assert.equal(remove.kind, 'remove');
  assert.equal(remove.durationMs, 0);
  assert.deepEqual(remove.fromIds, []);
});

test('split and reverse merge use measured geometry and consume only linked origins', () => {
  const all = node('all', {width: 160}), a = node('a'), b = node('b', {x: 100});
  const links = [{from: 'all', to: 'a'}, {from: 'all', to: 'b'}];
  const split = planMotion([all], [a, b], {links});
  assert.deepEqual(split.map(s => [s.kind, s.fromIds, s.dx, s.scaleX, s.primary]), [
    ['split', ['all'], 40, 2, true], ['split', ['all'], -40, 2, false],
  ]);
  const merge = planMotion([a, b], [{...all, x: 0, width: 320}], {
    links: links.map(({from, to}) => ({from: to, to: from})),
  });
  assert.equal(merge.length, 1);
  assert.deepEqual(merge[0].fromIds, ['a', 'b']);
  assert.equal(merge[0].kind, 'merge');
  assert.equal(merge[0].dx, -60);
  assert.equal(merge[0].scaleX, 0.5);
});

test('ambiguous roles, reused IDs, stale and many-to-many links never guess endpoints', () => {
  const a = node('a'), b = node('b'), c = node('c'), d = node('d');
  inert(planMotion([a, a], [a])[0], 'ambiguous');
  // A unique semantic field still has an ambiguous source projection when its ID was reused.
  inert(planMotion([a, {...a, objectId: 'other'}], [{...a, id: 'renamed', y: 120}])[0], 'ambiguous');
  for (const step of planMotion([a], [a, a])) inert(step, 'ambiguous');
  inert(planMotion([a, {...b, field: 'a'}], [{...c, field: 'a'}])[0], 'ambiguous');
  inert(planMotion([a], [b], {links: [{from: 'gone', to: 'b'}]})[0], 'ambiguous');
  const links = ['a', 'b'].flatMap(from => ['c', 'd'].map(to => ({from, to})));
  for (const step of planMotion([a, b], [c, d], {links}).slice(0, 2)) inert(step, 'ambiguous');
});

test('reduced motion, private nodes, and authorization changes cannot be overridden by hints', () => {
  const a = node('a'), b = {...a, x: 100};
  const hints = {focus: 'a', links: [{from: 'a', to: 'a'}], allowTransfer: () => true};
  inert(planMotion([a], [b], {...hints, reduced: true})[0], 'reduced');
  inert(planMotion([{...a, sensitive: true}], [b], hints)[0], 'protected');
  inert(planMotion([a], [{...b, sensitive: true}], hints)[0], 'protected');
  inert(planMotion([a], [{...b, scope: 'reissued'}], hints)[0], 'denied');
  const merge = planMotion([a, node('b', {sensitive: true})], [node('c')], {
    links: [{from: 'a', to: 'c'}, {from: 'b', to: 'c'}],
  });
  inert(merge[0], 'protected');
  assert.ok(merge.every(step => !step.fromIds.length && !step.durationMs));
});

test('invalid geometry and incomplete credentials cannot yield undefined transforms', () => {
  const a = node('a');
  for (const change of [{x: Infinity}, {y: NaN}, {height: 0}, {width: -1}, {scope: ' '}, {objectId: ''}, {surface: ''}]) {
    inert(planMotion([a], [{...a, ...change}])[0], 'invalid');
  }
  inert(planMotion([{...a, width: Number.MAX_VALUE}], [{...a, width: 0.125}])[0], 'invalid');
});

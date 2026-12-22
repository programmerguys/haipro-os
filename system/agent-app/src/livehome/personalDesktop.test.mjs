import assert from 'node:assert/strict';
import test from 'node:test';
import {desktopApps, desktopStore} from './desktopContract.ts';

const storage = () => {
  const files = new Map();
  return {getItem: async key => files.get(key) ?? null, setItem: async (key, raw) => files.set(key, raw)};
};

test('program gets one visible launch entry per installed package without native metadata', () => {
  const app = {packageName: 'com.real', label: 'Real', iconUri: 'file:///icon.png', activityName: 'Main', installTime: 1234};
  const alias = {...app, activityName: 'Alias', label: 'Other'};
  const catalog = desktopApps([app, alias]);
  assert.deepEqual(catalog, [{packageName: 'com.real', label: 'Real', iconUri: 'file:///icon.png'}]);
  catalog[0].packageName = 'edited';
  assert.equal(app.packageName, 'com.real');
  assert.deepEqual(desktopApps([]), []);
});

test('a reload retains data, a new setup cannot see previous data', async () => {
  const db = storage();
  const first = desktopStore(db, 'one');
  assert.deepEqual(await first.read(), {});
  const value = {a: [{b: '今天'}], c: false};
  const saved = first.write(value);
  value.a.length = 0;
  assert.deepEqual(await saved, {a: [{b: '今天'}], c: false});
  assert.deepEqual(await desktopStore(db, 'one').read(), {a: [{b: '今天'}], c: false});
  assert.deepEqual(await desktopStore(db, 'two').read(), {});
  assert.throws(() => desktopStore(db, ' '));
});

test('invalid writes and storage failures leave saved data intact and later writes recover', async () => {
  const db = storage();
  const normal = db.setItem;
  const store = desktopStore(db, 'scope');
  await store.write({count: 1});
  for (const value of [null, [], 1, {a: 1n}, {veryLarge: 'x'.repeat(300000)}]) {
    assert.equal(await store.write(value), null);
  }
  db.setItem = async () => { throw new Error('full'); };
  assert.equal(await store.write({count: 2}), null);
  assert.deepEqual(await store.read(), {count: 1});
  db.setItem = normal;
  await store.write({count: 3});
  assert.deepEqual(await store.read(), {count: 3});
  db.getItem = async () => 'not JSON';
  await assert.rejects(store.read());
});

test('two quick writes finish in the order they were submitted', async () => {
  const db = storage();
  const normal = db.setItem;
  const order = [];
  let release;
  const gate = new Promise(resolve => { release = resolve; });
  db.setItem = async (key, raw) => {
    if (JSON.parse(raw).n === 1) await gate;
    order.push(raw);
    return normal(key, raw);
  };
  const store = desktopStore(db, 'scope');
  const one = store.write({n: 1});
  const two = store.write({n: 2});
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(order.length, 0);
  release();
  await Promise.all([one, two]);
  assert.deepEqual(await store.read(), {n: 2});
});

test('echoed state keeps the same snapshot and does not cause a second write', async () => {
  const db = storage();
  let writes = 0;
  const put = db.setItem;
  db.setItem = async (...args) => { writes++; return put(...args); };
  const store = desktopStore(db, 'flight');
  const pending = store.write({checks: [true, false]});
  const echo = store.write({checks: [true, false]});
  const accepted = await pending;
  assert.equal(await echo, accepted);
  assert.equal(await store.read(), accepted);
  assert.equal(writes, 1);
  assert.notEqual(await store.write({checks: [true, true]}), accepted);
  assert.equal(writes, 2);
});

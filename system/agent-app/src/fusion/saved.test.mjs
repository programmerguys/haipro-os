// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {
  SAVED_FRESH_MS, SAVED_PAGE_SIZE, SAVED_QUERY_MAX, SEARCH_DEBOUNCE_MS, createSavedList, hasFullText, isFresh, listArgs, normalizeQuery, parseSavedPage,
  parseSavedText, savedIcon, savedKey, savedMeta, savedWhen,
} from './saved.ts';
import {fusionTextFor} from '../i18n/fusion.ts';

const REPO = path.resolve(import.meta.dirname, '../../../..');
const NOW = new Date(2026, 11, 10, 16, 24, 0).getTime();
const entry = (id, kind = 'text', extra = {}) => ({id, kind, title: `title ${id}`, savedAt: NOW - 60_000, ...extra});

test('a list answer is read as FM-4 writes it, and never thrown on', () => {
  // FusionSavedUnion.list: {items, offset, limit, hasMore, notebook}; a store item and a Notebook item.
  const page = parseSavedPage({items: [
    {id: 's-00000000000000a1', kind: 'text', title: 'It waits until you reach for it,', preview: 'It waits until you reach for it, answers in place.', sourceLabel: '浏览器',
      sourcePackage: 'org.example.browser', savedAt: NOW - 5_000, bytes: 52, sha256: 'x'},
    {id: 's-00000000000000a2', kind: 'link', url: 'https://www.example.com/essays/quiet-software', title: 'Quiet software', preview: 'An essay.', sourceLabel: '浏览器',
      note: '周五前读完', savedAt: NOW - 60_000},
    {id: '17', kind: 'notebook', title: '鲤鱼门望京店', summary: '周六 19:30 · 6 人位', sourceLabel: '微信', savedAt: NOW - 3_600_000, imageUri: 'content://org.agentos.notebook/images/17'},
    {id: 's-00000000000000a4', kind: 'file', title: 'Fusion Mode 评审稿 v2.pdf', name: 'Fusion Mode 评审稿 v2.pdf', mime: 'application/pdf', cut: true},
    {id: 'e', kind: 'video'}, {kind: 'text'}, null, 'junk', {id: 's-00000000000000a1', kind: 'text', preview: 'duplicate'},
  ], offset: 0, limit: 30, hasMore: false, notebook: 'ok'}, 0);
  assert.deepEqual(page.items.map(savedKey), ['text/s-00000000000000a1', 'link/s-00000000000000a2', 'notebook/17', 'file/s-00000000000000a4']);
  // A text item is its words (the store's title is only their first line); anything else shows its title.
  assert.deepEqual([page.items[0].title, page.items[0].preview, page.items[0].source], ['It waits until you reach for it, answers in place.', 'It waits until you reach for it, answers in place.', '浏览器']);
  assert.deepEqual([page.items[1].title, page.items[1].url, page.items[1].note, page.items[1].savedAt], ['Quiet software', 'https://www.example.com/essays/quiet-software', '周五前读完', NOW - 60_000]);
  assert.deepEqual([page.items[2].title, page.items[2].preview, page.items[2].source], ['鲤鱼门望京店', '周六 19:30 · 6 人位', '微信']);
  assert.deepEqual([page.items[3].title, page.items[3].cut, page.items[3].savedAt], ['Fusion Mode 评审稿 v2.pdf', true, 0]);
  assert.deepEqual([page.nextOffset, page.notebookMissing], [null, false]);
  for (const junk of [null, undefined, 3, 'x', [], {}, {items: 'no'}, {items: [null]}]) assert.deepEqual(parseSavedPage(junk, 0), {items: [], nextOffset: null, notebookMissing: false});
  // A link without a title shows its host; a URL that is not http(s) is never offered to open.
  assert.equal(parseSavedPage({items: [{id: 'l', kind: 'link', url: 'https://www.example.com/a'}]}, 0).items[0].title, 'example.com');
  assert.equal(parseSavedPage({items: [{id: 'l', kind: 'link', url: 'intent://evil', title: 't'}]}, 0).items[0].url, '');
  // Notebook keeps ids of its own: the same id under two kinds is two rows.
  assert.deepEqual(parseSavedPage({items: [entry('1', 'text'), entry('1', 'notebook')]}, 0).items.map(savedKey), ['text/1', 'notebook/1']);
  // Notebook slow or absent: the store's items are there, and the page knows what is missing.
  for (const state of ['timeout', 'unavailable']) assert.equal(parseSavedPage({items: [entry('a')], notebook: state}, 0).notebookMissing, true, state);
  for (const state of ['ok', 'skipped', undefined]) assert.equal(parseSavedPage({items: [entry('a')], notebook: state}, 0).notebookMissing, false, String(state));
});

test('the page speaks the broker\'s own words: its list arguments, its item keys, its kinds', () => {
  const union = fs.readFileSync(path.join(REPO, 'system/assistant/broker/org/agentos/lab/FusionSavedUnion.java'), 'utf8');
  const store = fs.readFileSync(path.join(REPO, 'system/assistant/broker/org/agentos/lab/FusionSavedStore.java'), 'utf8');
  const actions = fs.readFileSync(path.join(REPO, 'system/assistant/broker/org/agentos/lab/FusionSavedActions.java'), 'utf8');
  const accepted = /Set\.of\("query", "kind", "limit", "offset"\)/.exec(union);
  assert.ok(accepted, 'the keys fusion/saved/list accepts');
  for (const key of Object.keys(listArgs('quiet', 30))) assert.ok(accepted[0].includes(`"${key}"`), key);
  assert.match(union, /static final int MAX_LIMIT = 50;/);
  assert.ok(SAVED_PAGE_SIZE <= 50 && SAVED_QUERY_MAX <= 200);
  assert.match(union, /\.put\("hasMore", .+\)\.put\("notebook", notebookState\)/);
  assert.match(union, /\.put\("kind", "notebook"\)\.put\("id", entry\.optString\("id"\)\)/);
  assert.match(store, /static final Set<String> KINDS = Set\.of\("text", "link", "file", "image", "screen"\);/);
  // fusion/saved/get takes an id and nothing else, and answers the whole text for text and links.
  assert.match(actions, /case "fusion\/saved\/get":\s*only\(spec, Set\.of\("id"\)\);/);
  assert.match(store, /if \(kind\.equals\("text"\) \|\| kind\.equals\("link"\)\) out\.put\("text", bodyText\(item\)\);/);
  assert.deepEqual(['text', 'link', 'file', 'image', 'screen', 'notebook'].map(kind => hasFullText({kind})), [true, true, false, false, false, false]);
  assert.equal(parseSavedText({id: 's-1', kind: 'text', text: '  the whole text  '}), 'the whole text');
  for (const none of [null, {}, {text: ''}, {text: 7}, 'x']) assert.equal(parseSavedText(none), null);
});

test('paging follows hasMore, from what the answer held', () => {
  const rows = n => Array.from({length: n}, (_, i) => entry(`r${i}`));
  assert.equal(parseSavedPage({items: rows(30), hasMore: true}, 0).nextOffset, 30);
  assert.equal(parseSavedPage({items: rows(30), hasMore: true}, 30).nextOffset, 60);
  assert.equal(parseSavedPage({items: rows(30), hasMore: false}, 0).nextOffset, null);
  assert.equal(parseSavedPage({items: rows(30)}, 0).nextOffset, null, 'no word about more: no more');
  assert.equal(parseSavedPage({items: [], hasMore: true}, 30).nextOffset, null, 'an empty page ends the list whatever it claims');
  // Rows the page cannot read still count: the next page starts after what the broker sent.
  assert.equal(parseSavedPage({items: [...rows(28), {kind: 'video', id: 'v'}, null], hasMore: true}, 0).nextOffset, 30);
  assert.deepEqual(listArgs('', 0), {limit: 30, offset: 0});
  assert.deepEqual(listArgs('quiet', 30), {limit: 30, offset: 30, query: 'quiet'});
  assert.equal(normalizeQuery('  quiet \n software  '), 'quiet software');
  assert.equal(normalizeQuery('x'.repeat(500)).length, 120);
});

test('what a row is', () => {
  assert.deepEqual(['text', 'link', 'file', 'image', 'screen', 'notebook'].map(kind => savedIcon({kind})), ['at', 'link', 'document', 'image', 'image', 'image']);
  assert.ok(isFresh({savedAt: NOW - 20_000}, 0, NOW));
  assert.ok(!isFresh({savedAt: NOW - 20_000}, 1, NOW), 'only the newest row');
  assert.ok(!isFresh({savedAt: NOW - SAVED_FRESH_MS}, 0, NOW));
  assert.ok(!isFresh({savedAt: 0}, 0, NOW));
});

test('when: just now, today with the time, yesterday, a date, in the phone\'s own zone', () => {
  const at = (...parts) => new Date(...parts).getTime();
  assert.equal(savedWhen(NOW, NOW - 20_000, 'zh'), '刚刚');
  assert.equal(savedWhen(NOW, at(2026, 11, 10, 16, 20), 'zh'), '今天 16:20');
  assert.equal(savedWhen(NOW, at(2026, 11, 10, 9, 5), 'en'), 'Today 09:05');
  assert.equal(savedWhen(NOW, at(2026, 11, 9, 23, 59), 'zh'), '昨天');
  assert.equal(savedWhen(NOW, at(2026, 11, 3, 8, 0), 'zh'), '12月3日');
  assert.equal(savedWhen(NOW, at(2026, 11, 3, 8, 0), 'en'), 'Dec 3');
  assert.equal(savedWhen(NOW, at(2025, 11, 3, 8, 0), 'zh'), '2025年12月3日');
  assert.equal(savedWhen(NOW, at(2025, 11, 3, 8, 0), 'en'), 'Dec 3, 2025');
  assert.equal(savedWhen(NOW, 0, 'zh'), '');
});

test('the second line says where it came from, what it is and when, and leaves out what the store did not record', () => {
  const zh = fusionTextFor('zh'), en = fusionTextFor('en');
  const row = (kind, source, savedAt) => ({id: 'x', kind, title: 't', preview: '', note: '', url: '', source, savedAt, cut: false});
  assert.equal(savedMeta(row('text', '浏览器', NOW - 20_000), NOW, 'zh', zh), '浏览器 · 文字 · 刚刚');
  assert.equal(savedMeta(row('link', '浏览器', new Date(2026, 11, 10, 16, 20).getTime()), NOW, 'zh', zh), '浏览器 · 链接 · 今天 16:20');
  assert.equal(savedMeta(row('notebook', '微信', new Date(2026, 11, 10, 15, 2).getTime()), NOW, 'zh', zh), '微信 · 截图 · 今天 15:02');
  assert.equal(savedMeta(row('file', '飞书', new Date(2026, 11, 9, 11, 0).getTime()), NOW, 'zh', zh), '飞书 · 文件 · 昨天');
  assert.equal(savedMeta(row('notebook', '', NOW - 20_000), NOW, 'en', en), 'Notebook · Screenshot · Just now');
  assert.equal(savedMeta(row('text', '', 0), NOW, 'zh', zh), '文字', 'no source and no time: only what it is');
  assert.equal(savedMeta(row('image', '相册', 0), NOW, 'en', en), '相册 · Image');
});

/** A list with a hand-driven timer and deferred answers. */
function harness(absent) {
  const timers = [], calls = [], states = [];
  let clock = NOW;
  const list = createSavedList({
    fetch: args => new Promise((resolve, reject) => calls.push({args, resolve, reject})),
    absent, now: () => clock,
    setTimer: (run, ms) => { const timer = {run, ms, live: true}; timers.push(timer); return timer; },
    clearTimer: timer => { timer.live = false; },
    onChange: state => states.push(state),
  });
  const settle = () => new Promise(resolve => setImmediate(resolve));
  return {list, timers, calls, states, settle, fire: () => { const due = timers.filter(t => t.live); for (const t of due) { t.live = false; t.run(); } return due.length; }, tick: ms => { clock += ms; }};
}
const page = (ids, more) => ({items: ids.map(id => entry(id)), hasMore: more === true});

test('the tab opening loads the first page; the end of the list loads the next and appends it once', async () => {
  const h = harness();
  h.list.refresh();
  assert.equal(h.list.get().phase, 'loading');
  assert.deepEqual(h.calls[0].args, {limit: 30, offset: 0});
  h.calls[0].resolve(page(['a', 'b'], true));
  await h.settle();
  assert.deepEqual([h.list.get().phase, h.list.get().items.map(i => i.id), h.list.get().nextOffset, h.list.get().loaded], ['idle', ['a', 'b'], 2, true]);
  h.list.loadMore();
  h.list.loadMore();
  assert.equal(h.calls.length, 2, 'one request for the next page, however often the end is reached');
  assert.deepEqual(h.calls[1].args, {limit: 30, offset: 2});
  h.calls[1].resolve(page(['b', 'c']));
  await h.settle();
  assert.deepEqual(h.list.get().items.map(i => i.id), ['a', 'b', 'c'], 'a row both pages carry shows once');
  h.list.loadMore();
  assert.equal(h.calls.length, 2, 'no next page: nothing to ask');
});

test('search waits 300 ms after the last keystroke, and only the latest text is asked', async () => {
  const h = harness();
  h.list.refresh();
  h.calls[0].resolve(page(['a']));
  await h.settle();
  h.list.setQuery('q');
  h.list.setQuery('qu');
  h.list.setQuery('quiet');
  assert.equal(SEARCH_DEBOUNCE_MS, 300);
  assert.deepEqual(h.timers.map(t => [t.ms, t.live]), [[300, false], [300, false], [300, true]]);
  assert.equal(h.calls.length, 1, 'nothing is asked while the text is still changing');
  assert.equal(h.fire(), 1);
  assert.deepEqual(h.calls[1].args, {limit: 30, offset: 0, query: 'quiet'});
  assert.deepEqual(h.list.get().items.map(i => i.id), ['a'], 'the rows of the search before stay until the new ones arrive');
  h.calls[1].resolve(page(['m']));
  await h.settle();
  assert.deepEqual([h.list.get().query, h.list.get().items.map(i => i.id)], ['quiet', ['m']]);
  // Typing back to what is already shown asks nothing.
  h.list.setQuery('quiet ');
  assert.equal(h.fire(), 0);
});

test('answers belong to the search they were asked for: a late one for earlier text is dropped', async () => {
  const h = harness();
  h.list.refresh();
  h.calls[0].resolve(page(['a'], true));
  await h.settle();
  // A page of the old search is out when the text changes and its debounce runs out.
  h.list.loadMore();
  h.list.setQuery('new');
  h.fire();
  assert.equal(h.calls.length, 3);
  h.calls[2].resolve(page(['n1']));
  await h.settle();
  h.calls[1].resolve(page(['old-page-2']));
  await h.settle();
  assert.deepEqual([h.list.get().query, h.list.get().items.map(i => i.id)], ['new', ['n1']], 'the old search\'s second page never lands under the new search');
  // Two searches in a row: the slower first answer loses.
  h.list.setQuery('one'); h.fire();
  h.list.setQuery('two'); h.fire();
  h.calls[4].resolve(page(['two-1']));
  await h.settle();
  h.calls[3].resolve(page(['one-1']));
  await h.settle();
  assert.deepEqual([h.list.get().query, h.list.get().items.map(i => i.id)], ['two', ['two-1']]);
  // While the search text is still settling, the end of the list asks nothing.
  h.list.setQuery('three');
  h.list.loadMore();
  assert.equal(h.calls.length, 5);
});

test('a failure keeps the rows and says so; no saved store at all is the empty state, not an error', async () => {
  const h = harness(error => error?.code === 'FUSION_GROUP_UNAVAILABLE');
  h.list.refresh();
  h.calls[0].resolve(page(['a'], true));
  await h.settle();
  h.list.loadMore();
  h.calls[1].reject(Object.assign(new Error('gateway'), {code: 'GATEWAY_UNAVAILABLE'}));
  await h.settle();
  assert.deepEqual([h.list.get().failed, h.list.get().absent, h.list.get().items.map(i => i.id), h.list.get().phase], [true, false, ['a'], 'idle']);
  h.list.refresh();
  h.calls[2].reject(Object.assign(new Error('group'), {code: 'FUSION_GROUP_UNAVAILABLE'}));
  await h.settle();
  assert.deepEqual([h.list.get().failed, h.list.get().absent, h.list.get().items, h.list.get().loaded], [false, true, [], true]);
});

test('a tab that was left holds nothing: its timer is dropped and late answers change nothing', async () => {
  const h = harness();
  h.list.refresh();
  h.list.setQuery('later');
  const before = h.states.length;
  h.list.dispose();
  assert.ok(h.timers.every(t => !t.live), 'no timer survives');
  h.calls[0].resolve(page(['a']));
  await h.settle();
  h.list.refresh(); h.list.loadMore(); h.list.setQuery('x');
  assert.equal(h.states.length, before, 'no state after dispose');
  assert.equal(h.calls.length, 1);
});

test('the list carries the clock its rows are read against', async () => {
  const h = harness();
  h.list.refresh();
  h.tick(5_000);
  h.calls[0].resolve(page(['a']));
  await h.settle();
  assert.equal(h.list.get().at, NOW + 5_000);
});

import assert from 'node:assert/strict';
import {readFileSync, readdirSync} from 'node:fs';
import {dirname, join} from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {MAX_PER_SIDE, SUBPAGE_ID, arrangeSubpages, desktopOnly, pageAt, pageKey} from './subpages/subpageModel.ts';
import {liveSubpages} from './subpages/registry.ts';

const here = dirname(fileURLToPath(import.meta.url));
const read = file => readFileSync(join(here, file), 'utf8');
const root = read('LiveHomeRoot.tsx');
const pager = read('subpages/LiveSubpagePager.tsx');
const registry = read('subpages/registry.ts');
const model = read('subpages/subpageModel.ts');

const Board = () => null;
const page = (id, placement, component = Board) => ({id, title: id, placement, component});
const order = pages => pages.map(p => (p.kind === 'desktop' ? 'DESKTOP' : p.subpage.id));

// ---- Factory: an empty registry is the stock desktop, exactly ------------------------------------------------------

test('the registry ships empty, so the live desktop is one page of icons and nothing else', () => {
  assert.deepEqual(liveSubpages, []);
  assert.match(registry, /export const liveSubpages: readonly LiveSubpage\[\] = \[\];\n$/);
  // Only a type is imported as shipped: no component, so nothing of a board is in the factory bundle.
  assert.deepEqual([...registry.matchAll(/^import .*$/gm)].map(m => m[0]), ["import type {LiveSubpage} from './subpageModel';"]);
  const factory = arrangeSubpages(liveSubpages);
  assert.ok(desktopOnly(factory));
  assert.deepEqual(order(factory.pages), ['DESKTOP']);
  assert.equal(factory.desktopIndex, 0);
});

test('with no subpage LiveHomeRoot renders the very desktop element it always did: no pager in the tree', () => {
  // The streaming board joins only while its registry has blocks (streamBlocks.test.mjs); empty as shipped.
  assert.match(root, /const SUBPAGES = arrangeSubpages\(withStreamBoard\(liveSubpages, STREAM\.blocks\.length > 0\n/);
  assert.match(root, /const desktop = <LiveHomeDesktop \{\.\.\.props\} bridge=\{home\} language=\{language\}\/>;\n {2}return <LiveHomeBoundary bridge=\{home\}>\n {4}\{desktopOnly\(SUBPAGES\) \? desktop : <LiveSubpagePager order=\{SUBPAGES\} desktop=\{desktop\} /);
  // Beside it only the streaming prelude, which renders nothing unless a reply is streaming its first block.
  assert.match(root, /\{STREAM\.blocks\.length === 0 \? <StreamingPrelude topInset=\{props\.topInset \?\? 65\} language=\{language\}\/> : null\}\n {2}<\/LiveHomeBoundary>/);
  // The icon page's own view (grid, folder sheet, menus) is untouched by the pager.
  const view = root.slice(root.indexOf('return <View ref={rootRef}'), root.indexOf('/**\n * A render error'));
  assert.deepEqual([...view.matchAll(/<([A-Z]\w+)/g)].map(m => m[1]), ['View', 'DesktopGrid', 'FolderSheet', 'LauncherMenu']);
  assert.doesNotMatch(view, /Subpage/);
});

// ---- Page order ----------------------------------------------------------------------------------------------------

test('before pages sit left of the icons, after pages right of them, each side in registry order', () => {
  const arranged = arrangeSubpages([page('flight', 'after'), page('brief', 'before'), page('focus', 'after'), page('weather', 'before')]);
  assert.deepEqual(order(arranged.pages), ['brief', 'weather', 'DESKTOP', 'flight', 'focus']);
  assert.equal(arranged.desktopIndex, 2);
  assert.ok(!desktopOnly(arranged));
  assert.deepEqual(arranged.skipped, []);
  assert.deepEqual(arranged.pages.map(pageKey), ['subpage:brief', 'subpage:weather', 'desktop', 'subpage:flight', 'subpage:focus']);
  // One after-page only: the pager opens on the desktop at index 0 and the board is one swipe left.
  const one = arrangeSubpages([page('flight', 'after')]);
  assert.deepEqual(order(one.pages), ['DESKTOP', 'flight']);
  assert.equal(one.desktopIndex, 0);
});

test('a bad registry entry is skipped, never thrown: a typo must not cost the user their desktop', () => {
  const arranged = arrangeSubpages([
    page('Flight', 'after'), page('flight', 'after'), page('flight', 'before'), page('x', 'left'),
    {id: 'nocomp', title: 'n', placement: 'after'}, null, page('ok', 'before'),
  ]);
  assert.deepEqual(order(arranged.pages), ['ok', 'DESKTOP', 'flight']);
  assert.deepEqual(arranged.skipped.map(s => `${s.id}:${s.reason}`), [
    'Flight:bad id', 'flight:duplicate id', 'x:placement must be before or after', 'nocomp:no component', 'null:not an entry',
  ]);
  for (const bad of [undefined, null, 'nope', {}]) assert.deepEqual(order(arrangeSubpages(bad).pages), ['DESKTOP']);
  // A memo/forwardRef component is an object, and is accepted.
  assert.deepEqual(order(arrangeSubpages([page('memo', 'after', {$$typeof: Symbol.for('react.memo'), type: Board})]).pages), ['DESKTOP', 'memo']);
});

test('at most MAX_PER_SIDE pages on each side; ids are short lowercase slugs', () => {
  const many = Array.from({length: MAX_PER_SIDE + 2}, (_, i) => page(`p${i}`, 'after'));
  const arranged = arrangeSubpages(many);
  assert.equal(arranged.pages.length, MAX_PER_SIDE + 1);
  assert.equal(arranged.skipped.length, 2);
  for (const id of ['flight', 'focus-25', 'a']) assert.match(id, SUBPAGE_ID);
  for (const id of ['', '1a', 'A', 'a_b', 'a'.repeat(41), 'a b']) assert.doesNotMatch(id, SUBPAGE_ID);
});

test('pageAt settles on the nearest page and stays inside the pager', () => {
  assert.equal(pageAt(0, 400, 3), 0);
  assert.equal(pageAt(390, 400, 3), 1);
  assert.equal(pageAt(9999, 400, 3), 2);
  assert.equal(pageAt(-50, 400, 3), 0);
  assert.equal(pageAt(NaN, 400, 3), 0);
  assert.equal(pageAt(100, 0, 3), 0);
});

// ---- The pager -----------------------------------------------------------------------------------------------------

test('every subpage renders inside its own SubpageBoundary; a failure degrades that page only', () => {
  assert.match(pager, /\{page\.kind === 'desktop' \? desktop : <SubpageBoundary subpage=\{page\.subpage\} language=\{language\}>\n {8}<page\.subpage\.component /);
  // The desktop element is passed through untouched, not wrapped in a subpage boundary.
  assert.equal(pager.match(/<SubpageBoundary /g).length, 1);
  const boundary = pager.slice(pager.indexOf('export class SubpageBoundary'));
  assert.match(boundary, /static getDerivedStateFromError\(\) \{ return \{failed: true\}; \}/);
  assert.match(boundary, /if \(!this\.state\.failed\) return this\.props\.children;/);
  assert.match(boundary, /accessibilityRole="alert"/);
  // It never hands Home back to the native desktop (that is LiveHomeRoot's boundary, for the icon page itself).
  assert.doesNotMatch(pager, /requestNativeFallback|reportReady/);
  assert.doesNotMatch(pager, /\bthrow\s/, "the pager never throws itself");
});

test('the pager opens on the icon page, pages horizontally and stays see-through over the wallpaper', () => {
  assert.match(pager, /horizontal pagingEnabled showsHorizontalScrollIndicator=\{false\}/);
  // The icon page unless the caller names another valid page (the streaming board after a hot cut).
  assert.match(pager, /const opening = initialIndex !== undefined && initialIndex >= 0 && initialIndex < order\.pages\.length \? initialIndex : order\.desktopIndex;/);
  assert.match(pager, /contentOffset=\{\{x: opening \* width, y: 0\}\}/);
  assert.match(pager, /scroller\.current\?\.scrollTo\(\{x: opening \* w, y: 0, animated: false\}\)/);
  assert.match(pager, /fill: \{flex: 1, backgroundColor: 'transparent'\}/);
  assert.match(pager, /active=\{index === current\}/);
});

test('subpages are plain React Native: no new dependency, no native rebuild, no expo-router', () => {
  const dependencies = Object.keys(JSON.parse(readFileSync(join(here, '..', '..', 'package.json'), 'utf8')).dependencies);
  for (const [name, source] of [['LiveSubpagePager.tsx', pager], ['registry.ts', registry], ['subpageModel.ts', model]]) {
    for (const [, from] of source.matchAll(/from '([^'.][^']*)'/g)) {
      assert.ok(['react', 'react-native'].includes(from), `${name}: ${from}`);
      assert.ok(dependencies.includes(from), `${name}: ${from}`);
    }
    assert.doesNotMatch(source, /expo-router|useNativeDriver: false|shots\//, name);
  }
  // The pure model loads in node: it imports types only.
  assert.deepEqual([...model.matchAll(/^import .*$/gm)].map(m => m[0].startsWith('import type ')), [true, true]);
  // The folder grows with the boards an agent writes; the shipped pieces are always there.
  for (const file of ['LiveSubpagePager.tsx', 'registry.ts', 'subpageModel.ts']) assert.ok(readdirSync(join(here, 'subpages')).includes(file), file);
});

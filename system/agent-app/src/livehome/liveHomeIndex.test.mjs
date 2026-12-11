import assert from 'node:assert/strict';
import test from 'node:test';
import {clockText, msToNextMinute} from './liveHomeClock.ts';
import {OTHER, buildIndex, createSorter, initialOf, searchApps, sectionStart} from './liveHomeIndex.ts';

const app = (label, tail = label.toLowerCase().replace(/\W+/g, '')) => ({packageName: `com.example.${tail || 'x'}`, activityName: `com.example.${tail || 'x'}.Main`, label, iconUri: null, installTime: 0});
const sorter = createSorter();
/** An engine without a pinyin collator: plain order, no Han initials. */
const plain = {compare: (a, b) => (a.toLowerCase() < b.toLowerCase() ? -1 : a.toLowerCase() > b.toLowerCase() ? 1 : 0), hanInitial: () => null};

test('Latin names file under their first letter, accents included; digits and symbols under #', () => {
  assert.equal(initialOf('Chrome', sorter), 'C');
  assert.equal(initialOf('  zoom', sorter), 'Z');
  assert.equal(initialOf('Élan', sorter), 'E');
  assert.equal(initialOf('1Password', sorter), OTHER);
  assert.equal(initialOf('@work', sorter), OTHER);
  assert.equal(initialOf('', sorter), OTHER);
  assert.equal(initialOf('😀 Emoji', sorter), OTHER);
});

test('Chinese names file under their pinyin initial where the engine has a pinyin collator', () => {
  // Node ships full ICU, so the collator must be the real one here: a silent fall back to # would hide a regression.
  assert.equal(sorter.hanInitial('微'), 'W', 'this engine sorts by pinyin');
  const expected = {
    微信: 'W', 支付宝: 'Z', 淘宝: 'T', 抖音: 'D', 哔哩哔哩: 'B', 京东: 'J', 美团: 'M', 小红书: 'X', 高德地图: 'G', 钉钉: 'D', 飞书: 'F',
    相机: 'X', 设置: 'S', 日历: 'R', 时钟: 'S', 文件: 'W', 电话: 'D', 信息: 'X', 图库: 'T', 计算器: 'J', 音乐: 'Y', 浏览器: 'L', 录音机: 'L',
    联系人: 'L', 天气: 'T', 邮件: 'Y', 备忘录: 'B', 应用商店: 'Y', 百度: 'B', 饿了么: 'E', 爱奇艺: 'A', 哈啰: 'H', 快手: 'K', 拼多多: 'P',
    闲鱼: 'X', 知乎: 'Z', 豆瓣: 'D', 夸克: 'K', 欧路词典: 'O', 人马: 'R', 阿里云: 'A', 去哪儿: 'Q', 脑图: 'N', 词典: 'C',
  };
  for (const [name, letter] of Object.entries(expected)) assert.equal(initialOf(name, sorter), letter, name);
  // Kana and Hangul are not pinyin: they stay under #.
  assert.equal(initialOf('カメラ', sorter), OTHER);
});

test('without a pinyin collator Chinese names go to # instead of a wrong letter', () => {
  assert.equal(initialOf('微信', plain), OTHER);
  assert.equal(initialOf('Chrome', plain), 'C');
  const index = buildIndex([app('微信', 'wx'), app('Beta'), app('alpha')], plain);
  assert.deepEqual(index.apps.map(a => a.label), ['alpha', 'Beta', '微信']);
  assert.deepEqual(index.sections, [{letter: 'A', start: 0, count: 1}, {letter: 'B', start: 1, count: 1}, {letter: OTHER, start: 2, count: 1}]);
});

test('the index runs A to Z then #, Chinese and Latin names side by side under each letter', () => {
  const apps = ['Zoom', '微信', 'Wallet', '1Pass', 'alpha', '阿里云', 'Bloom', '备忘录', 'Chrome', '支付宝'].map((label, i) => app(label, `p${i}`));
  const index = buildIndex(apps, sorter);
  assert.deepEqual(index.initials, ['A', 'A', 'B', 'B', 'C', 'W', 'W', 'Z', 'Z', OTHER]);
  assert.deepEqual(index.sections.map(s => `${s.letter}${s.start}+${s.count}`), ['A0+2', 'B2+2', 'C4+1', 'W5+2', 'Z7+2', '#9+1']);
  assert.deepEqual(new Set(index.apps.slice(0, 2).map(a => a.label)), new Set(['alpha', '阿里云']));
  assert.equal(index.apps.length, apps.length);
  assert.equal(index.apps.at(-1).label, '1Pass');
  // Building it never reorders the list it was given.
  assert.equal(apps[0].label, 'Zoom');
  // Equal names keep a stable order by package.
  const twins = buildIndex([app('Same', 'b'), app('Same', 'a')], sorter);
  assert.deepEqual(twins.apps.map(a => a.packageName), ['com.example.a', 'com.example.b']);
  assert.deepEqual(buildIndex([], sorter), {apps: [], initials: [], sections: []});
});

test('the rail jumps to a letter; a letter with no apps lands on the next one that has some', () => {
  const index = buildIndex(['alpha', 'Chrome', 'Wallet', '1Pass'].map(label => app(label)), sorter);
  assert.equal(sectionStart(index, 'A'), 0);
  assert.equal(sectionStart(index, 'B'), 1, 'no B: the Cs');
  assert.equal(sectionStart(index, 'W'), 2);
  assert.equal(sectionStart(index, 'X'), 3, 'nothing from X to Z: #');
  assert.equal(sectionStart(index, OTHER), 3);
  assert.equal(sectionStart(buildIndex([], sorter), 'A'), 0);
});

test('search: best matches first, one letter reaches Chinese names by initial, a package finds a translated app', () => {
  const apps = [app('Inkwell'), app('Nimbus Weather', 'nimbus'), app('Wallet'), app('微信', 'wechat'), app('备忘录', 'beiwang'), app('相机', 'camera'), app('Kite Mail', 'kite')];
  const names = query => searchApps(apps, query, sorter).map(a => a.label);
  assert.deepEqual(names(''), apps.map(a => a.label));
  assert.deepEqual(names('   '), apps.map(a => a.label));
  assert.notEqual(searchApps(apps, '', sorter), apps, 'always a new list');
  // Starts with it; then a word starts with it; then contains it or (Chinese) is filed under it.
  assert.deepEqual(names('w'), ['Wallet', 'Nimbus Weather', 'Inkwell', '微信']);
  assert.deepEqual(names('WA'), ['Wallet']);
  assert.deepEqual(names('mail'), ['Kite Mail']);
  assert.deepEqual(names('微'), ['微信']);
  assert.deepEqual(names('忘'), ['备忘录']);
  // The package's own name, from two letters on and from its start: 相机 is `camera` underneath.
  assert.deepEqual(names('cam'), ['相机']);
  assert.deepEqual(names('we'), ['Nimbus Weather', 'Inkwell', '微信']);
  assert.deepEqual(names('c'), [], 'one letter does not go fishing in package names');
  assert.deepEqual(names('zzz'), []);
});

test('the masthead clock: 24- and 12-hour, both languages, and when it next changes', () => {
  const friday = new Date(2026, 11, 11, 9, 41, 12, 300);
  assert.deepEqual(clockText(friday, 'en', true), {hours: '09', minutes: '41', period: '', date: 'Friday · December 11'});
  assert.deepEqual(clockText(friday, 'zh', true), {hours: '09', minutes: '41', period: '', date: '12月11日 · 星期五'});
  assert.deepEqual(clockText(friday, 'en', false), {hours: '9', minutes: '41', period: 'AM', date: 'Friday · December 11'});
  assert.equal(clockText(new Date(2026, 0, 4, 0, 5), 'en', false).hours, '12');
  assert.equal(clockText(new Date(2026, 0, 4, 0, 5), 'en', false).period, 'AM');
  assert.equal(clockText(new Date(2026, 0, 4, 12, 0), 'en', false).hours, '12');
  assert.equal(clockText(new Date(2026, 0, 4, 12, 0), 'zh', false).period, '下午');
  assert.equal(clockText(new Date(2026, 0, 4, 23, 59), 'zh', false).hours, '11');
  assert.equal(clockText(new Date(2026, 0, 4, 23, 59), 'en', true).date, 'Sunday · January 4');
  assert.equal(clockText(new Date(2026, 0, 4, 23, 59), 'zh', true).date, '1月4日 · 星期日');
  // 12.3 s into the minute: 47.7 s to go, plus a hair so the tick lands inside the new minute.
  assert.equal(msToNextMinute(friday), 47_700 + 40);
  assert.equal(msToNextMinute(new Date(2026, 0, 1, 0, 0, 0, 0)), 60_040);
  assert.ok(msToNextMinute(new Date(2026, 0, 1, 0, 0, 59, 999)) > 0);
});

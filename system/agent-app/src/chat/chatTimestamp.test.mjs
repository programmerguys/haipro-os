import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {
  formatClock, formatSeparator, isRevealGesture, revealOffset, rowTimes, timeSeparators,
  TIME_GAP_MS, TIME_REVEAL_MAX, TIME_REVEAL_OVERSHOOT, TIME_REVEAL_SLOP, TIME_REVEAL_WIDTH,
} from './chatTimestamp.ts';

// Local wall-clock times, so the expectations hold in any time zone. "Now" is Tuesday 8 Dec 2026, 15:00.
const at = (y, m, d, h = 0, min = 0, s = 0) => new Date(y, m - 1, d, h, min, s).getTime();
const NOW = at(2026, 12, 8, 15, 0);
const MIN = 60_000;

const user = (id, startedAtMs, extra = {}) => ({id: `${id}/u`, turnId: id, role: 'user', ...(startedAtMs ? {startedAtMs} : {}), ...extra});
const reply = (id, startedAtMs, completedAtMs) => ({id: `${id}/a`, turnId: id, role: 'assistant',
  ...(startedAtMs ? {startedAtMs} : {}), ...(completedAtMs ? {completedAtMs} : {})});

test('the gap is five minutes: 4:59 apart shares a line, 5:00 apart opens one', () => {
  assert.equal(TIME_GAP_MS, 300_000);
  const t0 = at(2026, 12, 8, 9, 0);
  const rows = [user('a', t0), reply('a', t0, t0 + 10_000),
    user('b', t0 + 10_000 + 5 * MIN - 1000), reply('b', t0 + 10_000 + 5 * MIN - 1000, t0 + 10_000 + 5 * MIN - 500),
    user('c', t0 + 10_000 + 5 * MIN - 500 + TIME_GAP_MS), reply('c', t0 + 10_000 + 5 * MIN - 500 + TIME_GAP_MS)];
  const lines = timeSeparators(rows, NOW);
  assert.deepEqual([...lines.keys()], ['a/u', 'c/u']);
  assert.deepEqual(lines.get('a/u'), {atMs: t0, withDay: true}, 'the conversation opens with a line naming the day');
  assert.equal(lines.get('c/u').withDay, false, 'a gap within the same day shows only the time');
});

test('never a stamp per bubble: a quick exchange has one line, however many rows it has', () => {
  const t0 = at(2026, 12, 8, 10, 0);
  const rows = [];
  for (let i = 0; i < 12; i++) rows.push(user(`t${i}`, t0 + i * 20_000), reply(`t${i}`, t0 + i * 20_000, t0 + i * 20_000 + 8000));
  assert.equal(timeSeparators(rows, NOW).size, 1);
});

test('a new calendar day opens a line even after a short gap, and names its day', () => {
  const late = at(2026, 12, 7, 23, 58), early = at(2026, 12, 8, 0, 1);
  const lines = timeSeparators([user('a', late), reply('a', late, late + 30_000), user('b', early)], NOW);
  assert.deepEqual([...lines.keys()], ['a/u', 'b/u']);
  assert.equal(lines.get('b/u').withDay, true);
  assert.equal(formatSeparator(lines.get('a/u').atMs, NOW, 'en', true), 'Yesterday 23:58');
  assert.equal(formatSeparator(lines.get('b/u').atMs, NOW, 'zh', true), '今天 00:01');
});

test('rows without a moment never open a line or reset the gap, and nothing is drawn twice', () => {
  const t0 = at(2026, 12, 8, 11, 0);
  const rows = [{id: 'imported', role: 'assistant'}, user('a', t0), reply('a', t0), {id: 'lost', role: 'user'},
    user('b', t0 + 2 * MIN), user('c', t0 + 7 * MIN)];
  const lines = timeSeparators(rows, NOW);
  assert.deepEqual([...lines.keys()], ['a/u', 'c/u']);
  assert.equal(new Set([...lines.values()].map(line => line.atMs)).size, lines.size);
  assert.deepEqual(timeSeparators([], NOW), new Map());
});

test('a clock that moves back never opens a gap line', () => {
  const t0 = at(2026, 12, 8, 12, 0);
  const lines = timeSeparators([user('a', t0 + 20 * MIN), user('b', t0), user('c', t0 + 22 * MIN)], NOW);
  assert.deepEqual([...lines.keys()], ['a/u']);
});

test('row moments: a user row reads its turn start from the reply, a reply is when it landed, a fresh send is now', () => {
  const t0 = at(2026, 12, 8, 13, 0);
  const rows = [user('a'), reply('a', t0, t0 + 7 * MIN), reply('b', t0 + 8 * MIN),
    {id: 'optimistic/r1/user', turnId: 'optimistic/r1', role: 'user'}, {id: 'optimistic/r1/assistant', turnId: 'optimistic/r1', role: 'assistant'}];
  assert.deepEqual(rowTimes(rows, NOW), [t0, t0 + 7 * MIN, t0 + 8 * MIN, NOW, NOW]);
  // A reply that took seven minutes arrives after a gap: it gets its own line, as a late answer does in Messages.
  assert.deepEqual([...timeSeparators(rows.slice(0, 2), NOW).keys()], ['a/u', 'a/a']);
});

test('formats: today, yesterday, this week, earlier this year, another year — in both languages', () => {
  const cases = [
    [at(2026, 12, 8, 3, 15), false, '03:15', '03:15'],
    [at(2026, 12, 8, 3, 15), true, 'Today 03:15', '今天 03:15'],
    [at(2026, 12, 7, 22, 40), false, 'Yesterday 22:40', '昨天 22:40'],
    [at(2026, 12, 6, 19, 20), false, 'Sun 19:20', '周日 19:20'],
    [at(2026, 12, 2, 8, 5), false, 'Wed 08:05', '周三 08:05'],
    [at(2026, 12, 1, 9, 0), false, 'Dec 1, 09:00', '12月1日 09:00'],
    [at(2026, 12, 5, 14, 20) - 7 * 86_400_000 + 3 * 86_400_000, false, 'Dec 1, 14:20', '12月1日 14:20'],
    [at(2026, 1, 5, 14, 20), false, 'Jan 5, 14:20', '1月5日 14:20'],
    [at(2025, 12, 5, 14, 20), false, 'Dec 5, 2025, 14:20', '2025年12月5日 14:20'],
    [at(2025, 12, 31, 23, 59), true, 'Dec 31, 2025, 23:59', '2025年12月31日 23:59'],
  ];
  for (const [ms, withDay, en, zh] of cases) {
    assert.equal(formatSeparator(ms, NOW, 'en', withDay), en);
    assert.equal(formatSeparator(ms, NOW, 'zh', withDay), zh);
  }
});

test('across New Year, last week stays a weekday and yesterday stays yesterday', () => {
  const newYear = at(2027, 1, 2, 10, 0);
  assert.equal(formatSeparator(at(2027, 1, 1, 21, 0), newYear, 'en'), 'Yesterday 21:00');
  assert.equal(formatSeparator(at(2026, 12, 29, 21, 0), newYear, 'zh'), '周二 21:00');
  assert.equal(formatSeparator(at(2026, 12, 20, 21, 0), newYear, 'en'), 'Dec 20, 2026, 21:00');
});

test('the revealed minute is 24-hour HH:mm with tabular-friendly zero padding', () => {
  assert.equal(formatClock(at(2026, 12, 8, 0, 5)), '00:05');
  assert.equal(formatClock(at(2026, 12, 8, 23, 59, 59)), '23:59');
});

test('the slide starts only on a clear leftward move, follows the finger, then resists', () => {
  assert.equal(isRevealGesture(-TIME_REVEAL_SLOP + 1, 0), false, 'within the slop');
  assert.equal(isRevealGesture(-30, 0), true);
  assert.equal(isRevealGesture(-30, 20), false, 'diagonal: the list keeps scrolling');
  assert.equal(isRevealGesture(30, 0), false, 'rightward');
  assert.equal(revealOffset(10), 0);
  assert.equal(revealOffset(-20), -20);
  assert.equal(revealOffset(-TIME_REVEAL_WIDTH), -TIME_REVEAL_WIDTH);
  assert.equal(revealOffset(-TIME_REVEAL_WIDTH - 30), -(TIME_REVEAL_WIDTH + 6), 'resists past the column');
  assert.equal(revealOffset(-TIME_REVEAL_WIDTH - 100), -TIME_REVEAL_MAX, 'and stops at the bound');
});

test('the slide is hard-bounded: no drag, however long or malformed, carries the rows past the minute column', () => {
  // Pixel 9 regression: a ~300 dp swipe left the whole conversation ~100 dp off the left edge.
  for (const dx of [-120, -300, -412, -2000, -1e9, -Infinity, Number.NaN]) {
    const offset = revealOffset(dx);
    assert.ok(offset >= -TIME_REVEAL_MAX && offset <= 0, `dx ${dx} -> ${offset}`);
  }
  assert.equal(TIME_REVEAL_MAX, TIME_REVEAL_WIDTH + TIME_REVEAL_OVERSHOOT);
  assert.ok(TIME_REVEAL_MAX <= 72, 'the slide never moves the rows much more than the minute column');
  assert.equal(revealOffset(-1e9), -TIME_REVEAL_MAX);
  assert.equal(revealOffset(Number.NaN), 0);
});

test('every way back to rest ends at 0 on one driver, and a vertical drag snaps the rows home', () => {
  const source = readFileSync(new URL('./MessageTimeSeparator.tsx', import.meta.url), 'utf8');
  const hook = source.slice(source.indexOf('export function useTimeReveal'), source.indexOf('export function TimeRevealProvider'));
  // The finger drives the value from JS; a native-driven settle would leave JS and native disagreeing mid-spring.
  assert.match(source, /TIME_REVEAL_SETTLE = \{toValue: 0, useNativeDriver: false/);
  assert.doesNotMatch(source, /useNativeDriver: true/);
  assert.match(hook, /onPanResponderRelease: settle/);
  assert.match(hook, /onPanResponderTerminate: settle/);
  assert.match(hook, /start\(\(\{finished\}\) => \{ if \(finished\) offset\.setValue\(0\); \}\)/);
  assert.match(hook, /const reset = \(\) => \{ offset\.stopAnimation\(\); offset\.setValue\(0\); \}/);
  // The row clamps the offset itself, so nothing drives it past the bound.
  const row = source.slice(source.indexOf('export function TimeRevealRow'));
  assert.match(row, /inputRange: \[-TIME_REVEAL_MAX, 0\], outputRange: \[-TIME_REVEAL_MAX, 0\], extrapolate: 'clamp'/);
  assert.match(row, /transform: \[\{translateX\}\]/);
  const screen = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(screen, /onScrollBeginDrag=\{\(\) => \{timeReveal\.reset\(\); markScroll\('dragBegin'\);\}\}/);
});

test('the chat list draws the time lines around its rows, and the row renderers stay free of them', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  const render = source.slice(source.indexOf('renderItem={({item: block, index}) => {'), source.indexOf('ListFooterComponent='));
  assert.match(render, /<TimeRevealRow atMs=\{rowTiming\.times\.get\(block\.id\)\}/);
  assert.match(render, /<MessageTimeSeparator atMs=\{separator\.atMs\}/);
  assert.match(source, /<View style=\{styles\.flex\} \{\.\.\.timeReveal\.panHandlers\}>\s*<FlatList/);
  const pick = name => {
    const start = source.indexOf(`\nfunction ${name}(`);
    assert.ok(start >= 0, name);
    return source.slice(start + 1, source.indexOf('\n}\n', start) + 2);
  };
  // The time lines wrap the rows from outside; the shared renderers never draw them themselves.
  for (const name of ['UserMessage', 'ReplyMessage', 'MessageBody', 'WorkStatus']) assert.doesNotMatch(pick(name), /TimeReveal|MessageTimeSeparator/);
});

test('the separator is quiet: 11 dp, tabular digits, the placeholder tone, no box or rule', () => {
  const source = readFileSync(new URL('./MessageTimeSeparator.tsx', import.meta.url), 'utf8');
  const style = source.slice(source.indexOf('separatorText:'), source.indexOf('\n', source.indexOf('separatorText:')));
  assert.match(style, /fontSize: 11/);
  assert.match(style, /fontVariant: \['tabular-nums'\]/);
  assert.match(style, /chatColors\.textPlaceholder/);
  const block = source.slice(source.indexOf('separator:'), source.indexOf('\n', source.indexOf('separator:')));
  assert.doesNotMatch(block, /background|border/);
});

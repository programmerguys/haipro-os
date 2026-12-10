// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {parseSnapshot} from './feed.ts';
import {foldRows, runRows} from './runStrip.ts';
import {fusionTokens} from './tokens.ts';
import {fusionTextFor} from '../i18n/fusion.ts';
import {PAGE_ICONS} from './page/pageIcons.ts';
import {
  APP_TONES, BODY_TOP, FALLBACK_STATUS_BAR, LCD_COLUMNS, LCD_GLYPHS, LCD_ROWS, TABS_HEIGHT, TAB_HIT_SLOP, appTone, bodyTop, boxShadow, cardShadow, chatTopInset, composite,
  estimateHeaderBottom, isLatin, lcdLayout, metricText, pageTop, parseColor, resolvePageTheme, splitRuns, stripHeight, typeStyle, underChatColor,
} from './page/pageLayout.ts';
import {SHOT_NOW, SHOT_RULES, SHOT_SAVED, SNAPSHOT_EIGHT, SNAPSHOT_FIVE, SNAPSHOT_NONE, SNAPSHOT_TWO} from './page/shots/fixtures.ts';

const HERE = import.meta.dirname;
const APP = path.resolve(HERE, '../..');
const REPO = path.resolve(APP, '../..');
const PAGE = path.join(HERE, 'page');
const read = (...parts) => fs.readFileSync(path.join(...parts), 'utf8');
const pageFiles = fs.readdirSync(PAGE).filter(name => /\.tsx?$/.test(name));
const sources = Object.fromEntries(pageFiles.map(name => [name, read(PAGE, name)]));
/** Code only: comments name the things the code must not do. */
const code = text => text.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');

test('the chat\'s top inset follows the strip from no rows to five', () => {
  // Frames d1–d4: status bar 60 → page top 62; two rows → strip 62–158, tabs 170–214, body 226, first line 232.
  const top = pageTop(60);
  assert.equal(top, 62);
  assert.equal(TABS_HEIGHT, 44);
  const bottoms = [0, 1, 2, 3, 4, 5].map(rows => estimateHeaderBottom(top, rows));
  assert.deepEqual(bottoms, [106, 170, 214, 258, 302, 346]);
  assert.deepEqual(bottoms.map(chatTopInset), [124, 188, 232, 276, 320, 364]);
  assert.deepEqual(bottoms.map(bodyTop), [118, 182, 226, 270, 314, 358]);
  for (let rows = 1; rows <= 5; rows += 1) assert.equal(chatTopInset(bottoms[rows]) - chatTopInset(bottoms[rows - 1]), rows === 1 ? 64 : 44, `row ${rows}`);
  // No rows: the strip is not there, and neither is the gap it would have had under it.
  assert.equal(stripHeight(0), 0);
  assert.equal(stripHeight(0, true), 0);
  assert.equal(bottoms[0], top + TABS_HEIGHT);
  // Frame e4: five rows are 228 dp, tabs at 302–346. Eight tasks: five rows and the "3 more" line.
  assert.deepEqual([stripHeight(2), stripHeight(5), stripHeight(5, true)], [96, 228, 272]);
  assert.equal(estimateHeaderBottom(top, 5, true), 390);
  assert.equal(BODY_TOP, 6);
});

test('a tab segment is touched over 44 dp: its touch area grows up and down only, and nothing drawn moves', () => {
  const {padding, gap, height} = fusionTokens.size.tabs;
  // Drawn 36 dp; touched through the trough's padding above and below it.
  assert.ok(height < fusionTokens.size.minTouch, 'the segment alone is under the minimum, which is why it needs the slop');
  assert.ok(height + 2 * padding >= fusionTokens.size.minTouch);
  assert.equal(height + TAB_HIT_SLOP.top + TAB_HIT_SLOP.bottom, 44);
  // The slop stays inside the trough (so it changes no layout), and never reaches the segment 2 dp away.
  assert.deepEqual(TAB_HIT_SLOP, {top: padding, bottom: padding});
  assert.deepEqual(Object.keys(TAB_HIT_SLOP).sort(), ['bottom', 'top'], 'no left or right');
  assert.equal(height + TAB_HIT_SLOP.top + TAB_HIT_SLOP.bottom, TABS_HEIGHT);
  assert.ok(gap < fusionTokens.size.minTouch - height, 'a sideways slop of the same size would overlap the next segment');
  // The segment passes it to the pressable, which hands it to the touch target unchanged.
  const tabs = code(sources['FusionTabs.tsx']), theme = code(sources['pageTheme.tsx']);
  assert.match(tabs, /<PressScale testID=\{testID\} onPress=\{onPress\} hitSlop=\{TAB_HIT_SLOP\} accessibilityRole="tab"/);
  assert.equal([...tabs.matchAll(/hitSlop/g)].length, 1);
  assert.match(theme, /hitSlop\?: number \| Insets;/);
  assert.match(theme, /<Pressable \{\.\.\.a11y\} onPress=\{onPress\} disabled=\{disabled\} hitSlop=\{hitSlop\}/);
  // What is drawn is as it was: the trough's padding and the segment's height are still the tokens'.
  assert.match(tabs, /tabs: \{flexDirection: 'row', gap: spec\.gap, padding: spec\.padding, borderRadius: 999\},/);
  assert.match(tabs, /tab: \{height: spec\.height, borderRadius: 999, alignItems: 'center', justifyContent: 'center'\},/);
});

test('the layout follows the real rows: snapshot → rows → fold → header', () => {
  const header = (snapshot, open) => {
    const folded = foldRows(runRows(snapshot, SHOT_NOW), open);
    return [folded.rows.length, folded.more, estimateHeaderBottom(62, folded.rows.length, folded.more > 0)];
  };
  assert.deepEqual(header(SNAPSHOT_NONE, false), [0, 0, 106]);
  assert.deepEqual(header(SNAPSHOT_TWO, false), [2, 0, 214]);
  assert.deepEqual(header(SNAPSHOT_TWO, true), [2, 0, 214], 'two rows cannot expand');
  assert.deepEqual(header(SNAPSHOT_FIVE, false), [2, 0, 214]);
  assert.deepEqual(header(SNAPSHOT_FIVE, true), [5, 0, 346]);
  assert.deepEqual(header(SNAPSHOT_EIGHT, true), [5, 3, 390]);
  // The board's rows, in the board's order (frame e4).
  assert.deepEqual(runRows(SNAPSHOT_FIVE, SHOT_NOW).map(row => [row.kind, row.node || '本机', row.title]), [
    ['needs', 'Mac mini', '推送到 PR #148？'], ['running', 'Mac mini', '重写任务通知'], ['running', 'MacBook Air', '整理 Q4 复盘'],
    ['running', '本机', '汇总今天的通知'], ['done', 'Mac mini', '修好 3 个测试']]);
  // The fixtures are real snapshots: the reader takes them.
  for (const snapshot of [SNAPSHOT_TWO, SNAPSHOT_FIVE, SNAPSHOT_EIGHT]) assert.ok(parseSnapshot({schema: 'haipro.fusion-feed/1', ...snapshot}));
  assert.equal(SHOT_SAVED.length, 4);
  assert.equal(SHOT_RULES.rules.length, 2);
});

test('the status bar: its height and 2 dp, with the -1 chat\'s fallback when Android reports none', () => {
  assert.equal(fusionTokens.size.page.topExtra, 2);
  assert.equal(pageTop(48), 50);
  assert.equal(pageTop(52.38), 54);
  for (const missing of [undefined, null, 0, Number.NaN, -3]) assert.equal(pageTop(missing), FALLBACK_STATUS_BAR + 2);
  assert.match(read(APP, 'src/minusone/minusOneLayout.ts'), /export const FALLBACK_STATUS_BAR = 32;/);
  assert.equal(FALLBACK_STATUS_BAR, 32);
});

test('under the chat: the colour its own tint turns into the page colour, in both appearances', async () => {
  const {applyChatAppearance, chatColors} = await import('../chat/chatTheme.ts');
  for (const theme of ['light', 'dark']) {
    applyChatAppearance(theme);
    const page = fusionTokens.color[theme].page, tint = chatColors.backdropTint;
    const under = underChatColor(page, tint);
    assert.notEqual(under, page, `${theme}: the tint is translucent, so something is solved`);
    const seen = parseColor(composite(under, tint)), want = parseColor(page);
    for (const channel of ['r', 'g', 'b']) assert.ok(Math.abs(seen[channel] - want[channel]) <= 1, `${theme}.${channel}: ${composite(under, tint)} vs ${page}`);
  }
  applyChatAppearance('dark');
  // A tint that cannot be undone leaves the page colour as it is.
  assert.equal(underChatColor('#F1F1F3', 'rgba(0,0,0,0.88)'), '#F1F1F3', 'a light page under the dark chat\'s tint: no colour could do it');
  assert.equal(underChatColor('#111113', '#000000'), '#111113', 'opaque');
  assert.equal(underChatColor('#111113', 'not-a-colour'), '#111113');
  assert.equal(underChatColor('rgba(0,0,0,0.5)', 'rgba(0,0,0,0.5)'), 'rgba(0,0,0,0.5)');
  assert.deepEqual(parseColor('rgba(255,255,255,0.24)'), {r: 255, g: 255, b: 255, a: 0.24});
  assert.deepEqual(parseColor('#FF5A1F'), {r: 255, g: 90, b: 31, a: 1});
  assert.equal(parseColor('rgb(300,0,0)'), null);
});

test('light or dark: the same rule as Home\'s FusionAppearance for the -1 page', () => {
  const kotlin = read(APP, 'modules/taku-home/android/src/main/java/org/agentos/agent/home/fusion/core/FusionAppearance.kt');
  assert.match(kotlin, /Surface\.MinusOne -> when \(minusOne\) \{\s*"light" -> Theme\.Light\s*"dark" -> Theme\.Dark\s*"system" -> if \(systemDark\) Theme\.Dark else Theme\.Light\s*else -> if \(chatDark\) Theme\.Dark else Theme\.Light/);
  for (const chat of ['light', 'dark']) {
    assert.equal(resolvePageTheme(chat), chat);
    assert.equal(resolvePageTheme(chat, null), chat);
    assert.equal(resolvePageTheme(chat, {minusOne: 'chat', systemDark: chat !== 'dark'}), chat);
    assert.equal(resolvePageTheme(chat, {minusOne: 'light'}), 'light');
    assert.equal(resolvePageTheme(chat, {minusOne: 'dark'}), 'dark');
    assert.equal(resolvePageTheme(chat, {minusOne: 'system', systemDark: true}), 'dark');
    assert.equal(resolvePageTheme(chat, {minusOne: 'system', systemDark: false}), 'light');
    assert.equal(resolvePageTheme(chat, {minusOne: 'system'}), chat, 'no system answer: the chat\'s');
    assert.equal(resolvePageTheme(chat, {minusOne: 'purple'}), chat);
  }
  const port = JSON.parse(read(REPO, 'spec/live-policy/ports/fusion.appearance.params.json'));
  assert.deepEqual(port.params.minusOne.values, ['chat', 'system', 'light', 'dark']);
  assert.equal(port.params.minusOne.default, 'chat');
});

test('type: Latin and Chinese each take their face, Latin tracks −1 % and Chinese 0', () => {
  assert.deepEqual(typeStyle('runState', 'latin'), {fontFamily: 'TakuBodyMedium', fontSize: 14, lineHeight: 19.88, letterSpacing: -0.14});
  assert.deepEqual(typeStyle('runState', 'cjk'), {fontFamily: 'TakuChineseMedium', fontSize: 14, lineHeight: 19.88, letterSpacing: 0});
  assert.deepEqual(typeStyle('runMeta', 'latin'), {fontFamily: 'TakuBody', fontSize: 12, lineHeight: 15.6, letterSpacing: -0.12});
  assert.equal(typeStyle('pageTitle', 'latin').fontFamily, 'TakuDisplay');
  assert.equal(typeStyle('pageTitle', 'cjk').fontFamily, 'TakuChinese');
  assert.equal(typeStyle('metricUnit', 'latin').fontFamily, 'TakuDisplay');
  // A token with its own tracking keeps it for both scripts (the small heads).
  assert.equal(typeStyle('setHead', 'cjk').letterSpacing, 0.72);
  assert.equal(typeStyle('metricLabel', 'latin').letterSpacing, 0.88);
  // Every face is one the app really bundles.
  const fonts = read(APP, 'src/theme/useTakuFonts.ts');
  for (const [name, spec] of Object.entries(fusionTokens.type)) {
    if (name === 'family' || spec.family === 'num') continue;
    for (const script of ['latin', 'cjk']) assert.ok(fonts.includes(`${typeStyle(name, script).fontFamily}:`), `${name}/${script}`);
  }
});

test('runs: the board\'s unicode ranges decide which font draws a character', () => {
  assert.deepEqual(splitRuns('Mac mini · Claude'), [{script: 'latin', text: 'Mac mini · Claude'}]);
  assert.deepEqual(splitRuns('推送到 PR #148？'), [{script: 'cjk', text: '推送到 '}, {script: 'latin', text: 'PR #148'}, {script: 'cjk', text: '？'}]);
  assert.deepEqual(splitRuns('整理 Q4 复盘').map(run => run.script), ['cjk', 'latin', 'cjk']);
  assert.deepEqual(splitRuns(''), []);
  // The dash, the curly quotes and the ellipsis are set in the Chinese face; the middle dot and @ in the Latin one.
  for (const char of ['—', '‘', '’', '“', '”', '…', '，', '。', '「', '中', 'あ']) assert.ok(!isLatin(char.codePointAt(0)), char);
  for (const char of ['a', 'Z', '0', '@', '#', '·', '–', ' ', '?', 'é']) assert.ok(isLatin(char.codePointAt(0)), char);
  assert.equal(splitRuns('😀 ok').map(run => run.text).join(''), '😀 ok', 'astral characters stay whole');
  for (const sample of ['It waits until you reach for it.', '鲤鱼门望京店 · 周六 19:30 · 6 人位', 'Fusion Mode 评审稿 v2']) assert.equal(splitRuns(sample).map(run => run.text).join(''), sample);
});

test('shadows: the card shadow in light, a 1 px ring in dark, inset rings first', () => {
  assert.equal(cardShadow('light'), '0px 1px 2px 0px rgba(0,0,0,0.04)');
  assert.equal(cardShadow('dark'), '0px 0px 0px 1px rgba(255,255,255,0.06)');
  assert.equal(boxShadow([], {width: 1.5, color: 'rgba(0,0,0,0.16)'}), 'inset 0px 0px 0px 1.5px rgba(0,0,0,0.16)');
  assert.equal(boxShadow(fusionTokens.shadow.light.card, {width: 1.5, color: '#000'}), 'inset 0px 0px 0px 1.5px #000, 0px 1px 2px 0px rgba(0,0,0,0.04)');
  assert.deepEqual([...APP_TONES], ['sand', 'sage', 'mist', 'lavender', 'peach', 'rose']);
  assert.deepEqual([0, 1, 5, 6, 13, -1].map(appTone), ['sand', 'sage', 'rose', 'sand', 'sage', 'rose']);
  for (const tone of APP_TONES) assert.ok(fusionTokens.color.light[tone] && fusionTokens.color.dark[tone], tone);
});

test('the dot-matrix numerals: ten glyphs on 5 × 7, laid out as the board\'s sit in their line', () => {
  assert.deepEqual(Object.keys(LCD_GLYPHS), ['0', '1', '2', '3', '4', '5', '6', '7', '8', '9']);
  for (const [digit, rows] of Object.entries(LCD_GLYPHS)) {
    assert.deepEqual([rows.length, rows[0].length], [LCD_ROWS, LCD_COLUMNS], digit);
    for (const row of rows) assert.match(row, /^[#.]{5}$/, digit);
    assert.ok(rows.join('').includes('#'), digit);
  }
  assert.equal(new Set(Object.values(LCD_GLYPHS).map(rows => rows.join('/'))).size, 10, 'no two digits look alike');
  const size = fusionTokens.type.metricNum.size;
  assert.equal(size, 30);
  const two = lcdLayout('2', size), pair = lcdLayout('37', size);
  // A cell is 3 dp; a digit advances 17.7 dp (0.6 em less 1 %); the digits are 21 dp high, 3.75 dp down.
  assert.equal(two.height, 30);
  assert.ok(Math.abs(two.width - 17.7) < 1e-9 && Math.abs(pair.width - 35.4) < 1e-9);
  assert.ok(Math.abs(two.baseline - 24.75) < 1e-9);
  assert.equal(two.dots.length, LCD_GLYPHS['2'].join('').split('#').length - 1);
  assert.equal(pair.dots.length, (LCD_GLYPHS['3'].join('') + LCD_GLYPHS['7'].join('')).split('#').length - 1);
  assert.equal(Math.min(...two.dots.map(dot => dot.y)), 3.75);
  assert.ok(Math.max(...two.dots.map(dot => dot.y)) + two.dot <= two.baseline + 1e-9);
  assert.ok(Math.max(...pair.dots.map(dot => dot.x)) + pair.dot <= pair.width);
  assert.ok(two.dot < size / 10, 'dots do not touch');
  assert.deepEqual(lcdLayout('', size).dots, []);
  assert.equal(lcdLayout('1x', size).dots.every(dot => dot.x < 17.7), true, 'a character without a glyph takes its place and stays empty');
  assert.deepEqual([0, 2, 37, 9999, 10000, -4, 3.9, Number.NaN].map(metricText), ['0', '2', '37', '9999', '9999', '0', '3', '0']);
  // Drawn, not set in a font: the app bundles no Doto.
  assert.ok(!read(APP, 'src/theme/useTakuFonts.ts').includes('Doto'));
  assert.equal(fusionTokens.type.metricNum.family, 'num');
});

test('icons are the design system\'s own drawings, path for path', () => {
  const attribute = (xml, name) => new RegExp(`android:${name}="([^"]*)"`).exec(xml)?.[1];
  assert.deepEqual(Object.keys(PAGE_ICONS).sort(), ['app', 'at', 'bookmark', 'calendar', 'check', 'chevron_right', 'close', 'data', 'document', 'image', 'link', 'pencil', 'plus', 'search']);
  for (const [name, icon] of Object.entries(PAGE_ICONS)) {
    const xml = read(REPO, 'system/assistant/res/drawable', `ic_taku_${name}.xml`);
    assert.equal(icon.viewBox, `0 0 ${attribute(xml, 'viewportWidth')} ${attribute(xml, 'viewportHeight')}`, name);
    const native = [...xml.matchAll(/<path\s[^>]*\/>/g)].map(match => match[0]);
    assert.equal(icon.paths.length, native.length, name);
    icon.paths.forEach((shape, index) => {
      assert.equal(shape.d, attribute(native[index], 'pathData'), `${name}: path`);
      assert.equal(shape.fill, attribute(native[index], 'fillColor') ? 'currentColor' : 'none', `${name}: fill`);
      if (attribute(native[index], 'strokeColor')) assert.equal(shape.strokeWidth, Number(attribute(native[index], 'strokeWidth')), `${name}: stroke width`);
      else assert.equal(shape.stroke, undefined, `${name}: no invented stroke`);
    });
  }
  // Every icon a component names is in the set.
  for (const [file, text] of Object.entries(sources)) {
    for (const [, name] of text.matchAll(/<PageIcon name="([a-z_]+)"/g)) assert.ok(name in PAGE_ICONS, `${file}: ${name}`);
  }
});

test('every colour and type token a component uses exists in both themes', () => {
  const colours = new Set(Object.keys(fusionTokens.color.light));
  const types = new Set(Object.keys(fusionTokens.type));
  for (const [file, text] of Object.entries(sources)) {
    for (const [, name] of code(text).matchAll(/\bcolor\.([A-Za-z0-9]+)\b/g)) assert.ok(colours.has(name), `${file}: color.${name}`);
    for (const [, name] of code(text).matchAll(/(?:<FText type="|spans\(\{type: '|typeStyle\('|lineFamily\(')([A-Za-z]+)/g)) assert.ok(types.has(name), `${file}: type ${name}`);
    assert.doesNotMatch(code(text), /['"]#[0-9A-Fa-f]{3,8}['"]/, `${file}: a literal colour instead of a token`);
  }
  // Orange is for "look here" only: the strip's two dots and the current step, and the caret.
  const brand = Object.entries(sources).filter(([, text]) => /color\.brand\b/.test(code(text))).map(([file]) => file).sort();
  assert.deepEqual(brand, ['FusionRunStrip.tsx', 'SavedTab.tsx']);
  assert.doesNotMatch(code(sources['pageTheme.tsx']), /backgroundColor: color\.brand/, 'no orange-filled button');
});

test('the page registers itself where MinusOneFeedRoot looks, and wraps the chat it is handed', () => {
  assert.match(sources['index.ts'], /^import \{registerFusionPage\} from '\.\.\/fusionPage';\nimport \{FusionPage\} from '\.\/FusionPage';\n\nregisterFusionPage\(FusionPage\);\n$/m);
  assert.match(read(APP, 'src/minusone/MinusOneFeedRoot.tsx'), /import '\.\.\/fusion\/page';/);
  const page = sources['FusionPage.tsx'], chat = sources['ChatTab.tsx'];
  assert.match(chat, /useMemo<ChatHost>\(\(\) => \(\{\.\.\.host, chrome: 'bare', topInset\}\), \[host, topInset\]\)/);
  assert.match(chat, /<ChatHostProvider host=\{bare\}>\{children\}<\/ChatHostProvider>/);
  assert.match(page, /<ChatTab topInset=\{BODY_TOP\}>\{chat\}<\/ChatTab>/, 'the chat starts where any tab\'s content starts');
  // A fault in the page's own drawing falls back to the conversation alone, as the -1 page was before Fusion.
  assert.match(page, /render\(\) \{ return this\.state\.failed \? this\.props\.chat : this\.props\.children; \}/);
  assert.match(page, /return <PageBoundary chat=\{props\.chat\}><BoundPage \{\.\.\.props\}\/><\/PageBoundary>;/);
  // The chat is never rebuilt by the page: it is the element it was given, in a layer that is always mounted.
  assert.equal([...page.matchAll(/<ChatTab\b/g)].length, 1);
  for (const text of Object.values(sources)) assert.doesNotMatch(text, /AgentChatScreen'|useAgentController/, 'the page never mounts a chat of its own');
  assert.match(page, /pointerEvents=\{chatShown \? 'auto' : 'none'\}/);
  assert.match(page, /importantForAccessibility=\{chatShown \? 'auto' : 'no-hide-descendants'\}/);
  // The chat and every other body take the same rectangle under the header.
  assert.match(page, /style=\{\[styles\.body, \{top: bodyStart, backgroundColor: underChat\}, !chatShown && styles\.hidden\]\}/);
  assert.match(page, /\{!chatShown && <View testID=\{`fusion-body-\$\{state\.tab\}`\} style=\{\[styles\.body, \{top: bodyStart, backgroundColor: color\.page\}\]\}>\{body\}<\/View>\}/);
});

test('a tab that is not showing is not mounted: it holds no listener, timer or request', () => {
  const page = sources['FusionPage.tsx'];
  assert.match(page, /const body = state\.tab === 'apps' \? <AppsTab [^\n]+\n\s+: state\.tab === 'saved' \? <SavedTab [^\n]+\n\s+: state\.tab === 'settings' \? <SettingsTab [^\n]+ : null;/);
  // One feed and one page store for the whole page.
  const binding = sources['pageBinding.ts'];
  assert.equal([...binding.matchAll(/createFeed\(/g)].length, 1);
  assert.equal([...binding.matchAll(/createPageStore\(/g)].length, 1);
  for (const [file, text] of Object.entries(sources)) if (file !== 'pageBinding.ts') assert.doesNotMatch(text, /createFeed\(|feed\.watch\(/, file);
  // The tabs clean up what they start.
  assert.match(sources['SavedTab.tsx'], /return \(\) => \{ alive\.current = false; list\.dispose\(\); \};/);
  assert.match(sources['SettingsTab.tsx'], /return \(\) => clearTimeout\(timer\);/);
  assert.match(sources['AppsTab.tsx'], /usePanelCatalog\(true\)/);
  assert.match(page, /return \(\) => clearTimeout\(timer\);/);
  assert.doesNotMatch(Object.values(sources).map(code).join('\n'), /setInterval\(/, 'no polling timer anywhere on the page');
});

test('restraint: no dialog, no sound, no vibration, no badge, no router, no feed', () => {
  const all = Object.entries(sources).filter(([file]) => !file.startsWith('shots'));
  for (const [file, text] of all) {
    const body = code(text);
    assert.doesNotMatch(body, /expo-router/, `${file}: the -1 page has no navigator`);
    assert.doesNotMatch(body, /expo-haptics|Haptics\.|Vibration\b|\.vibrate\(/, `${file}: no vibration (R5)`);
    assert.doesNotMatch(body, /Alert\.alert|<Modal\b|ToastAndroid/, `${file}: nothing pops up`);
    assert.doesNotMatch(body, /\bunread|badge|\bnotif(y|ication)/i, `${file}: no count, dot or notification`);
    assert.doesNotMatch(body, /Animated\.loop\((?![^;]*phase)/, `${file}: nothing moves on its own`);
    for (const [pressable] of body.matchAll(/<Pressable\b[^>]*>/g)) assert.match(pressable, /android_disableSound/, `${file}: a press makes no sound`);
  }
  // The only motion that repeats is the three dots while an answer is out, and it stops with reduced motion.
  assert.equal([...code(sources['pageTheme.tsx']).matchAll(/Animated\.loop\(/g)].length, 1);
  assert.match(sources['pageTheme.tsx'], /if \(!motion\) \{ phase\.setValue\(0\.5\); return; \}/);
  // Tabs carry a label and nothing else.
  const tabText = [...code(sources['FusionTabs.tsx']).matchAll(/<FText\b[^>]*>([^<]*)<\/FText>/g)].map(match => match[1]);
  assert.deepEqual(tabText, ['{label}', '{label}'], 'the two cross-fading copies of the label, and no other text');
  // What leaves the page: the broker's fusion actions, the Panel directory's own open, and a saved link.
  const outward = new Set(all.flatMap(([, text]) => [...code(text).matchAll(/fusionCall\('([a-z/]+)'/g)].map(match => match[1])));
  assert.deepEqual([...outward].sort(), ['rules/get', 'rules/set', 'saved/get', 'saved/list', 'task/answer', 'task/open']);
  assert.equal(all.filter(([, text]) => /Linking\.openURL/.test(code(text))).map(([file]) => file).join(), 'SavedTab.tsx');
  // 「查看」: the broker's `task/open` only records that the task was looked at; the page opens the conversation
  // itself, whether or not that call got through.
  assert.match(sources['FusionPage.tsx'], /fusionCall\('task\/open', \{taskId\}\)\.catch\(\(\) => undefined\);\n\s+host\.openConversation\(\);/);
});

test('motion: 200 ms for a tab and a switch, 120 ms for a press, on the ease curve; less when the system asks', () => {
  assert.deepEqual([fusionTokens.timing.tabSwitch, fusionTokens.timing.pressScale, fusionTokens.timing.reducedFade, fusionTokens.size.pressScale], [200, 120, 120, 0.97]);
  assert.deepEqual([...fusionTokens.motion.ease], [0.2, 0.7, 0.3, 1]);
  const theme = sources['pageTheme.tsx'], tabs = sources['FusionTabs.tsx'];
  assert.match(theme, /export const pageEase = Easing\.bezier\(\.\.\.fusionTokens\.motion\.ease\);/);
  assert.match(theme, /Animated\.timing\(scale, \{toValue: value, duration: timing\.pressScale, easing: ease, useNativeDriver: true\}\)/);
  assert.match(theme, /onPressIn=\{\(\) => to\(fusionTokens\.size\.pressScale\)\} onPressOut=\{\(\) => to\(1\)\}/);
  assert.match(tabs, /duration: reduced \? fusionTokens\.timing\.reducedFade : fusionTokens\.timing\.tabSwitch, easing: pageEase, useNativeDriver: true/);
  assert.match(theme, /if \(reduced\) place\.setValue\(target\);/, 'with reduced motion the knob does not travel');
  assert.match(theme, /if \(reduced\) return;/, 'and a press does not scale');
  // The page's motion answers a touch, so it does not wait for AppState (the app's Activity is not in front on the -1 page).
  for (const [file, text] of Object.entries(sources)) assert.doesNotMatch(code(text), /useMotionAllowed|AppState/, file);
});

test('copy: both languages carry every line, and say what this build really does', () => {
  const en = fusionTextFor('en'), zh = fusionTextFor('zh');
  assert.deepEqual(Object.keys(en), Object.keys(zh));
  for (const [key, value] of Object.entries(en)) {
    assert.ok(value.trim() && zh[key].trim(), key);
    assert.deepEqual([...value.matchAll(/\{[a-z]+\}/g)].map(String).sort(), [...zh[key].matchAll(/\{[a-z]+\}/g)].map(String).sort(), `${key}: same placeholders`);
  }
  assert.deepEqual([zh.tabChat, zh.tabApps, zh.tabSaved, zh.tabSettings], ['聊天', '应用', '收藏', '设置']);
  assert.deepEqual([zh.stateNeeds, zh.stateRunning, zh.stateDone, zh.stateFailed], ['等你', '在跑', '完成', '没做完']);
  assert.deepEqual([zh.appsMake, zh.savedSub, zh.savedSearch, zh.rulesHead, zh.restTitle, zh.budgetTitle, zh.longTasksTitle, zh.wakeWordTitle],
    ['说一句，做一个', 'Notebook · 只在本机', '搜索收藏', '谁可以打断我', '其余全部', '打断预算', '长任务上刘海', '唤醒词常听']);
  // Nothing promises a daily digest, a listening wake word or an @ reference in the chat: this build has none of them.
  for (const text of [...Object.values(zh), ...Object.values(en)]) assert.doesNotMatch(text, /20:00|汇总到聊天|digest|@ 引用|use @/i);
  assert.match(zh.wakeWordAbsent, /没有唤醒词/);
  // Every key is used by the page.
  const used = [...Object.values(sources), read(HERE, 'saved.ts'), read(HERE, 'rules.ts'), read(HERE, 'runStrip.ts')].join('\n');
  for (const key of Object.keys(en)) assert.ok(new RegExp(`\\b${key}\\b`).test(used), `unused copy: ${key}`);
});

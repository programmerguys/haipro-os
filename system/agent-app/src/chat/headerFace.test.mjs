import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

// The title row's Taku Bot (TakuHeaderFace): the clean 40 dp face (with zero corner badges, thought bubbles,
// or floating props) and its short status capsule beside the face, left or right, in no row of its own.
// Rendered on stub React / React Native (the same harness as takuFace.test.mjs): useState keeps its slots
// between renders of one mount, so a new line can move the bubble.
const runtime = {slots: [], index: 0};
globalThis[Symbol.for('taku.header-face-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.header-face-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const stub = names => moduleUrl(names.map(name => `export const ${name} = '${name}';`).join('\n'));
const mocks = new Map([
  ['react', moduleUrl(`
    export const Fragment = 'Fragment';
    export const createElement = (type, props, ...children) => ({type, props: {...props, ...(children.length ? {children: children.length === 1 ? children[0] : children} : {})}});
    export const memo = component => component;
    export const useEffect = () => {}, useRef = value => ({current: value}), useMemo = build => build(), useCallback = fn => fn;
    export const useState = initial => {
      const slot = runtime.index++;
      if (!(slot in runtime.slots)) runtime.slots[slot] = typeof initial === 'function' ? initial() : initial;
      return [runtime.slots[slot], next => { runtime.slots[slot] = typeof next === 'function' ? next(runtime.slots[slot]) : next; }];
    };
    export const useSyncExternalStore = (_subscribe, snapshot) => snapshot();
    export default {createElement, Fragment};
  `)],
  ['react-native', moduleUrl(`
    export const View = 'View', Text = 'Text';
    export const Appearance = {getColorScheme: () => 'light', addChangeListener: () => ({remove() {}})};
    export const Platform = {OS: 'android', select: v => v.android ?? v.default};
    export const StyleSheet = {create: value => value, hairlineWidth: 1, absoluteFill: {}};
    class Value { constructor(v) { this.v = v; } setValue(v) { this.v = v; } interpolate() { return this; } }
    const run = {start() {}, stop() {}};
    export const Animated = {View: 'Animated.View', Value, timing: () => run, loop: () => run, sequence: () => run, delay: () => run};
    export const Easing = {out: f => f, inOut: f => f, sin: t => t, cubic: t => t, linear: t => t};
  `)],
  ['react-native-svg', moduleUrl(`export default 'Svg'; export const Path = 'Path', Circle = 'Circle', Rect = 'Rect';`)],
  ['./TakuBotAvatar', stub(['TakuBotAvatar'])],
  ['./useMotionAllowed', moduleUrl(`export const useMotionAllowed = () => false;`)],
]);
const root = new URL('../', import.meta.url).href;
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (mocks.has(specifier) && context.parentURL?.startsWith(root)) return {url: mocks.get(specifier), shortCircuit: true};
    if (context.parentURL?.startsWith(root) && specifier.startsWith('.') && !/\.[a-z]+$/i.test(specifier)) {
      for (const suffix of ['.tsx', '.ts', '/index.ts']) {
        const url = new URL(`${specifier}${suffix}`, context.parentURL);
        if (existsSync(url)) return {url: url.href, shortCircuit: true};
      }
    }
    if (mocks.has(specifier)) return {url: mocks.get(specifier), shortCircuit: true};
    return nextResolve(specifier, context);
  },
  load(url, context, nextLoad) {
    if (url.startsWith('file:') && url.endsWith('.json')) return {format: 'module', shortCircuit: true, source: `export default ${readFileSync(new URL(url), 'utf8')};`};
    if (url.startsWith(root) && /\.tsx?$/.test(url)) return {format: 'module', shortCircuit: true,
      source: ts.transpileModule(readFileSync(new URL(url), 'utf8'), {compilerOptions: {jsx: ts.JsxEmit.React, module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022}}).outputText};
    return nextLoad(url, context);
  },
});
const {
  HEADER_LINES, headerLineText, bubbleRoom, bubbleSide, estimateBubbleWidth, fitsInBubble,
} = await import('./headerFace.ts');
const {TakuHeaderFace} = await import('./TakuHeaderFace.tsx');
const {avatarLineText, AVATAR_EXPRESSIONS} = await import('./avatarExpression.ts');

function* walk(node) {
  if (node == null || typeof node !== 'object') return;
  if (Array.isArray(node)) { for (const child of node) yield* walk(child); return; }
  yield node;
  yield* walk(node.props?.children);
}
const byId = (tree, pattern) => [...walk(tree)].filter(n => typeof n.props?.testID === 'string' && pattern.test(n.props.testID));
const textOf = node => node == null || typeof node === 'boolean' ? '' : typeof node !== 'object' ? String(node)
  : Array.isArray(node) ? node.map(textOf).join('') : textOf(node.props?.children);
let mount = [];
const draw = (props, fresh = false) => {
  if (fresh) mount = [];
  runtime.slots = mount;
  runtime.index = 0;
  return TakuHeaderFace({state: 'working', language: 'zh', screenWidth: 412, side: 16, rightButtons: 1, ...props});
};
/** A Pixel 9 (412 dp): 1:1 symmetric header — menu on the left, All Tasks on the right (no Collapse). */
const PIXEL = bubbleRoom(412, 16, 1);
const PIXEL_TWO_RIGHT = bubbleRoom(412, 16, 2);

test('short lines: every title-row line fits beside the face within two lines on a phone, in Chinese and English alike', () => {
  for (const language of ['zh', 'en']) {
    for (const [key, text] of Object.entries(HEADER_LINES[language])) {
      const max = language === 'zh' ? 10 : 20;
      assert.ok([...text].length <= max, `${language}.${key} 「${text}」 is at most ${max} characters`);
      assert.ok(fitsInBubble(text, PIXEL.left), `${language}.${key} fits the left gap within two lines`);
    }
  }
  assert.equal(headerLineText({expression: 'thinking', line: 'think'}, 'zh'), '正在思考…');
  assert.equal(headerLineText({expression: 'reading', line: 'read'}, 'zh'), '正在看文件…');
  assert.equal(headerLineText({expression: 'searching', line: 'search'}, 'zh'), '正在查资料…');
  assert.equal(headerLineText({expression: 'running', line: 'run'}, 'zh'), '正在运行命令…');
  assert.equal(headerLineText({expression: 'reading', line: 'check'}, 'zh'), '正在查项目…');
  assert.equal(headerLineText({expression: 'computer', line: 'delegate'}, 'zh'), '正在派任务…');
  assert.equal(headerLineText({expression: 'happy', line: 'done'}, 'zh'), '已处理好');
  assert.equal(headerLineText({expression: 'running', line: 'tool'}, 'en'), 'Working on it…');
  assert.equal(headerLineText({expression: 'thinking', line: 'think'}, 'en'), 'Thinking…');
  // Never a file name in the title row; the sidebar keeps the full sentence.
  assert.equal(headerLineText({expression: 'reading', line: 'read', subject: 'AgentChatScreen.tsx'}, 'zh'), '正在看文件…');
  assert.equal(avatarLineText({expression: 'reading', line: 'read', subject: 'app.ts'}, 'zh'), '我在看 app.ts');
  assert.equal(headerLineText({expression: 'idle'}, 'zh'), '', 'idle: no line');
});

test('the room on each side is symmetric with one button on each side (122 dp on Pixel 9) and stays clear of buttons', () => {
  // 412 / 2 − 20 (half face) − 5 (tail) − 3 (air) − 56 (gutter + button) = 122 on both sides.
  assert.deepEqual(PIXEL, {left: 122, right: 122});
  assert.deepEqual(PIXEL_TWO_RIGHT, {left: 122, right: 74});
  assert.deepEqual(bubbleRoom(100, 16, 1), {left: 0, right: 0}, 'never negative');
});

test('sides: new lines land left or right by two-line capacity, never clipping to a single character', () => {
  // On Pixel 9's symmetric 122 dp slots, every natural Chinese line fits comfortably on both sides.
  for (const sample of ['正在思考…', '正在看文件…', '正在查项目…', '正在派任务…', '正在查资料…', '已处理好']) {
    assert.ok(fitsInBubble(sample, PIXEL.left), `「${sample}」 fits on the left without truncation`);
    assert.ok(fitsInBubble(sample, PIXEL.right), `「${sample}」 fits on the right without truncation`);
  }
  const sides = Array.from({length: 24}, (_, seq) => bubbleSide(seq, '正在思考…', PIXEL));
  assert.ok(sides.includes('left') && sides.includes('right'), 'both sides are used');
  assert.equal(bubbleSide(3, '正在思考…', PIXEL), bubbleSide(3, '正在思考…', PIXEL), 'the same line in the same place');
  // A long unbreakable English word overflowing a narrower right gap falls back to the wider left gap.
  assert.ok(!fitsInBubble('Troubleshooting…', PIXEL_TWO_RIGHT.right));
  assert.ok(estimateBubbleWidth('Troubleshooting…') > PIXEL_TWO_RIGHT.right);
  for (let seq = 0; seq < 24; seq++) assert.equal(bubbleSide(seq, 'Troubleshooting…', PIXEL_TWO_RIGHT), 'left');
  // A narrow right gap (< 2 CJK chars per line) is rejected so text never stacks into 1-char columns.
  assert.equal(fitsInBubble('正在思考…', 34), false);
  // A big font: neither side fits, the roomier one is taken (the text then ellipsizes).
  assert.equal(bubbleSide(1, 'Mac’s on it', {left: 40, right: 30}, 2), 'left');
});

test('the line floats beside the face in an explicit-width slot (never squished to the 40 dp face box), up to two compact lines', () => {
  const tree = draw({mood: {expression: 'thinking', line: 'think'}}, true);
  assert.equal(tree.props.testID, 'taku-header-face');
  assert.deepEqual(tree.props.style, {width: 40, height: 40}, 'the face stays 40 dp: the title row does not grow');
  const [bubble] = byId(tree, /^taku-header-bubble-(left|right)$/);
  assert.ok(bubble, 'the line is drawn');
  const side = bubble.props.testID.endsWith('left') ? 'left' : 'right';
  const style = Object.assign({}, ...bubble.props.style.flat());
  assert.equal(style.position, 'absolute');
  assert.equal(style[side === 'left' ? 'right' : 'left'], 45, 'it starts 5 dp off the face, toward its side');
  assert.equal(style.width, PIXEL[side], 'explicit slot width prevents Yoga from shrinking absolute child to the 40 dp parent');
  assert.equal(style.maxWidth, PIXEL[side]);
  assert.equal(style.alignItems, side === 'left' ? 'flex-end' : 'flex-start', 'bubble hugs the face side of its wide slot');
  assert.equal(style.top, -12, 'vertically centred across the 64 dp title row');
  assert.equal(style.height, 64);
  const bubblePill = bubble.props.children[1];
  const pillStyle = Object.assign({}, ...bubblePill.props.style.flat());
  assert.equal(pillStyle.minWidth, 0);
  assert.equal(pillStyle.maxWidth, PIXEL[side]);
  const [text] = byId(tree, /^taku-header-bubble-text$/);
  assert.equal(text.props.numberOfLines, 2);
  const textStyle = Object.assign({}, ...text.props.style.flat());
  assert.equal(textStyle.fontSize, 11);
  assert.equal(textStyle.lineHeight, 14);
  assert.equal(textOf(text), '正在思考…');
  // Fresh lines keep coming: across them the bubble visits both sides, each with its full symmetric 122 dp slot.
  const seen = new Set([side]);
  const lines = [['searching', 'search'], ['running', 'run'], ['reading', 'read'], ['writing', 'write'], ['thinking', 'think'], ['running', 'tool'],
    ['searching', 'search'], ['reading', 'read'], ['running', 'run'], ['writing', 'write']];
  for (const [expression, line] of lines) {
    draw({mood: {expression, line}});
    const next = draw({mood: {expression, line}});
    const nextBubble = byId(next, /^taku-header-bubble-(left|right)$/)[0];
    const nextSide = nextBubble.props.testID.replace('taku-header-bubble-', '');
    const nextStyle = Object.assign({}, ...nextBubble.props.style.flat());
    assert.equal(nextStyle.width, 122, `${nextSide} slot keeps full 122 dp width`);
    assert.equal(nextStyle.alignItems, nextSide === 'left' ? 'flex-end' : 'flex-start');
    seen.add(nextSide);
  }
  assert.deepEqual([...seen].sort(), ['left', 'right']);
  // Idle: no line, and never drawn before there was one.
  assert.equal(byId(draw({mood: {expression: 'idle'}}, true), /^taku-header-bubble/).length, 0);
});

test('clean silhouette: no corner props, thought bubbles, sparkles, or external badges in any state', () => {
  const moods = [
    {expression: 'thinking', line: 'think'},
    {expression: 'thinking'}, // streaming state (no line)
    {expression: 'reading', line: 'read'},
    {expression: 'writing', line: 'write'},
    {expression: 'running', line: 'run'},
    {expression: 'running', line: 'tool'},
    {expression: 'searching', line: 'search'},
    {expression: 'computer', line: 'delegate'},
    {expression: 'phone', line: 'phone'},
    {expression: 'happy', line: 'done'},
    {expression: 'noticing', line: 'notice'},
    {expression: 'confused', line: 'stuck'},
    {expression: 'idle'},
  ];
  for (const mood of moods) {
    const tree = draw({mood}, true);
    assert.equal(byId(tree, /^taku-prop-/).length, 0, `${mood.expression}/${mood.line ?? 'none'} renders no corner prop`);
    const avatar = [...walk(tree)].find(n => n.type === 'TakuBotAvatar');
    assert.ok(avatar, 'TakuBotAvatar is rendered');
    assert.equal(avatar.props.size, 40);
    assert.equal(avatar.props.badge, false, 'header face never shows a corner badge');
    assert.equal(avatar.props.gazeBias, undefined, 'no prop-driven gaze bias');
    assert.equal(avatar.props.expression, mood.expression);
  }
  for (const expression of AVATAR_EXPRESSIONS) {
    const tree = draw({mood: {expression}}, true);
    assert.equal(byId(tree, /^taku-prop-/).length, 0, `${expression} stays clean`);
  }
  assert.equal(existsSync(new URL('./TakuProp.tsx', import.meta.url)), false, 'TakuProp.tsx is removed');
});

test('the gallery and the screen use the header face; the old row-taking bubble and corner props are gone', () => {
  const bubble = readFileSync(new URL('./AvatarBubble.tsx', import.meta.url), 'utf8');
  assert.doesNotMatch(bubble, /export function AvatarBubble\b|AVATAR_BUBBLE_ROOM/);
  const header = readFileSync(new URL('./TakuHeaderFace.tsx', import.meta.url), 'utf8');
  assert.doesNotMatch(header, /TakuProp|takuPropFor|propGaze|propLean/);
  const gallery = readFileSync(new URL('../gallery/AvatarShots.tsx', import.meta.url), 'utf8');
  assert.match(gallery, /<TakuHeaderFace /);
  assert.doesNotMatch(gallery, /takuPropFor/);
});

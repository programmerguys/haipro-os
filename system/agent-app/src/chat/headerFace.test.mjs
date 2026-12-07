import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

// The title row's Taku Bot (TakuHeaderFace): the face, the prop that shows what it is doing, and its short line beside
// the face, left or right, in no row of its own. Rendered on stub React / React Native (the same harness as
// takuFace.test.mjs): useState keeps its slots between renders of one mount, so a new line can move the bubble.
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
  HEADER_LINES, headerLineText, bubbleRoom, bubbleSide, estimateBubbleWidth, fitsInBubble, takuPropFor, TAKU_PROPS, propGaze, PROP_OVERHANG,
} = await import('./headerFace.ts');
const {TakuHeaderFace} = await import('./TakuHeaderFace.tsx');
const {TakuPropView} = await import('./TakuProp.tsx');
const {avatarLineText, toolMood, AVATAR_EXPRESSIONS} = await import('./avatarExpression.ts');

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
  assert.equal(headerLineText({expression: 'thinking', line: 'think'}, 'zh'), '我想一下…');
  assert.equal(headerLineText({expression: 'reading', line: 'read'}, 'zh'), '正在翻文件看…');
  assert.equal(headerLineText({expression: 'searching', line: 'search'}, 'zh'), '在帮你找资料…');
  assert.equal(headerLineText({expression: 'running', line: 'run'}, 'zh'), '跑个命令试试');
  assert.equal(headerLineText({expression: 'reading', line: 'check'}, 'zh'), '查一下代码马上好');
  assert.equal(headerLineText({expression: 'happy', line: 'done'}, 'zh'), '快搞定了！');
  assert.equal(headerLineText({expression: 'running', line: 'tool'}, 'en'), 'One moment…');
  assert.equal(headerLineText({expression: 'thinking', line: 'think'}, 'en'), 'Let me think…');
  // Never a file name in the title row; the sidebar keeps the full sentence.
  assert.equal(headerLineText({expression: 'reading', line: 'read', subject: 'AgentChatScreen.tsx'}, 'zh'), '正在翻文件看…');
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
  for (const sample of ['我想一下…', '正在翻文件看…', '查一下代码马上好', '跑个命令试试', '在帮你找资料…', '快搞定了！']) {
    assert.ok(fitsInBubble(sample, PIXEL.left), `「${sample}」 fits on the left without truncation`);
    assert.ok(fitsInBubble(sample, PIXEL.right), `「${sample}」 fits on the right without truncation`);
  }
  const sides = Array.from({length: 24}, (_, seq) => bubbleSide(seq, '我想一下…', PIXEL));
  assert.ok(sides.includes('left') && sides.includes('right'), 'both sides are used');
  assert.equal(bubbleSide(3, '我想一下…', PIXEL), bubbleSide(3, '我想一下…', PIXEL), 'the same line in the same place');
  // A long unbreakable English word overflowing a narrower right gap falls back to the wider left gap.
  assert.ok(!fitsInBubble('Troubleshooting…', PIXEL_TWO_RIGHT.right));
  assert.ok(estimateBubbleWidth('Troubleshooting…') > PIXEL_TWO_RIGHT.right);
  for (let seq = 0; seq < 24; seq++) assert.equal(bubbleSide(seq, 'Troubleshooting…', PIXEL_TWO_RIGHT), 'left');
  // A narrow right gap (< 2 CJK chars per line) is rejected so text never stacks into 1-char columns.
  assert.equal(fitsInBubble('我想一下…', 34), false);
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
  assert.equal(textOf(text), '我想一下…');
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

test('props: each kind of work holds its own prop; idle, noticing and confused hold none', () => {
  assert.equal(takuPropFor({expression: 'reading', line: 'read'}), 'book');
  assert.equal(takuPropFor({expression: 'writing', line: 'write'}), 'pen');
  assert.equal(takuPropFor({expression: 'running', line: 'run'}), 'terminal');
  assert.equal(takuPropFor({expression: 'searching', line: 'search'}), 'magnifier');
  assert.equal(takuPropFor({expression: 'thinking', line: 'think'}), 'thought');
  assert.equal(takuPropFor({expression: 'computer', line: 'delegate'}), 'gear');
  assert.equal(takuPropFor({expression: 'running', line: 'tool'}), 'gear', 'a generic tool call turns the gear');
  assert.equal(takuPropFor({expression: 'happy', line: 'done'}), 'sparkles');
  for (const expression of ['idle', 'noticing', 'confused']) assert.equal(takuPropFor({expression}), null);
  // The real tool mapping reaches the right prop end to end.
  assert.equal(takuPropFor(toolMood({type: 'commandExecution', titleKey: 'command', name: '', text: 'sed -n 1,80p src/app.ts'})), 'book');
  assert.equal(takuPropFor(toolMood({type: 'commandExecution', titleKey: 'command', name: '', text: 'npm test'})), 'terminal');
  assert.equal(takuPropFor(toolMood({type: 'fileChange', titleKey: 'fileChange', name: '', text: 'src/app.ts'})), 'pen');
  assert.equal(takuPropFor(toolMood({type: 'webSearch', titleKey: 'webSearch', name: '', text: ''})), 'magnifier');
  for (const expression of AVATAR_EXPRESSIONS) {
    const prop = takuPropFor({expression});
    assert.ok(prop === null || TAKU_PROPS.includes(prop));
  }
  // The eyes turn toward the book and down; a thought keeps the pose.
  assert.deepEqual(propGaze('book', 'left'), {x: -5, y: 6});
  assert.deepEqual(propGaze('book', 'right'), {x: 5, y: 6});
  assert.deepEqual(propGaze('thought', 'right'), {x: 0, y: 0});
});

test('the prop sits on the face\'s corner opposite the line, inside the 64 dp row; sparkles on the upper corner', () => {
  for (const [mood, prop] of [[{expression: 'reading', line: 'read'}, 'book'], [{expression: 'writing', line: 'write'}, 'pen'],
    [{expression: 'running', line: 'run'}, 'terminal'], [{expression: 'searching', line: 'search'}, 'magnifier'],
    [{expression: 'thinking', line: 'think'}, 'thought'], [{expression: 'running', line: 'tool'}, 'gear'], [{expression: 'happy', line: 'done'}, 'sparkles']]) {
    const tree = draw({mood}, true);
    const [view] = [...walk(tree)].filter(n => n.type === TakuPropView);
    assert.equal(view?.props.prop, prop, `${mood.expression}/${mood.line} holds the ${prop}`);
    const bubbleSideNow = byId(tree, /^taku-header-bubble-(left|right)$/)[0].props.testID.endsWith('left') ? 'left' : 'right';
    const propSide = bubbleSideNow === 'left' ? 'right' : 'left';
    assert.equal(view.props.style[propSide], -PROP_OVERHANG, 'tucked into the corner on the side away from the line');
    assert.equal(view.props.style[bubbleSideNow], undefined);
    const top = view.props.style.top;
    // The face sits 12 dp down the 64 dp row; the 20 dp disc stays within it.
    assert.ok(12 + top >= 0 && 12 + top + 20 <= 64, `${prop} stays inside the title row`);
    if (prop === 'sparkles') assert.ok(top < 0, 'sparkles twinkle at the upper corner');
    else assert.ok(top > 20, 'work props sit at the lower corner');
    // The face looks toward its prop.
    const avatar = [...walk(tree)].find(n => n.type === 'TakuBotAvatar');
    assert.deepEqual(avatar.props.gazeBias, propGaze(prop, propSide));
    assert.equal(avatar.props.size, 40);
    assert.equal(avatar.props.badge, false);
  }
  const idle = draw({mood: {expression: 'idle'}}, true);
  assert.equal([...walk(idle)].filter(n => n.type === TakuPropView).length, 0, 'idle holds nothing');
});

test('each prop draws its own glyph with its moving part', () => {
  const draws = prop => {
    runtime.slots = [];
    runtime.index = 0;
    const view = TakuPropView({prop});
    const glyph = [...walk(view)].find(n => typeof n.type === 'function');
    runtime.index = 0;
    return {view, glyph: glyph.type(glyph.props)};
  };
  for (const prop of TAKU_PROPS) {
    const {view, glyph} = draws(prop);
    assert.equal(view.props.testID, `taku-prop-${prop}`);
    assert.equal(view.props.pointerEvents, 'none');
    assert.ok([...walk(glyph)].some(n => n.type === 'Svg' || n.type === 'Animated.View'), `${prop} draws something`);
  }
  // The terminal's cursor blinks; the book has a turning leaf; the thought has three rising dots.
  assert.ok([...walk(draws('terminal').glyph)].some(n => n.props?.testID === 'taku-prop-cursor'));
  assert.ok([...walk(draws('book').glyph)].filter(n => n.type === 'Animated.View').length >= 1);
  assert.equal([...walk(draws('thought').glyph)].filter(n => n.type === 'Animated.View').length, 3);
});

test('the gallery and the screen use the header face; the old row-taking bubble is gone', () => {
  const bubble = readFileSync(new URL('./AvatarBubble.tsx', import.meta.url), 'utf8');
  assert.doesNotMatch(bubble, /export function AvatarBubble\b|AVATAR_BUBBLE_ROOM/);
  const gallery = readFileSync(new URL('../gallery/AvatarShots.tsx', import.meta.url), 'utf8');
  assert.match(gallery, /<TakuHeaderFace /);
  const avatar = readFileSync(new URL('./TakuBotAvatar.tsx', import.meta.url), 'utf8');
  assert.match(avatar, /gaze: \{x: base\.gaze\.x \+ bx, y: base\.gaze\.y \+ by\}/);
});

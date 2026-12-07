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
  HEADER_LINES, headerLineText, bubbleRoom, bubbleSide, estimateBubbleWidth, takuPropFor, TAKU_PROPS, propGaze, PROP_OVERHANG,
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
  return TakuHeaderFace({state: 'working', language: 'zh', screenWidth: 412, side: 16, rightButtons: 2, ...props});
};
/** A Pixel 9 (412 dp): the menu on the left, All Tasks and Collapse on the right. */
const PIXEL = bubbleRoom(412, 16, 2);

test('short lines: every title-row line fits beside the face on a phone, in Chinese and English alike', () => {
  for (const language of ['zh', 'en']) {
    for (const [key, text] of Object.entries(HEADER_LINES[language])) {
      const max = language === 'zh' ? 5 : 10;
      assert.ok([...text].length <= max, `${language}.${key} 「${text}」 is at most ${max} characters`);
      assert.ok(estimateBubbleWidth(text) <= PIXEL.left, `${language}.${key} fits the left gap`);
    }
  }
  assert.equal(headerLineText({expression: 'thinking', line: 'think'}, 'zh'), '想一下…');
  assert.equal(headerLineText({expression: 'searching', line: 'search'}, 'zh'), '在查了');
  assert.equal(headerLineText({expression: 'running', line: 'tool'}, 'en'), 'One sec…');
  assert.equal(headerLineText({expression: 'thinking', line: 'think'}, 'en'), 'Thinking…');
  // Never a file name in the title row; the sidebar keeps the full sentence.
  assert.equal(headerLineText({expression: 'reading', line: 'read', subject: 'AgentChatScreen.tsx'}, 'zh'), '翻翻看');
  assert.equal(avatarLineText({expression: 'reading', line: 'read', subject: 'app.ts'}, 'zh'), '我在看 app.ts');
  assert.equal(headerLineText({expression: 'idle'}, 'zh'), '', 'idle: no line');
});

test('the room on each side keeps clear of the buttons; the right is narrower with All Tasks beside Collapse', () => {
  // 412 / 2 − 20 (half face) − 8 (tail) − 6 (air) − 56 (gutter + menu) = 116; the right loses another 48 dp.
  assert.deepEqual(PIXEL, {left: 116, right: 68});
  assert.deepEqual(bubbleRoom(412, 16, 1), {left: 116, right: 116});
  assert.deepEqual(bubbleRoom(100, 16, 2), {left: 0, right: 0}, 'never negative');
});

test('sides: new lines land left or right, mixed, and always where they fit', () => {
  const sides = Array.from({length: 24}, (_, seq) => bubbleSide(seq, '想一下…', PIXEL));
  assert.ok(sides.includes('left') && sides.includes('right'), 'both sides are used');
  assert.equal(bubbleSide(3, '想一下…', PIXEL), bubbleSide(3, '想一下…', PIXEL), 'the same line in the same place');
  // "Checking…" is wider than the right gap on a Pixel 9: it always goes left.
  assert.ok(estimateBubbleWidth('Checking…') > PIXEL.right);
  for (let seq = 0; seq < 24; seq++) assert.equal(bubbleSide(seq, 'Checking…', PIXEL), 'left');
  // A big font: neither side fits, the roomier one is taken (the text then ellipsizes).
  assert.equal(bubbleSide(1, 'Mac’s on it', {left: 40, right: 30}, 2), 'left');
});

test('the line floats beside the face (left or right), one line, capped to the gap, with no row of its own', () => {
  const tree = draw({mood: {expression: 'thinking', line: 'think'}}, true);
  assert.equal(tree.props.testID, 'taku-header-face');
  assert.deepEqual(tree.props.style, {width: 40, height: 40}, 'the face stays 40 dp: the title row does not grow');
  const [bubble] = byId(tree, /^taku-header-bubble-(left|right)$/);
  assert.ok(bubble, 'the line is drawn');
  const side = bubble.props.testID.endsWith('left') ? 'left' : 'right';
  const style = Object.assign({}, ...bubble.props.style.flat());
  assert.equal(style.position, 'absolute');
  assert.equal(style[side === 'left' ? 'right' : 'left'], 48, 'it starts 8 dp off the face, toward its side');
  assert.equal(style.maxWidth, PIXEL[side]);
  assert.equal(style.top, 8, 'centred on the face, inside the row');
  const [text] = byId(tree, /^taku-header-bubble-text$/);
  assert.equal(text.props.numberOfLines, 1);
  assert.equal(textOf(text), '想一下…');
  // Fresh lines keep coming: across them the bubble visits both sides.
  const seen = new Set([side]);
  const lines = [['searching', 'search'], ['running', 'run'], ['reading', 'read'], ['writing', 'write'], ['thinking', 'think'], ['running', 'tool'],
    ['searching', 'search'], ['reading', 'read'], ['running', 'run'], ['writing', 'write']];
  for (const [expression, line] of lines) {
    draw({mood: {expression, line}});
    const next = draw({mood: {expression, line}});
    seen.add(byId(next, /^taku-header-bubble-(left|right)$/)[0].props.testID.replace('taku-header-bubble-', ''));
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

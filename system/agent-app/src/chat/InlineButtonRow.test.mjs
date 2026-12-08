import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

// A host without a native renderer: React and React Native are stubs that build a plain element
// tree, so the row's layout props and press handlers can be read and invoked directly.
const runtime = {context: undefined, opened: []};
globalThis[Symbol.for('taku.inline-buttons-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.inline-buttons-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const mocks = new Map([
  ['react', moduleUrl(`
    export const createElement = (type, props, ...children) => ({type, props: {...props, ...(children.length ? {children: children.length === 1 ? children[0] : children} : {})}});
    export const createContext = value => ({value});
    export const useContext = () => runtime.context;
    export const useReducer = (reducer, initial) => [initial, () => { runtime.changes = (runtime.changes ?? 0) + 1; }];
    export const memo = component => component;
    export const useSyncExternalStore = (_subscribe, snapshot) => snapshot();
    export default {createElement};
  `)],
  ['react-native', moduleUrl(`
    export const View = 'View', Text = 'Text', Pressable = 'Pressable';
    export const StyleSheet = {create: value => value, hairlineWidth: 1};
    export const Linking = {openURL: async url => { runtime.opened.push(url); }};
  `)],
]);
const root = new URL('../', import.meta.url).href;
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (mocks.has(specifier)) return {url: mocks.get(specifier), shortCircuit: true};
    if (context.parentURL?.startsWith(root) && specifier.startsWith('.') && !/\.[a-z]+$/i.test(specifier)) {
      for (const suffix of ['.tsx', '.ts', '/index.ts']) {
        const url = new URL(`${specifier}${suffix}`, context.parentURL);
        if (existsSync(url)) return {url: url.href, shortCircuit: true};
      }
    }
    return nextResolve(specifier, context);
  },
  load(url, context, nextLoad) {
    if (url.startsWith('file:') && url.endsWith('.json')) return {format: 'module', shortCircuit: true, source: `export default ${readFileSync(new URL(url), 'utf8')};`};
    if (url.startsWith(root) && /\.tsx?$/.test(url)) return {format: 'module', shortCircuit: true,
      source: ts.transpileModule(readFileSync(new URL(url), 'utf8'), {compilerOptions: {jsx: ts.JsxEmit.React, module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022}}).outputText};
    return nextLoad(url, context);
  },
});
const {InlineButtonRow} = await import('./InlineButtonRow.tsx');
const {splitInlineButtons} = await import('./inlineButtons.ts');

const flatStyle = style => typeof style === 'function' ? flatStyle(style({pressed: false})) : Array.isArray(style)
  ? Object.assign({}, ...style.filter(Boolean).map(flatStyle)) : style ?? {};
const textOf = node => node == null || typeof node === 'boolean' ? '' : typeof node !== 'object' ? String(node)
  : Array.isArray(node) ? node.map(textOf).join('') : textOf(node.props.children);
function render(buttons, scope, send) {
  runtime.context = send;
  const row = InlineButtonRow({buttons, scope});
  const pressables = [row.props.children].flat().filter(Boolean);
  return {row, pressables, labels: pressables.map(p => textOf(p.props.children))};
}
const buttonsOf = text => splitInlineButtons(text).find(s => s.kind === 'buttons').buttons;

test('a row lays its buttons side by side and wraps; primary is solid, secondary outlined', () => {
  const {row, pressables, labels} = render(buttonsOf('选哪个？ [btn!:A 方案](prompt:选A) [btn:B 方案](prompt:选B) [btn:文档](https://example.org/doc)'), 'r1', async () => true);
  const layout = flatStyle(row.props.style);
  assert.equal(layout.flexDirection, 'row');
  assert.equal(layout.flexWrap, 'wrap');
  assert.equal(layout.marginTop, 12, 'a clear 12 dp between the paragraph above and the row');
  assert.ok(layout.gap >= 8 && layout.rowGap >= 8 && layout.columnGap >= 8, '≥ 8 dp between capsules across and down');
  assert.equal(flatStyle(InlineButtonRow({buttons: buttonsOf('[btn:A](prompt:a)'), scope: 'r0', first: true}).props.style).marginTop, 0,
    'a row that opens the reply takes no top gap');
  assert.deepEqual(labels, ['A 方案', 'B 方案', '文档']);
  const [primary, secondary] = pressables.map(p => flatStyle(p.props.style));
  assert.equal(primary.backgroundColor, primary.borderColor);
  assert.equal(secondary.backgroundColor, 'transparent');
  assert.equal(secondary.borderWidth, 1);
  assert.notEqual(primary.backgroundColor, 'transparent');
  assert.equal(pressables[2].props.accessibilityRole, 'link');
  assert.ok(pressables.every(p => p.props.hitSlop >= 8 && flatStyle(p.props.style).minHeight >= 32));
});

test('a web button opens its page; a prompt button sends once, then shows it was sent', async () => {
  const sent = [];
  const send = async prompt => { sent.push(prompt); return true; };
  const buttons = buttonsOf('[btn:打开](https://example.org/a) [btn!:要](prompt:顺手整理本周周报)');
  let view = render(buttons, 'r2', send);
  view.pressables[0].props.onPress();
  assert.deepEqual(runtime.opened, ['https://example.org/a']);
  view.pressables[1].props.onPress();
  view.pressables[1].props.onPress();
  view = render(buttons, 'r2', send);
  assert.equal(view.pressables[1].props.disabled, true);
  await new Promise(resolve => setImmediate(resolve));
  view = render(buttons, 'r2', send);
  assert.deepEqual(sent, ['顺手整理本周周报']);
  assert.equal(view.labels[1], '✓ 要');
  assert.equal(view.pressables[1].props.disabled, true);
  assert.equal(view.pressables[1].props.accessibilityState.selected, true);
  // The same reply mounted again keeps its sent state; another reply's button is its own.
  assert.equal(render(buttons, 'r2', send).pressables[1].props.disabled, true);
  assert.equal(render(buttons, 'r3', send).pressables[1].props.disabled, false);
});

test('a refused send leaves the button ready for another tap; without a conversation it is inert', async () => {
  const buttons = buttonsOf('[btn!:重试](prompt:再试一次)');
  let view = render(buttons, 'r4', async () => false);
  view.pressables[0].props.onPress();
  await new Promise(resolve => setImmediate(resolve));
  view = render(buttons, 'r4', async () => false);
  assert.equal(view.pressables[0].props.disabled, false);
  assert.equal(view.labels[0], '重试');
  assert.equal(render(buttons, 'r5', null).pressables[0].props.disabled, true);
});

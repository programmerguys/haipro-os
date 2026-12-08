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

const {InlineButtonRow, INLINE_BUTTON_EDGE_BREATHING} = await import('./InlineButtonRow.tsx');
const {splitInlineButtons} = await import('./inlineButtons.ts');
const {applyChatAppearance, getChatAppearance} = await import('./chatTheme.ts');

const flatStyle = (style, pressed = false) => typeof style === 'function' ? flatStyle(style({pressed}), pressed)
  : Array.isArray(style) ? Object.assign({}, ...style.filter(Boolean).map(s => flatStyle(s, pressed))) : style ?? {};
const childrenOf = node => [node?.props?.children].flat().filter(Boolean);
const textOf = node => node == null || typeof node === 'boolean' ? '' : typeof node !== 'object' ? String(node)
  : Array.isArray(node) ? node.map(textOf).join('') : textOf(node.props.children);
const labelNodesOf = pressable => childrenOf(pressable).filter(n => n.type === 'Text');

function render(buttons, scope, send, extraProps = {}) {
  runtime.context = send;
  const row = InlineButtonRow({buttons, scope, ...extraProps});
  const pressables = childrenOf(row);
  return {
    row,
    pressables,
    labels: pressables.map(p => labelNodesOf(p).map(textOf).join(' ')),
  };
}
const buttonsOf = text => splitInlineButtons(text).find(s => s.kind === 'buttons').buttons;

test('edge case 1: single short button (unclicked & clicked ✓) has crisp Android vertical centering and settled sent state', async () => {
  const sent = [];
  const send = async prompt => { sent.push(prompt); return true; };
  const buttons = buttonsOf('汇总完成。[btn:再查一次汇总结果](prompt:再查一次汇总结果)');

  // Unclicked state
  let view = render(buttons, 'ec1-single', send, {last: true});
  assert.equal(view.pressables.length, 1);
  const btn = view.pressables[0];
  const btnStyle = flatStyle(btn.props.style);
  assert.equal(btnStyle.flexDirection, 'row');
  assert.equal(btnStyle.alignItems, 'center');
  assert.equal(btnStyle.justifyContent, 'center');
  assert.ok(btnStyle.minHeight >= 34 && btn.props.hitSlop >= 8, 'touch target reaches ≥ 48 dp with hitSlop');
  assert.ok(btnStyle.paddingVertical >= 6 && btnStyle.paddingHorizontal >= 12, 'generous inner padding');
  const [labelNode] = labelNodesOf(btn);
  const labelStyle = flatStyle(labelNode.props.style);
  assert.equal(labelStyle.includeFontPadding, false, 'Android CJK includeFontPadding disabled');
  assert.equal(labelStyle.textAlignVertical, 'center', 'Android vertical centering enabled');
  assert.equal(textOf(labelNode), '再查一次汇总结果');

  // Click -> sending -> sent (✓)
  btn.props.onPress();
  btn.props.onPress(); // duplicate tap ignored synchronously
  view = render(buttons, 'ec1-single', send, {last: true});
  assert.equal(view.pressables[0].props.disabled, true);
  assert.equal(view.pressables[0].props.accessibilityState.busy, true);
  await new Promise(resolve => setImmediate(resolve));

  view = render(buttons, 'ec1-single', send, {last: true});
  assert.deepEqual(sent, ['再查一次汇总结果']);
  const sentBtn = view.pressables[0];
  assert.equal(sentBtn.props.disabled, true);
  assert.equal(sentBtn.props.accessibilityState.selected, true);
  const sentNodes = labelNodesOf(sentBtn);
  assert.equal(sentNodes.length, 2, 'dedicated ✓ glyph node + label node for precise spacing & vertical alignment');
  assert.equal(textOf(sentNodes[0]), '✓');
  assert.equal(textOf(sentNodes[1]), '再查一次汇总结果');
  for (const node of sentNodes) {
    const s = flatStyle(node.props.style);
    assert.equal(s.includeFontPadding, false);
    assert.equal(s.textAlignVertical, 'center');
  }
  assert.ok(flatStyle(sentBtn.props.style).gap >= 4, 'clear gap between ✓ icon and label');
  // Persists across remount in same scope; independent in another scope.
  assert.equal(render(buttons, 'ec1-single', send).pressables[0].props.disabled, true);
  assert.equal(render(buttons, 'ec1-other', send).pressables[0].props.disabled, false);
});

test('edge case 2: single extra-long CJK / English URL button wraps cleanly without overflow or pill deformation', () => {
  const longCjk = '重新核对本周全部跨部门项目里程碑风险并生成最新进度汇总报告';
  const longUrlLabel = 'Open-Detailed-Architecture-Specification-And-Release-Checklist-2026';
  const buttons = buttonsOf(`[btn!:${longCjk}](prompt:run) [btn:${longUrlLabel}](https://example.org/spec)`);
  const {pressables} = render(buttons, 'ec2-long', async () => true, {last: true});
  assert.equal(pressables.length, 2);

  for (const btn of pressables) {
    const btnStyle = flatStyle(btn.props.style);
    assert.equal(btnStyle.maxWidth, '100%', 'button never overflows narrow 320–360 dp bubble');
    assert.equal(btnStyle.flexShrink, 1, 'button shrinks inside flex row');
    assert.ok(btnStyle.borderRadius >= 10 && btnStyle.borderRadius <= 14,
      'moderate corner radius avoids deforming wrapped multi-line buttons into tall ovals');
    assert.ok(btnStyle.paddingVertical >= 6, 'multi-line wrapped text keeps top/bottom breathing room');
    const textNodes = labelNodesOf(btn);
    const labelNode = btn.props.accessibilityRole === 'link' ? textNodes[0] : textNodes.at(-1);
    assert.equal(labelNode.props.numberOfLines, undefined, 'long labels wrap gracefully instead of clipping at 1 line');
    assert.equal(flatStyle(labelNode.props.style).flexShrink, 1, 'label text shrinks so icon + text stay within maxWidth');
  }

  // External link button includes trailing ↗ cue that never shrinks away
  const urlNodes = labelNodesOf(pressables[1]);
  assert.equal(pressables[1].props.accessibilityRole, 'link');
  assert.equal(textOf(urlNodes.at(-1)), '↗');
  assert.equal(flatStyle(urlNodes.at(-1).props.style).flexShrink, 0);
});

test('edge case 3: 2, 3, and 5 mixed short/long buttons wrap cleanly with balanced row and column gaps', () => {
  const cases = [
    '[btn!:确认提交](prompt:ok) [btn:取消](prompt:cancel)',
    '[btn!:A 方案](prompt:a) [btn:B 方案](prompt:b) [btn:查看文档](https://example.org/doc)',
    '[btn!:继续](prompt:go) [btn:跳过此步骤并保留草稿](prompt:skip) [btn:重试](prompt:retry) [btn:导出 PDF 汇总](prompt:pdf) [btn:打开网页](https://example.org/web)',
  ];
  for (const [i, text] of cases.entries()) {
    const buttons = buttonsOf(text);
    const {row, pressables} = render(buttons, `ec3-mix-${i}`, async () => true, {last: true});
    assert.equal(pressables.length, buttons.length);
    const layout = flatStyle(row.props.style);
    assert.equal(layout.flexDirection, 'row');
    assert.equal(layout.flexWrap, 'wrap');
    assert.equal(layout.alignSelf, 'stretch');
    assert.equal(layout.minWidth, 0);
    assert.ok(layout.gap >= 8 && layout.rowGap >= 8 && layout.columnGap >= 8, '≥ 8 dp between buttons across and down');
  }
});

test('edge case 4: bubble positions (bottom, sandwiched, buttons-only, leading, consecutive rows) keep balanced non-zero breathing room', () => {
  const buttons = buttonsOf('[btn:操作](prompt:act)');

  // Bottom of bubble: 12 dp from prose above, non-zero 4 dp breathing room below (+ 8 dp bubble padding = 12 dp)
  const bottom = flatStyle(InlineButtonRow({buttons, scope: 'ec4-bottom', first: false, last: true}).props.style);
  assert.equal(bottom.marginTop, 12);
  assert.equal(bottom.marginBottom, INLINE_BUTTON_EDGE_BREATHING);
  assert.ok(bottom.marginBottom > 0, 'non-zero bottom breathing room so button never hugs bubble bottom edge');

  // Sandwiched between two Markdown paragraphs: symmetric 12 dp top and bottom
  const middle = flatStyle(InlineButtonRow({buttons, scope: 'ec4-mid', first: false, last: false}).props.style);
  assert.equal(middle.marginTop, 12);
  assert.equal(middle.marginBottom, 12);

  // Buttons-only bubble (no prose above or below): symmetric non-zero top & bottom breathing room
  const only = flatStyle(InlineButtonRow({buttons, scope: 'ec4-only', first: true, last: true}).props.style);
  assert.equal(only.marginTop, INLINE_BUTTON_EDGE_BREATHING);
  assert.equal(only.marginBottom, INLINE_BUTTON_EDGE_BREATHING);
  assert.ok(only.marginTop > 0 && only.marginBottom > 0);

  // Top of bubble followed by prose: non-zero top breathing room + 12 dp before prose
  const leading = flatStyle(InlineButtonRow({buttons, scope: 'ec4-lead', first: true, last: false}).props.style);
  assert.equal(leading.marginTop, INLINE_BUTTON_EDGE_BREATHING);
  assert.equal(leading.marginBottom, 12);

  // Consecutive button rows: avoids double 12+12 dp gap
  const stacked = flatStyle(InlineButtonRow({buttons, scope: 'ec4-stack', first: false, last: true, afterButtons: true}).props.style);
  assert.equal(stacked.marginTop, 0);
  assert.equal(stacked.marginBottom, INLINE_BUTTON_EDGE_BREATHING);

  // Verify Markdown.tsx wires first, last, and afterButtons into InlineButtonRow
  const markdownSource = readFileSync(new URL('../native/Markdown.tsx', import.meta.url), 'utf8');
  assert.match(markdownSource, /<InlineButtonRow[\s\S]*first=\{index === 0\}[\s\S]*last=\{index === segments\.length - 1\}/);
  assert.match(markdownSource, /afterButtons=\{index > 0 && segments\[index - 1\]\.kind === 'buttons'\}/);
});

test('edge case 5: coexists cleanly with external bottom-right OutboundPaperplaneButton without overlap or crowding', () => {
  const screenSource = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(screenSource, /replyBodyRow:\s*\{[^}]*flexDirection:\s*'row'[^}]*alignItems:\s*'flex-end'[^}]*gap:\s*6/);
  assert.match(screenSource, /replyBodyShrink:\s*\{[^}]*flexShrink:\s*1[^}]*minWidth:\s*0/);

  const sheetSource = readFileSync(new URL('./OutboundDispatchesSheet.tsx', import.meta.url), 'utf8');
  assert.match(sheetSource, /paperplaneBtn:\s*\{[\s\S]*?flexShrink:\s*0/);
});

test('edge case 6: light & dark modes, disabled/clicked states, and press feedback (opacity + scale) stay cohesive', async () => {
  const prevAppearance = getChatAppearance();
  try {
    const buttons = buttonsOf('[btn!:主操作](prompt:p) [btn:次操作](prompt:s) [btn:外链](https://example.org/a)');

    for (const mode of ['dark', 'light']) {
      applyChatAppearance(mode);
      const {pressables} = render(buttons, `ec6-${mode}`, async () => true, {last: true});
      const [primaryStyle, secondaryStyle, linkStyle] = pressables.map(p => flatStyle(p.props.style, false));
      const primaryPressed = flatStyle(pressables[0].props.style, true);

      // Primary is solid ink/paper pair
      assert.equal(primaryStyle.backgroundColor, primaryStyle.borderColor);
      assert.equal(primaryStyle.backgroundColor, mode === 'dark' ? '#FFFFFF' : '#1B1B1B');
      // Secondary has refined translucent fill & subtle border (distinct from primary and not transparent)
      assert.notEqual(secondaryStyle.backgroundColor, 'transparent');
      assert.notEqual(secondaryStyle.backgroundColor, primaryStyle.backgroundColor);
      assert.equal(secondaryStyle.borderWidth, 1);
      // Link button matches secondary surface and shows trailing ↗
      assert.equal(linkStyle.backgroundColor, secondaryStyle.backgroundColor);
      assert.equal(textOf(labelNodesOf(pressables[2]).at(-1)), '↗');
      // Pressed state provides tactile opacity + subtle scale feedback
      assert.ok(primaryPressed.opacity < 1, `${mode} pressed lowers opacity`);
      assert.ok(Array.isArray(primaryPressed.transform) && primaryPressed.transform.some(t => typeof t.scale === 'number' && t.scale < 1),
        `${mode} pressed scales down subtly`);

      // Disabled (no conversation context) shows waiting opacity and suppresses press scale
      const inert = render(buttons, `ec6-inert-${mode}`, null);
      assert.equal(inert.pressables[0].props.disabled, true);
      const inertPressed = flatStyle(inert.pressables[0].props.style, true);
      assert.ok(inertPressed.opacity < 1);
      assert.equal(inertPressed.transform, undefined, 'disabled button does not scale on press');

      // Sent button switches to settled surface in both themes
      pressables[0].props.onPress();
      await new Promise(resolve => setImmediate(resolve));
      const after = render(buttons, `ec6-${mode}`, async () => true, {last: true});
      const sentStyle = flatStyle(after.pressables[0].props.style, true);
      assert.notEqual(sentStyle.backgroundColor, primaryStyle.backgroundColor);
      assert.equal(sentStyle.transform, undefined, 'sent button does not scale on press');
    }
  } finally {
    applyChatAppearance(prevAppearance);
  }
});

test('web button opens URL and refused prompt send returns button to idle for retry', async () => {
  runtime.opened.length = 0;
  const buttons = buttonsOf('[btn:打开](https://example.org/a) [btn!:重试](prompt:再试一次)');
  let view = render(buttons, 'ec-retry', async () => false);
  view.pressables[0].props.onPress();
  assert.deepEqual(runtime.opened, ['https://example.org/a']);

  view.pressables[1].props.onPress();
  await new Promise(resolve => setImmediate(resolve));
  view = render(buttons, 'ec-retry', async () => false);
  assert.equal(view.pressables[1].props.disabled, false);
  assert.equal(textOf(labelNodesOf(view.pressables[1])[0]), '重试');
});

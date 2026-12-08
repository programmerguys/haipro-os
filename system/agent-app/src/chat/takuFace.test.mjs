import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

// Taku Bot appears twice: in the chat's title row on TAKU (40 dp, no badge) and at the top of the
// sidebar's Task list (80 dp, with its badge). Both must show the same one of the twelve faces and
// the same first-person line. The sidebar renders here on stub React / React Native: function
// components stay elements, so the props handed to TakuBotAvatar and AvatarLineCapsule can be read.
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(source)}`;
const stub = names => moduleUrl(names.map(name => `export const ${name} = '${name}';`).join('\n'));
const mocks = new Map([
  ['react', moduleUrl(`
    export const Fragment = 'Fragment';
    export const createElement = (type, props, ...children) => ({type, props: {...props, ...(children.length ? {children: children.length === 1 ? children[0] : children} : {})}});
    export const memo = component => component;
    export const useEffect = () => {}, useRef = value => ({current: value}), useMemo = build => build(), useCallback = fn => fn;
    export const useReducer = (_reducer, initial) => [initial, () => {}];
    export const useState = initial => [typeof initial === 'function' ? initial() : initial, () => {}];
    export const useSyncExternalStore = (_subscribe, snapshot) => snapshot();
    export default {createElement, Fragment};
  `)],
  ['react-native', moduleUrl(`
    export const View = 'View', Text = 'Text', Pressable = 'Pressable', FlatList = 'FlatList', TextInput = 'TextInput';
    export const StyleSheet = {create: value => value, hairlineWidth: 1, absoluteFill: {}};
    class Value { constructor(v) { this.v = v; } setValue(v) { this.v = v; } interpolate() { return this; } }
    export const Animated = {View: 'Animated.View', Value, timing: () => ({start() {}, stop() {}})};
    export const Easing = {out: f => f, cubic: x => x};
    export const BackHandler = {addEventListener: () => ({remove() {}})};
    export const PanResponder = {create: config => ({config, panHandlers: {}})};
    export const Alert = {alert() {}};
    export const Keyboard = {dismiss() {}};
    export const AppState = {currentState: 'active', addEventListener: () => ({remove() {}})};
    export const AccessibilityInfo = {isReduceMotionEnabled: async () => false, addEventListener: () => ({remove() {}})};
    export const Platform = {OS: 'android', select: v => v.android ?? v.default};
  `)],
  // The Bot faces the sidebar's Bots list draws (chat/BotAvatar).
  ['react-native-svg', moduleUrl(`export default 'Svg'; export const Path = 'Path', Circle = 'Circle', Rect = 'Rect';`)],
  ['../native/EdgeBlur', stub(['EdgeBlur'])],
  ['./ChatSurfaces', stub(['GlassRim'])],
  ['./ChromeIcon', stub(['ChromeIcon'])],
  ['./ChatOverlays', stub(['RoundButton'])],
  ['./TakuBotAvatar', stub(['TakuBotAvatar'])],
  ['./TaskStrip', moduleUrl(`export const taskStatusLabel = (status) => ({text: status, color: '#000'});`)],
  // The Task rows and the filter (TaskSidebar.test.mjs covers them); this file reads the header.
  ['./TaskDevices', stub(['ExternalSessionRow', 'RemoteTaskRow', 'TaskRowFrame'])],
  ['./TaskFilterMenu', stub(['FilterButton', 'TaskFilterPanel'])],
  ['./TaskGlyphs', stub(['DeviceBadge', 'DeviceIcon'])],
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
const {takuFace, expressionForBotState, avatarLineText, AVATAR_EXPRESSIONS, HAPPY, CONFUSED, IDLE} = await import('./avatarExpression.ts');
const {ChatSidebar} = await import('./ChatSidebar.tsx');
const {AvatarLineCapsule} = await import('./AvatarBubble.tsx');

/** Every element in the tree, depth first, including the FlatList's header. */
function* walk(node) {
  if (node == null || typeof node !== 'object') return;
  if (Array.isArray(node)) { for (const child of node) yield* walk(child); return; }
  yield node;
  yield* walk(node.props?.ListHeaderComponent);
  yield* walk(node.props?.children);
}
const sidebar = props => ChatSidebar({language: 'zh', threads: [], threadId: 'main', primaryThreadId: 'main', isMainChat: true,
  insets: {top: 0, bottom: 0}, imeBottom: 0,
  actions: {openThread() {}, openMainChat() {}, newChat() {}, openSettings() {}, openPanels() {}, openPlugins() {}, openScreens() {}, close() {}}, ...props});
const botFace = tree => [...walk(tree)].find(n => n.type === 'TakuBotAvatar');
const byType = (tree, type) => [...walk(tree)].filter(n => n.type === type);

test('takuFace: TAKU’s live mood wins wherever it says more than idle', () => {
  for (const expression of AVATAR_EXPRESSIONS.filter(e => e !== 'idle')) {
    for (const state of ['idle', 'working', 'message']) {
      const mood = {expression, line: 'think'};
      assert.equal(takuFace(state, mood), mood, `${expression} on ${state}`);
    }
  }
  assert.equal(takuFace('idle', HAPPY), HAPPY, 'the end-of-turn smile stays after the badge leaves');
  assert.equal(takuFace('idle', CONFUSED), CONFUSED);
  assert.equal(takuFace('idle', IDLE), IDLE);
});

test('takuFace: the coarse state fills in where the live mood has nothing to say', () => {
  assert.deepEqual(takuFace('working', IDLE), {expression: 'writing'}, 'a turn the list sees working that this session does not run');
  assert.deepEqual(takuFace('working', null), {expression: 'writing'});
  assert.deepEqual(takuFace('message', null), {expression: 'noticing'}, 'an unread reply waiting on a Task’s page');
  assert.deepEqual(takuFace('idle', undefined), {expression: 'idle'});
  for (const state of ['idle', 'working', 'message']) assert.equal(takuFace(state).expression, expressionForBotState(state));
  // The coarse faces carry no line: the bubble only speaks for the live turn.
  assert.equal(avatarLineText(takuFace('working', null), 'zh'), '');
});

test('takuFace applied twice changes nothing (the host maps once, the sidebar maps again)', () => {
  const moods = [null, IDLE, HAPPY, CONFUSED, {expression: 'reading', line: 'read', subject: 'app.ts'}, {expression: 'thinking'}];
  for (const state of ['idle', 'working', 'message']) {
    for (const mood of moods) assert.deepEqual(takuFace(state, takuFace(state, mood)), takuFace(state, mood));
  }
});

test('the sidebar’s Taku Bot shows the same one of the twelve as the title row, with its badge', () => {
  for (const expression of AVATAR_EXPRESSIONS) {
    const mood = {expression};
    const state = expression === 'idle' || expression === 'happy' || expression === 'confused' ? 'idle' : 'working';
    const face = botFace(sidebar({mainState: state, mainMood: mood}));
    assert.equal(face.props.expression, takuFace(state, mood).expression, expression);
    assert.equal(face.props.expression, expression);
    assert.equal(face.props.state, state, 'the badge still follows the coarse state');
  }
});

test('before: a sidebar without TAKU’s mood falls back to the coarse faces', () => {
  assert.equal(botFace(sidebar({mainState: 'working'})).props.expression, 'writing');
  assert.equal(botFace(sidebar({mainState: 'message', isMainChat: false})).props.expression, 'noticing');
  assert.equal(botFace(sidebar({mainState: 'idle'})).props.expression, 'idle');
});

test('the sidebar says TAKU’s line in the same capsule as the title row, in place of the name', () => {
  const mood = {expression: 'reading', line: 'read', subject: 'app.ts'};
  const line = avatarLineText(mood, 'zh');
  const tree = sidebar({mainState: 'working', mainMood: mood, mainLine: line});
  const capsules = byType(tree, AvatarLineCapsule);
  assert.equal(capsules.length, 1);
  assert.equal(capsules[0].props.text, '我在看 app.ts');
  assert.equal(capsules[0].props.testID, 'sidebar-main-line');
  const main = [...walk(tree)].find(n => n.props?.testID === 'sidebar-main');
  assert.match(main.props.accessibilityLabel, /我在看 app\.ts$/);
  // No line: the name is back, and no capsule is drawn.
  const quiet = sidebar({mainState: 'idle', mainMood: IDLE, mainLine: ''});
  assert.equal(byType(quiet, AvatarLineCapsule).length, 0);
  assert.ok(byType(quiet, 'Text').some(n => n.props.children === 'Taku Bot' || /Taku/.test(String(n.props.children))));
});

test('AgentChatScreen hands one takuFace result to the title row, its bubble and the sidebar', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(source, /const takuMood = takuFace\(mainBotState, isMainChat \? avatarMood : null\);/);
  // The title row's face, its prop and its short line beside it all come from that one mood (TakuHeaderFace).
  assert.match(source, /<TakuHeaderFace state=\{mainBotState\} mood=\{banner \? \{expression: takuMood\.expression\} : takuMood\}/);
  const header = readFileSync(new URL('./TakuHeaderFace.tsx', import.meta.url), 'utf8');
  assert.match(header, /<TakuBotAvatar state=\{state\} expression=\{mood\.expression\} size=\{HEADER_FACE\} badge=\{false\}/);
  // v2.0: the workspace sidebar's Single Chat row wears the same face.
  assert.match(source, /mainState=\{mainBotState\} mainMood=\{takuMood\}/);
  assert.match(source, /const takuLine = avatarLineText\(takuMood, bubbleLanguage\);/);
  // Nothing reads the raw mood for a face any more, so the two places cannot drift apart again.
  assert.doesNotMatch(source, /avatarMood\.expression|mood=\{avatarMood\}/);
  // The line sits beside the face now: the conversation reserves no row for it.
  assert.doesNotMatch(source, /AVATAR_BUBBLE_ROOM/);
});

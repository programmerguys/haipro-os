import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {createHash} from 'node:crypto';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

// A host without a native renderer: React, React Native and SVG are stubs that build a plain element tree. useState
// keeps its values in slots between renders of one component, so a tap's state change shows in the next render.
const runtime = {slots: [], index: 0};
globalThis[Symbol.for('taku.task-sidebar-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.task-sidebar-test')];";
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
    export const useReducer = (reducer, initial) => [initial, () => {}];
    export const useSyncExternalStore = (_subscribe, snapshot) => snapshot();
    export default {createElement, Fragment};
  `)],
  ['react-native', moduleUrl(`
    export const View = 'View', Text = 'Text', Pressable = 'Pressable', FlatList = 'FlatList', TextInput = 'TextInput', ScrollView = 'ScrollView';
    export const StyleSheet = {create: value => value, hairlineWidth: 1, absoluteFill: {}};
    export const BackHandler = {addEventListener: () => ({remove() {}})};
    export const Keyboard = {dismiss() {}};
    export const Platform = {OS: 'android', select: v => v.android ?? v.default};
  `)],
  ['react-native-svg', moduleUrl(`export default 'Svg'; export const Path = 'Path', Circle = 'Circle', Rect = 'Rect';`)],
  ['../native/EdgeBlur', stub(['EdgeBlur'])],
  ['./ChatSurfaces', stub(['GlassRim'])],
  ['./ChromeIcon', stub(['ChromeIcon'])],
  ['./ChatOverlays', stub(['RoundButton'])],
  ['./TakuBotAvatar', stub(['TakuBotAvatar'])],
  ['./AvatarBubble', moduleUrl(`export const AVATAR_BUBBLE_HEIGHT = 28; export const AvatarLineCapsule = 'AvatarLineCapsule';`)],
  ['./TaskStrip', moduleUrl(`export const taskStatusLabel = (status) => ({text: status, color: '#000'});`)],
  ['./DelegationCard', stub(['PulseDot', 'OutcomeGlyph'])],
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
const {ChatSidebar} = await import('./ChatSidebar.tsx');
const {ComputerLegend, RemoteTaskRow} = await import('./TaskDevices.tsx');
const {DeviceBadge, DeviceIcon} = await import('./TaskGlyphs.tsx');
const {TaskTrace, TraceView, TraceRow} = await import('./TaskTrace.tsx');
const {computerRoster, nodeFilter} = await import('../model/computers.ts');
const {parseDelegation} = await import('../model/delegation.ts');
const {projectSession} = await import('../model/session.ts');

function* walk(node) {
  if (node == null || typeof node !== 'object') return;
  if (Array.isArray(node)) { for (const child of node) yield* walk(child); return; }
  yield node;
  yield* walk(node.props?.ListHeaderComponent);
  yield* walk(node.props?.children);
}
const textOf = node => node == null || typeof node === 'boolean' ? '' : typeof node !== 'object' ? String(node)
  : Array.isArray(node) ? node.map(textOf).join('') : ['Text', 'Fragment', 'View', 'Pressable'].includes(node.type) ? textOf(node.props.children) : '';
const byId = (tree, id) => [...walk(tree)].find(n => n.props?.testID === id);
const ofType = (tree, type) => [...walk(tree)].filter(n => n.type === type);
/** Renders a component again with its own state slots kept (a fresh mount when [fresh]). */
const mounts = new Map();
const render = (component, props, fresh = false) => {
  if (fresh) mounts.clear();
  if (!mounts.has(component)) mounts.set(component, []);
  runtime.slots = mounts.get(component);
  runtime.index = 0;
  return component(props);
};
/** TaskTrace hands its steps to TraceView: render both, as React would. */
const renderTrace = (props, fresh = false) => {
  const view = render(TaskTrace, props, fresh);
  return view && view.type === TraceView ? render(TraceView, view.props) : view;
};

const B = 1_765_000_000_000;
const run = (n, fields = {}) => parseDelegation({taskId: `dg_${String(n).padStart(8, '0')}abcdef`, title: `Run ${n}`, nodeId: 'mac-mini', nodeLabel: 'Mac mini',
  provider: 'claude', model: 'claude-opus-5-5', status: 'completed', startedAtMs: B + n * 1000, finishedAtMs: B + n * 1000 + 500, summary: 'Line one\nAll green.', ...fields});
const runs = [run(5, {status: 'running', finishedAtMs: 0}), run(2, {nodeId: 'macbook-air', nodeLabel: 'MacBook Air'})];
const roster = computerRoster(runs);
const threads = [{id: 'main', title: 'TAKU', preview: '', updatedAt: B}, {id: 't1', title: 'Phone task', preview: 'hi', updatedAt: B + 3_000, activityAt: B + 3_000}];
const actions = (log = []) => ({openThread: id => log.push(['thread', id]), openMainChat() {}, newChat() {}, openSettings() {}, openPanels() {}, openPlugins() {},
  close() {}, openRemoteTask: id => log.push(['remote', id])});
const sidebar = (props, fresh = true) => render(ChatSidebar, {language: 'zh', threads, threadId: 'main', primaryThreadId: 'main', isMainChat: true,
  insets: {top: 0, bottom: 0}, imeBottom: 0, actions: actions(), ...props}, fresh);
const list = tree => byId(tree, 'chat-sidebar');

test('without computers the sidebar lists only this phone’s Tasks, with no legend and no device glyphs', () => {
  const tree = sidebar({});
  assert.deepEqual(list(tree).props.data.map(entry => entry.id), ['t1']);
  assert.equal(ofType(tree, ComputerLegend).length, 0);
  const row = list(tree).props.renderItem({item: list(tree).props.data[0]});
  assert.equal(row.props.onThisPhone, false);
  assert.equal(byId(sidebar({remote: {delegations: [], roster: []}}), 'chat-sidebar').props.data.length, 1, 'an empty or failed read changes nothing');
});

test('with computers: one mixed list, newest first, under a numbered legend', () => {
  const log = [];
  const tree = sidebar({remote: {delegations: runs, roster}, actions: actions(log)});
  const data = list(tree).props.data;
  assert.deepEqual(data.map(entry => entry.id), [`remote:${runs[0].taskId}`, 't1', `remote:${runs[1].taskId}`]);
  const legend = ofType(tree, ComputerLegend)[0];
  assert.deepEqual(legend.props.roster.map(c => [c.number, c.shortName]), [[1, 'Mac mini'], [2, 'Air']]);
  const remoteRow = list(tree).props.renderItem({item: data[0]});
  assert.equal(remoteRow.type, RemoteTaskRow);
  assert.equal(remoteRow.props.computer.number, 1);
  remoteRow.props.onPress();
  const localRow = list(tree).props.renderItem({item: data[1]});
  assert.equal(localRow.props.onThisPhone, true, 'this phone’s Task carries the light phone glyph');
  localRow.props.onPress();
  assert.deepEqual(log, [['remote', runs[0].taskId], ['thread', 't1']]);
  // Choosing a computer in the legend narrows the list to its runs; choosing it again shows everything.
  legend.props.onFilter(nodeFilter('macbook-air'));
  const air = sidebar({remote: {delegations: runs, roster}}, false);
  assert.deepEqual(list(air).props.data.map(entry => entry.id), [`remote:${runs[1].taskId}`]);
  ofType(air, ComputerLegend)[0].props.onFilter(nodeFilter('macbook-air'));
  assert.equal(list(sidebar({remote: {delegations: runs, roster}}, false)).props.data.length, 3);
  ofType(air, ComputerLegend)[0].props.onFilter('local');
  assert.deepEqual(list(sidebar({remote: {delegations: runs, roster}}, false)).props.data.map(entry => entry.id), ['t1']);
});

test('the legend: this phone, then each computer with its glyph, number and presence', () => {
  const picked = [];
  const tree = render(ComputerLegend, {roster, filter: 'all', onFilter: f => picked.push(f), language: 'zh'}, true);
  const local = byId(tree, 'device-chip-local');
  assert.equal(textOf(local), '本机');
  assert.equal(ofType(local, DeviceBadge)[0].props.kind, 'phone');
  assert.equal(ofType(local, DeviceBadge)[0].props.number, undefined, 'this phone has no number');
  const mini = byId(tree, 'device-chip-node:mac-mini');
  assert.equal(textOf(mini), 'Mac mini');
  assert.deepEqual([ofType(mini, DeviceBadge)[0].props.kind, ofType(mini, DeviceBadge)[0].props.number], ['desktop', 1]);
  assert.ok(byId(tree, 'device-presence-node:mac-mini-online'), 'an open run: online');
  const air = byId(tree, 'device-chip-node:macbook-air');
  assert.equal(textOf(air), 'Air');
  assert.deepEqual([ofType(air, DeviceBadge)[0].props.kind, ofType(air, DeviceBadge)[0].props.number], ['laptop', 2]);
  assert.match(air.props.accessibilityLabel, /2 号电脑, MacBook Air/);
  air.props.onPress();
  assert.deepEqual(picked, ['node:macbook-air']);
  const chosen = render(ComputerLegend, {roster, filter: 'node:macbook-air', onFilter() {}, language: 'en'}, true);
  assert.equal(byId(chosen, 'device-chip-node:macbook-air').props.accessibilityState.selected, true);
  assert.equal(render(ComputerLegend, {roster: [], filter: 'all', onFilter() {}, language: 'en'}, true), null, 'no computers: no legend');
});

test('a computer’s row leads with the same glyph and number as the legend', () => {
  const tree = render(RemoteTaskRow, {delegation: runs[1], computer: roster[1], language: 'en', now: B + 10_000, onPress() {}}, true);
  const badge = ofType(tree, DeviceBadge)[0];
  assert.deepEqual([badge.props.kind, badge.props.number], ['laptop', 2]);
  assert.match(tree.props.accessibilityLabel, /^Run 2, Computer 2, MacBook Air/);
  assert.match(textOf(tree), /Claude Opus 5\.5 · All green\./);
  const live = render(RemoteTaskRow, {delegation: runs[0], computer: roster[0], language: 'zh', now: B + 10_000, onPress() {}}, true);
  assert.match(textOf(live), /运行中/);
  // The badge draws the number as a tiny inverted disc beside the device outline.
  const drawn = render(DeviceBadge, {kind: 'laptop', number: 2}, true);
  assert.equal(ofType(drawn, DeviceIcon)[0].props.kind, 'laptop');
  assert.equal(textOf(drawn), '2');
});

/** A Task turn: reasoning, a progress message, a command, the answer when finished. */
const taskReply = (status, answer = '') => projectSession({thread: {id: 'task-1', turns: [{id: 'turn-1', status, items: [
  {id: 'u1', type: 'userMessage', content: [{type: 'text', text: 'Fix it'}]},
  {id: 'r1', type: 'reasoning', summary: ['**Reading the test**'], _streamCompleted: true},
  {id: 'p1', type: 'agentMessage', phase: 'commentary', text: 'Checking the logs now.'},
  {id: 'c1', type: 'commandExecution', command: 'npm test', aggregatedOutput: 'ok', status: status === 'inProgress' ? 'inProgress' : 'completed', exitCode: 0},
  ...(answer ? [{id: 'a1', type: 'agentMessage', phase: 'final_answer', text: answer}] : []),
]}]}, native: {ready: true, activeTurnId: status === 'inProgress' ? 'turn-1' : ''}}).blocks.find(b => b.role === 'assistant');

test('a running Task turn shows every step live; the answer folds them into one line; a tap opens and closes it', () => {
  const live = taskReply('inProgress');
  let tree = renderTrace({block: live, language: 'zh', now: B}, true);
  assert.equal(textOf(byId(tree, `task-trace-summary-${live.id}`)), '执行中');
  assert.deepEqual(ofType(tree, TraceRow).map(row => row.props.step.label), ['Reading the test', 'Checking the logs now.', '正在运行 npm']);
  // The same reply, finished: the next render (same mount) folds the steps behind the summary.
  const done = {...taskReply('completed', 'All green.'), id: live.id};
  tree = renderTrace({block: done, language: 'zh', now: B + 24_000}, false);
  tree = renderTrace({block: done, language: 'zh', now: B + 24_000}, false);
  assert.equal(byId(tree, `task-trace-steps-${live.id}`), undefined, 'folded');
  assert.equal(textOf(byId(tree, `task-trace-summary-${live.id}`)), '已执行 3 步操作 · 24秒');
  const toggle = byId(tree, `task-trace-toggle-${live.id}`);
  assert.equal(toggle.props.accessibilityState.expanded, false);
  toggle.props.onPress();
  tree = renderTrace({block: done, language: 'zh', now: B + 30_000}, false);
  assert.equal(ofType(tree, TraceRow).length, 3, 'a tap opens the finished steps for review');
  assert.equal(textOf(byId(tree, `task-trace-summary-${live.id}`)), '已执行 3 步操作 · 24秒', 'the time stays frozen');
  byId(tree, `task-trace-toggle-${live.id}`).props.onPress();
  tree = renderTrace({block: done, language: 'zh', now: B + 31_000}, false);
  assert.equal(ofType(tree, TraceRow).length, 0, 'and a second tap folds it again');
});

test('history opens folded; a reply with no steps draws no trace', () => {
  const done = taskReply('completed', 'Done.');
  const tree = render(TraceView, {id: 'x', steps: [{id: 's', kind: 'command', label: 'Ran npm', detail: '$ npm', status: 'completed'}],
    counts: {steps: 1, commands: 1, files: 0, searches: 0}, active: false, status: 'completed', durationMs: null, language: 'en'}, true);
  assert.equal(textOf(byId(tree, 'task-trace-summary-x')), 'Worked · 1 step');
  assert.equal(byId(tree, 'task-trace-steps-x'), undefined);
  assert.equal(render(TraceView, {id: 'y', steps: [], counts: {steps: 0, commands: 0, files: 0, searches: 0}, active: true, status: 'running',
    durationMs: 0, language: 'en'}, true), null);
  assert.ok(done.notes?.length, 'the reply carries its progress note for the trace');
});

test('a step with output opens to it on a tap', () => {
  const step = {id: 'c', kind: 'command', label: 'Ran npm', detail: '$ npm test\nok', status: 'completed'};
  let tree = render(TraceRow, {step, language: 'en'}, true);
  assert.equal(byId(tree, 'trace-detail-c'), undefined);
  ofType(tree, 'Pressable')[0].props.onPress();
  tree = render(TraceRow, {step, language: 'en'}, false);
  assert.equal(textOf(byId(tree, 'trace-detail-c')), '$ npm test\nok');
});

test('single chat is untouched: Message, MessageBody and WorkStatus are byte-for-byte what main ships, and TAKU routes to Message', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  const pick = name => {
    const start = source.indexOf(`\nfunction ${name}(`);
    assert.ok(start >= 0, name);
    return source.slice(start + 1, source.indexOf('\n}\n', start) + 2);
  };
  const hash = text => createHash('sha256').update(text).digest('hex');
  // Hashes of these functions at origin/main a7caec5a, before the Task trace existed.
  assert.equal(hash(pick('Message')), '51890b7df67d8408ba3cdd4b1c996b88e5c3334cc22f1bc318411ad0f9561236');
  assert.equal(hash(pick('MessageBody')), 'a77bf12c0b8b115b57028cfa6f8aa8f774b6019a00cc3b2e34dc722069951f01');
  assert.equal(hash(pick('WorkStatus')), '2c0b06c0b3c61567d76e8acbcf245d32325d57e243a3688dff7ea2c611705d7e');
  assert.match(source, /turnPresentation\(isMainChat, block\) === 'taskTurn'\s*\?\s*<TaskMessage[\s\S]*?:\s*<Message /, 'rows route through turnPresentation');
});

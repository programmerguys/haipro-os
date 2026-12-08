import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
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
    class Value { constructor(v) { this.v = v; } setValue(v) { this.v = v; } interpolate() { return 0; } }
    const run = {start() {}, stop() {}};
    export const Animated = {Value, View: 'Animated.View', timing: () => run, spring: () => run, parallel: () => run, delay: () => run, loop: () => run, sequence: () => run, add: () => new Value(0), multiply: () => new Value(0)};
    export const Easing = {bezier: () => t => t, inOut: f => f, in: f => f, out: f => f, sin: t => t, quad: t => t, linear: t => t, bounce: t => t};
    export const BackHandler = {addEventListener: () => ({remove() {}})};
    export const PanResponder = {create: config => ({config, panHandlers: {}})};
    export const Alert = {alert() {}};
    export const Keyboard = {dismiss() {}};
    export const Platform = {OS: 'android', select: v => v.android ?? v.default};
  `)],
  ['react-native-svg', moduleUrl(`export default 'Svg'; export const Path = 'Path', Circle = 'Circle', Rect = 'Rect';`)],
  ['../native/EdgeBlur', stub(['EdgeBlur'])],
  ['./ChatSurfaces', stub(['GlassRim', 'AssistantBubble'])],
  ['./ChromeIcon', stub(['ChromeIcon'])],
  ['./ChatOverlays', stub(['RoundButton'])],
  ['./TakuBotAvatar', stub(['TakuBotAvatar'])],
  ['./AvatarBubble', moduleUrl(`export const AVATAR_BUBBLE_HEIGHT = 28; export const AvatarLineCapsule = 'AvatarLineCapsule';`)],
  ['./TaskStrip', moduleUrl(`export const taskStatusLabel = (status) => ({text: status, color: '#000'});`)],
  ['./DelegationCard', stub(['PulseDot', 'OutcomeGlyph'])],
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
const {ChatSidebar} = await import('./ChatSidebar.tsx');
const {ExternalSessionRow, RemoteTaskRow, TaskRowFrame} = await import('./TaskDevices.tsx');
const {FilterButton, TaskFilterPanel} = await import('./TaskFilterMenu.tsx');
const {ImportedBanner, ImportedComposer, ImportedHistory, bannerText} = await import('./ImportedSession.tsx');
const {DeviceBadge, DeviceIcon, OriginIcon} = await import('./TaskGlyphs.tsx');
const {DEFAULT_VIEW} = await import('../model/taskListView.ts');
const {parseSessionList, parseTranscript} = await import('../model/externalSessions.ts');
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
const actions = (log = []) => ({openThread: id => log.push(['thread', id]), openMainChat() {}, newChat() {}, openSettings() {}, openPanels() {}, openPlugins() {}, openScreens() {},
  close() {}, openRemoteTask: id => log.push(['remote', id])});
const sidebar = (props, fresh = true) => render(ChatSidebar, {language: 'zh', threads, threadId: 'main', primaryThreadId: 'main', isMainChat: true,
  insets: {top: 0, bottom: 0}, imeBottom: 0, actions: actions(), ...props}, fresh);
const list = tree => byId(tree, 'chat-sidebar');

/** A row as drawn: the host's row component, then the frame it hands its parts to. */
const drawRow = (tree, item) => {
  let row = list(tree).props.renderItem({item});
  while (row && typeof row.type === 'function' && row.type !== TaskRowFrame) row = render(row.type, row.props);
  return row?.type === TaskRowFrame ? render(TaskRowFrame, row.props) : row;
};

test('without computers the sidebar lists only this phone’s Tasks, with no device glyphs', () => {
  const tree = sidebar({});
  assert.deepEqual(list(tree).props.data.map(entry => entry.id), ['t1']);
  const row = drawRow(tree, list(tree).props.data[0]);
  assert.equal(ofType(row, DeviceBadge).length + ofType(row, DeviceIcon).length, 0, 'this phone’s Task carries no glyph');
  assert.equal(byId(sidebar({remote: {delegations: [], roster: []}}), 'chat-sidebar').props.data.length, 1, 'an empty or failed read changes nothing');
});

test('the legend row is gone: the Tasks heading holds only Filter, then New task, at its right', () => {
  const tree = sidebar({remote: {delegations: runs, roster}});
  assert.equal(byId(tree, 'computer-legend'), undefined, 'no standing legend row under the heading');
  assert.equal(ofType(tree, 'ScrollView').length, 0);
  const actions = byId(tree, 'sidebar-section-actions');
  const [filter, newTask] = actions.props.children.filter(Boolean);
  assert.equal(filter.type, FilterButton, 'the filter button comes first, left of New task');
  assert.equal(newTask.props.testID, 'sidebar-new-chat');
  assert.equal(byId(tree, 'task-filter-panel'), undefined, 'the panel is closed until asked for');
  assert.equal(ofType(tree, TaskFilterPanel).length, 0);
  // The button keeps New task's footprint and shows no dot while the list is as it opens.
  const button = render(FilterButton, filter.props);
  assert.equal(byId(button, 'sidebar-filter-dot'), undefined);
  assert.equal(button.props.hitSlop, 15);
  assert.equal(render(FilterButton, {...filter.props, view: {...DEFAULT_VIEW, sort: 'running'}}).props.accessibilityLabel, '筛选与排序任务，已启用筛选或排序');
  assert.ok(byId(render(FilterButton, {...filter.props, view: {...DEFAULT_VIEW, device: 'local'}}), 'sidebar-filter-dot'), 'a filter on: the small dot');
  // Not the single chat (an older host): no filter button.
  const plain = sidebar({actions: {...actions, openMainChat: undefined}});
  assert.equal(ofType(plain, FilterButton).length, 0);
});

test('with computers: one list, newest first by default; the panel filters by device and changes the order', () => {
  const log = [];
  const tree = sidebar({remote: {delegations: runs, roster}, actions: actions(log)});
  const data = list(tree).props.data;
  assert.deepEqual(data.map(entry => entry.id), [`remote:${runs[0].taskId}`, 't1', `remote:${runs[1].taskId}`]);
  const remoteRow = list(tree).props.renderItem({item: data[0]});
  assert.equal(remoteRow.type, RemoteTaskRow);
  assert.equal(remoteRow.props.computer.number, 1);
  remoteRow.props.onPress();
  list(tree).props.renderItem({item: data[1]}).props.onPress();
  assert.deepEqual(log, [['remote', runs[0].taskId], ['thread', 't1']]);
  // Open the panel: it is also the legend, each device with its glyph, number, name and presence.
  ofType(tree, FilterButton)[0].props.onPress();
  let open = sidebar({remote: {delegations: runs, roster}}, false);
  const panel = ofType(open, TaskFilterPanel)[0];
  assert.ok(panel, 'the panel opens under the heading');
  assert.equal(panel.props.view.sort, 'recent', 'recent first is the default order');
  assert.deepEqual(panel.props.roster.map(c => [c.number, c.label]), [[1, 'Mac mini'], [2, 'MacBook Air']]);
  panel.props.onChange({...panel.props.view, device: nodeFilter('macbook-air')});
  open = sidebar({remote: {delegations: runs, roster}}, false);
  assert.deepEqual(list(open).props.data.map(entry => entry.id), [`remote:${runs[1].taskId}`]);
  assert.equal(ofType(open, FilterButton)[0].props.view.device, 'node:macbook-air', 'a filter on: the button gets the view (and draws its dot)');
  ofType(open, TaskFilterPanel)[0].props.onChange({...DEFAULT_VIEW, device: 'local'});
  assert.deepEqual(list(sidebar({remote: {delegations: runs, roster}}, false)).props.data.map(entry => entry.id), ['t1'], 'This phone (Phone)');
  // Running first: the open run, then the rest newest first.
  ofType(open, TaskFilterPanel)[0].props.onChange({...DEFAULT_VIEW, sort: 'running'});
  const older = run(9, {status: 'running', finishedAtMs: 0, startedAtMs: B - 50_000, nodeId: 'macbook-air', nodeLabel: 'MacBook Air'});
  const running = sidebar({remote: {delegations: [...runs, older], roster}, taskStates: {t1: {status: 'inProgress'}}}, false);
  const order = list(running).props.data.map(entry => entry.id);
  assert.deepEqual(order.slice(0, 3).sort(), [`remote:${runs[0].taskId}`, `remote:${older.taskId}`, 't1'].sort(), 'running and in-progress first');
  assert.equal(order[3], `remote:${runs[1].taskId}`);
  // By device: this phone, then each computer in its numbered order, under quiet labels.
  ofType(open, TaskFilterPanel)[0].props.onChange({...DEFAULT_VIEW, sort: 'device'});
  const grouped = list(sidebar({remote: {delegations: runs, roster}}, false)).props.data;
  assert.deepEqual(grouped.map(entry => entry.id), ['group:local', 't1', 'group:mac-mini', `remote:${runs[0].taskId}`, 'group:macbook-air', `remote:${runs[1].taskId}`]);
  // Tapping outside closes the panel; Reset brings the default back.
  byId(sidebar({remote: {delegations: runs, roster}}, false), 'task-filter-scrim').props.onPress();
  assert.equal(ofType(sidebar({remote: {delegations: runs, roster}}, false), TaskFilterPanel).length, 0);
});

test('the panel: All, This phone, then each computer with its glyph, number and presence; origin and order as chips', () => {
  const picked = [];
  const tree = render(TaskFilterPanel, {roster, view: DEFAULT_VIEW, showOrigin: true, language: 'zh', onChange: view => picked.push(view)}, true);
  assert.equal(byId(tree, 'filter-device-all').props.accessibilityState.checked, true);
  const local = byId(tree, 'filter-device-local');
  assert.equal(textOf(local), '本机');
  assert.equal(ofType(local, DeviceBadge)[0].props.kind, 'phone');
  assert.equal(ofType(local, DeviceBadge)[0].props.number, undefined, 'this phone has no number');
  const mini = byId(tree, 'filter-device-node:mac-mini');
  assert.equal(textOf(mini), 'Mac mini');
  assert.deepEqual([ofType(mini, DeviceBadge)[0].props.kind, ofType(mini, DeviceBadge)[0].props.number], ['desktop', 1]);
  assert.ok(byId(tree, 'filter-presence-node:mac-mini-online'), 'an open run: online');
  const air = byId(tree, 'filter-device-node:macbook-air');
  assert.equal(textOf(air), 'MacBook Air');
  assert.deepEqual([ofType(air, DeviceBadge)[0].props.kind, ofType(air, DeviceBadge)[0].props.number], ['laptop', 2]);
  air.props.onPress();
  assert.deepEqual(picked.at(-1), {...DEFAULT_VIEW, device: 'node:macbook-air'});
  assert.deepEqual(['all', 'native', 'imported'].map(key => textOf(byId(tree, `filter-origin-${key}`))), ['全部', 'HaiPro 原生', '待转化导入']);
  assert.deepEqual(['recent', 'running', 'device'].map(key => textOf(byId(tree, `filter-sort-${key}`))), ['按时间排序', '运行中优先', '按设备分组']);
  assert.equal(byId(tree, 'filter-sort-recent').props.accessibilityState.checked, true, 'recent first is chosen by default');
  byId(tree, 'filter-sort-device').props.onPress();
  assert.deepEqual(picked.at(-1), {...DEFAULT_VIEW, sort: 'device'});
  byId(tree, 'filter-origin-imported').props.onPress();
  assert.deepEqual(picked.at(-1), {...DEFAULT_VIEW, origin: 'imported'});
  assert.equal(byId(tree, 'filter-reset'), undefined, 'nothing to reset at the default');
  const changed = render(TaskFilterPanel, {roster, view: {...DEFAULT_VIEW, sort: 'running'}, showOrigin: false, language: 'en', onChange: view => picked.push(view)}, true);
  assert.equal(byId(changed, 'filter-origin-all'), undefined, 'no imported conversations: no origin chips');
  byId(changed, 'filter-reset').props.onPress();
  assert.deepEqual(picked.at(-1), DEFAULT_VIEW);
  assert.equal(byId(render(TaskFilterPanel, {roster: [], view: DEFAULT_VIEW, showOrigin: false, language: 'en', onChange() {}}, true), 'filter-device-all'), undefined,
    'no computers: no device section');
});

const frame = (component, props) => { const row = render(component, props, true); return render(TaskRowFrame, row.props); };

test('a computer’s row: title and time, then a small monochrome glyph and number before the model', () => {
  const tree = frame(RemoteTaskRow, {delegation: runs[1], computer: roster[1], language: 'en', now: B + 10_000, onPress() {}});
  const badge = ofType(tree, DeviceBadge)[0];
  assert.deepEqual([badge.props.kind, badge.props.number, badge.props.size], ['laptop', 2, 13]);
  assert.ok(badge.props.color, 'drawn in one quiet ink, not the device’s own colour');
  assert.match(tree.props.accessibilityLabel, /^Run 2, Computer 2, MacBook Air/);
  assert.match(textOf(tree), /Claude Opus 5\.5 · All green\./);
  // A running run swaps its time for a small status dot; the word stays in what a screen reader says.
  const live = frame(RemoteTaskRow, {delegation: runs[0], computer: roster[0], language: 'zh', now: B + 10_000, onPress() {}});
  assert.ok(byId(live, `remote-task-${runs[0].taskId}-dot`));
  assert.doesNotMatch(textOf(live), /运行中/);
  assert.match(live.props.accessibilityLabel, /运行中/);
  // The badge draws the number as a tiny inverted disc beside the device outline.
  const drawn = render(DeviceBadge, {kind: 'laptop', number: 2}, true);
  assert.equal(ofType(drawn, DeviceIcon)[0].props.kind, 'laptop');
  assert.equal(textOf(drawn), '2');
});

const sessions = parseSessionList({sessions: [
  {nodeId: 'mac-mini', nodeLabel: 'Mac mini', originSource: 'codex', sessionId: 'cx-1', title: 'Docker build', preview: 'Layer cache is off', updatedAt: B + 4_000, adopted: false},
  {nodeId: 'macbook-air', nodeLabel: 'MacBook Air', originSource: 't3', sessionId: 't3-1', title: 'Auth middleware', updatedAt: B + 1_000, adopted: false},
  {nodeId: 'mac-mini', nodeLabel: 'Mac mini', originSource: 'claude-code', sessionId: 'cc-1', title: 'Webhooks', updatedAt: B + 500, adopted: false},
  {nodeId: 'mac-mini', nodeLabel: 'Mac mini', originSource: 'claude', sessionId: 'cc-2', title: 'Adopted one', updatedAt: B + 200, adopted: true, taskId: 'dg_0000aaaa11112222'},
]});

test('imported conversations join the list newest first; not yet taken over, each carries its tool’s small mark, taken over none', () => {
  const log = [];
  const tree = sidebar({remote: {delegations: runs, roster}, imported: {sessions}, actions: {...actions(log), openImported: session => log.push(['imported', session.key])}});
  const data = list(tree).props.data;
  assert.deepEqual(data.map(entry => entry.id), [`remote:${runs[0].taskId}`, 'session:mac-mini/codex/cx-1', 't1', `remote:${runs[1].taskId}`,
    'session:macbook-air/t3/t3-1', 'session:mac-mini/claude/cc-1', 'session:mac-mini/claude/cc-2']);
  const importedRow = list(tree).props.renderItem({item: data[1]});
  assert.equal(importedRow.type, ExternalSessionRow);
  importedRow.props.onPress();
  assert.deepEqual(log, [['imported', 'mac-mini/codex/cx-1']]);
  // The origin filter: only those still to take over, or only HaiPro's own.
  ofType(tree, FilterButton)[0].props.onPress();
  const open = sidebar({remote: {delegations: runs, roster}, imported: {sessions}}, false);
  const panel = ofType(open, TaskFilterPanel)[0];
  assert.equal(panel.props.showOrigin, true);
  panel.props.onChange({...DEFAULT_VIEW, origin: 'imported'});
  assert.deepEqual(list(sidebar({remote: {delegations: runs, roster}, imported: {sessions}}, false)).props.data.map(entry => entry.id),
    ['session:mac-mini/codex/cx-1', 'session:macbook-air/t3/t3-1', 'session:mac-mini/claude/cc-1']);
  panel.props.onChange({...DEFAULT_VIEW, origin: 'native', device: nodeFilter('mac-mini')});
  assert.deepEqual(list(sidebar({remote: {delegations: runs, roster}, imported: {sessions}}, false)).props.data.map(entry => entry.id),
    [`remote:${runs[0].taskId}`, 'session:mac-mini/claude/cc-2']);
  // Search finds them too.
  panel.props.onChange(DEFAULT_VIEW);
  const search = sidebar({remote: {delegations: runs, roster}, imported: {sessions}});
  byId(search, 'sidebar-search-input').props.onFocus();
  byId(sidebar({remote: {delegations: runs, roster}, imported: {sessions}}, false), 'sidebar-search-input').props.onChangeText('docker');
  const found = byId(sidebar({remote: {delegations: runs, roster}, imported: {sessions}}, false), 'sidebar-search-results');
  assert.deepEqual(found.props.data.map(entry => entry.id), ['session:mac-mini/codex/cx-1']);
  // Drawn rows (each draw is its own mount, so after the state above).
  const marks = data.filter(entry => entry.kind === 'external').map(entry => ofType(drawRow(tree, entry), OriginIcon).map(icon => icon.props.source).join('') || '-');
  assert.deepEqual(marks, ['codex', 't3', 'claude', '-'], 'T3 / Codex / Claude Code marks; the adopted conversation has none');
  // The mark is a glyph, never a text label.
  const codex = drawRow(tree, data[1]);
  assert.doesNotMatch(textOf(codex), /Codex/);
  assert.match(codex.props.accessibilityLabel, /导入自 Mac mini 上的 Codex，尚未转为 HaiPro 会话/);
  assert.equal(ofType(codex, DeviceBadge)[0].props.number, 1);
  // Taken over from this phone: the mark goes at once, before the next read says so.
  const after = sidebar({remote: {delegations: runs, roster}, imported: {sessions, adoptedHere: new Map([['mac-mini/codex/cx-1', 'dg_0000bbbb11112222']])}});
  assert.equal(ofType(drawRow(after, list(after).props.data[1]), OriginIcon).length, 0);
  // Once the computers' list carries its Task, the Task row stands for it alone.
  const merged = sidebar({remote: {delegations: [...runs, run(1, {taskId: 'dg_0000aaaa11112222'})], roster}, imported: {sessions}});
  assert.equal(list(merged).props.data.filter(entry => entry.id === 'session:mac-mini/claude/cc-2').length, 0);
});

test('an imported conversation’s page: its history, a banner naming the tool and computer, and a composer that is never locked', () => {
  const [codex, t3, claude] = sessions;
  const computer = roster[0];
  assert.equal(bannerText('imported', codex, computer, 'zh'), '导入自 Codex（① Mac mini）· 尚未转为 HaiPro 会话，发送消息将自动导入记录并切换至 HaiPro 运行');
  assert.match(bannerText('imported', t3, roster[1], 'zh'), /^导入自 T3 Code（② MacBook Air）/);
  assert.match(bannerText('imported', claude, computer, 'en'), /^Imported from Claude Code \(① Mac mini\) · Not a HaiPro conversation yet/);
  assert.match(bannerText('unsupported', claude, null, 'zh'), /^导入自 Claude Code（Mac mini）· 当前系统版本暂不支持/);
  assert.equal(bannerText('native', codex, computer, 'zh'), '', 'a HaiPro conversation has no banner');
  const banner = render(ImportedBanner, {session: codex, computer, phase: 'imported', language: 'zh'}, true);
  assert.equal(banner.props.testID, 'imported-banner');
  assert.equal(ofType(banner, OriginIcon)[0].props.source, 'codex');
  assert.equal(render(ImportedBanner, {session: codex, computer, phase: 'native', language: 'zh'}, true), null);
  const transcript = parseTranscript({messages: [{seq: 2, role: 'assistant', text: 'Layer caching is off.'}, {seq: 1, role: 'user', text: 'Why so slow?'}, {seq: 3, role: 'tool', text: 'ran docker'}]});
  const history = render(ImportedHistory, {messages: transcript.messages, hasMore: true, outgoing: [{id: 'o1', text: 'Turn it on', status: 'sending'}], language: 'en'}, true);
  assert.equal(byId(history, 'imported-user-1').props.text, 'Why so slow?');
  assert.ok(byId(history, 'imported-assistant-2'));
  assert.equal(textOf(byId(history, 'imported-other-3')), 'ran docker');
  assert.deepEqual([byId(history, 'outgoing-o1').props.text, byId(history, 'outgoing-o1').props.pending], ['Turn it on', true]);
  const sent = [];
  const composer = render(ImportedComposer, {value: 'Turn it on', onChange() {}, onSend: () => sent.push(1), phase: 'imported', notice: '', language: 'zh'}, true);
  assert.equal(byId(composer, 'imported-input').props.editable, true, 'not read-only');
  assert.equal(byId(composer, 'imported-input').props.placeholder, '发消息，在 HaiPro 继续');
  byId(composer, 'imported-send').props.onPress();
  assert.deepEqual(sent, [1]);
  const sending = render(ImportedComposer, {value: 'x', onChange() {}, onSend() {}, phase: 'adopting', notice: '', language: 'zh'}, true);
  assert.equal(byId(sending, 'imported-send').props.disabled, true, 'one message at a time while it is taken over');
  const failed = render(ImportedComposer, {value: 'x', onChange() {}, onSend() {}, phase: 'imported', notice: 'adoptFailed', language: 'en'}, true);
  assert.match(textOf(byId(failed, 'imported-notice')), /Couldn’t take it over/);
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

test('single chat draws its replies with the Task trace: one ReplyMessage for every conversation, no single-chat branch', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  const pick = name => {
    const start = source.indexOf(`\nfunction ${name}(`);
    assert.ok(start >= 0, name);
    return source.slice(start + 1, source.indexOf('\n}\n', start) + 2);
  };
  // Rows route on the block's role alone, never on whether this is TAKU's main conversation.
  assert.match(source, /turnPresentation\(block\) === 'reply'\s*\?\s*<ReplyMessage[\s\S]*?:\s*<UserMessage /, 'rows route through turnPresentation');
  assert.doesNotMatch(source, /turnPresentation\(isMainChat/);
  assert.doesNotMatch(source, /\nfunction (Message|TaskMessage)\(/, 'the old single-chat renderer is gone');
  const reply = pick('ReplyMessage');
  // Live steps while the turn runs, folded to "Worked for …" once it ends; the dots only before the first step.
  assert.match(reply, /\{traced && <TaskTrace block=\{block\} language=\{language\}\/>\}/);
  assert.match(reply, /\{starting && <WorkStatus text=\{t\('working'\)\}\/>\}/);
  // The answer stays Markdown-first with its cards and inline buttons, the delegation cards and the end state.
  assert.match(reply, /<MessageBody block=\{block\} language=\{language\} renderMarkdown=\{renderMarkdown\} renderCard=\{renderCard\} demand=\{demand\}\/>/);
  assert.match(reply, /<DelegationCards activity=\{block\.activity\}/);
  assert.match(reply, /testID=\{`reply-body-\$\{block\.id\}`\}/);
  assert.match(pick('MessageBody'), /renderMarkdown\(part\.text, part\.active, part\.id\)/);
  assert.match(pick('MessageBody'), /<MenuAppCard /);
  const user = pick('UserMessage');
  assert.match(user, /<EventWakeMarker /);
  assert.match(user, /testID=\{`user-message-\$\{block\.id\}`\}/);
  assert.doesNotMatch(user, /TaskTrace|WorkStatus/);
});

import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

// v2.0 workspace on a host without a native renderer (the same stub harness as TaskSidebar.test.mjs): React, React
// Native and SVG build a plain element tree; useState keeps its values in slots between renders of one component.
const runtime = {slots: [], index: 0};
globalThis[Symbol.for('taku.workspace-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.workspace-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const stub = names => moduleUrl(names.map(name => `export const ${name} = '${name}';`).join('\n'));
const mocks = new Map([
  ['react', moduleUrl(`
    export const Fragment = 'Fragment';
    export const createElement = (type, props, ...children) => ({type, props: {...props, ...(children.length ? {children: children.length === 1 ? children[0] : children} : {})}});
    export const memo = component => component;
    export const useEffect = () => {}, useRef = value => ({current: value}), useMemo = build => build(), useCallback = fn => fn;
    export const useReducer = (_reducer, initial) => [initial, () => {}];
    export const useState = initial => {
      const slot = runtime.index++;
      if (!(slot in runtime.slots)) runtime.slots[slot] = typeof initial === 'function' ? initial() : initial;
      return [runtime.slots[slot], next => { runtime.slots[slot] = typeof next === 'function' ? next(runtime.slots[slot]) : next; }];
    };
    export const useSyncExternalStore = (_subscribe, snapshot) => snapshot();
    export default {createElement, Fragment};
  `)],
  ['react-native', moduleUrl(`
    export const View = 'View', Text = 'Text', Pressable = 'Pressable', FlatList = 'FlatList', TextInput = 'TextInput', ScrollView = 'ScrollView';
    export const StyleSheet = {create: value => value, hairlineWidth: 1, absoluteFill: {}};
    class Value { constructor(v) { this.v = v; } setValue(v) { this.v = v; } interpolate() { return 0; } }
    const run = {start() {}, stop() {}};
    export const Animated = {
      Value, View: 'Animated.View',
      timing: () => run, spring: () => run, parallel: () => run, delay: () => run, loop: () => run, sequence: () => run,
      add: () => new Value(0), multiply: () => new Value(0),
    };
    export const Easing = {bezier: () => t => t, inOut: f => f, in: f => f, out: f => f, sin: t => t, quad: t => t, linear: t => t, bounce: t => t};
    export const BackHandler = {addEventListener: () => ({remove() {}})};
    export const PanResponder = {created: [], create(config) { this.created.push(config); return {config, panHandlers: {}}; }};
    export const Alert = {alert() {}};
    export const Keyboard = {dismiss() {}};
    export const Platform = {OS: 'android', select: v => v.android ?? v.default};
  `)],
  ['react-native-svg', moduleUrl(`export default 'Svg'; export const Path = 'Path', Circle = 'Circle', Rect = 'Rect';`)],
  ['../native/EdgeBlur', stub(['EdgeBlur'])],
  ['./ChatSurfaces', stub(['GlassRim'])],
  ['./AvatarBubble', moduleUrl(`export const AVATAR_BUBBLE_HEIGHT = 28; export const AvatarLineCapsule = 'AvatarLineCapsule';`)],
  ['./TaskStrip', moduleUrl(`export const taskStatusLabel = (status) => ({text: status, color: '#000'});`)],
  ['./ChromeIcon', stub(['ChromeIcon'])],
  ['./ChatOverlays', stub(['RoundButton'])],
  ['./TakuBotAvatar', stub(['TakuBotAvatar'])],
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
const {BotRow, NewBotForm, SwipeableBotRow} = await import('./BotRows.tsx');
const {BOT_LOOKS} = await import('./BotAvatar.tsx');
const {TaskRowFrame} = await import('./TaskDevices.tsx');
const {TopTaskStrip, TaskCapsule} = await import('./TopTaskStrip.tsx');
const {TaskRunSheet, WorkBlockView, SteerBlockView, PromptBlock} = await import('./TaskRunSheet.tsx');
const {AllTasksSheet, AllTaskRow, TaskListGlyph} = await import('./AllTasksSheet.tsx');
const {parseProjectList, parseProjectTasks, isDispatchedTask, stripTasks, activeStripTasks} = await import('../model/projects.ts');
const {parseDelegation} = await import('../model/delegation.ts');
const {computerRoster} = await import('../model/computers.ts');

function* walk(node) {
  if (node == null || typeof node !== 'object') return;
  if (Array.isArray(node)) { for (const child of node) yield* walk(child); return; }
  yield node;
  yield* walk(node.props?.children);
}
const textOf = node => node == null || typeof node === 'boolean' ? '' : typeof node !== 'object' ? String(node)
  : Array.isArray(node) ? node.map(textOf).join('') : ['Text', 'Fragment', 'View', 'Pressable'].includes(node.type) ? textOf(node.props.children) : '';
const byId = (tree, id) => [...walk(tree)].find(n => n.props?.testID === id);
const ids = (tree, pattern) => [...walk(tree)].map(n => n.props?.testID).filter(id => typeof id === 'string' && pattern.test(id));
const mounts = new Map();
const render = (component, props, fresh = false) => {
  if (fresh) mounts.clear();
  if (!mounts.has(component)) mounts.set(component, []);
  runtime.slots = mounts.get(component);
  runtime.index = 0;
  return component(props);
};
/** Expands child components (functions) into their output, as React would, for the parts under test. */
const expand = (node, depth = 0) => {
  if (node == null || typeof node !== 'object' || depth > 12) return node;
  if (Array.isArray(node)) return node.map(child => expand(child, depth));
  if (typeof node.type === 'function') return expand(render(node.type, node.props), depth + 1);
  return {...node, props: {...node.props, children: expand(node.props?.children, depth)}};
};
const flush = () => new Promise(resolve => setImmediate(resolve));

const NOW = 1_765_000_000_000;
const projects = parseProjectList({projects: [
  {id: 'shop', name: 'Checkout redesign', icon: 'code', conversationId: 'conv-shop', archived: false, runningTaskCount: 2, latestSummary: 'Tests green on Mac mini',
    createdAtMs: NOW - 9e6, updatedAtMs: NOW - 60_000},
  {id: 'docs', name: 'Docs site', icon: 'book', conversationId: 'conv-docs', archived: false, runningTaskCount: 0, createdAtMs: NOW - 9e6, updatedAtMs: NOW - 7e6},
]});
const noop = () => {};
const sidebarActions = (log = []) => ({openMainChat: () => log.push(['main']), openProject: project => log.push(['project', project.id]),
  createProject: async draft => { log.push(['create', draft]); return {...projects[0], id: 'new', name: draft.name}; },
  openSettings: () => log.push(['settings']), openPanels: () => log.push(['panels']), openPlugins: () => log.push(['plugins']), openScreens: () => log.push(['screens']), openConnect: () => log.push(['connect']), close: noop});
const threads = [{id: 'main', title: 'TAKU', preview: '', updatedAt: NOW}, {id: 't1', title: 'Phone task', preview: 'hi', updatedAt: NOW}];
/** The chat screen's sidebar: the original ChatSidebar with the Bots in the Tasks' place. */
const sidebar = (props = {}, fresh = true, log = []) => render(ChatSidebar, {language: 'zh', threads, threadId: 'main', primaryThreadId: 'main', isMainChat: true,
  now: NOW, insets: {top: 0, bottom: 0}, imeBottom: 0, actions: sidebarActions(log), ...props, projects: {list: projects, ...props.projects}}, fresh);
const list = tree => byId(tree, 'chat-sidebar') ?? byId(tree, 'sidebar-search-results');
// Not expanded: expanding renders child components, whose hook slots would then take the sidebar's own state changes.
const header = tree => list(tree).props.ListHeaderComponent;
/** A row as drawn: BotRow, then the Task row frame it hands its parts to. */
const drawRow = (tree, item) => {
  let row = list(tree).props.renderItem({item});
  while (row && typeof row.type === 'function' && row.type !== TaskRowFrame) row = render(row.type, row.props);
  return row?.type === TaskRowFrame ? expand(render(TaskRowFrame, row.props)) : row;
};

test('the sidebar keeps the original layout: Settings and Close on top, Taku Bot, Panels and Plugins, the search along the bottom', () => {
  const log = [];
  const tree = sidebar({mainLine: ''}, true, log);
  // The title row: Settings at the left, Close at the right, exactly as before.
  assert.ok(byId(tree, 'sidebar-settings'), 'Settings stays in the title row');
  assert.ok(byId(tree, 'sidebar-close'), 'Close stays in the title row');
  assert.equal(byId(tree, 'sidebar-settings').props.icon, 'sidebarSettings');
  // TAKU's big face (Taku Bot) is the Single Chat entry at the top of the list; Panels, Plugins and Screens under it.
  const head = header(tree);
  const order = ids(head, /^(sidebar-main|sidebar-panels|sidebar-plugins|sidebar-screens|sidebar-connect|bots-new)$/);
  assert.deepEqual(order, ['sidebar-main', 'sidebar-panels', 'sidebar-plugins', 'sidebar-screens', 'sidebar-connect', 'bots-new'], 'Taku Bot, Panels, Plugins, Screens, Connect, then the Bots heading');
  assert.equal(byId(head, 'sidebar-screens').props.icon, 'screens');
  assert.equal(byId(head, 'sidebar-screens').props.label, '屏幕');
  assert.equal(byId(head, 'sidebar-connect').props.icon, 'connect');
  assert.equal(byId(head, 'sidebar-connect').props.label, '设备连接');
  const enHead = header(sidebar({language: 'en', mainLine: ''}, true, []));
  assert.equal(byId(enHead, 'sidebar-screens').props.label, 'Screens');
  assert.equal(byId(enHead, 'sidebar-connect').props.label, 'Connect');
  const bot = byId(head, 'sidebar-main');
  assert.ok([...walk(bot)].some(n => n.type === 'TakuBotAvatar'), 'the entry is Taku Bot\'s face, not a small card');
  assert.equal([...walk(bot)].find(n => n.type === 'TakuBotAvatar').props.size, undefined, 'at its original (large) size');
  assert.equal(bot.props.accessibilityState.selected, true);
  bot.props.onPress();
  byId(head, 'sidebar-panels').props.onPress();
  byId(head, 'sidebar-plugins').props.onPress();
  byId(head, 'sidebar-screens').props.onPress();
  byId(head, 'sidebar-connect').props.onPress();
  byId(tree, 'sidebar-settings').props.onPress();
  assert.deepEqual(log, [['main'], ['panels'], ['plugins'], ['screens'], ['connect'], ['settings']]);
  // The search field stays along the bottom; it now finds Bots.
  const search = byId(tree, 'sidebar-search-input');
  assert.ok(search, 'the search field stays');
  assert.equal(search.props.accessibilityLabel, '搜索 Bot');
});

test('the Tasks become the Bots: heading, a + at its right, one row per Bot with its own Taku-sibling face; no Task rows, filter or group chat', () => {
  const log = [];
  const tree = sidebar({}, true, log);
  const head = header(tree);
  assert.match(textOf(head), /我的 Bots/);
  assert.doesNotMatch(textOf(head), /项目|Projects/);
  assert.equal(byId(head, 'sidebar-new-chat'), undefined, 'no New task');
  assert.equal(ids(head, /^task-filter/).length, 0, 'no Task filter');
  const actions = byId(head, 'sidebar-section-actions').props.children;
  const plus = (Array.isArray(actions) ? actions : [actions]).filter(Boolean);
  assert.equal(plus.length, 1, 'one + and nothing else: no group chat');
  assert.equal(plus[0].props.testID, 'bots-new');
  assert.equal(plus[0].props.accessibilityLabel, '新建 Bot');
  assert.equal(plus[0].props.children.props.name, 'plus', 'a quiet + in the New task slot');
  assert.deepEqual(list(tree).props.data.map(entry => entry.id), ['shop', 'docs'], 'the Bots, not the phone\'s Tasks');
  const shop = drawRow(tree, list(tree).props.data[0]);
  assert.equal(shop.props.testID, 'bot-shop');
  // Working Bot shows live status text (not stale summary) and animated mood without a corner dot.
  assert.match(textOf(shop), /Checkout redesign.*正在思考…/);
  assert.equal(byId(shop, 'bot-shop-dot'), undefined, 'no dot on a working Bot row');
  assert.match(shop.props.accessibilityLabel, /Checkout redesign, 正在思考…/);
  // The face leads the row: Taku's rounded square and animated expression in this Bot's own colour and dress.
  const face = byId(shop, 'bot-avatar-glasses');
  assert.ok(face, 'the code Bot wears glasses');
  assert.ok(byId(shop, 'bot-avatar-mood-thinking'), 'working Bot animates with thinking expression');
  const square = [...walk(face)].find(n => n.type === 'Rect' && n.props.width === 32);
  assert.equal(square.props.fill, BOT_LOOKS.code.face, 'its own soft colour');
  assert.ok(square.props.rx > 0, 'a rounded square, as Taku\'s face');
  // Idle Bot shows quiet static SVG bean eyes and clean empty state when it has no messages yet.
  const docs = drawRow(tree, list(tree).props.data[1]);
  const docsFace = byId(docs, 'bot-avatar-beret');
  assert.ok(docsFace, 'another Bot, another look');
  assert.equal(docsFace.type, 'Svg', 'idle Bot uses quiet static SVG');
  assert.equal([...walk(docsFace)].filter(n => n.type === 'Rect' && n.props.width === 4).length, 2, 'Taku\'s two bean eyes');
  assert.equal(byId(docs, 'bot-docs-dot'), undefined);
  assert.match(textOf(docs), /还没有消息/);
  assert.doesNotMatch(textOf(docs), /运行中/);
  shop.props.onPress();
  assert.deepEqual(log, [['project', 'shop']], 'a tap opens that Bot\'s own one-on-one conversation');
  assert.equal(list(tree).props.ListFooterComponent, undefined, 'a system with projects shows no local note');
  assert.equal(ids(tree, /group|群/i).length, 0, 'no group chat anywhere');
  // On a Bot's page its row shows selected and TAKU's does not.
  const onProject = sidebar({isMainChat: false, threadId: 'conv-shop', projects: {currentProjectId: 'shop'}});
  assert.equal(drawRow(onProject, list(onProject).props.data[0]).props.accessibilityState.selected, true);
  assert.equal(byId(header(onProject), 'sidebar-main').props.accessibilityState.selected, false);
});

test('eight distinct faces, each a Taku sibling: different colours, distinct borders, different accessories', () => {
  const looks = Object.values(BOT_LOOKS);
  assert.equal(looks.length, 8);
  assert.equal(new Set(looks.map(look => look.face)).size, 8, 'eight colours');
  assert.equal(new Set(looks.map(look => look.border)).size, 8, 'eight coordinated outline strokes');
  assert.equal(new Set(looks.map(look => look.accessory)).size, 8, 'eight accessories');
});

test('the search finds Bots by name, summary or who they are', () => {
  let tree = sidebar({});
  byId(tree, 'sidebar-search-input').props.onFocus();
  byId(tree, 'sidebar-search-input').props.onChangeText('docs');
  tree = sidebar({}, false);
  assert.deepEqual(list(tree).props.data.map(entry => entry.id), ['docs']);
  byId(tree, 'sidebar-search-input').props.onChangeText('mac mini');
  tree = sidebar({}, false);
  assert.deepEqual(list(tree).props.data.map(entry => entry.id), ['shop']);
  byId(tree, 'sidebar-search-input').props.onChangeText('zzz');
  tree = sidebar({}, false);
  assert.match(textOf(list(tree).props.ListEmptyComponent), /没有匹配的 Bot/);
});

test('the + opens the new-Bot form: name, face and who it is up front, computer and folder folded away; Create hands the draft over', async () => {
  const log = [];
  let tree = sidebar({language: 'en', projects: {list: []}}, true, log);
  const empty = expand(list(tree).props.ListEmptyComponent);
  assert.ok(byId(empty, 'bots-empty'));
  assert.match(textOf(empty), /No Bots yet\. Each Bot keeps its own memory and its own conversation, one on one/);
  assert.equal([...walk(tree)].some(n => n.type === NewBotForm), false);
  byId(header(tree), 'bots-new').props.onPress();
  tree = sidebar({language: 'en', projects: {list: []}}, false, log);
  const formNode = [...walk(tree)].find(n => n.type === NewBotForm);
  assert.ok(formNode, 'the form opens');
  const roster = computerRoster([parseDelegation({taskId: 'dg_00000001abcdef', nodeId: 'mac-mini', nodeLabel: 'Mac mini', status: 'running', startedAtMs: NOW})]);
  const props = {...formNode.props, computers: roster};
  let form = render(NewBotForm, props, true);
  assert.match(textOf(form), /New Bot/);
  assert.doesNotMatch(textOf(form), /group|project/i, 'no group chat, no project words');
  assert.equal(byId(form, 'bot-create').props.disabled, true, 'no name, no Create');
  // The eight faces to pick from, the first chosen.
  assert.deepEqual(ids(form, /^bot-look-/), Object.keys(BOT_LOOKS).map(icon => `bot-look-${icon}`));
  assert.equal(byId(form, 'bot-look-folder').props.accessibilityState.selected, true);
  assert.equal(byId(form, 'bot-look-code').props.accessibilityLabel, 'Glasses');
  // The technical fields wait behind the fold.
  assert.equal(byId(form, 'bot-link-toggle').props.accessibilityState.expanded, false);
  assert.equal(byId(form, 'bot-cwd-input'), undefined, 'no folder until unfolded');
  assert.equal(byId(form, 'bot-node-mac-mini'), undefined, 'no computer until unfolded');
  byId(form, 'bot-name-input').props.onChangeText('TomorrowSee');
  form = render(NewBotForm, props);
  byId(form, 'bot-look-rocket').props.onPress();
  form = render(NewBotForm, props);
  assert.ok(byId(form, 'bot-form-preview'), 'the chosen face beside its name');
  assert.match(textOf(form), /TomorrowSee/);
  byId(form, 'bot-persona-input').props.onChangeText('  Watches the releases.  ');
  form = render(NewBotForm, props);
  byId(form, 'bot-link-toggle').props.onPress();
  form = render(NewBotForm, props);
  byId(form, 'bot-node-mac-mini').props.onPress();
  form = render(NewBotForm, props);
  byId(form, 'bot-cwd-input').props.onChangeText('~/work/tomorrowsee');
  form = render(NewBotForm, props);
  assert.equal(byId(form, 'bot-create').props.disabled, false);
  byId(form, 'bot-create').props.onPress();
  await flush();
  assert.deepEqual(log, [['create', {name: 'TomorrowSee', icon: 'rocket', systemPrompt: 'Watches the releases.', defaultNodeId: 'mac-mini', defaultCwd: '~/work/tomorrowsee', paths: ['~/work/tomorrowsee']}],
    ['project', 'new']], 'created, then its one-on-one conversation opens');
});

test('NewBotForm supports configuring multiple working folders with primary badge and removal', async () => {
  const log = [];
  const props = {language: 'zh', computers: [], top: 0, onCancel: noop, onCreate: async draft => { log.push(draft); }};
  let form = render(NewBotForm, props, true);
  byId(form, 'bot-name-input').props.onChangeText('全栈助手');
  form = render(NewBotForm, props);
  byId(form, 'bot-link-toggle').props.onPress();
  form = render(NewBotForm, props);
  byId(form, 'bot-cwd-input').props.onChangeText('/Users/haipro/web');
  form = render(NewBotForm, props);
  byId(form, 'bot-path-add').props.onPress();
  form = render(NewBotForm, props);
  byId(form, 'bot-cwd-input').props.onChangeText('/Users/haipro/api');
  form = render(NewBotForm, props);
  byId(form, 'bot-path-add').props.onPress();
  form = render(NewBotForm, props);
  assert.match(textOf(byId(form, 'bot-path-primary')), /主目录/);
  assert.match(textOf(byId(form, 'bot-paths-hint')), /仅作为默认工作目录指引，不限制 Bot 访问其他目录/);
  byId(form, 'bot-cwd-input').props.onChangeText('/Users/haipro/ios');
  form = render(NewBotForm, props);
  byId(form, 'bot-path-delete-0').props.onPress();
  form = render(NewBotForm, props);
  byId(form, 'bot-create').props.onPress();
  await flush();
  assert.deepEqual(log, [{name: '全栈助手', icon: 'folder', defaultCwd: '/Users/haipro/api', paths: ['/Users/haipro/api', '/Users/haipro/ios']}]);
});

test('a life Bot needs nothing but a name: no computer, no folder, no persona', async () => {
  const log = [];
  const props = {language: 'zh', computers: [], top: 0, onCancel: noop, onCreate: async draft => { log.push(draft); }};
  let form = render(NewBotForm, props, true);
  assert.match(textOf(form), /新建 Bot/);
  assert.match(textOf(form), /关联电脑与目录（可选）/);
  byId(form, 'bot-name-input').props.onChangeText('健身搭子');
  form = render(NewBotForm, props);
  byId(form, 'bot-create').props.onPress();
  await flush();
  assert.deepEqual(log, [{name: '健身搭子', icon: 'folder'}]);
});

test('older system: Bots stay usable on this phone, with one quiet note and no error', () => {
  const local = [{...projects[1], id: 'local-1', local: true, conversationId: '', latestSummary: undefined}];
  const tree = sidebar({language: 'en', projects: {list: local, supported: false}});
  assert.match(textOf(list(tree).props.ListFooterComponent), /on this phone only/);
  assert.match(textOf(drawRow(tree, list(tree).props.data[0])), /No messages yet/);
});

test('Bot rows never render defaultCwd, switch between live status + animated face and latest message, and handle empty state', () => {
  const botList = parseProjectList({projects: [
    {id: 'ts-idle', name: 'TomorrowSee', icon: 'rocket', conversationId: 'conv-ts', archived: false, runningTaskCount: 0,
      defaultCwd: '/Users/haipro/workspace/tomorrowsee-product', systemPrompt: '你是 TomorrowSee 的专属 Bot (Supervisor)',
      lastMessagePreview: '本周版本已发完，线上稳定。', lastMessageAt: NOW - 30_000,
      createdAtMs: NOW - 9e6, updatedAtMs: NOW - 30_000},
    {id: 'ts-busy', name: 'Researcher', icon: 'globe', conversationId: 'conv-res', archived: false, runningTaskCount: 1,
      defaultCwd: '/Users/haipro/workspace/secret-repo', activeActivity: 'browsing', lastMessagePreview: '旧消息',
      createdAtMs: NOW - 9e6, updatedAtMs: NOW - 10_000},
    {id: 'ts-empty', name: 'Taku OS', icon: 'code', conversationId: 'conv-fresh', archived: false, runningTaskCount: 0,
      defaultCwd: '/Users/haipro/workspace/should-never-appear', systemPrompt: '你是 Taku OS 项目的专属 Bot (Supervisor)，负责跟进系统研发。',
      createdAtMs: NOW - 9e6, updatedAtMs: NOW - 5_000},
  ]});
  const tree = sidebar({language: 'zh', projects: {list: botList}});
  const rows = list(tree).props.data.map(item => drawRow(tree, item));
  const byTestId = id => rows.find(row => row.props.testID === id);

  const idleRow = byTestId('bot-ts-idle');
  assert.match(textOf(idleRow), /本周版本已发完，线上稳定。/);
  assert.doesNotMatch(textOf(idleRow), /tomorrowsee-product|\/Users\/|Supervisor/);
  assert.equal(byId(idleRow, 'bot-avatar-antenna').type, 'Svg', 'idle Bot stays quiet static SVG');

  const busyRow = byTestId('bot-ts-busy');
  assert.match(textOf(busyRow), /正在操作浏览器…/);
  assert.doesNotMatch(textOf(busyRow), /secret-repo|旧消息/);
  assert.ok(byId(busyRow, 'bot-avatar-mood-searching'), 'browsing Bot animates with searching expression');
  assert.equal(byId(busyRow, 'bot-ts-busy-dot'), undefined, 'no corner or row dot');
  const busySquare = [...walk(byId(busyRow, 'bot-avatar-sprout'))].find(n => n.type === 'Rect' && n.props.width === 32 && n.props.stroke);
  assert.equal(busySquare.props.stroke, BOT_LOOKS.globe.border, 'active Bot avatar renders coordinated border stroke');
  assert.ok(busySquare.props.strokeWidth >= 1, 'visible stroke width');

  const emptyRow = byTestId('bot-ts-empty');
  assert.match(textOf(emptyRow), /还没有消息/);
  assert.doesNotMatch(textOf(emptyRow), /should-never-appear|\/Users\/|Supervisor|专属 Bot/);
  const emptySquare = [...walk(byId(emptyRow, 'bot-avatar-glasses'))].find(n => n.type === 'Rect' && n.props.width === 32);
  assert.equal(emptySquare.props.stroke, BOT_LOOKS.code.border, 'idle pale-blue Bot avatar renders visible border stroke');
  assert.ok(emptySquare.props.strokeWidth >= 1, 'visible stroke width on idle avatar');
});

test('without projects the original Task list is untouched (the gallery\'s Task shots)', () => {
  const tree = render(ChatSidebar, {language: 'zh', threads, threadId: 'main', primaryThreadId: 'main', isMainChat: true, insets: {top: 0, bottom: 0}, imeBottom: 0,
    actions: {openThread() {}, openMainChat() {}, newChat() {}, openSettings() {}, openPanels() {}, openPlugins() {}, openScreens() {}, close() {}}}, true);
  assert.deepEqual(list(tree).props.data.map(entry => entry.id), ['t1']);
  assert.ok(byId(header(tree), 'sidebar-new-chat'));
  assert.equal(byId(header(tree), 'bots-new'), undefined);
});

const runs = [
  parseDelegation({taskId: 'dg_00000001abcdef', title: 'Redesign settings', nodeId: 'mac-mini', nodeLabel: 'Mac mini', provider: 'claude', model: 'claude-opus-5-5',
    status: 'running', startedAtMs: NOW - 155_000}),
  parseDelegation({taskId: 'dg_00000002abcdef', title: 'Audit deps', nodeId: 'macbook-air', nodeLabel: 'MacBook Air', provider: 'codex', model: 'gpt-6.2-sol',
    status: 'completed', startedAtMs: NOW - 900_000, finishedAtMs: NOW - 600_000}),
];
// A background run dispatched on this phone (no computer): a delegated Task like the computers' runs, with no device mark.
const onPhone = (id, title, status, startedAtMs, updatedAtMs) => ({id, kind: 'delegate', title, prompt: title, status, startedAtMs, updatedAtMs});
const strip = stripTasks({project: [onPhone('p1', 'Plan weekend', 'running', NOW - 42_000, NOW)], delegations: runs,
  roster: computerRoster(runs)}, NOW);

test('the Task strip: one compact capsule per open Task (status mark, device mark for a computer only, short title, time); empty means no row', () => {
  assert.equal(render(TopTaskStrip, {tasks: [], language: 'en', now: NOW, onOpen: noop}, true), null, 'no Task: nothing drawn, no height');
  const opened = [];
  const tree = render(TopTaskStrip, {tasks: strip, language: 'en', now: NOW, top: 100, onOpen: task => opened.push(task.id)}, true);
  const capsules = [...walk(tree)].filter(n => n.type === TaskCapsule);
  // The finished Audit deps run is not up there: it lives in the All Tasks sheet.
  assert.deepEqual(capsules.map(n => n.props.task.id), ['p1', 'dg_00000001abcdef']);
  const phone = expand(render(TaskCapsule, capsules[0].props));
  const mac = expand(render(TaskCapsule, capsules[1].props));
  assert.equal(byId(phone, 'strip-device-p1'), undefined, 'this phone has no device mark');
  assert.ok(byId(mac, 'strip-device-dg_00000001abcdef'));
  assert.match(textOf(mac), /Redesign settings.*2m/);
  capsules[1].props.onPress();
  assert.deepEqual(opened, ['dg_00000001abcdef'], 'a tap hands the Task to the host, which pulls up the run sheet');
});

test('the strip shows running, queued and waiting Tasks only; done, failed and stopped ones never stay up there', () => {
  const at = (id, status) => ({id, origin: 'phone', title: id, prompt: '', status, startedAtMs: NOW - 60_000, endedAtMs: status === 'running' || status === 'needsYou' ? 0 : NOW});
  const mixed = [at('run', 'running'), at('wait', 'needsYou'), at('done', 'done'), at('fail', 'failed'), at('stop', 'stopped')];
  assert.deepEqual(activeStripTasks(mixed).map(task => task.id), ['run', 'wait']);
  const tree = render(TopTaskStrip, {tasks: mixed, language: 'zh', now: NOW, top: 100, onOpen: noop}, true);
  assert.deepEqual([...walk(tree)].filter(n => n.type === TaskCapsule).map(n => n.props.task.id), ['run', 'wait']);
  // A project's queued Task reads as running in the strip.
  const queued = stripTasks({project: [{id: 'q1', kind: 'delegate', title: 'Queued', prompt: '', status: 'queued', startedAtMs: NOW - 1000, updatedAtMs: NOW - 1000}]}, NOW);
  assert.deepEqual(activeStripTasks(queued).map(task => task.status), ['running']);
  // Only history: nothing drawn, no height.
  assert.equal(render(TopTaskStrip, {tasks: [at('done', 'done'), at('fail', 'failed'), at('stop', 'stopped')], language: 'en', now: NOW, onOpen: noop}, true), null);
});

test('a Task is dispatched work only: a plain message to TAKU or a Bot never becomes a capsule or an All Tasks row', () => {
  // 刘海 on the Pixel 9: "现在怎么样了？" sent to TAKU came back as a `• 现在怎么样了? 0s` capsule. The broker lists the
  // conversation's own turns as `local_task` rows of projects/tasks; they are the conversation, not a Task.
  const turn = parseProjectTasks({tasks: [{id: 'turn-1', kind: 'local_task', title: '现在怎么样了？', prompt: '现在怎么样了？', status: 'running',
    startedAtMs: NOW, updatedAtMs: NOW}, {id: 'turn-0', kind: 'local_task', title: 'Hi', prompt: 'Hi', status: 'completed',
    startedAtMs: NOW - 60_000, updatedAtMs: NOW - 50_000}]});
  assert.equal(turn.length, 2);
  assert.ok(turn.every(task => !isDispatchedTask(task)));
  for (const scope of ['strip', 'all']) {
    assert.deepEqual(stripTasks({project: turn, roster: []}, NOW, scope), [], `${scope}: a conversation turn alone is no Task`);
  }
  assert.equal(render(TopTaskStrip, {tasks: stripTasks({project: turn}, NOW), language: 'zh', now: NOW, onOpen: noop}, true), null,
    'TAKU answering a message draws no row');
  // TAKU's page (projectId null) and a Bot's page (restrict) alike: only the dispatched runs come through.
  const mac = parseDelegation({taskId: 'dg_00000003abcdef', title: 'Run the release', nodeId: 'mac-mini', nodeLabel: 'Mac mini', status: 'queued',
    startedAtMs: NOW - 5_000});
  const listed = [...turn, {id: 'dg_00000003abcdef', kind: 'delegate', title: 'Run the release', prompt: 'Run the release', status: 'queued',
    nodeId: 'mac-mini', startedAtMs: NOW - 5_000, updatedAtMs: NOW - 5_000}, onPhone('dg_00000004abcdef', 'Sort the photos', 'running', NOW - 9_000, NOW)];
  const roster = computerRoster([mac]);
  const main = activeStripTasks(stripTasks({project: listed, delegations: [mac], roster}, NOW));
  const bot = activeStripTasks(stripTasks({project: listed, delegations: [mac], roster, restrict: true}, NOW));
  assert.deepEqual(main.map(task => [task.id, task.status]), [['dg_00000003abcdef', 'running'], ['dg_00000004abcdef', 'running']],
    'queued reads as running; newest start first');
  assert.deepEqual(bot.map(task => task.id), main.map(task => task.id), 'the same Tasks whichever conversation is on screen');
  assert.equal(main[0].device?.label, 'Mac mini');
  assert.equal(main[1].device, undefined, 'a run dispatched on this phone has no device mark');
  // The run finishes: it leaves the strip at once and stays in the All Tasks sheet; the turns never show in either.
  const done = parseDelegation({...mac, status: 'completed', finishedAtMs: NOW});
  const finished = [...listed.slice(0, 2), {...listed[2], status: 'completed', updatedAtMs: NOW}, {...listed[3], status: 'cancelled', updatedAtMs: NOW}];
  assert.deepEqual(activeStripTasks(stripTasks({project: finished, delegations: [done], roster}, NOW)), []);
  assert.equal(render(TopTaskStrip, {tasks: stripTasks({project: finished, delegations: [done], roster}, NOW), language: 'en', now: NOW, onOpen: noop}, true), null);
  assert.deepEqual(stripTasks({project: finished, delegations: [done], roster}, NOW, 'all').map(task => [task.id, task.status]),
    [['dg_00000003abcdef', 'done'], ['dg_00000004abcdef', 'stopped']]);
});

test('the All Tasks sheet lists every Task newest first (open, done, failed, imported) and a tap opens that Task\'s run', () => {
  const imported = {id: 'imported:mac-mini/abc', origin: 'imported', title: 'Old Claude session', prompt: '', status: 'done',
    device: {kind: 'desktop', number: 1, label: 'Mac mini'}, startedAtMs: NOW - 50 * 3600_000, endedAtMs: NOW - 50 * 3600_000};
  const failed = {id: 'f1', origin: 'phone', title: 'Book tickets', prompt: '', status: 'failed', startedAtMs: NOW - 20 * 3600_000, endedAtMs: NOW - 19 * 3600_000};
  // 'all' keeps what the strip's six-hour window drops.
  const all = stripTasks({project: [onPhone('p1', 'Plan weekend', 'running', NOW - 42_000, NOW),
    onPhone('f1', 'Book tickets', 'failed', NOW - 20 * 3600_000, NOW - 19 * 3600_000)], delegations: runs, roster: computerRoster(runs)}, NOW, 'all');
  assert.deepEqual(all.map(task => task.id), ['p1', 'dg_00000001abcdef', 'dg_00000002abcdef', 'f1']);
  const opened = [];
  let closed = 0;
  const tasks = [...strip, failed, imported];
  const tree = render(AllTasksSheet, {tasks, language: 'zh', now: NOW, hostHeight: 1000, bottomInset: 0, onOpen: task => opened.push(task.id),
    onClose: () => { closed++; }}, true);
  assert.equal(byId(tree, 'all-tasks-sheet').props.style[1].height, 720);
  const rows = [...walk(tree)].filter(n => n.type === AllTaskRow);
  assert.deepEqual(rows.map(n => n.props.task.id), ['p1', 'dg_00000001abcdef', 'dg_00000002abcdef', 'f1', 'imported:mac-mini/abc'], 'newest first, history included');
  assert.match(textOf(byId(tree, 'all-tasks-count')), /2 个运行中 · 共 5 个/);
  const done = expand(render(AllTaskRow, rows[2].props));
  assert.match(done.props.accessibilityLabel, /Audit deps, 已完成/);
  assert.ok(byId(done, 'all-task-device-dg_00000002abcdef'), 'a computer\'s run carries its device mark');
  const old = expand(render(AllTaskRow, rows[4].props));
  assert.match(old.props.accessibilityLabel, /外部导入 · Mac mini/);
  const fail = expand(render(AllTaskRow, rows[3].props));
  assert.match(fail.props.accessibilityLabel, /失败/);
  rows[2].props.onPress();
  assert.deepEqual(opened, ['dg_00000002abcdef'], 'a finished Task opens its run sheet too');
  byId(tree, 'all-tasks-scrim').props.onPress();
  byId(tree, 'all-tasks-close').props.onPress();
  assert.equal(closed, 2);
  const empty = render(AllTasksSheet, {tasks: [], language: 'en', now: NOW, hostHeight: 1000, bottomInset: 0, onOpen: noop, onClose: noop}, true);
  assert.ok(byId(empty, 'all-tasks-empty'));
});

test('AllTasksSheet renders the Personal Agent global info header and settings shortcuts in Single Chat mode', () => {
  let aiOpened = 0, voiceOpened = 0, connectOpened = 0;
  const zhTree = render(AllTasksSheet, {
    tasks: strip, language: 'zh', now: NOW, hostHeight: 1000, bottomInset: 0, personalAgent: true,
    onOpenAiSettings: () => { aiOpened++; }, onOpenVoiceSettings: () => { voiceOpened++; }, onOpenConnect: () => { connectOpened++; }, onOpen: noop, onClose: noop,
  }, true);
  assert.ok(byId(zhTree, 'all-tasks-personal-header'));
  const zhAllText = [...walk(zhTree)].filter(n => n.type === 'Text').map(textOf).join(' ');
  assert.match(zhAllText, /TAKU/);
  assert.match(zhAllText, /个人助理/);
  assert.match(textOf(byId(zhTree, 'all-tasks-open-ai-settings')), /Taku AI 设置/);
  assert.match(textOf(byId(zhTree, 'all-tasks-open-voice-settings')), /语音与音频设置/);
  assert.match(textOf(byId(zhTree, 'all-tasks-open-connect')), /设备连接/);
  assert.match(textOf(byId(zhTree, 'all-tasks-count')), /2 个运行中 · 共 3 个/);
  byId(zhTree, 'all-tasks-open-ai-settings').props.onPress();
  byId(zhTree, 'all-tasks-open-voice-settings').props.onPress();
  byId(zhTree, 'all-tasks-open-connect').props.onPress();
  assert.equal(aiOpened, 1);
  assert.equal(voiceOpened, 1);
  assert.equal(connectOpened, 1);

  const enTree = render(AllTasksSheet, {
    tasks: [], language: 'en', now: NOW, hostHeight: 1000, bottomInset: 0, personalAgent: true,
    onOpenAiSettings: noop, onOpenVoiceSettings: noop, onOpenConnect: noop, onOpen: noop, onClose: noop,
  }, true);
  const enAllText = [...walk(enTree)].filter(n => n.type === 'Text').map(textOf).join(' ');
  assert.match(enAllText, /Personal Agent/);
  assert.match(textOf(byId(enTree, 'all-tasks-open-ai-settings')), /Taku AI Settings/);
  assert.match(textOf(byId(enTree, 'all-tasks-open-voice-settings')), /Voice & Audio Settings/);
  assert.match(textOf(byId(enTree, 'all-tasks-open-connect')), /Connected Computers/);

  // Personal Agent info sheet also renders Documents & Artifacts with empty and populated rows.
  const openedArtifacts = [];
  const artifactsTree = render(AllTasksSheet, {
    tasks: [],
    artifacts: [{
      artifactId: 'art_main_1',
      title: 'Daily Briefing',
      summary: 'Top priorities for today.',
      path: '/data/local/agentos/artifacts/files/art_main_1.md',
      mimeType: 'text/markdown',
      sizeBytes: 1536,
    }],
    language: 'en', now: NOW, hostHeight: 1000, bottomInset: 0, personalAgent: true,
    onOpenArtifact: artifact => openedArtifacts.push(artifact.artifactId),
    onOpenAiSettings: noop, onOpenVoiceSettings: noop, onOpen: noop, onClose: noop,
  }, true);
  const sectionNode = [...walk(artifactsTree)].find(n => typeof n.type === 'function' && n.props?.testIDPrefix === 'all-tasks-artifacts');
  assert.ok(sectionNode, 'ArtifactInfoSection mounted in personalAgent mode');
  const renderedSection = sectionNode.type(sectionNode.props);
  const artifactRow = byId(renderedSection, 'all-tasks-artifacts-row-art_main_1');
  assert.ok(artifactRow, 'artifact row rendered in Single Chat info sheet');
  assert.match(textOf(artifactRow), /Daily Briefing/);
  artifactRow.props.onPress();
  assert.deepEqual(openedArtifacts, ['art_main_1']);
});

test('the list glyph carries a breathing dot only while a Task runs', () => {
  assert.ok(byId(render(TaskListGlyph, {running: true}, true), 'all-tasks-running-dot'));
  assert.equal(byId(render(TaskListGlyph, {running: false}, true), 'all-tasks-running-dot'), undefined);
});

test('the title row\'s trailing area keeps only All Tasks (no Collapse button), 1:1 symmetric with the left menu', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.doesNotMatch(source, /testID="collapse-chat"/, 'redundant Collapse button is removed from the chat header');
  const start = source.indexOf('<View style={styles.headerTrailing}');
  const trailing = source.slice(start, source.indexOf('</View>', start));
  assert.match(trailing, /testID="open-all-tasks"/);
  assert.match(trailing, /styles\.headerButton, pressed && styles\.headerButtonPressed/, 'the same glass circle as the left menu button');
  assert.match(trailing, /<GlassRim radius=\{20\}\/><BotInfoGlyph running=\{stripShown\}\/>/);
  assert.match(trailing, /setAllTasksFor\(props\.draftSessionId\)/);
  assert.match(source, /rightButtons=\{tasksButton \? 1 : 0\}/, 'header face accounts for the single trailing button');
  assert.match(source, /<AllTasksSheet tasks=\{allTaskList\}/);
  assert.match(source, /personalAgent=\{isMainChat\}/);
  assert.match(source, /\{allTasksOpen && !sheetTask && <AllTasksSheet/, 'the run sheet takes the list\'s place');
  assert.match(source, /onOpen=\{task => \{ Keyboard\.dismiss\(\); setOpenRun\(\{task, threadId: props\.draftSessionId\}\); \}\}\/>/);
  assert.match(source, /const stripList: StripTask\[\] = activeStripTasks\(allTaskList\)/);
  assert.match(source, /stripTasks\([\s\S]*?, now, 'all'\)/);
  // Session isolation: each page's strip is scoped to its own conversation, never the device-wide feed unfiltered.
  assert.match(source, /owner: \{kind: 'bot', projectId: activeProject\.id, threadId: activeProject\.conversationId \|\| sessionId\}/);
  assert.match(source, /owner: \{kind: 'main', threadId: sessionId \|\| resolvedPrimaryId\}/);
  assert.equal((source.match(/stripTasks\(\{/g) ?? []).length, (source.match(/owner: \{kind: '/g) ?? []).length,
    'every stripTasks call on the chat screen names its owner');
});

const view = {prompt: 'Redesign the settings page.\nKeep the current colours.', blocks: [
  {kind: 'thinking', id: 'b1', title: 'Reading the settings components', detail: 'Reading the settings components\nThree files hold the layout.', status: 'done'},
  {kind: 'command', id: 'b2', title: 'Bash npm test', detail: '$ npm test\nTests: 42 passed', status: 'done'},
  {kind: 'steer', id: 's1', text: 'Also add a dark-mode toggle', atMs: NOW - 60_000},
  {kind: 'file', id: 'b3', title: 'Edit src/settings/Theme.tsx', detail: 'src/settings/Theme.tsx', status: 'done'},
  {kind: 'result', id: 'b4', title: 'Adding the toggle', detail: 'Adding the toggle to the header', status: 'running'},
]};
const sheetProps = (overrides = {}) => ({task: strip[1], view, language: 'zh', now: NOW, hostHeight: 800, bottomInset: 0, onSteer: async () => {}, onStop: async () => {},
  onClose: noop, ...overrides});
const sheetBlocks = tree => {
  const list = byId(tree, 'task-sheet-blocks');
  return [list.props.children].flat(3).filter(Boolean).filter(node => typeof node === 'object');
};

test('the run sheet is a block record, not a chat: the prompt on top, the blocks in order, the steer block across the middle', () => {
  const tree = render(TaskRunSheet, sheetProps(), true);
  assert.equal(byId(tree, 'task-sheet').props.style[1].height, 680, '85 % of the host');
  assert.match(textOf(byId(tree, 'task-sheet-who')), /Mac mini · Opus 5\.5/);
  assert.match(textOf(byId(tree, 'task-sheet-status')), /运行中 2分/);
  const blocks = sheetBlocks(tree);
  assert.equal(blocks[0].type, PromptBlock, 'the prompt block comes first');
  assert.deepEqual(blocks.slice(1).map(node => node.type === SteerBlockView ? `steer:${node.props.block.id}` : node.props.block.id), ['b1', 'b2', 'steer:s1', 'b3', 'b4'],
    'the steer sits between the work before and after it');
  const prompt = expand(blocks[0]);
  assert.match(textOf(prompt), /^任务指令Redesign the settings page/);
  const steer = expand(blocks[3]);
  assert.match(textOf(steer), /↳ 中途补充指令.*Also add a dark-mode toggle/);
  assert.equal(steer.props.style.borderStyle, 'dashed');
  assert.equal(steer.props.style.borderLeftWidth, 4);
  // Nothing in the record is a chat bubble.
  const everything = expand(tree);
  assert.equal([...walk(everything)].some(n => /Bubble/.test(String(n.type))), false);
});

test('history blocks are one compact line that opens on a tap; the live block stays open with a pulsing cursor', () => {
  let tree = render(TaskRunSheet, sheetProps(), true);
  let blocks = sheetBlocks(tree);
  const command = blocks.find(node => node.props.block?.id === 'b2');
  const live = blocks.find(node => node.props.block?.id === 'b4');
  assert.equal(command.props.expanded, false);
  assert.deepEqual([live.props.live, live.props.expanded], [true, true]);
  const liveTree = render(WorkBlockView, live.props);
  assert.ok(byId(liveTree, 'run-block-detail-b4'));
  assert.ok([...walk(liveTree)].some(n => typeof n.type === 'function' && n.type.name === 'PulseCursor'));
  assert.equal(byId(render(WorkBlockView, command.props), 'run-block-detail-b2'), undefined);
  // A state setter writes to the component rendered last (the harness's slots), so render the sheet again first.
  sheetBlocks(render(TaskRunSheet, sheetProps())).find(node => node.props.block?.id === 'b2').props.onToggle();
  tree = render(TaskRunSheet, sheetProps());
  blocks = sheetBlocks(tree);
  const opened = blocks.find(node => node.props.block?.id === 'b2');
  assert.equal(opened.props.expanded, true);
  assert.match(textOf(byId(render(WorkBlockView, opened.props), 'run-block-detail-b2')), /Tests: 42 passed/);
  sheetBlocks(render(TaskRunSheet, sheetProps())).find(node => node.props.block?.id === 'b2').props.onToggle();
  assert.equal(sheetBlocks(render(TaskRunSheet, sheetProps())).find(node => node.props.block?.id === 'b2').props.expanded, false);
});

test('the steer box sends the instruction, clears itself, and puts it back with a note when it is refused; Stop shows while running', async () => {
  const sent = [];
  let tree = render(TaskRunSheet, sheetProps({onSteer: async text => { sent.push(text); }}), true);
  assert.ok(byId(tree, 'task-stop'));
  assert.equal(byId(tree, 'task-steer-send').props.disabled, true);
  byId(tree, 'task-steer-input').props.onChangeText('  Use the staging DB ');
  tree = render(TaskRunSheet, sheetProps({onSteer: async text => { sent.push(text); }}));
  byId(tree, 'task-steer-send').props.onPress();
  await flush();
  tree = render(TaskRunSheet, sheetProps({onSteer: async text => { sent.push(text); }}));
  assert.deepEqual(sent, ['Use the staging DB']);
  assert.equal(byId(tree, 'task-steer-input').props.value, '');
  // Refused (the computer's run is mid-turn): the text comes back with a quiet note.
  const refusing = sheetProps({onSteer: async () => { throw Object.assign(new Error('busy'), {code: 'DELEGATE_BUSY'}); }});
  tree = render(TaskRunSheet, refusing, true);
  byId(tree, 'task-steer-input').props.onChangeText('Another');
  tree = render(TaskRunSheet, refusing);
  byId(tree, 'task-steer-send').props.onPress();
  await flush();
  tree = render(TaskRunSheet, refusing);
  assert.equal(byId(tree, 'task-steer-input').props.value, 'Another');
  assert.match(textOf(byId(tree, 'task-sheet-notice')), /这一轮结束后/);
  // A finished Task has no Stop.
  assert.equal(byId(render(TaskRunSheet, sheetProps({task: strip[2]}), true), 'task-stop'), undefined);
});

test('the scrim and the Close button both put the sheet away', () => {
  const closed = [];
  const tree = render(TaskRunSheet, sheetProps({onClose: () => closed.push(1)}), true);
  byId(tree, 'task-sheet-scrim').props.onPress();
  assert.equal(byId(tree, 'task-sheet-close').type, 'RoundButton');
  byId(tree, 'task-sheet-close').props.onPress();
  assert.equal(closed.length, 2);
});

test('the chat screen mounts the strip above the conversation and the original sidebar with Projects in the Tasks\' place', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(source, /<ChatSidebar\b/);
  assert.doesNotMatch(source, /WorkspaceSidebar/);
  assert.match(source, /projects=\{\{list: projectsState\.projects, supported: projectsState\.supported/);
  assert.match(source, /openProject: project =>/);
  assert.match(source, /createProject: draft => projectsStore\(\)\.create\(draft\)/);
  assert.match(source, /openScreens: \(\) => \{ setLayer\(null\); host\.navigate\('\/workspaces'\); \}/);
  assert.equal(existsSync(new URL('./WorkspaceSidebar.tsx', import.meta.url)), false, 'the reworked sidebar is gone');
  assert.match(source, /<TopTaskStrip language=\{language\} top=\{headerBottom\} tasks=\{stripList\}/);
  assert.match(source, /const contentTop = headerBottom \+ \(stripShown \? TOP_STRIP_HEIGHT : 0\);/);
  assert.match(source, /<TaskRunSheet task=\{sheetTask\}/);
  // A Bot's page is named after the Bot, in words only; only TAKU's title row draws a face (Taku's).
  assert.match(source, /isMainChat \? chatTitle : activeProject \? activeProject\.name/);
  assert.match(source, /\{isMainChat && !live\.active\s*\? <View testID="chat-title"[^]*?<TakuHeaderFace[^]*?: <Text testID="chat-title"/);
  assert.doesNotMatch(source, /(?<!Taku)BotAvatar/, 'no Bot face in a Bot\'s title row');
  void BotRow;
});

test('Bots list: pinned first, then each group by real last activity (live conversation included); the row time shows that activity', () => {
  const rows = parseProjectList({projects: [
    {id: 'old', name: 'Old', icon: 'book', conversationId: 'conv-old', archived: false, runningTaskCount: 0, createdAtMs: NOW - 9e6, updatedAtMs: NOW - 9e6,
      lastActivityAtMs: NOW - 8e6},
    {id: 'chatty', name: 'Chatty', icon: 'code', conversationId: 'conv-chatty', archived: false, runningTaskCount: 0, createdAtMs: NOW - 9e6,
      updatedAtMs: NOW - 9e6, lastActivityAtMs: NOW - 5e6},
    {id: 'pinA', name: 'Pinned A', icon: 'rocket', conversationId: 'conv-pina', archived: false, runningTaskCount: 0, createdAtMs: NOW - 9e6,
      updatedAtMs: NOW - 9e6, lastActivityAtMs: NOW - 7e6, pinned: true, pinnedAtMs: NOW - 1e6},
    {id: 'pinB', name: 'Pinned B', icon: 'chart', conversationId: 'conv-pinb', archived: false, runningTaskCount: 0, createdAtMs: NOW - 9e6,
      updatedAtMs: NOW - 9e6, lastActivityAtMs: NOW - 6e6, pinned: true, pinnedAtMs: NOW - 2e6},
  ]});
  // The phone sees "Old" active just now: it overtakes "Chatty" within the unpinned group, never the pinned ones.
  const live = [...threads, {id: 'conv-old', title: 'Old', preview: 'hi', updatedAt: NOW - 60_000, activityAt: NOW - 60_000}];
  const tree = sidebar({threads: live, projects: {list: rows}});
  assert.deepEqual(list(tree).props.data.map(entry => entry.id), ['pinB', 'pinA', 'old', 'chatty']);
  const pinned = drawRow(tree, list(tree).props.data[0]);
  assert.ok(byId(pinned, 'bot-pinned-pinB'), 'a pinned Bot carries the small pin mark');
  assert.match(pinned.props.accessibilityLabel, /Pinned B, 已置顶/);
  const old = drawRow(tree, list(tree).props.data[2]);
  assert.equal(byId(old, 'bot-pinned-old'), undefined, 'no pin mark on an unpinned Bot');
  const minutes = new Date(NOW - 60_000);
  assert.match(textOf(old), new RegExp(`${minutes.getHours()}:${String(minutes.getMinutes()).padStart(2, '0')}`), 'the time is the live activity');
});

test('Bots list swipe: rows slide only with both actions; the drag is the row\'s alone; Pin and Archive (confirmed) reach the host', async () => {
  const RN = await import('react-native');
  const alerts = [];
  RN.Alert.alert = (...args) => alerts.push(args);
  const log = [];
  const plain = sidebar({}, true, log);
  assert.notEqual(list(plain).props.renderItem({item: list(plain).props.data[0]}).type, SwipeableBotRow, 'no actions, no swipe');
  const actions = {...sidebarActions(log), togglePinProject: project => log.push(['pin', project.id]), archiveProject: project => log.push(['archive', project.id])};
  const tree = sidebar({actions}, true, log);
  assert.equal(list(tree).props.scrollEnabled, true, 'the list scrolls while no row is dragged');
  assert.equal(typeof list(tree).props.onScrollBeginDrag, 'function', 'a vertical scroll closes the open row');
  const item = list(tree).props.renderItem({item: list(tree).props.data[0]});
  assert.equal(item.type, SwipeableBotRow);
  assert.equal(item.props.open, false);
  const row = render(SwipeableBotRow, item.props, true);
  assert.equal(row.props.testID, 'bot-swipe-shop');
  // The responder's contract: only a clearly sideways leftward move takes a closed row, and once taken it is never
  // handed back (no scroll, drawer or other ancestor can take the gesture over) and the native list is blocked.
  const config = RN.PanResponder.created.at(-1);
  assert.equal(config.onMoveShouldSetPanResponder({}, {dx: -24, dy: 3}), true, 'leftward: the row');
  assert.equal(config.onMoveShouldSetPanResponder({}, {dx: 24, dy: 3}), false, 'rightward on a closed row: not the row');
  assert.equal(config.onMoveShouldSetPanResponder({}, {dx: -12, dy: 30}), false, 'vertical: the list scrolls');
  assert.equal(config.onMoveShouldSetPanResponder({}, {dx: -4, dy: 0}), false, 'within the slop: still a tap');
  assert.equal(config.onPanResponderTerminationRequest(), false);
  assert.equal(config.onShouldBlockNativeResponder(), true);
  const actionsView = byId(row, 'bot-actions-shop');
  assert.equal(actionsView.props.pointerEvents, 'none', 'closed: the buttons take no touches');
  const pin = byId(row, 'bot-action-pin-shop'), archive = byId(row, 'bot-action-archive-shop');
  assert.equal(pin.props.label, '置顶');
  assert.equal(render(pin.type, pin.props).props.accessibilityLabel, '置顶', 'the button speaks its action');
  assert.equal(archive.props.label, '归档');
  const frame = render(row.props.children[0].props.children.type, row.props.children[0].props.children.props);
  assert.deepEqual(frame.props.accessibilityActions.map(action => action.label), ['置顶', '归档'], 'screen readers get both actions');
  pin.props.onPress();
  assert.deepEqual(log.at(-1), ['pin', 'shop']);
  item.props.onTogglePin();
  assert.deepEqual(log.at(-1), ['pin', 'shop'], 'the list closes the row and hands the Bot over');
  item.props.onArchive();
  assert.equal(alerts.length, 1, 'archiving asks first');
  assert.deepEqual([alerts[0][0], alerts[0][1]], ['归档这个 Bot？', '它会从 Bots 列表中移除，对话与记忆都会保留。']);
  assert.ok(!log.some(entry => entry[0] === 'archive'), 'nothing is archived before the owner confirms');
  alerts[0][2].find(button => button.style === 'destructive').onPress();
  assert.deepEqual(log.at(-1), ['archive', 'shop']);
  item.props.onPress();
  assert.deepEqual(log.at(-1), ['project', 'shop'], 'with no row open a tap opens the Bot');
});

import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

// Host-side render harness matching Workspace.test.mjs: React, React Native and SVG build a plain element tree.
const runtime = {slots: [], index: 0};
globalThis[Symbol.for('taku.bot-settings-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.bot-settings-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const stub = names => moduleUrl(names.map(name => `export const ${name} = '${name}';`).join('\n'));

const mocks = new Map([
  ['react', moduleUrl(`
    export const Fragment = 'Fragment';
    export const createElement = (type, props, ...children) => ({type, props: {...props, ...(children.length ? {children: children.length === 1 ? children[0] : children} : {})}});
    export const memo = component => component;
    export const useEffectEvent = callback => callback;
    export const useEffect = () => {}, useRef = value => ({current: value}), useMemo = build => build(), useCallback = fn => fn;
    export const useReducer = (_reducer, initial) => [initial, () => {}];
    export const useState = initial => {
      const slots = runtime.slots;
      const slot = runtime.index++;
      if (!(slot in slots)) slots[slot] = typeof initial === 'function' ? initial() : initial;
      return [slots[slot], next => { slots[slot] = typeof next === 'function' ? next(slots[slot]) : next; }];
    };
    export const useSyncExternalStore = (_subscribe, snapshot) => snapshot();
    export default {createElement, Fragment};
  `)],
  ['react-native', moduleUrl(`
    export const View = 'View', Text = 'Text', Pressable = 'Pressable', FlatList = 'FlatList', TextInput = 'TextInput', ScrollView = 'ScrollView';
    export const StyleSheet = {create: value => value, hairlineWidth: 1, absoluteFill: {}};
    class Value { constructor(v) { this.v = v; } setValue(v) { this.v = v; } interpolate() { return 0; } }
    const run = {start() {}, stop() {}};
    export const Animated = {Value, View: 'Animated.View', timing: () => run, loop: () => run, sequence: () => run};
    export const Easing = {bezier: () => t => t, inOut: f => f, sin: t => t};
    export const BackHandler = {addEventListener: () => ({remove() {}})};
    export const PanResponder = {create: config => ({config, panHandlers: {}})};
    export const Alert = {alert() {}};
    export const Keyboard = {dismiss() {}};
    export const Platform = {OS: 'android', select: v => v.android ?? v.default};
  `)],
  ['react-native-svg', moduleUrl(`export default 'Svg'; export const Path = 'Path', Circle = 'Circle', Rect = 'Rect', Defs = 'Defs', LinearGradient = 'LinearGradient', Stop = 'Stop';`)],
  ['./ChatSurfaces', stub(['GlassRim'])],
  ['./ChatOverlays', stub(['RoundButton'])],
  ['./TaskCapabilityRegion', stub(['TaskCapabilityRegion'])],
  ['./DelegationCard', stub(['PulseDot', 'OutcomeGlyph'])],
  ['./ChromeIcon', stub(['ChromeIcon'])],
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

const {BotInfoGlyph, BotSettingsSheet} = await import('./BotSettingsSheet.tsx');
const {parseProject, stripTasks} = await import('../model/projects.ts');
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
const mounts = new Map();
const render = (component, props, fresh = false) => {
  if (fresh) mounts.clear();
  if (!mounts.has(component)) mounts.set(component, []);
  runtime.slots = mounts.get(component);
  runtime.index = 0;
  return component(props);
};
const expand = (node, depth = 0) => {
  if (node == null || typeof node !== 'object' || depth > 12) return node;
  if (Array.isArray(node)) return node.map(child => expand(child, depth));
  if (typeof node.type === 'function') return expand(render(node.type, node.props), depth + 1);
  return {...node, props: {...node.props, children: expand(node.props?.children, depth)}};
};
const flush = () => new Promise(resolve => setImmediate(resolve));

const NOW = 1_765_000_000_000;
const sampleProject = () => parseProject({
  id: 'proj_0123456789abcdef',
  name: 'TomorrowSee',
  icon: 'code',
  conversationId: '11111111-1111-1111-1111-111111111111',
  defaultNodeId: 'mac-mini',
  defaultCwd: '/Users/haipro/workspace/tomorrowsee',
  systemPrompt: '盯着发布与报错，汇报保持简短。',
  archived: false,
  runningTaskCount: 1,
  pulse: {enabled: false, intervalMinutes: 60, quietHours: '01:30-08:30'},
  triggers: [{id: 'trg_a1b2c3d4', enabled: true, source: 'lark', keywords: ['发布'], cooldownSeconds: 60, respectQuietHours: true}],
  bufferedEventCount: 2,
  createdAtMs: NOW - 86_400_000,
  updatedAtMs: NOW - 60_000,
});

const roster = computerRoster([
  parseDelegation({taskId: 'dg_00000001abcdef', title: 'Build iOS', nodeId: 'mac-mini', nodeLabel: 'Mac mini', status: 'running', startedAtMs: NOW - 30_000}),
]);

const tasks = stripTasks({
  project: [
    {id: 'dg_00000001abcdef', kind: 'delegate', title: 'Build iOS', prompt: 'Build release', status: 'running', nodeId: 'mac-mini', startedAtMs: NOW - 30_000, updatedAtMs: NOW},
    {id: 'local-turn-1', kind: 'local', title: '普通聊天', prompt: '你好', status: 'completed', startedAtMs: NOW - 10_000, updatedAtMs: NOW - 5_000},
  ],
  roster,
}, NOW, 'all');

test('BotInfoGlyph draws the info circle icon and shows a running dot only while work is active', () => {
  const idle = render(BotInfoGlyph, {running: false}, true);
  assert.ok(byId(idle, 'bot-info-glyph'));
  assert.equal(byId(idle, 'bot-info-running-dot'), undefined);
  const active = render(BotInfoGlyph, {running: true}, true);
  assert.ok(byId(active, 'bot-info-running-dot'));
});

test('BotSettingsSheet renders all 5 sections, enables Save only when dirty, and saves validated payload', async () => {
  const saved = [];
  const opened = [];
  const project = sampleProject();
  const props = {
    project, computers: roster, tasks, language: 'zh', now: NOW, hostHeight: 900, bottomInset: 20,
    onSave: async draft => { saved.push(draft); return project; },
    onOpenTask: task => { opened.push(task.id); },
    onClose: () => {},
  };

  let tree = expand(render(BotSettingsSheet, props, true));
  assert.ok(byId(tree, 'bot-settings-section-identity'));
  assert.ok(byId(tree, 'bot-settings-section-environment'));
  assert.ok(byId(tree, 'bot-settings-section-pulse'));
  assert.ok(byId(tree, 'bot-settings-section-triggers'));
  assert.ok(byId(tree, 'bot-settings-section-tasks'));
  assert.equal(byId(tree, 'bot-settings-save').props.disabled, true, 'Save is disabled before edits');
  assert.match(textOf(byId(tree, 'bot-settings-buffered')), /2 条事件/);
  assert.match(textOf(byId(tree, 'bot-settings-tasks-count')), /1 个运行中 · 共 1 个/);

  // Tapping an embedded task opens TaskRunSheet via onOpenTask.
  byId(tree, 'all-task-dg_00000001abcdef').props.onPress();
  assert.deepEqual(opened, ['dg_00000001abcdef']);

  // Edit look, pulse toggle, interval, and quiet hours.
  byId(tree, 'bot-settings-look-rocket').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.equal(byId(tree, 'bot-settings-save').props.disabled, false, 'Save highlights once dirty');
  byId(tree, 'bot-settings-pulse-toggle').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-interval-30').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-quiet-23:00-08:00').props.onPress();
  tree = expand(render(BotSettingsSheet, props));

  // Invalid path shows inline error and blocks add/save.
  byId(tree, 'bot-settings-path-input').props.onChangeText('relative/dir');
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-path-add').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.match(textOf(byId(tree, 'bot-settings-error')), /绝对路径/);
  byId(tree, 'bot-settings-save').props.onPress();
  await flush();
  tree = expand(render(BotSettingsSheet, props));
  assert.equal(saved.length, 0);

  // Add a second valid path and save succeeds with both paths.
  byId(tree, 'bot-settings-path-input').props.onChangeText('/Users/haipro/workspace/tomorrowsee-api');
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-path-add').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.ok(byId(tree, 'bot-settings-path-row-0'));
  assert.ok(byId(tree, 'bot-settings-path-row-1'));
  assert.match(textOf(byId(tree, 'bot-settings-path-primary')), /主目录/);
  assert.match(textOf(byId(tree, 'bot-settings-paths-hint')), /仅作为默认工作目录指引，不限制 Bot 访问其他目录/);
  byId(tree, 'bot-settings-save').props.onPress();
  await flush();
  assert.equal(saved.length, 1);
  assert.equal(saved[0].icon, 'rocket');
  assert.deepEqual(saved[0].pulse, {enabled: true, intervalMinutes: 30, quietHours: '23:00-08:00'});
  assert.equal(saved[0].defaultCwd, '/Users/haipro/workspace/tomorrowsee');
  assert.deepEqual(saved[0].paths, ['/Users/haipro/workspace/tomorrowsee', '/Users/haipro/workspace/tomorrowsee-api']);
});

test('BotSettingsSheet supports multi-path add, delete, primary promotion, and clearing all paths', async () => {
  const saved = [];
  const project = parseProject({
    id: 'proj_0123456789abcdef',
    name: 'Fullstack',
    icon: 'code',
    conversationId: '11111111-1111-1111-1111-111111111111',
    paths: ['/Users/haipro/web', '/Users/haipro/api'],
    archived: false,
    runningTaskCount: 0,
    createdAtMs: NOW - 86_400_000,
    updatedAtMs: NOW - 60_000,
  });
  const props = {
    project, computers: roster, tasks: [], language: 'en', now: NOW, hostHeight: 900, bottomInset: 20,
    onSave: async draft => { saved.push(draft); return {...project, paths: [...draft.paths], defaultCwd: draft.paths[0]}; },
    onOpenTask: () => {}, onClose: () => {},
  };

  let tree = expand(render(BotSettingsSheet, props, true));
  assert.match(textOf(byId(tree, 'bot-settings-path-primary')), /Primary/);
  assert.match(textOf(byId(tree, 'bot-settings-paths-hint')), /default working directory guidance/);

  // Adding a duplicate is silently deduped; adding a new third path appends it.
  byId(tree, 'bot-settings-path-input').props.onChangeText('/Users/haipro/web');
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-path-add').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.equal(byId(tree, 'bot-settings-path-row-2'), undefined);

  byId(tree, 'bot-settings-path-input').props.onChangeText('/Users/haipro/ios');
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-path-add').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.ok(byId(tree, 'bot-settings-path-row-2'));

  // Deleting the first (primary) path promotes the second path to primary.
  byId(tree, 'bot-settings-path-delete-0').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-save').props.onPress();
  await flush();
  assert.equal(saved.length, 1);
  assert.deepEqual(saved[0].paths, ['/Users/haipro/api', '/Users/haipro/ios']);
  assert.equal(saved[0].defaultCwd, '/Users/haipro/api');

  // Clearing all paths saves an empty list and empty defaultCwd.
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-paths-clear').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.equal(byId(tree, 'bot-settings-paths-list'), undefined);
  byId(tree, 'bot-settings-save').props.onPress();
  await flush();
  assert.equal(saved.length, 2);
  assert.deepEqual(saved[1].paths, []);
  assert.equal(saved[1].defaultCwd, '');
});

test('BotSettingsSheet edits watched GitHub repositories: owner/repo only, deduped, saved, a pending entry included', async () => {
  const saved = [];
  const project = parseProject({
    id: 'proj_0123456789abcdef', name: 'HaiPro', icon: 'code', conversationId: '11111111-1111-1111-1111-111111111111',
    githubRepos: ['programmerguys/haipro-os'], archived: false, runningTaskCount: 0, createdAtMs: NOW - 86_400_000, updatedAtMs: NOW - 60_000,
  });
  const props = {
    project, computers: roster, tasks: [], language: 'zh', now: NOW, hostHeight: 900, bottomInset: 20,
    onSave: async draft => { saved.push(draft); return {...project, githubRepos: [...draft.githubRepos]}; },
    onOpenTask: () => {}, onClose: () => {},
  };
  let tree = expand(render(BotSettingsSheet, props, true));
  assert.match(textOf(byId(tree, 'bot-settings-github')), /GitHub 监听仓库 · 1/);
  assert.doesNotMatch(textOf(byId(tree, 'bot-settings-github')), /\/\d/, 'no cap shown: a plain count');
  assert.match(textOf(byId(tree, 'bot-settings-github-hint')), /无需 Mac 开机/);
  assert.equal(byId(tree, 'bot-settings-save').props.disabled, true);

  // Malformed names are refused with a hint; a case-only duplicate is dropped quietly.
  byId(tree, 'bot-settings-github-input').props.onChangeText('not a repo');
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-github-add').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.match(textOf(byId(tree, 'bot-settings-error')), /owner\/repo 格式/);
  byId(tree, 'bot-settings-github-input').props.onChangeText('ProgrammerGuys/HaiPro-OS');
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-github-add').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.equal(byId(tree, 'bot-settings-github-row-1'), undefined);

  byId(tree, 'bot-settings-github-input').props.onChangeText('Taku-OS/taku-os');
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-github-add').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.match(textOf(byId(tree, 'bot-settings-github-row-1')), /Taku-OS\/taku-os/);

  // No cap on how many repositories: past twenty the add button stays enabled and every one is kept.
  for (let i = 0; i < 22; i++) {
    byId(tree, 'bot-settings-github-input').props.onChangeText(`owner/many-${i}`);
    tree = expand(render(BotSettingsSheet, props));
    assert.notEqual(byId(tree, 'bot-settings-github-add').props.disabled, true);
    byId(tree, 'bot-settings-github-add').props.onPress();
    tree = expand(render(BotSettingsSheet, props));
  }
  assert.match(textOf(byId(tree, 'bot-settings-github')), /GitHub 监听仓库 · 24/);
  assert.match(textOf(byId(tree, 'bot-settings-github-row-23')), /owner\/many-21/);
  for (let i = 23; i >= 2; i--) {
    byId(tree, `bot-settings-github-delete-${i}`).props.onPress();
    tree = expand(render(BotSettingsSheet, props));
  }

  // A name still in the input is saved with the rest.
  byId(tree, 'bot-settings-github-input').props.onChangeText(' programmerguys/renma ');
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-save').props.onPress();
  await flush();
  assert.deepEqual(saved[0].githubRepos, ['programmerguys/haipro-os', 'Taku-OS/taku-os', 'programmerguys/renma']);

  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-github-delete-0').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-save').props.onPress();
  await flush();
  assert.deepEqual(saved[1].githubRepos, ['Taku-OS/taku-os', 'programmerguys/renma']);
});

test('BotSettingsSheet supports adding, toggling, and deleting event trigger rules', () => {
  const project = sampleProject();
  const props = {
    project, computers: roster, tasks: [], language: 'en', now: NOW, hostHeight: 900, bottomInset: 20,
    onSave: async () => project, onOpenTask: () => {}, onClose: () => {},
  };

  let tree = expand(render(BotSettingsSheet, props, true));
  assert.ok(byId(tree, 'bot-settings-trigger-row-0'));
  assert.equal(byId(tree, 'bot-settings-trigger-editor'), undefined);

  // Open new trigger editor: default source is lark, so appPackage input is shown.
  byId(tree, 'bot-settings-trigger-add').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.ok(byId(tree, 'bot-settings-trigger-editor'));
  assert.ok(byId(tree, 'bot-settings-trigger-package'), 'appPackage shown for lark');

  // Switch source to github: appPackage input hides.
  byId(tree, 'bot-settings-trigger-source-github').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.equal(byId(tree, 'bot-settings-trigger-package'), undefined, 'appPackage hidden for github');

  byId(tree, 'bot-settings-trigger-keywords').props.onChangeText('PR, CI');
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-trigger-cooldown-300').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-trigger-save').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.equal(byId(tree, 'bot-settings-trigger-editor'), undefined);
  assert.ok(byId(tree, 'bot-settings-trigger-row-1'), 'second trigger rule added');

  // Delete the first rule.
  byId(tree, 'bot-settings-trigger-delete-0').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  assert.equal(byId(tree, 'bot-settings-trigger-row-1'), undefined);
});

test('BotSettingsSheet shows each rule and each Source chip with its event source icon', () => {
  const base = sampleProject();
  const project = {...base, triggers: [
    ...base.triggers,
    {id: 'trg_wx', enabled: true, source: 'notification', appPackage: 'com.tencent.wework', keywords: [], cooldownSeconds: 60, respectQuietHours: true},
  ]};
  const props = {
    project, computers: roster, tasks: [], language: 'zh', now: NOW, hostHeight: 900, bottomInset: 20,
    onSave: async () => project, onOpenTask: () => {}, onClose: () => {},
  };
  let tree = expand(render(BotSettingsSheet, props, true));
  const badge = byId(tree, 'bot-settings-trigger-source-badge-0');
  assert.ok(byId(badge, 'event-source-icon-lark'), 'the Lark rule shows the Lark tile');
  assert.equal(textOf(badge), '飞书', 'the label stays next to the icon');
  // A notification rule pinned to an app shows that app.
  assert.ok(byId(byId(tree, 'bot-settings-trigger-source-badge-1'), 'event-source-icon-wecom'));

  byId(tree, 'bot-settings-trigger-add').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  for (const source of ['lark', 'wechat', 'notification', 'github', 'webhook', 'calendar', 'delegate', 'custom']) {
    assert.ok(byId(byId(tree, `bot-settings-trigger-source-${source}`), `event-source-icon-${source}`), source);
  }
  // The selected notification chip follows the package being typed.
  byId(tree, 'bot-settings-trigger-source-notification').props.onPress();
  tree = expand(render(BotSettingsSheet, props));
  byId(tree, 'bot-settings-trigger-package').props.onChangeText('com.Slack');
  tree = expand(render(BotSettingsSheet, props));
  assert.ok(byId(byId(tree, 'bot-settings-trigger-source-notification'), 'event-source-icon-slack'));
});

test('BotSettingsSheet renders Documents & Artifacts section with empty state and openable rows', () => {
  const opened = [];
  const emptyTree = expand(render(BotSettingsSheet, {
    project: sampleProject(), computers: roster, tasks: [], artifacts: [],
    language: 'zh', now: NOW, hostHeight: 900, bottomInset: 20,
    onSave: async () => {}, onOpenTask: () => {}, onOpenArtifact: a => opened.push(a.artifactId), onClose: () => {},
  }, true));
  assert.ok(byId(emptyTree, 'bot-settings-artifacts-section'));
  assert.match(textOf(byId(emptyTree, 'bot-settings-artifacts-empty')), /暂无交付物文档/);

  const populatedTree = expand(render(BotSettingsSheet, {
    project: sampleProject(), computers: roster, tasks: [],
    artifacts: [{
      artifactId: 'art_bot_1',
      title: '发布检查清单',
      summary: '包含 6 项构建与回归验证步骤。',
      path: '/data/local/agentos/artifacts/files/art_bot_1.md',
      mimeType: 'text/markdown',
      sizeBytes: 2048,
    }],
    language: 'zh', now: NOW, hostHeight: 900, bottomInset: 20,
    onSave: async () => {}, onOpenTask: () => {}, onOpenArtifact: a => opened.push(a.artifactId), onClose: () => {},
  }, true));
  const row = byId(populatedTree, 'bot-settings-artifacts-row-art_bot_1');
  assert.ok(row, 'bot artifact row rendered');
  assert.match(textOf(row), /发布检查清单/);
  row.props.onPress();
  assert.deepEqual(opened, ['art_bot_1']);
});

test('AgentChatScreen wires uniform BotInfoGlyph for both Bot pages and Single Chat', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(source, /const isBotPage = !isMainChat && !!activeProject;/);
  assert.match(source, /testID="open-bot-settings"[\s\S]*?<BotInfoGlyph running=\{stripShown\}\/>/);
  assert.match(source, /testID="open-all-tasks"[\s\S]*?<BotInfoGlyph running=\{stripShown\}\/>/);
  assert.doesNotMatch(source, /<TaskListGlyph/);
  assert.match(source, /botSettingsOpen && activeProject && !sheetTask && <BotSettingsSheet/);
});

test('BotSettingsSheet: "Pin this Bot" writes pinned at once, outside the draft (Save stays idle), and says so when refused', async () => {
  const calls = [];
  let refuse = false;
  const project = sampleProject();
  assert.equal(project.pinned, false, 'an older summary without pinned parses as unpinned');
  const props = {
    project, computers: roster, tasks, language: 'zh', now: NOW, hostHeight: 900, bottomInset: 20,
    onSave: async () => project, onOpenTask: () => {}, onClose: () => {},
    onSetPinned: async pinned => { calls.push(pinned); if (refuse) throw Object.assign(new Error('x'), {code: 'UNSUPPORTED_PARAMETER'}); },
  };
  let tree = expand(render(BotSettingsSheet, props, true));
  const row = byId(tree, 'bot-settings-pin-row');
  assert.ok(row, 'the pin row sits in Identity & Look');
  assert.match(textOf(row), /置顶此 Bot.*置顶的 Bot 会固定显示在列表最上方。/);
  const toggle = byId(tree, 'bot-settings-pin-toggle');
  assert.equal(toggle.props.accessibilityState.checked, false);
  assert.equal(toggle.props.accessibilityRole, 'switch');
  toggle.props.onPress();
  await flush();
  assert.deepEqual(calls, [true], 'it pins at once');
  tree = expand(render(BotSettingsSheet, props));
  assert.equal(byId(tree, 'bot-settings-save').props.disabled, true, 'pinning is not an unsaved edit');
  // The list's project now says pinned: the switch follows it.
  tree = expand(render(BotSettingsSheet, {...props, project: {...project, pinned: true, pinnedAtMs: NOW}}));
  assert.equal(byId(tree, 'bot-settings-pin-toggle').props.accessibilityState.checked, true);
  refuse = true;
  byId(tree, 'bot-settings-pin-toggle').props.onPress();
  await flush();
  assert.deepEqual(calls, [true, false]);
  tree = expand(render(BotSettingsSheet, {...props, project: {...project, pinned: true, pinnedAtMs: NOW}}));
  assert.match(textOf(byId(tree, 'bot-settings-error')), /置顶状态没有改成功/);
  // A host without the pin shows no row.
  tree = expand(render(BotSettingsSheet, {...props, onSetPinned: undefined}, true));
  assert.equal(byId(tree, 'bot-settings-pin-row'), undefined);
});

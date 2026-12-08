import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

// A host without a native renderer: React, React Native and SVG are stubs that build a plain element tree, so the
// card's text, marks and press handlers can be read and invoked directly. The gateway is a stub too.
const runtime = {calls: []};
globalThis[Symbol.for('taku.standalone-delegation-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.standalone-delegation-test')];";
const moduleUrl = source => `data:text/javascript,${encodeURIComponent(`${access}\n${source}`)}`;
const mocks = new Map([
  ['react', moduleUrl(`
    export const Fragment = 'Fragment';
    export const createElement = (type, props, ...children) => ({type, props: {...props, ...(children.length ? {children: children.length === 1 ? children[0] : children} : {})}});
    export const memo = component => component;
    export const useEffect = () => {}, useRef = value => ({current: value}), useMemo = build => build();
    export const useState = initial => [typeof initial === 'function' ? initial() : initial, () => {}];
    export const useReducer = (reducer, initial) => [initial, () => {}];
    export const useSyncExternalStore = (_subscribe, snapshot) => snapshot();
    export const createContext = value => ({value});
    export const useContext = context => runtime.context ?? context.value;
    export default {createElement, Fragment};
  `)],
  ['react-native', moduleUrl(`
    export const View = 'View', Text = 'Text', Pressable = 'Pressable';
    export const StyleSheet = {create: value => value, hairlineWidth: 1, absoluteFill: {}};
    class Value { constructor(v) { this.v = v; } setValue(v) { this.v = v; } }
    export const Animated = {View: 'Animated.View', Value, loop: () => ({start() {}, stop() {}}), sequence: () => ({}), timing: () => ({})};
    export const Easing = {inOut: f => f, sin: x => x};
    export const AppState = {currentState: 'active', addEventListener: () => ({remove() {}})};
    export const AccessibilityInfo = {isReduceMotionEnabled: async () => false, addEventListener: () => ({remove() {}})};
    export const Platform = {OS: 'android', select: v => v.android ?? v.default};
  `)],
  ['react-native-svg', moduleUrl(`
    export default 'Svg';
    export const Path = 'Path', Circle = 'Circle', Rect = 'Rect';
  `)],
  ['../native/agent', moduleUrl(`export const callAgent = async (action, params) => { runtime.calls.push([action, params]); return {tasks: []}; };`)],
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

const {StandaloneDelegationCardView, StandaloneDelegationCard, StandaloneDelegationList, ProviderLogo, statusLine, brandColor} = await import('./StandaloneDelegationCard.tsx');
const {DelegationCards} = await import('./DelegationCard.tsx');
const {parseDelegation} = await import('../model/delegation.ts');
const {cardComputer, placeDelegations} = await import('../model/delegationTimeline.ts');
const {chatColors} = await import('./chatTheme.ts');

const T1 = 'dg_0123456789abcdef01234567';
const START = Date.UTC(2026, 11, 8, 9, 0);
const LONG = 'Redesign the settings page: group the toggles by topic, keep the current colours, make sure the page still passes the a11y checks, then open a PR against main with screenshots of both themes and a short summary of every change.';
const delegation = (overrides = {}) => parseDelegation({taskId: T1, title: 'Redesign settings', promptPreview: LONG, nodeId: 'mac-mini', nodeLabel: 'Mac mini',
  nodeIndex: 1, provider: 'claude', model: 'claude-opus-5-5', status: 'running', startedAtMs: START, ...overrides});

function* walk(node) {
  if (node == null || typeof node !== 'object') return;
  if (Array.isArray(node)) { for (const child of node) yield* walk(child); return; }
  yield node;
  yield* walk(node.props?.children);
}
const textOf = node => node == null || typeof node === 'boolean' ? '' : typeof node !== 'object' ? String(node)
  : Array.isArray(node) ? node.map(textOf).join('') : ['Text', 'Fragment', 'View', 'Pressable'].includes(node.type) ? textOf(node.props.children) : '';
const byId = (tree, id) => [...walk(tree)].find(n => n.props?.testID === id);
const ofType = (tree, type) => [...walk(tree)].filter(n => n.type === type);
/** Expands the card's own sub-components one level so their text and marks can be read. */
const expand = tree => {
  for (const node of walk(tree)) if (typeof node.type === 'function') node.props.children = node.type(node.props);
  return tree;
};
function view(d, {now = START + 84_000, language = 'en'} = {}) {
  const opened = [];
  const tree = expand(StandaloneDelegationCardView({delegation: d, computer: cardComputer(d, []), language, now, onOpen: x => opened.push(x)}));
  return {tree, opened, text: textOf(tree), time: textOf(byId(tree, 'standalone-time')), model: textOf(byId(tree, 'standalone-model'))};
}

test('each provider gets its own mark and a readable model name: Claude, Gemini, OpenAI, T3', () => {
  const rows = [
    [delegation(), 'claude', 'Claude Opus 5.5'],
    [delegation({provider: 'antigravity', model: 'gemini-4-neon'}), 'gemini', 'Gemini 4 Neon'],
    [delegation({provider: 'openai', model: 'gpt-6.2'}), 'openai', 'GPT-6.2'],
    [delegation({provider: 't3', model: ''}), 't3', 'T3'],
  ];
  for (const [d, brand, model] of rows) {
    const {tree, model: shown} = view(d);
    assert.equal(ofType(tree, ProviderLogo)[0].props.brand, brand);
    assert.equal(shown, model);
  }
  const marks = brand => [...walk(ProviderLogo({brand}))];
  assert.ok(marks('claude').some(n => n.type === 'Path' && n.props.fill === chatColors.markClaude), 'Claude: the warm starburst');
  assert.equal(marks('openai').filter(n => n.type === 'Circle').length, 6, 'OpenAI: six petals');
  assert.ok(marks('gemini').some(n => n.type === 'Path' && n.props.fill === chatColors.markGemini), 'Gemini: the four-point sparkle');
  assert.ok(marks('t3').some(n => n.type === 'Rect'), 'T3: the monogram tile');
  assert.equal(brandColor('openai'), chatColors.markCodex);
});

test('the computer: its glyph, its number and its name', () => {
  const {tree} = view(delegation());
  const tag = byId(tree, 'standalone-computer');
  assert.ok(tag);
  assert.equal(textOf(byId(tag, 'standalone-computer-number')), '1');
  assert.ok(textOf(tag).includes('Mac mini'));
  assert.equal(tag.props.accessibilityLabel, 'Computer 1, Mac mini');
  const air = view(delegation({nodeId: 'macbook-air', nodeLabel: 'MacBook Air', nodeIndex: 2}), {language: 'zh'});
  assert.ok(byId(air.tree, 'device-icon-laptop'), 'a laptop glyph');
  assert.equal(byId(air.tree, 'standalone-computer').props.accessibilityLabel, '2 号电脑 MacBook Air');
  const unnumbered = view(delegation({nodeIndex: undefined}));
  assert.equal(byId(unnumbered.tree, 'standalone-computer-number'), undefined, 'no number known: no disc');
});

test('a title shows bold when there is one, and leaves no empty line when there is none', () => {
  assert.equal(textOf(byId(view(delegation()).tree, 'standalone-title')), 'Redesign settings');
  assert.equal(byId(view(delegation({title: ''})).tree, 'standalone-title'), undefined);
});

test('the prompt shows at most three lines behind its rule (promptPreview, else prompt)', () => {
  const prompt = byId(view(delegation()).tree, 'standalone-prompt-text');
  assert.equal(prompt.props.numberOfLines, 3);
  assert.equal(textOf(prompt), LONG);
  assert.equal(textOf(byId(view(delegation({promptPreview: undefined, prompt: 'Run the nightly job'})).tree, 'standalone-prompt-text')), 'Run the nightly job');
  assert.equal(byId(view(delegation({promptPreview: undefined})).tree, 'standalone-prompt'), undefined, 'no prompt: no block');
});

test('the time: a live clock while it runs, the frozen total once it ends, in tabular figures', () => {
  const live = view(delegation(), {now: START + 84_000});
  assert.equal(live.time, 'Running · 1m 24s');
  assert.ok(byId(live.tree, 'delegation-pulse'), 'a breathing dot');
  assert.equal(view(delegation(), {now: START + 85_000}).time, 'Running · 1m 25s', 'one second later it has ticked');
  assert.equal(view(delegation(), {now: START + 24_000, language: 'zh'}).time, '运行中 · 24s');
  const style = [byId(live.tree, 'standalone-time').props.style].flat(3).filter(Boolean);
  assert.ok(style.some(s => s.fontVariant?.includes('tabular-nums')));
  const done = view(delegation({status: 'completed', durationMs: 138_000, updatedAtMs: START + 999_000}), {now: START + 5e6});
  assert.equal(done.time, 'Took 2m 18s');
  assert.ok(byId(done.tree, 'delegation-outcome-completed'));
  assert.equal(view(delegation({status: 'completed', durationMs: 138_000}), {language: 'zh'}).time, '耗时 2m 18s');
  assert.equal(view(delegation({status: 'failed', startedAtMs: undefined, createdAtMs: START, updatedAtMs: START + 42_000})).time, 'Failed · 42s');
  assert.equal(statusLine(delegation({status: 'cancelled', finishedAtMs: START + 9000}), 0, 'en'), 'Stopped · 9s');
  assert.equal(statusLine(delegation({status: 'queued', startedAtMs: undefined}), START, 'en'), 'Queued', 'no start known yet: just the word');
});

test('the foot names the turn and the live step, and a tap opens the run', () => {
  const {tree, opened, text} = view(delegation({turn: 2, lastProgress: 'Bash npm test'}));
  assert.equal(textOf(byId(tree, 'standalone-footer')), 'Turn 2 · Bash npm test');
  assert.ok(text.includes('View run ›'));
  byId(tree, `standalone-delegation-${T1}`).props.onPress();
  assert.equal(opened.length, 1);
  assert.equal(opened[0].taskId, T1);
  assert.ok(view(delegation(), {language: 'zh'}).text.includes('点击查看执行记录 ›'));
});

test('a list renders one live card per dispatch; a live card keeps a fixed clock for the gallery', () => {
  const a = delegation(), b = delegation({taskId: 'dg_89abcdef0123456789abcdef', provider: 'antigravity', model: 'gemini-4-neon', status: 'completed', durationMs: 42_000});
  const list = StandaloneDelegationList({delegations: [a, b], computerOf: d => cardComputer(d, []), language: 'en', now: START + 5000, onOpen() {}});
  const cards = ofType(list, StandaloneDelegationCard);
  assert.deepEqual(cards.map(card => card.props.delegation.taskId), [T1, 'dg_89abcdef0123456789abcdef']);
  assert.equal(textOf(byId(expand(StandaloneDelegationCard(cards[0].props)), 'standalone-time')), 'Running · 5s');
  assert.equal(StandaloneDelegationList({delegations: [], computerOf: () => null, language: 'en'}), null);
});

test('a reply leaves out the runs already shown as standalone cards, so no dispatch is drawn twice', () => {
  const activity = [{id: 'item', status: 'completed',
    text: `content call --method delegate/start --arg '{"provider":"claude"}'\nResult: Bundle[{result={"ok":true,"result":{"taskId":"${T1}","status":"running"}}}]`}];
  runtime.context = undefined;
  assert.ok(DelegationCards({activity, language: 'en'}), 'nothing standalone: the reply keeps its card');
  runtime.context = new Set([T1]);
  assert.equal(DelegationCards({activity, language: 'en'}), null);
  runtime.context = undefined;
});

test('the conversation inserts the cards beside messages, never inside Message, and a tap opens the run sheet', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  const render = source.slice(source.indexOf('renderItem={({item: block, index}) => {'), source.indexOf('ListFooterComponent='));
  assert.match(render, /placement\.after\.get\(block\.id\)/);
  assert.match(render, /<View style=\{styles\.withCards\}>\{timedRow\}\s*<StandaloneDelegationList/, 'a sibling after the message node');
  const message = source.slice(source.indexOf('function Message('), source.indexOf('function TaskMessage('));
  assert.doesNotMatch(message, /Standalone/, 'single chat Message is untouched');
  assert.match(source, /<StandaloneTaskIds\.Provider value=\{placement\.placed\}>/);
  assert.match(source, /const openDelegation = \(delegation: Delegation\) => \{[\s\S]*?setOpenRun\(\{task: \{\.\.\.stripFromDelegation\(delegation, remoteTasks\.roster\), prompt: delegation\.prompt \?\? ''\}/);
  assert.match(source, /\{sheetTask && <TaskRunSheet/);
});

test('yesterday\'s finished runs stay with yesterday\'s messages; this morning\'s reply with no dispatch has no card under it', () => {
  const DAY = 86_400_000, YESTERDAY = START - DAY, TODAY = START;
  const ids = ['dg_00000000000000000000aa01', 'dg_00000000000000000000aa02', 'dg_00000000000000000000aa03', 'dg_00000000000000000000aa04'];
  const titles = ['T3 链路验通', '修复 open-access', '合入 PR #39', '松绑 primary-card'];
  // Four finished runs from yesterday, each touched again by the task service this morning (updatedAtMs today).
  const old = ids.map((taskId, i) => delegation({taskId, title: titles[i], status: 'completed', durationMs: 60_000, startedAtMs: undefined,
    createdAtMs: YESTERDAY + (i + 1) * 60_000 + 5000, updatedAtMs: TODAY + 1000}));
  const start = taskId => ({id: 'item', status: 'completed',
    text: `content call --method delegate/start --arg '{"provider":"claude"}'\nResult: Bundle[{result={"ok":true,"result":{"taskId":"${taskId}","status":"running"}}}]`});
  // Yesterday: four turns, the first reply's activity still names its dispatch, the others' do not.
  const rows = ids.flatMap((taskId, i) => [{id: `u${i}`, turnId: `t${i}`, role: 'user', activity: []},
    {id: `a${i}`, turnId: `t${i}`, role: 'assistant', activity: i === 0 ? [start(taskId)] : [], startedAtMs: YESTERDAY + (i + 1) * 60_000}]);
  // This morning: 「你好」 and 「早啊刘海，我在……」, no tool call; the reply's turn time not reported yet.
  rows.push({id: 'u-today', turnId: 't-today', role: 'user', activity: []}, {id: 'a-today', turnId: 't-today', role: 'assistant', activity: [], text: '早啊刘海，我在……'});
  const placement = placeDelegations(rows, old, false);
  assert.equal(placement.after.get('a-today'), undefined, '0 cards under the newest reply');
  assert.equal(placement.after.get('u-today'), undefined);
  assert.deepEqual(ids.map((taskId, i) => placement.after.get(`a${i}`)?.map(d => d.taskId)), ids.map(taskId => [taskId]), 'each with its own turn');
  // The same morning, timed: still nothing under it.
  rows[rows.length - 1] = {...rows[rows.length - 1], startedAtMs: TODAY};
  assert.equal(placeDelegations(rows, old, false).after.get('a-today'), undefined);
  // Only today's two rows loaded, yesterday still to load (or history incomplete): the old cards are not shown at all.
  const window = placeDelegations(rows.slice(-2), old, true);
  assert.equal(window.after.size + window.leading.length, 0);
  // A run this turn dispatched shows under this turn's reply: anchored by its call, or by a dispatch after the turn began.
  const fresh = delegation({taskId: 'dg_00000000000000000000bb01', status: 'running', startedAtMs: undefined, createdAtMs: TODAY + 4000});
  const anchoredRows = [...rows.slice(0, -1), {...rows[rows.length - 1], activity: [start(fresh.taskId)]}];
  assert.deepEqual(placeDelegations(anchoredRows, [...old, fresh], false).after.get('a-today')?.map(d => d.taskId), [fresh.taskId]);
  assert.deepEqual(placeDelegations(rows, [...old, fresh], false).after.get('a-today')?.map(d => d.taskId), [fresh.taskId]);
});

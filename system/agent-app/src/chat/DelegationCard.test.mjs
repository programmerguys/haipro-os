import test from 'node:test';
import assert from 'node:assert/strict';
import {registerHooks} from 'node:module';
import {existsSync, readFileSync} from 'node:fs';
import ts from 'typescript';

// A host without a native renderer: React, React Native and SVG are stubs that build a plain element tree, so the
// card's text, marks and press handlers can be read and invoked directly. The gateway is a stub too.
const runtime = {calls: []};
globalThis[Symbol.for('taku.delegation-card-test')] = runtime;
const access = "const runtime = globalThis[Symbol.for('taku.delegation-card-test')];";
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
    export const Path = 'Path', Circle = 'Circle';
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
const card = await import('./DelegationCard.tsx');
const {DelegationCardView, DelegationCard, DelegationCards, ProviderMark, PulseDot, OutcomeGlyph, markColor, withAlpha, sharedDelegationBoard} = card;
const {parseDelegation} = await import('../model/delegation.ts');
const {DelegationBoard} = await import('../hooks/delegationBoard.ts');
const {applyChatAppearance, chatColors} = await import('./chatTheme.ts');

const T1 = 'dg_0123456789abcdef01234567';
const START = 1_000_000;
const delegation = (overrides = {}) => parseDelegation({taskId: T1, title: 'Redesign the settings page', nodeId: 'mac-mini', nodeLabel: 'Mac mini',
  provider: 'claude', model: 'claude-opus-5-5', effort: '', backend: 't3', remoteThreadId: 'thread-42', status: 'running', startedAtMs: START, ...overrides});

/** Every element in the tree, depth first (function components are not expanded: they stay as elements). */
function* walk(node) {
  if (node == null || typeof node !== 'object') return;
  if (Array.isArray(node)) { for (const child of node) yield* walk(child); return; }
  yield node;
  yield* walk(node.props?.children);
}
const textOf = node => node == null || typeof node === 'boolean' ? '' : typeof node !== 'object' ? String(node)
  : Array.isArray(node) ? node.map(textOf).join('') : node.type === 'Text' || node.type === 'Fragment' || node.type === 'View' || node.type === 'Pressable'
    ? textOf(node.props.children) : '';
const byId = (tree, id) => [...walk(tree)].find(n => n.props?.testID === id);
const ofType = (tree, type) => [...walk(tree)].filter(n => n.type === type);
const flatStyle = style => typeof style === 'function' ? flatStyle(style({pressed: false})) : Array.isArray(style)
  ? Object.assign({}, ...style.filter(Boolean).map(flatStyle)) : style ?? {};

function view(d, {now = START + 12_000, expanded = false, stop = 'idle', language = 'en'} = {}) {
  const pressed = {toggle: 0, stop: 0};
  const tree = DelegationCardView({delegation: d, language, now, expanded, stop, onToggle: () => pressed.toggle++, onStop: () => pressed.stop++});
  return {tree, pressed, text: textOf(tree), time: textOf(byId(tree, 'delegation-time')), model: textOf(byId(tree, 'delegation-model'))};
}

test('three families: their own mark, name and friendly model', () => {
  const rows = [
    [delegation(), 'claude', 'Claude', 'Opus 5.5'],
    [delegation({provider: 'codex', model: 'gpt-6.2-sol', backend: 'cli', remoteThreadId: ''}), 'codex', 'Codex', 'GPT-6.2 Sol'],
    [delegation({provider: 'antigravity', model: 'gemini-4-neon'}), 'gemini', 'Gemini', 'Gemini 4 Neon'],
    [delegation({provider: 'claudeAgent', model: 'claude-fable-5-2'}), 'claude', 'Claude', 'Fable 5.2'],
  ];
  for (const [d, provider, family, model] of rows) {
    const {tree, text, model: shown} = view(d);
    assert.equal(ofType(tree, ProviderMark)[0].props.provider, provider);
    assert.ok(text.startsWith(family), text);
    assert.equal(shown, model);
  }
  const mark = name => [...walk(ProviderMark({provider: name}))];
  assert.ok(mark('claude').some(n => n.type === 'Path' && n.props.stroke === chatColors.markClaude), 'Claude: the warm burst');
  assert.ok(mark('codex').some(n => n.type === 'Path' && n.props.stroke === chatColors.markCodex), 'Codex: the teal chevron');
  assert.ok(mark('gemini').some(n => n.type === 'Path' && n.props.fill === chatColors.markGemini), 'Gemini: the indigo sparkle');
  assert.ok(mark('auto').some(n => n.type === 'Circle'), 'an unknown agent: a plain ring');
  assert.equal(flatStyle(ProviderMark({provider: 'claude'}).props.style).backgroundColor, withAlpha(chatColors.markClaude, 0.16));
  assert.equal(withAlpha('#E08A68', 0.5), 'rgba(224,138,104,0.5)');
  assert.equal(withAlpha('not-a-hex', 0.5), 'not-a-hex');
  assert.equal(view(delegation({model: ''})).model, 'Default model');
});

test('machine capsule with a T3 mark, and the max badge only for max effort', () => {
  const t3 = view(delegation({effort: 'max'}));
  assert.equal(textOf(byId(t3.tree, 'delegation-machine')), 'Mac miniT3');
  assert.ok(byId(t3.tree, 'delegation-t3'));
  assert.equal(textOf(byId(t3.tree, 'delegation-max')), 'max');
  const cli = view(delegation({backend: 'cli', effort: 'high'}));
  assert.equal(byId(cli.tree, 'delegation-t3'), undefined);
  assert.equal(byId(cli.tree, 'delegation-max'), undefined);
  assert.equal(textOf(byId(view(delegation({nodeLabel: ''})).tree, 'delegation-machine')), 'mac-miniT3', 'no label: the node ID');
});

test('running: a breathing dot, a live stopwatch and Stop', () => {
  const at12 = view(delegation());
  assert.equal(at12.time, '00:12');
  assert.equal(view(delegation(), {now: START + 155_000}).time, '02:35', 'each second re-renders a later reading');
  assert.equal(ofType(at12.tree, PulseDot).length, 1);
  assert.equal(ofType(at12.tree, OutcomeGlyph).length, 0);
  assert.equal(ofType(at12.tree, PulseDot)[0].props.color, chatColors.statusProgress);
  const stop = byId(at12.tree, `delegation-stop-${T1}`);
  assert.equal(textOf(stop), 'Stop');
  stop.props.onPress();
  assert.equal(at12.pressed.stop, 1);
  assert.equal(at12.pressed.toggle, 0, 'Stop does not also toggle the card');
  assert.equal(view(delegation({status: 'queued'})).time, '00:12', 'queued runs tick too');
  const card = byId(at12.tree, `delegation-card-${T1}`);
  assert.equal(card.props.accessibilityLabel, 'Claude Opus 5.5, on Mac mini, Running, 00:12');
});

test('Stop labels follow the two-tap flow, in both languages', () => {
  const label = (stop, language = 'en') => textOf(byId(view(delegation(), {stop, language}).tree, `delegation-stop-${T1}`));
  assert.deepEqual(['idle', 'confirm', 'stopping', 'failed'].map(s => label(s)), ['Stop', 'Stop?', 'Stopping…', 'Try again']);
  assert.deepEqual(['idle', 'confirm'].map(s => label(s, 'zh')), ['停止', '确认停止']);
  const stopping = byId(view(delegation(), {stop: 'stopping'}).tree, `delegation-stop-${T1}`);
  assert.equal(stopping.props.disabled, true);
});

test('finished: the time freezes, an outcome glyph replaces the dot, no Stop', () => {
  for (const [status, glyphColor] of [['completed', chatColors.statusDone], ['failed', chatColors.statusFailed], ['cancelled', chatColors.textTertiary]]) {
    const d = delegation({status, finishedAtMs: START + 162_000, elapsedMs: 162_000, summary: 'All tests pass'});
    const early = view(d, {now: START + 200_000}), late = view(d, {now: START + 9_000_000});
    assert.equal(early.time, '02:42');
    assert.equal(late.time, '02:42', 'frozen whatever the clock says');
    assert.equal(byId(early.tree, `delegation-stop-${T1}`), undefined);
    assert.equal(ofType(early.tree, PulseDot).length, 0);
    assert.equal(ofType(early.tree, OutcomeGlyph)[0].props.status, status);
    assert.ok([...walk(OutcomeGlyph({status}))].some(n => n.props?.stroke === glyphColor || n.props?.fill === glyphColor), status);
  }
});

test('tap expands and collapses the report, thread and machine without growing when closed', () => {
  const d = delegation({status: 'completed', finishedAtMs: START + 60_000, summary: 'Settings redesigned; screenshots attached'});
  const closed = view(d);
  assert.equal(byId(closed.tree, 'delegation-details'), undefined);
  byId(closed.tree, `delegation-card-${T1}`).props.onPress();
  assert.equal(closed.pressed.toggle, 1);
  const open = view(d, {expanded: true});
  const details = textOf(byId(open.tree, 'delegation-details'));
  assert.match(details, /Settings redesigned; screenshots attached/);
  assert.match(details, /T3 thread · thread-42/);
  assert.match(details, /Machine · Mac mini \(mac-mini\)/);
  assert.match(details, new RegExp(`Task · ${T1}`));
  assert.equal(byId(open.tree, `delegation-card-${T1}`).props.accessibilityState.expanded, true);
  assert.match(textOf(byId(view(delegation(), {expanded: true, language: 'zh'}).tree, 'delegation-details')), /还没有回报。/);
});

test('an older event (runner only, no backend) still renders a Claude card', () => {
  const legacy = parseDelegation({taskId: T1, status: 'completed', runner: 'claude', nodeId: 'mac-mini', title: 'Old run', createdAt: START,
    finishedAt: START + 5000});
  const {tree, time, model} = view(legacy);
  assert.equal(ofType(tree, ProviderMark)[0].props.provider, 'claude');
  assert.equal(model, 'Default model');
  assert.equal(time, '00:05');
  assert.equal(byId(tree, 'delegation-t3'), undefined);
});

test('the live card merges the board’s newer record; the list finds a reply’s runs', () => {
  const board = new DelegationBoard(null);
  const base = delegation();
  board.apply({...base, status: 'completed', finishedAtMs: START + 30_000, elapsedMs: 30_000, summary: 'done'});
  const rendered = DelegationCard({base, language: 'en', board});
  assert.equal(rendered.props.delegation.status, 'completed');
  assert.equal(rendered.props.delegation.summary, 'done');
  assert.equal(DelegationCards({activity: [{id: 'x', status: 'completed', text: 'ls -la'}], language: 'en'}), null);
  const activity = [{id: 'a', status: 'completed', text: `content call --uri u --method delegate/start --arg '{"title":"t","prompt":"p"}'\nResult: Bundle[{result={"ok":true,"result":${JSON.stringify(base)}}}]`}];
  const list = DelegationCards({activity, language: 'en'});
  assert.equal([list.props.children].flat()[0].props.base.taskId, T1);
  assert.equal(markColor('auto'), chatColors.textTertiary);
});

test('the shared board reaches the gateway action `delegates`', async () => {
  const board = sharedDelegationBoard();
  assert.equal(sharedDelegationBoard(), board, 'one board for all cards');
  board.apply({...delegation(), taskId: 'dg_00000000000000000000ffff', status: 'running'});
  await board.read();
  assert.deepEqual(runtime.calls.at(-1), ['delegates', {operation: 'list', args: {limit: 100, refresh: false}}]);
});

test('light appearance swaps to the deepened marks', () => {
  applyChatAppearance('light');
  try {
    assert.equal(markColor('claude'), '#B4532F');
    assert.equal(markColor('codex'), '#0E7A6A');
    assert.equal(markColor('gemini'), '#4452C9');
  } finally {
    applyChatAppearance('dark');
  }
});

test('a run whose state can no longer be known stops ticking and offers no Stop', async () => {
  const {isStale, STALE_AFTER_MS} = await import('../model/delegation.ts');
  const d = delegation();
  assert.equal(isStale(d, START + STALE_AFTER_MS + 1, false), true);
  assert.equal(isStale(d, START + STALE_AFTER_MS + 1, true), false, 'a confirmed run is never stale');
  assert.equal(isStale(d, START + 60_000, false), false);
  assert.equal(isStale(delegation({status: 'completed'}), START + STALE_AFTER_MS * 2, false), false);
  const pressed = {stop: 0};
  const tree = DelegationCardView({delegation: d, language: 'en', now: START + 12_000, expanded: true, stop: 'idle', lost: true,
    onToggle: () => {}, onStop: () => pressed.stop++});
  assert.equal(textOf(byId(tree, 'delegation-time')), '--:--');
  assert.equal(byId(tree, `delegation-stop-${T1}`), undefined);
  assert.equal(ofType(tree, PulseDot).length, 0);
  assert.equal(ofType(tree, OutcomeGlyph)[0].props.status, 'unknown');
  assert.match(textOf(byId(tree, 'delegation-details')), /no longer has a record/);
  assert.equal(byId(tree, `delegation-card-${T1}`).props.accessibilityLabel, 'Claude Opus 5.5, on Mac mini, Status unknown');
  const missingBoard = new DelegationBoard(async () => { throw new Error('DELEGATE_NOT_FOUND'); });
  missingBoard.watch(T1)();
  const fresh = delegation({startedAtMs: Date.now()});
  assert.equal(DelegationCard({base: fresh, language: 'en', board: missingBoard}).props.lost, false, 'a fresh run is not lost before the service says so');
  assert.equal(DelegationCard({base: d, language: 'en', board: missingBoard}).props.lost, true, 'an unconfirmed run older than any run may last is');
});

test('multi-turn: a turn badge from turn 2, and the open turn’s latest step on the second line', () => {
  const first = view(delegation({backend: 'native'}));
  assert.equal(byId(first.tree, 'delegation-turn'), undefined, 'turn 1 carries no badge (single runs look as before)');
  assert.equal(byId(first.tree, 'delegation-progress'), undefined, 'no step yet: the title stays');
  const live = view(delegation({backend: 'native', turn: 2, startedAtMs: START, lastProgress: 'Bash pytest -q'}));
  assert.equal(textOf(byId(live.tree, 'delegation-turn')), 'Turn 2');
  assert.equal(textOf(byId(live.tree, 'delegation-progress')), 'Bash pytest -q');
  assert.ok(!live.text.includes('Redesign the settings page'), 'the step takes the title’s place while it runs');
  assert.equal(byId(live.tree, `delegation-card-${T1}`).props.accessibilityLabel,
    'Claude Opus 5.5, on Mac mini, Turn 2, Running, 00:12, Latest: Bash pytest -q');
  assert.equal(live.time, '00:12', 'the clock counts this turn');
  const zh = view(delegation({backend: 'native', turn: 3, lastProgress: '正在运行测试'}), {language: 'zh'});
  assert.equal(textOf(byId(zh.tree, 'delegation-turn')), '第 3 轮');
  const expanded = view(delegation({backend: 'native', turn: 2, lastProgress: 'Edit parser.py'}), {expanded: true});
  assert.ok(textOf(byId(expanded.tree, 'delegation-details')).includes('Task title · Redesign the settings page'), 'the title moves into the details');
  const done = view(delegation({backend: 'native', turn: 2, status: 'completed', elapsedMs: 30_000, finishedAtMs: START + 30_000,
    lastProgress: 'stale', summary: 'Tests added.'}));
  assert.equal(textOf(byId(done.tree, 'delegation-turn')), 'Turn 2', 'a finished later turn keeps its badge');
  assert.equal(byId(done.tree, 'delegation-progress'), undefined, 'a finished turn shows its title again');
  assert.equal(done.time, '00:30');
  const lost = DelegationCardView({delegation: delegation({backend: 'native', turn: 2, lastProgress: 'Bash ls'}), language: 'en', now: START,
    expanded: false, stop: 'idle', lost: true, onToggle() {}, onStop() {}});
  assert.equal(byId(lost, 'delegation-progress'), undefined, 'an unknown state shows no live step');
});

test('older card data without turn or progress renders exactly as before', () => {
  const legacy = parseDelegation({taskId: T1, title: 'Old run', runner: 'claude', status: 'running', createdAt: START});
  const {tree, text} = view(legacy);
  assert.equal(legacy.turn, 1);
  assert.equal(byId(tree, 'delegation-turn'), undefined);
  assert.equal(byId(tree, 'delegation-progress'), undefined);
  assert.ok(text.includes('Old run'));
});

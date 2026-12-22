import assert from 'node:assert/strict';
import {existsSync, readFileSync} from 'node:fs';
import {dirname, join, relative, resolve} from 'node:path';
import test from 'node:test';
import {setImmediate} from 'node:timers/promises';
import {fileURLToPath} from 'node:url';
import {compileFunction} from 'node:vm';
import React from 'react';
import * as jsx from 'react/jsx-runtime';
import {flushSync} from 'react-dom';
import {createRoot} from 'react-dom/client';
import ts from 'typescript';
import * as model from './feedModel.ts';
import * as motion from './feedMotion.ts';
const {feedTop, presentation, readFeed} = model;

const here = dirname(fileURLToPath(import.meta.url));
const appDir = join(here, '..', '..');
const root = readFileSync(join(here, 'MinusOneFeedRoot.tsx'), 'utf8');

function resolveModule(from, specifier) {
  const base = resolve(dirname(from), specifier);
  for (const candidate of [base, `${base}.tsx`, `${base}.ts`, join(base, 'index.ts'), join(base, 'index.tsx')]) {
    // The Android build picks `.android.ts(x)` over the plain file, so that is what the page really runs.
    const android = candidate.replace(/\.(tsx?)$/, '.android.$1');
    if (/\.(tsx?)$/.test(candidate) && existsSync(android)) return android;
    if (/\.(tsx?)$/.test(candidate) && existsSync(candidate)) return candidate;
  }
  return null;
}

/** Every app module the -1 page loads statically (type-only imports and dynamic import() excluded). */
function staticGraph(entry) {
  const seen = new Map(), queue = [entry];
  while (queue.length) {
    const file = queue.pop();
    if (seen.has(file)) continue;
    const text = readFileSync(file, 'utf8');
    seen.set(file, text);
    for (const [, kind, specifier] of text.matchAll(/^(?:import|export)\s+(type\s+)?[^'";]*?from\s+'([^']+)'/gm).map(m => [m[0], m[1], m[2]])) {
      if (kind || !specifier.startsWith('.')) continue;
      const next = resolveModule(file, specifier);
      if (next) queue.push(next);
    }
  }
  return seen;
}
test('the conversation Activity gives the chat its router host', () => {
  const screen = readFileSync(join(appDir, 'src/screens/AgentScreen.tsx'), 'utf8');
  assert.match(screen, /<RouterChatHost><InlinePromptContext\.Provider/);
  assert.match(screen, /useAgentController\(\)/, 'the Activity keeps the conversation surface');
});

test('the chat screen leaves the Activity window, IME, voice focus and Activity-only tools to its host', () => {
  const screen = readFileSync(join(appDir, 'src/components/AgentChatScreen.tsx'), 'utf8');
  assert.match(screen, /const nativeIme = !hostIme && Platform\.OS === 'android'/, 'no Activity IME geometry on the -1 page');
  assert.match(screen, /if \(!hostIme\) void showKeyboard\(\)/, 'showKeyboard targets the Activity window; Home shows the IME for the -1 page');
  assert.match(screen, /useChatBackdrop\(ownsWindow\);/);
  assert.match(screen, /\{ownsWindow && <StatusBar /);
  assert.match(screen, /useVoiceChatFocus\(props\.draftSessionId, !layer && isFocused,/);
  assert.match(screen, /onPress=\{host\.activityFeatures \? dictation\.start : host\.openConversation\}/);
  assert.match(screen, /if \(!host\.activityFeatures\) \{ host\.openConversation\(\); return; \}\n\s*beginLiveCall\(\);/);
  assert.match(screen, /const action = attachmentAction\(host, choice\);/);
  assert.match(screen, /if \(action === 'pick' && choice !== 'plugins'\) \{ props\.onPickAttachment\(choice\); return; \}/);
  assert.doesNotMatch(screen, /choice !== 'plugins' && !host\.activityFeatures/, 'pickers no longer hand off on the -1 page');
  assert.match(screen, /const viewKey = `\$\{props\.conversationKey \?\? sessionId\}\/\$\{host\.viewScope\}`;/);
  assert.doesNotMatch(screen, /router\./, 'every route goes through host.navigate');
});

test('one hot Feed owns -1 and imports no router, chat controller or composer', () => {
  const index = readFileSync(join(appDir, 'index.ts'), 'utf8');
  assert.match(index, /registerComponent\('MinusOneFeed', \(\) => MinusOneFeedRoot\)/);
  assert.match(root, /nativeID="taku-live-feed"/);
  assert.match(root, /useLiveData\('feed.cards', null\)/);
  assert.match(root, /<FeedBoundary [^>]+><FeedPage lang=\{lang\} session=\{motionSession\} \/><\/FeedBoundary>/);
  const graph = staticGraph(join(here, 'MinusOneFeedRoot.tsx'));
  assert.ok(graph.has(join(here, 'feedModel.ts')));
  const offenders = [...graph].filter(([file, text]) =>
    /AgentChatScreen|useAgentController|ChatHostContext|InlinePrompt|Composer/.test(file) || /from\s+'expo-router'/.test(text));
  assert.deepEqual(offenders.map(([file]) => relative(appDir, file)), []);
});

test('the Feed tolerates malformed data, keeps repo order, and cannot run UI supplied by a publisher', () => {
  const first = {id: 'p', label: 'Train', summary: 'Platform changed', value: '7', ui: 'never', actions: ['intent']};
  const feed = readFeed({pins: [first, null], cards: [first, {id: 'a', summary: 'Next'}, {id: 'b', label: 'Last'}]});
  assert.deepEqual(feed.updates.map(item => [item.id, item.pinned]), [['p', true], ['a', false], ['b', false]]);
  assert.deepEqual(presentation(feed.updates[0], true), {title: 'Train', subtitle: 'Platform changed', value: '7'});
  assert.equal('ui' in feed.updates[0], false);
  assert.equal('actions' in feed.updates[0], false);
  assert.equal(readFeed(null).status, 'loading');
  assert.equal(readFeed({pins: [], cards: []}).status, 'ready');
  assert.equal(readFeed({pins: [], cards: [null, {id: 42}]}).status, 'error');
  assert.equal(readFeed({pins: [], cards: [], error: 'STORE_FAILED'}).status, 'error');
  assert.equal(readFeed({pins: [], cards: [first], loading: true}).updates.length, 1);
});

test('the publisher and repository ID scope each object independently of changing labels and values', () => {
  const card = {id: 'daily', app: 'Work', summary: 'Summary', publisherKey: 'f'.repeat(32), quantityId: 'remaining'};
  const read = changes => readFeed({pins: [], cards: [{...card, ...changes}]}).updates[0];
  const before = read({});
  assert.equal(before.quantityId, 'remaining');
  assert.equal(before.objectId, card.id + ':' + card.publisherKey);
  assert.equal(read({label: 'New title', value: '5'}).objectId, before.objectId);
  assert.notEqual(read({publisherKey: 'a'.repeat(32)}).objectId, before.objectId);
  assert.notEqual(read({id: 'tomorrow'}).objectId, before.objectId);
  assert.notEqual(read({publisherKey: null}).objectId, read({publisherKey: null, app: 'Personal'}).objectId);
  for (const invalid of [null, 1, {}, ' ', 'broken id', 'x'.repeat(49)]) {
    assert.equal(read({quantityId: invalid}).quantityId, '');
  }
});

test('the Feed fits below the status bar without adding Home’s bottom inset twice', () => {
  assert.equal(feedTop(56), 72);
  for (const missing of [0, -1, undefined, null, NaN, Infinity]) assert.equal(feedTop(missing), 64);
  assert.doesNotMatch(root, /navigationBarBottom|useSafeAreaInsets/);
});

// Keep the real React reconciler, hooks and Feed TSX. The host primitives consume their
// children without creating DOM nodes. This measures row evaluations, not Android draw calls.
test('fresh snapshots only evaluate changed rows and preserve expanded state by id', t => {
  const renders = [], presses = [], actions = [], animations = [];
  let source, dates = 0, onBattery, allowed = true;
  const container = ({children}) => children;
  const Animated = {
    Text: () => null, View: container,
    Value: class {
      constructor(value) { this.value = value; }
      setValue(value) { this.value = value; }
      interpolate() { return this; }
      stopAnimation(then) { then(this.value); }
    },
    timing: (value, {toValue, duration}) => ({
      start(done) {
        animations.push([value.value, toValue, duration]);
        value.setValue(toValue);
        done({finished: true});
      },
      stop() {},
    }),
  };
  const modules = {
    react: React, 'react/jsx-runtime': jsx,
    'react-native': {
      Animated, Easing: {out: fn => fn, cubic: x => x ** 3},
      StyleSheet: {create: s => s}, StatusBar: {}, View: container, ScrollView: container, Text: () => null,
      Pressable: ({children, onPress}) => { presses.push(onPress); return children; },
    },
    'react-native-svg': {__esModule: true, default: () => null, Path: () => null},
    expo: {requireOptionalNativeModule: () => ({feedAction: async (...args) => { actions.push(args); return null; }})},
    'expo-localization': {useLocales: () => []},
    '../i18n': {languageFor: tag => tag},
    '../livemdx/MinusOne': {__esModule: true, default: null},
    '../chat/useMotionAllowed': {useMotionAllowed: () => allowed},
    '../motion/ProgramRegion': {ProgramRegion: () => null},
    './feedMotion': motion,
    '../liveshell/liveShellNative': {sys: {
      getQuickState: () => ({battery: {level: .5}}),
      onQuickStateChanged: update => { onBattery = update; return () => {}; },
    }},
    '../liveshell/useLiveData': {useLiveData: () => source},
    '../native/hotBundle': {useHotBundleFirstFrame() {}},
    '../ui/tokens': {content: {}, main: {}, surface: {}, containsCjk: () => false,
      textStyle: name => { if (name === 'heading-xl') dates++; return {}; }},
    './feedModel': {...model, presentation(item, expanded) {
      renders.push([item.id, expanded]);
      return presentation(item, expanded);
    }},
  };
  function evaluate(code) {
    const {outputText} = ts.transpileModule(code, {compilerOptions: {
      jsx: ts.JsxEmit.ReactJSX, module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022, esModuleInterop: true,
    }});
    const exports = {};
    compileFunction(outputText, ['require', 'exports'])(name => {
      assert.ok(Object.hasOwn(modules, name), name);
      return modules[name];
    }, exports);
    return exports;
  }
  modules['./Today'] = evaluate(readFileSync(join(here, 'Today.tsx'), 'utf8'));
  const continuity = {expanded: new Set()};
  const beginAction = () => () => {};
  modules['./useFeedContinuity'] = {useFeedContinuity: () => ({continuity, beginAction})};
  const exports = evaluate(root);
  const document = {nodeType: 9, addEventListener() {}};
  const previous = globalThis.window;
  globalThis.window = {document, HTMLIFrameElement: class {}};
  const host = createRoot(document);
  t.after(async () => {
    host.unmount();
    await setImmediate(); // Drain React's post-commit work before releasing the host.
    if (previous === undefined) delete globalThis.window;
    else globalThis.window = previous;
  });
  const cards = Array.from({length: 12}, (_, i) => ({id: String(i), summary: 'Event ' + i}));
  function render(homeLocale = 'en') {
    renders.length = presses.length = animations.length = 0;
    flushSync(() => host.render(React.createElement(exports.default, {homeLocale})));
  }
  function update(cards, pins = [], homeLocale = 'en', status = {}) {
    source = structuredClone({cards, pins, ...status});
    render(homeLocale);
  }
  update(cards);
  assert.equal(renders.length, 12);
  assert.equal(dates, 1);
  assert.deepEqual(animations, [], 'no first-mount transition');
  const expand = presses[7];
  update(cards);
  assert.deepEqual(renders, []);
  flushSync(expand);
  assert.deepEqual(renders, [['7', true]]);
  assert.deepEqual(animations, [[0, 1, 180]], 'opening the actions only reveals that section');
  for (const [field, value] of Object.entries({app: 'Plan', summary: 'Edited', label: 'Trip', detail: 'Gate', value: '2', createdAt: 12345})) {
    cards[3][field] = value;
    update(cards);
    assert.deepEqual(renders, [['3', false]], field);
    if (field === 'summary') assert.deepEqual(animations, [[0.5, 1, 160]]);
  }
  cards[3].value = '3';
  update(cards);
  assert.deepEqual(animations, [[0.5, 1, 160]], 'bare numbers can be identifiers');
  cards[3].quantityId = 'passengers';
  update(cards);
  assert.deepEqual(animations, [], 'metadata changes alone must not animate');
  cards[3].value = '4';
  update(cards);
  assert.deepEqual(animations, [[0.45, 1, 180], [8, 0, 180]]);
  cards[3].value = '1';
  update(cards);
  assert.deepEqual(animations, [[0.45, 1, 180], [-8, 0, 180]]);
  cards[3].value = '42%';
  update(cards);
  assert.deepEqual(animations, [[0.5, 1, 160]], 'a new unit must not indicate numerical growth');
  cards[3].quantityId = 'other';
  cards[3].value = '52%';
  update(cards);
  assert.deepEqual(animations, [[0.5, 1, 160]], 'a new metric must not indicate numerical growth');
  update(cards);
  assert.deepEqual(animations, []);
  update(cards.toReversed());
  assert.deepEqual(renders, [], 'position alone does not render a row');
  // A local LiveData writer can reuse the value object in a new bus entry.
  source.cards[0].summary = 'New';
  render();
  assert.deepEqual(renders, [['11', false]]);
  cards[11].summary = 'New';
  const rest = cards.filter(item => item.id !== '7'), pinned = [cards[7]];
  update(rest, pinned);
  assert.deepEqual(renders, [['7', true]], 'the pinned item keeps its expanded state');
  presses[1]();
  assert.deepEqual(actions, [['unpin', '7']]);
  update(rest, pinned, 'en', {loading: true});
  assert.deepEqual(renders, []);
  assert.equal(dates, 1);
  flushSync(() => onBattery({battery: {level: .6}}));
  assert.equal(dates, 2, 'own battery state still updates the header');
  assert.deepEqual(renders, []);
  update(rest, pinned, 'zh');
  assert.equal(dates, 3);
  assert.equal(renders.length, 12, 'labels must change in every row');
  allowed = false;
  update(rest, pinned, 'zh');
  cards[3].value = '62%';
  update(rest, pinned, 'zh');
  assert.deepEqual(renders, [['3', false]]);
  assert.deepEqual(animations, [], 'reduced motion keeps live data visible without transitions');
  update(rest, [{...pinned[0], publisherKey: 'a'.repeat(32)}], 'zh');
  assert.deepEqual(renders, [['7', false]], 'a new publisher cannot inherit the old expanded state');
  update([], [], 'zh');
  update([], pinned, 'zh');
  assert.deepEqual(renders, [['7', false]], 'removed rows release local state');
});

test('numbers change direction only within the same unit and positions only compensate real moves', () => {
  assert.equal(motion.valueDirection('-1.5 °C', '2°C'), 1);
  assert.equal(motion.valueDirection('3 kg', '2.5 kg'), -1);
  assert.equal(motion.valueDirection('15 分钟', '25分钟'), 1);
  assert.equal(motion.valueDirection('15', '25', 'distance'), 1);
  assert.equal(motion.valueDirection('15箱', '25箱', 'inventory'), 1);
  assert.equal(motion.valueDirection('15号', '25号', 'gate'), 0);
  assert.equal(motion.valueDirection('15 分钟', '25 小时', 'remaining'), 0);
  assert.equal(motion.valueDirection('15', '25'), 0);
  assert.equal(motion.valueDirection('15号', '25号'), 0);
  assert.equal(motion.valueDirection('15A', '25A'), 0);
  for (const [a,b] of [['2', '2.0'], ['1 kg', '3 g'], ['8:52', '8:53'], ['1/2', '2/3'],
    ['12–15', '13–16'], ['1,500', '1,600'], ['arrival', 'departure']]) {
    assert.equal(motion.valueDirection(a, b), 0, a);
  }
  const frames = new Map([['a', {y: 50, height: 100}], ['b', {y: 162, height: 160}], ['c', {y: 334, height: 100}]]);
  assert.deepEqual(motion.rowOffsets(['a', 'b', 'c'], new Map()), []);
  assert.deepEqual(motion.rowOffsets(['a', 'b', 'c'], frames), []);
  assert.deepEqual(motion.rowOffsets(['b', 'a', 'c'], frames), [112, -172, 0]);
  assert.deepEqual(motion.rowOffsets(['c', 'a', 'b'], frames), [284, -112, -112]);
  assert.deepEqual(motion.rowOffsets(['b', 'c'], frames), []);
  assert.deepEqual(motion.rowOffsets(['x', 'a', 'c'], frames), []);
  frames.set('c', {y: 334, height: 112});
  assert.deepEqual(motion.rowOffsets(['c', 'b', 'a'], frames), [284, -12, -296],
    'the middle item moves 12 dp although its index is unchanged');
  frames.set('b', {y: 0, height: 160});
  assert.deepEqual(motion.rowOffsets(['b', 'a', 'c'], frames), [], 'mixed layout epochs are not animation inputs');
});

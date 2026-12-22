// Exercise the real RN roots with a replacement component. No generated code,
// installed application, network or Android permission is needed for the test.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {compileFunction} from 'node:vm';
import {transformSync} from '@swc/core';
import React from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import * as jsx from 'react/jsx-runtime';
import * as overlay from '../liveshell/OverlayWindowBridge.ts';
import * as controls from '../liveshell/controlCenterModel.ts';
import {EMPTY_QUICK_STATE} from '../liveshell/SystemControlBridge.ts';
import * as feed from '../minusone/feedModel.ts';
import * as lock from './LockCanvasBridge.ts';
import * as clock from './clockModel.ts';
import * as copy from './liveCopy.ts';
import * as tokens from './liveTokens.ts';
import * as routes from './sysAppsRoute.ts';

function host(path, surface, stubs, enabled = true) {
  const file = new URL(path + '.tsx', import.meta.url);
  const {code} = transformSync(readFileSync(file, 'utf8'), {
    swcrc: false, configFile: false, module: {type: 'commonjs'},
    jsc: {target: 'es2022', parser: {syntax: 'typescript', tsx: true}, transform: {react: {runtime: 'automatic'}}},
  });
  const controls = [];
  const view = props => { controls.push(props); return props.children; };
  let received;
  function Replacement(props) { received = props; return 'program'; }
  const modules = {
    react: React, 'react/jsx-runtime': jsx,
    'react-native': {
      Text: view, View: view, ScrollView: view, Pressable: view, StatusBar: () => null,
      StyleSheet: {create: styles => styles}, useWindowDimensions: () => ({width: 360, height: 760}),
    },
    'expo-localization': {useLocales: () => []},
    '../i18n': {languageFor: () => 'zh'},
    '../native/hotBundle': {useHotBundleFirstFrame() {}},
    ['../livemdx/' + surface]: {__esModule: true, default: enabled ? Replacement : null},
    ...stubs,
  };
  const exports = {};
  compileFunction(code, ['exports', 'require'])(exports, id => {
    assert.ok(Object.hasOwn(modules, id), id);
    return modules[id];
  });
  const markup = renderToStaticMarkup(React.createElement(exports.default));
  if (enabled) assert.match(markup, /program/);
  else assert.doesNotMatch(markup, /program/);
  return {props: received, controls, markup};
}

test('control replacement retains native settings follow-up, notification permissions and dismissal', () => {
  const events = [];
  const bridges = {
    sys: {
      getQuickState: () => ({...EMPTY_QUICK_STATE, wifi: false}),
      toggle: key => ({key, status: 'needsUser', settingsAction: 'wifi-settings'}),
      openSettings: action => { events.push(action); return true; },
    },
    overlay: {hide: () => events.push('hide')},
    notif: {
      listActive: () => ({available: true, permissionGranted: false, notifications: []}),
      openPermissionSettings: () => { events.push('permission'); return true; },
    },
  };
  const {props, markup} = host('../liveshell/LiveControlCenterRoot', 'Controls', {
    '../theme': {layout: {}, colors: {}}, './liveShellNative': bridges,
    './OverlayWindowBridge': overlay, './controlCenterModel': controls,
  });
  assert.equal(markup, 'program');
  assert.equal(props.tiles.find(t => t.key === 'wifi').on, false);
  assert.equal(props.permissionGranted, false);
  assert.deepEqual(events, []);
  props.toggle('wifi');
  props.requestAccess();
  props.close();
  assert.deepEqual(events, ['wifi-settings', 'hide', 'permission', 'hide', 'hide']);
});

const toolDeps = {
  './liveAppsNative': {}, './LockCanvasBridge': lock, './liveTokens': tokens, './liveCopy': copy,
};

test('only the lock host can handle the system handoff', () => {
  const calls = [];
  const native = {handBackToUnlock: op => calls.push(op)};
  const {props, controls, markup} = host('./LiveLockCanvasRoot', 'Lock', {
    ...toolDeps, './clockModel': clock, './liveAppsNative': {lockCanvas: native},
  });
  assert.equal(props.status, lock.EMPTY_STATUS);
  assert.equal(props.bridge, undefined);
  assert.equal(props.handBackToUnlock, undefined);
  assert.match(markup, new RegExp(copy.LIVE_COPY.zh.swipeHint));
  assert.ok(controls.some(c => c.pointerEvents === 'none' && c.accessible));
  const button = controls.find(c => c.testID === 'live-lock-unlock');
  assert.deepEqual(calls, []);
  button.onPress();
  assert.deepEqual(calls, ['tap']);
});

test('system tools can replace all chrome or reuse the selected tool', () => {
  const bridge = {};
  const deps = {
    ...toolDeps, './sysAppsRoute': routes, './liveAppsNative': {sysApps: bridge},
    './CalcApp': () => 'calc', './ClockApp': () => 'clock', './FilesApp': () => 'files', './SettingsApp': () => 'settings',
  };
  const {props, markup} = host('./LiveSysAppsRoot', 'SysApps', deps);
  assert.equal(markup, 'program');
  assert.equal(props.bridge, bridge);
  assert.equal(renderToStaticMarkup(props.activeTool), props.app);
  assert.equal(props.onBack(), false);
  assert.match(host('./LiveSysAppsRoot', 'SysApps', deps, false).markup, /clock/);
});

test('minus one receives normalized feed data and routes actions through host continuity', async () => {
  const calls = [];
  const {props, markup} = host('../minusone/MinusOneFeedRoot', 'MinusOne', {
    'react-native-svg': {}, './Today': () => 'today', './feedMotion': {},
    '../chat/useMotionAllowed': {useMotionAllowed: () => false},
    '../motion/ProgramRegion': {ProgramRegion: () => 'region'},
    './useFeedContinuity': {useFeedContinuity: () => ({beginAction: () => () => calls.push('settled')})},
    '../liveshell/useLiveData': {useLiveData: () => ({cards: [{id: 'a', label: 'Flight', ui: 'ignore'}], pins: []})},
    '../ui/tokens': {content: {}, surface: {}, main: {}}, './feedModel': feed,
    expo: {requireOptionalNativeModule: () => ({feedAction: async (...args) => { calls.push(args); return null; }})},
  });
  assert.equal(markup, 'program');
  assert.equal(props.updates[0].label, 'Flight');
  assert.equal(props.updates[0].ui, undefined);
  await props.change('pin', props.updates[0].id);
  assert.deepEqual(calls, [['pin', 'a'], 'settled']);
});

test('chat changes presentation and retains the live controller and original thread', () => {
  const controller = {session: {id: 'thread-a'}, draft: 'keep', onSend() {}};
  const deps = {
    'expo-router': {useLocalSearchParams: () => ({})},
    '../components/AgentChatScreen': {AgentChatScreen: p => p.draft},
    '../hooks/useAgentController': {useAgentController: () => controller},
    '../theme/useTakuFonts': {useTakuFonts: () => [true]},
    '../chat/chatTheme': {themedStyles: () => ({}), useChatAppearance: () => 'light'},
    '../chat/InlineButtonRow': {InlinePromptContext: React.createContext(null)},
    '../chat/RouterChatHost': {RouterChatHost: ({children}) => children},
    '../chat/chatRenderers': {useChatCardRenderer: () => null},
    '../native/agent': {launchDraft: () => ''}, '../chat/homeDraft': {},
  };
  const {props, markup} = host('../screens/AgentScreen', 'Chat', deps);
  assert.equal(markup, 'program');
  assert.equal(props.session, controller.session);
  assert.equal(props.onSend, controller.onSend);
  assert.equal(renderToStaticMarkup(props.stockChat), 'keep');
  assert.equal(host('../screens/AgentScreen', 'Chat', deps, false).markup, 'keep');
});

test('five compiled MDX modules replace their own entries and typecheck against the actual native roots', async () => {
  const {default: ts} = await import('typescript');
  const {fileURLToPath} = await import('node:url');
  const {resolve} = await import('node:path');
  const {compileNative} = await import('../../scripts/live-mdx.mjs');
  const root = fileURLToPath(new URL('../../', import.meta.url));
  const config = ts.readConfigFile(resolve(root, 'tsconfig.json'), ts.sys.readFile);
  assert.equal(config.error, undefined);
  const {options} = ts.parseJsonConfigFileContent(config.config, ts.sys, root, {noEmit: true});
  const host = ts.createCompilerHost(options);
  const files = new Map();
  const cases = [
    ['controls', 'Controls', 'liveshell/LiveControlCenterRoot',
      '# {props.copy.battery}\n\n{props.tiles.map(t => <Action key={t.key} label={t.label} onPress={() => props.toggle(t.key)} />)}\n\n<Action label={props.copy.close} onPress={props.close} />'],
    ['lock', 'Lock', 'liveapps/LiveLockCanvasRoot',
      '# {props.time}\n\n<Ink color={props.tokens.ink}>{props.date}</Ink>\n\n<Ink>{props.status.headline}</Ink>'],
    ['application', 'SysApps', 'liveapps/LiveSysAppsRoot',
      '# {props.app}\n\n<Action label={props.text.tab_files} onPress={() => props.go("files")} />\n\n{props.activeTool}'],
    ['assistant', 'Chat', 'screens/AgentScreen',
      '# {props.session?.title}\n\n<TextInput value={props.draft} onChangeText={props.onDraftChange} />\n\n<Action label="Send" onPress={props.onSend} />'],
    ['minusone', 'MinusOne', 'minusone/MinusOneFeedRoot',
      '# {props.labels.pinned}\n\n{props.updates.map(item => <Action key={item.objectId} label={item.label} onPress={() => props.change("pin", item.id)} />)}'],
  ];
  const roots = cases.map(([surface, name, rootFile, mdx]) => {
    files.set(resolve(root, 'src/livemdx', name + '.tsx'), compileNative(surface, mdx));
    return resolve(root, 'src', rootFile + '.tsx');
  });
  const readFile = host.readFile;
  const loaded = new Set();
  host.readFile = file => {
    if (!files.has(file)) return readFile(file);
    loaded.add(file);
    return files.get(file);
  };
  const program = ts.createProgram(roots, options, host);
  assert.deepEqual(loaded, new Set(files.keys()), 'every root resolves its real entry');
  const diagnostics = ts.getPreEmitDiagnostics(program);
  assert.equal(diagnostics.length, 0, ts.formatDiagnostics(diagnostics, host));
});

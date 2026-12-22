import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import test from 'node:test';
import {compileFunction} from 'node:vm';
import {transformSync} from '@swc/core';
import * as contract from './desktopContract.ts';

const clock = {packageName: 'demo.clock', activityName: 'Main', iconUri: 'file:///clock.png', label: 'Clock'};
const other = {packageName: 'demo.other', activityName: 'Other', iconUri: null, label: 'Other'};

// Load only the trusted host, never a generated module. Simulate the loaded
// session with an in-memory app catalog and capture its actual press callbacks.
function loadedHost(options) {
  const input = readFileSync(new URL('./PersonalDesktop.tsx', import.meta.url), 'utf8');
  const {code} = transformSync(input, {
    swcrc: false, configFile: false, module: {type: 'commonjs'},
    jsc: {target: 'es2022', parser: {syntax: 'typescript', tsx: true}, transform: {react: {runtime: 'automatic'}}},
  });
  const calls = [], buttons = [], images = [], strings = [];
  const home = {launchApp: async (...args) => { calls.push(args); return {ok: true}; }};
  const native = {
    View: ({children}) => children,
    Image: props => { images.push(props); return null; },
    Pressable: props => { buttons.push(props); return props.children; },
    Text: ({children}) => { strings.push(children); return null; },
    StyleSheet: {create: s => s, absoluteFill: {position: 'absolute'}},
    FlatList: () => null, Modal: () => null,
  };
  const load = createRequire(import.meta.url);
  const react = load('react');
  const deps = {
    'react/jsx-runtime': load('react/jsx-runtime'), 'react-native': native,
    'react': {...react, useState(value) {
      return react.useState(Array.isArray(value) ? [clock, other] : value === null ? {} : value);
    }},
    './HomeBridge': {home}, './desktopContract': contract,
    '../liveshell/designTokens': {touch:48, safeArea:{top:0, bottom:0}, surface:{}, text:{onLight:{}, onDark:{}}},
    '@react-native-async-storage/async-storage': {},
  };
  const exports = {};
  compileFunction(code, ['exports', 'require'])(exports, name => deps[name]);
  let exposed;
  const Program = props => {
    exposed = props;
    return react.createElement(react.Fragment, {}, react.createElement(props.Wallpaper),
      ...[...props.apps, {packageName: 'missing.app'}].map(app => react.createElement(props.Shortcut, {
        id: app.packageName, key: app.packageName, label: app.packageName === clock.packageName ? '时钟' : undefined,
      })));
  };
  if (options.ownsCanvas) Program.ownsCanvas = true;
  load('react-dom/server').renderToStaticMarkup(react.createElement(exports.default, {scope: 'test', Program, ...options}));
  return {exposed, calls, buttons, images, strings};
}

test('any installed app gets an interactive shortcut with an optional custom label', () => {
  const wallpaper = 'data:image/jpeg;base64,/9j/2Q==';
  const {calls, buttons, images, strings, exposed} = loadedHost({wallpaper});
  assert.deepEqual(exposed.apps, contract.desktopApps([clock, other]));
  assert.deepEqual(calls, []);
  assert.deepEqual(strings, ['时钟', 'O', 'Other', '全部应用']);
  assert.equal(images[0].source.uri, wallpaper);
  assert.equal(images[0].pointerEvents, 'none');
  assert.equal(images[0].accessible, false);
  assert.equal(images[0].resizeMode, 'cover');
  assert.equal(images[1].source.uri, clock.iconUri);
  assert.deepEqual(buttons.map(b => b.accessibilityLabel), ['时钟', 'Other', undefined]);
  buttons[0].onPress();
  buttons[1].onPress();
  assert.deepEqual(calls, [[clock.packageName, clock.activityName], [other.packageName, other.activityName]]);
});

test('desktops retain catalog, drawer, launch and storage operations and use the bundled wallpaper by default', () => {
  const {exposed, images, calls} = loadedHost({});
  assert.deepEqual(images.map(image => image.source.uri), ['asset:/feed/home/wallpaper.jpg', clock.iconUri]);
  assert.equal(typeof exposed.openAllApps, 'function');
  assert.equal(typeof exposed.saveData, 'function');
  assert.deepEqual(exposed.data, {});
  assert.deepEqual(exposed.apps, contract.desktopApps([clock, other]));
  exposed.openApp(other.packageName);
  assert.deepEqual(calls, [[other.packageName, other.activityName]]);
});

test('a full MDX document chooses the only visible drawer entry and its own layout', () => {
  const {exposed, strings, buttons} = loadedHost({ownsCanvas:true, bottomInset:24});
  assert.equal(strings.includes('全部应用'), false);
  assert.equal(buttons.length, 2);
  assert.equal(exposed.bottomInset, 24);
  assert.equal(typeof exposed.openAllApps, 'function');
});

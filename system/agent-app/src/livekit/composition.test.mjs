// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {compileFunction} from 'node:vm';
import * as jsx from 'react/jsx-runtime';
import {transformSync} from '@swc/core';
import * as tokens from '../liveshell/designTokens.ts';

const {code} = transformSync(readFileSync(new URL('./composition.tsx', import.meta.url), 'utf8'), {
  swcrc: false, configFile: false, module: {type: 'commonjs'},
  jsc: {target: 'es2022', parser: {syntax: 'typescript', tsx: true}, transform: {react: {runtime: 'automatic'}}},
});

const flatten = style => Object.assign({}, ...[style].flat(Infinity).filter(Boolean));
function load(hooks = {}, AppState = {}) {
  const deps = {
    react: {createContext:()=>({Provider:'Context'}),useContext:()=>hooks.material??'paper',...hooks}, './material':{MaterialBackdrop:'backdrop'}, 'react/jsx-runtime': jsx, '../liveshell/designTokens': tokens,
    'react-native': {AppState, View: 'View', Pressable: 'Pressable', Text: 'Text', StyleSheet: {create: x => x, flatten}},
  };
  const kit = {};
  compileFunction(code, ['exports', 'require'])(kit, name => deps[name]);
  return kit;
}

test('flows preserve arbitrary child order and allow independent sizing and alignment', () => {
  const {Stack, Row} = load();
  const children = ['first', 'second', 'third'];
  const stack = Stack({children, gap: 0, align: 'end', grow: true, spread: true});
  assert.equal(stack.props.children, children);
  assert.deepEqual(flatten(stack.props.style), {
    flexDirection: 'column', gap: 0, alignItems: 'flex-end', justifyContent: 'space-between', flexGrow: 1, flexBasis: 'auto', flexWrap: undefined, maxWidth: '100%',
  });
  const defaultRow = flatten(Row({children}).props.style);
  assert.equal(defaultRow.flexWrap, 'wrap');
  const card = flatten(load().Tile({children, grow:true, style:{flex:1}}).props.style);
  assert.equal(card.flexBasis, 'auto');
  assert.equal(card.flex, undefined);
  assert.equal(card.flexGrow, 1);
  const row = flatten(Row({children, style: [{gap: 12}, {flexWrap: 'wrap'}]}).props.style);
  assert.equal(row.flexDirection, 'row');
  for (const spread of ['evenly', 'around', 'between']) {
    assert.equal(flatten(Row({children, spread}).props.style).justifyContent, 'space-' + spread);
  }
  assert.equal(row.alignItems, 'center');
  assert.equal(row.flexWrap, 'wrap');
  assert.equal(row.gap, 12);
  assert.equal(row.width, undefined);
});

test('Tile is an unopinionated container until it gets a press handler', () => {
  const {Tile} = load();
  const plain = Tile({children: null});
  assert.equal(plain.type, 'View');
  const style = flatten(plain.props.style);
  assert.equal(style.borderRadius, 28);
  assert.equal(flatten(Tile({children: null, radius: 0}).props.style).borderRadius, 0);
  assert.equal(style.backgroundColor, 'rgba(255,255,255,0.92)');
  assert.equal(style.padding, 20);
  let count = 0;
  const tile = Tile({label: '展开', pad: 0, onPress: () => count++, style: {borderRadius: 10}});
  assert.equal(tile.type, 'Pressable');
  assert.equal(tile.props.accessibilityRole, 'button');
  assert.equal(tile.props.accessibilityLabel, '展开');
  const pressed = flatten(tile.props.style({pressed: true}));
  assert.equal(pressed.padding, 0);
  assert.equal(pressed.borderRadius, 10);
  assert.ok(pressed.minHeight >= 48 && pressed.minWidth >= 48);
  assert.ok(pressed.opacity < 1);
  assert.equal(count, 0);
  tile.props.onPress();
  assert.equal(count, 1);
});

test('Ink keeps line spacing proportional even when a style overrides size', () => {
  const {Ink} = load();
  const plain = flatten(Ink({children: '默认'}).props.style);
  assert.equal(plain.fontSize, 16);
  assert.equal(plain.color, tokens.text.onLight.primary);
  assert.ok(plain.lineHeight > plain.fontSize);
  const ink = Ink({children: '还原', weight: 'bold', color: '#EEE', style: [{fontSize: 40}]});
  assert.equal(ink.props.children, '还原');
  assert.equal(flatten(ink.props.style).lineHeight, 48);
  assert.equal(flatten(ink.props.style).fontWeight, '700');
  assert.equal(flatten(ink.props.style).color, '#EEE');
});

for (const date of [false, true]) {
  test('Now refreshes local ' + (date ? 'date' : 'time') + ' on its boundary and on resume', t => {
    const start = new Date(2026, 11, 31, 23, 59, 58, 750);
    t.mock.timers.enable({apis: ['Date', 'setTimeout'], now: start});
    let state, cleanup, listener;
    const {Now, Ink} = load({
      useState: init => [state ??= init(), value => { state = value; }],
      useEffect: run => { cleanup ??= run(); },
    }, {
      currentState: 'active',
      addEventListener: (_, fn) => { listener = fn; return {remove() { listener = null; }}; },
    });
    const render = () => Ink(Now({date, size: 30, color: '#212121'}).props).props;
    assert.deepEqual(flatten(render().style).fontVariant, ['tabular-nums']);
    assert.equal(flatten(render().style).fontSize, 30);
    assert.equal(flatten(render().style).color, '#212121');
    t.mock.timers.tick(1249);
    assert.equal(render().children, date ? '12月31日 周四' : '23:59');
    t.mock.timers.tick(1);
    assert.equal(render().children, date ? '1月1日 周五' : '00:00');
    const midnight = state;
    t.mock.timers.tick(60_000);
    assert.equal(state === midnight, date);
    listener('background');
    const before = state;
    t.mock.timers.tick(86_400_000);
    assert.equal(state, before);
    listener('active');
    assert.equal(render().children, date ? '1月2日 周六' : '00:01');
    cleanup();
    assert.equal(listener, null);
    const last = state;
    t.mock.timers.tick(86_400_000);
    assert.equal(state, last);
  });
}

test('material changes legibility and never places content for the author', () => {
  const {Ink,Tile} = load({material:'night'});
  assert.equal(flatten(Ink({children:'F',tone:'accent'}).props.style).color, '#8FE6CC');
  assert.equal(flatten(Ink({children:'10:20',size:60}).props.style).fontFamily,'TakuDisplay');
  assert.equal(flatten(Tile({material:'glass'}).props.style).padding,12);
  assert.equal(flatten(Tile({material:'night'}).props.style).backgroundColor,'#14253A');
});

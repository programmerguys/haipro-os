// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {compileFunction} from 'node:vm';
import * as jsx from 'react/jsx-runtime';
import {transformSync} from '@swc/core';

const {code} = transformSync(readFileSync(new URL('./visual.tsx', import.meta.url), 'utf8'), {
  swcrc: false, configFile: false, module: {type: 'commonjs'},
  jsc: {target: 'es2022', parser: {syntax: 'typescript', tsx: true}, transform: {react: {runtime: 'automatic'}}},
});

function load(material = 'paper', width = 320) {
  let key = 0;
  const deps = {
    react: {useState: () => [width], useContext: () => material, useId: () => ':chart-' + (++key) + ':'},
    'react/jsx-runtime': jsx, './composition': {}, '../liveshell/designTokens': {touch: 48},
    'react-native': {View: 'View', Text: 'Text', Pressable: 'Pressable', StyleSheet: {create: x => x}},
    'react-native-svg': {__esModule: true, default: 'Svg', Circle: 'Circle', Path: 'Path', Line: 'Line',
      Defs: 'Defs', Rect: 'Rect', LinearGradient: 'Gradient', Stop: 'Stop'},
  };
  const exports = {};
  compileFunction(code, ['exports', 'require'])(exports, name => deps[name]);
  return (name, props) => {
    const element = exports[name](props);
    return typeof element.type === 'function' ? element.type(element.props) : element;
  };
}

function find(element, type) {
  if (Array.isArray(element)) return element.flatMap(child => find(child, type));
  if (!element?.props) return [];
  return element.type === type ? [element.props] : find(element.props.children, type);
}
const flat = style => Object.assign({}, ...[style].flat(Infinity).filter(Boolean));
const numbers = d => d.match(/-?\d+(?:\.\d+)?(?:e[-+]?\d+)?/g).map(Number);

test('Spark smooths through each sample without overshoot, clipping, or a shared fill ID', () => {
  const render = load('night', 276);
  const chart = render('Spark', {values: [-5, -4, 20, 1, 3, 3], height: 88, active: 2});
  const [area, curve] = find(chart, 'Path');
  const gradient = find(chart, 'Gradient')[0].id;
  assert.equal(curve.stroke, '#8FE6CC');
  assert.equal(area.fill, 'url(#' + gradient + ')');
  const next = render('Spark', {values: [0, 1]});
  assert.notEqual(gradient, find(next, 'Gradient')[0].id);
  const [start, ...cubics] = curve.d.split('C').map(numbers);
  assert.equal(cubics.length, 5);
  let [x, y] = start;
  for (const [ax, ay, bx, by, endX, endY] of cubics) {
    assert.ok(x < ax && ax < bx && bx < endX && endX <= 276);
    assert.ok(Math.min(y, endY) >= 0 && Math.max(y, endY) <= 88);
    for (const value of [ay, by]) assert.ok(value >= Math.min(y, endY) && value <= Math.max(y, endY));
    x = endX; y = endY;
  }
  assert.equal(find(chart, 'Circle')[0].cy, cubics[1][5]);
});

test('chart handles missing data, large magnitudes, constant and isolated observations', () => {
  const render = load();
  for (const values of [[], [1, NaN], [Infinity, 0]]) assert.equal(render('Spark', {values}), null);
  assert.equal(render('Segments', {values: [1, -2]}), null);
  assert.equal(render('Segments', {values: [0, 0]}), null);
  const only = render('Spark', {values: [0]});
  assert.equal(find(only, 'Path').length, 0);
  assert.equal(find(only, 'Circle')[0].cx, 160);
  assert.equal(find(only, 'Circle')[0].cy, 46);
  assert.equal(find(render('Spark', {values: [4, 4]}), 'Circle')[0].cy, 46);
  const extremes = render('Spark', {values: [-Number.MAX_VALUE, 0, Number.MAX_VALUE]});
  for (const path of find(extremes, 'Path')) assert.doesNotMatch(path.d, /NaN|Infinity/);
  assert.equal(find(render('Segments', {values: [Number.MAX_VALUE, Number.MAX_VALUE]}), 'Rect')[0].width, 158.5);
});

test('segments expose actual ratios without inventing a sliver or tap for a zero', () => {
  const calls = [];
  const chart = load()('Segments', {values: [1, 0, 9], active: 0, labels: ['A', 'B', 'C'], onSelect: i => calls.push(i)});
  const [small, large] = find(chart, 'Rect');
  assert.equal(small.fill, '#146555');
  assert.ok(small.fillOpacity > large.fillOpacity);
  assert.equal(large.width / small.width, 9);
  assert.equal(large.x + large.width, 320);
  assert.equal(chart.props.accessibilityRole, 'adjustable');
  assert.equal(chart.props.accessibilityLabel, 'A · 1');
  assert.ok(flat(chart.props.style({pressed: false})).minHeight >= 48);
  chart.props.onPress({nativeEvent: {locationX: 10}});
  chart.props.onPress({nativeEvent: {locationX: 40}});
  chart.props.onAccessibilityAction({nativeEvent: {actionName: 'increment'}});
  chart.props.onAccessibilityAction({nativeEvent: {actionName: 'decrement'}});
  assert.deepEqual(calls, [0, 2, 2]);
});

test('dense curves select by position or accessibility and labels stay inside the plot', () => {
  const values = Array.from({length: 20}, (_, i) => i);
  const labels = values.map(String);
  const taps = [];
  const chart = load('paper', 208)('Spark', {values, active: 9, labels, color: '#D04823', onSelect: i => taps.push(i)});
  assert.equal(find(chart, 'Path')[1].stroke, '#D04823');
  chart.props.onPress({nativeEvent: {locationX: 0}});
  chart.props.onPress({nativeEvent: {locationX: 208}});
  chart.props.onAccessibilityAction({nativeEvent: {actionName: 'decrement'}});
  assert.deepEqual(taps, [0, 19, 8]);
  const axis = find(chart, 'Text');
  assert.ok(axis.some(row => row.children === '9'));
  let next = 0;
  for (const row of axis) {
    const {left, width} = flat(row.style);
    assert.ok(left >= next && left + width <= 208);
    next = left + width;
  }
});

test('Dial respects limits and material, reports the supplied label, and keeps invalid data unknown', () => {
  const render = load('night');
  const props = {value: 16, max: 10, size: 128, label: 'A', caption: 'B'};
  const dial = render('Dial', props);
  assert.equal(flat(dial.props.style).width, 128);
  assert.equal(dial.props.accessibilityLabel, 'A · B');
  assert.deepEqual(dial.props.accessibilityValue, {min: 0, now: 10, max: 10});
  assert.equal(find(dial, 'Path')[2].stroke, '#8FE6CC');
  assert.equal(find(dial, 'Path')[0].d.split('M').length - 1, 41);
  assert.equal(find(render('Dial', {...props, value: 0}), 'Path').length, 2);
  const missing = render('Dial', {...props, max: 0});
  assert.deepEqual(missing.props.accessibilityValue, {text: '—'});
  assert.equal(find(missing, 'Circle').length, 0);
});

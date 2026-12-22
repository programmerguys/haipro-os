// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {compileFunction} from 'node:vm';
import * as jsx from 'react/jsx-runtime';
import {transformSync} from '@swc/core';

const {code} = transformSync(readFileSync(new URL('./selection.tsx', import.meta.url), 'utf8'), {
  swcrc: false, configFile: false, module: {type: 'commonjs'},
  jsc: {target: 'es2022', parser: {syntax: 'typescript', tsx: true}, transform: {react: {runtime: 'automatic'}}},
});

const deps = {
  react: {useState: init => [init()]}, 'react/jsx-runtime': jsx,
  'react-native': {
    View: 'View', Text: 'Text', Pressable: 'Pressable',
    StyleSheet: {create: styles => styles, absoluteFill: {position: 'absolute'}},
    Animated: {
      View: 'AnimatedView',
      Value: class {
        constructor(value) { this.value = value; }
        setValue(value) { this.value = value; }
      },
      spring: (value, options) => ({
        start() {
          assert.equal(options.useNativeDriver, true);
          value.setValue(options.toValue);
        },
      }),
    },
  },
  'react-native-svg': {__esModule: true, default: 'Svg', Path: 'Path', Circle: 'Circle'},
};
const compiled = {};
compileFunction(code, ['exports', 'require'])(compiled, name => deps[name]);
const {Choice, Gauge} = compiled;
const style = view => Object.assign({}, ...[view.props.style].flat(Infinity).filter(Boolean));

test('a choice fills its share of the row and delegates state to the caller', () => {
  let taps = 0;
  const props = {label: 'A', icon: 'star', selected: false, onPress: () => taps++};
  const item = Choice(props);
  assert.equal(item.props.accessibilityLabel, 'A');
  assert.equal(item.props.accessibilityRole, 'checkbox');
  assert.equal(item.props.accessibilityState.checked, false);
  assert.equal(style(item).flexBasis, 0);
  assert.equal(style(item).flexGrow, 1);
  assert.ok(style(item).minHeight >= 48);
  const plate = item.props.children;
  const scale = style(plate).transform[0].scale;
  assert.equal(scale.value, 1);
  item.props.onPressIn();
  assert.ok(scale.value < 1);
  item.props.onPressOut();
  assert.equal(scale.value, 1);
  assert.equal(taps, 0);
  item.props.onPress();
  assert.equal(taps, 1);
  assert.equal(item.props.accessibilityState.checked, false);
  assert.equal(style(plate).backgroundColor, '#F0F3F7');
  const checked = Choice({...props, selected: true});
  assert.equal(checked.props.accessibilityState.checked, true);
  const body = checked.props.children;
  const [header, caption] = body.props.children;
  assert.equal(style(body).backgroundColor, '#14253A');
  assert.equal(style(header.props.children[1]).backgroundColor, '#8FE6CC');
  assert.equal(style(caption).color, '#FFFFFF');
  assert.equal(caption.props.children, props.label);
});

test('all ten graphic choices use distinct paths, optional icon leaves the status mark intact', () => {
  const paths = new Set();
  for (const icon of ['id', 'phone', 'cable', 'bag', 'check', 'key', 'star', 'camera', 'headphones', 'card']) {
    const plate = Choice({icon, selected: true}).props.children;
    const path = plate.props.children[0].props.children[0].props.children;
    assert.equal(path.type, 'Path');
    assert.equal(path.props.stroke, '#FFFFFF');
    assert.match(path.props.d, /^M/);
    paths.add(path.props.d);
  }
  assert.equal(paths.size, 10);
  const empty = Choice({label: 'A', selected: true}).props.children.props.children[0].props.children;
  assert.equal(empty[0], null);
  assert.equal(empty[1].props.children.type, 'Svg');
});

test('gauge count, arc length and accessibility read the same fraction', () => {
  const g = Gauge({value: 1, max: 3, size: 52});
  assert.deepEqual(g.props.accessibilityValue, {min: 0, max: 3, now: 1, text: '1/3'});
  assert.equal(g.props.accessibilityRole, 'progressbar');
  for (const checked of [0, 1, 2, 3]) {
    assert.equal(Gauge({value: checked, max: 3}).props.accessibilityLabel, checked + '/3');
  }
  assert.equal(style(g).height, 52);
  const [drawing, label] = g.props.children;
  assert.equal(label.props.children, '1/3');
  const arc = drawing.props.children[1];
  assert.equal(arc.props.strokeDasharray[0], 2 * Math.PI * arc.props.r * (1 / 3));
  assert.equal(arc.props.transform, 'rotate(-90 24 24)');
});

test('empty and full indicators have no stray endpoint and invalid data is not zero progress', () => {
  for (const value of [-1, 0, 9]) {
    const g = Gauge({value, max: 4});
    assert.equal(style(g).width, 48);
    assert.equal(g.props.children[1].props.children, String(value) + '/4');
    const arc = g.props.children[0].props.children[1];
    if (value <= 0) assert.equal(arc, false);
    else assert.equal(arc.props.strokeDasharray, undefined);
  }
  for (const [value, max] of [[1,0],[1,NaN],[Infinity,1]]) {
    const g = Gauge({value, max, size: NaN});
    assert.equal(style(g).width, 48);
    assert.deepEqual(g.props.accessibilityValue, {text: '—'});
    assert.equal(g.props.children[0].props.children[1], false);
  }
});

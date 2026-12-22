// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {compileFunction} from 'node:vm';
import * as jsx from 'react/jsx-runtime';
import {transformSync} from '@swc/core';
import * as tokens from '../liveshell/designTokens.ts';

const {code} = transformSync(readFileSync(new URL('./marks.tsx', import.meta.url), 'utf8'), {
  swcrc: false, configFile: false, module: {type: 'commonjs'},
  jsc: {target: 'es2022', parser: {syntax: 'typescript', tsx: true}, transform: {react: {runtime: 'automatic'}}},
});

const styles = node => Object.assign({}, ...[node.props.style].flat(Infinity).filter(Boolean));
const deps = {
  react: {}, 'react/jsx-runtime': jsx, '../liveshell/designTokens': tokens,
  'react-native': {View:'View', Pressable:'Pressable', Text:'Text', StyleSheet: {create: x => x}},
  'react-native-svg': {__esModule:true, default:'Svg', Path:'Path', Circle:'Circle', Line:'Line'},
};
const api = {};
compileFunction(code, ['exports', 'require'])(api, name => deps[name]);
const {Trail, AppMenu, Badge} = api;

function nodes(el, type) {
  if (!el || typeof el !== 'object') return [];
  if (Array.isArray(el)) return el.flatMap(child => nodes(child, type));
  return [...(el.type === type ? [el] : []), ...nodes(el.props.children, type)];
}

test('Trail stretches its dotted segments only, without a touch or text layer', () => {
  const trail = Trail({color:'#8FE6CC'});
  assert.equal(styles(trail).height, 44);
  assert.equal(styles(trail).flex, 1);
  assert.equal(trail.props.pointerEvents, 'none');
  assert.equal(nodes(trail,'Text').length, 0);
  assert.equal(nodes(trail,'Circle').length, 2);
  assert.equal(nodes(trail,'Line').length, 2);
  for (const c of nodes(trail,'Circle')) {
    assert.equal(c.props.fill, 'none');
    assert.equal(c.props.stroke, '#8FE6CC');
  }
  for (const line of nodes(trail,'Line')) assert.ok(line.props.strokeDasharray.length);
  const [plane] = nodes(trail,'Path');
  assert.equal(plane.props.fill,'#8FE6CC');
  assert.match(plane.props.d,/Z$/);
  const wide = Trail({width:170});
  assert.equal(styles(wide).width,170);
  assert.equal(styles(wide).flex,undefined);
  assert.equal(nodes(wide,'Path')[0].props.d,plane.props.d);
  assert.equal(styles(Trail({width:3})).width,styles(trail).minWidth);
  assert.equal(styles(Trail({width:NaN})).flex,1);
});

test('Trail supports alternate markers and a continuous line without an icon', () => {
  assert.equal(nodes(Trail({icon:'arrow'}),'Path')[0].props.fill,'none');
  assert.equal(nodes(Trail({icon:'dot'}),'Circle').length,3);
  const plain = Trail({icon:'none'});
  assert.equal(nodes(plain,'Line').length,1);
  assert.equal(nodes(plain,'Path').length,0);
  assert.equal(nodes(plain,'Circle').length,2);
});

test('AppMenu matches Shortcut sizing, forwards explicit taps, and has nine distinct dots', () => {
  let count = 0;
  for (const [size, side] of [[44,44], [26,40], [100,64], [NaN,52]]) {
    const button = AppMenu({size, label:'应用列表', onPress:()=>count++});
    assert.equal(button.type,'Pressable');
    assert.equal(button.props.accessibilityRole,'button');
    assert.equal(button.props.accessibilityLabel,'应用列表');
    assert.equal(nodes(button,'Text')[0].props.children,'应用列表');
    const resting = Object.assign({},...button.props.style({pressed:false}));
    assert.equal(resting.width,side+16);
    assert.ok(resting.minHeight>=48);
    const pressed = Object.assign({},...button.props.style({pressed:true}));
    assert.ok(pressed.opacity < 1 && pressed.transform[0].scale < 1);
    const plate = styles(nodes(button,'View')[0]);
    assert.equal(plate.height,side);
    assert.equal(plate.width,side);
    assert.equal(plate.borderRadius,Math.round(side*0.3));
    const dots=nodes(button,'Circle');
    assert.equal(dots.length,9);
    assert.equal(new Set(dots.map(c=>[c.props.cx,c.props.cy].join(','))).size,9);
    assert.equal(count,0);
  }
  const menu=AppMenu({onPress:()=>count++});
  assert.equal(menu.props.accessibilityLabel,'全部应用');
  menu.props.onPress();
  assert.equal(count,1);
});

function luma(hex) {
  return hex.slice(1).match(/../g).reduce((sum, part, i) => {
    const c = parseInt(part, 16)/255;
    return sum+[0.2126,0.7152,0.0722][i]*(c<=0.04045?c/12.92:((c+0.055)/1.055)**2.4);
  },0);
}

test('every Badge tone keeps its supplied label and high contrast', () => {
  for (const tone of ['warm','mint','neutral']) {
    const badge = Badge({tone, label:'已完成'});
    const [label] = nodes(badge,'Text');
    assert.equal(label.props.children,'已完成');
    const bg=luma(styles(badge).backgroundColor), ink=luma(styles(label).color);
    assert.ok((bg+.05)/(ink+.05) >= 7);
    assert.ok((bg+.05)/(luma('#14253A')+.05) >= 4.5);
  }
});

test('a document can provide ordinary words as Badge children', () => {
  assert.equal(Badge({children:'已完成'}).props.children.props.children, '已完成');
});

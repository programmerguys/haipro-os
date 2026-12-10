// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {fusionColors, fusionLineHeight, fusionTokens} from './tokens.ts';

const REPO = path.resolve(import.meta.dirname, '../../../..');
const SPEC = JSON.parse(fs.readFileSync(path.join(REPO, 'spec/fusion/tokens.json'), 'utf8'));
const COLOR = /^(#[0-9A-F]{6}|rgba\(\d{1,3},\d{1,3},\d{1,3},(0(\.\d+)?|1(\.0+)?)\))$/;

function leaves(value, prefix = '') {
  if (value === null || typeof value !== 'object') return [[prefix, value]];
  return Object.entries(value).flatMap(([key, child]) => leaves(child, prefix ? `${prefix}.${key}` : key));
}

test('tokens.ts carries every leaf of spec/fusion/tokens.json, and nothing else', () => {
  const {meta: _meta, ...spec} = SPEC;
  assert.deepEqual(leaves(fusionTokens), leaves(spec));
});

test('every colour token has a light and a dark value, in the same order', () => {
  assert.deepEqual(Object.keys(fusionTokens.color.light), Object.keys(fusionTokens.color.dark));
  assert.deepEqual(Object.keys(fusionTokens.shadow.light), Object.keys(fusionTokens.shadow.dark));
  for (const theme of ['light', 'dark']) {
    for (const [name, value] of Object.entries(fusionColors(theme))) assert.match(value, COLOR, `${theme}.${name}`);
  }
  for (const [name, value] of Object.entries(fusionTokens.notch.color)) assert.match(value, COLOR, `notch.${name}`);
});

test('the three curves are four numbers each and match spec 2.5', () => {
  assert.deepEqual(Object.keys(fusionTokens.motion), ['ease', 'spring', 'drawer']);
  for (const curve of Object.values(fusionTokens.motion)) {
    assert.equal(curve.length, 4);
    for (const point of curve) assert.equal(typeof point, 'number');
  }
  assert.deepEqual(fusionTokens.motion.drawer, [0.22, 1, 0.36, 1]);
});

test('the brand, the notch card radius and the line follow the spec, not the board CSS', () => {
  assert.equal(fusionTokens.color.light.brand, '#FF5A1F');
  assert.equal(fusionTokens.color.dark.brand, '#FF5A1F');
  assert.equal(fusionTokens.notch.geometry.cardRadius, 40);
  assert.deepEqual([fusionTokens.notch.geometry.lineWidth, fusionTokens.notch.geometry.lineHeight, fusionTokens.notch.geometry.lineRadius], [76, 2, 1]);
});

test('line heights: multipliers scale with the size, absolute values stay', () => {
  assert.equal(fusionLineHeight('notchBody'), 27.9);
  assert.equal(fusionLineHeight('notchChip'), 40);
  for (const [name, spec] of Object.entries(fusionTokens.type)) {
    if (name === 'family') continue;
    assert.ok(spec.family in fusionTokens.type.family, `${name}.family`);
  }
});

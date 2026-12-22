// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import test from 'node:test';
import {barHeights, fraction, gridRows, ringPaths, rulerLabels, rulerPaths, rulerStops} from './plotGeometry.ts';

test('fractions never overflow, empty measurements do not gain a minimum visible bar', () => {
  assert.deepEqual([-2, 0, 2.5, 5, 7, NaN, Infinity].map(n => fraction(n, 5)), [0, 0, 0.5, 1, 1, 0, 0]);
  assert.equal(fraction(5, 0), 0);
  assert.deepEqual(barHeights([0, 0, 0], 62), [0, 0, 0]);
  assert.deepEqual(barHeights([1, 4, 2, 0, NaN, -3, Infinity], 60), [15, 60, 30, 0, 0, 0, 0]);
});

test('ruler preserves unsorted custom marks and does not invent numeric labels for omitted endpoints', () => {
  assert.deepEqual(rulerStops(50), [{at: 0, text: '0'}, {at: 1, text: '50'}]);
  assert.deepEqual(rulerStops(50, undefined, ['A', 'B', 'C']),
    [{at: 0, text: 'A'}, {at: 0.5, text: 'B'}, {at: 1, text: 'C'}]);
  assert.deepEqual(rulerStops(50, [40, 10, NaN, -2, 70], ['四', '一', '?', '-', '+']),
    [{at: 0, text: ''}, {at: 0.2, text: '一'}, {at: 0.8, text: '四'}, {at: 1, text: ''}]);
});

test('label boxes stay in bounds and never overlap, even near both ends with large type', () => {
  const labels = ['00:00', '首段', '25%', '中途', '90%', '最后一段', '60:00'];
  const stops = rulerStops(100, [0, 2, 25, 50, 90, 98, 100], labels);
  for (const width of [120, 304, 334, 374]) {
    for (const scale of [1, 1.4, 2]) {
      const rows = rulerLabels(stops, width, scale);
      assert.deepEqual(rows.flat().map(box => box.text).sort(), [...labels].sort());
      for (const row of rows) {
        let end = -4;
        for (const box of row) {
          assert.ok(box.left >= end + 4);
          end = box.left + box.width;
          assert.ok(end <= width);
        }
      }
    }
  }
  const evenlySpaced = rulerLabels(rulerStops(100, undefined, ['00:00', '01:00', '02:00']), 304, 1);
  assert.deepEqual(evenlySpaced[0].map(box => box.align), ['left', 'center', 'right']);
  const time = rulerStops(60, undefined, ['00:00', '00:10', '00:20', '00:30', '00:40', '00:50', '01:00']);
  assert.equal(rulerLabels(time, 294, 1).length, 1);
});

test('cursor and irregular anchors use the same coordinates, with breathing room around the cursor', () => {
  const stops = rulerStops(80, [13, 60]);
  const start = rulerPaths(stops, 0, 324, 32);
  const end = rulerPaths(stops, 1, 324, 32);
  assert.equal(start.cursor, 2);
  assert.equal(start.past, '');
  assert.equal(end.cursor, 322);
  assert.equal(end.future, '');
  const {past, future, cursor} = rulerPaths(stops, 0.47, 324, 32);
  assert.ok(past.includes('M54.00 3.84V28.16'));
  assert.ok(future.includes('M242.00 3.84V28.16'));
  for (const [, x] of past.matchAll(/M([.\d]+)/g)) assert.ok(Number(x) <= cursor - 3.49);
  for (const [, x] of future.matchAll(/M([.\d]+)/g)) assert.ok(Number(x) >= cursor + 3.49);
});

test('ring strokes are distinct concentric lanes with empty, partial and complete arcs', () => {
  assert.deepEqual(ringPaths([], 120), []);
  const [empty, middle, full] = ringPaths([0, 0.5, 1.2], 120);
  assert.equal(empty.fill, '');
  assert.notEqual(middle.fill, middle.track);
  assert.equal(full.fill, full.track);
  const radii = [empty, middle, full].map(({track}) => Number(track.split('A')[1].split(' ')[0]));
  assert.ok(radii[0] + empty.stroke / 2 < 60);
  assert.ok(radii[0] - radii[1] > empty.stroke && radii[1] - radii[2] > empty.stroke);
  assert.ok(radii[2] > empty.stroke / 2);
});

test('aisles replace a gutter without consuming or renumbering cells, including a short final row', () => {
  const rows = gridRows(4, 10, 5, 2, 18);
  assert.deepEqual(rows.map(row => row.map(c => c.index)), [[0, 1, 2, 3], [4, 5, 6, 7], [8, 9, null, null]]);
  for (const row of rows) assert.deepEqual(row.map(c => c.inset), [0, 5, 18, 5]);
  assert.deepEqual(gridRows(3, 3, 6, 3)[0].map(c => c.inset), [0, 6, 6]);
  assert.deepEqual(gridRows(0, 5, 6), []);
  assert.deepEqual(gridRows(3, 0, 6), []);
});

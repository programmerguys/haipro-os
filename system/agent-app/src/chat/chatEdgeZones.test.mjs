// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {MIN_ZONE, chatEdgeZones} from './chatEdgeZones.ts';

const HERE = import.meta.dirname;

/** What the shader does with a zone (EdgeBlurView SHADER `ramp`): 0 sharp … 1 fully blurred and faded. */
function ramp(y, sharp, full) {
  if (sharp < 0) return 0;
  const t = Math.min(1, Math.max(0, (y - sharp) / (full - sharp)));
  return t * t * (3 - 2 * t);
}
const faded = (zones, y) => Math.max(ramp(y, zones.topSharp, zones.topFull), ramp(y, zones.bottomSharp, zones.bottomFull));

// The Pixel 9: 412 × 923 dp, status bar 24 dp, navigation bar 24 dp. A bare-chrome host (its own header above,
// 190 dp here) gives the chat the rest of the screen, its first row 6 dp under the host's top edge.
const screen = 923, statusBar = 24, navigation = 24, BODY_TOP = 6;
const bodyStart = 190;
const hostHeight = screen - bodyStart;
const composerTop = hostHeight - (navigation + 16) - 64;
const bareChat = {contentTop: BODY_TOP, stripShown: false, bareChrome: true, insetTop: statusBar + 12, composerTop, hostBottom: hostHeight};

test('a bare-chrome chat leaves its whole list readable', () => {
  const zones = chatEdgeZones(bareChat);
  assert.ok(zones.topSharp - zones.topFull >= MIN_ZONE, `a top zone with length: ${JSON.stringify(zones)}`);
  assert.deepEqual([zones.topSharp, zones.topFull], [BODY_TOP, 0], 'fades into the chat rectangle\'s own top edge');
  // Every row from the first message down to the composer is sharp and opaque: the Pixel 9 showed only the top 6 dp.
  for (let y = BODY_TOP; y <= composerTop; y += 1) assert.equal(faded(zones, y), 0, `row ${y} dp of ${hostHeight}`);
  assert.ok(hostHeight - BODY_TOP > 400, `the list has the page under the host header: ${hostHeight} dp`);
});

test('the full chat keeps its zones: the status bar above the title row, the Task row under it', () => {
  const full = chatEdgeZones({contentTop: 36 + 56, stripShown: false, bareChrome: false, insetTop: 36, composerTop: 800, hostBottom: 923});
  assert.deepEqual(full, {topSharp: 92, topFull: 36, bottomSharp: 800, bottomFull: 923});
  const strip = chatEdgeZones({contentTop: 136, stripShown: true, bareChrome: false, insetTop: 36, composerTop: 800, hostBottom: 923});
  assert.deepEqual([strip.topSharp, strip.topFull], [148, 128]);
});

test('a zone without length is switched off, never handed to the shader as 0 / 0', () => {
  const zones = chatEdgeZones({contentTop: 0, stripShown: false, bareChrome: true, insetTop: 0, composerTop: 700, hostBottom: 700});
  assert.equal(zones.topSharp, -1);
  assert.equal(zones.bottomSharp, -1);
  for (const y of [0, 1, 350, 699, 700]) assert.equal(faded(zones, y), 0);
});

test('AgentChatScreen hands EdgeBlur these zones and nothing of its own', () => {
  const source = fs.readFileSync(path.join(HERE, '../components/AgentChatScreen.tsx'), 'utf8');
  const blur = source.slice(source.indexOf('<EdgeBlur '), source.indexOf('>', source.indexOf('glass={voice')));
  assert.match(blur, /\{\.\.\.edgeZones\}/);
  assert.doesNotMatch(blur, /top(Sharp|Full)=|bottom(Sharp|Full)=/);
  assert.match(source, /chatEdgeZones\(\{contentTop, stripShown, bareChrome, insetTop: insets\.top, composerTop, hostBottom: hostHeight - space\.bottom\}\)/);
});

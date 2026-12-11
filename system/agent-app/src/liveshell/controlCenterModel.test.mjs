import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {controlCopy, followUp, percent, quickTiles, step, visibleNotifications} from './controlCenterModel.ts';
import {createMockSystemControl, EMPTY_QUICK_STATE} from './SystemControlBridge.ts';

const en = controlCopy('en');

test('every quick switch has a tile; unknown and pending read as such', () => {
  const tiles = quickTiles({...EMPTY_QUICK_STATE, wifi: true, bluetooth: false, pending: ['bluetooth']}, en);
  assert.deepEqual(tiles.map(t => t.key), ['wifi', 'bluetooth', 'flashlight', 'dnd', 'airplane']);
  assert.equal(tiles[0].status, 'On');
  assert.equal(tiles[1].status, 'Turning…');
  assert.equal(tiles[2].status, 'Unavailable');
  assert.equal(controlCopy('zh').dnd, '勿扰');
});

test('levels step within 0-1 and an unknown level never turns into a write', () => {
  assert.equal(step(0.95, 0.1), 1);
  assert.equal(step(0.05, -0.1), 0);
  assert.equal(step(0.3, 0.1), 0.4);
  assert.equal(step(null, 0.1), null);
  assert.equal(percent(0.423, en), '42%');
  assert.equal(percent(null, en), 'Unavailable');
});

test('only needsUser / denied answers with a screen send the user to Settings', () => {
  assert.deepEqual(followUp({ok: false, status: 'needsUser', key: 'wifi', settingsAction: 'android.settings.panel.action.WIFI'}),
    {kind: 'settings', action: 'android.settings.panel.action.WIFI'});
  assert.deepEqual(followUp({ok: false, status: 'unsupported', key: 'wifi'}), {kind: 'none'});
  assert.deepEqual(followUp({ok: true, status: 'applied', key: 'wifi', settingsAction: 'x'}), {kind: 'none'});
  assert.deepEqual(followUp(createMockSystemControl().toggle('wifi')), {kind: 'none'});
});

test('group summaries and empty rows are left out of the shade', () => {
  const base = {packageName: 'p', appLabel: null, subText: null, postTime: 0, category: null, channelId: null, groupKey: null,
    ongoing: false, clearable: true, openable: true, replyable: false, actions: []};
  const rows = visibleNotifications([
    {...base, key: 'a', title: 'A', text: null, groupSummary: false},
    {...base, key: 's', title: 'Summary', text: null, groupSummary: true},
    {...base, key: 'e', title: null, text: '', groupSummary: false},
  ]);
  assert.deepEqual(rows.map(r => r.key), ['a']);
});

test('the root claims only its panel, through a lease, behind an error boundary and the fault guard', () => {
  const root = readFileSync(new URL('./LiveControlCenterRoot.tsx', import.meta.url), 'utf8');
  assert.match(root, /createRegionLease\(/);
  assert.match(root, /installOverlayFaultGuard\(/);
  assert.match(root, /componentDidCatch[\s\S]*reportFault/);
  assert.match(root, /lease\.dispose\(\)/);
  // The full-screen root never takes touches itself: only the claimed panel does.
  assert.match(root, /style=\{styles\.root\} pointerEvents="box-none"/);
  assert.doesNotMatch(root, /expo-router/);
});

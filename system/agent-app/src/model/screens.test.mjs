import assert from 'node:assert/strict';
import test from 'node:test';
import {
  LOCAL_TARGET, containRect, dragToScroll, hasRemoteScreens, keepSelection, normalizedPoint, parseFrame, parseScreenList, problemFor, showsSwitcher, switcherScreens,
} from './screens.ts';
import {workspaceText} from '../i18n/workspaces.ts';

const list = {
  schema: 'haipro.screens/1',
  screens: [
    {target: 'remote:mac-mini', kind: 'remote', label: 'Mac mini', online: true, status: 'online', width: 1512, height: 982,
      capabilities: ['screenshot', 'click', 'type', 'press', 'scroll', 'exec']},
    {target: LOCAL_TARGET, kind: 'local', online: true, status: 'agent', width: 720, height: 1280, capabilities: ['screenshot', 'click']},
    {target: 'remote:macbook-air', label: 'MacBook Air', online: false, status: 'offline', error: 'REMOTE_NODE_UNREACHABLE', capabilities: []},
    {target: 'remote:Bad Node', label: 'x'},
    {target: 'remote:mac-mini', label: 'duplicate'},
    'garbage',
  ],
};

test('screen list: phone first, malformed and duplicate rows dropped, unknown operations ignored', () => {
  const screens = parseScreenList(list);
  assert.deepEqual(screens.map(s => s.target), [LOCAL_TARGET, 'remote:mac-mini', 'remote:macbook-air']);
  assert.deepEqual(screens[1].capabilities, ['screenshot', 'click', 'type', 'press', 'scroll']);
  assert.equal(screens[1].label, 'Mac mini');
  assert.equal(screens[1].width, 1512);
  assert.deepEqual(parseScreenList(null), []);
  assert.deepEqual(parseScreenList({screens: 'x'}), []);
});

test('the switcher stays visible even without remote computers, and puts the phone first', () => {
  const all = parseScreenList(list);
  const phoneOnly = parseScreenList({screens: [list.screens[1]]});
  assert.equal(showsSwitcher(all), true);
  assert.equal(showsSwitcher(phoneOnly), true, 'Phone only: switcher stays visible with empty remote guidance');
  assert.equal(showsSwitcher([]), true);
  assert.equal(hasRemoteScreens(all), true);
  assert.equal(hasRemoteScreens(phoneOnly), false);
  assert.equal(hasRemoteScreens([]), false);
  assert.deepEqual(switcherScreens([]).map(s => s.target), [LOCAL_TARGET]);
  assert.deepEqual(switcherScreens(all).map(s => s.target), [LOCAL_TARGET, 'remote:mac-mini', 'remote:macbook-air']);
  assert.deepEqual(switcherScreens([all[1]]).map(s => s.target), [LOCAL_TARGET, 'remote:mac-mini']);
});

test('offline Mac degrades: listed with its error, selection survives, removal falls back to the phone', () => {
  const screens = parseScreenList(list);
  const air = screens.find(s => s.target === 'remote:macbook-air');
  assert.equal(air.online, false);
  assert.equal(air.error, 'REMOTE_NODE_UNREACHABLE');
  assert.equal(problemFor(air.error), 'offline');
  assert.equal(keepSelection('remote:macbook-air', screens), 'remote:macbook-air', 'An offline Mac stays selected so its state is visible');
  assert.equal(keepSelection('remote:gone', screens), LOCAL_TARGET, 'A Mac no longer configured falls back to the phone');
  assert.equal(keepSelection(LOCAL_TARGET, []), LOCAL_TARGET);
});

test('problems: permission, not enabled, busy, failed', () => {
  assert.equal(problemFor('REMOTE_CALL_REJECTED:SCREEN_PERMISSION_REQUIRED'), 'permission');
  assert.equal(problemFor('SCREEN_NODE_NOT_ENABLED'), 'notEnabled');
  assert.equal(problemFor('REMOTE_NODE_TIMEOUT'), 'offline');
  assert.equal(problemFor('BUSY'), 'busy');
  assert.equal(problemFor('SCREEN_IMAGE_INVALID'), 'failed');
});

test('normalized click: the touch is mapped through the contain-fit picture', () => {
  // A 16:10 Mac picture in a 390x600 portrait canvas: letterboxed top and bottom.
  const view = {width: 390, height: 600}, image = {width: 1024, height: 640};
  const rect = containRect(view, image);
  assert.equal(rect.width, 390);
  assert.equal(rect.height, 243.75);
  assert.equal(rect.y, (600 - 243.75) / 2);
  assert.deepEqual(normalizedPoint({x: 195, y: 300}, view, image), {x: 0.5, y: 0.5});
  assert.deepEqual(normalizedPoint({x: 0, y: rect.y}, view, image), {x: 0, y: 0});
  assert.deepEqual(normalizedPoint({x: 390, y: rect.y + rect.height}, view, image), {x: 1, y: 1});
  assert.deepEqual(normalizedPoint({x: 97.5, y: rect.y + rect.height / 3}, view, image), {x: 0.25, y: 0.3333}, 'Four decimals');
  assert.equal(normalizedPoint({x: 195, y: 10}, view, image), null, 'A tap on the letterbox clicks nothing');
  assert.equal(normalizedPoint({x: 195, y: 300}, {width: 0, height: 0}, image), null, 'Before layout nothing is clicked');
  // A tall phone picture in a wide canvas: pillarboxed left and right.
  assert.deepEqual(normalizedPoint({x: 200, y: 100}, {width: 400, height: 200}, {width: 720, height: 1280}), {x: 0.5, y: 0.5});
  assert.equal(normalizedPoint({x: 10, y: 100}, {width: 400, height: 200}, {width: 720, height: 1280}), null);
});

test('drag to scroll: touch-screen direction, dominant axis, slop and clamp', () => {
  assert.deepEqual(dragToScroll(2, -5), {dx: 0, dy: 0}, 'Inside the slop it is a tap');
  assert.deepEqual(dragToScroll(0, -96), {dx: 0, dy: 4}, 'Dragging up shows what is further down');
  assert.deepEqual(dragToScroll(3, 48), {dx: 0, dy: -2});
  assert.deepEqual(dragToScroll(-72, 10), {dx: 3, dy: 0});
  assert.deepEqual(dragToScroll(0, -100_000), {dx: 0, dy: 50});
});

test('frames: only vouched JPEG/PNG base64 becomes an image', () => {
  const frame = parseFrame({mime: 'image/jpeg', data: '/9j/4AAQ', width: 960, height: 623, capturedAt: 5});
  assert.equal(frame.uri, 'data:image/jpeg;base64,/9j/4AAQ');
  assert.equal(frame.width, 960);
  assert.equal(parseFrame({mime: 'text/html', data: 'PGh0bWw+', width: 1, height: 1}), null);
  assert.equal(parseFrame({mime: 'image/png', data: 'javascript:alert(1)', width: 1, height: 1}), null);
  assert.equal(parseFrame({mime: 'image/png', data: 'iVBORw0K', width: 0, height: 1}), null);
});

test('workspace copy names the screens in both languages', () => {
  for (const language of ['zh', 'en']) {
    const t = workspaceText(language);
    for (const key of ['phoneScreen', 'computerScreen', 'noRemoteScreens', 'checkingRemoteScreens', 'screens', 'remoteOffline', 'remotePermission', 'remoteNotEnabled', 'remoteFailed', 'typePlaceholder',
      'send', 'keyEnter', 'keyEscape', 'keyBackspace', 'refreshScreen', 'remoteHint', 'liveUpdating']) assert.ok(t(key).length > 0, `${language} ${key}`);
  }
  assert.equal(workspaceText('zh')('phoneScreen'), '手机后台屏');
  assert.equal(workspaceText('zh')('computerScreen'), '电脑屏幕');
  assert.equal(workspaceText('en')('computerScreen'), 'Computer screen');
  assert.equal(workspaceText('zh')('noRemoteScreens'), '未发现已开启远程屏幕的电脑');
});

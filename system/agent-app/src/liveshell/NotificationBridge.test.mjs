import assert from 'node:assert/strict';
import test from 'node:test';
import {
  createMockNotificationBridge, createNotificationBridge, decodeSnapshot, EMPTY_SNAPSHOT, MAX_REPLY_CHARS, NOTIF_CHANGED_EVENT,
} from './NotificationBridge.ts';

const wechat = {
  key: '0|com.tencent.mm|1|null|10123', packageName: 'com.tencent.mm', appLabel: 'WeChat', title: 'Alex', text: 'Dinner?',
  subText: null, postTime: 1765400000000, category: 'msg', channelId: 'message', groupKey: 'g', groupSummary: false,
  ongoing: false, clearable: true, openable: true, replyable: true, actions: [{title: 'Reply', replyable: true}],
};

test('a missing module answers an empty, unavailable snapshot and UNAVAILABLE actions', () => {
  for (const native of [null, undefined, {}]) {
    const notif = createNotificationBridge(native);
    assert.equal(notif.available(), false);
    assert.deepEqual(notif.listActive(), EMPTY_SNAPSHOT);
    assert.deepEqual(notif.open('k'), {ok: false, code: 'NOTIF_UNAVAILABLE'});
    assert.deepEqual(notif.reply('k', 'hi'), {ok: false, code: 'NOTIF_UNAVAILABLE'});
    assert.equal(notif.permissionGranted(), false);
    notif.onChanged(() => {})();
  }
});

test('without permission the snapshot is empty even if native sent rows', () => {
  const snapshot = decodeSnapshot({permissionGranted: false, connected: true, notifications: [wechat]});
  assert.deepEqual(snapshot, {available: true, permissionGranted: false, connected: true, notifications: []});
});

test('rows are decoded defensively and broken rows are dropped', () => {
  const snapshot = decodeSnapshot({
    permissionGranted: true, connected: true,
    notifications: [wechat, {key: '', packageName: 'x'}, {packageName: 'x'}, 'junk', {...wechat, key: 'b', postTime: 'soon', ongoing: 'yes', actions: [null, {title: 4}]}],
  });
  assert.equal(snapshot.notifications.length, 2);
  assert.deepEqual(snapshot.notifications[0], wechat);
  assert.equal(snapshot.notifications[1].postTime, 0);
  assert.equal(snapshot.notifications[1].ongoing, false);
  assert.deepEqual(snapshot.notifications[1].actions, [{title: '', replyable: false}]);
});

test('actions pass through and native codes survive; throws become NOTIF_FAILED', () => {
  const calls = [];
  const notif = createNotificationBridge({
    listActive: () => ({permissionGranted: true, connected: true, notifications: [wechat]}),
    open: key => { calls.push(['open', key]); return {ok: true}; },
    dismiss: () => ({ok: false, code: 'NOTIF_NOT_CLEARABLE'}),
    reply: (key, text) => { calls.push(['reply', key, text]); return {ok: true}; },
  });
  assert.deepEqual(notif.open(wechat.key), {ok: true, code: null});
  assert.deepEqual(notif.dismiss(wechat.key), {ok: false, code: 'NOTIF_NOT_CLEARABLE'});
  assert.deepEqual(notif.reply(wechat.key, '  on my way '), {ok: true, code: null});
  assert.deepEqual(calls, [['open', wechat.key], ['reply', wechat.key, 'on my way']]);
  assert.deepEqual(notif.reply(wechat.key, '   '), {ok: false, code: 'NOTIF_BAD_TEXT'});
  assert.deepEqual(notif.reply(wechat.key, 'x'.repeat(MAX_REPLY_CHARS + 1)), {ok: false, code: 'NOTIF_BAD_TEXT'});
  assert.deepEqual(notif.open(''), {ok: false, code: 'NOTIF_NOT_FOUND'});
  const broken = createNotificationBridge({listActive: () => { throw new Error('x'); }, open: () => { throw new Error('x'); }});
  assert.deepEqual(broken.listActive(), {...EMPTY_SNAPSHOT, available: true});
  assert.deepEqual(broken.open('k'), {ok: false, code: 'NOTIF_FAILED'});
});

test('onChanged subscribes to the native event and unsubscribes', () => {
  let fire = null;
  let removed = false;
  const notif = createNotificationBridge({addListener: (event, fn) => { assert.equal(event, NOTIF_CHANGED_EVENT); fire = fn; return {remove: () => { removed = true; }}; }});
  let heard = 0;
  const off = notif.onChanged(() => { heard++; });
  fire({version: 3});
  off();
  assert.equal(heard, 1);
  assert.equal(removed, true);
});

test('the mock follows the same rules as native', () => {
  const mock = createMockNotificationBridge([wechat, {...wechat, key: 'music', clearable: false, replyable: false}]);
  let changes = 0;
  mock.onChanged(() => { changes++; });
  assert.equal(mock.dismiss('music').code, 'NOTIF_NOT_CLEARABLE');
  assert.equal(mock.reply('music', 'x').code, 'NOTIF_NO_REPLY');
  assert.ok(mock.reply(wechat.key, 'ok').ok);
  assert.ok(mock.dismiss(wechat.key).ok);
  assert.deepEqual(mock.listActive().notifications.map(n => n.key), ['music']);
  assert.equal(changes, 1);
  const locked = createMockNotificationBridge([wechat], {permissionGranted: false});
  assert.deepEqual(locked.listActive().notifications, []);
  assert.equal(locked.open(wechat.key).code, 'NOTIF_PERMISSION');
});

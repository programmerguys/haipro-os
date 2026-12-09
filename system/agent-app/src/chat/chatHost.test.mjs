import assert from 'node:assert/strict';
import test from 'node:test';
import {APP_SCHEME, attachmentAction, conversationChatHost, minusOneChatHost, routeLink} from './chatHost.ts';
import {redirectSystemPath} from '../native/assistantRoute.ts';

const settle = () => new Promise(resolve => setImmediate(resolve));

test('the -1 page host owns no Back, voice focus, window or IME and keeps its own reading positions', () => {
  const host = minusOneChatHost(async () => {});
  assert.deepEqual({kind: host.kind, focused: host.focused, ownsWindow: host.ownsWindow, ime: host.ime,
    activityFeatures: host.activityFeatures, attachmentPicker: host.attachmentPicker, viewScope: host.viewScope},
  {kind: 'minusOne', focused: false, ownsWindow: false, ime: 'host', activityFeatures: false, attachmentPicker: true, viewScope: 'minus-one'});
});

test('the conversation host is the router stack: unchanged behaviour for the Activity', () => {
  const pushed = [];
  const host = conversationChatHost(route => pushed.push(route), true);
  host.navigate('/system-ai');
  host.navigate({pathname: '/assistant-management', params: {section: 'requests'}});
  assert.deepEqual(pushed, ['/system-ai', {pathname: '/assistant-management', params: {section: 'requests'}}]);
  assert.deepEqual([host.focused, host.ownsWindow, host.ime, host.activityFeatures, host.attachmentPicker, host.viewScope], [true, true, 'activity', true, true, 'chat']);
  assert.equal(conversationChatHost(() => {}, false).focused, false, 'a sub-page pushed over the chat takes Back');
});

test('-1 page routes open the app through its deep links, which the app routes back to the same page', async () => {
  const opened = [];
  const host = minusOneChatHost(async url => { opened.push(url); });
  host.navigate('/system-ai?section=audio');
  host.navigate({pathname: '/assistant-management', params: {section: 'requests', threadId: '', requestKey: 'k1'}});
  host.navigate('/proactive-events');
  host.openConversation();
  await settle();
  assert.deepEqual(opened, ['taku-agent:///system-ai?section=audio', 'taku-agent:///assistant-management?section=requests&requestKey=k1',
    'taku-agent:///proactive-events', APP_SCHEME]);
  assert.equal(redirectSystemPath({path: opened[0], initial: false}), '/system-ai?section=audio');
  assert.equal(redirectSystemPath({path: opened[2], initial: false}), '/proactive-events');
  assert.equal(redirectSystemPath({path: APP_SCHEME, initial: false}), '/');
  for (const route of ['/connect', '/workspaces', '/plugin-market'])
    assert.equal(redirectSystemPath({path: routeLink(route), initial: false}), route);
});

test('a link the system cannot open leaves the page as it is and says so, whether it rejects or throws', async () => {
  let failures = 0;
  minusOneChatHost(() => Promise.reject(new Error('no activity')), () => failures++).navigate('/connect');
  minusOneChatHost(() => { throw new Error('gone'); }, () => failures++).openConversation();
  await settle();
  assert.equal(failures, 2);
});

test('-1 page image, camera and file picks open in place and never hand off to the conversation Activity', () => {
  const opened = [];
  const host = minusOneChatHost(async url => { opened.push(url); });
  for (const choice of ['image', 'camera', 'file']) assert.equal(attachmentAction(host, choice), 'pick', choice);
  assert.equal(attachmentAction(host, 'plugins'), 'mention');
  assert.deepEqual(opened, [], 'no taku-agent:// deep link: it would put MainActivity over Home');
});

test('the conversation Activity keeps its in-place pickers; only a host without them hands off', () => {
  const host = conversationChatHost(() => {}, true);
  for (const choice of ['image', 'camera', 'file']) assert.equal(attachmentAction(host, choice), 'pick', choice);
  assert.equal(attachmentAction(host, 'plugins'), 'mention');
  assert.equal(attachmentAction({attachmentPicker: false}, 'image'), 'openConversation');
  assert.equal(attachmentAction({attachmentPicker: false}, 'plugins'), 'mention');
});

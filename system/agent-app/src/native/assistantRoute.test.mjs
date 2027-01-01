import assert from 'node:assert/strict';
import test from 'node:test';
import {redirectSystemPath} from './assistantRoute.ts';

const open = (path, initial = true) => redirectSystemPath({path, initial});

test('task links retain the original decimal string on cold and warm entry', () => {
  const id = '9223372036854775807';
  assert.equal(open(`taku-agent:///task-detail?taskId=${id}`), `/task-detail?taskId=${id}`);
  assert.equal(open('taku-agent:///task-detail?taskId=017', false), '/task-detail?taskId=017');
});

test('invalid task links land on the readable task error without an ID', () => {
  for (const query of ['', 'taskId=../17', 'taskId=4%ZZ', 'taskId=12&taskId=34', 'taskId=123456789012345678901', 'taskId=17%0a']) {
    assert.equal(open(`taku-agent:///task-detail?${query}`), '/task-detail');
  }
});

test('a computer’s run opens by its ID, and one that is still being handed over by its title and time', () => {
  const taskId = 'dg_0123456789abcdef01234567';
  for (const initial of [true, false]) assert.equal(open(`taku-agent:///remote-task?taskId=${taskId}`, initial), `/remote-task?taskId=${taskId}`);
  const title = '帮我整理 release notes & 发给我';
  assert.equal(open(`taku-agent:///remote-task?title=${encodeURIComponent(title)}&since=1765000000000`),
    `/remote-task?title=${encodeURIComponent(title)}&since=1765000000000`);
  for (const query of ['', 'taskId=dg_..%2fx', 'taskId=dg_ABC', 'title=Only', 'title=x&since=soon', `title=${'x'.repeat(121)}&since=1765000000000`]) {
    assert.equal(open(`taku-agent:///remote-task?${query}`), '/remote-task');
  }
});

test('other assistant links keep their own destinations and validated parameters', () => {
  const threadId = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
  const lease = `threadId=${threadId}&screenKey=task-1234567890abcdef1234&generation=bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb`;
  assert.equal(open('taku-agent:///'), '/');
  assert.equal(open('taku-agent:///system-ai?section=account'), '/system-ai?section=account');
  assert.equal(open('taku-agent:///system-ai?section=audio'), '/system-ai?section=audio');
  assert.equal(open('taku-agent:///system-ai?section=connect'), '/connect');
  assert.equal(open('taku-agent:///connect'), '/connect');
  assert.equal(open('taku-agent://connect'), '/connect');
  assert.equal(open('taku-agent:///system-ai?section=routing'), '/system-ai', 'model groups are gone');
  assert.equal(open('taku-agent:///system-ai?section=constructor'), '/system-ai');
  assert.equal(open(`taku-agent:///workspaces?${lease}`), `/workspaces?${lease}`);
  assert.equal(open('taku-agent://plugin-market'), '/plugin-market');
  // HaiPro's HTML mini-app panel is gone (apps are native APKs): its old link is no longer an assistant route.
  assert.equal(open('taku-agent://mini-apps'), 'taku-agent://mini-apps');
  assert.equal(open('taku-agent://proactive-events'), '/proactive-events');
  assert.equal(open('taku-agent:///proactive-events?source=calendar'), '/proactive-events?source=calendar');
  assert.equal(open('taku-agent:///proactive-events?source=../etc&source=calendar'), '/proactive-events');
  assert.equal(open('taku-agent:///proactive-events?source=Calendar%0a'), '/proactive-events');
  assert.equal(open(`taku-agent:///assistant-suggestion?captureId=${threadId}`), `/assistant-suggestion?captureId=${threadId}`);
  const management = `section=queue&threadId=${threadId}&taskId=42`;
  assert.equal(open(`taku-agent:///assistant-management?${management}`), `/assistant-management?${management}`);
  assert.equal(open('taku-agent:///assistant-management?threadId=invalid&taskId=1%2f2'), '/assistant-management');
});

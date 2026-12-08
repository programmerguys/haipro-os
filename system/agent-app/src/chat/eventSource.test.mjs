import test from 'node:test';
import assert from 'node:assert/strict';
import {
  aliasSource, BRAND_SOURCES, eventRecordHint, eventSourceName, GLYPH_SOURCES, isBrandSource, keywordSource, packageSource,
  resolveEventSource, tagSource, wakeSourceHint,
} from './eventSource.ts';
import {TRIGGER_SOURCES} from '../model/projects.ts';

test('every BotTrigger source resolves to its own icon kind', () => {
  const expected = {lark: 'lark', wechat: 'wechat', notification: 'notification', github: 'github', webhook: 'webhook',
    calendar: 'calendar', delegate: 'delegate', custom: 'custom'};
  assert.deepEqual([...TRIGGER_SOURCES].sort(), Object.keys(expected).sort(), 'the test covers all eight trigger sources');
  for (const source of TRIGGER_SOURCES) assert.equal(resolveEventSource({source}), expected[source], source);
  // The wake text's remote_delegate and string shorthand.
  assert.equal(resolveEventSource('remote_delegate'), 'delegate');
  assert.equal(resolveEventSource('github'), 'github');
});

test('common app packages map to their brand, case-insensitively and across vendor builds', () => {
  const cases = {
    'com.tencent.mm': 'wechat', 'com.tencent.wework': 'wecom', 'com.ss.android.lark': 'lark', 'com.larksuite.suite': 'lark',
    'com.ss.android.lark.kami': 'lark', 'com.larksuite.suite.beta': 'lark', 'com.github.android': 'github', 'com.Slack': 'slack',
    'org.telegram.messenger': 'telegram', 'org.thunderdog.challegram': 'telegram', 'com.whatsapp': 'whatsapp', 'com.whatsapp.w4b': 'whatsapp',
    'com.alibaba.android.rimet': 'dingtalk', 'com.tencent.mobileqq': 'qq', 'com.google.android.gm': 'gmail',
    'com.microsoft.office.outlook': 'mail', 'com.android.email': 'mail', 'com.google.android.apps.messaging': 'sms',
    'com.google.android.calendar': 'calendar', 'com.google.android.dialer': 'call',
  };
  for (const [pkg, kind] of Object.entries(cases)) assert.equal(packageSource(pkg), kind, pkg);
  assert.equal(packageSource('COM.TENCENT.MM'), 'wechat');
  assert.equal(packageSource('com.example.unknown'), null);
  assert.equal(packageSource(''), null);
  assert.equal(packageSource(undefined), null);
});

test('a notification rule shows the app it names, and falls back to the bell', () => {
  assert.equal(resolveEventSource({source: 'notification', appPackage: 'com.tencent.mm'}), 'wechat');
  assert.equal(resolveEventSource({source: 'notification', appPackage: 'com.Slack'}), 'slack');
  assert.equal(resolveEventSource({source: 'notification', appPackage: 'com.example.shop'}), 'notification');
  assert.equal(resolveEventSource({source: 'notification'}), 'notification');
  // The task service's `wechat` family also covers WeCom: the package says which one fired.
  assert.equal(resolveEventSource({source: 'wechat', appPackage: 'com.tencent.wework'}), 'wecom');
});

test('perception tags and Chinese or English display names resolve to the same kinds', () => {
  assert.equal(tagSource('[感知·飞书]'), 'lark');
  assert.equal(tagSource('[感知·微信] 张三: 晚上吃饭吗'), 'wechat');
  assert.equal(tagSource('【感知・企业微信】'), 'wecom');
  assert.equal(tagSource('感知: 钉钉'), 'dingtalk');
  assert.equal(tagSource('[感知·配额]'), 'ambient', 'a tag the table does not know is still perception');
  assert.equal(tagSource('no tag here'), null);
  const names = {
    '飞书': 'lark', Feishu: 'lark', '微信': 'wechat', '企业微信': 'wecom', '钉钉': 'dingtalk', '短信': 'sms', '来电': 'call',
    '通知': 'notification', '手机通知': 'notification', '日程': 'calendar', '日历': 'calendar', '委派': 'delegate', '自定义': 'custom',
    '位置': 'location', '运动': 'motion', '设备': 'device', '电量': 'device', Mac: 'mac', '任务': 'delegate',
  };
  for (const [name, kind] of Object.entries(names)) assert.equal(aliasSource(name), kind, name);
  assert.equal(resolveEventSource({source: 'ambient', label: '[感知·飞书]'}), 'lark');
  assert.equal(resolveEventSource({source: 'ambient', label: 'HaiPro 感知 · 唤醒'}), 'ambient');
  assert.equal(resolveEventSource({source: 'custom', label: 'GitHub PR reviews'}), 'github', 'a general source takes the brand its label names');
  assert.equal(resolveEventSource({source: 'calendar', label: '飞书会议'}), 'calendar', 'a specific source keeps its own icon');
});

test('ambient perception and event bus sources never fall back to a bare icon', () => {
  const cases = {
    sms: 'sms', imessage: 'imessage', mail: 'mail', email: 'mail', call: 'call', location: 'location', location_arrival: 'location',
    motion: 'motion', device: 'device', mac_bridge: 'mac', qq: 'qq', telegram: 'telegram', whatsapp: 'whatsapp', dingtalk: 'dingtalk',
    wecom: 'wecom', task: 'delegate', subagent: 'delegate', ambient: 'ambient', cron: 'schedule', timer: 'schedule', memory_nudge: 'memory',
    thread: 'thread', battery: 'device', network: 'device',
  };
  for (const [source, kind] of Object.entries(cases)) assert.equal(resolveEventSource({source}), kind, source);
});

test('unknown sources take the generic bolt, and keywords match whole words only', () => {
  assert.equal(resolveEventSource({source: 'quota'}), 'generic');
  assert.equal(resolveEventSource({}), 'generic');
  assert.equal(resolveEventSource(null), 'generic');
  assert.equal(resolveEventSource({source: 'zz_unknown', appPackage: 'com.example.app'}), 'notification', 'an app event without a brand is a notification');
  assert.equal(keywordSource('Slacking off'), null);
  assert.equal(keywordSource('企业微信审批'), 'wecom', '企业微信 wins over 微信');
  assert.equal(keywordSource('来自微信'), 'wechat');
});

test('wake frames and event records give the resolver what they know', () => {
  assert.deepEqual(wakeSourceHint({source: 'notification', label: '', eventSource: 'wechat', appPackage: 'com.tencent.mm'}),
    {source: 'wechat', label: '', appPackage: 'com.tencent.mm'});
  assert.equal(resolveEventSource(wakeSourceHint({source: 'calendar', label: 'Meetings in 15 min'})), 'calendar');
  assert.equal(resolveEventSource(eventRecordHint({source: 'notification', matchKey: 'com.tencent.mm', payload: {appName: '微信'}}, 'notification')), 'wechat');
  assert.equal(resolveEventSource(eventRecordHint({source: 'notification', matchKey: '*', payload: {packageName: 'com.ss.android.lark'}}, 'notification')), 'lark');
  assert.equal(resolveEventSource(eventRecordHint({source: 'ambient', matchKey: 'wake', payload: {tag: '[感知·微信]', source: 'wechat'}}, 'ambient')), 'wechat');
  assert.equal(resolveEventSource(eventRecordHint(undefined, 'calendar')), 'calendar');
});

test('display names come from the table in both languages, and the tiers are disjoint', () => {
  assert.equal(eventSourceName('lark', 'zh'), '飞书');
  assert.equal(eventSourceName('lark', 'en'), 'Lark');
  assert.equal(eventSourceName('delegate', 'en'), 'Delegated work');
  for (const kind of [...BRAND_SOURCES, ...GLYPH_SOURCES]) {
    assert.ok(eventSourceName(kind, 'en') && eventSourceName(kind, 'zh'), kind);
  }
  assert.equal(BRAND_SOURCES.filter(kind => GLYPH_SOURCES.includes(kind)).length, 0);
  assert.equal(isBrandSource('github'), true);
  assert.equal(isBrandSource('webhook'), false);
});

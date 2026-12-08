import assert from 'node:assert/strict';
import test from 'node:test';
import {connectTextFor} from '../i18n/connect.ts';
import {
  capabilityLabel, connectEntrySummary, deriveCapabilities, inferDeviceType, isLive,
  mergeConnectNodes, orbitLayout, orbitName, parseRemoteNodes, stateTone, statusLabel, transportLabel,
} from './connect.ts';

test('inferDeviceType maps TVs, Mac mini, laptops, servers, and generic desktops', () => {
  assert.equal(inferDeviceType('xiaomi-tv', '客厅小米电视', [], 'AndroidTV'), 'tv');
  assert.equal(inferDeviceType('living-room', '客厅电视'), 'tv');
  assert.equal(inferDeviceType('media-box', 'Media Box', ['linux'], 'AndroidTV'), 'tv');
  assert.equal(inferDeviceType('apple-tv', 'Apple TV'), 'tv');
  assert.equal(inferDeviceType('activity-node', 'Activity Node'), 'desktop');
  assert.equal(inferDeviceType('mac-mini', 'Mac mini'), 'mac_mini');
  assert.equal(inferDeviceType('macbook-air', 'MacBook Air'), 'laptop');
  assert.equal(inferDeviceType('work-mbp', 'Work Pro'), 'laptop');
  assert.equal(inferDeviceType('prod-vps', 'Ubuntu Box'), 'server');
  assert.equal(inferDeviceType('studio', 'Mac Studio'), 'desktop');
});

test('parseRemoteNodes and mergeConnectNodes preserve platform for TV detection', () => {
  const parsed = parseRemoteNodes({
    configured: true,
    nodes: [
      {
        id: 'xiaomi-tv',
        name: '客厅小米电视',
        platform: 'AndroidTV',
        transport: 'connect',
        tasks: ['screen.screenshot'],
        secretReady: true,
        connect: {registered: true, accountTokenReady: true, session: {active: true}},
      },
    ],
  });
  assert.equal(parsed.nodes[0].platform, 'AndroidTV');
  assert.equal(parsed.nodes[0].label, '客厅小米电视');
  const merged = mergeConnectNodes({remoteNodes: parsed.nodes});
  assert.equal(merged[0].deviceType, 'tv');
  assert.equal(merged[0].status, 'online');
});

test('parseRemoteNodes defensively parses valid nodes and ignores malformed entries', () => {
  const parsed = parseRemoteNodes({
    configured: true,
    nodes: [
      {
        id: 'mac-mini',
        label: 'Mac mini',
        transport: 'connect',
        tasks: ['delegate.start', 'screen.screenshot', 'file.read', 'chat.send'],
        labels: ['always-on', 'arm64'],
        pollSeconds: 30,
        secretReady: true,
        connect: {
          registered: true,
          accountTokenReady: true,
          machineId: 'mini-01',
          session: {active: true, expiresAt: 9999999999},
        },
        poll: {ok: true, at: 1700000000},
      },
      {id: '../bad', label: 'Bad'},
      {id: 'mac-mini', label: 'Duplicate'},
    ],
    errors: ['bad-node: REMOTE_URL_INVALID'],
  });
  assert.equal(parsed.configured, true);
  assert.equal(parsed.nodes.length, 1);
  assert.equal(parsed.nodes[0].id, 'mac-mini');
  assert.equal(parsed.nodes[0].transport, 'connect');
  assert.equal(parsed.nodes[0].sessionActive, true);
  assert.equal(parsed.nodes[0].pollOk, true);
  assert.equal(parsed.errors.length, 1);
});

test('mergeConnectNodes combines remote/nodes, screens/list, and delegates/list with online-first sorting', () => {
  const remote = parseRemoteNodes({
    configured: true,
    nodes: [
      {
        id: 'macbook-air',
        label: 'MacBook Air',
        transport: 'connect',
        tasks: ['delegate.start', 'screen.screenshot'],
        secretReady: true,
        connect: {registered: true, accountTokenReady: true, session: {active: false}},
        poll: {ok: false, error: 'CONNECT_OFFLINE'},
      },
      {
        id: 'mac-mini',
        label: 'Mac mini',
        transport: 'connect',
        tasks: ['delegate.start', 'screen.screenshot', 'file.read', 'chat.send'],
        labels: ['always-on'],
        pollSeconds: 15,
        secretReady: true,
        connect: {registered: true, accountTokenReady: true, session: {active: true}},
      },
      {
        id: 'linux-box',
        label: 'Linux Server',
        transport: 'direct',
        tasks: ['delegate.start'],
        secretReady: false,
      },
    ],
  }).nodes;

  const merged = mergeConnectNodes({
    remoteNodes: remote,
    screens: [
      {
        target: 'remote:mac-mini', kind: 'remote', label: 'Mac mini', online: true,
        status: 'ready', width: 2560, height: 1440, capabilities: ['screenshot', 'click'], error: '',
      },
      {
        target: 'remote:macbook-air', kind: 'remote', label: 'MacBook Air', online: false,
        status: 'offline', width: 0, height: 0, capabilities: [], error: 'NODE_OFFLINE',
      },
    ],
    delegations: [
      {
        taskId: 't1', nodeId: 'mac-mini', nodeLabel: 'Mac mini', title: 'Build',
        promptPreview: '', status: 'running', provider: 'codex', model: 'gpt-5',
        summary: '', createdAtMs: 1000, startedAtMs: 1000, updatedAtMs: 1000, finishedAtMs: 0,
        durationMs: 0, turnCount: 1, startFailed: false, projectId: null, conversationId: null,
      },
    ],
    refreshErrors: [{nodeId: 'macbook-air'}],
  });

  assert.deepEqual(merged.map(n => n.id), ['mac-mini', 'macbook-air', 'linux-box']);
  assert.equal(merged[0].status, 'online');
  assert.equal(merged[0].deviceType, 'mac_mini');
  assert.equal(merged[0].runningTasks, 1);
  assert.equal(merged[0].screenWidth, 2560);
  assert.deepEqual(merged[0].capabilities, ['delegate', 'screen', 'files', 'chat']);
  assert.equal(isLive(merged[0].status), true);
  assert.equal(stateTone(merged[0].status), 'success');

  assert.equal(merged[1].status, 'offline');
  assert.equal(merged[1].deviceType, 'laptop');
  assert.equal(stateTone(merged[1].status), 'muted');

  assert.equal(merged[2].status, 'unconfigured');
  assert.equal(merged[2].deviceType, 'server');
  assert.equal(stateTone(merged[2].status), 'error');
});

test('deriveCapabilities detects delegate, screen, files, chat, and ota', () => {
  assert.deepEqual(deriveCapabilities(['delegate.start', 'file.read', 'ota.apply'], true, 30), [
    'delegate', 'screen', 'files', 'chat', 'ota',
  ]);
  assert.deepEqual(deriveCapabilities([], false, 0), []);
});

test('orbitLayout places all bubbles within canvas bounds and clips long names', () => {
  const layout = orbitLayout(4, 390, 320);
  assert.equal(layout.slots.length, 4);
  for (const slot of layout.slots) {
    assert.ok(slot.x > 0 && slot.x < 390);
    assert.ok(slot.y > 0 && slot.y < 320);
  }
  assert.equal(orbitName('Mac mini'), 'Mac mini');
  assert.equal(orbitName('Very Long Workstation Name'), 'Very Long Wor…');
});

test('bilingual connect copy and entry summary work cleanly in zh and en', () => {
  const zh = connectTextFor('zh');
  const en = connectTextFor('en');
  assert.equal(zh('title'), '设备连接');
  assert.equal(en('title'), 'HaiPro Connect');
  assert.equal(statusLabel('online', 'zh'), '在线');
  assert.equal(statusLabel('offline', 'en'), 'Offline');
  assert.equal(transportLabel('connect', 'zh'), 'HaiPro Connect');
  assert.equal(transportLabel('direct', 'zh'), '直连');
  assert.equal(capabilityLabel('delegate', 'zh'), '委派执行');
  assert.equal(capabilityLabel('screen', 'zh'), '屏幕控制');
  assert.equal(capabilityLabel('files', 'zh'), '文件预览');
  assert.equal(capabilityLabel('chat', 'zh'), '直达消息');

  const nodes = mergeConnectNodes({
    remoteNodes: parseRemoteNodes({
      configured: true,
      nodes: [{
        id: 'mac-mini', label: 'Mac mini', transport: 'connect', tasks: ['delegate.start'],
        secretReady: true, connect: {registered: true, accountTokenReady: true, session: {active: true}},
      }],
    }).nodes,
  });
  assert.equal(connectEntrySummary(nodes, 'zh'), 'Mac mini · 1 台在线');
  assert.equal(connectEntrySummary(nodes, 'en'), 'Mac mini · 1 online');
  assert.equal(connectEntrySummary([], 'zh'), zh('entrySubtitle'));
});

import assert from 'node:assert/strict';
import test from 'node:test';
import {mergeConnectNodes, parseRemoteNodes} from './connect.ts';
import {buildDeviceCardModel} from './deviceCards.ts';

test('buildDeviceCardModel formats online Mac mini card with capabilities and remote screen route', () => {
  const [node] = mergeConnectNodes({
    remoteNodes: parseRemoteNodes({
      configured: true,
      nodes: [{
        id: 'mac-mini',
        label: 'Mac mini',
        transport: 'connect',
        tasks: ['delegate.start', 'screen.screenshot', 'file.read', 'chat.send'],
        labels: ['always-on'],
        pollSeconds: 20,
        secretReady: true,
        connect: {registered: true, accountTokenReady: true, session: {active: true}},
      }],
    }).nodes,
    screens: [{
      target: 'remote:mac-mini', kind: 'remote', label: 'Mac mini', online: true,
      status: 'ready', width: 1920, height: 1080, capabilities: ['screenshot', 'click'], error: '',
    }],
  });

  const zh = buildDeviceCardModel(node, 'zh');
  assert.equal(zh.title, 'Mac mini');
  assert.equal(zh.transportBadge, 'HaiPro Connect');
  assert.match(zh.statusLine, /在线/);
  assert.deepEqual(zh.capabilityChips, ['委派执行', '屏幕控制', '文件预览', '直达消息']);
  assert.match(zh.detailLine, /1920×1080/);
  assert.match(zh.detailLine, /中继已连通/);
  assert.equal(zh.warning, '');
  assert.equal(zh.canOpenRemoteScreen, true);
  assert.equal(zh.remoteScreenRoute, '/workspaces?target=remote%3Amac-mini');

  const en = buildDeviceCardModel(node, 'en');
  assert.match(en.statusLine, /Online/);
  assert.deepEqual(en.capabilityChips, ['Delegated Tasks', 'Remote Screen', 'File Preview', 'Direct Message']);
  assert.match(en.detailLine, /Relay active/);
});

test('buildDeviceCardModel surfaces setup warning when signing secret is missing', () => {
  const [node] = mergeConnectNodes({
    remoteNodes: parseRemoteNodes({
      configured: true,
      nodes: [{
        id: 'dev-box',
        label: 'Dev Linux',
        transport: 'direct',
        tasks: ['delegate.start'],
        secretReady: false,
      }],
    }).nodes,
  });

  const zh = buildDeviceCardModel(node, 'zh');
  assert.equal(zh.transportBadge, '直连');
  assert.equal(zh.warning, '签名密钥未就绪');
  assert.equal(zh.canOpenRemoteScreen, false);
  assert.equal(zh.remoteScreenRoute, '/workspaces');
});

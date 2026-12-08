import type {Language} from './index';

/**
 * Bilingual copy for the HaiPro Connect device management screen, its device cards,
 * and the pairing guide for adding a new Mac or Linux computer.
 */
const en = {
  title: 'HaiPro Connect',
  navTitle: 'Devices',
  entryTitle: 'HaiPro Connect',
  entrySubtitle: 'Manage connected computers & remote screens',
  entrySummaryOnline: '{names} · {online} online',
  entrySummaryConfigured: '{names} · {total} configured',
  back: 'Back',
  refresh: 'Refresh',
  refreshing: 'Refreshing…',
  thisPhone: 'Taku Phone',
  thisPhoneRole: 'This phone · Controller',
  addComputer: 'Connect',
  connectNewTitle: 'Connect a Computer',
  connectNewSubtitle: 'Link a Mac or Linux computer to run tasks, share its screen, and preview files from your phone.',
  step1Title: '1. Start haipro-connect on your computer',
  step1Body: 'Install and launch the haipro-connect daemon on your Mac or Linux machine so it stays reachable over the encrypted relay.',
  step2Title: '2. Register this phone & machine',
  step2Body: 'Pair the machine with your HaiPro Connect account and register its node entry on this phone so signed requests are trusted.',
  step3Title: '3. Refresh to verify',
  step3Body: 'Tap Refresh below. Once online, your computer appears on the orbit with live status, capabilities, and one-tap Remote Screen access.',
  guideTip: 'Credentials and signing keys always stay in system-protected storage and are never displayed in the app.',
  phoneSummary: '{total} computers configured · {online} online',
  phoneSummaryEmpty: 'No computers connected yet. Tap Connect to pair your Mac or Linux machine.',
  allDevices: 'Connected Computers',
  emptyTitle: 'No computers connected',
  emptyBody: 'Connect your Mac mini, MacBook, or Linux workstation to delegate tasks and view screens right from your phone.',
  loadFailed: 'Could not refresh connected devices. Tap Refresh to try again.',
  // Node states
  statusOnline: 'Online',
  statusStandby: 'Standby',
  statusOffline: 'Offline',
  statusUnconfigured: 'Setup needed',
  // Transports
  transportConnect: 'HaiPro Connect',
  transportDirect: 'Direct',
  // Capabilities
  capDelegate: 'Delegated Tasks',
  capScreen: 'Remote Screen',
  capFiles: 'File Preview',
  capChat: 'Direct Message',
  capOta: 'OTA Push',
  // Actions & details
  openRemoteScreen: 'Remote Screen',
  openWorkspaces: 'Screens',
  runningTasks: '{count} running',
  relayActive: 'Relay active',
  relayReady: 'Relay ready',
  pollEvery: 'Poll {seconds}s',
  secretMissing: 'Signing key not ready',
  tokenMissing: 'Connect account token not ready',
  screenResolution: '{w}×{h}',
  lastPollFailed: 'Last sync failed',
} as const;

const zh: Record<keyof typeof en, string> = {
  title: '设备连接',
  navTitle: '设备连接',
  entryTitle: '设备连接',
  entrySubtitle: '管理已连接的电脑与远程屏幕',
  entrySummaryOnline: '{names} · {online} 台在线',
  entrySummaryConfigured: '{names} · 已配置 {total} 台',
  back: '返回',
  refresh: '刷新',
  refreshing: '正在刷新…',
  thisPhone: 'Taku Phone',
  thisPhoneRole: '本机 · 主控',
  addComputer: '连接电脑',
  connectNewTitle: '连接新电脑',
  connectNewSubtitle: '将 Mac 或 Linux 电脑接入 HaiPro Connect，即可在手机上委派任务、查看远程屏幕并预览文件。',
  step1Title: '1. 在电脑上启动 haipro-connect',
  step1Body: '在目标 Mac 或 Linux 电脑上安装并运行 haipro-connect 服务，保持加密中继通道在线。',
  step2Title: '2. 完成设备配对与节点登记',
  step2Body: '将电脑与本机完成 HaiPro Connect 配对并在本机登记节点配置，使双端签名请求互信。',
  step3Title: '3. 回来点按「刷新」确认上线',
  step3Body: '点按下方刷新按钮，电脑上线后会立即出现在星轨画布上，支持一键打开远程屏幕。',
  guideTip: '所有密钥与签名凭证均保存在系统受保护目录中，App 内不展示也不存储明文密钥。',
  phoneSummary: '已配置 {total} 台电脑 · {online} 台在线',
  phoneSummaryEmpty: '还没有接入电脑。点按「连接电脑」查看接入指引。',
  allDevices: '已连接的电脑',
  emptyTitle: '还没有连接电脑',
  emptyBody: '接入 Mac mini、MacBook 或 Linux 工作站后，即可在手机上随时委派任务与操控远程屏幕。',
  loadFailed: '读取设备状态失败，请点按刷新重试。',
  statusOnline: '在线',
  statusStandby: '待命',
  statusOffline: '离线',
  statusUnconfigured: '待配置',
  transportConnect: 'HaiPro Connect',
  transportDirect: '直连',
  capDelegate: '委派执行',
  capScreen: '屏幕控制',
  capFiles: '文件预览',
  capChat: '直达消息',
  capOta: '热更新',
  openRemoteScreen: '远程屏幕',
  openWorkspaces: '屏幕中心',
  runningTasks: '{count} 个任务运行中',
  relayActive: '中继已连通',
  relayReady: '中继就绪',
  pollEvery: '每 {seconds} 秒同步',
  secretMissing: '签名密钥未就绪',
  tokenMissing: 'Connect 账号凭证未就绪',
  screenResolution: '{w}×{h}',
  lastPollFailed: '最近同步失败',
};

export type ConnectTextKey = keyof typeof en;
export type ConnectText = (key: ConnectTextKey, vars?: Record<string, string | number>) => string;

export function connectTextFor(language: Language): ConnectText {
  const table = language === 'zh' ? zh : en;
  return (key, vars) => {
    let text = table[key];
    if (vars) {
      for (const [k, v] of Object.entries(vars)) {
        text = text.replaceAll(`{${k}}`, String(v));
      }
    }
    return text;
  };
}

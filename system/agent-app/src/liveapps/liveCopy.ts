/** UI strings for the lock canvas and live system tools (en / zh). Pure data; tests check both sides match. */
import type {Language} from '../i18n';

const en = {
  // lock canvas
  swipeHint: 'Swipe up to unlock', swipeHintA11y: 'Show the system unlock screen',
  agent_idle: 'Tako is idle', agent_working: 'Tako is working', 'agent_needs-you': 'Tako needs you', agent_offline: 'Tako is offline',
  // tabs
  tab_clock: 'Clock', tab_calc: 'Calc', tab_files: 'Files', tab_settings: 'Live',
  // clock
  stopwatch: 'Stopwatch', timer: 'Timer', world: 'World', start: 'Start', pause: 'Pause', resume: 'Resume', reset: 'Reset', lap: 'Lap',
  lapN: 'Lap {n}', done: 'Done', today: 'Today', yesterday: 'Yesterday', tomorrow: 'Tomorrow', minutesShort: 'min',
  // calc
  calculator: 'Calculator', units: 'Units', currency: 'Currency', swap: 'Swap', clear: 'Clear', del: 'Delete',
  ratesReference: 'Reference rates · {date} · offline', ratesLive: 'Host rates',
  err_EMPTY: '', err_TOO_LONG: 'Too long', err_TOO_DEEP: 'Too deeply nested', err_SYNTAX: 'Check the expression', err_DIV_ZERO: 'Cannot divide by zero',
  err_DOMAIN: 'Out of range', err_OVERFLOW: 'Too large',
  cat_length: 'Length', cat_mass: 'Mass', cat_temperature: 'Temp', cat_data: 'Data',
  // files
  root_workspace: 'Workspace', root_documents: 'Documents', root_downloads: 'Downloads', root_pictures: 'Pictures',
  readOnly: 'Read-only', emptyDir: 'Nothing here', up: 'Up', listFailed: 'Could not open this folder', mockNote: 'Sample data — no file host on this build',
  // settings
  liveSlots: 'Live slots', lockStyle: 'Lock canvas style', theme_swiss: 'Swiss', theme_eink: 'E-ink', theme_noir: 'Noir',
  slot_live: 'Live', slot_trial: 'Trial', slot_native: 'Native', slot_off: 'Off',
  golden: 'Back to native shell', goldenConfirm: 'Tap again to switch every live slot back to native',
  goldenDone: 'Native shell requested', goldenFailed: 'Could not switch: {error}', slotNative: 'Native',
  bridgeMock: 'Host bridge: sample (not on device)', bridgeNative: 'Host bridge: connected',
  noSlots: 'No live slots reported',
};

const zh: typeof en = {
  swipeHint: '向上轻滑，交还系统解锁', swipeHintA11y: '显示系统解锁界面',
  agent_idle: 'Tako 空闲中', agent_working: 'Tako 正在工作', 'agent_needs-you': 'Tako 需要你', agent_offline: 'Tako 未连接',
  tab_clock: '时钟', tab_calc: '计算', tab_files: '文件', tab_settings: '活体',
  stopwatch: '秒表', timer: '倒计时', world: '世界时钟', start: '开始', pause: '暂停', resume: '继续', reset: '重置', lap: '计次',
  lapN: '计次 {n}', done: '时间到', today: '今天', yesterday: '昨天', tomorrow: '明天', minutesShort: '分',
  calculator: '计算器', units: '单位', currency: '汇率', swap: '互换', clear: '清除', del: '删除',
  ratesReference: '参考汇率 · {date} · 离线', ratesLive: '宿主汇率',
  err_EMPTY: '', err_TOO_LONG: '表达式过长', err_TOO_DEEP: '嵌套过深', err_SYNTAX: '请检查表达式', err_DIV_ZERO: '不能除以零',
  err_DOMAIN: '超出定义域', err_OVERFLOW: '数值过大',
  cat_length: '长度', cat_mass: '质量', cat_temperature: '温度', cat_data: '数据',
  root_workspace: '工作区', root_documents: '文档', root_downloads: '下载', root_pictures: '图片',
  readOnly: '只读', emptyDir: '这里是空的', up: '上一级', listFailed: '无法打开此目录', mockNote: '示例数据 —— 当前版本没有文件宿主',
  liveSlots: '活体槽位', lockStyle: '锁屏画布风格', theme_swiss: '瑞士', theme_eink: '墨水屏', theme_noir: '暗黑建筑',
  slot_live: '活体', slot_trial: '试运行', slot_native: '原生', slot_off: '关闭',
  golden: '切回原生黄金壳', goldenConfirm: '再点一次，把所有活体槽位切回原生',
  goldenDone: '已请求切回原生', goldenFailed: '切换失败：{error}', slotNative: '切原生',
  bridgeMock: '宿主桥：示例（非真机）', bridgeNative: '宿主桥：已连接',
  noSlots: '没有上报的活体槽位',
};

export const LIVE_COPY: Readonly<Record<Language, typeof en>> = {en, zh};
export type LiveCopy = typeof en;

export const fill = (template: string, values: Record<string, string | number>): string =>
  template.replace(/\{(\w+)\}/g, (match, key: string) => key in values ? String(values[key]) : match);

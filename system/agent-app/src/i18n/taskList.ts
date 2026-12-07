import type {Language} from './index';

/**
 * Copy for the sidebar's Task list filter (device, origin, order) and for imported conversations: the small mark of
 * the tool a conversation came from, the note above one not yet taken over, and its composer. TAKU's own single chat
 * never shows any of it.
 */
const en = {
  // The filter button and its panel.
  filterSort: 'Filter and sort Tasks', filterSortOn: 'Filter and sort Tasks, a filter or order is on',
  device: 'Device', origin: 'Source', order: 'Order', reset: 'Reset', done: 'Done',
  all: 'All', thisPhone: 'This phone',
  originNative: 'HaiPro', originImported: 'To take over',
  sortRecent: 'Recent first', sortRunning: 'Running first', sortDevice: 'By device',
  selected: 'selected', running: '{count} running',
  // Rows.
  importedFrom: 'Imported from {source}', importedRow: 'imported from {source} on {device}, not taken over yet',
  statusRunning: 'Running', statusFailed: 'Failed',
  // The imported conversation's page.
  banner: 'Imported from {source} ({device}) · Not a HaiPro conversation yet. Sending a message imports its history and carries on in HaiPro.',
  bannerAdopting: 'Importing the history from {source} ({device})…',
  bannerUnsupported: 'Imported from {source} ({device}) · This system can’t take conversations over yet; update HaiPro to continue here.',
  adoptFailed: 'Couldn’t take it over. Your message is back in the box; try again.',
  sendFailed: 'Couldn’t send. Your message is back in the box; try again.',
  loading: 'Reading the conversation…', readFailed: 'This conversation could not be read right now.',
  empty: 'No messages in this conversation yet.', earlierOmitted: 'Earlier messages stay on the computer.',
  composer: 'Message to continue in HaiPro', composerNative: 'Message', send: 'Send', back: 'Back', importedTitle: 'Imported conversation',
  you: 'You', other: 'Note',
};

const zh: typeof en = {
  filterSort: '筛选与排序任务', filterSortOn: '筛选与排序任务，已启用筛选或排序',
  device: '设备', origin: '来源', order: '排序', reset: '重置', done: '完成',
  all: '全部', thisPhone: '本机',
  originNative: 'HaiPro 原生', originImported: '待转化导入',
  sortRecent: '按时间排序', sortRunning: '运行中优先', sortDevice: '按设备分组',
  selected: '已选中', running: '{count} 个运行中',
  importedFrom: '导入自 {source}', importedRow: '导入自 {device} 上的 {source}，尚未转为 HaiPro 会话',
  statusRunning: '运行中', statusFailed: '失败',
  banner: '导入自 {source}（{device}）· 尚未转为 HaiPro 会话，发送消息将自动导入记录并切换至 HaiPro 运行',
  bannerAdopting: '正在从 {source}（{device}）导入记录…',
  bannerUnsupported: '导入自 {source}（{device}）· 当前系统版本暂不支持转为 HaiPro 会话，请更新 HaiPro 后继续',
  adoptFailed: '暂时没能转为 HaiPro 会话，消息已放回输入框，请重试。',
  sendFailed: '没能发送，消息已放回输入框，请重试。',
  loading: '正在读取对话…', readFailed: '暂时读不到这段对话。',
  empty: '这段对话还没有消息。', earlierOmitted: '更早的消息仍保留在电脑上。',
  composer: '发消息，在 HaiPro 继续', composerNative: '发消息', send: '发送', back: '返回', importedTitle: '导入的对话',
  you: '你', other: '备注',
};

export type TaskListText = typeof en;
export const taskListTextFor = (language: Language): TaskListText => language === 'zh' ? zh : en;

import type {Language} from './index';

/**
 * Copy for a Task's process trace (the live steps of a turn and the fold it becomes once the answer is in) and for
 * the sidebar's computer legend. TAKU's own single chat never shows any of it.
 */
const en = {
  thinking: 'Thinking', thought: 'Thought',
  running: 'Running {program}', ran: 'Ran {program}', failedRun: 'Failed {program}', stoppedRun: 'Stopped {program}',
  edited: 'Edited {path}', editedMore: 'Edited {path} +{more} more', editing: 'Editing {path}',
  searching: 'Searching “{query}”', searched: 'Searched “{query}”', searchWeb: 'Searching the web',
  steps: '{count} steps', step: '1 step',
  worked: 'Worked for {duration} · {steps}', workedPlain: 'Worked · {steps}',
  stoppedAfter: 'Stopped after {duration} · {steps}', stoppedPlain: 'Stopped · {steps}',
  failedAfter: 'Didn’t finish · {steps}',
  files: '{count} files', file: '1 file',
  earlier: '{count} earlier steps', showLess: 'Show fewer',
  expandTrace: 'Show the steps of this turn', collapseTrace: 'Hide the steps of this turn',
  live: 'Working', liveFor: 'Working · {duration}',
  output: 'Output', noOutput: 'No output yet.',
  // The sidebar legend and rows.
  thisPhone: 'This phone', allDevices: 'All', computer: 'Computer {n}',
  online: 'online', offline: 'offline', idle: 'no open run',
  remoteRunning: 'Running', remoteQueued: 'Queued', remoteDone: 'Done', remoteFailed: 'Failed', remoteStopped: 'Stopped',
  filterBy: 'Show only Tasks on {name}', clearFilter: 'Show Tasks on every device',
  remoteUnavailable: 'Computers could not be reached; this phone’s Tasks are still listed.',
  // The remote Task page.
  remoteTask: 'Computer task', stop: 'Stop', confirmStop: 'Stop?', stopping: 'Stopping…', stopFailed: 'Try again',
  report: 'Report', noReport: 'No report yet.', notFound: 'The phone no longer has a record of this task.',
  loadFailed: 'This task cannot be read right now. Still trying.', continueHint: 'To give it more work, ask TAKU in your main chat.',
  started: 'Started on {name}', model: 'Model', back: 'Back',
  handing: 'Handing it over to the computer', notHanded: 'No computer has taken this task. The island and TAKU’s chat say what came of it.',
  noRecord: 'The steps of this run could not be read, only its report.',
  unreachable: 'The computer cannot be reached right now. This is what the phone read last.',
};

const zh: typeof en = {
  thinking: '思考中', thought: '已思考',
  running: '正在运行 {program}', ran: '已运行 {program}', failedRun: '{program} 运行失败', stoppedRun: '已停止 {program}',
  edited: '已修改 {path}', editedMore: '已修改 {path} 等 {count} 个文件', editing: '正在修改 {path}',
  searching: '正在搜索「{query}」', searched: '已搜索「{query}」', searchWeb: '正在搜索网页',
  steps: '{count} 步操作', step: '1 步操作',
  worked: '已执行 {steps} · {duration}', workedPlain: '已执行 {steps}',
  stoppedAfter: '已停止 · {steps} · {duration}', stoppedPlain: '已停止 · {steps}',
  failedAfter: '未完成 · {steps}',
  files: '{count} 个文件', file: '1 个文件',
  earlier: '更早的 {count} 步', showLess: '收起',
  expandTrace: '展开这一轮的执行过程', collapseTrace: '收起这一轮的执行过程',
  live: '执行中', liveFor: '执行中 · {duration}',
  output: '输出', noOutput: '暂无输出。',
  thisPhone: '本机', allDevices: '全部', computer: '{n} 号电脑',
  online: '在线', offline: '离线', idle: '暂无运行',
  remoteRunning: '运行中', remoteQueued: '排队中', remoteDone: '已完成', remoteFailed: '失败', remoteStopped: '已停止',
  filterBy: '只看 {name} 上的任务', clearFilter: '显示所有设备上的任务',
  remoteUnavailable: '暂时连不上电脑，本机任务照常显示。',
  remoteTask: '电脑任务', stop: '停止', confirmStop: '确认停止', stopping: '停止中…', stopFailed: '重试停止',
  report: '回报', noReport: '还没有回报。', notFound: '手机上已没有这项任务的记录。',
  loadFailed: '暂时读不到这项任务，正在重试。', continueHint: '要追加工作，请在 TAKU 主会话里告诉它。',
  started: '在 {name} 上开始', model: '模型', back: '返回',
  handing: '正在交给电脑', notHanded: '还没有电脑接下这项任务。结果会显示在灵动岛和会话里。',
  noRecord: '暂时读不到执行过程，这里只有它交回的结果。',
  unreachable: '现在连不上这台电脑，这里是手机最后读到的内容。',
};

export type TaskTraceText = typeof en;
export const taskTraceTextFor = (language: Language): TaskTraceText => language === 'zh' ? zh : en;

/** Fills `{name}` placeholders. */
export function fill(template: string, values: Record<string, string | number>): string {
  return template.replace(/\{(\w+)\}/g, (whole, key: string) => key in values ? String(values[key]) : whole);
}

import type {Language} from './index';
import type {DelegationStatus} from '../model/delegation.ts';

/** Copy for the chat's delegation cards: work TAKU handed to one of the owner's machines. */
const en = {
  status: {queued: 'Queued', running: 'Running', completed: 'Done', failed: 'Failed', cancelled: 'Stopped'} satisfies Record<DelegationStatus, string>,
  stop: 'Stop', confirmStop: 'Stop?', stopping: 'Stopping…', stopFailed: 'Try again',
  defaultModel: 'Default model', noSummary: 'No report yet.', thread: 'T3 thread', machine: 'Machine', task: 'Task', effort: 'Effort',
  expand: 'Show details', collapse: 'Hide details', stopHint: 'Stops this run on the machine',
  on: 'on', unknown: 'Status unknown', lost: 'The phone no longer has a record of this run.',
  turn: (n: number) => `Turn ${n}`, latest: 'Latest', title: 'Task title',
  card: {running: 'Running', queued: 'Queued', took: 'Took', failed: 'Failed', cancelled: 'Stopped', viewRun: 'View run', openHint: 'Opens this run\'s record',
    computer: (n: number, name: string) => n ? `Computer ${n}, ${name}` : name, prompt: 'Prompt', dispatched: 'Dispatched'},
};

const zh: typeof en = {
  status: {queued: '排队中', running: '进行中', completed: '已完成', failed: '失败', cancelled: '已停止'},
  stop: '停止', confirmStop: '确认停止', stopping: '停止中…', stopFailed: '重试停止',
  defaultModel: '默认模型', noSummary: '还没有回报。', thread: 'T3 线程', machine: '机器', task: '任务', effort: '强度',
  expand: '展开详情', collapse: '收起详情', stopHint: '在那台机器上停止这次运行',
  on: '在', unknown: '状态未知', lost: '手机上已没有这次运行的记录。',
  turn: (n: number) => `第 ${n} 轮`, latest: '最新动态', title: '任务',
  card: {running: '运行中', queued: '排队中', took: '耗时', failed: '失败', cancelled: '已停止', viewRun: '点击查看执行记录', openHint: '打开这次运行的执行记录',
    computer: (n: number, name: string) => n ? `${n} 号电脑 ${name}` : name, prompt: '指令', dispatched: '已派发'},
};

export const delegationTextFor = (language: Language): typeof en => language === 'zh' ? zh : en;

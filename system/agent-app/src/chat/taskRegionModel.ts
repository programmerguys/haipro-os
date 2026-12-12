import type {GenUiTree} from '../genui/genuiAstProtocol';
import type {StripTask} from '../model/projects';

export type DetailChoice = 'elapsed' | 'compact' | 'progress';
export type RunTarget = {
  objectRef: string; runRef: string | null; brokerTaskId: string; source: string;
  state: string; startedAt: number; updatedAt: number; progress?: {done: number; total: number} | null;
};
export type Projection = {object: RunTarget; revId: string; capId: string; show: DetailChoice};

export function selectorFor(task: Pick<StripTask, 'origin' | 'taskId' | 'threadId'>) {
  if (task.origin === 'phone' && task.threadId) return {source: 'phone', threadId: task.threadId};
  if (task.origin === 'remote' && task.taskId) return {source: 'delegate', brokerTaskId: task.taskId};
  return null;
}

export function regionTree(model: Projection, now: number, zh: boolean): GenUiTree {
  const item = model.object;
  const active = item.state === 'running' || item.state === 'needs';
  const secs = Math.max(0, Math.floor(((active ? now : item.updatedAt) - item.startedAt) / 1000));
  const elapsed = Math.floor(secs / 60) + ':' + String(secs % 60).padStart(2, '0');
  const progress = item.progress && item.progress.total > 0 ? item.progress.done + ' / ' + item.progress.total : '—';
  const names: Record<string, string> = {running: '进行中', needs: '等你确认', done: '完成', failed: '失败', stopped: '已停止'};
  const text = model.show === 'elapsed' ? (zh ? '用时  ' : 'Elapsed  ') + elapsed
    : model.show === 'progress' ? (zh ? '进度  ' : 'Progress  ') + progress : (zh ? names[item.state] || item.state : item.state);
  const short = model.show === 'compact';
  return {root: 'task', nodes: {
    task: {type: 'Column', props: {gap: 6, style: {background: '#183531', radius: 15, padding: 12}},
      children: short ? ['value'] : ['value', 'source']},
    value: {type: 'Text', props: {text, tone: '#F4FFFB', maxLines: 1}, children: []},
    ...short ? {} : {source: {type: 'Button', props: {label: zh ? '查看任务来源' : 'Inspect source',
      on: {press: {action: 'task.inspect', params: {}}}}, children: []}},
  }};
}

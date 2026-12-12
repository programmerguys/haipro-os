// SPDX-License-Identifier: Apache-2.0
import type {StripTask} from '../model/projects';

export type Display = 'elapsed' | 'progress' | 'compact';
export type EditOptions = {
  kind: 'detail' | 'compare';
  display: Display;
  show: 'differences' | 'all';
  defer: boolean;
};

export const initialOptions: EditOptions = {kind: 'detail', display: 'elapsed', show: 'differences', defer: false};
export const editCapId = (kind: EditOptions['kind']) => kind === 'detail' ? 'task.detail' : 'task.compare';

/** Input is the broker's resolved run, not a strip row, an index or a conversation id. */
export type LiveRun = {
  objectRef: string;
  runRef: string | null;
  source: 'phone' | 'delegate';
  threadId: string;
  title: string;
  brokerTaskId: string;
  carrierTaskId?: string;
  startedAt: number;
  updatedAt: number;
  state: 'running' | 'needs' | 'done' | 'failed' | 'stopped';
  progress?: {done: number; total: number} | null;
};

export type TaskDefinition = {
  schema: 'haipro.live-capability/1'; capId: string; abi: 1;
  targets: {type: 'task'; arity: number; distinctRuns?: boolean};
  steps: {id: string; kind: string; show?: string; equal?: string; coverage?: string; after?: string[]; inputs?: string[]}[];
  notify?: {memberDone: 'inherit' | 'defer'; needs: 'inherit'; failed: 'inherit'; groupDone: 'once'};
  writeSet?: string[]; requires?: string[]; dependsOn?: string[];
};

export type Installed = {revId: string; enabled: boolean; definition: TaskDefinition};
export type Registry = {rootRev: string; active: Record<string, Installed>};
export type Plan = {
  planId: string; planDigest: string; expectedRootRev: string; definition: TaskDefinition;
  scope: string; route: string; requiresReload: boolean; effectCount: number; expiresAtMs: number;
  previous?: Installed;
};
export type Receipt = {activation: string; requestId: string; rootRev: string; detail?: {groupId?: string; revId?: string}};

export function displaySettings(registry: Registry, kind: EditOptions['kind']): EditOptions {
  const detail = registry.active[editCapId('detail')]?.definition.steps.at(-1)?.show;
  const pair = registry.active[editCapId('compare')]?.definition;
  return {kind, display: detail === 'compact' || detail === 'progress' ? detail : 'elapsed',
    show: pair?.steps.at(-1)?.show === 'all' ? 'all' : 'differences', defer: pair?.notify?.memberDone === 'defer'};
}

/** Follow a remote write on clean tabs. Never merge another writer's reminder setting into a
 * comparison the user is still editing, even when a different tab is currently visible. */
export function reconcileEditor(previous: Registry, next: Registry, choices: EditOptions) {
  const before = displaySettings(previous, choices.kind);
  const after = displaySettings(next, choices.kind);
  const detailDirty = choices.display !== before.display;
  const pairDirty = choices.show !== before.show || choices.defer !== before.defer;
  const updated = {
    ...after,
    display: detailDirty ? choices.display : after.display,
    show: pairDirty ? choices.show : after.show,
    defer: pairDirty ? choices.defer : after.defer,
  };
  const changed = (kind: EditOptions['kind']) =>
    previous.active[editCapId(kind)]?.revId !== next.active[editCapId(kind)]?.revId;
  const conflict = (detailDirty && changed('detail') && updated.display !== after.display) ||
    (pairDirty && changed('compare') && (updated.show !== after.show || updated.defer !== after.defer));
  return {updated, conflict};
}

/** Compose an executable declaration. No trigger, side effect or task content is stored in the type. */
export function editDefinition(settings: EditOptions): TaskDefinition {
  const common = {schema: 'haipro.live-capability/1' as const, capId: editCapId(settings.kind), abi: 1 as const};
  if (settings.kind === 'detail') return {...common, targets: {type: 'task', arity: 1},
    steps: [{id: 'view', kind: 'project', show: settings.display}]};
  return {...common, targets: {type: 'task', arity: 2, distinctRuns: true},
    requires: ['task.terminal.v1', 'task.result.v1', 'task.region.v1'], dependsOn: [],
    writeSet: ['task.region.compare', 'group.completion'],
    steps: [
      {id: 'wait', kind: 'allTerminal', inputs: ['left', 'right']},
      {id: 'diff', kind: 'compareClaims', after: ['wait'], coverage: 'full'},
      {id: 'view', kind: 'project', after: ['diff'], show: settings.show, equal: 'oneLine'},
    ],
    notify: {memberDone: settings.defer ? 'defer' : 'inherit', needs: 'inherit', failed: 'inherit', groupDone: 'once'}};
}

export function scopedRuns(items: readonly LiveRun[], tasks: readonly StripTask[], activeThreadId?: string): LiveRun[] {
  const scope = new Set(tasks.filter(task => task.origin === 'phone' && task.threadId).map(task => task.threadId));
  if (activeThreadId) scope.add(activeThreadId);
  const seen = new Set<string>();
  return items.filter(row => {
    if (row.source !== 'phone' || !row.threadId || !scope.has(row.threadId) || !row.objectRef || seen.has(row.objectRef)) return false;
    seen.add(row.objectRef);
    return true;
  });
}

export function initialSelection(rows: readonly LiveRun[], initialTask?: StripTask): string[] {
  if (initialTask?.origin !== 'phone' || !initialTask.threadId) return [];
  const matches = rows.filter(row => row.threadId === initialTask.threadId);
  return matches.length === 1 && matches[0].runRef ? [matches[0].objectRef] : [];
}

export function changeSelection(current: string[], row: LiveRun): string[] {
  if (current.includes(row.objectRef)) return current.filter(key => key !== row.objectRef);
  if (current.length >= 2 || !row.runRef) return current;
  return [...current, row.objectRef];
}

export function bindPair(rows: readonly LiveRun[], selected: readonly string[]) {
  const pair = selected.map(key => rows.find(row => row.objectRef === key));
  const [a, b] = pair;
  if (pair.length !== 2 || !a?.runRef || !b?.runRef) throw new Error('STALE_TARGET');
  if (a.runRef === b.runRef || a.objectRef === b.objectRef ||
      (a.carrierTaskId ?? a.brokerTaskId) === (b.carrierTaskId ?? b.brokerTaskId)) throw new Error('SAME_RUN');
  return [{objectRef: a.objectRef, runRef: a.runRef}, {objectRef: b.objectRef, runRef: b.runRef}];
}

export type EditClient = <T>(operation: string, args?: Record<string, unknown>) => Promise<T>;

/** A preview cannot become a commit by itself. A changed root or digest requires a fresh plan. */
export async function prepareEdit(client: EditClient, settings: EditOptions, root: string, requestId: string): Promise<Plan> {
  const definition = editDefinition(settings);
  const planned = await client<Plan>('plan', {scope: 'type', expectedRootRev: root, requestId, definition});
  const plan = await client<Plan>('preview', {planId: planned.planId, planDigest: planned.planDigest});
  if (!planned.planId || !planned.planDigest || plan.planId !== planned.planId || plan.planDigest !== planned.planDigest ||
      plan.scope !== 'type' || plan.expectedRootRev !== root || plan.effectCount !== 0 ||
      plan.definition.capId !== definition.capId || plan.route !== 'genui' || plan.requiresReload !== false) throw new Error('PLAN_STALE');
  return plan;
}

/** Unknown delivery is resolved by reading this exact request. Never send it twice on a timeout. */
export async function writeEdit(client: EditClient, operation: string, args: Record<string, unknown>, requestId: string) {
  let result: Receipt;
  try { result = await client<Receipt>(operation, {...args, requestId}); }
  catch (error) {
    try { result = await client<Receipt>('receipt', {requestId}); }
    catch { throw error; }
  }
  if (result.requestId !== requestId || result.activation !== 'committed' || !result.rootRev) throw new Error('NOT_CONFIRMED');
  return result;
}

/** The editor previews only observed inputs and declared rules. It never fabricates conclusions. */
export function previewField(run: LiveRun, display: Display, now: number): string | null {
  if (display === 'compact') return run.title || null;
  if (display === 'progress') {
    const p = run.progress;
    if (!p || !Number.isInteger(p.done) || !Number.isInteger(p.total) || p.total <= 0 || p.done < 0 || p.done > p.total) return null;
    return p.done + ' / ' + p.total;
  }
  const end = run.state === 'running' || run.state === 'needs' ? now : run.updatedAt;
  if (!Number.isFinite(run.startedAt) || run.startedAt <= 0 || !Number.isFinite(end) || end < run.startedAt) return null;
  const seconds = Math.floor((end - run.startedAt) / 1000);
  return String(Math.floor(seconds / 60)).padStart(2, '0') + ':' + String(seconds % 60).padStart(2, '0');
}

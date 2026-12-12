// SPDX-License-Identifier: Apache-2.0
import type {StripTask} from '../model/projects';
import {writeEdit, type EditClient} from './liveEditModel.ts';

export type Member = {
  threadId: string; turnId: string; brokerTaskId: string; title: string; runRef: string;
  state: 'running' | 'needs' | 'done' | 'failed' | 'stopped' | 'unavailable';
};
export type Evidence = {key: string; left: unknown; right: unknown; equal: boolean};
export type Group = {
  groupId: string;
  phase: 'waiting' | 'finished' | 'partial' | 'stopped';
  generation: number;
  createdAtMs: number;
  expiresAtMs: number;
  members: Member[];
  summary: string;
  show: 'all' | 'differences';
  deferDone: boolean;
  detached?: boolean;
  previousShow?: 'all' | 'differences';
  basis?: 'claims' | 'exact_text';
  leftDigest?: string;
  rightDigest?: string;
  decision?: 'equal' | 'different' | 'partial' | 'inconclusive';
  evidence?: Evidence[];
  reason?: string;
};
export type GroupIndex = {rootRev: string; groups: Group[]};
export type GroupDetail = {rootRev: string; group: Group; acknowledged: boolean};
export type GroupChange = 'undo' | 'retry' | 'stop' | 'all' | 'differences';

export function visibleThreads(tasks: readonly StripTask[], activeThreadId?: string): Set<string> {
  const threads = new Set<string>();
  for (const task of tasks) {
    if (task.origin === 'phone' && task.threadId) threads.add(task.threadId);
  }
  if (activeThreadId) threads.add(activeThreadId);
  return threads;
}

export function groupInScope(group: Group, threads: ReadonlySet<string>): boolean {
  return Array.isArray(group.members) && group.members.length === 2 &&
    group.members.every(item => !!item?.threadId && threads.has(item.threadId));
}

export type SourcePage = {text: string; offset: number; nextOffset: number | null; runRef: string; sha256: string};
export type SourceTarget = {groupId: string; member: number; runRef: string; digest: string};

/** No thread lookup: the broker resolves and authorizes exactly the original run for every page. */
export async function readSourcePage(client: EditClient, target: SourceTarget, offset: number) {
  const {groupId, member, runRef, digest} = target;
  if (!groupId || !runRef || !digest || (member !== 0 && member !== 1) || !Number.isSafeInteger(offset) || offset < 0) {
    throw new Error('STALE_TARGET');
  }
  const {source} = await client<{source: SourcePage}>('group/get', {groupId, member, offset});
  if (!source || source.runRef !== runRef || source.offset !== offset || typeof source.text !== 'string' ||
      typeof source.sha256 !== 'string' || !/^[a-f0-9]{64}$/.test(source.sha256) ||
      digest !== source.sha256 || !source.text.length ||
      (source.nextOffset !== null && source.nextOffset !== offset + source.text.length)) {
    throw new Error('SOURCE_CHANGED');
  }
  return source;
}

export function groupEvidence(group: Group): Evidence[] {
  if (!Array.isArray(group.evidence)) return [];
  return group.show === 'differences' ? group.evidence.filter(item => !item.equal) : group.evidence;
}

export function evidenceValue(value: unknown): string {
  if (value === null || value === undefined || value === '') return '—';
  return typeof value === 'string' ? value : JSON.stringify(value);
}

/** Fetch the scoped index before acknowledging any detail, including a supplied deep-link id. */
export async function readGroups(client: EditClient, threads: ReadonlySet<string>, target: string | undefined) {
  const index = await client<GroupIndex>('group/get', {});
  const groups = index.groups.filter(group => groupInScope(group, threads)).sort((a, b) => b.createdAtMs - a.createdAtMs);
  if (!target) return {groups, detail: null};
  const selected = groups.find(group => group.groupId === target);
  if (!selected) throw new Error('STALE_TARGET');
  const detail = await client<GroupDetail>('group/get', {groupId: target});
  if (detail.group.groupId !== target || detail.group.generation < selected.generation || !groupInScope(detail.group, threads)) {
    throw new Error('STALE_TARGET');
  }
  return {groups, detail};
}

/** An instance override always names the generation that the owner saw. Never call the source task's cancel API. */
export async function reviseGroup(client: EditClient, nextId: () => string, detail: GroupDetail, change: GroupChange) {
  const {group, rootRev: expectedRootRev} = detail;
  const {groupId, generation: expectedGeneration} = group;
  if (change === 'retry' || change === 'stop') {
    return writeEdit(client, 'group/' + change, {groupId, expectedGeneration, expectedRootRev}, nextId());
  }
  const base = {scope: 'instance', bindingId: groupId, expectedGeneration, expectedRootRev};
  if (change === 'undo') return writeEdit(client, 'undo', base, nextId());
  type EditPlan = typeof base & {planId: string; planDigest: string};
  const plan = await client<EditPlan>('plan', {...base, requestId: nextId(), edit: {stepId: 'view', field: 'show', value: change}});
  if (!plan.planId || !plan.planDigest || plan.scope !== 'instance' || plan.expectedRootRev !== expectedRootRev ||
      plan.expectedGeneration !== expectedGeneration || (plan.bindingId !== undefined && plan.bindingId !== groupId)) {
    throw new Error('PLAN_STALE');
  }
  return writeEdit(client, 'apply', {...base, planId: plan.planId, planDigest: plan.planDigest}, nextId());
}

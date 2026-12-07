/**
 * The sidebar's Task list as the owner chooses to see it: which device (every device, this phone, one computer),
 * which origin (everything, HaiPro's own Tasks, or conversations imported from a computer and not yet taken over),
 * and in which order (most recent activity first — the default —, running first, or grouped by device).
 *
 * The choice lives behind one filter button beside New task; nothing about it takes room in the list itself. Free of
 * React and native imports, so it runs in plain Node tests.
 */
import {computerKind, filterTaskEntries, mergeTaskEntries, shortComputerName, type Computer, type DeviceFilter, type TaskEntry} from './computers.ts';
import {isOpen, type Delegation} from './delegation.ts';
import type {ExternalSession} from './externalSessions.ts';

export type OriginFilter = 'all' | 'native' | 'imported';
export type TaskSort = 'recent' | 'running' | 'device';
export interface TaskListView {device: DeviceFilter; origin: OriginFilter; sort: TaskSort}

export const DEFAULT_VIEW: TaskListView = {device: 'all', origin: 'all', sort: 'recent'};
export const ORIGIN_FILTERS: readonly OriginFilter[] = ['all', 'native', 'imported'];
export const TASK_SORTS: readonly TaskSort[] = ['recent', 'running', 'device'];

/** Whether the list is shown other than as it opens (the filter button then carries its dot). */
export const isDefaultView = (view: TaskListView): boolean =>
  view.device === DEFAULT_VIEW.device && view.origin === DEFAULT_VIEW.origin && view.sort === DEFAULT_VIEW.sort;

/** An imported conversation's row. */
export interface ExternalEntry {kind: 'external'; id: string; at: number; session: ExternalSession; computer: Computer | null}
export type TaskListEntry<T extends {id: string}> = TaskEntry<T> | ExternalEntry;
/** A quiet label above each device's rows when the list is grouped by device. */
export interface GroupRow {kind: 'group'; id: string; computer: Computer | null}
export type TaskListRow<T extends {id: string}> = TaskListEntry<T> | GroupRow;

/** This phone's Tasks, the computers' runs and the imported conversations in one list, newest first. */
export function mergeAllEntries<T extends {id: string; updatedAt: number; activityAt?: number}>(
  local: readonly T[], delegations: readonly Delegation[], externals: readonly ExternalSession[], roster: readonly Computer[], now: number,
): TaskListEntry<T>[] {
  const base: TaskListEntry<T>[] = mergeTaskEntries(local, delegations, roster, now);
  if (!externals.length) return base;
  const computers = new Map(roster.map(computer => [computer.nodeId, computer]));
  const imported: ExternalEntry[] = externals.map(session => ({kind: 'external', id: `session:${session.key}`, at: session.updatedAtMs, session,
    computer: computers.get(session.nodeId) ?? null}));
  return [...base, ...imported].map((entry, order) => ({entry, order}))
    .sort((a, b) => b.entry.at - a.entry.at || a.order - b.order).map(item => item.entry);
}

const nodeOf = (entry: TaskListEntry<{id: string}>): string => entry.kind === 'remote' ? entry.delegation.nodeId
  : entry.kind === 'external' ? entry.session.nodeId : '';

/** Imported and not yet taken over. */
export const isImported = (entry: TaskListEntry<{id: string}>): boolean => entry.kind === 'external' && !entry.session.adopted;

export function filterEntries<T extends {id: string}>(entries: readonly TaskListEntry<T>[], view: Pick<TaskListView, 'device' | 'origin'>): TaskListEntry<T>[] {
  const byOrigin = view.origin === 'all' ? entries : entries.filter(entry => isImported(entry) === (view.origin === 'imported'));
  if (view.device === 'all') return [...byOrigin];
  const external = byOrigin.filter((entry): entry is ExternalEntry => entry.kind === 'external');
  const tasks = filterTaskEntries(byOrigin.filter((entry): entry is TaskEntry<T> => entry.kind !== 'external'), view.device);
  if (view.device === 'local') return tasks;
  const nodeId = view.device.slice('node:'.length);
  const keep = new Set<TaskListEntry<T>>([...tasks, ...external.filter(entry => entry.session.nodeId === nodeId)]);
  return byOrigin.filter(entry => keep.has(entry));
}

/**
 * The rows in the chosen order. `running` puts open work first (this phone's Tasks that are at work or need the
 * owner, the computers' open runs), each part newest first; `device` groups this phone first, then each computer by
 * its number, under a label row when more than one device has rows.
 */
export function sortEntries<T extends {id: string}>(entries: readonly TaskListEntry<T>[], sort: TaskSort, roster: readonly Computer[],
  localActive: (id: string) => boolean = () => false): TaskListRow<T>[] {
  if (sort === 'recent') return [...entries];
  if (sort === 'running') {
    const active = (entry: TaskListEntry<T>) => entry.kind === 'local' ? localActive(entry.id) : entry.kind === 'remote' && isOpen(entry.delegation.status);
    return [...entries.filter(active), ...entries.filter(entry => !active(entry))];
  }
  const rank = new Map(roster.map(computer => [computer.nodeId, computer.number]));
  const groups = new Map<string, TaskListEntry<T>[]>();
  for (const entry of entries) {
    const node = nodeOf(entry);
    groups.set(node, [...groups.get(node) ?? [], entry]);
  }
  const order = [...groups.keys()].sort((a, b) => (a === '' ? -1 : 0) - (b === '' ? -1 : 0)
    || (rank.get(a) ?? Number.MAX_SAFE_INTEGER) - (rank.get(b) ?? Number.MAX_SAFE_INTEGER) || a.localeCompare(b));
  const labelled = order.length > 1;
  return order.flatMap(node => [
    ...labelled ? [{kind: 'group' as const, id: `group:${node || 'local'}`, computer: roster.find(computer => computer.nodeId === node) ?? null}] : [],
    ...groups.get(node)!,
  ]);
}

/** A view whose computer left the roster, or whose origin has nothing left to show, falls back rather than empty the list. */
export function effectiveView(view: TaskListView, roster: readonly Computer[], hasImported: boolean): TaskListView {
  const device = view.device.startsWith('node:') && !roster.some(computer => `node:${computer.nodeId}` === view.device) ? 'all'
    : view.device === 'local' && !roster.length ? 'all' : view.device;
  const origin = view.origin !== 'all' && !hasImported ? 'all' : view.origin;
  return device === view.device && origin === view.origin ? view : {...view, device, origin};
}

/**
 * The roster with every computer that has imported conversations but no HaiPro run yet, renumbered by node ID the
 * same way computerRoster numbers (so `mac-mini` stays 1 whether or not its first row is a run or a conversation).
 */
export function extendRoster(roster: readonly Computer[], sessions: readonly ExternalSession[]): Computer[] {
  const known = new Map(roster.map(computer => [computer.nodeId, computer]));
  const added = new Map<string, string>();
  for (const session of sessions) if (!known.has(session.nodeId) && !added.has(session.nodeId)) added.set(session.nodeId, session.nodeLabel);
  if (!added.size) return [...roster];
  return [...known.keys(), ...added.keys()].sort().map((nodeId, index) => {
    const existing = known.get(nodeId);
    if (existing) return {...existing, number: index + 1};
    const label = added.get(nodeId) || nodeId;
    return {nodeId, label, shortName: shortComputerName(label), kind: computerKind(nodeId, label), number: index + 1, presence: 'unknown' as const, running: 0};
  });
}

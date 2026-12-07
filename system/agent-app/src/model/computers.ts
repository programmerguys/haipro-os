/**
 * The owner's computers as the sidebar's Task list shows them: every machine that has delegated work on this
 * phone, numbered in a stable order (1, 2, …) and drawn as a device glyph (desktop, laptop or server) with its
 * number, so a Task row's `🖥①` matches the legend's `🖥① Mac mini` at a glance. The list itself mixes this phone's
 * Tasks with the computers' delegated runs, newest first, and filters by device.
 *
 * The phone knows a computer through the task service's delegated runs (gateway action `delegates`, operation
 * `list`); a computer that cannot be reached is named in `refreshErrors` and shows offline, and the phone's own
 * Tasks never wait on any of it. Free of React and native imports, so it runs in plain Node tests.
 */
import {isOpen, parseDelegation, type Delegation} from './delegation.ts';

export type ComputerKind = 'desktop' | 'laptop' | 'server';
export type DeviceKind = ComputerKind | 'phone';
export type Presence = 'online' | 'offline' | 'unknown';

export interface Computer {
  nodeId: string;
  /** The owner's own name for it ("Mac mini", "MacBook Air"). */
  label: string;
  /** The legend's short name ("Mac mini", "Air"). */
  shortName: string;
  kind: ComputerKind;
  /** 1-based, stable for the same set of machines. */
  number: number;
  presence: Presence;
  /** Open runs on it now. */
  running: number;
}

/** A desktop unless its names say laptop or server. */
export function computerKind(nodeId: string, label = ''): ComputerKind {
  const names = `${nodeId} ${label}`.toLowerCase();
  if (/\b(server|vps|nas|linux|ubuntu|debian|rack|cloud|ec2|droplet)\b|[-_](srv|vps)\b/.test(names)) return 'server';
  if (/macbook|\bair\b|laptop|notebook|thinkpad|\bmbp\b|\bmba\b|portable/.test(names)) return 'laptop';
  return 'desktop';
}

/** "MacBook Air" → "Air", "MacBook Pro" → "Pro"; anything else as written, at most 12 characters. */
export function shortComputerName(label: string): string {
  const name = label.trim().replace(/^MacBook\s+(?=\S)/i, '');
  return name.length > 12 ? `${name.slice(0, 11)}…` : name;
}

export interface RefreshError {nodeId: string}

/**
 * The computers in `delegate/list` rows, numbered by node ID so the same machines always get the same numbers
 * (`mac-mini` is 1 before `macbook-air` is 2), whatever order their runs arrive in.
 */
export function computerRoster(delegations: readonly Delegation[], refreshErrors: readonly RefreshError[] = []): Computer[] {
  const byId = new Map<string, {label: string; running: number}>();
  for (const delegation of delegations) {
    if (!delegation.nodeId) continue;
    const known = byId.get(delegation.nodeId) ?? {label: '', running: 0};
    if (!known.label && delegation.nodeLabel && delegation.nodeLabel !== delegation.nodeId) known.label = delegation.nodeLabel;
    if (isOpen(delegation.status)) known.running++;
    byId.set(delegation.nodeId, known);
  }
  const unreachable = new Set(refreshErrors.map(error => error.nodeId));
  return [...byId.keys()].sort().map((nodeId, index) => {
    const {label: named, running} = byId.get(nodeId)!;
    const label = named || nodeId;
    return {nodeId, label, shortName: shortComputerName(label), kind: computerKind(nodeId, label), number: index + 1,
      presence: unreachable.has(nodeId) ? 'offline' : running > 0 ? 'online' : 'unknown', running};
  });
}

/** `delegate/list`'s answer: its rows and the machines a refresh could not reach. Untrusted, parsed defensively. */
export function parseRemoteList(value: unknown): {delegations: Delegation[]; refreshErrors: RefreshError[]} {
  const root = value !== null && typeof value === 'object' ? value as Record<string, unknown> : {};
  const rows = Array.isArray(root.tasks) ? root.tasks : [];
  const seen = new Set<string>();
  const delegations: Delegation[] = [];
  for (const row of rows) {
    const delegation = parseDelegation(row);
    if (!delegation || seen.has(delegation.taskId)) continue;
    seen.add(delegation.taskId);
    delegations.push(delegation);
  }
  const errors = Array.isArray(root.refreshErrors) ? root.refreshErrors : [];
  const refreshErrors = errors.map(error => {
    const nodeId = error !== null && typeof error === 'object' ? (error as Record<string, unknown>).nodeId : '';
    return {nodeId: typeof nodeId === 'string' ? nodeId : ''};
  }).filter(error => error.nodeId);
  return {delegations, refreshErrors};
}

/** One row of the sidebar's Task list: a Task on this phone or a computer's delegated run. */
export type TaskEntry<T extends {id: string}> =
  | {kind: 'local'; id: string; at: number; thread: T}
  | {kind: 'remote'; id: string; at: number; delegation: Delegation; computer: Computer | null};

const ms = (value: number) => !(value > 0) ? 0 : value < 100_000_000_000 ? value * 1000 : value;

/** A remote run's place in time: when it ended, else when it began. An open run sorts as of now. */
export const remoteActivity = (delegation: Delegation, now: number): number =>
  isOpen(delegation.status) ? Math.max(now, delegation.startedAtMs) : delegation.finishedAtMs || delegation.startedAtMs;

/**
 * This phone's Tasks and the computers' runs in one list, newest first. Equal times keep this phone's Task first,
 * then the incoming order, so the list never shuffles between polls.
 */
export function mergeTaskEntries<T extends {id: string; updatedAt: number; activityAt?: number}>(
  local: readonly T[], delegations: readonly Delegation[], roster: readonly Computer[], now: number,
): TaskEntry<T>[] {
  // Without computers the list is this phone's own, in the order it came (the broker's newest first).
  if (!delegations.length) return local.map(thread => ({kind: 'local' as const, id: thread.id, at: ms(thread.activityAt || thread.updatedAt), thread}));
  const computers = new Map(roster.map(computer => [computer.nodeId, computer]));
  const entries: {entry: TaskEntry<T>; order: number}[] = [
    ...local.map((thread, order) => ({entry: {kind: 'local' as const, id: thread.id, at: ms(thread.activityAt || thread.updatedAt), thread}, order})),
    ...delegations.map((delegation, order) => ({entry: {kind: 'remote' as const, id: `remote:${delegation.taskId}`, at: remoteActivity(delegation, now),
      delegation, computer: computers.get(delegation.nodeId) ?? null}, order: local.length + order})),
  ];
  return entries.sort((a, b) => b.entry.at - a.entry.at || a.order - b.order).map(item => item.entry);
}

/** The legend's filter: every device, this phone, or one computer. */
export type DeviceFilter = 'all' | 'local' | `node:${string}`;
export const nodeFilter = (nodeId: string): DeviceFilter => `node:${nodeId}`;

/** Tapping the chip that is already on turns the filter off. */
export const toggleDeviceFilter = (current: DeviceFilter, tapped: DeviceFilter): DeviceFilter => current === tapped ? 'all' : tapped;

/** A filter whose computer left the roster shows everything again rather than an empty list. */
export function effectiveFilter(filter: DeviceFilter, roster: readonly Computer[]): DeviceFilter {
  if (!filter.startsWith('node:')) return roster.length || filter === 'all' ? filter : 'all';
  return roster.some(computer => `node:${computer.nodeId}` === filter) ? filter : 'all';
}

export function filterTaskEntries<T extends {id: string}>(entries: readonly TaskEntry<T>[], filter: DeviceFilter): TaskEntry<T>[] {
  if (filter === 'all') return [...entries];
  if (filter === 'local') return entries.filter(entry => entry.kind === 'local');
  const nodeId = filter.slice('node:'.length);
  return entries.filter(entry => entry.kind === 'remote' && entry.delegation.nodeId === nodeId);
}

/** Search over a run: its title, its report and its machine, case-insensitively, every word. */
export function remoteMatches(delegation: Delegation, query: string): boolean {
  const words = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
  const text = `${delegation.title} ${delegation.summary} ${delegation.nodeLabel} ${delegation.model}`.toLowerCase();
  return words.every(word => text.includes(word));
}

/** A circled digit for numbers 1–20, else the plain number. */
export function circledNumber(n: number): string {
  return n >= 1 && n <= 20 ? String.fromCodePoint(0x2460 + n - 1) : String(n);
}

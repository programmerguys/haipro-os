/**
 * The computers' delegated runs for the sidebar's Task list: the task service's records (gateway action
 * `delegates`, operation `list`), read when the sidebar opens and again every few seconds while a run is open,
 * every few reads with `refresh:true` so the machines themselves are asked (and an unreachable one shows offline).
 * A failed read keeps the last good list and never touches the phone's own Tasks. Free of React and React Native,
 * so it runs in plain Node tests.
 */
import {computerRoster, parseRemoteList, type Computer, type RefreshError} from '../model/computers.ts';
import {isOpen, type Delegation} from '../model/delegation.ts';

export type RemoteListCall = (args: Record<string, unknown>) => Promise<unknown>;

export interface RemoteTaskSnapshot {
  delegations: readonly Delegation[];
  roster: readonly Computer[];
  /** The last read failed; the list shown is the last good one (possibly empty). */
  failed: boolean;
}

export const REMOTE_LIST_LIMIT = 30;
export const REMOTE_POLL_MS = 6000;
export const REMOTE_REFRESH_EVERY = 4;
export const emptyRemoteTasks: RemoteTaskSnapshot = {delegations: [], roster: [], failed: false};

export interface RemoteTaskFeedOptions {
  intervalMs?: number;
  refreshEvery?: number;
  schedule?: (run: () => void, ms: number) => unknown;
  cancel?: (handle: unknown) => void;
}

export class RemoteTaskFeed {
  private snapshotValue: RemoteTaskSnapshot = emptyRemoteTasks;
  private readonly listeners = new Set<() => void>();
  private readonly intervalMs: number;
  private readonly refreshEvery: number;
  private readonly schedule: (run: () => void, ms: number) => unknown;
  private readonly unschedule: (handle: unknown) => void;
  private timer: unknown = null;
  private running = false;
  private reads = 0;
  private generation = 0;

  private readonly call: RemoteListCall | null;

  constructor(call: RemoteListCall | null, options: RemoteTaskFeedOptions = {}) {
    this.call = call;
    this.intervalMs = options.intervalMs ?? REMOTE_POLL_MS;
    this.refreshEvery = Math.max(1, options.refreshEvery ?? REMOTE_REFRESH_EVERY);
    this.schedule = options.schedule ?? ((run, ms) => setTimeout(run, ms));
    this.unschedule = options.cancel ?? (handle => clearTimeout(handle as ReturnType<typeof setTimeout>));
  }

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };

  readonly snapshot = (): RemoteTaskSnapshot => this.snapshotValue;

  /** Starts reading (the sidebar opened); returns the stop. */
  start(): () => void {
    if (!this.call) return () => {};
    const generation = ++this.generation;
    this.running = true;
    this.reads = 0;
    void this.read(generation);
    return () => {
      if (generation !== this.generation) return;
      this.running = false;
      this.generation++;
      if (this.timer !== null) { this.unschedule(this.timer); this.timer = null; }
    };
  }

  private async read(generation: number): Promise<void> {
    if (!this.call || generation !== this.generation) return;
    this.timer = null;
    // The first read is the phone's own record (fast); a refresh asks the machines, every few reads after.
    const refresh = this.reads === 1 || this.reads > 0 && this.reads % this.refreshEvery === 0;
    this.reads++;
    let next: RemoteTaskSnapshot;
    try {
      const {delegations, refreshErrors} = parseRemoteList(await this.call({limit: REMOTE_LIST_LIMIT, ...(refresh ? {refresh: true} : {})}));
      next = {delegations, roster: computerRoster(delegations, refresh ? refreshErrors : this.offline()), failed: false};
    } catch {
      next = {...this.snapshotValue, failed: true};
    }
    if (generation !== this.generation) return;
    this.publish(next);
    const open = next.delegations.some(delegation => isOpen(delegation.status));
    // An open run keeps the list moving; with none open one more refresh settles who is online, then it rests.
    if (this.running && (open || this.reads === 1)) this.timer = this.schedule(() => { void this.read(generation); }, this.reads === 1 && !open ? 0 : this.intervalMs);
  }

  /** The machines the last refresh could not reach, carried over a plain read. */
  private offline(): RefreshError[] {
    return this.snapshotValue.roster.filter(computer => computer.presence === 'offline').map(computer => ({nodeId: computer.nodeId}));
  }

  private publish(next: RemoteTaskSnapshot) {
    const before = this.snapshotValue;
    const same = before.failed === next.failed && before.delegations.length === next.delegations.length
      && before.delegations.every((row, i) => JSON.stringify(row) === JSON.stringify(next.delegations[i]))
      && JSON.stringify(before.roster) === JSON.stringify(next.roster);
    if (same) return;
    this.snapshotValue = next;
    for (const listener of this.listeners) listener();
  }
}

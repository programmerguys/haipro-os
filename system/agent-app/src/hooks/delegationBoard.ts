/**
 * Keeps the chat's delegation cards current: the task service's records of delegated work (gateway action
 * `delegates`, operation `list`), read only while a card for an open run is on screen, the latest steps of an open
 * native run (`events`, every other read, for the card's live line), and the one write a card makes, Stop (`cancel`). It never starts work and holds nothing the task service does not already have.
 * Free of React and React Native, so it runs in plain Node tests.
 */
import {isOpen, mergeDelegation, parseDelegation, type Delegation} from '../model/delegation.ts';

export type DelegatesCall = (operation: 'list' | 'status' | 'events' | 'cancel', args: Record<string, unknown>) => Promise<unknown>;

export interface DelegationBoardOptions {
  /** How often open runs are read while a card watches them (ms). */
  intervalMs?: number;
  /** Every `refreshEvery`-th read also asks the machines (`refresh:true`); the others read the phone's record. */
  refreshEvery?: number;
  /** Whether reading makes sense now (the app is in front); reads are skipped otherwise. */
  active?: () => boolean;
  schedule?: (run: () => void, ms: number) => unknown;
  cancel?: (handle: unknown) => void;
}

export const DELEGATION_POLL_MS = 6000;
export const DELEGATION_REFRESH_EVERY = 5;
/** Watched runs the list did not return (older than its window) are read one by one, at most this many per read. */
export const DELEGATION_STATUS_READS = 3;
/** Failed reads back off: the interval doubles per failure, up to this factor. */
const MAX_BACKOFF = 16;

const record = (value: unknown): Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
  ? value as Record<string, unknown> : {};

export class DelegationBoard {
  private readonly call: DelegatesCall | null;
  private readonly intervalMs: number;
  private readonly refreshEvery: number;
  private readonly active: () => boolean;
  private readonly schedule: (run: () => void, ms: number) => unknown;
  private readonly unschedule: (handle: unknown) => void;
  private readonly rows = new Map<string, Delegation>();
  private readonly listeners = new Set<() => void>();
  private readonly watchers = new Map<string, number>();
  /** Runs the task service no longer knows (`DELEGATE_NOT_FOUND`): never read again, shown as unknown. */
  private readonly missing = new Set<string>();
  /** Per open native run: the last event the card has seen, so each `events` read returns only what is new. */
  private readonly cursors = new Map<string, number>();
  private failures = 0;
  private timer: unknown = null;
  private reads = 0;
  private reading = false;

  constructor(call: DelegatesCall | null, options: DelegationBoardOptions = {}) {
    this.call = call;
    this.intervalMs = options.intervalMs ?? DELEGATION_POLL_MS;
    this.refreshEvery = Math.max(1, options.refreshEvery ?? DELEGATION_REFRESH_EVERY);
    this.active = options.active ?? (() => true);
    this.schedule = options.schedule ?? ((run, ms) => setTimeout(run, ms));
    this.unschedule = options.cancel ?? (handle => clearTimeout(handle as ReturnType<typeof setTimeout>));
  }

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };

  /** The newest record for a task (a stable object until it changes), or undefined before the first read. */
  readonly snapshot = (taskId: string): Delegation | undefined => this.rows.get(taskId);

  /** True once the task service said it has no record of this run. */
  readonly isMissing = (taskId: string): boolean => this.missing.has(taskId);

  /** A card for an open run is on screen: read until it is released or the run ends. */
  watch(taskId: string): () => void {
    this.watchers.set(taskId, (this.watchers.get(taskId) ?? 0) + 1);
    if (this.timer === null) this.timer = this.schedule(() => this.tick(), 0);
    let released = false;
    return () => {
      if (released) return;
      released = true;
      const left = (this.watchers.get(taskId) ?? 1) - 1;
      if (left > 0) this.watchers.set(taskId, left);
      else this.watchers.delete(taskId);
      if (!this.watchers.size && this.timer !== null) {
        this.unschedule(this.timer);
        this.timer = null;
      }
    };
  }

  /** Takes in one record from any source (a list row, a cancel answer); returns true when the card changed. */
  apply(value: unknown): boolean {
    const next = parseDelegation(value);
    if (!next) return false;
    const before = this.rows.get(next.taskId);
    const merged = before ? mergeDelegation(before, next) : next;
    if (before && JSON.stringify(before) === JSON.stringify(merged)) return false;
    this.rows.set(next.taskId, merged);
    this.emit();
    return true;
  }

  private emit(): void {
    for (const listener of [...this.listeners]) listener();
  }

  private open(): string[] {
    return [...this.watchers.keys()].filter(taskId => {
      const row = this.rows.get(taskId);
      return !this.missing.has(taskId) && (!row || isOpen(row.status));
    });
  }

  private async tick(): Promise<void> {
    this.timer = null;
    if (!this.watchers.size) return;
    if (this.open().length && this.active()) await this.read();
    if (this.watchers.size && this.open().length && this.timer === null) {
      this.timer = this.schedule(() => this.tick(), this.intervalMs * Math.min(MAX_BACKOFF, 2 ** this.failures));
    }
  }

  /** One read of the phone's records (with the machines asked every few reads). Failures wait for the next tick. */
  async read(): Promise<void> {
    if (!this.call || this.reading) return;
    this.reading = true;
    const refresh = this.reads % this.refreshEvery === this.refreshEvery - 1;
    this.reads++;
    try {
      const answer = record(await this.call('list', {limit: 100, refresh}));
      const tasks = Array.isArray(answer.tasks) ? answer.tasks : [];
      const listed = new Set<string>();
      for (const row of tasks) {
        this.apply(row);
        const taskId = record(row).taskId;
        if (typeof taskId === 'string') listed.add(taskId);
      }
      this.failures = 0;
      // Open native runs: their newest steps (a tool call, the reply so far) for the card's second line.
      if (this.reads % 2 === 1) {
        for (const taskId of this.open().filter(id => this.rows.get(id)?.backend === 'native').slice(0, DELEGATION_STATUS_READS)) {
          try {
            const events = record(await this.call('events', {taskId, afterSeq: this.cursors.get(taskId) ?? 0, limit: 50}));
            const next = events.nextSeq;
            this.cursors.set(taskId, events.cursorReset === true ? 0 : typeof next === 'number' && Number.isInteger(next) && next >= 0 ? next : 0);
            this.apply(events.card);
          } catch { /* An older task service without events, or the machine is away: the list keeps the card current. */ }
        }
      }
      // A card from further back than the list's window: ask for that run alone.
      for (const taskId of this.open().filter(id => !listed.has(id)).slice(0, DELEGATION_STATUS_READS)) {
        try {
          const one = record(await this.call('status', {taskId, refresh}));
          this.apply(one.card ?? one.task);
        } catch (problem) {
          if (/DELEGATE_NOT_FOUND/.test(String((problem as {message?: unknown})?.message ?? problem))) {
            this.missing.add(taskId);
            this.emit();
          }
        }
      }
    } catch {
      // The gateway is busy, too old or away: the card keeps its last known state, and reads back off.
      this.failures++;
    } finally {
      this.reading = false;
    }
  }

  /**
   * Stops one run on its machine (the user tapped Stop). Resolves with the closed record, or throws the
   * gateway's error so the card can offer Stop again.
   */
  async stop(taskId: string): Promise<Delegation | undefined> {
    if (!this.call) throw new Error('DELEGATES_UNAVAILABLE');
    const answer = record(await this.call('cancel', {taskId}));
    this.apply(answer.card ?? answer.task);
    return this.rows.get(taskId);
  }
}

/**
 * The record behind one open Task run sheet: read when the sheet opens and again every couple of seconds while the
 * run is open, and the two writes the sheet makes (a steer, Stop). A delegated run reads its events (`delegates`
 * `events`, from the last seen seq; native and T3-backed runs alike), a phone Task its conversation (`readSession`), an
 * imported conversation its transcript (`delegates` `sessions_read`). Steers sent from here show at once as pending
 * blocks and stay until the run's own record shows them.
 *
 * A read that fails keeps everything already read and tries again at the next tick without a word: one dropped call
 * on a phone network must never wipe the record. Only when nothing at all could be read after a few tries does the
 * sheet say so (`failed`); an open run with nothing recorded yet is `waiting`. Free of React and React Native, so it
 * runs in plain Node tests.
 */
import {isOpen, parseDelegation} from '../model/delegation.ts';
import type {StripStatus, StripTask} from '../model/projects.ts';
import {projectSession} from '../model/session.ts';
import {
  blocksFromEvents, blocksFromSession, blocksFromTranscript, parseRecordedSteers, reconcileSteers,
  type RecordedSteer, type SteerBlock, type TaskRunView,
} from '../model/taskRun.ts';
import type {TaskTraceText} from '../i18n/taskTrace.ts';
import type {ExternalSession, ImportedTranscript} from '../model/externalSessions.ts';

export interface TaskRunCalls {
  delegates(operation: 'events' | 'send' | 'cancel' | 'status', args: Record<string, unknown>): Promise<unknown>;
  readSession(threadId: string): Promise<unknown>;
  steerThread(threadId: string, text: string, expectedTurnId: string): Promise<unknown>;
  interruptThread(threadId: string, turnId: string): Promise<unknown>;
  readTranscript(session: ExternalSession): Promise<ImportedTranscript>;
}

export interface TaskRunSnapshot {
  view: TaskRunView;
  status: StripStatus;
  loading: boolean;
  /** Nothing could be read after {@link FAIL_AFTER} tries (and nothing was read before). */
  failed: boolean;
  /** The run is open and has recorded no step yet: the sheet shows a soft pulsing "waiting for output" block. */
  waiting: boolean;
  /** Whether a steer can be sent from the sheet at all (an imported conversation not taken over cannot). */
  canSteer: boolean;
}

export const RUN_POLL_MS = 2000;
/** Failed reads in a row, with nothing read yet, before the sheet says the record cannot be read. */
export const FAIL_AFTER = 3;
const EVENT_PAGE = 200;
/** A long run is read to its end at once, but never more than this in one go. */
const EVENT_PAGES = 25;

const record = (value: unknown): Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
  ? value as Record<string, unknown> : {};
const codeOf = (problem: unknown): string => {
  const code = record(problem).code;
  return typeof code === 'string' ? code : problem instanceof Error ? problem.message : '';
};

export class SteerRefused extends Error {
  readonly code: string;
  constructor(code: string) {
    super(code);
    this.code = code;
  }
}

export class TaskRunFeed {
  private value: TaskRunSnapshot;
  private readonly listeners = new Set<() => void>();
  private readonly task: StripTask;
  private readonly calls: TaskRunCalls;
  private readonly trace: {t: TaskTraceText; translate: (key: string) => string};
  private readonly schedule: (run: () => void, ms: number) => unknown;
  private readonly unschedule: (handle: unknown) => void;
  private readonly clock: () => number;
  private events: unknown[] = [];
  private afterSeq = 0;
  private activeTurnId = '';
  private recordedPrompt = '';
  private recordedSteers: RecordedSteer[] = [];
  private recorded: TaskRunView = {prompt: '', blocks: []};
  private sent: SteerBlock[] = [];
  private timer: unknown = null;
  private running = false;
  private steerCount = 0;
  private misses = 0;
  private everRead = false;

  constructor(task: StripTask, calls: TaskRunCalls, trace: {t: TaskTraceText; translate: (key: string) => string}, options: {
    schedule?: (run: () => void, ms: number) => unknown; cancel?: (handle: unknown) => void; clock?: () => number;
  } = {}) {
    this.task = task;
    this.calls = calls;
    this.trace = trace;
    this.schedule = options.schedule ?? ((run, ms) => setTimeout(run, ms));
    this.unschedule = options.cancel ?? (handle => clearTimeout(handle as ReturnType<typeof setTimeout>));
    this.clock = options.clock ?? Date.now;
    this.value = {view: {prompt: task.prompt, blocks: []}, status: task.status, loading: true, failed: false, waiting: false,
      canSteer: !!task.taskId || !!task.threadId};
  }

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };

  readonly snapshot = (): TaskRunSnapshot => this.value;

  private publish(next: Partial<TaskRunSnapshot>) {
    const merged = {...this.value, ...next};
    const view = reconcileSteers(this.recorded, this.task.taskId ? [] : this.sent);
    merged.view = {prompt: view.prompt || this.recordedPrompt || this.task.prompt, blocks: view.blocks};
    merged.waiting = !merged.loading && !merged.failed && this.open(merged.status) && !merged.view.blocks.length;
    this.value = merged;
    for (const listener of this.listeners) listener();
  }

  start(): () => void {
    this.running = true;
    void this.read();
    return () => {
      this.running = false;
      if (this.timer !== null) { this.unschedule(this.timer); this.timer = null; }
    };
  }

  private open(status: StripStatus) {
    return status === 'running' || status === 'needsYou';
  }

  private async read(): Promise<void> {
    this.timer = null;
    let status = this.value.status;
    try {
      if (this.task.taskId) status = await this.readEvents(this.task.taskId);
      else if (this.task.threadId) status = await this.readThread(this.task.threadId);
      else if (this.task.session) {
        this.recorded = blocksFromTranscript((await this.calls.readTranscript(this.task.session)).messages);
      }
      if (!this.running) return;
      this.misses = 0;
      this.everRead = true;
      this.publish({status, loading: false, failed: false});
    } catch {
      if (!this.running) return;
      // Keep what was read; say nothing until a few tries in a row found nothing at all.
      this.misses += 1;
      const gaveUp = !this.everRead && !this.recorded.blocks.length && this.misses >= FAIL_AFTER;
      this.publish({loading: !this.everRead && !gaveUp, failed: gaveUp});
    }
    if (!this.running) return;
    const live = this.open(status) && (this.task.taskId || this.task.threadId);
    // An open run keeps reading; a finished one is read again only while its first read keeps failing.
    if (live || (!this.everRead && this.misses > 0 && this.misses < FAIL_AFTER)) {
      this.timer = this.schedule(() => { void this.read(); }, RUN_POLL_MS);
    }
  }

  private async readEvents(taskId: string): Promise<StripStatus> {
    let answer: Record<string, unknown> = {};
    for (let page = 0; page < EVENT_PAGES; page++) {
      answer = record(await this.calls.delegates('events', {taskId, afterSeq: this.afterSeq, limit: EVENT_PAGE}));
      if (answer.cursorReset === true) { this.events = []; this.afterSeq = 0; }
      const rows = Array.isArray(answer.events) ? answer.events : [];
      this.events.push(...rows);
      const before = this.afterSeq, next = answer.nextSeq;
      if (typeof next === 'number' && Number.isInteger(next) && next >= this.afterSeq) this.afterSeq = next;
      // A finished run is not read again, so what one answer had no room for is fetched now.
      if (!rows.length || this.afterSeq === before || typeof answer.lastSeq !== 'number' || answer.lastSeq <= this.afterSeq) break;
    }
    if (typeof answer.prompt === 'string' && answer.prompt.trim()) this.recordedPrompt = answer.prompt.trim();
    if (Array.isArray(answer.steers)) this.recordedSteers = parseRecordedSteers(answer.steers);
    const card = parseDelegation(answer.card);
    const status: StripStatus = card ? (isOpen(card.status) ? 'running' : card.status === 'failed' ? 'failed' : card.status === 'cancelled' ? 'stopped' : 'done')
      : this.value.status;
    this.recorded = blocksFromEvents(this.events, this.sent, this.open(status), this.recordedSteers);
    // Steers the record now carries are no longer pending.
    const recordedSteers = new Set(this.recorded.blocks.filter(block => block.kind === 'steer' && !block.pending).map(block => (block as SteerBlock).text.trim()));
    this.sent = this.sent.filter(steer => !recordedSteers.has(steer.text.trim()));
    return status;
  }

  private async readThread(threadId: string): Promise<StripStatus> {
    const session = projectSession(await this.calls.readSession(threadId));
    this.activeTurnId = session.activeTurnId;
    this.recorded = blocksFromSession(session.blocks, this.trace.t, this.trace.translate);
    const waiting = session.questions.length > 0;
    return session.running ? (waiting ? 'needsYou' : 'running') : this.value.status === 'running' || this.value.status === 'needsYou' ? 'done' : this.value.status;
  }

  /** Sends a steer: shown at once, then delivered; a refusal takes it back out and rethrows (code kept). */
  async steer(text: string): Promise<void> {
    const said = text.trim();
    if (!said) return;
    const pending: SteerBlock = {kind: 'steer', id: `sent-${++this.steerCount}`, text: said, atMs: this.clock(), pending: true};
    this.sent = [...this.sent, pending];
    if (this.task.taskId) this.recorded = blocksFromEvents(this.events, this.sent, this.open(this.value.status), this.recordedSteers);
    this.publish({});
    try {
      if (this.task.taskId) await this.calls.delegates('send', {taskId: this.task.taskId, prompt: said});
      else if (this.task.threadId) await this.calls.steerThread(this.task.threadId, said, this.activeTurnId);
      else throw new SteerRefused('STEER_UNSUPPORTED');
    } catch (problem) {
      this.sent = this.sent.filter(steer => steer !== pending);
      if (this.task.taskId) this.recorded = blocksFromEvents(this.events, this.sent, this.open(this.value.status), this.recordedSteers);
      this.publish({});
      throw problem instanceof SteerRefused ? problem : new SteerRefused(codeOf(problem) || 'STEER_FAILED');
    }
    // The run picks the instruction up: keep reading until its record shows it.
    if (this.value.status !== 'running') this.publish({status: 'running'});
    if (this.running && this.timer === null) this.timer = this.schedule(() => { void this.read(); }, RUN_POLL_MS);
  }

  async stop(): Promise<void> {
    if (this.task.taskId) await this.calls.delegates('cancel', {taskId: this.task.taskId});
    else if (this.task.threadId && this.activeTurnId) await this.calls.interruptThread(this.task.threadId, this.activeTurnId);
  }
}

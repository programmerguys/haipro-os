/**
 * What TAKU shows about a Task outside its own page: the status capsules under the title and the
 * drawer's list. Everything here is derived from the
 * gateway's read-only `readSession {statusOnly:true}` view of that Task's thread (its active turn,
 * its pending requests and its published task), never from message text. Pure functions, free of
 * React and native imports.
 */
import {list, record, string, type PendingQuestion, type SessionView} from './session.ts';

export type TaskStatus = 'needsYou' | 'inProgress' | 'done' | 'failed';
/** The statuses of a Task that is still at work; only these earn a capsule. */
export type LiveTaskStatus = 'needsYou' | 'inProgress';

export interface TaskState {
  status: TaskStatus;
  /** The requests this Task is waiting on, oldest first. */
  questions: PendingQuestion[];
  /** What its running turn is doing now (broker `native.step`); absent when the runtime has not said. */
  step?: TaskStep;
}

/**
 * The running turn's current item, as the broker copies it from the runtime (TurnStep.java): the
 * item type, a tool call's own names, and the heading of the turn's latest reasoning summary.
 */
export interface TaskStep {
  type: string;
  tool: string;
  server: string;
  namespace: string;
  title: string;
}

export function taskStep(value: unknown): TaskStep | undefined {
  const step = record(value);
  const type = string(step.type);
  if (!type) return undefined;
  return {type, tool: string(step.tool), server: string(step.server), namespace: string(step.namespace), title: string(step.title).trim()};
}

/** The statuses read so far, by thread ID. */
export interface TaskBoard {
  states: Readonly<Record<string, TaskState>>;
}
export const emptyTaskBoard: TaskBoard = {states: {}};

/**
 * While any Task is at work the board follows the Tasks at work closely and looks at the others
 * only every [SWEEP_EVERY]th round; with none at work it only checks in on all of them.
 */
export const LIVE_POLL_MS = 3000;
export const IDLE_POLL_MS = 10000;
export const SWEEP_EVERY = 3;
/** The newest Tasks whose status the main page follows, and the drawer's wider list. */
export const STRIP_TASKS = 8;
export const DRAWER_TASKS = 30;

const isLive = (status: TaskStatus | undefined): status is LiveTaskStatus => status === 'needsYou' || status === 'inProgress';

/**
 * A Task's state from a status-only read of its thread, or null when the runtime could not vouch
 * for it (the broker is unreachable), in which case nothing is claimed about that Task.
 */
export function taskState(read: unknown, threadId: string): TaskState | null {
  const root = record(read), native = record(root.native), task = record(root.task);
  if (native.ready !== true) return null;
  const questions = list(native.requests).map(record)
    .filter(question => string(question.key) && record(question.params).threadId === threadId)
    .map(question => ({key: string(question.key), method: string(question.method), params: record(question.params)}));
  const unsupported = typeof native.unsupportedRequestCount === 'number' ? native.unsupportedRequestCount : 0;
  const working = Boolean(string(native.activeTurnId))
    || task.published === true && ['queued', 'running'].includes(string(task.state));
  // A request the chat cannot draw (a credential, a global runtime prompt) still stops a working Task.
  const status: TaskStatus = questions.length > 0 || working && unsupported > 0 ? 'needsYou'
    : working ? 'inProgress'
    : ['failed', 'needs_user'].includes(string(task.state)) ? 'failed' : 'done';
  if (!working) return {status, questions};
  const result: TaskState = {status, questions};
  const step = taskStep(native.step);
  if (step) result.step = step;
  return result;
}

/** The same state for the conversation that is open, from the session the chat already follows. */
export function sessionTaskState(session: SessionView): TaskState | null {
  if (!session.ready) return null;
  const status: TaskStatus = session.questions.length > 0 || session.running && session.nativeOnlyRequests > 0 ? 'needsYou'
    : session.running ? 'inProgress' : session.taskFailure ? 'failed' : 'done';
  return {status, questions: session.questions};
}

const sameStep = (a: TaskStep | undefined, b: TaskStep | undefined) => a === b || !!a && !!b
  && a.type === b.type && a.tool === b.tool && a.server === b.server && a.namespace === b.namespace && a.title === b.title;

function sameState(a: TaskState | undefined, b: TaskState): boolean {
  return !!a && a.status === b.status && sameStep(a.step, b.step) && a.questions.length === b.questions.length
    && a.questions.every((question, index) => question.key === b.questions[index].key);
}

function without<T>(map: Readonly<Record<string, T>>, id: string): Readonly<Record<string, T>> {
  if (!(id in map)) return map;
  const next = {...map};
  delete next[id];
  return next;
}

/**
 * Records one Task's newly read state. Null forgets the Task (its state is unknown). Returns the
 * same board when nothing changed, so an unchanged poll never re-renders.
 */
export function applyTaskState(board: TaskBoard, id: string, state: TaskState | null): TaskBoard {
  const states = state === null ? without(board.states, id)
    : sameState(board.states[id], state) ? board.states : {...board.states, [id]: state};
  return states === board.states ? board : {states};
}

/** Keeps only the Tasks still followed, so a Task that left the list cannot keep a capsule. */
export function retainTasks(board: TaskBoard, ids: readonly string[]): TaskBoard {
  const keep = new Set(ids);
  if (Object.keys(board.states).every(id => keep.has(id))) return board;
  return {states: Object.fromEntries(Object.entries(board.states).filter(([id]) => keep.has(id)))};
}

/** How long to wait before reading the followed Tasks again. */
export function pollDelay(board: TaskBoard, ids: readonly string[]): number {
  return ids.some(id => isLive(board.states[id]?.status)) ? LIVE_POLL_MS : IDLE_POLL_MS;
}

/**
 * The Tasks one round reads. Every [SWEEP_EVERY]th round, and every round while none is at work,
 * reads them all; the rounds between read only the Tasks at work, whose state is what changes.
 */
export function roundTasks(board: TaskBoard, ids: readonly string[], round: number): string[] {
  const live = ids.filter(id => isLive(board.states[id]?.status));
  return round % SWEEP_EVERY === 0 || !live.length ? [...ids] : live;
}

/**
 * The Tasks pinned under the title (Figma 1-0 1725:1986): every Task at work, working or waiting on
 * the user, in the list's own order (newest first). A capsule keeps its place when its status
 * changes, so a Task that starts or stops waiting turns where the eye already is. A finished Task
 * leaves the row and the main page altogether; it stays in the drawer's list.
 */
export function pinnedTasks<T extends {id: string}>(tasks: readonly T[], board: TaskBoard): {thread: T; status: LiveTaskStatus; step?: TaskStep}[] {
  const pinned: {thread: T; status: LiveTaskStatus; step?: TaskStep}[] = [];
  for (const thread of tasks) {
    const state = board.states[thread.id];
    if (!state || !isLive(state.status)) continue;
    pinned.push(state.status === 'inProgress' && state.step ? {thread, status: state.status, step: state.step} : {thread, status: state.status});
  }
  return pinned;
}

/**
 * What tapping a pinned Task's capsule does: enter that Task's own conversation at once (no card
 * with Stop / Enter task / Ask Taku in between). Tapping the conversation already open stays put.
 */
export function pinnedTaskEnters(tappedId: string, openId: string): boolean {
  return !!tappedId && tappedId !== openId;
}

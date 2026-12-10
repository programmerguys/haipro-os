// SPDX-License-Identifier: Apache-2.0
/**
 * The -1 page's run strip as data (Fusion contract §3.6): the snapshot's tasks → the rows the strip draws, how they
 * fold, and what the one in-place answer on a "needs you" row may do. Pure logic, no React or Expo import, so node
 * tests drive it; `page/FusionRunStrip.tsx` only draws what this returns.
 *
 * Order: needs you (longest waiting first) → running (latest started first) → the one most recent result of the last
 * hour. The order never depends on progress updates, so a row does not move while a finger is on its way to it: a new
 * ask lands under the asks already there, and a running row's steps advance in place. A task moves only when its own
 * state changes. Stopped tasks (the user stopped them) never show; hidden ones do (hiding is about the notch).
 *
 * Folding: two rows collapsed, five expanded, and whatever is left is one line, "N more", which opens the list of
 * every task. With nothing to show the strip is not drawn and takes no height.
 */
import type {FusionSnapshot, FusionTask, FusionTaskSource} from './feed';
import type {StripTask} from '../model/projects';

export const COLLAPSED_ROWS = 2;
export const EXPANDED_ROWS = 5;
/** A finished task stays in the strip this long (the notch only lights for seconds; this is where it waits). */
export const RESULT_WINDOW_MS = 60 * 60_000;
/** The step bar is 64 dp wide; more segments than this would be thinner than their 4 dp gap. */
export const STEP_SEGMENTS_MAX = 8;
/** How long an answer may stay unconfirmed by a snapshot before its button comes back. */
export const ANSWER_TIMEOUT_MS = 10_000;
/** How long a failed answer's reason stays on its row. */
export const ANSWER_ERROR_MS = 4_000;
/** The broker's answer when another surface (the notch card, the conversation) answered first: not a failure. */
export const ASK_CLOSED = 'FUSION_ASK_CLOSED';

export type RunRowKind = 'needs' | 'running' | 'done' | 'failed';

/** The row's one control: answer with the ask's primary option, or open the conversation it waits in. */
export type RunRowAction = {kind: 'answer'; askId: string; optionId: string; label: string} | {kind: 'view'; askId: string};

/** Segments of the step bar: [done] green, then [current] brand (0 or 1), the rest not reached. */
export interface RunSteps {total: number; done: number; current: number}

export interface RunRow {
  id: string;
  kind: RunRowKind;
  source: FusionTaskSource;
  /** Where it runs, as the source names it ('' = this phone) and who runs it ('' = Taku). */
  node: string;
  agent: string;
  /** The ask's own words on a needs row (never rewritten), else the task's title. */
  title: string;
  action: RunRowAction | null;
  steps: RunSteps | null;
  /** When a finished row ended (ms). */
  endedAt: number | null;
  threadId: string | null;
}

const byId = (a: {id: string}, b: {id: string}) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);

/** The step bar for `{done, total}`: one segment a step up to eight, proportional beyond that. */
export function runSteps(progress: FusionTask['progress']): RunSteps | null {
  if (!progress || !(progress.total >= 1)) return null;
  const total = Math.floor(progress.total);
  const done = Math.max(0, Math.min(Math.floor(progress.done), total));
  if (total <= STEP_SEGMENTS_MAX) return {total, done, current: done < total ? 1 : 0};
  const scaled = Math.min(STEP_SEGMENTS_MAX, Math.floor((done / total) * STEP_SEGMENTS_MAX));
  return {total: STEP_SEGMENTS_MAX, done: scaled, current: done < total ? 1 : 0};
}

/**
 * A needs row's control. One tap may answer only when that is unambiguous: the source allows answering in place, there
 * are at most two options and exactly one of them is marked primary. Anything else opens the conversation instead.
 */
export function needsAction(task: FusionTask): RunRowAction | null {
  const needs = task.needs;
  if (task.state !== 'needs' || !needs) return null;
  const primary = needs.options.filter(option => option.primary === true);
  if (needs.answerable && needs.options.length <= 2 && primary.length === 1 && primary[0].label.trim() !== '') {
    return {kind: 'answer', askId: needs.askId, optionId: primary[0].id, label: primary[0].label.trim()};
  }
  return {kind: 'view', askId: needs.askId};
}

function row(task: FusionTask, kind: RunRowKind): RunRow {
  const ask = kind === 'needs' ? task.needs?.text.trim() : '';
  return {
    id: task.id, kind, source: task.source, node: task.origin.nodeLabel.trim(), agent: task.origin.agent.trim(),
    title: ask || task.title.trim(), action: kind === 'needs' ? needsAction(task) : null,
    steps: kind === 'running' ? runSteps(task.progress) : null,
    endedAt: kind === 'done' || kind === 'failed' ? task.updatedAt : null, threadId: task.threadId,
  };
}

/** Every row the strip may show at [now], in order. */
export function runRows(snapshot: Pick<FusionSnapshot, 'tasks'> | null | undefined, now: number): RunRow[] {
  const tasks = snapshot?.tasks ?? [];
  const needs = tasks.filter(task => task.state === 'needs' && task.needs !== null)
    .sort((a, b) => a.updatedAt - b.updatedAt || a.startedAt - b.startedAt || byId(a, b));
  // A task in `needs` without its ask (a writer of another version) still runs as far as this page can tell.
  const running = tasks.filter(task => task.state === 'running' || (task.state === 'needs' && task.needs === null))
    .sort((a, b) => b.startedAt - a.startedAt || byId(a, b));
  // A clock that went back leaves `updatedAt` ahead of now: such a result is fresh, not hidden.
  const finished = tasks.filter(task => (task.state === 'done' || task.state === 'failed') && now - task.updatedAt <= RESULT_WINDOW_MS)
    .sort((a, b) => b.updatedAt - a.updatedAt || byId(a, b)).slice(0, 1);
  return [
    ...needs.map(task => row(task, 'needs')),
    ...running.map(task => row(task, 'running')),
    ...finished.map(task => row(task, task.state === 'failed' ? 'failed' : 'done')),
  ];
}

export interface FoldedRows {
  rows: RunRow[];
  /** Rows left out of an expanded strip: the "N more" line. Always 0 while collapsed (a tap expands first). */
  more: number;
  /** Whether a tap on the strip changes anything. */
  expandable: boolean;
}

export function foldRows(rows: readonly RunRow[], open: boolean): FoldedRows {
  const expandable = rows.length > COLLAPSED_ROWS;
  const limit = open && expandable ? EXPANDED_ROWS : COLLAPSED_ROWS;
  return {rows: rows.slice(0, limit), more: open ? Math.max(0, rows.length - EXPANDED_ROWS) : 0, expandable};
}

/** When the newest finished row leaves the strip (ms), so the page can drop it without a new snapshot; null for none. */
export function resultExpiry(rows: readonly RunRow[]): number | null {
  const ends = rows.filter(item => item.endedAt !== null).map(item => item.endedAt as number + RESULT_WINDOW_MS);
  return ends.length ? Math.min(...ends) : null;
}

// ---------------------------------------------------------------- the in-place answer

/**
 * An answer the user gave on a row and what became of it. `sending`: the call is out. `sent`: the broker took it and
 * the next snapshot will move the row to running. `failed`: it did not go through; the row says so for a moment and
 * the button is back.
 */
export type AnswerPhase = 'sending' | 'sent' | 'failed';
export interface AnswerMark {askId: string; phase: AnswerPhase; at: number; code?: string}
export type AnswerMarks = Readonly<Record<string, AnswerMark>>;

export const NO_ANSWERS: AnswerMarks = Object.freeze({});

/** The user tapped the row's answer. A second tap while one is out changes nothing. */
export function answerBegan(marks: AnswerMarks, taskId: string, askId: string, now: number): AnswerMarks {
  const held = marks[taskId];
  if (held && held.askId === askId && held.phase !== 'failed') return marks;
  return {...marks, [taskId]: {askId, phase: 'sending', at: now}};
}

/** The call came back. Answered elsewhere first ([ASK_CLOSED]) counts as sent: the snapshot is about to say so. */
export function answerSettled(marks: AnswerMarks, taskId: string, askId: string, ok: boolean, code: string | undefined, now: number): AnswerMarks {
  const held = marks[taskId];
  if (!held || held.askId !== askId || held.phase !== 'sending') return marks;
  if (ok || code === ASK_CLOSED) return {...marks, [taskId]: {askId, phase: 'sent', at: held.at}};
  return {...marks, [taskId]: {askId, phase: 'failed', at: now, ...(code ? {code} : {})}};
}

/**
 * Drops the marks that are over: the snapshot no longer has that ask open (answered here or anywhere), a failure's
 * reason has been shown, or nothing confirmed the answer in time (the button comes back, the ask is still there).
 */
export function reconcileAnswers(marks: AnswerMarks, snapshot: Pick<FusionSnapshot, 'tasks'> | null | undefined, now: number): AnswerMarks {
  const open = new Map<string, string>();
  for (const task of snapshot?.tasks ?? []) if (task.state === 'needs' && task.needs) open.set(task.id, task.needs.askId);
  let next: Record<string, AnswerMark> | null = null;
  for (const [taskId, mark] of Object.entries(marks)) {
    const stillAsked = open.get(taskId) === mark.askId;
    const over = !stillAsked || (mark.phase === 'failed' ? now - mark.at >= ANSWER_ERROR_MS : now - mark.at >= ANSWER_TIMEOUT_MS);
    if (!over) continue;
    next ??= {...marks};
    delete next[taskId];
  }
  return next ?? marks;
}

/** When the next mark runs out (ms), or null: the page arms one timer for it instead of ticking. */
export function nextAnswerDeadline(marks: AnswerMarks): number | null {
  const deadlines = Object.values(marks).map(mark => mark.at + (mark.phase === 'failed' ? ANSWER_ERROR_MS : ANSWER_TIMEOUT_MS));
  return deadlines.length ? Math.min(...deadlines) : null;
}

/** What a row's control shows: `idle` (tap it), `busy` (waiting for the snapshot), `failed` (say why, tap again). */
export function answerPhase(marks: AnswerMarks, item: Pick<RunRow, 'id' | 'action'>): 'idle' | 'busy' | 'failed' {
  const mark = marks[item.id];
  if (!mark || !item.action || mark.askId !== item.action.askId) return 'idle';
  return mark.phase === 'failed' ? 'failed' : 'busy';
}

// ---------------------------------------------------------------- words

/** `2 分钟前` / `2 min ago` for a finished row; results older than the window are not in the strip at all. */
export function resultAge(now: number, endedAt: number, language: 'en' | 'zh'): string {
  const minutes = Math.floor(Math.max(0, now - endedAt) / 60_000);
  if (minutes < 1) return language === 'zh' ? '刚刚' : 'just now';
  if (minutes < 60) return language === 'zh' ? `${minutes} 分钟前` : `${minutes} min ago`;
  const hours = Math.floor(minutes / 60);
  return language === 'zh' ? `${hours} 小时前` : `${hours} h ago`;
}

// ---------------------------------------------------------------- every task, for the All Tasks sheet

/** A snapshot task in the shape the chat's All Tasks sheet lists (src/chat/AllTasksSheet.tsx), newest activity first there. */
export function allTaskRows(snapshot: Pick<FusionSnapshot, 'tasks'> | null | undefined): StripTask[] {
  return (snapshot?.tasks ?? []).map(task => {
    const open = task.state === 'running' || task.state === 'needs';
    const remote = task.source === 'delegate' && task.origin.nodeLabel.trim() !== '';
    return {
      id: task.id, origin: remote ? 'remote' as const : 'phone' as const, title: task.title.trim() || task.needs?.text.trim() || task.id, prompt: '',
      status: task.state === 'needs' ? 'needsYou' as const : task.state,
      ...(remote ? {device: {kind: 'desktop' as const, number: 0, label: task.origin.nodeLabel.trim()}} : {}),
      ...(task.origin.agent.trim() ? {model: task.origin.agent.trim()} : {}),
      startedAtMs: task.startedAt, endedAtMs: open ? 0 : task.updatedAt,
      ...(task.threadId ? {threadId: task.threadId} : {}),
    };
  });
}

/**
 * Inspired by pingdotgg/t3code (MIT License): its web client's work log, where a running turn lists every step
 * (reasoning, commands, edits, searches, tools) and a finished turn folds them into one "Worked for 24s" row above
 * the answer that opens again on a tap.
 *
 * A Task's process trace, as plain data: the steps of one reply (MessageBlock) in the order they happened, the
 * live label of each, the fold's summary line, and the fold rule itself (open while the turn runs, folded when it
 * ends, the user's own choice in between). Only Task conversations draw it; TAKU's single chat keeps its one-line
 * work status. Free of React and native imports, so it runs in plain Node tests.
 */
import {activityName, type Activity, type ItemStatus, type MessageBlock} from './session.ts';
import {fill, type TaskTraceText} from '../i18n/taskTrace.ts';

export type TraceKind = 'thinking' | 'command' | 'edit' | 'search' | 'agent' | 'phone' | 'tool' | 'note' | 'compaction';

export interface TraceStep {
  id: string;
  kind: TraceKind;
  /** One line: what the step is or did ("Ran git", "Edited src/app.ts", the reasoning heading). */
  label: string;
  /** What the row opens to: the command and its output, the full reasoning, the changed paths. '' when nothing. */
  detail: string;
  status: ItemStatus;
}

export interface TraceCounts {
  steps: number;
  commands: number;
  /** Distinct paths the turn changed. */
  files: number;
  searches: number;
}

export type TraceBlock = Pick<MessageBlock, 'id' | 'role' | 'active' | 'status' | 'activity' | 'thinking' | 'notes' | 'startedAtMs' | 'completedAtMs'>;

/** `/bin/bash -lc 'git status'` → `git status`: the command a person typed, without the runtime's shell wrapper. */
export function commandDisplayText(command: string): string {
  const line = command.trim();
  const wrapped = /^(?:\/(?:usr\/)?bin\/)?(?:ba|z)?sh\s+-l?c\s+(['"])([\s\S]*)\1$/.exec(line);
  return (wrapped ? wrapped[2].replace(/'\\''/g, "'") : line).replace(/\s+/g, ' ').trim();
}

/** The program a command runs (`git`, `npm`, `content`), past `cd …&&`, env assignments and `sudo`. */
export function commandProgram(command: string): string {
  const text = commandDisplayText(command);
  const last = text.split(/\s*(?:&&|\|\||;)\s*/).filter(Boolean).find(part => !/^cd\s/.test(part)) ?? text;
  const words = last.split(/\s+/).filter(word => !/^[A-Za-z_][A-Za-z0-9_]*=/.test(word) && word !== 'sudo' && word !== 'env');
  const first = (words[0] ?? '').replace(/^['"]|['"]$/g, '');
  return first.replace(/^.*\//, '') || '';
}

const firstLine = (text: string) => text.split('\n', 1)[0] ?? '';
const clip = (text: string, max: number) => text.length > max ? `${text.slice(0, max - 1)}…` : text;

/** A reasoning summary's heading: its `**bold**` opening if it has one, else its first sentence. */
export function reasoningHeading(text: string): string {
  const trimmed = text.trim();
  const bold = /^\*\*(.+?)\*\*/.exec(trimmed);
  if (bold) return bold[1].trim();
  return clip(firstLine(trimmed).replace(/[*_`#]+/g, '').trim(), 80);
}

function commandStep(item: Activity, t: TaskTraceText): TraceStep {
  const [command = '', ...output] = item.text.split('\n');
  const program = commandProgram(command);
  const label = !program ? commandDisplayText(command) || t.running.replace(' {program}', '')
    : fill(item.status === 'running' ? t.running : item.status === 'failed' ? t.failedRun : item.status === 'stopped' ? t.stoppedRun : t.ran, {program});
  const shown = commandDisplayText(command);
  return {id: item.id, kind: 'command', label, detail: [shown && `$ ${shown}`, output.join('\n').trim()].filter(Boolean).join('\n'), status: item.status};
}

/** Paths a file change names: each detail line that looks like a path. */
const changedPaths = (item: Activity): string[] => item.text.split('\n').map(line => line.trim()).filter(line => /^[\w./~@-][^\s]*$/.test(line) && /[./]/.test(line));
const shortPath = (path: string) => path.split('/').slice(-2).join('/');

function editStep(item: Activity, t: TaskTraceText, translate: (key: string) => string): TraceStep {
  const paths = changedPaths(item);
  const label = !paths.length ? activityName(item, translate)
    : item.status === 'running' ? fill(t.editing, {path: shortPath(paths[0])})
      : paths.length === 1 ? fill(t.edited, {path: shortPath(paths[0])}) : fill(t.editedMore, {path: shortPath(paths[0]), count: paths.length, more: paths.length - 1});
  return {id: item.id, kind: 'edit', label, detail: paths.join('\n') || item.text, status: item.status};
}

function searchStep(item: Activity, t: TaskTraceText): TraceStep {
  const query = clip(firstLine(item.text).trim(), 60);
  const label = !query ? t.searchWeb : fill(item.status === 'running' ? t.searching : t.searched, {query});
  return {id: item.id, kind: 'search', label, detail: item.text.split('\n').slice(1).join('\n').trim(), status: item.status};
}

/** One tool call as a trace row. */
export function activityStep(item: Activity, t: TaskTraceText, translate: (key: string) => string): TraceStep {
  if (item.type === 'commandExecution') return commandStep(item, t);
  if (item.type === 'fileChange') return editStep(item, t, translate);
  if (item.type === 'webSearch') return searchStep(item, t);
  const kind: TraceKind = item.type === 'contextCompaction' ? 'compaction'
    : item.type === 'collabAgentToolCall' || item.type === 'collabToolCall' || item.titleKey === 'collaboration' ? 'agent'
      : item.titleKey !== 'tool' && /^(deviceInfo|observeScreen|openApp|tap|typeText|apps|requestApps|screenshot|releaseApps|screenStatus|handOverScreen|swipe|touch|phoneTool)$/.test(item.titleKey) ? 'phone'
        : /delegate\/|runtimeRunPrompt|sessions\//.test(`${item.titleKey} ${item.text.slice(0, 200)}`) ? 'agent' : 'tool';
  return {id: item.id, kind, label: activityName(item, translate), detail: item.text.trim(), status: item.status};
}

/**
 * The reply's steps in order: its reasoning first (the runtime keeps one summary per reply), then its tool calls
 * with its progress messages between them where they were written.
 */
export function traceSteps(block: TraceBlock, t: TaskTraceText, translate: (key: string) => string): TraceStep[] {
  const steps: TraceStep[] = [];
  const thinking = block.thinking;
  if (thinking && (thinking.text.trim() || thinking.active)) {
    const heading = reasoningHeading(thinking.text);
    steps.push({id: thinking.id, kind: 'thinking', label: heading || (thinking.active ? t.thinking : t.thought),
      detail: thinking.text.trim(), status: thinking.active ? 'running' : 'completed'});
  }
  const notes = block.notes ?? [];
  let note = 0;
  block.activity.forEach((item, index) => {
    for (; note < notes.length && notes[note].after <= index; note++) {
      steps.push({id: notes[note].id, kind: 'note', label: clip(firstLine(notes[note].text), 120), detail: notes[note].text, status: 'completed'});
    }
    steps.push(activityStep(item, t, translate));
  });
  for (; note < notes.length; note++) steps.push({id: notes[note].id, kind: 'note', label: clip(firstLine(notes[note].text), 120), detail: notes[note].text, status: 'completed'});
  return steps;
}

export function traceCounts(block: TraceBlock): TraceCounts {
  const paths = new Set<string>();
  let commands = 0, searches = 0;
  for (const item of block.activity) {
    if (item.type === 'commandExecution') commands++;
    else if (item.type === 'webSearch') searches++;
    else if (item.type === 'fileChange') changedPaths(item).forEach(path => paths.add(path));
  }
  const thinking = block.thinking && (block.thinking.text.trim() || block.thinking.active) ? 1 : 0;
  return {steps: block.activity.length + (block.notes?.length ?? 0) + thinking, commands, files: paths.size, searches};
}

/**
 * pingdotgg/t3code's duration format: `850ms`, `3.2s`, `24s`, `1m 5s`, `1h 2m 3s`; in Chinese `24秒`, `1分5秒`.
 * The unit is chosen after rounding so 59.5 seconds never reads as 60 s.
 */
export function formatDuration(ms: number, language: 'en' | 'zh' = 'en'): string {
  const zh = language === 'zh';
  if (!Number.isFinite(ms) || ms < 0) ms = 0;
  if (ms < 1000) return zh ? `${Math.max(1, Math.round(ms))}毫秒` : `${Math.max(1, Math.round(ms))}ms`;
  if (ms < 10_000) return zh ? `${Math.round(ms / 100) / 10}秒` : `${Math.round(ms / 100) / 10}s`;
  const total = Math.round(ms / 1000);
  if (total < 60) return zh ? `${total}秒` : `${total}s`;
  const hours = Math.floor(total / 3600), minutes = Math.floor(total % 3600 / 60), seconds = total % 60;
  const parts: string[] = [];
  if (hours > 0) parts.push(zh ? `${hours}小时` : `${hours}h`);
  if (minutes > 0) parts.push(zh ? `${minutes}分` : `${minutes}m`);
  if (seconds > 0 || minutes > 0 && !zh) parts.push(zh ? `${seconds}秒` : `${seconds}s`);
  return parts.join(zh ? '' : ' ');
}

/** "8 steps" / "8 步操作", with the changed files after it when the turn changed any. */
export function stepsText(counts: TraceCounts, t: TaskTraceText): string {
  const steps = counts.steps === 1 ? t.step : fill(t.steps, {count: counts.steps});
  return counts.files ? `${steps} · ${counts.files === 1 ? t.file : fill(t.files, {count: counts.files})}` : steps;
}

/** The fold's line (t3code's "Worked for 24s"): 已执行 8 步操作 · 24秒. */
export function foldSummary(block: Pick<TraceBlock, 'status'>, counts: TraceCounts, durationMs: number | null, t: TaskTraceText, language: 'en' | 'zh'): string {
  const steps = stepsText(counts, t);
  const duration = durationMs !== null && durationMs > 0 ? formatDuration(durationMs, language) : '';
  if (block.status === 'stopped') return duration ? fill(t.stoppedAfter, {duration, steps}) : fill(t.stoppedPlain, {steps});
  if (block.status === 'failed') return fill(t.failedAfter, {steps});
  return duration ? fill(t.worked, {duration, steps}) : fill(t.workedPlain, {steps});
}

/** Whether a reply has a trace at all: a Task reply with any step. */
export const hasTrace = (block: TraceBlock): boolean => block.role === 'assistant' && traceCounts(block).steps > 0;

/**
 * The fold: open while the turn runs, folded the moment it ends (the answer is in), and in between whatever the
 * user last chose. A user's choice made during the run does not survive its end: the turn always settles folded,
 * like t3code's work log.
 */
export interface FoldState {active: boolean; choice: boolean | null}
export const initialFold = (active: boolean): FoldState => ({active, choice: null});
export function followTurn(state: FoldState, active: boolean): FoldState {
  if (state.active === active) return state;
  return {active, choice: null};
}
export const isFoldOpen = (state: FoldState): boolean => state.choice ?? state.active;
export const toggleFold = (state: FoldState): FoldState => ({...state, choice: !isFoldOpen(state)});

/** While the turn runs the trace shows its newest steps; the older ones wait behind one "N earlier steps" line. */
export const LIVE_TAIL = 6;
export function visibleSteps(steps: readonly TraceStep[], active: boolean, showAll: boolean): {hidden: number; shown: readonly TraceStep[]} {
  if (!active || showAll || steps.length <= LIVE_TAIL) return {hidden: 0, shown: steps};
  return {hidden: steps.length - LIVE_TAIL, shown: steps.slice(-LIVE_TAIL)};
}

/**
 * How long a turn took. The runtime's own times win; otherwise the phone's clock from when it first saw the turn
 * running until it saw it end, remembered per reply so a row scrolled away and back keeps its time. A turn the
 * phone never saw running (history) has no time unless the runtime gave one.
 */
export class TurnClock {
  private readonly seen = new Map<string, {start: number; end: number}>();
  observe(block: Pick<TraceBlock, 'id' | 'active' | 'startedAtMs' | 'completedAtMs'>, now: number): number | null {
    if (block.startedAtMs && block.completedAtMs && block.completedAtMs >= block.startedAtMs) return block.completedAtMs - block.startedAtMs;
    let entry = this.seen.get(block.id);
    if (block.active) {
      if (!entry) this.seen.set(block.id, entry = {start: block.startedAtMs || now, end: 0});
      return Math.max(0, now - entry.start);
    }
    if (!entry) return null;
    if (!entry.end) entry.end = now;
    return Math.max(0, entry.end - entry.start);
  }
}
export const turnClock = new TurnClock();

/**
 * Which way a reply is drawn. TAKU's single chat (the main conversation) keeps its message exactly as before;
 * only a Task's assistant replies get the trace.
 */
export type TurnPresentation = 'message' | 'taskTurn';
export const turnPresentation = (isMainChat: boolean, block: Pick<MessageBlock, 'role'>): TurnPresentation =>
  !isMainChat && block.role === 'assistant' ? 'taskTurn' : 'message';

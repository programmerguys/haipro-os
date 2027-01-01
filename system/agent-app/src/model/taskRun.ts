/**
 * One Task's run as the bottom sheet (chat/TaskRunSheet) shows it: never as chat bubbles, but as an execution record.
 * The prompt that started it sits on top; under it the run's blocks follow in time order (thinking, a command, a file
 * change, a search or other tool call, the final result), and an instruction the owner added halfway (a steer) is a
 * block of its own between them, with the work it caused flowing on below it.
 *
 * Three sources become the same blocks: a delegated run's events (`delegates` `events`: tool_call, text_delta,
 * reasoning, error, done, numbered by turn; every turn after the first was a steer), a phone Task's conversation
 * (its turns: the first request is the prompt, every later user message a steer, the replies' steps the blocks), and
 * an imported conversation's transcript. Everything is untrusted text. Free of React and React Native.
 */
import type {MessageBlock} from './session.ts';
import {traceSteps, commandDisplayText, type TraceKind, type TraceStep} from './taskTrace.ts';
import type {TaskTraceText} from '../i18n/taskTrace.ts';
import type {ImportedMessage} from './externalSessions.ts';

export type RunBlockKind = 'thinking' | 'command' | 'file' | 'search' | 'tool' | 'result';
export type RunBlockStatus = 'running' | 'done' | 'failed';

export interface WorkBlock {
  kind: RunBlockKind;
  id: string;
  /** One line: what it is or did. */
  title: string;
  /** What the block opens to: the command and its output, the changed paths, the full reasoning or answer. */
  detail: string;
  /** Of a tool call: the whole command, path or query it was given, and what came back. */
  subject?: string;
  output?: string;
  status: RunBlockStatus;
  atMs?: number;
}

export interface SteerBlock {
  kind: 'steer';
  id: string;
  text: string;
  atMs: number;
  /** Sent from this sheet and not yet seen in the run's own record. */
  pending?: boolean;
}

export type RunBlock = WorkBlock | SteerBlock;

export interface TaskRunView {
  prompt: string;
  blocks: RunBlock[];
}

const record = (value: unknown): Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
  ? value as Record<string, unknown> : {};
const str = (value: unknown, max = 20_000): string => typeof value === 'string'
  ? value.replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]+/g, '').slice(0, max) : '';
const firstLine = (text: string, max = 120) => {
  const line = (text.trim().split('\n', 1)[0] ?? '').trim();
  return line.length > max ? `${line.slice(0, max - 1)}…` : line;
};
const millis = (value: unknown): number => typeof value === 'number' && Number.isFinite(value) && value > 0 && value < 1e14 ? Math.floor(value) : 0;

/** The kind a tool's name (Claude Code, Codex, Gemini, T3) reads as. */
export function toolKind(name: string): RunBlockKind {
  const key = name.toLowerCase();
  if (/^(bash|shell|exec|command|run_?command|terminal|local_shell)/.test(key)) return 'command';
  if (/(edit|write|patch|multiedit|notebookedit|create_file|str_replace|apply)/.test(key)) return 'file';
  if (/(grep|glob|search|find|read|ls|list|fetch|web)/.test(key)) return 'search';
  return 'tool';
}

function toolInput(raw: unknown): {summary: string; full: string; subject: string} {
  const text = typeof raw === 'string' ? raw : raw == null ? '' : JSON.stringify(raw);
  let parsed: Record<string, unknown> = {};
  try { parsed = record(typeof raw === 'string' ? JSON.parse(raw) : raw); } catch { /* A command line, or a preview cut mid-JSON. */ }
  for (const key of ['command', 'cmd', 'file_path', 'path', 'pattern', 'query', 'url', 'description', 'title']) {
    const value = str(parsed[key], 400).trim();
    if (value) {
      const shown = key === 'command' || key === 'cmd' ? commandDisplayText : (line: string) => line;
      return {summary: shown(value), full: text, subject: shown(str(parsed[key], 4000).trim())};
    }
  }
  const summary = text.replace(/^"|"$/g, '');
  return {summary, full: text, subject: summary};
}

const isWork = (block: RunBlock | undefined): block is WorkBlock => !!block && block.kind !== 'steer';

export interface RecordedSteer {
  turn: number;
  text: string;
  timestampMs: number;
}

export function parseRecordedSteers(raw: unknown): RecordedSteer[] {
  if (!Array.isArray(raw)) return [];
  const out: RecordedSteer[] = [];
  for (const item of raw) {
    const row = record(item);
    const turn = typeof row.turn === 'number' && Number.isInteger(row.turn) && row.turn >= 2 ? row.turn : 0;
    const text = str(row.text, 8000).trim();
    if (!turn || !text) continue;
    out.push({turn, text, timestampMs: millis(row.timestampMs ?? row.at)});
  }
  return out;
}

/**
 * `delegates` `events` rows (in seq order) as blocks. Text deltas in a row join into one block (the reply so far, a
 * result once its turn ends); a tool's result fills the block of its call; a new turn number starts with a steer
 * block (its text from the turn's own steer/prompt event or [recordedSteers] when the run reports them, else from
 * [steers] sent from here).
 */
export function blocksFromEvents(events: readonly unknown[], steers: readonly SteerBlock[] = [], open = false,
  recordedSteers: readonly RecordedSteer[] = []): TaskRunView {
  const blocks: RunBlock[] = [];
  let prompt = '', turn = 1;
  const pendingSteers = [...steers];
  // A T3-backed run's text arrives per activity item (`itemId`): each item is its own block, later text joins it. Tool
  // results name their call (`id`), so a result that ends after other steps still lands on its own block.
  const byItem = new Map<string, WorkBlock>(), itemBlocks = new Set<WorkBlock>(), byTool = new Map<string, WorkBlock>();
  const byTurn = new Map<number, RecordedSteer>();
  for (const item of recordedSteers) byTurn.set(item.turn, item);
  const close = () => {
    const last = blocks[blocks.length - 1];
    if (isWork(last) && last.status === 'running') last.status = 'done';
  };
  for (const raw of events) {
    const event = record(raw), data = record(event.data), kind = str(event.kind, 40);
    const seq = typeof event.seq === 'number' ? event.seq : blocks.length;
    const at = millis(event.at) || millis(data.timestampMs);
    const eventTurn = typeof event.turn === 'number' && event.turn > 0 ? Math.floor(event.turn) : turn;
    const said = str(data.prompt ?? data.text ?? data.message, 8000).trim();
    if (kind === 'steer' || kind === 'prompt' || kind === 'user_message' || kind === 'user') {
      if (kind !== 'steer' && eventTurn <= 1 && !prompt) prompt = said;
      else if (said) {
        close();
        const mine = pendingSteers.findIndex(steer => steer.text.trim() === said);
        if (mine >= 0) pendingSteers.splice(mine, 1);
        const id = `turn-${eventTurn}`;
        if (!blocks.some(block => block.kind === 'steer' && block.id === id)) {
          blocks.push({kind: 'steer', id, text: said, atMs: at});
        }
      }
      turn = Math.max(turn, eventTurn);
      continue;
    }
    if (eventTurn > turn) {
      close();
      const id = `turn-${eventTurn}`;
      const already = blocks.some(block => block.kind === 'steer' && block.id === id);
      const recorded = byTurn.get(eventTurn);
      if (recorded) {
        const mine = pendingSteers.findIndex(steer => steer.text.trim() === recorded.text.trim());
        if (mine >= 0) pendingSteers.splice(mine, 1);
      }
      const sent = recorded ? undefined : pendingSteers.shift();
      if (!already) blocks.push({kind: 'steer', id, text: recorded?.text ?? sent?.text ?? '', atMs: recorded?.timestampMs || sent?.atMs || at});
      turn = eventTurn;
    }
    const last = blocks[blocks.length - 1];
    if (kind === 'text_delta' || kind === 'reasoning' || kind === 'thinking') {
      const blockKind: RunBlockKind = kind === 'text_delta' ? 'result' : 'thinking';
      const text = str(data.text ?? data.delta, 8000);
      const itemId = str(data.itemId, 200);
      const same = itemId ? byItem.get(itemId) : isWork(last) && last.kind === blockKind && last.status === 'running' && !itemBlocks.has(last) ? last : undefined;
      if (same) {
        same.detail += text;
        same.title = firstLine(same.detail) || same.title;
      } else {
        close();
        const block: WorkBlock = {kind: blockKind, id: `ev-${seq}`, title: firstLine(text), detail: text, status: 'running', ...(at ? {atMs: at} : {})};
        blocks.push(block);
        if (itemId) { byItem.set(itemId, block); itemBlocks.add(block); }
      }
    } else if (kind === 'tool_call') {
      close();
      const name = str(data.name, 60) || 'tool';
      const input = toolInput(data.input);
      const block: WorkBlock = {kind: toolKind(name), id: `ev-${seq}`, title: firstLine(`${name} ${input.summary}`.trim()),
        detail: input.summary === input.full ? input.full : `${input.summary}\n${input.full}`.trim(), subject: input.subject, status: 'running', ...(at ? {atMs: at} : {})};
      blocks.push(block);
      const callId = str(data.id, 200);
      if (callId) byTool.set(callId, block);
    } else if (kind === 'tool_result') {
      const output = str(data.output ?? data.text ?? data.content, 8000).trim();
      const callId = str(data.id, 200);
      const target = (callId ? byTool.get(callId) : undefined) ?? [...blocks].reverse().find(isWork);
      if (target && target.kind !== 'result' && target.kind !== 'thinking') {
        if (output) {
          target.detail = [target.detail, output].filter(Boolean).join('\n');
          target.output = [target.output, output].filter(Boolean).join('\n');
        }
        target.status = data.isError === true || data.is_error === true ? 'failed' : 'done';
      }
    } else if (kind === 'error') {
      close();
      blocks.push({kind: 'result', id: `ev-${seq}`, title: firstLine(`${str(data.code, 60) || 'error'}: ${str(data.message, 400)}`), detail: str(data.message, 4000),
        status: 'failed', ...(at ? {atMs: at} : {})});
    } else if (kind === 'done') {
      const summary = str(data.summary ?? data.result, 8000).trim();
      const failed = data.status === 'failed' || data.status === 'cancelled';
      if (isWork(last) && last.kind === 'result' && !summary) { last.status = failed ? 'failed' : 'done'; continue; }
      close();
      if (summary || failed) blocks.push({kind: 'result', id: `ev-${seq}`, title: firstLine(summary) || str(data.status, 40), detail: summary,
        status: failed ? 'failed' : 'done', ...(at ? {atMs: at} : {})});
    }
  }
  if (!open) close();
  // Steers sent from here that the run has not reached yet stay at the end, where the owner put them.
  for (const steer of pendingSteers) blocks.push(steer);
  return {prompt, blocks};
}

const traceKind = (kind: TraceKind): RunBlockKind => kind === 'thinking' ? 'thinking' : kind === 'command' ? 'command' : kind === 'edit' ? 'file'
  : kind === 'search' ? 'search' : 'tool';
const traceStatus = (status: TraceStep['status']): RunBlockStatus => status === 'running' ? 'running' : status === 'failed' ? 'failed' : 'done';

/**
 * A phone Task's conversation as blocks: its first request is the prompt, every later message from the owner a steer,
 * each reply's steps the work and its answer the result.
 */
export function blocksFromSession(messages: readonly MessageBlock[], t: TaskTraceText, translate: (key: string) => string): TaskRunView {
  let prompt = '';
  const blocks: RunBlock[] = [];
  for (const message of messages) {
    if (message.role === 'user') {
      const said = message.text.trim();
      if (!prompt && !blocks.length) prompt = said;
      else if (said) blocks.push({kind: 'steer', id: `steer-${message.id}`, text: said, atMs: message.startedAtMs ?? 0});
      continue;
    }
    for (const step of traceSteps(message, t, translate)) {
      blocks.push({kind: step.kind === 'note' ? 'thinking' : traceKind(step.kind), id: step.id, title: step.label, detail: step.detail, status: traceStatus(step.status)});
    }
    const answer = message.text.trim();
    if (answer) blocks.push({kind: 'result', id: `result-${message.id}`, title: firstLine(answer), detail: answer,
      status: message.active ? 'running' : message.status === 'failed' ? 'failed' : 'done', ...(message.completedAtMs ? {atMs: message.completedAtMs} : {})});
  }
  return {prompt, blocks};
}

/** An imported conversation: the first message from the owner is the prompt, later ones steers, the agent's replies results. */
export function blocksFromTranscript(messages: readonly ImportedMessage[]): TaskRunView {
  let prompt = '';
  const blocks: RunBlock[] = [];
  for (const message of messages) {
    if (message.role === 'user') {
      if (!prompt && !blocks.length) prompt = message.text;
      else blocks.push({kind: 'steer', id: `steer-${message.seq}`, text: message.text, atMs: message.atMs});
    } else {
      blocks.push({kind: message.role === 'assistant' ? 'result' : 'tool', id: `msg-${message.seq}`, title: firstLine(message.text), detail: message.text,
        status: 'done', ...(message.atMs ? {atMs: message.atMs} : {})});
    }
  }
  return {prompt, blocks};
}

/** A steer just sent from the sheet: shown at once at the end of the run, marked pending until the run records it. */
export function withSteer(view: TaskRunView, text: string, atMs: number, id: string): TaskRunView {
  const said = text.trim();
  if (!said) return view;
  return {...view, blocks: [...view.blocks, {kind: 'steer', id, text: said, atMs, pending: true}]};
}

/**
 * Steers sent from the sheet that the run's record already shows (same text, at or after the send) are dropped; the
 * rest stay pending after the recorded blocks.
 */
export function reconcileSteers(view: TaskRunView, sent: readonly SteerBlock[]): TaskRunView {
  const recorded = view.blocks.filter((block): block is SteerBlock => block.kind === 'steer').map(block => block.text.trim());
  const pending = sent.filter(steer => {
    const index = recorded.indexOf(steer.text.trim());
    if (index < 0) return true;
    recorded.splice(index, 1);
    return false;
  });
  return pending.length ? {...view, blocks: [...view.blocks, ...pending]} : view;
}

/** The block a run is writing now (the one with the pulse cursor), if any. */
/** Lines the run sheet's prompt block shows before it folds. */
export const PROMPT_LINES = 4;
/** Width units of one prompt line on a phone (a CJK character counts two), for the estimate before layout reports. */
const PROMPT_LINE_UNITS = 44;
const WIDE = /[\u1100-\u115f\u2e80-\ua4cf\uac00-\ud7a3\uf900-\ufaff\ufe30-\ufe4f\uff00-\uff60\uffe0-\uffe6]/;

/** Whether a prompt likely runs past {@link PROMPT_LINES} lines: its paragraphs' wrapped lines, wide characters counted twice. */
export function promptLooksLong(text: string, lines = PROMPT_LINES, unitsPerLine = PROMPT_LINE_UNITS): boolean {
  let total = 0;
  for (const paragraph of text.trim().split('\n')) {
    let units = 0;
    for (const char of paragraph) units += WIDE.test(char) ? 2 : 1;
    total += Math.max(1, Math.ceil(units / unitsPerLine));
    if (total > lines) return true;
  }
  return false;
}

export function liveBlockId(view: TaskRunView, open: boolean): string | null {
  if (!open) return null;
  for (let index = view.blocks.length - 1; index >= 0; index--) {
    const block = view.blocks[index];
    if (block.kind === 'steer') return null;
    if (block.status === 'running') return block.id;
    return null;
  }
  return null;
}

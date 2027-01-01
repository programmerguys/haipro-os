/**
 * A delegated run as the conversation it was, for the run's own page (components/RemoteTaskScreen): what the owner
 * asked, what the agent said, and between its messages the steps it took, as the chat draws a reply's steps. It reads
 * the same blocks as the Task run sheet (model/taskRun). Free of React and React Native.
 */
import {fill, type TaskTraceText} from '../i18n/taskTrace.ts';
import type {RunBlock, TaskRunView, WorkBlock} from './taskRun.ts';
import {commandProgram, reasoningHeading, type TraceCounts, type TraceKind, type TraceStep} from './taskTrace.ts';

export interface StepsPart {kind: 'steps'; id: string; steps: TraceStep[]; counts: TraceCounts; live: boolean}
export interface SaidPart {kind: 'said'; id: string; text: string; live: boolean; failed: boolean}
export interface AskedPart {kind: 'asked'; id: string; text: string; pending: boolean}
export type RunPart = StepsPart | SaidPart | AskedPart;

export interface RunConversation {
  /** What the owner asked for, in their words. */
  request: string;
  parts: RunPart[];
}

/** Taku Live tells the agent how to answer, below the spoken words (TakuLiveCodex.prompt). The owner did not say that. */
const VOICE_NOTE = /\s*\n\n\(Said by voice on my phone\.[^\n]*\)\s*$/;
export const spokenRequest = (prompt: string): string => prompt.replace(VOICE_NOTE, '').trim();

const clip = (text: string, max: number) => text.length > max ? `${text.slice(0, max - 1)}…` : text;
const firstLine = (text: string) => (text.trim().split('\n', 1)[0] ?? '').trim();
const shortPath = (path: string) => path.split('/').slice(-2).join('/');
const stepKind: Record<WorkBlock['kind'], TraceKind> = {thinking: 'thinking', command: 'command', file: 'edit', search: 'search', tool: 'tool', result: 'note'};

function stepOf(block: WorkBlock, t: TaskTraceText): TraceStep {
  const running = block.status === 'running', failed = block.status === 'failed';
  const subject = block.subject?.trim() ?? '';
  const line = clip(firstLine(subject).replace(/\s+/g, ' '), 90);
  let label = block.title, detail = block.detail.trim();
  if (block.kind === 'thinking') label = reasoningHeading(block.detail) || (running ? t.thinking : t.thought);
  else if (block.kind === 'command' && subject) {
    label = fill(running ? t.running : failed ? t.failedRun : t.ran, {program: line || commandProgram(subject)});
    detail = [`$ ${subject}`, block.output?.trim()].filter(Boolean).join('\n');
  } else if (block.kind === 'file' && subject) {
    label = fill(running ? t.editing : t.edited, {path: shortPath(line)});
    detail = [subject, block.output?.trim()].filter(Boolean).join('\n');
  } else if (block.kind === 'search' && subject) {
    label = fill(running ? t.searching : t.searched, {query: clip(line, 60)});
    detail = [subject.length > 60 ? subject : '', block.output?.trim()].filter(Boolean).join('\n');
  }
  return {id: block.id, kind: block.kind === 'tool' && /^agent\b/i.test(block.title) ? 'agent' : stepKind[block.kind], label, detail,
    status: running ? 'running' : failed ? 'failed' : 'completed'};
}

function countsOf(blocks: readonly WorkBlock[]): TraceCounts {
  return {steps: blocks.length, commands: blocks.filter(block => block.kind === 'command').length,
    files: new Set(blocks.filter(block => block.kind === 'file').map(block => block.subject || block.title)).size,
    searches: blocks.filter(block => block.kind === 'search').length};
}

/** A run closes with a summary, which is the end of its last message once more, sometimes cut. */
const bare = (text: string) => text.replace(/^[\s….]+|[\s….]+$/g, '').replace(/\s+/g, ' ');
const repeats = (summary: string, said: string) => !bare(summary) || bare(said).includes(bare(summary));

/**
 * [open]: the run goes on, so the conversation ends with a live step: the one at work, or "Thinking" between two.
 * [summary] is the run's own report, for a record without any message and for one that broke off without a reason.
 */
export function runConversation(view: TaskRunView, open: boolean, t: TaskTraceText, summary = ''): RunConversation {
  const parts: RunPart[] = [];
  let group: WorkBlock[] = [];
  const close = () => {
    if (group.length) parts.push({kind: 'steps', id: `steps-${group[0].id}`, steps: group.map(block => stepOf(block, t)), counts: countsOf(group), live: false});
    group = [];
  };
  let lastSaid = '', broke = false;
  view.blocks.forEach((block: RunBlock, index) => {
    if (block.kind === 'steer') {
      close();
      if (block.text) parts.push({kind: 'asked', id: block.id, text: block.text, pending: block.pending === true});
    } else if (block.kind === 'result') {
      const text = block.detail.trim();
      const closing = index === view.blocks.length - 1;
      if (closing && !open && block.status === 'failed') broke = true;
      if (!text || (closing && lastSaid && repeats(text, lastSaid))) return;
      close();
      parts.push({kind: 'said', id: block.id, text, live: open && block.status === 'running', failed: block.status === 'failed'});
      lastSaid = text;
    } else group.push(block);
  });
  if (open) {
    const last = parts[parts.length - 1];
    const writing = !group.length && last?.kind === 'said' && last.live;
    if (!writing) {
      const steps = group.map(block => stepOf(block, t));
      if (steps.every(step => step.status !== 'running')) steps.push({id: 'live', kind: 'thinking', label: t.thinking, detail: '', status: 'running'});
      parts.push({kind: 'steps', id: group.length ? `steps-${group[0].id}` : 'steps-live', steps, counts: countsOf(group), live: true});
    }
  } else {
    close();
    // Nothing was said, or the run broke off and only its report says why.
    if (summary.trim() && (!lastSaid || (broke && !repeats(summary, lastSaid)))) parts.push({kind: 'said', id: 'summary', text: summary.trim(), live: false, failed: broke});
  }
  return {request: spokenRequest(view.prompt), parts};
}

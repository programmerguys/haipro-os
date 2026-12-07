/**
 * Inspired by pingdotgg/t3code (MIT License): a computer's delegated run drawn as a Task turn, the same live steps
 * and the same fold once it ends, so a remote Task reads like one on this phone.
 *
 * The run's page reads `delegate/status` (the phone's record, refreshed from the machine while it is open): the
 * card fields, and while it runs the machine's live summary and the tail of its output. This module turns that
 * answer into trace steps and an answer text. Untrusted input, parsed defensively; free of React and native imports.
 */
import {elapsedOf, isOpen, mergeDelegation, modelLabel, parseDelegation, type Delegation} from './delegation.ts';
import type {ItemStatus} from './session.ts';
import type {TraceCounts, TraceStep} from './taskTrace.ts';
import {fill, type TaskTraceText} from '../i18n/taskTrace.ts';
import type {Computer} from './computers.ts';

export interface RemoteLive {status: string; summary: string; outputTail: string; elapsedMs: number}
export interface RemoteRead {delegation: Delegation; live: RemoteLive | null; unreachable: boolean}

const record = (value: unknown): Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
  ? value as Record<string, unknown> : {};
const text = (value: unknown, max: number) => typeof value === 'string' ? value.replace(/[\u0000-\u0008\u000b-\u001f\u007f]+/g, ' ').slice(0, max) : '';

/** A `delegate/status` answer, or null when it names no run. A newer read never reopens a finished run. */
export function parseRemoteStatus(value: unknown, prior: Delegation | null = null): RemoteRead | null {
  const root = record(value);
  const parsed = parseDelegation(root.card) ?? parseDelegation(root.task);
  if (!parsed) return null;
  const delegation = prior && prior.taskId === parsed.taskId ? mergeDelegation(prior, parsed) : parsed;
  const raw = record(root.live);
  const live = root.live && isOpen(delegation.status) ? {status: text(raw.status, 16), summary: text(raw.summary, 2000).trim(),
    outputTail: text(raw.outputTail, 2000).trim(), elapsedMs: typeof raw.elapsedMs === 'number' && raw.elapsedMs >= 0 ? raw.elapsedMs : 0} : null;
  return {delegation, live, unreachable: typeof root.refreshError === 'string'};
}

export const remoteItemStatus = (delegation: Delegation): ItemStatus => delegation.status === 'running' ? 'running'
  : delegation.status === 'queued' ? 'waiting' : delegation.status === 'completed' ? 'completed'
    : delegation.status === 'failed' ? 'failed' : 'stopped';

/** "Claude Opus 5.5". */
export const remoteModel = (delegation: Delegation): string => modelLabel(delegation);

/**
 * The run as steps: where and with which model it started, the machine's newest progress lines while it runs, and
 * its output (tail) as one command-like step that opens to the text.
 */
export function remoteSteps(delegation: Delegation, live: RemoteLive | null, computer: Computer | null, t: TaskTraceText): TraceStep[] {
  const open = isOpen(delegation.status);
  const name = computer?.label || delegation.nodeLabel || delegation.nodeId;
  const model = remoteModel(delegation);
  const steps: TraceStep[] = [{id: `${delegation.taskId}/start`, kind: 'agent', label: [fill(t.started, {name}), model].filter(Boolean).join(' · '),
    detail: [delegation.title, delegation.remoteThreadId && `T3 · ${delegation.remoteThreadId}`].filter(Boolean).join('\n'),
    status: delegation.status === 'queued' ? 'waiting' : 'completed'}];
  const progress = (live?.summary ?? '').split('\n').map(line => line.trim()).filter(Boolean).slice(-4);
  progress.forEach((line, index) => steps.push({id: `${delegation.taskId}/note/${index}`, kind: 'note', label: line, detail: '', status: 'completed'}));
  const output = live?.outputTail ?? '';
  if (output) steps.push({id: `${delegation.taskId}/output`, kind: 'command', label: t.output, detail: output, status: open ? 'running' : 'completed'});
  if (open && delegation.status === 'running' && steps.every(step => step.status !== 'running')) {
    steps.push({id: `${delegation.taskId}/live`, kind: 'thinking', label: t.thinking, detail: '', status: 'running'});
  }
  return steps;
}

export const remoteCounts = (steps: readonly TraceStep[]): TraceCounts => ({steps: steps.length, commands: 0, files: 0, searches: 0});

/** The run's time: the machine's own measure when it gave one, else the phone's clock. */
export function remoteDuration(delegation: Delegation, live: RemoteLive | null, now: number): number | null {
  if (isOpen(delegation.status) && live?.elapsedMs) return live.elapsedMs;
  const ms = elapsedOf(delegation, now);
  return ms > 0 ? ms : null;
}

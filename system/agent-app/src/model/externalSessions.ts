/**
 * Conversations the owner started on a computer in another tool (T3 Code, Codex, Claude Code), as the sidebar's
 * Task list shows them once the computer has scanned them in, and as the page that opens one shows its history.
 *
 * An imported conversation stays the other tool's until the owner writes in it from the phone: the first message
 * adopts it, i.e. the computer copies its history into a HaiPro Task (a delegated run with its own `taskId`) and
 * HaiPro carries on from there. Until then its row carries a small mark of where it came from; once adopted the
 * mark goes and the row is an ordinary Task.
 *
 * The gateway contract (action `delegates`, which forwards `operation` and `args` to the task service):
 *   - `sessions_list` `{limit}` → `{sessions: [{nodeId, nodeLabel?, originSource|provider, sessionId, title,
 *     preview?, updatedAtMs|updatedAt, adopted?, adoptedTaskId?, cwd?, projectId?, model?}], errors?}`
 *   - `sessions_read` `{nodeId, source, sessionId, limit}` → `{title?, messages: [{seq, role, text, timestampMs|at?}], hasMore?}`
 *   - `adopt` `{nodeId, source, sourceSessionId, prompt}` → `{taskId, card?, alreadyAdopted?}`: the first message rides
 *     along and starts the HaiPro run (unless `alreadyAdopted`, in which case the caller sends it with `send`).
 *   - `send` `{taskId, prompt}` → `{taskId, status, ...}`: every later message of an adopted conversation.
 * A broker that predates these operations answers `UNSUPPORTED_DELEGATE_OPERATION`; the app then shows the imported
 * history as it is and says that taking it over needs a newer system. Every value is untrusted and parsed here, free
 * of React and native imports, so it runs in plain Node tests.
 */
import {parseDelegation, type Delegation} from './delegation.ts';

export type OriginSource = 't3' | 'codex' | 'claude';
export const ORIGIN_SOURCES: readonly OriginSource[] = ['t3', 'codex', 'claude'];

export interface ExternalSession {
  /** `nodeId/source/sessionId`: unique across computers and tools. */
  key: string;
  nodeId: string;
  nodeLabel: string;
  source: OriginSource;
  sessionId: string;
  title: string;
  preview: string;
  /** Milliseconds. */
  updatedAtMs: number;
  adopted: boolean;
  /** The HaiPro Task it became, once adopted. */
  taskId: string;
  model: string;
  /** The working directory the conversation ran in on that computer, when the scan knows it (raw, as listed). */
  cwd?: string;
  /** The HaiPro Project the computer already filed it under, when it says so. */
  projectId?: string;
}

export type MessageRole = 'user' | 'assistant' | 'other';
export interface ImportedMessage {seq: number; role: MessageRole; text: string; atMs: number}
export interface ImportedTranscript {title: string; messages: ImportedMessage[]; hasMore: boolean}

const record = (value: unknown): Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
  ? value as Record<string, unknown> : {};
const clean = (value: unknown, max: number): string => typeof value === 'string'
  ? value.replace(/[\u0000-\u0008\u000b-\u001f\u007f]+/g, ' ').trim().slice(0, max) : '';
const ms = (value: unknown): number => typeof value !== 'number' || !(value > 0) ? 0 : value < 100_000_000_000 ? value * 1000 : value;
const SESSION_ID = /^[A-Za-z0-9][A-Za-z0-9_.:@-]{0,127}$/;
const NODE_ID = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$/;
export const TASK_ID = /^dg_[0-9a-f]{8,32}$/;

/** The tool a conversation came from, or null for one this app does not mark ("claude-code" and "claude_code" are Claude). */
export function originSource(value: unknown): OriginSource | null {
  const name = typeof value === 'string' ? value.trim().toLowerCase().replace(/[\s_]+/g, '-') : '';
  if (name === 't3' || name === 't3-code' || name === 't3code') return 't3';
  if (name === 'codex' || name === 'codex-cli') return 'codex';
  if (name === 'claude' || name === 'claude-code' || name === 'claudecode') return 'claude';
  return null;
}

export const sessionKey = (nodeId: string, source: OriginSource, sessionId: string) => `${nodeId}/${source}/${sessionId}`;

export function parseExternalSession(value: unknown): ExternalSession | null {
  const row = record(value);
  const nodeId = clean(row.nodeId, 64);
  const source = originSource(row.originSource ?? row.source ?? row.provider);
  const sessionId = clean(row.sessionId ?? row.id, 128);
  if (!NODE_ID.test(nodeId) || !source || !SESSION_ID.test(sessionId)) return null;
  const taskId = clean(row.adoptedTaskId ?? row.taskId, 40);
  const adopted = row.adopted === true || TASK_ID.test(taskId);
  const cwd = clean(row.cwd, 1024), projectId = clean(row.projectId, 80);
  return {key: sessionKey(nodeId, source, sessionId), nodeId, nodeLabel: clean(row.nodeLabel, 80) || nodeId, source, sessionId,
    title: clean(row.title, 200), preview: clean(row.preview, 300), updatedAtMs: ms(row.updatedAtMs ?? row.updatedAt),
    adopted, taskId: TASK_ID.test(taskId) ? taskId : '', model: clean(row.model, 80),
    ...(cwd ? {cwd} : {}), ...(projectId ? {projectId} : {})};
}

/** `sessions_list`'s answer: its rows (one per key, archived ones left out). */
export function parseSessionList(value: unknown): ExternalSession[] {
  const root = record(value);
  const rows = Array.isArray(value) ? value : Array.isArray(root.sessions) ? root.sessions : [];
  const seen = new Set<string>();
  const sessions: ExternalSession[] = [];
  for (const row of rows) {
    if (record(row).archived === true) continue;
    const session = parseExternalSession(row);
    if (!session || seen.has(session.key)) continue;
    seen.add(session.key);
    sessions.push(session);
  }
  return sessions;
}

/** `sessions_read`'s answer, oldest first; messages with no text are dropped. */
export function parseTranscript(value: unknown): ImportedTranscript {
  const root = record(value);
  const rows = Array.isArray(root.messages) ? root.messages : [];
  const messages: ImportedMessage[] = [];
  for (const raw of rows) {
    const row = record(raw);
    const text = typeof row.text === 'string' ? row.text.replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]+/g, '').slice(0, 8000).trim() : '';
    const seq = typeof row.seq === 'number' && Number.isInteger(row.seq) && row.seq >= 1 ? row.seq : messages.length + 1;
    if (!text) continue;
    const role: MessageRole = row.role === 'user' ? 'user' : row.role === 'assistant' || row.role === 'agent' ? 'assistant' : 'other';
    messages.push({seq, role, text, atMs: ms(row.timestampMs ?? row.atMs ?? row.at)});
  }
  messages.sort((a, b) => a.seq - b.seq);
  return {title: clean(root.title, 200), messages, hasMore: root.hasMore === true};
}

/** `adopt`'s answer: the new Task's id (top level or on its card), the card when given, and whether it was already adopted. */
export function parseAdoption(value: unknown): {taskId: string; card: Delegation | null; alreadyAdopted: boolean} | null {
  const root = record(value);
  const card = parseDelegation(root.card) ?? parseDelegation(root.task);
  const raw = clean(root.taskId, 40) || card?.taskId || '';
  return TASK_ID.test(raw) ? {taskId: raw, card, alreadyAdopted: root.alreadyAdopted === true} : null;
}

/**
 * Conversations still to show as imported rows: not adopted, or adopted into a Task the computers' list does not
 * carry yet (then it opens as that Task). Adopted ones the list already has are left to their Task row.
 */
export function pendingSessions(sessions: readonly ExternalSession[], delegations: readonly Delegation[], adoptedHere: ReadonlyMap<string, string> = new Map()): ExternalSession[] {
  const tasks = new Set(delegations.map(delegation => delegation.taskId));
  return sessions.map(session => {
    const taskId = adoptedHere.get(session.key);
    return taskId && !session.adopted ? {...session, adopted: true, taskId} : session;
  }).filter(session => !(session.adopted && session.taskId && tasks.has(session.taskId)));
}

/** Search over an imported conversation: its title, preview, machine and tool, every word. */
export function sessionMatches(session: ExternalSession, query: string): boolean {
  const words = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
  const text = `${session.title} ${session.preview} ${session.nodeLabel} ${sourceName(session.source)}`.toLowerCase();
  return words.every(word => text.includes(word));
}

/** The tool's own name. */
export const sourceName = (source: OriginSource): string => ({t3: 'T3 Code', codex: 'Codex', claude: 'Claude Code'})[source];

/** Whether an error from the gateway means this system's broker has no such operation yet. */
export const unsupportedOperation = (code: string): boolean =>
  code === 'UNSUPPORTED_DELEGATE_OPERATION' || code === 'UNSUPPORTED_ACTION' || code === 'UNSUPPORTED_OPERATION';

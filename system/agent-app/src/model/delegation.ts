/**
 * Delegated work on the owner's machines as the chat's delegation cards see it: who does it (provider family and
 * model), where (machine and runtime: the Mac's T3 Server or a local CLI), and how it stands now.
 *
 * A card starts from the reply's own `delegate/start` (or `delegate/send`, the next turn of a native run) call (the
 * tool activity: its arguments and the task service's answer) and is kept current by the task service's records
 * (gateway action `delegates`, operations list / status / events / cancel). Every value from either source is untrusted text and is parsed defensively here, so this module runs in
 * plain Node tests. Older answers that carry only `runner` / `model` (before provider and backend existed) still
 * become cards.
 */
import type {Activity} from './session';

export type DelegationProvider = 'claude' | 'codex' | 'gemini' | 'auto';
export type DelegationStatus = 'queued' | 'running' | 'completed' | 'failed' | 'cancelled';
export type DelegationBackend = 't3' | 'cli' | 'native' | 'auto' | '';
export type DelegationEffort = 'low' | 'medium' | 'high' | 'max' | '';

export interface Delegation {
  taskId: string;
  title: string;
  nodeId: string;
  nodeLabel: string;
  provider: DelegationProvider;
  model: string;
  effort: DelegationEffort;
  backend: DelegationBackend;
  remoteThreadId: string;
  status: DelegationStatus;
  /** When the run began, on the phone's clock (ms); 0 when unknown. */
  startedAtMs: number;
  /** When it ended (ms); 0 while open. */
  finishedAtMs: number;
  /** The machine's own measure of a finished run (ms), preferred over the two clocks above when present. */
  elapsedMs?: number;
  /** The end (or live tail) of the remote agent's output: untrusted, shown as plain text. */
  summary: string;
  /** Which turn of a multi-turn native run this is (1 for every older or single-turn record). */
  turn: number;
  /** The open turn's latest step ("Bash pytest -q", the reply so far); "" when finished or unknown. Untrusted. */
  progress: string;
  /** The project this run belongs to (`proj_…`), when started or moved under one. */
  projectId?: string;
  /** The phone conversation that dispatched it, when the task service recorded one. */
  conversationId?: string;
  /** The instruction the run was given (`promptPreview`, else `prompt`); untrusted, shown as plain text. */
  prompt?: string;
  /** The machine's number as the task service counts them (1, 2 …), when it says. */
  nodeIndex?: number;
  /** When the task service recorded the dispatch, and last touched the record (ms). */
  createdAtMs?: number;
  updatedAtMs?: number;
}

const TASK_ID = /^dg_[0-9a-f]{8,32}$/;
const PROJECT_ID = /^proj_[0-9a-f]{16}$/;
const MODEL = /^[A-Za-z0-9][A-Za-z0-9_.:/@-]{0,79}$/;
const NODE_ID = /^[a-z0-9][a-z0-9_-]{0,31}$/;
const REMOTE_THREAD = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$/;
const CONVERSATION_ID = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$/;
/** The longest prompt a card keeps (it shows three lines; the run sheet shows the whole of what it keeps). */
export const PROMPT_MAX = 2000;
const STATUSES: readonly DelegationStatus[] = ['queued', 'running', 'completed', 'failed', 'cancelled'];
const EFFORTS: readonly DelegationEffort[] = ['low', 'medium', 'high', 'max'];
export const MAX_TURNS = 200;

const record = (value: unknown): Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
  ? value as Record<string, unknown> : {};
const text = (value: unknown, max = 120): string => typeof value === 'string'
  ? value.replace(/[\u0000-\u0008\u000b-\u001f\u007f]+/g, ' ').trim().slice(0, max) : '';
const millis = (value: unknown): number => typeof value === 'number' && Number.isFinite(value) && value > 0 && value < 1e14 ? Math.floor(value) : 0;

export const isOpen = (status: DelegationStatus): boolean => status === 'queued' || status === 'running';

/**
 * An open run nobody has confirmed for longer than any run may last (the task service's 4 h ceiling plus its
 * 10 min wait margin) is not shown as still running: its card says the state is unknown instead of ticking on.
 */
export const STALE_AFTER_MS = (4 * 60 + 10) * 60_000;
export const isStale = (delegation: Delegation, now: number, confirmed: boolean): boolean =>
  isOpen(delegation.status) && !confirmed && delegation.startedAtMs > 0 && now - delegation.startedAtMs > STALE_AFTER_MS;

/** The provider family any source names: T3 Server instances (`claudeAgent`, `antigravity`) and runner names fold in. */
export function normalizeProvider(raw: unknown): DelegationProvider | null {
  const key = typeof raw === 'string' ? raw.trim().toLowerCase().replace(/[_-]/g, '') : '';
  if (['claude', 'claudeagent', 'claudecode', 'anthropic'].includes(key)) return 'claude';
  if (['codex', 'openai', 'gpt'].includes(key)) return 'codex';
  if (['gemini', 'antigravity', 'agy', 'google'].includes(key)) return 'gemini';
  if (key === 'auto' || key === 't3' || key === 't3code') return 'auto';
  return null;
}

/** An older record's provider from its runner or model (`claude`, `gpt-6.2-sol`, `gemini-4-neon` …). */
export function inferProvider(runner: unknown, model: unknown): DelegationProvider {
  const named = normalizeProvider(runner);
  if (named && named !== 'auto') return named;
  const m = typeof model === 'string' ? model.toLowerCase() : '';
  if (/^claude|opus|sonnet|fable|haiku/.test(m)) return 'claude';
  if (/^(gpt|codex|o[0-9])/.test(m)) return 'codex';
  if (/^gemini/.test(m)) return 'gemini';
  const r = typeof runner === 'string' ? runner.toLowerCase() : '';
  if (r.includes('claude')) return 'claude';
  if (r.includes('codex')) return 'codex';
  if (r.includes('gemini') || r.includes('agy')) return 'gemini';
  return 'auto';
}

/**
 * One delegation out of any record that describes it: a start answer, a `card`, a stored task row or a
 * `remote_delegate` event payload. Null without a valid task ID.
 */
export function parseDelegation(value: unknown): Delegation | null {
  const row = record(value);
  const taskId = text(row.taskId, 40);
  if (!TASK_ID.test(taskId)) return null;
  const rawStatus = text(row.status, 16);
  const status: DelegationStatus = rawStatus === 'start_failed' ? 'failed'
    : (STATUSES as readonly string[]).includes(rawStatus) ? rawStatus as DelegationStatus : 'running';
  const model = MODEL.test(text(row.model, 80)) ? text(row.model, 80) : '';
  const named = normalizeProvider(row.provider);
  const provider = named && named !== 'auto' ? named : inferProvider(row.runner, model);
  const backendText = text(row.backend, 8);
  const namedT3 = /^t3(code)?$/i.test(text(row.provider, 16));
  const backend: DelegationBackend = backendText === 't3' || backendText === 'cli' || backendText === 'native' || backendText === 'auto' ? backendText
    : namedT3 ? 't3' : '';
  const effortText = text(row.effort, 8) as DelegationEffort;
  const nodeId = NODE_ID.test(text(row.nodeId, 32)) ? text(row.nodeId, 32) : '';
  const remote = text(row.remoteThreadId, 128);
  const elapsed = typeof row.elapsedMs === 'number' && Number.isFinite(row.elapsedMs) && row.elapsedMs >= 0 && !isOpen(status)
    ? Math.floor(row.elapsedMs) : undefined;
  const projectIdText = text(row.projectId, 40);
  const projectId = PROJECT_ID.test(projectIdText) ? projectIdText : undefined;
  const conversationText = text(row.conversationId, 128);
  const conversationId = CONVERSATION_ID.test(conversationText) ? conversationText : undefined;
  const prompt = text(typeof row.promptPreview === 'string' && row.promptPreview.trim() ? row.promptPreview : row.prompt, PROMPT_MAX);
  const nodeIndex = typeof row.nodeIndex === 'number' && Number.isInteger(row.nodeIndex) && row.nodeIndex >= 1 && row.nodeIndex <= 99 ? row.nodeIndex : undefined;
  const createdAtMs = millis(row.createdAtMs), updatedAtMs = millis(row.updatedAtMs);
  const duration = typeof row.durationMs === 'number' && Number.isFinite(row.durationMs) && row.durationMs >= 0 && !isOpen(status)
    ? Math.floor(row.durationMs) : undefined;
  const turnCount = typeof row.turnCount === 'number' && Number.isInteger(row.turnCount) && row.turnCount >= 1 && row.turnCount <= MAX_TURNS ? row.turnCount : 1;
  return {
    taskId, title: text(row.title, 120), nodeId, nodeLabel: text(row.nodeLabel, 80) || nodeId,
    provider, model, effort: EFFORTS.includes(effortText) ? effortText : '', backend,
    remoteThreadId: REMOTE_THREAD.test(remote) ? remote : '', status,
    startedAtMs: millis(row.startedAtMs) || millis(row.createdAt) || createdAtMs,
    finishedAtMs: isOpen(status) ? 0 : millis(row.finishedAtMs) || millis(row.finishedAt),
    ...(elapsed !== undefined ? {elapsedMs: elapsed} : duration !== undefined ? {elapsedMs: duration} : {}),
    summary: text(row.summary, 1000),
    turn: typeof row.turn === 'number' && Number.isInteger(row.turn) && row.turn >= 1 && row.turn <= MAX_TURNS ? row.turn : turnCount,
    progress: isOpen(status) ? text(row.lastProgress ?? row.progress, 160) : '',
    ...(projectId ? {projectId} : {}),
    ...(conversationId ? {conversationId} : {}),
    ...(prompt ? {prompt} : {}),
    ...(nodeIndex ? {nodeIndex} : {}),
    ...(createdAtMs ? {createdAtMs} : {}),
    ...(updatedAtMs ? {updatedAtMs} : {}),
  };
}

/** Every JSON object embedded in a text (a `content call` Bundle line, a tool's text answer), outermost first. */
export function jsonObjects(source: string, limit = 8): Record<string, unknown>[] {
  const found: Record<string, unknown>[] = [];
  for (let start = source.indexOf('{'); start >= 0 && found.length < limit; start = source.indexOf('{', start + 1)) {
    let depth = 0, quoted = false, escaped = false;
    for (let i = start; i < source.length; i++) {
      const c = source[i];
      if (quoted) {
        if (escaped) escaped = false;
        else if (c === '\\') escaped = true;
        else if (c === '"') quoted = false;
        continue;
      }
      if (c === '"') quoted = true;
      else if (c === '{') depth++;
      else if (c === '}' && --depth === 0) {
        try {
          const parsed: unknown = JSON.parse(source.slice(start, i + 1));
          if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
            found.push(parsed as Record<string, unknown>);
            start = i;  // Nested objects of a parsed one are reached through it, not scanned again.
          }
        } catch { /* Not JSON (shell syntax, a quoted fragment): keep scanning. */ }
        break;
      }
    }
  }
  return found;
}

/** The first object with a delegation task ID, at any depth (`{"ok":true,"result":{taskId…}}`). */
function withTaskId(value: unknown, depth = 0): Record<string, unknown> | null {
  const row = record(value);
  if (TASK_ID.test(text(row.taskId, 40))) return row;
  if (depth > 3) return null;
  for (const key of ['result', 'card', 'task', 'data']) {
    const inner = withTaskId(row[key], depth + 1);
    if (inner) return inner;
  }
  return null;
}

/** The calls that put a run on a card: a new run, and the next turn of a native one. */
const CARD_METHODS = ['delegate/start', 'delegate/send'] as const;

/**
 * The delegations a reply started or continued: each tool activity that called `delegate/start` (or `delegate/send`)
 * and got a task ID back. The call's own arguments fill what an older answer leaves out (provider, model, effort,
 * backend, title).
 */
export function delegationsFromActivity(activity: readonly Pick<Activity, 'id' | 'text' | 'status'>[]): Delegation[] {
  const out: Delegation[] = [];
  const seen = new Set<string>();
  for (const item of activity) {
    const method = CARD_METHODS.find(name => item.text.includes(name));
    if (!method) continue;
    const at = item.text.indexOf(method);
    const firstLine = item.text.split('\n', 1)[0];
    // The arguments: the JSON after the method name on the command line, shell quoting undone where needed.
    const command = firstLine.includes(method) ? firstLine.slice(firstLine.indexOf(method)) : '';
    const spec = jsonObjects(command, 2)[0] ?? jsonObjects(command.replace(/'\\''/g, "'").replace(/\\"/g, '"'), 2)[0] ?? {};
    // The answer follows the command line; a send's own arguments name the task too, so they never count as its answer.
    const afterCall = item.text.indexOf('\n', at);
    const answer = (afterCall >= 0 ? jsonObjects(item.text.slice(afterCall)).map(object => withTaskId(object)).find(Boolean) : undefined)
      ?? (method === 'delegate/start' ? jsonObjects(item.text.slice(at)).map(object => withTaskId(object)).find(Boolean) : undefined);
    if (!answer) continue;
    const merged: Record<string, unknown> = {...answer};
    for (const key of ['provider', 'model', 'effort', 'backend', 'title', 'nodeId'] as const) {
      if (merged[key] === undefined || merged[key] === '' || (key === 'provider' && merged[key] === 'auto')) {
        if (spec[key] !== undefined) merged[key] = spec[key];
      }
    }
    const delegation = parseDelegation(merged);
    if (!delegation || seen.has(delegation.taskId)) continue;
    seen.add(delegation.taskId);
    out.push(delegation);
  }
  return out;
}

/**
 * The newer record over the older one. Within one turn a finished run never reopens (a late "running" from a slow
 * refresh cannot undo "completed"), and fields the newer record leaves empty keep their earlier value. A later turn
 * (`delegate/send`) opens the card again with its own clock and report; a record of an earlier turn changes nothing.
 */
/** The dispatch record's own fields (where it came from, what it was told): the newer record's, else the older's. */
function dispatchFields(base: Delegation, next: Delegation): Partial<Delegation> {
  const out: Partial<Delegation> = {};
  for (const key of ['projectId', 'conversationId', 'prompt', 'nodeIndex', 'createdAtMs', 'updatedAtMs'] as const) {
    const value = next[key] ?? base[key];
    if (value !== undefined) (out as Record<string, unknown>)[key] = value;
  }
  // The dispatch happened once: its earliest known time stands.
  if (base.createdAtMs && next.createdAtMs) out.createdAtMs = Math.min(base.createdAtMs, next.createdAtMs);
  return out;
}

export function mergeDelegation(base: Delegation, next: Delegation | null | undefined): Delegation {
  if (!next || next.taskId !== base.taskId) return base;
  if (next.turn < base.turn) return base;
  if (next.turn > base.turn) {
    const {elapsedMs: _elapsed, ...rest} = base;
    return {
      ...rest,
      title: next.title || base.title, nodeId: next.nodeId || base.nodeId, nodeLabel: next.nodeLabel || base.nodeLabel,
      provider: next.provider !== 'auto' ? next.provider : base.provider, model: next.model || base.model,
      effort: next.effort || base.effort, backend: next.backend && next.backend !== 'auto' ? next.backend : base.backend || next.backend,
      remoteThreadId: next.remoteThreadId || base.remoteThreadId, status: next.status, turn: next.turn,
      // The new turn's own clock: its start (or, unknown, the previous end), never the first turn's.
      startedAtMs: next.startedAtMs > base.startedAtMs ? next.startedAtMs : base.finishedAtMs || next.startedAtMs || base.startedAtMs,
      finishedAtMs: next.finishedAtMs, ...(next.elapsedMs !== undefined ? {elapsedMs: next.elapsedMs} : {}),
      summary: next.summary, progress: next.progress,
      ...dispatchFields(base, next),
    };
  }
  if (!isOpen(base.status) && isOpen(next.status)) return base;
  return {
    ...base,
    title: next.title || base.title, nodeId: next.nodeId || base.nodeId, nodeLabel: next.nodeLabel || base.nodeLabel,
    provider: next.provider !== 'auto' ? next.provider : base.provider, model: next.model || base.model,
    effort: next.effort || base.effort, backend: next.backend && next.backend !== 'auto' ? next.backend : base.backend || next.backend,
    remoteThreadId: next.remoteThreadId || base.remoteThreadId, status: next.status,
    startedAtMs: base.startedAtMs || next.startedAtMs, finishedAtMs: next.finishedAtMs || base.finishedAtMs,
    ...(next.elapsedMs !== undefined ? {elapsedMs: next.elapsedMs} : base.elapsedMs !== undefined ? {elapsedMs: base.elapsedMs} : {}),
    summary: next.summary || base.summary, turn: base.turn,
    progress: isOpen(next.status) ? next.progress || base.progress : '',
    ...dispatchFields(base, next),
  };
}

/** How long it has run (open: until now; finished: frozen at its end). */
export function elapsedOf(delegation: Delegation, now: number): number {
  if (!isOpen(delegation.status)) {
    if (delegation.elapsedMs !== undefined) return delegation.elapsedMs;
    return delegation.startedAtMs && delegation.finishedAtMs ? Math.max(0, delegation.finishedAtMs - delegation.startedAtMs) : 0;
  }
  return delegation.startedAtMs ? Math.max(0, now - delegation.startedAtMs) : 0;
}

/** A stopwatch reading: `00:12`, `02:35`, `1:02:03`. */
export function formatElapsed(ms: number): string {
  const total = Math.max(0, Math.floor(ms / 1000));
  const hours = Math.floor(total / 3600), minutes = Math.floor(total / 60) % 60, seconds = total % 60;
  const pad = (n: number) => String(n).padStart(2, '0');
  return hours > 0 ? `${hours}:${pad(minutes)}:${pad(seconds)}` : `${pad(minutes)}:${pad(seconds)}`;
}

export const providerName: Record<DelegationProvider, string> = {claude: 'Claude', codex: 'Codex', gemini: 'Gemini', auto: 'Agent'};

const word = (part: string): string => {
  if (/^gpt$/i.test(part)) return 'GPT';
  if (/^o[0-9]+$/i.test(part)) return part.toLowerCase();
  if (/^\d+(\.\d+)*$/.test(part)) return part;
  return part.charAt(0).toUpperCase() + part.slice(1).toLowerCase();
};

/**
 * A model ID as a person reads it, without the family name the card already shows:
 * `claude-opus-5-5` → `Opus 5.5`, `claude-fable-5-2` → `Fable 5.2`, `gpt-6.2-sol` → `GPT-6.2 Sol`,
 * `gemini-4-neon` → `Gemini 4 Neon`. Dates and `latest`/`preview` build tags are dropped. Unknown shapes keep
 * their own spelling.
 */
export function friendlyModel(model: string): string {
  const id = model.trim();
  if (!id) return '';
  const tail = id.replace(/^.*\//, '').replace(/@.*$/, '');
  const parts = tail.split(/[-_\s]+/).filter(Boolean).filter(part => !/^\d{8}$/.test(part) && !/^(latest|preview|exp)$/i.test(part));
  if (!parts.length) return id;
  const family = parts[0].toLowerCase();
  if (family === 'claude') {
    // claude-opus-5-5 / claude-3-5-sonnet: the tier name, then the version digits joined by dots.
    const names = parts.slice(1).filter(part => !/^\d+$/.test(part));
    const digits = parts.slice(1).filter(part => /^\d+$/.test(part) && part.length <= 2);
    return [names.map(word).join(' '), digits.join('.')].filter(Boolean).join(' ') || 'Claude';
  }
  if (family === 'gpt') {
    const [version, ...rest] = parts.slice(1);
    return [`GPT${version ? `-${version}` : ''}`, ...rest.map(word)].join(' ');
  }
  if (family === 'gemini') {
    // gemini-2-5-pro reads as Gemini 2.5 Pro; gemini-4-neon as Gemini 4 Neon.
    const rest = parts.slice(1);
    const digits: string[] = [];
    while (rest.length && /^\d+$/.test(rest[0]) && rest[0].length <= 2) digits.push(rest.shift() as string);
    return ['Gemini', digits.join('.'), ...rest.map(word)].filter(Boolean).join(' ');
  }
  return parts.map(word).join(' ');
}

/** The machine's short name: its label, else its ID. */
/** "Claude Opus 5.5", "Gemini 4 Neon": the family, then the model, without saying the family twice. */
export function modelLabel(delegation: Pick<Delegation, 'provider' | 'model'>): string {
  const family = providerName[delegation.provider], model = friendlyModel(delegation.model);
  if (!model) return family;
  return model.toLowerCase().startsWith(family.toLowerCase()) ? model : `${family} ${model}`;
}

export const machineName = (delegation: Delegation): string => delegation.nodeLabel || delegation.nodeId;

/**
 * Stop is two taps: the first asks (`confirm`, which falls back to `idle` after a few seconds), the second stops.
 * While stopping nothing else happens; a failed stop offers Stop again in one tap.
 */
export type StopPhase = 'idle' | 'confirm' | 'stopping' | 'failed';
export const STOP_CONFIRM_MS = 4000;
export function pressStop(phase: StopPhase): {phase: StopPhase; cancel: boolean} {
  switch (phase) {
    case 'idle': return {phase: 'confirm', cancel: false};
    case 'confirm': case 'failed': return {phase: 'stopping', cancel: true};
    default: return {phase, cancel: false};
  }
}

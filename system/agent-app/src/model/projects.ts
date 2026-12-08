/**
 * Projects (v2.0 workspace): long-lived supervisor conversations the owner groups work under, each with its own
 * conversation (`conversationId`) kept apart from TAKU's single chat, and the Tasks that belong to it.
 *
 * Gateway contract (action `projects`, one `op` per call):
 *   list   → {ok, projects: ProjectSummary[]}
 *   create {name, icon?, defaultNodeId?, defaultCwd?, defaultProvider?, defaultModel?, systemPrompt?} → {ok, project}
 *   update {id, ...same fields} → {ok, project}
 *   delete {id} → {ok, id}
 *   tasks  {projectId?: string | null, limit?: number} → {ok, tasks: ProjectTaskSummary[]}
 *
 * Every answer is untrusted text and is parsed defensively. An older system without the action answers
 * UNSUPPORTED_ACTION (or, off device, NATIVE_UNAVAILABLE): the workspace then degrades to projects kept on this phone
 * only (`local: true`), each opening a phone conversation of its own, and never shows an error for it.
 * Free of React and React Native, so it runs in plain Node tests.
 */
import {isOpen, type Delegation} from './delegation.ts';
import type {Computer, DeviceKind} from './computers.ts';
import type {ExternalSession} from './externalSessions.ts';

export interface ProjectSummary {
  id: string;
  name: string;
  /** One monochrome glyph name from PROJECT_ICONS. */
  icon: ProjectIcon;
  /** The project's own supervisor conversation; '' until a local project's first message makes one. */
  conversationId: string;
  defaultNodeId?: string;
  defaultCwd?: string;
  defaultProvider?: string;
  defaultModel?: string;
  systemPrompt?: string;
  archived: boolean;
  runningTaskCount: number;
  latestSummary?: string;
  /** The newest plain-text message in this Bot's conversation, for the idle sidebar row. */
  lastMessagePreview?: string;
  /** When that newest message was sent or completed (Unix ms). */
  lastMessageAt?: number;
  /** Canonical live activity while the Bot is working (e.g. 'thinking', 'reading', 'browsing', 'computer'). */
  activeActivity?: string;
  /** Optional concise human-readable status while working (e.g. reasoning heading). */
  activeStatusText?: string;
  createdAtMs: number;
  updatedAtMs: number;
  /** Kept on this phone only, because the system has no `projects` action yet. Never sent to the gateway. */
  local?: boolean;
}

export type ProjectTaskKind = 'local' | 'delegate' | 'imported';
export type ProjectTaskStatus = 'queued' | 'running' | 'needsYou' | 'completed' | 'failed' | 'cancelled';

export interface ProjectTaskSummary {
  id: string;
  kind: ProjectTaskKind;
  title: string;
  prompt: string;
  status: ProjectTaskStatus;
  nodeId?: string;
  nodeLabel?: string;
  provider?: string;
  model?: string;
  projectId?: string;
  startedAtMs: number;
  updatedAtMs: number;
  durationMs?: number;
}

export interface ProjectDraft {
  name: string;
  icon?: ProjectIcon;
  defaultNodeId?: string;
  defaultCwd?: string;
  defaultProvider?: string;
  defaultModel?: string;
  systemPrompt?: string;
}

/** The looks a project may wear: as a Bot, each names one of the eight Taku-sibling faces (chat/BotAvatar). */
export const PROJECT_ICONS = ['folder', 'code', 'rocket', 'book', 'chart', 'bolt', 'flask', 'globe'] as const;
export type ProjectIcon = typeof PROJECT_ICONS[number];

export const MAX_PROJECT_NAME = 40;
export const MAX_CWD = 240;

const record = (value: unknown): Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value)
  ? value as Record<string, unknown> : {};
const text = (value: unknown, max = 120): string => typeof value === 'string'
  ? value.replace(/[\u0000-\u0008\u000b-\u001f\u007f]+/g, ' ').trim().slice(0, max) : '';
const multiline = (value: unknown, max: number): string => typeof value === 'string'
  ? value.replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]+/g, '').trim().slice(0, max) : '';
const millis = (value: unknown): number => typeof value === 'number' && Number.isFinite(value) && value > 0 && value < 1e14 ? Math.floor(value) : 0;
const count = (value: unknown): number => typeof value === 'number' && Number.isInteger(value) && value > 0 ? Math.min(value, 999) : 0;
const optional = (key: string, value: string): Record<string, string> => value ? {[key]: value} : {};

export const projectIcon = (value: unknown): ProjectIcon =>
  (PROJECT_ICONS as readonly string[]).includes(value as string) ? value as ProjectIcon : 'folder';

export function parseProject(value: unknown): ProjectSummary | null {
  const raw = record(value);
  const id = text(raw.id, 80), name = text(raw.name, MAX_PROJECT_NAME);
  if (!id || !name) return null;
  const created = millis(raw.createdAtMs);
  return {
    id, name, icon: projectIcon(raw.icon), conversationId: text(raw.conversationId, 128),
    ...optional('defaultNodeId', text(raw.defaultNodeId, 32)), ...optional('defaultCwd', text(raw.defaultCwd, MAX_CWD)),
    ...optional('defaultProvider', text(raw.defaultProvider, 32)), ...optional('defaultModel', text(raw.defaultModel, 80)),
    ...optional('systemPrompt', multiline(raw.systemPrompt, 4000)),
    archived: raw.archived === true, runningTaskCount: count(raw.runningTaskCount),
    ...optional('latestSummary', text(raw.latestSummary, 160)),
    ...optional('lastMessagePreview', text(raw.lastMessagePreview, 160)),
    ...(millis(raw.lastMessageAt) ? {lastMessageAt: millis(raw.lastMessageAt)} : {}),
    ...optional('activeActivity', text(raw.activeActivity, 32)),
    ...optional('activeStatusText', text(raw.activeStatusText, 80)),
    createdAtMs: created, updatedAtMs: millis(raw.updatedAtMs) || created,
    ...(raw.local === true ? {local: true} : {}),
  };
}

/** `op:"list"`: the live projects, most recently active first. Archived ones are left out of the sidebar. */
export function parseProjectList(value: unknown): ProjectSummary[] {
  const rows = record(value).projects;
  if (!Array.isArray(rows)) return [];
  const seen = new Set<string>();
  return rows.map(parseProject).filter((project): project is ProjectSummary => {
    if (!project || project.archived || seen.has(project.id)) return false;
    seen.add(project.id);
    return true;
  }).sort((a, b) => b.updatedAtMs - a.updatedAtMs);
}

/** `op:"create"` / `op:"update"`: the project the system now holds. */
export const parseProjectAnswer = (value: unknown): ProjectSummary | null => parseProject(record(value).project);

const parseTaskKind = (raw: unknown): ProjectTaskKind => raw === 'remote_delegate' || raw === 'delegate' ? 'delegate'
  : raw === 'imported' ? 'imported' : 'local';
const TASK_STATUSES: readonly ProjectTaskStatus[] = ['queued', 'running', 'needsYou', 'completed', 'failed', 'cancelled'];

export function parseProjectTask(value: unknown): ProjectTaskSummary | null {
  const raw = record(value);
  const id = text(raw.id, 128);
  if (!id) return null;
  const kind = parseTaskKind(raw.kind);
  const status = TASK_STATUSES.includes(raw.status as ProjectTaskStatus) ? raw.status as ProjectTaskStatus
    : raw.status === 'inProgress' ? 'running' : raw.status === 'done' ? 'completed' : 'completed';
  const started = millis(raw.startedAtMs);
  const duration = typeof raw.durationMs === 'number' && Number.isFinite(raw.durationMs) && raw.durationMs >= 0 ? Math.floor(raw.durationMs) : undefined;
  const prompt = multiline(raw.prompt, 8000);
  return {
    id, kind, title: text(raw.title, 120) || text(prompt, 60) || id, prompt, status,
    ...optional('nodeId', text(raw.nodeId, 32)), ...optional('nodeLabel', text(raw.nodeLabel, 60)),
    ...optional('provider', text(raw.provider, 32)), ...optional('model', text(raw.model, 80)),
    ...optional('projectId', text(raw.projectId, 80)),
    startedAtMs: started, updatedAtMs: millis(raw.updatedAtMs) || started,
    ...(duration !== undefined ? {durationMs: duration} : {}),
  };
}

export function parseProjectTasks(value: unknown): ProjectTaskSummary[] {
  const rows = record(value).tasks;
  if (!Array.isArray(rows)) return [];
  const seen = new Set<string>();
  return rows.map(parseProjectTask).filter((task): task is ProjectTaskSummary => {
    if (!task || seen.has(task.id)) return false;
    seen.add(task.id);
    return true;
  });
}

/** The fields a create or update sends: trimmed, bounded, empty ones left out. */
export function projectFields(draft: ProjectDraft): Record<string, string> {
  return {
    name: text(draft.name, MAX_PROJECT_NAME),
    ...optional('icon', draft.icon ? projectIcon(draft.icon) : ''),
    ...optional('defaultNodeId', text(draft.defaultNodeId, 32)),
    ...optional('defaultCwd', text(draft.defaultCwd, MAX_CWD)),
    ...optional('defaultProvider', text(draft.defaultProvider, 32)),
    ...optional('defaultModel', text(draft.defaultModel, 80)),
    ...optional('systemPrompt', multiline(draft.systemPrompt, 4000)),
  };
}

/** Whether a gateway failure means this system has no `projects` action yet (or this is not the device app). */
export const projectsUnsupported = (code: unknown): boolean => code === 'UNSUPPORTED_ACTION' || code === 'UNSUPPORTED_OPERATION'
  || code === 'UNSUPPORTED_PROJECT_OPERATION' || code === 'UNSUPPORTED_PROJECTS_OPERATION' || code === 'NATIVE_UNAVAILABLE';

/** A phone-only project for an older system: same shape, `local: true`, no conversation until its first message. */
export function localProject(draft: ProjectDraft, now: number, id: string): ProjectSummary {
  return {id, name: text(draft.name, MAX_PROJECT_NAME) || 'Project', icon: projectIcon(draft.icon), conversationId: '',
    ...optional('defaultNodeId', text(draft.defaultNodeId, 32)), ...optional('defaultCwd', text(draft.defaultCwd, MAX_CWD)),
    archived: false, runningTaskCount: 0, createdAtMs: now, updatedAtMs: now, local: true};
}

/** Phone-only projects as saved (JSON), parsed back defensively; at most 50. */
export function parseLocalProjects(json: string | null): ProjectSummary[] {
  if (!json) return [];
  try {
    const rows = JSON.parse(json);
    return Array.isArray(rows) ? rows.slice(0, 50).map(row => parseProject({...record(row), local: true})).filter((p): p is ProjectSummary => !!p) : [];
  } catch { return []; }
}

/** The conversation ids that belong to a project (TAKU's Task strip leaves their work to the project's own page). */
export const projectConversations = (projects: readonly ProjectSummary[]): Set<string> =>
  new Set(projects.map(project => project.conversationId).filter(Boolean));

// ----- The Task strip under the title row -----

export type StripOrigin = 'phone' | 'remote' | 'imported';
export type StripStatus = 'running' | 'needsYou' | 'done' | 'failed' | 'stopped';

/** One capsule: who runs it (`device` absent for this phone), its short title, and how long it has run. */
export interface StripTask {
  id: string;
  origin: StripOrigin;
  title: string;
  prompt: string;
  status: StripStatus;
  device?: {kind: DeviceKind; number: number; label: string};
  model?: string;
  startedAtMs: number;
  /** When it finished (ms); 0 while open. */
  endedAtMs: number;
  /** A finished run's own measure, preferred over the two clocks. */
  durationMs?: number;
  /** The delegated run's task id (`dg_…`), for its events and for steering it. */
  taskId?: string;
  /** The phone conversation the Task runs in, for reading it and steering it. */
  threadId?: string;
  /** The imported conversation, for reading its transcript. */
  session?: ExternalSession;
}

/** A phone Task as the strip sees it: the listed thread and its live status, if followed. */
export interface PhoneTask {
  id: string;
  title: string;
  prompt?: string;
  status?: 'inProgress' | 'needsYou' | 'done' | 'failed';
  startedAtMs: number;
  updatedAtMs: number;
}

/** Recently finished work stays in the strip this long, so a tap can still review it. */
export const RECENT_MS = 6 * 3600_000;
export const STRIP_LIMIT = 12;

const projectStatus = (status: ProjectTaskStatus): StripStatus => status === 'running' || status === 'queued' ? 'running'
  : status === 'needsYou' ? 'needsYou' : status === 'failed' ? 'failed' : status === 'cancelled' ? 'stopped' : 'done';
const delegationStatus = (delegation: Delegation): StripStatus => isOpen(delegation.status) ? 'running'
  : delegation.status === 'failed' ? 'failed' : delegation.status === 'cancelled' ? 'stopped' : 'done';
export const stripOpen = (task: Pick<StripTask, 'status'>): boolean => task.status === 'running' || task.status === 'needsYou';

const deviceOf = (nodeId: string | undefined, roster: readonly Computer[], label = '') => {
  if (!nodeId) return undefined;
  const computer = roster.find(item => item.nodeId === nodeId);
  return computer ? {kind: computer.kind, number: computer.number, label: computer.shortName}
    : {kind: 'desktop' as DeviceKind, number: 0, label: label || nodeId};
};

export function stripFromDelegation(delegation: Delegation, roster: readonly Computer[]): StripTask {
  return {id: delegation.taskId, origin: 'remote', title: delegation.title || delegation.taskId, prompt: '',
    status: delegationStatus(delegation), device: deviceOf(delegation.nodeId, roster, delegation.nodeLabel),
    model: delegation.model, startedAtMs: delegation.startedAtMs, endedAtMs: delegation.finishedAtMs,
    ...(delegation.elapsedMs ? {durationMs: delegation.elapsedMs} : {}), taskId: delegation.taskId};
}

export function stripFromProjectTask(task: ProjectTaskSummary, roster: readonly Computer[]): StripTask {
  const open = task.status === 'running' || task.status === 'queued' || task.status === 'needsYou';
  return {id: task.id, origin: task.kind === 'delegate' ? 'remote' : task.kind === 'imported' ? 'imported' : 'phone',
    title: task.title, prompt: task.prompt, status: projectStatus(task.status),
    device: task.kind === 'local' ? undefined : deviceOf(task.nodeId, roster, task.nodeLabel),
    ...(task.model ? {model: task.model} : {}), startedAtMs: task.startedAtMs, endedAtMs: open ? 0 : task.updatedAtMs,
    ...(task.durationMs !== undefined ? {durationMs: task.durationMs} : {}),
    ...((task.kind === 'delegate' || task.kind === 'imported') && /^dg_/.test(task.id) ? {taskId: task.id} : {}),
    ...(task.kind === 'local' ? {threadId: task.id} : {})};
}

export function stripFromPhone(task: PhoneTask): StripTask {
  const status: StripStatus = task.status === 'inProgress' ? 'running' : task.status === 'needsYou' ? 'needsYou'
    : task.status === 'failed' ? 'failed' : 'done';
  return {id: task.id, origin: 'phone', title: task.title, prompt: task.prompt ?? '', status, startedAtMs: task.startedAtMs,
    endedAtMs: stripOpen({status}) ? 0 : task.updatedAtMs, threadId: task.id};
}

export function stripFromImported(session: ExternalSession, roster: readonly Computer[]): StripTask {
  return {id: `imported:${session.key}`, origin: 'imported', title: session.title || session.preview || session.sessionId, prompt: session.preview,
    status: 'done', device: deviceOf(session.nodeId, roster, session.nodeLabel), ...(session.model ? {model: session.model} : {}),
    startedAtMs: session.updatedAtMs, endedAtMs: session.updatedAtMs, session};
}

const activity = (task: StripTask): number => Math.max(task.startedAtMs, task.endedAtMs);

/**
 * The capsules for one conversation: open work first (newest first), then what finished within RECENT_MS, at most
 * STRIP_LIMIT, one per id (a project's own record wins over the same run seen in the delegated list, whose live status
 * then replaces it). TAKU's page passes every source; a project's page its own Tasks with `restrict`. Empty when
 * nothing is open or recent: the strip then takes no room.
 */
export function stripTasks(sources: {project?: readonly ProjectTaskSummary[]; delegations?: readonly Delegation[]; phone?: readonly PhoneTask[];
  imported?: readonly ExternalSession[]; roster?: readonly Computer[];
  /** A project's page: of the delegated runs only those the project lists (their live status replaces the record's). */
  restrict?: boolean}, now: number, scope: 'strip' | 'all' = 'strip'): StripTask[] {
  const roster = sources.roster ?? [];
  const byId = new Map<string, StripTask>();
  for (const task of sources.project ?? []) byId.set(task.id, stripFromProjectTask(task, roster));
  const known = new Set(byId.keys());
  for (const delegation of sources.delegations ?? []) {
    const live = stripFromDelegation(delegation, roster);
    const listed = byId.get(delegation.taskId);
    if (sources.restrict && !listed) continue;
    byId.set(live.id, listed ? {...listed, status: live.status, endedAtMs: live.endedAtMs, durationMs: live.durationMs ?? listed.durationMs,
      device: listed.device ?? live.device} : live);
  }
  for (const task of sources.phone ?? []) if (!known.has(task.id)) byId.set(task.id, stripFromPhone(task));
  for (const session of sources.imported ?? []) {
    const task = stripFromImported(session, roster);
    if (!byId.has(task.id)) byId.set(task.id, task);
  }
  if (scope === 'all') return allTasksOrder([...byId.values()]).slice(0, ALL_TASKS_LIMIT);
  return [...byId.values()]
    .filter(task => stripOpen(task) || now - activity(task) <= RECENT_MS)
    .sort((a, b) => Number(stripOpen(b)) - Number(stripOpen(a)) || activity(b) - activity(a))
    .slice(0, STRIP_LIMIT);
}

/** The All Tasks sheet lists this many at most. */
export const ALL_TASKS_LIMIT = 200;

/** The All Tasks sheet's order: newest activity first, open or finished alike (the strip puts open work first). */
export const allTasksOrder = (tasks: readonly StripTask[]): StripTask[] => [...tasks].sort((a, b) => activity(b) - activity(a));

/**
 * The capsules the top strip shows: open work only (running or queued, or waiting on the owner). A finished, failed or
 * stopped Task never stays up there; it is in the All Tasks sheet behind the title row's list button.
 */
export const activeStripTasks = (tasks: readonly StripTask[]): StripTask[] => tasks.filter(stripOpen);

/** How long a capsule's work has run: its own measure, or from its start to its end (or now). */
export function stripDuration(task: StripTask, now: number): number {
  if (task.durationMs !== undefined && !stripOpen(task)) return task.durationMs;
  if (!task.startedAtMs) return 0;
  return Math.max(0, (task.endedAtMs || now) - task.startedAtMs);
}

/** `42s`, `3m`, `1h 05m`: short enough for a capsule. */
export function shortDuration(ms: number): string {
  const seconds = Math.floor(ms / 1000);
  if (seconds < 60) return `${seconds}s`;
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return `${minutes}m`;
  return `${Math.floor(minutes / 60)}h ${String(minutes % 60).padStart(2, '0')}m`;
}


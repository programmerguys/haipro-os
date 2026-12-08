/**
 * Projects (v2.0 workspace): long-lived supervisor conversations the owner groups work under, each with its own
 * conversation (`conversationId`) kept apart from TAKU's single chat, and the Tasks that belong to it.
 *
 * Gateway contract (action `projects`, one `op` per call):
 *   list   → {ok, projects: ProjectSummary[]} (pinned first, then the most recently active; see compareProjects)
 *   create {name, icon?, defaultNodeId?, defaultCwd?, paths?, defaultProvider?, defaultModel?, systemPrompt?} → {ok, project}
 *   update {id, ...same fields, archived?, pinned?} → {ok, project} (`pinned` absent keeps the pin as it is)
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

export interface BotPulse {
  enabled: boolean;
  intervalMinutes: number;
  /** `HH:MM-HH:MM` or `''` for no quiet hours. */
  quietHours: string;
  lastPulseAtMs?: number;
}

export const TRIGGER_SOURCES = ['lark', 'wechat', 'notification', 'github', 'webhook', 'calendar', 'delegate', 'custom'] as const;
export type BotTriggerSource = typeof TRIGGER_SOURCES[number];
export const PACKAGE_TRIGGER_SOURCES: readonly BotTriggerSource[] = ['notification', 'lark', 'wechat'];

export interface BotTrigger {
  id?: string;
  enabled: boolean;
  source: BotTriggerSource;
  appPackage?: string;
  keywords?: string[];
  senderFilter?: string;
  cooldownSeconds: number;
  respectQuietHours: boolean;
  instruction?: string;
}

export interface ProjectSummary {
  id: string;
  name: string;
  /** One monochrome glyph name from PROJECT_ICONS. */
  icon: ProjectIcon;
  /** The project's own supervisor conversation; '' until a local project's first message makes one. */
  conversationId: string;
  defaultNodeId?: string;
  defaultCwd?: string;
  /** Default working directory guidance paths (any number, deduplicated); falls back to `[defaultCwd]`. */
  paths: string[];
  /** GitHub repositories (`owner/repo`) the phone watches for this Bot; absent on systems without the poller. */
  githubRepos?: string[];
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
  pulse?: BotPulse;
  triggers?: BotTrigger[];
  bufferedEventCount?: number;
  /** Pinned to the top of the Bots list (false on a system that predates pins). */
  pinned: boolean;
  /** When it was pinned (Unix ms); 0 while not pinned. */
  pinnedAtMs: number;
  /**
   * When the Bot was last active (Unix ms): its conversation, its delegated runs or an edit, whichever is newest. The
   * system computes it; an older one that does not falls back to the newest of lastMessageAt, updatedAtMs and createdAtMs.
   */
  lastActivityAtMs: number;
  createdAtMs: number;
  /** The record's last edit (not its last chat: see lastActivityAtMs). */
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
  /** The conversation the run belongs to (wakes), when the broker says (`conversationId`, or an older `threadId`). */
  conversationId?: string;
  startedAtMs: number;
  updatedAtMs: number;
  durationMs?: number;
}

export interface ProjectDraft {
  name: string;
  icon?: ProjectIcon;
  defaultNodeId?: string;
  defaultCwd?: string;
  paths?: readonly string[];
  defaultProvider?: string;
  defaultModel?: string;
  systemPrompt?: string;
}

export interface ProjectUpdateDraft {
  name: string;
  icon: ProjectIcon;
  systemPrompt: string;
  defaultNodeId: string;
  defaultCwd: string;
  paths: readonly string[];
  pulse: {
    enabled: boolean;
    intervalMinutes: number;
    quietHours: string;
  };
  triggers: readonly BotTrigger[];
  /** Watched GitHub repositories (`owner/repo`). */
  githubRepos: readonly string[];
  /** Whether the system knows `githubRepos` (sent only then, or when the list is non-empty, so older systems keep saving). */
  githubReposKnown?: boolean;
}

export type ProjectUpdateError =
  | 'name'
  | 'nodeId'
  | 'cwd'
  | 'githubRepo'
  | 'pulseInterval'
  | 'quietHours'
  | 'triggerPackage'
  | 'triggerKeywords'
  | 'triggerCooldown'
  | 'triggerInstruction';

/** The looks a project may wear: as a Bot, each names one of the eight Taku-sibling faces (chat/BotAvatar). */
export const PROJECT_ICONS = ['folder', 'code', 'rocket', 'book', 'chart', 'bolt', 'flask', 'globe'] as const;
export type ProjectIcon = typeof PROJECT_ICONS[number];

export const MAX_PROJECT_NAME = 40;
export const MAX_CWD = 1024;
export const MAX_GITHUB_REPO = 140;
/** `owner/repo`, as ProjectSupervisorStore.GITHUB_REPO_PATTERN (neither part `.` nor `..`). */
export const GITHUB_REPO_RE = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;
export const MAX_SYSTEM_PROMPT = 4000;
export const DEFAULT_PULSE_MINUTES = 60;
export const MIN_PULSE_MINUTES = 15;
export const MAX_PULSE_MINUTES = 1440;
export const PULSE_INTERVAL_PRESETS = [15, 30, 60, 120, 240] as const;
export const DEFAULT_QUIET_HOURS = '01:30-08:30';
export const QUIET_HOURS_RE = /^([01]\d|2[0-3]):[0-5]\d-([01]\d|2[0-3]):[0-5]\d$/;
export const NODE_ID_RE = /^[a-z0-9][a-z0-9_-]{0,31}$/;
export const PACKAGE_RE = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$/;
export const TRIGGER_ID_RE = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,39}$/;
export const MAX_KEYWORD = 60;
export const MAX_SENDER_FILTER = 120;
export const MAX_TRIGGER_INSTRUCTION = 1000;
export const MAX_PACKAGE = 128;
export const DEFAULT_COOLDOWN_SECONDS = 60;
export const MAX_COOLDOWN_SECONDS = 86_400;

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

export const defaultBotPulse = (): BotPulse => ({
  enabled: false,
  intervalMinutes: DEFAULT_PULSE_MINUTES,
  quietHours: DEFAULT_QUIET_HOURS,
});

export function parseBotPulse(value: unknown): BotPulse {
  const raw = record(value);
  const rawInterval = typeof raw.intervalMinutes === 'number' && Number.isInteger(raw.intervalMinutes)
    ? raw.intervalMinutes : DEFAULT_PULSE_MINUTES;
  const intervalMinutes = Math.min(MAX_PULSE_MINUTES, Math.max(MIN_PULSE_MINUTES, rawInterval));
  const rawQuiet = typeof raw.quietHours === 'string' ? raw.quietHours.trim() : DEFAULT_QUIET_HOURS;
  const quietHours = rawQuiet === '' || QUIET_HOURS_RE.test(rawQuiet) ? rawQuiet : DEFAULT_QUIET_HOURS;
  const lastPulseAtMs = millis(raw.lastPulseAtMs);
  return {
    enabled: raw.enabled === true,
    intervalMinutes,
    quietHours,
    ...(lastPulseAtMs > 0 ? {lastPulseAtMs} : {}),
  };
}

export function parseKeywordsInput(raw: string): string[] {
  const seen = new Set<string>();
  for (const part of raw.split(/[,，\n]/)) {
    const word = part.replace(/[\u0000-\u001f\u007f]+/g, '').trim().toLowerCase();
    if (!word || word.length > MAX_KEYWORD) continue;
    seen.add(word);
  }
  return [...seen];
}

export function parseBotTrigger(value: unknown): BotTrigger | null {
  const raw = record(value);
  const source = raw.source;
  if (typeof source !== 'string' || !(TRIGGER_SOURCES as readonly string[]).includes(source)) return null;
  const id = typeof raw.id === 'string' && TRIGGER_ID_RE.test(raw.id.trim()) ? raw.id.trim() : undefined;
  const rawPkg = text(raw.appPackage, MAX_PACKAGE);
  const appPackage = rawPkg && PACKAGE_TRIGGER_SOURCES.includes(source as BotTriggerSource) && PACKAGE_RE.test(rawPkg) ? rawPkg : undefined;
  const keywords: string[] = [];
  if (Array.isArray(raw.keywords)) {
    const seen = new Set<string>();
    for (const item of raw.keywords) {
      if (typeof item !== 'string') continue;
      const word = item.replace(/[\u0000-\u001f\u007f]+/g, '').trim().toLowerCase();
      if (!word || word.length > MAX_KEYWORD || seen.has(word)) continue;
      seen.add(word);
      keywords.push(word);
    }
  }
  const senderFilter = text(raw.senderFilter, MAX_SENDER_FILTER) || undefined;
  const rawCooldown = typeof raw.cooldownSeconds === 'number' && Number.isInteger(raw.cooldownSeconds)
    ? raw.cooldownSeconds : DEFAULT_COOLDOWN_SECONDS;
  const cooldownSeconds = Math.min(MAX_COOLDOWN_SECONDS, Math.max(0, rawCooldown));
  const instruction = multiline(raw.instruction, MAX_TRIGGER_INSTRUCTION) || undefined;
  return {
    ...(id ? {id} : {}),
    enabled: raw.enabled !== false,
    source: source as BotTriggerSource,
    ...(appPackage ? {appPackage} : {}),
    ...(keywords.length ? {keywords} : {}),
    ...(senderFilter ? {senderFilter} : {}),
    cooldownSeconds,
    respectQuietHours: raw.respectQuietHours !== false,
    ...(instruction ? {instruction} : {}),
  };
}

export function parseBotTriggers(value: unknown): BotTrigger[] {
  if (!Array.isArray(value)) return [];
  const out: BotTrigger[] = [];
  const seenIds = new Set<string>();
  for (const item of value) {
    const parsed = parseBotTrigger(item);
    if (!parsed) continue;
    if (parsed.id) {
      if (seenIds.has(parsed.id)) continue;
      seenIds.add(parsed.id);
    }
    out.push(parsed);
  }
  return out;
}

/** Whether [raw] is a valid absolute POSIX path accepted by ProjectSupervisorStore. */
export function isValidAbsolutePath(raw: string): boolean {
  const value = raw.trim();
  return value.length > 0 && value.startsWith('/') && value.length <= MAX_CWD && !/[\u0000\n\r]/.test(value);
}

/** Whether [raw] (trimmed) is one `owner/repo` name the system accepts. */
export function isValidGithubRepo(raw: string): boolean {
  const value = raw.trim();
  if (!value || value.length > MAX_GITHUB_REPO || !GITHUB_REPO_RE.test(value)) return false;
  return value.split('/').every(part => part !== '.' && part !== '..');
}

/** Trimmed, valid, deduplicated case-insensitively (the first spelling wins), any number. */
export function normalizeGithubRepos(value: unknown): string[] {
  if (!Array.isArray(value)) return [];
  const seen = new Set<string>(), out: string[] = [];
  for (const item of value) {
    if (typeof item !== 'string' || !isValidGithubRepo(item)) continue;
    const repo = item.trim(), key = repo.toLowerCase();
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(repo);
  }
  return out;
}

/** Parses `paths` from server JSON (deduplicated, any number); falls back to `[defaultCwd]` if `paths` is absent/empty. */
export function parseProjectPaths(value: unknown, fallbackDefaultCwd = ''): string[] {
  const seen = new Set<string>();
  if (Array.isArray(value)) {
    for (const item of value) {
      const cleaned = text(item, MAX_CWD);
      if (!cleaned) continue;
      seen.add(cleaned);
    }
    if (seen.size > 0) return [...seen];
  }
  const cwd = text(fallbackDefaultCwd, MAX_CWD);
  return cwd ? [cwd] : [];
}

/** Normalizes a draft's path list (deduplicated, trimmed, any number); falls back to `[defaultCwd]` when `paths` is empty. */
export function normalizeDraftPaths(paths: readonly string[] | undefined, fallbackDefaultCwd = ''): string[] {
  const seen = new Set<string>();
  if (paths && paths.length > 0) {
    for (const item of paths) {
      const cleaned = text(item, MAX_CWD);
      if (!cleaned) continue;
      seen.add(cleaned);
    }
    return [...seen];
  }
  const cwd = text(fallbackDefaultCwd, MAX_CWD);
  return cwd ? [cwd] : [];
}

export function parseProject(value: unknown): ProjectSummary | null {
  const raw = record(value);
  const id = text(raw.id, 80), name = text(raw.name, MAX_PROJECT_NAME);
  if (!id || !name) return null;
  const created = millis(raw.createdAtMs);
  const rawDefaultCwd = text(raw.defaultCwd, MAX_CWD);
  const paths = parseProjectPaths(raw.paths, rawDefaultCwd);
  const defaultCwd = paths[0] || rawDefaultCwd;
  const hasPulse = raw.pulse !== null && typeof raw.pulse === 'object' && !Array.isArray(raw.pulse);
  const hasTriggers = Array.isArray(raw.triggers);
  const hasBuffered = typeof raw.bufferedEventCount === 'number' && Number.isInteger(raw.bufferedEventCount) && raw.bufferedEventCount >= 0;
  const updated = millis(raw.updatedAtMs) || created;
  const pinned = raw.pinned === true;
  const lastActivityAtMs = Math.max(millis(raw.lastActivityAtMs), millis(raw.lastMessageAt), updated, created);
  return {
    id, name, icon: projectIcon(raw.icon), conversationId: text(raw.conversationId, 128),
    ...optional('defaultNodeId', text(raw.defaultNodeId, 32)), ...optional('defaultCwd', defaultCwd), paths,
    ...optional('defaultProvider', text(raw.defaultProvider, 32)), ...optional('defaultModel', text(raw.defaultModel, 80)),
    ...optional('systemPrompt', multiline(raw.systemPrompt, MAX_SYSTEM_PROMPT)),
    archived: raw.archived === true, runningTaskCount: count(raw.runningTaskCount),
    ...optional('latestSummary', text(raw.latestSummary, 160)),
    ...optional('lastMessagePreview', text(raw.lastMessagePreview, 160)),
    ...(millis(raw.lastMessageAt) ? {lastMessageAt: millis(raw.lastMessageAt)} : {}),
    ...optional('activeActivity', text(raw.activeActivity, 32)),
    ...optional('activeStatusText', text(raw.activeStatusText, 80)),
    ...(hasPulse ? {pulse: parseBotPulse(raw.pulse)} : {}),
    ...(hasTriggers ? {triggers: parseBotTriggers(raw.triggers)} : {}),
    ...(Array.isArray(raw.githubRepos) ? {githubRepos: normalizeGithubRepos(raw.githubRepos)} : {}),
    ...(hasBuffered ? {bufferedEventCount: Math.min(raw.bufferedEventCount as number, 999)} : {}),
    pinned, pinnedAtMs: pinned ? millis(raw.pinnedAtMs) : 0, lastActivityAtMs,
    createdAtMs: created, updatedAtMs: updated,
    ...(raw.local === true ? {local: true} : {}),
  };
}

type Sortable = Pick<ProjectSummary, 'id' | 'pinned' | 'pinnedAtMs' | 'lastActivityAtMs' | 'updatedAtMs' | 'createdAtMs'>;

/**
 * The Bots list's one order (the same as the system's `projects/list`): pinned before the rest; within each group the
 * most recently active first; ties broken by the newer pin, the newer edit, the newer record, then the id, so the order
 * is total and never flickers between reads. [activityOf] lets the sidebar fold in a conversation's live activity.
 */
export function compareProjects<T extends Sortable>(a: T, b: T, activityOf: (project: T) => number = project => project.lastActivityAtMs): number {
  return Number(b.pinned) - Number(a.pinned)
    || activityOf(b) - activityOf(a)
    || b.pinnedAtMs - a.pinnedAtMs
    || b.updatedAtMs - a.updatedAtMs
    || b.createdAtMs - a.createdAtMs
    || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);
}

/** [projects] in compareProjects order (a new array). */
export const sortProjects = <T extends Sortable>(projects: readonly T[], activityOf?: (project: T) => number): T[] =>
  [...projects].sort((a, b) => compareProjects(a, b, activityOf));

/** `op:"list"`: the live projects, pinned first, then most recently active (compareProjects). Archived ones are left out. */
export function parseProjectList(value: unknown): ProjectSummary[] {
  const rows = record(value).projects;
  if (!Array.isArray(rows)) return [];
  const seen = new Set<string>();
  return sortProjects(rows.map(parseProject).filter((project): project is ProjectSummary => {
    if (!project || project.archived || seen.has(project.id)) return false;
    seen.add(project.id);
    return true;
  }));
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
    ...optional('conversationId', text(raw.conversationId, 128) || text(raw.threadId, 128)),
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
export function projectFields(draft: ProjectDraft): Record<string, unknown> {
  const paths = normalizeDraftPaths(draft.paths, draft.defaultCwd);
  return {
    name: text(draft.name, MAX_PROJECT_NAME),
    ...optional('icon', draft.icon ? projectIcon(draft.icon) : ''),
    ...optional('defaultNodeId', text(draft.defaultNodeId, 32)),
    ...(paths.length > 0 ? {defaultCwd: paths[0], paths} : {}),
    ...optional('defaultProvider', text(draft.defaultProvider, 32)),
    ...optional('defaultModel', text(draft.defaultModel, 80)),
    ...optional('systemPrompt', multiline(draft.systemPrompt, MAX_SYSTEM_PROMPT)),
  };
}

/** Validates a full Bot settings draft against ProjectSupervisorStore.java's exact contract. */
export function validateProjectUpdate(draft: ProjectUpdateDraft): ProjectUpdateError | null {
  const name = text(draft.name, MAX_PROJECT_NAME);
  if (!name) return 'name';
  const nodeId = draft.defaultNodeId.trim();
  if (nodeId && !NODE_ID_RE.test(nodeId)) return 'nodeId';
  for (const item of draft.paths) {
    if (!isValidAbsolutePath(item)) return 'cwd';
  }
  if (draft.paths.length === 0) {
    const cwd = draft.defaultCwd.trim();
    if (cwd && !isValidAbsolutePath(cwd)) return 'cwd';
  }
  const repos = draft.githubRepos ?? [];
  for (const repo of repos) if (!isValidGithubRepo(repo)) return 'githubRepo';
  const interval = draft.pulse.intervalMinutes;
  if (!Number.isInteger(interval) || interval < MIN_PULSE_MINUTES || interval > MAX_PULSE_MINUTES) return 'pulseInterval';
  const quiet = draft.pulse.quietHours.trim();
  if (quiet && !QUIET_HOURS_RE.test(quiet)) return 'quietHours';
  for (const trigger of draft.triggers) {
    const pkg = (trigger.appPackage ?? '').trim();
    if (pkg && (!PACKAGE_TRIGGER_SOURCES.includes(trigger.source) || !PACKAGE_RE.test(pkg) || pkg.length > MAX_PACKAGE)) return 'triggerPackage';
    for (const kw of trigger.keywords ?? []) {
      const cleaned = kw.trim();
      if (!cleaned || cleaned.length > MAX_KEYWORD || /[\u0000-\u001f\u007f]/.test(cleaned)) return 'triggerKeywords';
    }
    if (!Number.isInteger(trigger.cooldownSeconds) || trigger.cooldownSeconds < 0 || trigger.cooldownSeconds > MAX_COOLDOWN_SECONDS) {
      return 'triggerCooldown';
    }
    if ((trigger.instruction ?? '').trim().length > MAX_TRIGGER_INSTRUCTION) return 'triggerInstruction';
  }
  return null;
}

function serializeTrigger(trigger: BotTrigger): Record<string, unknown> {
  const pkg = (trigger.appPackage ?? '').trim();
  const sender = text(trigger.senderFilter, MAX_SENDER_FILTER);
  const instruction = multiline(trigger.instruction, MAX_TRIGGER_INSTRUCTION);
  const keywords = (trigger.keywords ?? [])
    .map(kw => kw.replace(/[\u0000-\u001f\u007f]+/g, '').trim().toLowerCase())
    .filter(Boolean);
  const uniqueKeywords = [...new Set(keywords)];
  const out: Record<string, unknown> = {
    enabled: Boolean(trigger.enabled),
    source: trigger.source,
    cooldownSeconds: Math.min(MAX_COOLDOWN_SECONDS, Math.max(0, Math.round(trigger.cooldownSeconds))),
    respectQuietHours: Boolean(trigger.respectQuietHours),
  };
  if (trigger.id && TRIGGER_ID_RE.test(trigger.id.trim())) out.id = trigger.id.trim();
  if (pkg && PACKAGE_TRIGGER_SOURCES.includes(trigger.source)) out.appPackage = pkg;
  if (uniqueKeywords.length) out.keywords = uniqueKeywords;
  if (sender) out.senderFilter = sender;
  if (instruction) out.instruction = instruction;
  return out;
}

/** Builds the exact JSON payload accepted by `projects/update` in ProjectSupervisorStore.java. */
export function projectUpdatePayload(id: string, draft: ProjectUpdateDraft): Record<string, unknown> {
  const nodeId = draft.defaultNodeId.trim();
  const paths = normalizeDraftPaths(draft.paths, draft.defaultCwd);
  const prompt = multiline(draft.systemPrompt, MAX_SYSTEM_PROMPT);
  return {
    id,
    name: text(draft.name, MAX_PROJECT_NAME),
    icon: projectIcon(draft.icon),
    defaultNodeId: nodeId || null,
    defaultCwd: paths[0] ?? null,
    paths,
    systemPrompt: prompt || null,
    pulse: {
      enabled: Boolean(draft.pulse.enabled),
      intervalMinutes: draft.pulse.intervalMinutes,
      quietHours: draft.pulse.quietHours.trim(),
    },
    triggers: draft.triggers.map(serializeTrigger),
    ...(draft.githubReposKnown || (draft.githubRepos?.length ?? 0) > 0 ? {githubRepos: normalizeGithubRepos(draft.githubRepos)} : {}),
  };
}

/** Initial settings draft hydrated from a ProjectSummary. */
export function projectToUpdateDraft(project: ProjectSummary): ProjectUpdateDraft {
  const pulse = project.pulse ?? defaultBotPulse();
  const paths = parseProjectPaths(project.paths, project.defaultCwd);
  return {
    name: project.name,
    icon: project.icon,
    systemPrompt: project.systemPrompt ?? '',
    defaultNodeId: project.defaultNodeId ?? '',
    defaultCwd: paths[0] ?? '',
    paths,
    pulse: {
      enabled: pulse.enabled,
      intervalMinutes: pulse.intervalMinutes,
      quietHours: pulse.quietHours,
    },
    triggers: (project.triggers ?? []).map(t => ({
      ...t,
      ...(t.keywords ? {keywords: [...t.keywords]} : {}),
    })),
    githubRepos: [...(project.githubRepos ?? [])],
    githubReposKnown: Array.isArray(project.githubRepos),
  };
}

/** Whether [draft] differs from [project] in any persisted field (controls the Save button). */
export function projectUpdateDirty(project: ProjectSummary, draft: ProjectUpdateDraft): boolean {
  const base = projectUpdatePayload(project.id, projectToUpdateDraft(project));
  const next = projectUpdatePayload(project.id, draft);
  return JSON.stringify(base) !== JSON.stringify(next);
}

/** Whether a gateway failure means this system has no `projects` action yet (or this is not the device app). */
export const projectsUnsupported = (code: unknown): boolean => code === 'UNSUPPORTED_ACTION' || code === 'UNSUPPORTED_OPERATION'
  || code === 'UNSUPPORTED_PROJECT_OPERATION' || code === 'UNSUPPORTED_PROJECTS_OPERATION' || code === 'NATIVE_UNAVAILABLE';

/** A phone-only project for an older system: same shape, `local: true`, no conversation until its first message. */
export function localProject(draft: ProjectDraft, now: number, id: string): ProjectSummary {
  const paths = normalizeDraftPaths(draft.paths, draft.defaultCwd);
  return {id, name: text(draft.name, MAX_PROJECT_NAME) || 'Project', icon: projectIcon(draft.icon), conversationId: '',
    ...optional('defaultNodeId', text(draft.defaultNodeId, 32)), ...optional('defaultCwd', paths[0] ?? ''), paths,
    archived: false, runningTaskCount: 0, pinned: false, pinnedAtMs: 0, lastActivityAtMs: now, createdAtMs: now, updatedAtMs: now, local: true};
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

/** Recently finished work stays in the strip this long, so a tap can still review it. */
export const RECENT_MS = 6 * 3600_000;
export const STRIP_LIMIT = 12;

const projectStatus = (status: ProjectTaskStatus): StripStatus => status === 'running' || status === 'queued' ? 'running'
  : status === 'needsYou' ? 'needsYou' : status === 'failed' ? 'failed' : status === 'cancelled' ? 'stopped' : 'done';
const delegationStatus = (delegation: Delegation): StripStatus => isOpen(delegation.status) ? 'running'
  : delegation.status === 'failed' ? 'failed' : delegation.status === 'cancelled' ? 'stopped' : 'done';
export const stripOpen = (task: Pick<StripTask, 'status'>): boolean => task.status === 'running' || task.status === 'needsYou';

/**
 * The one meaning of "Task" across the app (the top strip and the All Tasks sheet alike): work handed off to run on its
 * own, a delegated run on a computer (Mac mini, MacBook Air, …) or an adopted outside conversation. A turn of a
 * conversation is not a Task, however long it runs: the owner's own message to TAKU or to a Bot ("现在怎么样了？") and
 * the reply it gets belong to that conversation, never to the strip. The broker still lists those turns as
 * `local_task` rows of `projects/tasks` (its heartbeat reads them as "the conversation is busy"); the app drops them here.
 */
export const isDispatchedTask = (task: Pick<ProjectTaskSummary, 'kind'>): boolean => task.kind !== 'local';

/**
 * The conversation a Task strip (and its All Tasks sheet) belongs to. Each page shows its own dispatched work only, never
 * another conversation's: Single Chat (TAKU's main conversation), one Bot's conversation, or a plain conversation.
 */
export type StripScope =
  | {kind: 'main'; threadId: string}
  | {kind: 'bot'; projectId: string; threadId: string}
  | {kind: 'conversation'; threadId: string};

/** Who a record says owns it: the Bot (`projectId`) and the conversation it wakes (`conversationId`, older `threadId`). */
export interface TaskOwner {
  projectId?: string | null;
  conversationId?: string | null;
  threadId?: string | null;
}

/**
 * Whether a record belongs to the conversation on screen. A Bot's tag decides first (a run moved under a Bot is that
 * Bot's, whichever conversation started it); an untagged record goes by its conversation; a record naming neither is
 * an older Single Chat dispatch.
 * - Single Chat: no Bot, and no conversation other than Single Chat's own.
 * - A Bot: tagged with that Bot, or untagged and in that Bot's conversation.
 * - A plain conversation: untagged and in exactly that conversation.
 */
export function ownedByScope(owner: TaskOwner, scope: StripScope): boolean {
  const project = (owner.projectId ?? '').trim();
  const thread = (owner.conversationId || owner.threadId || '').trim();
  const here = scope.threadId.trim();
  switch (scope.kind) {
    case 'main': return !project && (!thread || (!!here && thread === here));
    case 'bot': return project ? project === scope.projectId : !!thread && !!here && thread === here;
    case 'conversation': return !project && !!thread && !!here && thread === here;
  }
}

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
 * nothing is open or recent: the strip then takes no room. Only dispatched work counts ({@link isDispatchedTask}): the
 * conversations' own turns, and the phone's other conversations, are never Tasks.
 */
export function stripTasks(sources: {project?: readonly ProjectTaskSummary[]; delegations?: readonly Delegation[];
  imported?: readonly ExternalSession[]; roster?: readonly Computer[];
  /** Of the delegated runs only those the project lists (their live status replaces the record's). */
  restrict?: boolean;
  /**
   * The conversation on screen ({@link ownedByScope}): its own records only. `project` is the broker's list for this
   * conversation, but a record of another Bot or conversation in it is still dropped; a delegated run it does not list
   * (the device-wide `delegate/list` feed carries every Bot's) must belong here by its own tags. Imported outside
   * conversations not yet adopted are Single Chat's.
   */
  owner?: StripScope}, now: number, scope: 'strip' | 'all' = 'strip'): StripTask[] {
  const roster = sources.roster ?? [];
  const owner = sources.owner;
  const byId = new Map<string, StripTask>();
  for (const task of sources.project ?? []) {
    if (isDispatchedTask(task) && (!owner || ownedByScope(task, owner))) byId.set(task.id, stripFromProjectTask(task, roster));
  }
  for (const delegation of sources.delegations ?? []) {
    const live = stripFromDelegation(delegation, roster);
    const listed = byId.get(delegation.taskId);
    if (!listed && (sources.restrict || (owner && !ownedByScope(delegation, owner)))) continue;
    byId.set(live.id, listed ? {...listed, status: live.status, endedAtMs: live.endedAtMs, durationMs: live.durationMs ?? listed.durationMs,
      device: listed.device ?? live.device} : live);
  }
  for (const session of owner && owner.kind !== 'main' ? [] : sources.imported ?? []) {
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

/** `42s`, `3m`, `1h 05m` (or `42秒`, `3分`, `1小时05分` in Chinese): short enough for a capsule. */
export function shortDuration(ms: number, language: 'en' | 'zh' = 'en'): string {
  const zh = language === 'zh';
  const seconds = Math.floor(ms / 1000);
  if (seconds < 60) return zh ? `${seconds}秒` : `${seconds}s`;
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return zh ? `${minutes}分` : `${minutes}m`;
  const hours = Math.floor(minutes / 60);
  const rem = String(minutes % 60).padStart(2, '0');
  return zh ? `${hours}小时${rem}分` : `${hours}h ${rem}m`;
}


/**
 * The workspace's projects (gateway action `projects`, see model/projects): read when the sidebar opens, created from
 * its `+`, and each project's Tasks for the strip on its page. On a system without the action the store switches,
 * once and silently, to projects kept on this phone (saved through [storage]) and never reports that as an error.
 * Free of React and React Native, so it runs in plain Node tests.
 */
import {
  localProject, normalizeDraftPaths, parseLocalProjects, parseProjectAnswer, parseProjectList, parseProjectTasks, projectFields,
  projectsUnsupported, projectUpdatePayload, sortProjects,
  type ProjectDraft, type ProjectSummary, type ProjectTaskSummary, type ProjectUpdateDraft,
} from '../model/projects.ts';

/** One `projects` call: `{op, ...fields}` → the gateway's `result`. Throws with `code` on failure. */
export type ProjectsCall = (op: 'list' | 'create' | 'update' | 'delete' | 'tasks', fields: Record<string, unknown>) => Promise<unknown>;

export interface ProjectStorage {
  read(): Promise<string | null>;
  write(json: string): Promise<void>;
}

export interface ProjectsSnapshot {
  projects: readonly ProjectSummary[];
  /** False once the system answered that it has no `projects` action: the list is then this phone's own. */
  supported: boolean;
  loaded: boolean;
  /** The last read failed for another reason; the last good list is kept and nothing is shown in red. */
  failed: boolean;
}

export const emptyProjects: ProjectsSnapshot = {projects: [], supported: true, loaded: false, failed: false};
export const PROJECT_TASK_LIMIT = 30;

const codeOf = (problem: unknown): unknown => typeof problem === 'object' && problem !== null ? (problem as {code?: unknown}).code : undefined;

export class ProjectsStore {
  private value: ProjectsSnapshot = emptyProjects;
  private readonly listeners = new Set<() => void>();
  private reading: Promise<void> | null = null;
  /** Bumped by every local change, so a list read that started before one never overwrites it. */
  private epoch = 0;
  /** The latest pin request per project: an older answer that arrives late is ignored. */
  private readonly pinRequests = new Map<string, number>();

  private readonly call: ProjectsCall | null;
  private readonly storage: ProjectStorage;
  private readonly clock: () => number;
  private readonly newId: () => string;

  constructor(call: ProjectsCall | null, storage: ProjectStorage, clock: () => number = Date.now,
    newId: () => string = () => `local-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`) {
    this.call = call;
    this.storage = storage;
    this.clock = clock;
    this.newId = newId;
  }

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };

  readonly snapshot = (): ProjectsSnapshot => this.value;

  private publish(next: ProjectsSnapshot) {
    this.value = next;
    for (const listener of this.listeners) listener();
  }

  private async locals(): Promise<ProjectSummary[]> {
    try { return parseLocalProjects(await this.storage.read()); } catch { return []; }
  }

  private async saveLocals(projects: readonly ProjectSummary[]) {
    try { await this.storage.write(JSON.stringify(projects.filter(project => project.local))); } catch { /* Kept for this session only. */ }
  }

  private async fallBack(): Promise<void> {
    this.publish({projects: await this.locals(), supported: false, loaded: true, failed: false});
  }

  /** Reads the list (once at a time). */
  refresh(): Promise<void> {
    return this.reading ??= this.read().finally(() => { this.reading = null; });
  }

  private async read(): Promise<void> {
    if (!this.value.supported || !this.call) return this.fallBack();
    const epoch = this.epoch;
    try {
      const projects = parseProjectList(await this.call('list', {}));
      // A pin, archive or edit made while this read was out: its answer may predate it, so read again instead.
      if (epoch !== this.epoch) return this.read();
      this.publish({projects, supported: true, loaded: true, failed: false});
    } catch (problem) {
      if (projectsUnsupported(codeOf(problem))) return this.fallBack();
      this.publish({...this.value, loaded: true, failed: true});
    }
  }

  /** Creates a project; a phone-only one on an older system. Resolves with the project, or throws on a refusal. */
  async create(draft: ProjectDraft): Promise<ProjectSummary> {
    if (this.value.supported && this.call) {
      try {
        const project = parseProjectAnswer(await this.call('create', projectFields(draft)));
        if (!project) throw Object.assign(new Error('PROJECT_ANSWER_INVALID'), {code: 'PROJECT_ANSWER_INVALID'});
        this.epoch++;
        this.publish({...this.value, projects: sortProjects([project, ...this.value.projects.filter(item => item.id !== project.id)]), loaded: true});
        return project;
      } catch (problem) {
        if (!projectsUnsupported(codeOf(problem))) throw problem;
        await this.fallBack();
      }
    }
    const project = localProject(draft, this.clock(), this.newId());
    const projects = sortProjects([project, ...this.value.projects]);
    this.publish({...this.value, projects, supported: false, loaded: true});
    await this.saveLocals(projects);
    return project;
  }

  /** Updates an existing Bot's settings (name, icon, machine, cwd, prompt, pulse, triggers). */
  async update(id: string, draft: ProjectUpdateDraft): Promise<ProjectSummary> {
    const existing = this.value.projects.find(item => item.id === id);
    if (this.value.supported && this.call && !existing?.local) {
      const project = parseProjectAnswer(await this.call('update', projectUpdatePayload(id, draft)));
      if (!project) throw Object.assign(new Error('PROJECT_ANSWER_INVALID'), {code: 'PROJECT_ANSWER_INVALID'});
      this.epoch++;
      this.publish({...this.value, projects: sortProjects([project, ...this.value.projects.filter(item => item.id !== project.id)]), loaded: true});
      return project;
    }
    if (!existing) throw Object.assign(new Error('PROJECT_NOT_FOUND'), {code: 'PROJECT_NOT_FOUND'});
    const nodeId = draft.defaultNodeId.trim();
    const paths = normalizeDraftPaths(draft.paths, draft.defaultCwd);
    const prompt = draft.systemPrompt.trim();
    const updated: ProjectSummary = {
      ...existing,
      name: draft.name.trim() || existing.name,
      icon: draft.icon,
      defaultNodeId: nodeId || undefined,
      defaultCwd: paths[0] || undefined,
      paths,
      systemPrompt: prompt || undefined,
      pulse: {
        enabled: draft.pulse.enabled,
        intervalMinutes: draft.pulse.intervalMinutes,
        quietHours: draft.pulse.quietHours.trim(),
        ...(existing.pulse?.lastPulseAtMs ? {lastPulseAtMs: existing.pulse.lastPulseAtMs} : {}),
      },
      triggers: draft.triggers.map(item => ({...item, ...(item.keywords ? {keywords: [...item.keywords]} : {})})),
      updatedAtMs: this.clock(),
      lastActivityAtMs: Math.max(existing.lastActivityAtMs, this.clock()),
    };
    const next = sortProjects(this.value.projects.map(item => item.id === id ? updated : item));
    this.publish({...this.value, projects: next});
    await this.saveLocals(next);
    return updated;
  }

  /** Replaces one project in the list (if it is still there) and keeps the list in order. */
  private replace(project: ProjectSummary) {
    if (!this.value.projects.some(item => item.id === project.id)) return;
    this.publish({...this.value, projects: sortProjects(this.value.projects.map(item => item.id === project.id ? project : item))});
  }

  /**
   * Pins or unpins a Bot (row swipe, Bot Settings). The list moves at once; the system's answer then replaces the guess,
   * or the old pin comes back and this rejects. Only `{id, pinned}` is sent, so nothing else of the Bot is touched.
   * On a system without projects the pin is kept with the phone's own Bots.
   */
  async setPinned(id: string, pinned: boolean): Promise<ProjectSummary> {
    const existing = this.value.projects.find(item => item.id === id);
    if (!existing) throw Object.assign(new Error('PROJECT_NOT_FOUND'), {code: 'PROJECT_NOT_FOUND'});
    const guess: ProjectSummary = {...existing, pinned,
      pinnedAtMs: pinned ? (existing.pinned && existing.pinnedAtMs > 0 ? existing.pinnedAtMs : this.clock()) : 0};
    const request = (this.pinRequests.get(id) ?? 0) + 1;
    this.pinRequests.set(id, request);
    this.epoch++;
    this.replace(guess);
    if (!this.value.supported || !this.call || existing.local) {
      await this.saveLocals(this.value.projects);
      return guess;
    }
    try {
      const project = parseProjectAnswer(await this.call('update', {id, pinned}));
      if (!project) throw Object.assign(new Error('PROJECT_ANSWER_INVALID'), {code: 'PROJECT_ANSWER_INVALID'});
      if (this.pinRequests.get(id) === request) { this.epoch++; this.replace(project); }
      return project;
    } catch (problem) {
      if (this.pinRequests.get(id) === request) {
        const current = this.value.projects.find(item => item.id === id);
        if (current) { this.epoch++; this.replace({...current, pinned: existing.pinned, pinnedAtMs: existing.pinnedAtMs}); }
      }
      throw problem;
    }
  }

  /**
   * Archives a Bot: it leaves the list at once (its conversation stays on the system); the list puts it back if the
   * system refuses, and this rejects. A phone-only Bot is simply taken off this phone's list.
   */
  async archive(id: string): Promise<void> {
    const index = this.value.projects.findIndex(item => item.id === id);
    if (index < 0) return;
    const existing = this.value.projects[index];
    this.epoch++;
    this.pinRequests.delete(id);
    this.publish({...this.value, projects: this.value.projects.filter(item => item.id !== id)});
    if (!this.value.supported || !this.call || existing.local) {
      await this.saveLocals(this.value.projects);
      return;
    }
    try {
      await this.call('update', {id, archived: true});
    } catch (problem) {
      this.epoch++;
      if (!this.value.projects.some(item => item.id === id)) this.publish({...this.value, projects: sortProjects([existing, ...this.value.projects])});
      throw problem;
    }
  }

  /** A phone-only project gets its conversation once its first message made one. */
  async bindConversation(projectId: string, conversationId: string): Promise<void> {
    const project = this.value.projects.find(item => item.id === projectId);
    if (!project || !project.local || project.conversationId || !conversationId) return;
    const at = this.clock();
    const projects = sortProjects(this.value.projects.map(item => item.id === projectId
      ? {...item, conversationId, updatedAtMs: at, lastActivityAtMs: Math.max(item.lastActivityAtMs, at)} : item));
    this.publish({...this.value, projects});
    await this.saveLocals(projects);
  }

  /** A project's Tasks (null: those of no project, for TAKU's own strip). Empty on an older system or a failed read. */
  async tasks(projectId: string | null): Promise<ProjectTaskSummary[]> {
    if (!this.value.supported || !this.call) return [];
    try {
      return parseProjectTasks(await this.call('tasks', {projectId, limit: PROJECT_TASK_LIMIT}));
    } catch (problem) {
      if (projectsUnsupported(codeOf(problem))) await this.fallBack();
      return [];
    }
  }
}

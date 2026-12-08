/**
 * The workspace's projects (gateway action `projects`, see model/projects): read when the sidebar opens, created from
 * its `+`, and each project's Tasks for the strip on its page. On a system without the action the store switches,
 * once and silently, to projects kept on this phone (saved through [storage]) and never reports that as an error.
 * Free of React and React Native, so it runs in plain Node tests.
 */
import {
  localProject, normalizeDraftPaths, parseLocalProjects, parseProjectAnswer, parseProjectList, parseProjectTasks, projectFields,
  projectsUnsupported, projectUpdatePayload,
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
    try {
      const projects = parseProjectList(await this.call('list', {}));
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
        this.publish({...this.value, projects: [project, ...this.value.projects.filter(item => item.id !== project.id)], loaded: true});
        return project;
      } catch (problem) {
        if (!projectsUnsupported(codeOf(problem))) throw problem;
        await this.fallBack();
      }
    }
    const project = localProject(draft, this.clock(), this.newId());
    const projects = [project, ...this.value.projects];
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
      const next = [project, ...this.value.projects.filter(item => item.id !== project.id)]
        .sort((a, b) => b.updatedAtMs - a.updatedAtMs);
      this.publish({...this.value, projects: next, loaded: true});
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
    };
    const next = this.value.projects.map(item => item.id === id ? updated : item);
    this.publish({...this.value, projects: next});
    await this.saveLocals(next);
    return updated;
  }

  /** A phone-only project gets its conversation once its first message made one. */
  async bindConversation(projectId: string, conversationId: string): Promise<void> {
    const project = this.value.projects.find(item => item.id === projectId);
    if (!project || !project.local || project.conversationId || !conversationId) return;
    const projects = this.value.projects.map(item => item.id === projectId ? {...item, conversationId, updatedAtMs: this.clock()} : item);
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

/**
 * Which Project a conversation scanned in from a computer (T3 Code, Codex, Claude Code) belongs to (v2.0 Phase 2).
 *
 * The rule, in order:
 *   1. A session the computer already filed (`projectId` naming a live project) goes to that project.
 *   2. Otherwise its `cwd` is compared with every live project's `defaultCwd`, segment by segment: the project whose
 *      directory is the session's directory or one of its ancestors matches, so a worktree or any sub-directory
 *      (`/Users/me/app/.tmp-verify/wt-x`, `/Users/me/app/packages/web`) lands in the project rooted at `/Users/me/app`.
 *      `/Users/me/app-old` does not: a prefix must end on a path separator.
 *   3. When several projects contain it, the deepest `defaultCwd` wins (the most specific project); a tie between two
 *      projects on the same directory goes to the one pinned to the session's computer, then to the most recently
 *      active one.
 *   4. Nothing matched (no `cwd`, a relative one, or no project contains it): `null`, i.e. TAKU's Single Chat.
 *
 * Paths are POSIX and compared after normalisation: repeated and trailing slashes, `.` and `..` segments. A leading
 * `~` in a project's directory stands for the home directory of the session's own path (`/Users/<name>`,
 * `/home/<name>` or `/root`), since a project's directory is written for the computer it runs on; pass `home` to fix
 * it instead. A project rooted at `/` would swallow everything and is never matched by directory.
 * Free of React and React Native, so it runs in plain Node tests.
 */
import type {ExternalSession} from './externalSessions.ts';
import {activeStripTasks, stripTasks, type ProjectSummary, type ProjectTaskSummary, type StripTask} from './projects.ts';
import type {Computer} from './computers.ts';

export interface MatchOptions {
  /** The home directory a project's leading `~` stands for; inferred from the session's own path when absent. */
  home?: string;
}

type MatchableSession = Pick<ExternalSession, 'nodeId' | 'cwd' | 'projectId'>;
type MatchableProject = Pick<ProjectSummary, 'id' | 'defaultCwd' | 'defaultNodeId' | 'archived' | 'updatedAtMs'>;

/**
 * A POSIX path in canonical form: one slash between segments, no trailing slash (but `/` itself), `.` dropped and
 * `..` applied (never above the root). '' for anything that is not absolute (after `~` is expanded with `home`).
 */
export function normalizePosixPath(value: unknown, home = ''): string {
  if (typeof value !== 'string') return '';
  let path = value.replace(/[\u0000-\u001f\u007f]+/g, '').trim();
  if (path === '~' || path.startsWith('~/')) {
    if (!home) return '';
    path = home + path.slice(1);
  }
  if (!path.startsWith('/')) return '';
  const segments: string[] = [];
  for (const segment of path.split('/')) {
    if (!segment || segment === '.') continue;
    if (segment === '..') segments.pop();
    else segments.push(segment);
  }
  return `/${segments.join('/')}`;
}

/** The home directory a normalised absolute path lives under (`/Users/x`, `/home/x`, `/root`), or ''. */
export function homeOf(path: string): string {
  const match = /^(\/Users\/[^/]+|\/home\/[^/]+|\/root)(?:\/|$)/.exec(path);
  return match ? match[1] : '';
}

/** Whether `path` is `root` or lies under it, both normalised; a segment boundary is required (`/a/b` ⊄ `/a/bc`). */
export function pathContains(root: string, path: string): boolean {
  if (!root || !path) return false;
  if (root === '/') return true;
  return path === root || path.startsWith(`${root}/`);
}

/** The project a scanned-in session belongs to, or null for Single Chat. Archived projects never match. */
export function matchExternalSessionToProject<P extends MatchableProject>(session: MatchableSession, projects: readonly P[],
  options: MatchOptions = {}): P | null {
  const live = projects.filter(project => !project.archived);
  if (session.projectId) {
    const filed = live.find(project => project.id === session.projectId);
    if (filed) return filed;
  }
  const cwd = normalizePosixPath(session.cwd);
  if (!cwd) return null;
  const home = normalizePosixPath(options.home) || homeOf(cwd);
  let best: P | null = null, bestDepth = -1, bestSameNode = false;
  for (const project of live) {
    const root = normalizePosixPath(project.defaultCwd, home);
    if (!root || root === '/' || !pathContains(root, cwd)) continue;
    const depth = root.length;
    const sameNode = !!project.defaultNodeId && project.defaultNodeId === session.nodeId;
    const better = depth > bestDepth
      || (depth === bestDepth && sameNode && !bestSameNode)
      || (depth === bestDepth && sameNode === bestSameNode && best !== null && project.updatedAtMs > best.updatedAtMs);
    if (better) { best = project; bestDepth = depth; bestSameNode = sameNode; }
  }
  return best;
}

/**
 * Every session filed under the project it matches (`null` for Single Chat), one per `key` (the first listed wins),
 * keeping the list's order inside each group. Only groups that received a session are present.
 */
export function groupExternalSessionsByProject<S extends ExternalSession>(sessions: readonly S[], projects: readonly MatchableProject[],
  options: MatchOptions = {}): Map<string | null, S[]> {
  const groups = new Map<string | null, S[]>();
  const seen = new Set<string>();
  for (const session of sessions) {
    if (seen.has(session.key)) continue;
    seen.add(session.key);
    const id = matchExternalSessionToProject(session, projects, options)?.id ?? null;
    const group = groups.get(id);
    if (group) group.push(session);
    else groups.set(id, [session]);
  }
  return groups;
}

/**
 * A project's Task list joined with the scanned-in sessions matched to it, as the top Task strip (`activeOnly`) or the
 * All Tasks sheet shows them. A session already adopted into a Task the project lists is left to that Task's row (its
 * record carries the live status); duplicates by `key` count once. With `activeOnly` only open work remains, so
 * imported rows (always finished until adopted) drop out; otherwise everything, newest activity first.
 */
export function mergeProjectTopTasks(projectTasks: readonly ProjectTaskSummary[], matchedExternalSessions: readonly ExternalSession[],
  activeOnly: boolean, roster: readonly Computer[] = []): StripTask[] {
  const listed = new Set(projectTasks.map(task => task.id));
  const seen = new Set<string>();
  const imported = matchedExternalSessions.filter(session => {
    if (seen.has(session.key)) return false;
    seen.add(session.key);
    return !(session.taskId && listed.has(session.taskId));
  });
  const all = stripTasks({project: projectTasks, imported, roster}, 0, 'all');
  return activeOnly ? activeStripTasks(all) : all;
}

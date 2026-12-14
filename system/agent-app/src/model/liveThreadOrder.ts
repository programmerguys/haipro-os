import type {ProjectSummary} from './projects.ts';

export type LiveOrderReceipt = {revision: string; activation: string};

// Match the Assistant's ThreadOrder contract. The receipt belongs to this one list reply.
function validReceipt(value: unknown): value is LiveOrderReceipt {
  if (!value || typeof value !== 'object' || Array.isArray(value)
      || Object.keys(value).length !== 2 || !Object.hasOwn(value, 'revision') || !Object.hasOwn(value, 'activation')) return false;
  const {revision, activation} = value as Record<string, unknown>;
  return typeof revision === 'string' && /^[0-9a-f]{64}$/.test(revision)
    && typeof activation === 'string' && /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(activation);
}

/** Read alongside projectThreads(raw). Discard the previous receipt on a native-order reply. */
export function readLiveOrder(raw: unknown): LiveOrderReceipt | undefined {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw) || !Object.hasOwn(raw, 'liveOrder')) return undefined;
  const value = (raw as Record<string, unknown>).liveOrder;
  return validReceipt(value) ? {revision: value.revision, activation: value.activation} : undefined;
}

/** A repeated key stays ambiguous, even if only one of its rows could move. */
function positions<T>(rows: readonly T[], key: (row: T) => string): Map<string, number> {
  const index = new Map<string, number>();
  rows.forEach((row, position) => {
    const id = key(row);
    if (typeof id === 'string' && id && id.trim() === id) index.set(id, index.has(id) ? -1 : position);
  });
  return index;
}

type ProjectLink = Pick<ProjectSummary, 'id' | 'conversationId' | 'pinned'> & Partial<Pick<ProjectSummary, 'archived'>>;

/**
 * Project the accepted directory order onto the existing Bot list before search filtering.
 * Only the slots of uniquely linked, unpinned Bots participate. The caller retains its
 * ordinary pin/activity order for every other slot and for immediate return to native order.
 */
export function orderLinkedProjects<T extends ProjectLink>(
  ordered: readonly T[],
  threads: readonly {id: string}[],
  receipt: LiveOrderReceipt | undefined,
  primaryId: string,
): readonly T[] {
  if (!validReceipt(receipt) || ordered.length < 2 || threads.length < 2 || threads.length > 128) return ordered;
  const projects = positions(ordered, row => row.id);
  const links = positions(ordered, row => row.conversationId);
  const directory = positions(threads, row => row.id);
  const slots: number[] = [];
  const movable = new Map<string, T>();
  ordered.forEach((project, position) => {
    const id = project.conversationId;
    if (project.pinned || project.archived || id === primaryId || projects.get(project.id) !== position
        || links.get(id) !== position || (directory.get(id) ?? -1) < 0) return;
    slots.push(position);
    movable.set(id, project);
  });

  let result: T[] | undefined;
  let cursor = 0;
  for (const thread of threads) {
    const project = movable.get(thread.id);
    if (!project) continue;
    const position = slots[cursor++];
    if (ordered[position] === project) continue;
    result ??= [...ordered];
    result[position] = project;
  }
  return result ?? ordered;
}

/**
 * Standalone delegation cards in a conversation: work handed to one of the owner's computers shows as its own item in
 * the conversation's timeline, never inside a reply, so a turn that writes no reply, one or two still shows each
 * dispatch exactly once and in the right place.
 *
 * This module decides which of the task service's records belong to the conversation on screen, where each one goes
 * among the loaded messages (after the reply that dispatched it, else by time), which brand mark and which computer it
 * shows, and how long it has run. Free of React and React Native, so it runs in plain Node tests.
 */
import {delegationsFromActivity, isOpen, type Delegation} from './delegation.ts';
import type {Computer, ComputerKind} from './computers.ts';
import type {MessageBlock} from './session.ts';

/** Where the conversation on screen sits: TAKU's single chat, a project's supervisor conversation, or neither. */
export interface ConversationScope {
  /** The conversation on screen (the phone session id); '' before it has one. */
  sessionId: string;
  isMainChat: boolean;
  /** The project whose conversation this is, if any. */
  projectId?: string;
}

/**
 * A record belongs to a conversation that dispatched it (`conversationId`), to the project it runs under
 * (`projectId`), and, when it names neither, to TAKU's single chat.
 */
export function belongsTo(delegation: Delegation, scope: ConversationScope): boolean {
  if (delegation.conversationId) return !!scope.sessionId && delegation.conversationId === scope.sessionId;
  if (delegation.projectId) return !!scope.projectId && delegation.projectId === scope.projectId;
  return scope.isMainChat;
}

/** When it was dispatched: the task service's record time, else its start, else its last update; 0 when unknown. */
export const dispatchedAt = (delegation: Delegation): number =>
  delegation.createdAtMs || delegation.startedAtMs || delegation.updatedAtMs || 0;

/** The conversation's own records, oldest first (equal times keep the list's order). */
export function conversationDelegations(delegations: readonly Delegation[], scope: ConversationScope): Delegation[] {
  const seen = new Set<string>();
  return delegations
    .map((delegation, order) => ({delegation, order}))
    .filter(({delegation}) => {
      if (seen.has(delegation.taskId) || !belongsTo(delegation, scope)) return false;
      seen.add(delegation.taskId);
      return true;
    })
    .sort((a, b) => dispatchedAt(a.delegation) - dispatchedAt(b.delegation) || a.order - b.order)
    .map(({delegation}) => delegation);
}

export interface DelegationPlacement {
  /** Cards before the first loaded message (dispatched before it, with nothing older left to load). */
  leading: Delegation[];
  /** Cards after a message, by that message's id, oldest first. */
  after: Map<string, Delegation[]>;
  /** Every task placed, so the reply that dispatched one does not draw it a second time. */
  placed: Set<string>;
}

type TimedRow = Pick<MessageBlock, 'id' | 'activity' | 'startedAtMs' | 'completedAtMs'>;

/**
 * Puts each card among the loaded rows. A reply whose own `delegate/start` names the task anchors it right after that
 * reply. Otherwise it follows the last row that began at or before its dispatch (a row without a time takes the one
 * before it). A card older than every loaded row goes first, unless older rows are still to load, where it is left
 * out (it will show with them). With no time on any row, cards follow the last row.
 */
export function placeDelegations(rows: readonly TimedRow[], delegations: readonly Delegation[], olderRows: boolean): DelegationPlacement {
  const placement: DelegationPlacement = {leading: [], after: new Map(), placed: new Set()};
  if (!delegations.length) return placement;
  const anchors = new Map<string, string>();
  let carried = 0;
  const times = rows.map(row => {
    for (const started of delegationsFromActivity(row.activity)) if (!anchors.has(started.taskId)) anchors.set(started.taskId, row.id);
    carried = row.startedAtMs || row.completedAtMs || carried;
    return carried;
  });
  const timed = times.some(Boolean);
  const put = (rowId: string, delegation: Delegation) => {
    const list = placement.after.get(rowId) ?? [];
    list.push(delegation);
    placement.after.set(rowId, list);
    placement.placed.add(delegation.taskId);
  };
  for (const delegation of delegations) {
    const anchor = anchors.get(delegation.taskId);
    if (anchor) { put(anchor, delegation); continue; }
    if (!rows.length) {
      if (!olderRows) { placement.leading.push(delegation); placement.placed.add(delegation.taskId); }
      continue;
    }
    const at = dispatchedAt(delegation);
    if (!timed || !at) { put(rows[rows.length - 1].id, delegation); continue; }
    let index = -1;
    for (let i = 0; i < rows.length; i++) if (times[i] && times[i] <= at) index = i;
    if (index >= 0) put(rows[index].id, delegation);
    else if (!olderRows) { placement.leading.push(delegation); placement.placed.add(delegation.taskId); }
  }
  return placement;
}

/** The brand a card shows: the agent family, or T3 Server when the machine picked the agent there. */
export type ProviderBrand = 'claude' | 'gemini' | 'openai' | 't3' | 'agent';

export function providerBrand(delegation: Pick<Delegation, 'provider' | 'backend'>): ProviderBrand {
  switch (delegation.provider) {
    case 'claude': return 'claude';
    case 'gemini': return 'gemini';
    case 'codex': return 'openai';
    default: return delegation.backend === 't3' ? 't3' : 'agent';
  }
}

export const brandName: Record<ProviderBrand, string> = {claude: 'Claude', gemini: 'Gemini', openai: 'OpenAI', t3: 'T3', agent: 'Agent'};

/** The computer a card names: its glyph, its number and its name, from the roster, else from the record itself. */
export interface CardComputer {kind: ComputerKind; number: number; label: string}

export function cardComputer(delegation: Delegation, roster: readonly Computer[]): CardComputer | null {
  if (!delegation.nodeId && !delegation.nodeLabel) return null;
  const known = roster.find(computer => computer.nodeId === delegation.nodeId);
  const label = delegation.nodeLabel || known?.label || delegation.nodeId;
  const kind: ComputerKind = known?.kind
    ?? (/macbook|\bair\b|laptop|notebook|thinkpad/i.test(`${delegation.nodeId} ${label}`) ? 'laptop'
      : /server|vps|nas|linux/i.test(`${delegation.nodeId} ${label}`) ? 'server' : 'desktop');
  return {kind, number: delegation.nodeIndex ?? known?.number ?? 0, label};
}

/** When the run began, for its clock: its start, else the dispatch record's time. */
export const runStart = (delegation: Delegation): number => delegation.startedAtMs || delegation.createdAtMs || 0;

/**
 * How long it has run, for the card's clock. Open: from its start until now. Finished: the machine's own measure
 * (`durationMs`), else its end, else its last update, minus its start. 0 when unknown.
 */
export function cardElapsed(delegation: Delegation, now: number): number {
  const start = runStart(delegation);
  if (isOpen(delegation.status)) return start ? Math.max(0, now - start) : 0;
  if (delegation.elapsedMs !== undefined) return delegation.elapsedMs;
  const end = delegation.finishedAtMs || delegation.updatedAtMs || 0;
  return start && end ? Math.max(0, end - start) : 0;
}

/** A compact duration: `24s`, `1m 24s`, `1h 02m`. */
export function cardDuration(ms: number): string {
  const total = Math.max(0, Math.floor(ms / 1000));
  if (total < 60) return `${total}s`;
  const minutes = Math.floor(total / 60);
  if (minutes < 60) return `${minutes}m ${String(total % 60).padStart(2, '0')}s`;
  return `${Math.floor(minutes / 60)}h ${String(minutes % 60).padStart(2, '0')}m`;
}

/** The card's time: open runs tick, finished runs show their total (nothing when no time is known). */
export function cardTime(delegation: Delegation, now: number): string {
  const ms = cardElapsed(delegation, now);
  return ms > 0 || (isOpen(delegation.status) && runStart(delegation)) ? cardDuration(ms) : '';
}

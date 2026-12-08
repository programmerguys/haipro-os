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

/**
 * When it was dispatched: the task service's record time, else its start; 0 when unknown. Never its last update: a
 * finished run the service touched today would otherwise pass for one dispatched today and fall to the newest reply.
 */
export const dispatchedAt = (delegation: Delegation): number => delegation.createdAtMs || delegation.startedAtMs || 0;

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

type TimedRow = Pick<MessageBlock, 'id' | 'activity' | 'startedAtMs' | 'completedAtMs'> & {turnId?: string};

/**
 * Each row's own moment for placing cards: its turn's start (the runtime puts a turn's times on its reply, so a user
 * row reads them from a reply of the same turn), else its end; 0 when nothing says. A row never borrows the time of
 * an earlier turn: an untimed message sent today must not pass for yesterday's, or every card of yesterday's last turn
 * would follow it to the bottom of the conversation.
 */
function placementTimes(rows: readonly TimedRow[]): number[] {
  const turnStart = new Map<string, number>();
  for (const row of rows) if (row.turnId && row.startedAtMs && !turnStart.has(row.turnId)) turnStart.set(row.turnId, row.startedAtMs);
  return rows.map(row => row.startedAtMs || (row.turnId ? turnStart.get(row.turnId) : 0) || row.completedAtMs || 0);
}

/**
 * Puts each card among the loaded rows, and never lets a card of earlier work sit under the newest message.
 *
 * - A reply whose own `delegate/start` names the task anchors it right after that reply, whatever the clocks say.
 * - Otherwise its dispatch time (`createdAtMs`, else its start) places it after the last timed row that began at or
 *   before it (and after the untimed rows of that same turn), so it stays where it happened and scrolls up with the
 *   history. It follows the newest message only when that message is timed and began before the dispatch.
 * - Older than every loaded row: first, when nothing older is left to load ([olderRows] false); else left out (it
 *   shows with the rows it belongs to once they load).
 * - No dispatch time, or no timed row to measure against: left out. Its place is unknown, and the newest message is
 *   not a default; the task list (All Tasks) still shows it.
 */
export function placeDelegations(rows: readonly TimedRow[], delegations: readonly Delegation[], olderRows: boolean): DelegationPlacement {
  const placement: DelegationPlacement = {leading: [], after: new Map(), placed: new Set()};
  if (!delegations.length) return placement;
  const anchors = new Map<string, string>();
  for (const row of rows) for (const started of delegationsFromActivity(row.activity)) if (!anchors.has(started.taskId)) anchors.set(started.taskId, row.id);
  const times = placementTimes(rows);
  const put = (rowId: string, delegation: Delegation) => {
    const list = placement.after.get(rowId) ?? [];
    list.push(delegation);
    placement.after.set(rowId, list);
    placement.placed.add(delegation.taskId);
  };
  const lead = (delegation: Delegation) => {
    if (olderRows) return;
    placement.leading.push(delegation);
    placement.placed.add(delegation.taskId);
  };
  const firstTimed = times.findIndex(Boolean);
  for (const delegation of delegations) {
    const anchor = anchors.get(delegation.taskId);
    if (anchor) { put(anchor, delegation); continue; }
    const at = dispatchedAt(delegation);
    if (!rows.length) { if (at) lead(delegation); continue; }
    if (!at || firstTimed < 0) continue;
    let index = -1;
    for (let i = 0; i < rows.length; i++) if (times[i] && times[i] <= at) index = i;
    if (index < 0) {
      // Older than the first timed row: only first when no untimed row precedes that one (else its place is unknown).
      if (firstTimed === 0) lead(delegation);
      continue;
    }
    // The untimed rows that close the same turn (a reply whose turn carries no time) still come before the card.
    const turn = rows[index].turnId;
    while (turn && index + 1 < rows.length && !times[index + 1] && rows[index + 1].turnId === turn) index++;
    put(rows[index].id, delegation);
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

/** A compact duration: `24s`, `1m 24s`, `1h 02m` (or `24秒`, `1分24秒`, `1小时02分` in Chinese). */
export function cardDuration(ms: number, language: 'en' | 'zh' = 'en'): string {
  const zh = language === 'zh';
  const total = Math.max(0, Math.floor(ms / 1000));
  if (total < 60) return zh ? `${total}秒` : `${total}s`;
  const minutes = Math.floor(total / 60);
  if (minutes < 60) {
    const sec = String(total % 60).padStart(2, '0');
    return zh ? `${minutes}分${sec}秒` : `${minutes}m ${sec}s`;
  }
  const rem = String(minutes % 60).padStart(2, '0');
  return zh ? `${Math.floor(minutes / 60)}小时${rem}分` : `${Math.floor(minutes / 60)}h ${rem}m`;
}

/** The card's time: open runs tick, finished runs show their total (nothing when no time is known). */
export function cardTime(delegation: Delegation, now: number, language: 'en' | 'zh' = 'en'): string {
  const ms = cardElapsed(delegation, now);
  return ms > 0 || (isOpen(delegation.status) && runStart(delegation)) ? cardDuration(ms, language) : '';
}

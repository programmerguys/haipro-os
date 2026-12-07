/**
 * The app's side of imported conversations (model/externalSessions has the contract): a small client over the
 * gateway's `delegates` operations `sessions_list`, `sessions_read`, `adopt` and `send`, and the feed the sidebar
 * reads its imported rows from. A broker without these operations makes the client throw `SessionsUnsupported` and
 * the feed rest with an empty list, so an older system shows exactly what it showed before. Free of React and React
 * Native, so it runs in plain Node tests.
 */
import {
  parseAdoption, parseSessionList, parseTranscript, unsupportedOperation, type ExternalSession, type ImportedTranscript,
} from '../model/externalSessions.ts';
import type {Delegation} from '../model/delegation.ts';

export type DelegateCall = (operation: string, args: Record<string, unknown>) => Promise<unknown>;

/** This system's broker cannot list, read or take over imported conversations yet. */
export class SessionsUnsupported extends Error {
  constructor() { super('SESSIONS_UNSUPPORTED'); this.name = 'SessionsUnsupported'; }
}

/** The answer named no Task; the conversation stays as it was. */
export class AdoptionRejected extends Error {
  constructor() { super('ADOPT_REJECTED'); this.name = 'AdoptionRejected'; }
}

const codeOf = (problem: unknown): string => {
  const code = problem !== null && typeof problem === 'object' ? (problem as {code?: unknown}).code : '';
  return typeof code === 'string' ? code : '';
};

export const SESSION_LIST_LIMIT = 30;
export const SESSION_READ_LIMIT = 50;

export interface ExternalSessionClient {
  list(refresh?: boolean): Promise<ExternalSession[]>;
  read(session: Pick<ExternalSession, 'nodeId' | 'source' | 'sessionId'>): Promise<ImportedTranscript>;
  /** Takes the conversation over with its first new message; resolves to the HaiPro Task it became. */
  adopt(session: Pick<ExternalSession, 'nodeId' | 'source' | 'sessionId'>, text: string): Promise<{taskId: string; card: Delegation | null}>;
  /** A later message to an adopted conversation's Task. */
  send(taskId: string, text: string): Promise<void>;
}

export function externalSessionClient(call: DelegateCall): ExternalSessionClient {
  const ask = async (operation: string, args: Record<string, unknown>) => {
    try {
      return await call(operation, args);
    } catch (problem) {
      throw unsupportedOperation(codeOf(problem)) ? new SessionsUnsupported() : problem;
    }
  };
  return {
    list: async (refresh = false) => parseSessionList(await ask('sessions_list', {limit: SESSION_LIST_LIMIT, ...(refresh ? {refresh: true} : {})})),
    read: async session => parseTranscript(await ask('sessions_read', {nodeId: session.nodeId, provider: session.source, sessionId: session.sessionId,
      limit: SESSION_READ_LIMIT})),
    adopt: async (session, text) => {
      const adoption = parseAdoption(await ask('adopt', {nodeId: session.nodeId, provider: session.source, sessionId: session.sessionId, text}));
      if (!adoption) throw new AdoptionRejected();
      return adoption;
    },
    send: async (taskId, text) => {
      const answer = await ask('send', {taskId, text});
      if (answer !== null && typeof answer === 'object' && (answer as {accepted?: unknown}).accepted === false) throw new AdoptionRejected();
    },
  };
}

export interface ExternalSessionSnapshot {
  sessions: readonly ExternalSession[];
  /** Conversations taken over from this phone since the list was read: key → taskId. */
  adoptedHere: ReadonlyMap<string, string>;
  /** False once the broker said it has no such operations; the feed then stops asking. */
  supported: boolean;
}

export const emptyExternalSessions: ExternalSessionSnapshot = {sessions: [], adoptedHere: new Map(), supported: true};

/**
 * The imported rows for the sidebar: read when it opens (the phone's record), then once more asking the computers.
 * A failed read keeps the last good list; an unsupported broker empties it for good.
 */
export class ExternalSessionFeed {
  private value: ExternalSessionSnapshot = emptyExternalSessions;
  private readonly listeners = new Set<() => void>();
  private generation = 0;

  private readonly client: ExternalSessionClient | null;

  constructor(client: ExternalSessionClient | null) {
    this.client = client;
  }

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };

  readonly snapshot = (): ExternalSessionSnapshot => this.value;

  start(): () => void {
    const generation = ++this.generation;
    if (this.client && this.value.supported) void this.read(generation, false).then(() => this.read(generation, true));
    return () => { if (generation === this.generation) this.generation++; };
  }

  private async read(generation: number, refresh: boolean): Promise<void> {
    if (!this.client || !this.value.supported || generation !== this.generation) return;
    try {
      const sessions = await this.client.list(refresh);
      if (generation === this.generation) this.publish({...this.value, sessions});
    } catch (problem) {
      if (problem instanceof SessionsUnsupported) this.publish({...this.value, sessions: [], supported: false});
    }
  }

  /** The page took a conversation over: its row drops the mark now, before the next read says so. */
  markAdopted(key: string, taskId: string): void {
    const adoptedHere = new Map(this.value.adoptedHere);
    adoptedHere.set(key, taskId);
    this.publish({...this.value, adoptedHere});
  }

  private publish(next: ExternalSessionSnapshot) {
    this.value = next;
    for (const listener of this.listeners) listener();
  }
}

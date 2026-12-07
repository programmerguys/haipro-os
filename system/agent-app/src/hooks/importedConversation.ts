/**
 * One imported conversation's page state, from first read to HaiPro Task: it reads the history (`sessions_read`),
 * and the owner's first message adopts the conversation (`adopt`, which carries that message), after which it is a
 * HaiPro Task and every later message goes to that Task (`send`). The note above an imported conversation reads its
 * phase: `imported` (not taken over), `adopting` (the first message is on its way), `native` (a HaiPro Task now: the
 * note goes), `unsupported` (this system's broker cannot take conversations over yet: the history stays readable).
 *
 * A message that does not go through comes back to the composer, so nothing the owner wrote is lost. Free of React
 * and React Native, so it runs in plain Node tests.
 */
import type {ExternalSession, ImportedTranscript} from '../model/externalSessions.ts';
import {SessionsUnsupported, type ExternalSessionClient} from './externalSessions.ts';

export type ImportPhase = 'imported' | 'adopting' | 'native' | 'unsupported';
export type Notice = '' | 'adoptFailed' | 'sendFailed';
export interface Outgoing {id: string; text: string; status: 'sending' | 'sent'}

export interface ImportedState {
  phase: ImportPhase;
  /** The HaiPro Task, once adopted. */
  taskId: string;
  load: 'loading' | 'ready' | 'failed';
  transcript: ImportedTranscript | null;
  /** What the owner wrote here, after the imported history. */
  outgoing: readonly Outgoing[];
  notice: Notice;
  /** Text handed back to the composer after a failed send; '' when none. */
  returned: string;
}

export class ImportedConversation {
  private value: ImportedState;
  private readonly listeners = new Set<() => void>();
  private sequence = 0;

  readonly session: ExternalSession;
  private readonly client: ExternalSessionClient;
  private readonly onAdopted: (key: string, taskId: string) => void;

  constructor(session: ExternalSession, client: ExternalSessionClient, onAdopted: (key: string, taskId: string) => void = () => {}) {
    this.session = session;
    this.client = client;
    this.onAdopted = onAdopted;
    this.value = {phase: session.adopted && session.taskId ? 'native' : 'imported', taskId: session.taskId, load: 'loading', transcript: null,
      outgoing: [], notice: '', returned: ''};
  }

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };

  readonly snapshot = (): ImportedState => this.value;

  async load(): Promise<void> {
    try {
      const transcript = await this.client.read(this.session);
      this.set({load: 'ready', transcript});
    } catch (problem) {
      this.set(problem instanceof SessionsUnsupported ? {load: 'failed', phase: this.value.phase === 'native' ? 'native' : 'unsupported'} : {load: 'failed'});
    }
  }

  /** Sends one message: the first adopts the conversation, the rest go to its Task. Resolves true when it went through. */
  async send(raw: string): Promise<boolean> {
    const text = raw.trim();
    if (!text || this.value.phase === 'adopting' || this.busy()) return false;
    const id = `out-${++this.sequence}`;
    const adopting = this.value.phase !== 'native';
    this.set({outgoing: [...this.value.outgoing, {id, text, status: 'sending'}], notice: '', returned: '', ...(adopting ? {phase: 'adopting' as const} : {})});
    try {
      if (adopting) {
        const {taskId, alreadyAdopted} = await this.client.adopt(this.session, text);
        this.onAdopted(this.session.key, taskId);
        if (alreadyAdopted) {
          this.set({phase: 'native', taskId});
          await this.client.send(taskId, text);
          this.set({outgoing: this.mark(id)});
        } else {
          this.set({phase: 'native', taskId, outgoing: this.mark(id)});
        }
      } else {
        await this.client.send(this.value.taskId, text);
        this.set({outgoing: this.mark(id)});
      }
      return true;
    } catch (problem) {
      const unsupported = problem instanceof SessionsUnsupported;
      const stillAdopting = adopting && this.value.phase !== 'native';
      this.set({outgoing: this.value.outgoing.filter(item => item.id !== id), returned: text, notice: unsupported ? '' : stillAdopting ? 'adoptFailed' : 'sendFailed',
        ...(stillAdopting ? {phase: unsupported ? 'unsupported' as const : 'imported' as const} : {})});
      return false;
    }
  }

  /** The composer took the returned text back. */
  takeReturned(): string {
    const text = this.value.returned;
    if (text) this.set({returned: ''});
    return text;
  }

  private busy = () => this.value.outgoing.some(item => item.status === 'sending');
  private mark = (id: string): Outgoing[] => this.value.outgoing.map(item => item.id === id ? {...item, status: 'sent'} : item);

  private set(patch: Partial<ImportedState>) {
    this.value = {...this.value, ...patch};
    for (const listener of this.listeners) listener();
  }
}

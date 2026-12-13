import AsyncStorage from '@react-native-async-storage/async-storage';
import {AgentGatewayError, callAgent, newRequestId} from '../native/agent';
import type {ChatHotCutKeeper, PendingDraft} from '../chat/chatHotCutKeeper';
import type {AgentSurface} from './agentSurface';
import {record} from '../model/session';
import {pendingKey, retireAcceptedSubmission, unconfirmedArchivePrefix, type PendingSubmission} from './submission';

export type ComposerAttachment = {id: string; name: string; mime: string; size: number};
/** A plugin the user attached to the next message (`@` in the composer); the native draft owns it. */
export type ComposerPlugin = {id: string; name: string};
/**
 * The earlier item the next message replies to (long press → Quote): one of the user's messages,
 * a Taku reply, a task card or a generated card. The native draft owns it (`composer/quote/set`).
 */
/** `selection`: text the user selected in another app (Fusion text menu, FM-4); `title` names that app. */
export type ComposerQuote = {id: string; kind: 'message' | 'reply' | 'task' | 'card' | 'selection'; text: string; title?: string};
export type ComposerRecovery = {id: string; text: string; status: string; attachments: ComposerAttachment[]};
export type ComposerSnapshot = {
  threadId: string; revision: string; text: string; attachments: ComposerAttachment[]; plugins: ComposerPlugin[]; quote: ComposerQuote | null;
  recovery: ComposerRecovery[]; pending?: ComposerSubmission;
};
export type ComposerSubmission = PendingSubmission & {draftRevision?: string; attachmentIds?: string[]; pluginIds?: string[]; quoteId?: string};
type Edit = {text: string; baseText: string; baseRevision: string; recoveryId?: string};

type ComposerParams = {
  'composer/read': {threadId: string};
  'composer/write': {threadId: string; revision: string; text: string; requireNoPending?: boolean};
  'composer/import': {threadId: string; text: string};
  'composer/move': {threadId: string; revision: string; targetThreadId: string};
  'composer/preserveDraft': {threadId: string; recoveryId: string; text: string};
};

const legacyDraftKey = (thread: string) => `taku.agent.draft.v1.${thread || 'new'}`;
const legacyDraftMatches = (text: string | null, pending: ComposerSubmission | undefined, thread: string) =>
  text !== null && pending?.threadId === thread && pending.draftRevision === undefined && text.trim() === pending.text;

export const isDraftRevisionConflict = (problem: unknown) =>
  problem instanceof AgentGatewayError && problem.code === 'DRAFT_REVISION_CONFLICT';

async function composerCall<A extends keyof ComposerParams>(
  action: A, params: ComposerParams[A],
): Promise<ComposerSnapshot> {
  const result = record(await callAgent(action, params));
  const threadId = 'targetThreadId' in params ? params.targetThreadId : params.threadId;
  return parseComposerSnapshot(result, threadId);
}

export function parseComposerSnapshot(value: unknown, threadId: string): ComposerSnapshot {
  const result = record(value);
  if (result.threadId !== threadId || typeof result.revision !== 'string' || typeof result.text !== 'string' || !Array.isArray(result.attachments))
    throw new AgentGatewayError('Invalid composer draft snapshot');
  const recovery = Array.isArray(result.recovery) ? result.recovery.map(value => {
    const item = record(value);
    if (typeof item.id !== 'string' || typeof item.text !== 'string' || typeof item.status !== 'string' || !Array.isArray(item.attachments))
      throw new AgentGatewayError('Invalid composer recovery entry');
    return {id: item.id, text: item.text, status: item.status, attachments: parseAttachments(item.attachments)};
  }) : [];
  const pending = Array.isArray(result.pendingReceipts) && result.pendingReceipts.length
    ? parsePending(result.pendingReceipts[0], threadId) : undefined;
  // A runtime from before plugin attachments reports none.
  const plugins = Array.isArray(result.plugins) ? parsePlugins(result.plugins) : [];
  // …and one from before quotes, none.
  const quote = parseQuote(result.quote);
  return {threadId, revision: result.revision, text: result.text, attachments: parseAttachments(result.attachments), plugins, quote, recovery, pending};
}

function parsePending(value: unknown, threadId: string): ComposerSubmission {
  const item = record(value);
  const {requestId, text, revision, action, attachmentIds, pluginIds, quoteId, expectedTurnId} = item;
  if (item.threadId !== threadId || typeof requestId !== 'string' || typeof text !== 'string' || typeof revision !== 'string' ||
      (action !== 'sendMessage' && action !== 'steer') || !Array.isArray(attachmentIds) ||
      !attachmentIds.every(id => typeof id === 'string')) throw new AgentGatewayError('Invalid composer request');
  const pending: ComposerSubmission = {threadId, requestId, text, action, draftRevision: revision, attachmentIds};
  if (Array.isArray(pluginIds) && pluginIds.every(id => typeof id === 'string')) pending.pluginIds = pluginIds;
  if (typeof quoteId === 'string') pending.quoteId = quoteId;
  if (typeof expectedTurnId === 'string') pending.expectedTurnId = expectedTurnId;
  return pending;
}

function parseAttachments(items: unknown[]): ComposerAttachment[] {
  return items.map(value => {
    const item = record(value);
    if (typeof item.id !== 'string' || typeof item.name !== 'string' || typeof item.mime !== 'string' || typeof item.size !== 'number')
      throw new AgentGatewayError('Invalid composer attachment');
    return {id: item.id, name: item.name, mime: item.mime, size: item.size};
  });
}

const quoteKinds = new Set(['message', 'reply', 'task', 'card', 'selection']);

export function parseQuote(value: unknown): ComposerQuote | null {
  if (value === null || value === undefined) return null;
  const item = record(value);
  if (typeof item.id !== 'string' || typeof item.kind !== 'string' || !quoteKinds.has(item.kind) || typeof item.text !== 'string')
    throw new AgentGatewayError('Invalid composer quote');
  return {id: item.id, kind: item.kind as ComposerQuote['kind'], text: item.text, ...(typeof item.title === 'string' ? {title: item.title} : {})};
}

function parsePlugins(items: unknown[]): ComposerPlugin[] {
  return items.map(value => {
    const item = record(value);
    if (typeof item.id !== 'string' || typeof item.name !== 'string') throw new AgentGatewayError('Invalid composer plugin');
    return {id: item.id, name: item.name};
  });
}

export class ComposerDraft {
  private saved?: ComposerSnapshot;
  private edit?: Edit;
  private importedLegacy = false;
  private operations = Promise.resolve();
  private saving?: Promise<ComposerSnapshot>;

  private readonly threadId: string;
  private readonly surface: AgentSurface;
  private readonly keeper: ChatHotCutKeeper | null;
  constructor(threadId: string, surface: AgentSurface, keeper: ChatHotCutKeeper | null) {
    this.threadId = threadId;
    this.surface = surface;
    this.keeper = threadId && keeper?.enabled ? keeper : null;
  }

  get text() { return this.edit?.text ?? this.saved?.text ?? ''; }
  get snapshot() { return this.saved; }

  mutate(operation: (snapshot: ComposerSnapshot) => Promise<ComposerSnapshot | null>): Promise<boolean> {
    return this.enqueue(async () => {
      const snapshot = await this.writeEdits();
      const result = await operation(snapshot);
      if (!result) return false;
      this.acceptWrite(result);
      return true;
    });
  }

  applyDictation(text: string, expected: {revision: string; text: string}): Promise<boolean> {
    return this.enqueue(async () => {
      if (this.edit || this.saved?.revision !== expected.revision || this.saved.text !== expected.text) return false;
      try {
        this.acceptWrite(await composerCall('composer/write', {threadId: this.threadId, revision: expected.revision, text}));
        return true;
      } catch (problem) {
        if (!isDraftRevisionConflict(problem)) throw problem;
        this.saved = await this.read();
        return false;
      }
    });
  }

  private enqueue<T>(operation: () => Promise<T>): Promise<T> {
    const next = this.operations.then(operation);
    this.operations = next.then(() => {}, () => {});
    return next;
  }

  private read() { return composerCall('composer/read', {threadId: this.threadId}); }

  /** A hot cut may have stopped a save before the write, or just lost its reply.
   * Only the captured base authorizes replay. A newer revision, even with empty text,
   * belongs to the other writer. Never turn a recovered draft into a submission. */
  private async recoverEdit(edit: PendingDraft, superseded: boolean): Promise<void> {
    let current = await this.read();
    if (current.text === edit.text) return;
    if (!superseded && current.revision === edit.revision && !current.pending) {
      try {
        const saved = await composerCall('composer/write', {threadId: this.threadId, revision: edit.revision, text: edit.text, requireNoPending: true});
        if (saved.text !== edit.text) throw new AgentGatewayError('Unconfirmed draft save', 'DRAFT_SAVE_FAILED');
        return;
      } catch (problem) {
        if (!isDraftRevisionConflict(problem)) throw problem;
        current = await this.read();
      }
    }
    if (edit.text && current.text !== edit.text && current.pending?.text !== edit.text.trim()) {
      const saved = await composerCall('composer/preserveDraft', {threadId: this.threadId, recoveryId: edit.id, text: edit.text});
      if (!saved.recovery.some(item => item.id === edit.id && item.text === edit.text))
        throw new AgentGatewayError('Unconfirmed draft recovery', 'DRAFT_SAVE_FAILED');
    }
  }

  restore(): Promise<{saveError?: unknown}> {
    return this.enqueue(async () => {
      const key = legacyDraftKey(this.threadId);
      const legacy = this.importedLegacy ? null : await AsyncStorage.getItem(key);
      let awaitingLegacyReceipt = false;
      if (legacy && this.threadId) {
        const stored = await AsyncStorage.getItem(pendingKey(this.threadId));
        if (stored) {
          try { awaitingLegacyReceipt = legacyDraftMatches(legacy, JSON.parse(stored), this.threadId); }
          catch { awaitingLegacyReceipt = true; }
        }
      }
      if (legacy && !awaitingLegacyReceipt) await composerCall('composer/import', {threadId: this.threadId, text: legacy});
      if (!this.importedLegacy) {
        const prefix = unconfirmedArchivePrefix(this.threadId);
        for (const name of await AsyncStorage.getAllKeys()) {
          if (!name.startsWith(prefix)) continue;
          const requestId = name.slice(prefix.length);
          if (!/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(requestId)) continue;
          const stored = await AsyncStorage.getItem(name);
          if (!stored) continue;
          let request: ReturnType<typeof record>;
          try { request = record(JSON.parse(stored)); } catch { continue; }
          if (request.threadId !== this.threadId || request.requestId !== requestId || typeof request.text !== 'string') continue;
          const migrated = await composerCall('composer/preserveDraft', {threadId: this.threadId, recoveryId: requestId, text: request.text});
          if (migrated.recovery.some(entry => entry.id === requestId && entry.text === request.text) && await AsyncStorage.getItem(name) === stored)
            await AsyncStorage.removeItem(name);
        }
      }
      if (this.keeper) await this.keeper.reconcile(this.threadId, (edit, superseded) => this.recoverEdit(edit, superseded));
      this.saved = await this.read();
      const sourceChanged = legacy !== null && !awaitingLegacyReceipt && await AsyncStorage.getItem(key) !== legacy;
      if (legacy !== null && !awaitingLegacyReceipt && !sourceChanged) await AsyncStorage.removeItem(key);
      this.importedLegacy = !awaitingLegacyReceipt && !sourceChanged;
      if (this.edit) {
        try { await this.writeEdits(); }
        catch (saveError) { return {saveError}; }
      }
      return {};
    });
  }

  /**
   * Re-reads the native draft, unless text typed here is still waiting to be saved. The conversation Activity and
   * Taku Home's -1 page run their own controller, each with its own ComposerDraft for the same thread, so one may
   * hold a snapshot the other has since replaced. Typing on that stale copy hits DRAFT_REVISION_CONFLICT: the
   * keystroke is parked in recovery and the composer snaps to the other surface's text (on the -1 page this read
   * as "the typed text cannot be deleted" / "a deleted draft comes back"). Resolves whether the snapshot changed.
   */
  refresh(): Promise<boolean> {
    return this.enqueue(async () => {
      const before = this.saved;
      if (!before || this.edit) return false;
      const next = await this.read();
      this.saved = next;
      return next.revision !== before.revision || next.text !== before.text;
    });
  }

  setText(text: string): void {
    // The snapshot may already reflect another writer while a conflict is being
    // archived. New keystrokes still descend from the text the user was editing.
    this.edit = {text, baseText: this.edit?.baseText ?? this.saved?.text ?? '',
      baseRevision: this.edit?.baseRevision ?? this.saved?.revision ?? ''};
    this.checkpoint(this.edit, false);
  }

  private checkpoint(edit: Edit, rebase: boolean) {
    if (!this.keeper || !this.saved) return;
    edit.recoveryId ??= newRequestId();
    this.keeper.checkpoint(this.threadId, this.surface, {text: edit.text, revision: edit.baseRevision, id: edit.recoveryId}, rebase);
  }

  private retire(edit: Edit) {
    if (edit.recoveryId) this.keeper?.acknowledge(this.threadId, this.surface, edit.recoveryId);
    if (this.edit === edit) this.edit = undefined;
  }

  private acceptWrite(snapshot: ComposerSnapshot, edit?: Edit): void {
    const previous = this.saved;
    this.saved = snapshot;
    if (edit) this.retire(edit);
    if (this.edit && this.edit.baseRevision === previous?.revision && this.edit.baseText === previous.text) {
      // A successful local mutation (including attachment changes) advances both together.
      this.edit.baseText = snapshot.text;
      this.edit.baseRevision = snapshot.revision;
      this.checkpoint(this.edit, true);
    }
  }

  flush(): Promise<ComposerSnapshot> {
    if (!this.saving) this.saving = this.enqueue(async () => {
      try {
        let snapshot: ComposerSnapshot;
        do { snapshot = await this.writeEdits(); } while (this.edit);
        return snapshot;
      } finally { this.saving = undefined; }
    });
    return this.saving;
  }

  private async writeEdits(): Promise<ComposerSnapshot> {
    try { return await this.persistEdits(); }
    catch (problem) {
      if (this.edit?.recoveryId) this.keeper?.failed(this.threadId, this.surface, this.edit.recoveryId);
      throw problem;
    }
  }

  private async persistEdits(): Promise<ComposerSnapshot> {
    if (!this.saved) throw new AgentGatewayError('Draft is unavailable', 'DRAFT_RESTORE_UNAVAILABLE');
    let refreshed = false;
    while (this.edit) {
      const edit = this.edit;
      if (edit.text === this.saved.text) { this.retire(edit); break; }
      if (edit.baseRevision !== this.saved.revision || edit.baseText !== this.saved.text) {
        edit.recoveryId ??= newRequestId();
        this.saved = await composerCall('composer/preserveDraft', {threadId: this.threadId, recoveryId: edit.recoveryId, text: edit.text});
        this.retire(edit);
        throw new AgentGatewayError('Composer edit saved for recovery', 'DRAFT_REVISION_CONFLICT');
      }
      try {
        this.acceptWrite(await composerCall('composer/write', {threadId: this.threadId, revision: edit.baseRevision, text: edit.text}), edit);
      } catch (problem) {
        if (!isDraftRevisionConflict(problem) || refreshed) throw problem;
        this.saved = await this.read();
        refreshed = true;
        continue;
      }
      refreshed = false;
    }
    return this.saved;
  }

  move(revision: string, targetThreadId: string): Promise<ComposerSnapshot> {
    return this.enqueue(async () => {
      const target = await composerCall('composer/move', {threadId: this.threadId, revision, targetThreadId});
      this.saved = undefined;
      return target;
    });
  }

  retireAccepted(pending: ComposerSubmission, removePending: () => Promise<void>): Promise<void> {
    return this.enqueue(async () => {
      const legacyKey = legacyDraftKey(this.threadId);
      if (pending.draftRevision === undefined && legacyDraftMatches(await AsyncStorage.getItem(legacyKey), pending, this.threadId))
        await AsyncStorage.removeItem(legacyKey);
      const snapshot = this.saved = await this.read();
      await retireAcceptedSubmission(pending, {
        readDraft: async () => !this.edit && snapshot.revision === pending.draftRevision ? snapshot.text : null,
        writeDraft: async text => {
          if (this.edit) return;
          try {
            this.acceptWrite(await composerCall('composer/write', {threadId: this.threadId, revision: snapshot.revision, text}));
          } catch (problem) {
            if (!isDraftRevisionConflict(problem)) throw problem;
            this.saved = await this.read();
          }
        },
        removePending,
      });
    });
  }
}

// SPDX-License-Identifier: Apache-2.0
import type {StripTask} from '../model/projects';
import type {HotCutParticipant, createStateSnapshot} from '../native/hotCut';
import type {StateCells} from '../native/stateCells';
import {CELLS, keys, type TaskPanelCell} from '../state/restoreContract.ts';

type Mirror = Pick<ReturnType<typeof createStateSnapshot>, 'saveDraft' | 'restoreDraft' | 'draftSavedAt'>;
type Guard = Pick<HotCutParticipant, 'beginGesture'>;
type Identity = Pick<StripTask, 'id' | 'origin' | 'startedAtMs'>;

/** A row identity is only for restoring presentation in this already-authorized list. It cannot authorize a tool. */
export const taskPlaceId = (threadId: string, task: Identity) =>
  JSON.stringify([threadId, task.origin, task.id, task.startedAtMs]);

export function restoredTask(saved: TaskPanelCell | null, threadId: string, current: readonly StripTask[]): StripTask | null {
  if (!saved?.open || !threadId) return null;
  const matches = current.filter(t => taskPlaceId(threadId, t) === saved.identity);
  return matches.length === 1 ? matches[0] : null;
}

export function anchorAt(rows: ReadonlyMap<string, number>, y: number) {
  let anchor = '', top = -1;
  for (const [id, at] of rows) if (at <= y && at > top) { top = at; anchor = id; }
  return {anchor, offset: anchor ? y - top : 0, y: Math.max(0, y)};
}

export type TaskCarry = {
  host: string;
  identity: string;
  cells: Pick<StateCells, 'read' | 'write'>;
  mirror: Mirror;
  guard: Guard;
  enabled: boolean;
};

/** One bounded metadata cell and one separately stamped steer draft per host. Nothing sends on restore. */
export function taskContinuity(carry?: TaskCarry) {
  const cell = keys.taskPanel(carry?.host ?? '');
  const draftId = 'task-steer/' + (carry?.host ?? '');
  const prior = carry?.enabled ? carry.cells.read(cell, CELLS.taskPanel).value : null;
  const saved = prior && prior.identity === carry?.identity ? prior : null;
  const draft = saved?.draftAt && carry?.mirror.draftSavedAt(draftId) === saved.draftAt
    ? carry.mirror.restoreDraft(draftId) ?? '' : '';
  let state: TaskPanelCell = saved ? {...saved, open: true} : {
    identity: carry?.identity ?? '', open: true, expanded: [], focused: false, selStart: 0, selEnd: 0,
    anchor: '', offset: 0, y: 0, draftAt: 0, pending: '',
  };
  const release = new Map<'editor' | 'gesture' | 'command' | 'unsaved', () => void>();
  let active = false;
  function hold(kind: 'editor' | 'gesture' | 'command' | 'unsaved', start: boolean) {
    if (!carry) return;
    if (start && !release.has(kind)) release.set(kind, carry.guard.beginGesture(kind === 'unsaved' ? 'editor' : kind));
    if (!start) { release.get(kind)?.(); release.delete(kind); }
  }
  let mirrorOk = true;
  function patch(changes: Partial<TaskPanelCell>) {
    state = {...state, ...changes};
    if (active && carry?.enabled) {
      const written = carry.cells.write(cell, CELLS.taskPanel, state);
      hold('unsaved', !written || !mirrorOk);
    }
  }
  function updateDraft(text: string) {
    if (!active || !carry?.enabled) return;
    mirrorOk = carry.mirror.saveDraft(draftId, text);
    const draftAt = text && mirrorOk ? carry.mirror.draftSavedAt(draftId) ?? 0 : 0;
    if (text && !draftAt) mirrorOk = false;
    patch({draftAt});
  }
  return {
    saved, draft, hold, patch, updateDraft,
    mount() {
      active = true;
      patch({open: true});
      return () => {
        active = false;
        for (const end of release.values()) end();
        release.clear();
      };
    },
    blur() { hold('gesture', false); hold('editor', false); },
    command(name: 'steer' | 'stop') {
      if (release.has('command')) return false;
      hold('command', true);
      patch({pending: name});
      return true;
    },
    finish() { patch({pending: ''}); hold('command', false); },
  };
}

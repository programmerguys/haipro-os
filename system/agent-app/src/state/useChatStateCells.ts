// SPDX-License-Identifier: Apache-2.0
import {useEffect, useRef, useState, type RefObject} from 'react';
import {agentState, chatPlace} from './agentState';

/**
 * The React side of the restore contract (spec §3.4): each hook is one write point plus its restore point, so the
 * screens only add a call. See src/state/restoreContract.ts for the cells and the order. No Expo Router import here:
 * a chat may render without a navigator (the detached chat host, src/chat/ChatHostContext.tsx); the route cell lives in
 * useRouteMemory.ts, used by the root layout only.
 */

const SIDEBAR = 'sidebar';
const ALL_TASKS = 'all-tasks:';
const BOT_SETTINGS = 'bot-settings:';

/** `panel/<host>`: what the previous generation had open on this chat host, read once on mount. */
export function useRestoredPanels(host: string): {sidebar: boolean; allTasks: string | null; botSettings: string | null} {
  const [restored] = useState(() => {
    const open = agentState.takePanels(host) ?? [];
    const target = (prefix: string) => open.find(id => id.startsWith(prefix))?.slice(prefix.length) || null;
    return {sidebar: open.includes(SIDEBAR), allTasks: target(ALL_TASKS), botSettings: target(BOT_SETTINGS)};
  });
  return restored;
}

/** Writes `panel/<host>` whenever the sidebar or a sheet opens or closes. */
export function usePanelMemory(host: string, sidebar: boolean, allTasks: string | null, botSettings: string | null): void {
  useEffect(() => {
    const open = [...(sidebar ? [SIDEBAR] : []), ...(allTasks ? [ALL_TASKS + allTasks] : []), ...(botSettings ? [BOT_SETTINGS + botSettings] : [])];
    agentState.panelsChanged(host, open);
  }, [host, sidebar, allTasks, botSettings]);
}

/** Writes `composer/<session>/attachments` (refs only: the native draft owns the files). */
export function useAttachmentMemory(sessionId: string, attachments: readonly {id: string}[]): void {
  const ids = attachments.map(item => item.id).join('\n');
  useEffect(() => {
    agentState.attachmentsChanged(sessionId, ids ? ids.split('\n') : []);
  }, [sessionId, ids]);
}

type Focusable = {focus?: () => void; setSelection?: (start: number, end: number) => void};

/**
 * `composer/<session>/focus`: returns the handlers the composer calls on focus, blur and selection changes, and
 * once the conversation's draft is ready puts focus and selection back within 150 ms of the next frame.
 */
export function useComposerFocusMemory(sessionId: string, draftReady: boolean, draft: string, input: RefObject<unknown>, keyboardVisible: boolean) {
  const keyboard = useRef(keyboardVisible);
  const focused = useRef(false);
  // The draft may still change in this commit (the hot-cut reconcile restores newer text): clamp at frame time.
  const text = useRef(draft);
  useEffect(() => {
    keyboard.current = keyboardVisible;
    text.current = draft;
  });
  useEffect(() => {
    if (focused.current) chatPlace.focusChanged(sessionId, true, keyboardVisible);
  }, [sessionId, keyboardVisible]);
  useEffect(() => {
    if (!draftReady || !sessionId) return;
    const intent = chatPlace.takeFocusIntent(sessionId, Number.MAX_SAFE_INTEGER);
    if (!intent) return;
    const frame = requestAnimationFrame(() => {
      const target = input.current as Focusable | null;
      const end = text.current.length;
      target?.focus?.();
      target?.setSelection?.(Math.min(intent.selStart, end), Math.min(intent.selEnd, end));
    });
    return () => cancelAnimationFrame(frame);
    // The intent is taken once per conversation when its draft is ready; later draft edits must not re-run it.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [draftReady, sessionId]);
  return {
    focus(next: boolean) {
      focused.current = next;
      chatPlace.focusChanged(sessionId, next, keyboard.current);
    },
    selection(start: number, end: number) {
      chatPlace.selectionChanged(sessionId, start, end);
    },
  };
}

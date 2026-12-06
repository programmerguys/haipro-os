import {LruMap} from '../chat/chatWindow.ts';
import type {MessageBlock, SessionView} from '../model/session.ts';

/** Conversations whose last rows were seen in this app run: shown at once when one is reopened. */
export const RECENT_CONVERSATIONS = 30;

export type RecentConversations = LruMap<readonly MessageBlock[]>;

export function createRecentConversations(limit = RECENT_CONVERSATIONS): RecentConversations {
  return new LruMap<readonly MessageBlock[]>(limit);
}

/** Remembers the open conversation's latest rows (its read and stream keep refreshing them). */
export function rememberConversation(recent: RecentConversations, selected: string, session: SessionView | null): void {
  if (session && session.id === selected && session.blocks.length) recent.set(session.id, session.blocks);
}

/**
 * The rows to show for `selected` before its first read lands: the ones last seen there, only while
 * that read is pending and nothing has failed. They are display-only: every action (send, answer,
 * hand off, restore) still waits for the authoritative session, and a failed read never leaves
 * remembered rows standing in for the conversation.
 */
export function cachedConversationRows(recent: RecentConversations,
  input: {selected: string; session: SessionView | null; loading: boolean; failed: boolean}): readonly MessageBlock[] | null {
  if (!input.selected || input.session || !input.loading || input.failed) return null;
  return recent.get(input.selected) ?? null;
}

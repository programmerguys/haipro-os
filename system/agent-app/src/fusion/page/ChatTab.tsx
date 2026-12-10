// SPDX-License-Identifier: Apache-2.0
/**
 * The Chat tab: the conversation MinusOneFeedRoot built, unchanged, under a chat host that asks for `bare` chrome
 * (src/chat/chatHost.ts). The same AgentChatScreen and the same controller keep running, so the draft, the reading
 * position and the keyboard rules are exactly the -1 chat's; the screen only leaves out its own title row and Task
 * strip (this page draws its tabs and run strip there) and starts its list `topInset` dp down.
 */
import React, {useMemo} from 'react';
import {ChatHostProvider, useChatHost} from '../../chat/ChatHostContext';
import type {ChatHost} from '../../chat/chatHost';

export function ChatTab({topInset, children}: {topInset: number; children: React.ReactNode}) {
  const host = useChatHost();
  const bare = useMemo<ChatHost>(() => ({...host, chrome: 'bare', topInset}), [host, topInset]);
  return <ChatHostProvider host={bare}>{children}</ChatHostProvider>;
}

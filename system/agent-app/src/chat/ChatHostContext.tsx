import React, {createContext, useContext} from 'react';
import {Linking} from 'react-native';
import {minusOneChatHost, type ChatHost} from './chatHost';

const ChatHostContext = createContext<ChatHost | null>(null);

// A screen rendered with no host (a test harness, a future root) behaves like a chat outside the conversation
// Activity (the removed -1 page was the first): it never touches a router that may not be mounted, Back, the voice
// focus or the Activity window.
const detached = minusOneChatHost(url => Linking.openURL(url));

export function ChatHostProvider({host, children}: {host: ChatHost; children: React.ReactNode}) {
  return <ChatHostContext.Provider value={host}>{children}</ChatHostContext.Provider>;
}

export function useChatHost(): ChatHost {
  return useContext(ChatHostContext) ?? detached;
}

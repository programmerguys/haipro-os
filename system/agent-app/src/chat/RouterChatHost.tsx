import React, {useMemo} from 'react';
import {useIsFocused, useRouter} from 'expo-router';
import {conversationChatHost, type ChatRoute} from './chatHost';
import {ChatHostProvider} from './ChatHostContext';

/** The conversation Activity's chat host: inside the Expo Router stack (src/app). */
export function RouterChatHost({children}: {children: React.ReactNode}) {
  const router = useRouter();
  const focused = useIsFocused();
  const host = useMemo(() => conversationChatHost((route: ChatRoute) => router.push(route as Parameters<typeof router.push>[0]), focused),
    [router, focused]);
  return <ChatHostProvider host={host}>{children}</ChatHostProvider>;
}

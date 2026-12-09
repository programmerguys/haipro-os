import React, {useEffect} from 'react';
import {Stack, usePathname, useRouter} from 'expo-router';
import {SafeAreaProvider} from 'react-native-safe-area-context';
import {StatusBar} from 'expo-status-bar';
import {onOpenConversation} from '../native/agent';
import {startChatAppearance} from '../native/chatAppearance';
import {useHotBundleFirstFrame} from '../native/hotBundle';
import {useRouteMemory} from '../state/useRouteMemory';

// The chat background setting, loaded before the chat first renders and followed from then on.
startChatAppearance();

export default function AgentLayout() {
  const pathname = usePathname();
  const router = useRouter();
  useHotBundleFirstFrame();
  // Live-OS state cell nav/route: the screen stack comes back after a reload or a process death.
  useRouteMemory();
  useEffect(() => {
    const subscription = onOpenConversation(() => {
      if (pathname === '/') return;
      if (router.canDismiss()) router.dismissAll();
      else if (router.canGoBack()) router.back();
      else router.replace('/');
    });
    return () => subscription.remove();
  }, [pathname, router]);
  return <SafeAreaProvider><StatusBar style="dark"/><Stack screenOptions={{headerShown: false, animation: 'none', contentStyle: {backgroundColor: 'transparent'}}}/></SafeAreaProvider>;
}

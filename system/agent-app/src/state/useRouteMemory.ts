// SPDX-License-Identifier: Apache-2.0
import {useEffect, useRef} from 'react';
import {usePathname, useRootNavigationState, useRouter} from 'expo-router';
import {agentState} from './agentState';
import {routePath, routeStack} from './restoreContract';

/** `nav/route`: writes the root stack on every navigation change and, once, pushes the screens it had above the index. */
export function useRouteMemory(): void {
  const state = useRootNavigationState();
  const router = useRouter();
  const pathname = usePathname();
  const restoredOnce = useRef(false);
  const stack = routeStack(state);
  const key = JSON.stringify(stack);
  useEffect(() => {
    if (!restoredOnce.current) {
      restoredOnce.current = true;
      const saved = agentState.takeRoute();
      // Only onto a fresh start (the index alone); a deep link or an outside open wins over memory.
      if (saved && saved.length > 1 && stack.length <= 1 && pathname === '/') {
        for (const screen of saved.slice(1)) {
          try { router.push({pathname: routePath(screen.name) as never, params: screen.params}); } catch { break; }
        }
        return;
      }
    }
    if (stack.length) agentState.routeChanged(stack);
    // `key` is the serialized stack.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key]);
}

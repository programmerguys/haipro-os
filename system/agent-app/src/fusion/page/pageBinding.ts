// SPDX-License-Identifier: Apache-2.0
/**
 * The Fusion -1 page's bindings to the app: the one snapshot feed (src/fusion/feed.ts over the Live-OS seam), the
 * page's place (src/fusion/pageState.ts over StateCells) and the appearance policy. One feed and one store for the
 * whole page: the tabs take what they need from the page, so a tab that is not showing follows nothing.
 *
 * The -1 surface gets no visibility event (the embedded root only stops drawing while Home is on another page), so
 * the feed's long poll cannot pause with it. While nothing changes that is one parked native wait and no JS at all;
 * a new snapshot re-renders the strip whether or not anyone is looking.
 */
import {useEffect, useMemo, useSyncExternalStore} from 'react';
import {useColorScheme} from 'react-native';
import {useChatAppearance} from '../../chat/chatTheme';
import {liveOs} from '../../native/liveOsInstall';
import {stateCells} from '../../state/agentState';
import {createFeed, type FusionSnapshot} from '../feed';
import {createPageStore, watchArrivals, type PageEvent, type PageState} from '../pageState';
import type {FusionTheme} from '../tokens';
import {resolvePageTheme} from './pageLayout';

const feed = createFeed(liveOs);
const store = createPageStore(stateCells.available() ? stateCells : null);

function followFeed(onChange: () => void): () => void {
  // `watch` calls back at once when it already holds a snapshot; React reads that one itself.
  let subscribed = false;
  const subscription = feed.watch(() => { if (subscribed) onChange(); });
  subscribed = true;
  return () => subscription.remove();
}

/** The latest Fusion snapshot, or null before the first one (or on a runtime without the feed). */
export const useFusionSnapshot = (): FusionSnapshot | null => useSyncExternalStore(followFeed, feed.read, feed.read);

/** The page's tab and strip, restored from the `fusion.page` cell, with Home's arrivals applied while mounted. */
export function usePageState(): [PageState, (event: PageEvent) => void] {
  const state = useSyncExternalStore(store.subscribe, store.get, store.get);
  useEffect(() => watchArrivals(liveOs, arrival => { store.dispatch({type: 'arrive', tab: arrival.tab, expandStrip: arrival.expandStrip}); }), []);
  return [state, store.dispatch];
}

/**
 * Light or dark: the chat's appearance unless the `fusion.appearance.params` port says otherwise. The port is read
 * when the page mounts, when the chat's appearance or the system's changes, and when [tick] does (the page passes its
 * tab, so a pushed table takes effect at the next tab change at the latest).
 */
export function usePageThemeName(tick: unknown): FusionTheme {
  const chat = useChatAppearance();
  const system = useColorScheme();
  return useMemo(() => {
    const answer = liveOs.call('fusion.appearance');
    return resolvePageTheme(chat, answer.ok ? answer : null);
    // `system` and `tick` only say when to ask again.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [chat, system, tick]);
}

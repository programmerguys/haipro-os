import {useLayoutEffect, useMemo, useRef, useState} from 'react';
import type {ScrollViewProps} from 'react-native';
import {requireOptionalNativeModule} from 'expo';
import {hotCut} from '../native/hotCutInstall';
import {forgetHandoff, scrollLease, readHandoff, saveHandoff, type RegionState} from '../motion/handoff';
import type {Feed} from './feedModel';

const host = requireOptionalNativeModule<{
  surfaceHandoffPut?: (value: string) => boolean;
  surfaceHandoffGet?: () => string | null;
}>('TakuAgent');

// This UI lease is valid for one native window only. Never fall back to persistent state.
const transient = {
  savePosition(_key: string, value: unknown) {
    try { return host?.surfaceHandoffPut?.(JSON.stringify(value)) === true; } catch { return false; }
  },
  restorePosition() {
    try { return JSON.parse(host?.surfaceHandoffGet?.() ?? 'null'); } catch { return null; }
  },
};

export type FeedContinuity = RegionState;

export function useFeedContinuity(session: string | undefined, feed: Feed) {
  const [continuity] = useState(() => readHandoff(transient, session, Date.now()));
  const [initial] = useState(() => ({x: 0, y: continuity.scroll}));
  const [removed, setRemoved] = useState<string | null>(() => continuity.undoId ?? null);
  const undo = useRef(removed);
  useLayoutEffect(() => { undo.current = removed; }, [removed]);
  const scroll = useRef(continuity.scroll);
  const [lease] = useState(() => scrollLease(() => hotCut.beginGesture()));
  useLayoutEffect(() => {
    if (feed.status !== 'ready') return;
    const valid = new Set(feed.updates.map(item => item.motionKey));
    for (const key of continuity.expanded) if (!valid.has(key)) continuity.expanded.delete(key);
  }, [continuity, feed]);
  useLayoutEffect(() => {
    if (!session) return;
    const clear = () => forgetHandoff(transient, session, Date.now());
    clear();
    return hotCut.onHandoff(() => saveHandoff(transient, session, {...continuity, scroll: scroll.current, undoId: undo.current ?? undefined}, Date.now()), clear);
  }, [session, continuity]);
  useLayoutEffect(() => () => lease.settle(), [lease]);
  const scrollProps = useMemo<ScrollViewProps>(() => ({
    contentOffset: initial,
    onScrollBeginDrag: lease.moving,
    onScrollEndDrag: lease.settle,
    onMomentumScrollBegin: lease.moving,
    onMomentumScrollEnd: lease.settle,
    onScroll: e => { scroll.current = e.nativeEvent.contentOffset.y; lease.moving(); },
    scrollEventThrottle: 16,
  }), [initial, lease]);
  return {continuity, scrollProps, removed, setRemoved, beginAction: hotCut.beginGesture};
}

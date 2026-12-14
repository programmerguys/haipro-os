// SPDX-License-Identifier: Apache-2.0
import React, {useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState} from 'react';
import {Animated, Easing} from 'react-native';
import {holdVisibleOrder} from '../model/holdVisibleOrder';

/** Keep the gesture's hit target stable. A directory update can change content or remove an
 * invalid row immediately. Release only the latest permutation once the gesture settles. */
export function useDirectoryGesture<T extends {id: string}>(rows: T[], swipeOpen: boolean) {
  const [held, setHeld] = useState<string[] | null>(null);
  const drag = useRef(false);
  const touch = useRef(false);
  const momentum = useRef(false);
  const release = useRef<ReturnType<typeof setTimeout> | null>(null);
  const cancel = useCallback(() => {
    if (release.current !== null) clearTimeout(release.current);
    release.current = null;
  }, []);
  const finish = useCallback(() => {
    cancel();
    if (swipeOpen || touch.current || drag.current || momentum.current) return;
    // Android can send momentumBegin just after endDrag. Do not publish a pending sort
    // between those events or midway through a swipe-to-pin spring.
    release.current = setTimeout(() => { release.current = null; setHeld(null); }, 80);
  }, [cancel, swipeOpen]);
  useEffect(() => {
    if (held && !swipeOpen) finish();
    return cancel;
  }, [cancel, finish, held, swipeOpen]);
  const begin = () => { cancel(); setHeld(old => old ?? rows.map(row => row.id)); };
  const shown = useMemo(() => holdVisibleOrder(rows, held), [rows, held]);
  return {
    shown,
    onTouchStart() { touch.current = true; begin(); },
    onTouchEnd() { touch.current = false; finish(); },
    onTouchCancel() { touch.current = false; finish(); },
    onScrollBeginDrag() { drag.current = true; begin(); },
    onScrollEndDrag() { drag.current = false; finish(); },
    onMomentumScrollBegin() { momentum.current = true; begin(); },
    onMomentumScrollEnd() { momentum.current = false; finish(); },
  };
}

/** Animate only a moved identity. A short directional arrival keeps crossing labels apart.
 * Both opacity and translation use the native driver and the existing hot-cut animation guard. */
export function DirectoryRow({index, animate, children}: {
  index: number; animate: boolean; children: React.ReactNode;
}) {
  const previous = useRef(index);
  const [opacity] = useState(() => new Animated.Value(1));
  const [y] = useState(() => new Animated.Value(0));
  useLayoutEffect(() => {
    const delta = previous.current - index;
    previous.current = index;
    if (!animate || !delta) { opacity.setValue(1); y.setValue(0); return; }
    opacity.setValue(0.42);
    y.setValue(Math.sign(delta) * 7);
    const transition = Animated.parallel([
      Animated.timing(y, {toValue: 0, duration: 195, easing: Easing.out(Easing.cubic), useNativeDriver: true}),
      Animated.timing(opacity, {toValue: 1, duration: 165, easing: Easing.out(Easing.quad), useNativeDriver: true}),
    ]);
    transition.start();
    return () => transition.stop();
  }, [animate, index, opacity, y]);
  return <Animated.View style={{opacity, transform: [{translateY: y}]}}>{children}</Animated.View>;
}

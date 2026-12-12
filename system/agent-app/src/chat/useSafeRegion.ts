import {useLayoutEffect, useState, useSyncExternalStore} from 'react';
import {hotCut} from '../native/hotCutInstall';

const ready = () => hotCut.canSwap('region');

/** Mount keyed by task identity. Pin only the committed value for this mount, never another task's tree. */
export function useSafeRegion<T>(next: T): T {
  const safe = useSyncExternalStore(hotCut.subscribeSafety, ready, ready);
  const [shown] = useState(() => {
    let current = next;
    return {read: () => current, accept: (value: T) => { current = value; }};
  });
  useLayoutEffect(() => {
    if (safe) shown.accept(next);
  }, [safe, next, shown]);
  return safe ? next : shown.read();
}

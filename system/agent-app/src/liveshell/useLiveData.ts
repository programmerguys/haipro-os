/**
 * `useLiveData(topic, fallback)`: one live data bus topic as React state (src/liveshell/liveDataStore.ts). Only the
 * components that read a topic re-render when it moves.
 *
 * ```tsx
 * const flight = useLiveData('trip.flight', {code: 'NH968', gate: '—', boardsAt: 0});
 * ```
 */
import {useCallback, useSyncExternalStore} from 'react';
import type {LiveValue} from './liveDataStore';
import {liveData} from './liveShellNative';

export function useLiveData<T extends LiveValue>(topic: string, fallback: T): T {
  const subscribe = useCallback((onChange: () => void) => liveData.subscribe(topic, onChange), [topic]);
  const read = useCallback(() => liveData.entry(topic), [topic]);
  const entry = useSyncExternalStore(subscribe, read, read);
  return (entry?.value as T | undefined) ?? fallback;
}

export {liveData};

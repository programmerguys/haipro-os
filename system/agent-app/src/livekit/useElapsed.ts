// SPDX-License-Identifier: Apache-2.0
import {useCallback, useEffect, useRef, useState} from 'react';
import {bounded, readElapsed} from './time';

const now = () => performance.now();

/** A transient clock owned by its caller, independent of a preview or panel lifetime. */
export function useElapsed(duration: number) {
  const limit = bounded(duration, duration);
  const anchor = useRef<{offset: number; start: number | null}>({offset: 0, start: null});
  const [display, setDisplay] = useState({elapsed: 0, running: false});

  const update = useCallback((time: number, play: boolean) => {
    const offset = bounded(time, limit);
    const running = play && offset < limit;
    anchor.current = {offset, start: running ? now() : null};
    setDisplay({elapsed: Math.floor(offset), running});
  }, [limit]);
  const read = useCallback(() => readElapsed(anchor.current.offset, anchor.current.start, now(), limit), [limit]);
  const start = useCallback(() => {
    const at = read();
    update(at >= limit ? 0 : at, true);
  }, [limit, read, update]);
  const pause = useCallback(() => update(read(), false), [read, update]);
  const toggle = useCallback(() => anchor.current.start == null ? start() : pause(), [start, pause]);
  const seek = useCallback((seconds: number) => update(seconds, anchor.current.start != null), [update]);
  const reset = useCallback(() => update(0, false), [update]);

  useEffect(() => {
    if (!display.running) {
      if (anchor.current.offset > limit) update(limit, false);
      return;
    }
    const sync = () => {
      if (anchor.current.start == null) return;
      const elapsed = read();
      if (elapsed >= limit) { update(limit, false); return; }
      const whole = Math.floor(elapsed);
      setDisplay(prev => prev.elapsed === whole ? prev : {elapsed: whole, running: true});
    };
    sync();
    const id = setInterval(sync, 125);
    return () => clearInterval(id);
  }, [display.running, limit, read, update]);
  return {...display, remaining: Math.max(0, Math.ceil(limit - display.elapsed)), start, pause, toggle, seek, reset};
}

import {useEffect} from 'react';
import {requireOptionalNativeModule} from 'expo';
import {createFirstFrameReporter, type HotBundleNative} from './hotBundleCommit';

const reportFirstFrame = createFirstFrameReporter(requireOptionalNativeModule<HotBundleNative>('TakuAgent'));

/**
 * Call in every top-level React root. The effect runs after React committed the root; the next
 * animation frame is the first frame that actually reached the screen, which is what the native
 * watchdog waits for before marking a TRIAL hot bundle COMMITTED.
 */
export function useHotBundleFirstFrame(): void {
  useEffect(() => {
    const frame = requestAnimationFrame(() => { reportFirstFrame(); });
    return () => cancelAnimationFrame(frame);
  }, []);
}

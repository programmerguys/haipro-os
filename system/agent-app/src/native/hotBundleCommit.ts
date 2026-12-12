/**
 * First-frame heartbeat for the native hot-bundle safety belt (modules/taku-agent hotbundle/): a bundle
 * running on TRIAL is rolled back unless JS reports a committed first frame within 1.5 s. Pure logic, no
 * React or Expo import, so node tests can drive it.
 */
export type HotBundleNative = {hotBundleCommitReady?: () => string};

/** One report per JS runtime: whichever root (chat, feed card, panel) paints first settles the trial. */
export function createFirstFrameReporter(native: HotBundleNative | null | undefined, onReported?: (response: string | undefined) => void) {
  let reported = false;
  return function reportFirstFrame(): boolean {
    if (reported || typeof native?.hotBundleCommitReady !== 'function') return false;
    reported = true;
    let response: string | undefined;
    try { response = native.hotBundleCommitReady(); } catch {}
    // Native's answer decides whether a rollback reload can still follow (voiceHotCut.ts settlesAfterCommit).
    try { onReported?.(response); } catch {}
    return true;
  };
}

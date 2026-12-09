/**
 * First-frame heartbeat for the native hot-bundle safety belt (modules/taku-agent hotbundle/): a bundle
 * running on TRIAL is rolled back unless JS reports a committed first frame within 3 s. Pure logic, no
 * React or Expo import, so node tests can drive it.
 */
export type HotBundleNative = {hotBundleCommitReady?: () => string};

/** One report per JS runtime: whichever root (chat, feed card, panel) paints first settles the trial. */
export function createFirstFrameReporter(native: HotBundleNative | null | undefined) {
  let reported = false;
  return function reportFirstFrame(): boolean {
    if (reported || typeof native?.hotBundleCommitReady !== 'function') return false;
    reported = true;
    try { native.hotBundleCommitReady(); } catch {}
    return true;
  };
}

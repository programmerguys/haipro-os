/**
 * JS relay for the native voice hold across a hot cut (modules/taku-home AudioIoShim.kt). Pure logic, no
 * React or Expo import, so node tests can drive it; src/native/hotCutInstall.ts and hotBundle.ts wire it.
 *
 * Audio itself never passes through JS: capture, playback and the Gemini Live session (with its
 * `sessionResumption` handle) live in the Taku Audio Engine process, and the call is owned by native
 * Live Talk. What a reload used to break is the native teardown that runs when this runtime's modules
 * are destroyed (the chat's voice focus, which ends Live Talk, and the camera/screen share). So:
 * - `arm` runs in the old runtime's barrier turn, before it answers, so before native reloads; the
 *   native hold then defers those teardowns until the new runtime re-enters the chat;
 * - `disarm` runs when native turned the answer down (no reload will happen);
 * - `settle` runs on the new runtime's first committed frame (no rollback reload can follow).
 * Every call is a no-op on an APK without the hold (an older native under a newer bundle).
 */
export type VoiceHotCutNative = {
  hotCutArm?: () => boolean;
  hotCutDisarm?: () => boolean;
  hotCutSettle?: () => boolean;
  audioIoShimStatus?: () => string;
};

export type AudioIoShimStatus = {
  phase: 'ATTACHED' | 'HOT_CUT_HOLD' | 'RELEASED';
  armed: boolean;
  held: string[];
  holds: number;
  adopted: number;
  released: number;
};

/**
 * Whether native's answer to `hotBundleCommitReady()` (HotBundleRuntime.commitReady) rules out a
 * rollback reload: the build committed (or was already), or this runtime is the APK bundle / hot bundles
 * are off. A withheld (drill), undelivered or ignored commit leaves the TRIAL watchdog running, so the
 * hold stays armed for its rollback reload (the arm still expires on its own).
 */
export function settlesAfterCommit(response: string | null | undefined): boolean {
  let result: unknown;
  try {
    const receipt = JSON.parse(response ?? '');
    if (receipt?.nativeSettlement === true) return false; // generation-checked native callback owns the arm
    result = receipt?.result;
  } catch { return false; }
  return result === 'Committed' || result === 'AlreadyCommitted' || result === 'builtin' || result === 'off';
}

export function createVoiceHotCut(native: VoiceHotCutNative | null | undefined) {
  const call = (name: 'hotCutArm' | 'hotCutDisarm' | 'hotCutSettle'): boolean => {
    const fn = native?.[name];
    if (typeof fn !== 'function') return false;
    try { return fn.call(native) === true; } catch { return false; }
  };
  return {
    arm: () => call('hotCutArm'),
    disarm: () => call('hotCutDisarm'),
    settle: () => call('hotCutSettle'),
    status(): AudioIoShimStatus | null {
      if (typeof native?.audioIoShimStatus !== 'function') return null;
      try { return JSON.parse(native.audioIoShimStatus()) as AudioIoShimStatus; } catch { return null; }
    },
  };
}

export type VoiceHotCut = ReturnType<typeof createVoiceHotCut>;
